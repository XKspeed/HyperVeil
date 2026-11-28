package com.hyperautodim.hook;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;

/**
 * 目标类解剖：从「锁屏画报壁纸」这个壳出发，走完它的类图并记录运行期调用。
 *
 * <p>1.0.7 的教训：{@code MiuiKeyguardPictorialWallpaper} 只有
 * {@code a()/onCreate()/onDestroy()} 三个方法，按方法名关键词去筛，一个都筛不到
 * （{@code traced 0}）。它是 {@code WallpaperService} 子类，真正的渲染在
 * {@code UniversalWallpaper$UniversalEngine} 里——子类只负责把引擎创建出来。
 *
 * <p>因此 1.0.8 改为「类图遍历」：
 * <ol>
 *   <li>从根类出发，递归收父类、内部类、以及字段/方法签名里出现的同包类（限 25 个）；</li>
 *   <li>逐类 dump 构造器/方法/字段，<b>标注 native / abstract</b>——这直接决定
 *       下一步是留在 Java 层还是必须下 native；</li>
 *   <li>对每个类 hook <b>全部</b>非抽象方法（不再按名字筛），记录「调用次数 + 参数实际类型」。</li>
 * </ol>
 *
 * <p>记参数实际类型而非声明类型：景深数据往往声明成 {@code Object} 或 {@code long}，
 * 实际传进来的是 {@code Bitmap} / {@code Surface} / {@code HardwareBuffer}，
 * 只有运行时才看得见。
 */
final class ClassProbe {

    /** 最多分析多少个类 */
    private static final int MAX_CLASSES = 25;
    /** 最多追踪多少个方法（防止把整个引擎的 getter 全挂上） */
    private static final int MAX_TRACED = 80;
    /** 最多记多少种「方法 + 参数形态」组合 */
    private static final int MAX_CALL_LINES = 240;

    private static final Map<String, int[]> sCalls = new LinkedHashMap<>();
    private static final List<String> sCallOrder = new ArrayList<>();

    private ClassProbe() {
    }

    /**
     * @param roots 根类全名，通常填壳类 + 已知的引擎基类
     */
    static void inspect(XposedInterface xp, ClassLoader cl, String... roots) {
        Set<Class<?>> seen = new LinkedHashSet<>();
        StringBuilder sb = new StringBuilder();

        for (String name : roots) {
            Class<?> c = XReflect.findClass(name, cl);
            if (c == null) {
                sb.append("(未找到 ").append(name).append(")\n");
                continue;
            }
            walk(c, seen, sb, 0);
        }

        sb.append("\n=== 追踪 ===\n");
        int traced = 0;
        for (Class<?> c : seen) {
            if (traced >= MAX_TRACED) {
                sb.append("(达到上限 ").append(MAX_TRACED).append("，其余未追踪)\n");
                break;
            }
            traced += trace(xp, c, MAX_TRACED - traced);
        }
        sb.append("已挂 ").append(traced).append(" 个方法，覆盖 ").append(seen.size()).append(" 个类\n");

        final String head = sb.toString();
        write(head);
        // 结构先落地；追踪要真机操作（解锁/息屏/滑动）才有记录，之后补两次
        DimController.post(() -> write(head), 30000L);
        DimController.post(() -> write(head), 90000L);
    }

    // ------------------------------------------------------------------
    // 类图遍历
    // ------------------------------------------------------------------
    private static void walk(Class<?> c, Set<Class<?>> seen, StringBuilder sb, int depth) {
        if (c == null || c == Object.class || depth > 3 || seen.size() >= MAX_CLASSES) {
            return;
        }
        if (!c.getName().startsWith("com.miui.miwallpaper")) {
            return;
        }
        if (!seen.add(c)) {
            return;
        }
        sb.append('\n').append(structural(c));
        walk(c.getSuperclass(), seen, sb, depth + 1);
        for (Class<?> inner : c.getDeclaredClasses()) {
            walk(inner, seen, sb, depth + 1);
        }
        for (Field f : c.getDeclaredFields()) {
            walk(f.getType(), seen, sb, depth + 1);
        }
        for (Method m : c.getDeclaredMethods()) {
            walk(m.getReturnType(), seen, sb, depth + 1);
            for (Class<?> p : m.getParameterTypes()) {
                walk(p, seen, sb, depth + 1);
            }
        }
    }

    private static String structural(Class<?> c) {
        StringBuilder sb = new StringBuilder();
        sb.append("class ").append(c.getName());
        if (c.getSuperclass() != null) {
            sb.append(" extends ").append(c.getSuperclass().getName());
        }
        sb.append('\n');
        for (Class<?> i : c.getInterfaces()) {
            sb.append("  implements ").append(i.getName()).append('\n');
        }
        for (Constructor<?> ct : c.getDeclaredConstructors()) {
            sb.append("  ").append(mods(ct.getModifiers())).append("ctor(")
                    .append(params(ct.getParameterTypes())).append(")\n");
        }
        for (Method m : c.getDeclaredMethods()) {
            sb.append("  ").append(mods(m.getModifiers())).append(simple(m.getReturnType()))
                    .append(' ').append(m.getName()).append('(')
                    .append(params(m.getParameterTypes())).append(")\n");
        }
        for (Field f : c.getDeclaredFields()) {
            sb.append("  field ").append(mods(f.getModifiers())).append(simple(f.getType()))
                    .append(' ').append(f.getName()).append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 调用追踪：不限方法名，全挂
    // ------------------------------------------------------------------
    private static int trace(XposedInterface xp, Class<?> c, int budget) {
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (n >= budget) {
                break;
            }
            if (Modifier.isAbstract(m.getModifiers())) {
                continue;
            }
            final String label = simple(c) + "." + m.getName();
            try {
                xp.hook(m).intercept(chain -> {
                    record(label, chain.getArgs());
                    return chain.proceed();
                });
                n++;
            } catch (Throwable t) {
                MainHook.logError("ClassProbe: hook " + label + " failed", t);
            }
        }
        return n;
    }

    /**
     * 记录调用：同一个「方法 + 参数形态」只留一行，累计次数。
     *
     * <p>参数形态取<b>运行时实际类型</b>，这是判断「顶层数据以什么形式交给引擎」
     * 最直接的证据。
     */
    private static synchronized void record(String label, List<Object> args) {
        StringBuilder key = new StringBuilder(label).append('(');
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) {
                key.append(',');
            }
            key.append(shape(args.get(i)));
        }
        key.append(')');
        String k = key.toString();

        int[] box = sCalls.get(k);
        if (box == null) {
            if (sCallOrder.size() >= MAX_CALL_LINES) {
                return;
            }
            box = new int[]{0};
            sCalls.put(k, box);
            sCallOrder.add(k);
        }
        box[0]++;
    }

    private static String shape(Object o) {
        if (o == null) {
            return "null";
        }
        if (o instanceof android.graphics.Bitmap) {
            android.graphics.Bitmap b = (android.graphics.Bitmap) o;
            return "Bitmap@" + b.getWidth() + "x" + b.getHeight() + "/" + b.getConfig();
        }
        Class<?> c = o.getClass();
        String n = c.getName();
        if (n.startsWith("java.lang.")) {
            // 基础类型补值，便于看出「传的是哪个标志位/哪一帧」
            return simple(c) + "=" + o;
        }
        return simple(c);
    }

    private static String callSummary() {
        StringBuilder sb = new StringBuilder();
        synchronized (ClassProbe.class) {
            for (String k : sCallOrder) {
                int[] box = sCalls.get(k);
                sb.append(k).append("  × ").append(box == null ? 0 : box[0]).append('\n');
            }
        }
        return sb.toString();
    }

    private static void write(String content) {
        try {
            android.app.Application app = HostApp.app();
            if (app == null) {
                MainHook.log("ClassProbe: no context, dump skipped");
                return;
            }
            StringBuilder sb = new StringBuilder(content);
            String calls = callSummary();
            sb.append("\n=== 调用记录 ===\n");
            sb.append(calls.isEmpty() ? "(暂无。需要真的进一次锁屏并停留)" : calls);
            android.provider.Settings.Secure.putString(app.getContentResolver(),
                    DimConfig.K_CLASSDUMP, sb.toString());
            MainHook.log("ClassProbe: dump written, " + sb.length() + " chars");
        } catch (Throwable t) {
            MainHook.logError("ClassProbe: write failed", t);
        }
    }

    private static String mods(int m) {
        StringBuilder sb = new StringBuilder();
        if (Modifier.isNative(m)) {
            sb.append("native ");
        }
        if (Modifier.isAbstract(m)) {
            sb.append("abstract ");
        }
        if (Modifier.isStatic(m)) {
            sb.append("static ");
        }
        if (Modifier.isPublic(m)) {
            sb.append("public ");
        } else if (Modifier.isProtected(m)) {
            sb.append("protected ");
        } else if (Modifier.isPrivate(m)) {
            sb.append("private ");
        }
        return sb.toString();
    }

    private static String params(Class<?>[] types) {
        StringBuilder sb = new StringBuilder();
        for (Class<?> t : types) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(simple(t));
        }
        return sb.toString();
    }

    private static String simple(Class<?> t) {
        if (t == null) {
            return "?";
        }
        if (t.isArray()) {
            return simple(t.getComponentType()) + "[]";
        }
        String n = t.getName();
        // 保留内部类的 $ 结构，否则 UniversalWallpaper$UniversalEngine 会简化成 UniversalEngine
        int dot = n.lastIndexOf('.');
        return dot >= 0 ? n.substring(dot + 1) : n;
    }
}

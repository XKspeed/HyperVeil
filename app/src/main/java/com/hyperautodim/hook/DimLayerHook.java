package com.hyperautodim.hook;

import android.service.wallpaper.WallpaperService;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

import io.github.libxposed.api.XposedInterface;

/**
 * 图层压暗通道：作用于壁纸窗口的合成结果，而不是壁纸的像素。
 *
 * <p><b>为什么需要它。</b>
 * 反编译 {@code com.miui.miwallpaper} 7.1.5-ALPHA 后确认，HyperOS 的景深壁纸走
 * {@code VideoDepthEngineImpl} + {@code VideoDepthManager} + {@code FastPlayer}：
 * 前景（{@code mAlphaSurface}）与背景（{@code mNormalSurface}）是两块由<b>别的进程</b>
 * 通过 {@code setLockscreenVideoSurface(Surface, Surface)} 传进来的 Surface，
 * native 播放器直接把视频帧写进去。像素从头到尾不经过 Java，所以
 * {@code GLUtils} 那条位图通道只能压到 {@code ImageWallpaper}（静态壁纸），
 * 压不到景深层——这正是实测中「底层变暗、顶层不变」的成因。
 *
 * <p><b>这个通道怎么绕过去。</b>
 * {@code android.service.wallpaper.WallpaperService.Engine} 有一个
 * {@code mWallpaperDimAmount} 字段（AOSP Android 11+ 引入的壁纸压暗），
 * 框架在合成壁纸窗口时按它叠一层黑色。dim 的数学效果是
 * {@code 输出 = 原色 × (1 - dim)}，与本模块要的「按比例乘系数」完全等价，
 * 且发生在合成阶段——与壁纸用什么渲染器、走 GL 还是 Vulkan、有几层，全都无关。
 *
 * <p>旁证：{@code MiuiKeyguardPictorialWallpaper$KeyguardEngine.onCreate} 里
 * 自己反射把这个字段设成 {@code 0f}。它需要主动关掉，说明这个 dim 对本壁纸确实有效。
 *
 * <p><b>代价。</b> 改变 dim 不需要引擎重新出图，因此切换深浅色、拖动亮度都是即时的，
 * 不再出现「每调一次亮度就重启一次壁纸进程」。
 */
final class DimLayerHook {

    /** 当前存活的 Engine 实例。壁纸进程里桌面与锁屏各有一个，切屏时可能重建。 */
    private static final List<WeakReference<Object>> sEngines = new CopyOnWriteArrayList<>();

    /** 上一次成功写入的 dim 值，避免同一值重复下发（框架侧会走一次 binder） */
    private static volatile float sApplied = Float.NaN;

    /**
     * 真正参与壁纸窗口合成的字段。AOSP 的 {@code WallpaperService.Engine} 用它记录
     * dim，由 setter 同步给 WindowManager；MIUI 另加了一堆 mCustom* 字段做动画，
     * 名字里同样带 dim。诊断证实旧版模糊匹配命中的是 {@code mCustomDimAmount}——
     * 写进去日志显示成功，画面却纹丝不动。所以必须先按精确名找。
     */
    private static final String FIELD_SYNTHESIZED = "mWallpaperDimAmount";

    /** 反射结果缓存：字段与方法各只查一次，避免每帧反射 */
    private static volatile Field sField;
    private static volatile Method sMethod;
    private static volatile boolean sResolved = false;
    private static volatile String sResolveLog = "unresolved";

    private DimLayerHook() {
    }

    static void install(XposedInterface xp, ClassLoader cl) {
        try {
            Method onCreate = WallpaperService.Engine.class
                    .getDeclaredMethod("onCreate", android.view.SurfaceHolder.class);
            xp.hook(onCreate).intercept(chain -> {
                Object result = chain.proceed();
                Object engine = chain.getThisObject();
                if (engine != null) {
                    register(engine);
                }
                return result;
            });
            MainHook.log("DimLayerHook: hooked Engine.onCreate");
        } catch (Throwable t) {
            MainHook.logError("DimLayerHook: hook Engine.onCreate failed", t);
        }

        // 壁纸被重新可见时补一次：部分机型会在这时重建 Surface 并重置 dim
        try {
            Method onVis = WallpaperService.Engine.class
                    .getDeclaredMethod("onVisibilityChanged", boolean.class);
            xp.hook(onVis).intercept(chain -> {
                Object result = chain.proceed();
                Object engine = chain.getThisObject();
                if (engine != null && Boolean.TRUE.equals(chain.getArg(0))) {
                    register(engine);
                }
                return result;
            });
        } catch (Throwable t) {
            MainHook.logError("DimLayerHook: hook onVisibilityChanged failed", t);
        }
    }

    /**
     * 登记一个 Engine，并异步应用一次 dim。
     *
     * <p>必须延后：{@code KeyguardEngine.onCreate} 在 {@code super.onCreate()} 之后
     * 才反射把 {@code mWallpaperDimAmount} 写成 0，我们若在 super 返回处同步写入，
     * 会被子类紧接着覆盖掉。投递到消息队列尾部可确保子类 onCreate 已执行完。
     */
    private static void register(Object engine) {
        for (WeakReference<Object> ref : sEngines) {
            if (ref.get() == engine) {
                scheduleApply();
                return;
            }
        }
        sEngines.add(new WeakReference<>(engine));
        scheduleApply();
        MainHook.log("DimLayerHook: engine registered " + engine.getClass().getName());
    }

    private static void scheduleApply() {
        DimController.post(() -> {
            try {
                applyNow(false);
            } catch (Throwable t) {
                MainHook.logError("DimLayerHook: apply failed", t);
            }
        }, 0L);
        // 2s 后复查一次：宿主在 onCreate 里把 dim 写成 0，若它在我们之后还有一次
        // 重置（例如 Surface 重建），这里把它改回来。只做一次，不轮询。
        DimController.post(() -> {
            try {
                applyNow(true);
            } catch (Throwable t) {
                MainHook.logError("DimLayerHook: verify failed", t);
            }
        }, 2000L);
    }

    /** 按当前配置重新下发 dim。配置变化时由 {@link DimController} 调用。 */
    static void refresh() {
        scheduleApply();
    }

    private static void applyNow(boolean force) {
        float dim = targetDim();
        if (Float.isNaN(dim)) {
            return;
        }
        if (!force && Math.abs(dim - sApplied) < 0.001f) {
            return;
        }
        int ok = 0;
        for (WeakReference<Object> ref : sEngines) {
            Object engine = ref.get();
            if (engine == null) {
                sEngines.remove(ref);
                continue;
            }
            if (writeDim(engine, dim)) {
                ok++;
            }
        }
        if (ok > 0) {
            sApplied = dim;
        }
        MainHook.log("DimLayerHook: dim=" + dim + " applied to " + ok + "/" + sEngines.size()
                + " engine(s), resolve=" + sResolveLog);
        publishDiag();
    }

    /** 把反射结果与各 Engine 的实际字段值写进 Settings，供 app 展示与远程诊断 */
    private static void publishDiag() {
        android.content.Context ctx = HostApp.app();
        if (ctx == null) {
            return;
        }
        try {
            String text = "resolve: " + sResolveLog + "\n"
                    + "target dim: " + (Float.isNaN(sApplied) ? "-" : String.valueOf(sApplied)) + "\n\n"
                    + "Engine 成员：\n" + dumpMembers() + "\n\n"
                    + "实例：\n" + dumpEngines();
            android.provider.Settings.Secure.putString(ctx.getContentResolver(),
                    "hyperautodim_dim_members", text);
        } catch (Throwable t) {
            MainHook.logError("DimLayerHook: publishDiag failed", t);
        }
    }

    /**
     * 目标 dim 值。{@code dim = 1 - ratio}：ratio 0.7 → dim 0.3，
     * 合成为 {@code 原色 × 0.7}，与位图通道的系数语义一致。
     *
     * @return {@code NaN} 表示本通道当前不参与
     */
    private static float targetDim() {
        DimConfig c = DimController.config();
        if (!c.enabled || !c.dimLayer) {
            return Float.NaN;
        }
        if (!DimController.shouldDim()) {
            // 比例为 1（浅色模式恢复原亮度）：dim 归零，而不是撒手不管，
            // 否则会残留上一次的压暗
            return 0f;
        }
        return 1f - DimController.effectiveRatio();
    }

    /**
     * 把 dim 写进 Engine。
     *
     * <p>顺序很关键：<b>先调带 dim 的方法，再补字段</b>。AOSP 的方法内部通常会判断
     * {@code 新值 != 旧值} 才向框架上报，若先把字段改成目标值，这次上报会被跳过，
     * 于是字段改了、画面没变。
     *
     * <p>不硬编码方法名：不同 Android 版本这里是 {@code setWallpaperDimAmount}、
     * {@code updateWallpaperDimAmount} 或其他名字，按「名字含 dim + 单个 float 参数」
     * 匹配，跨版本更稳。
     */
    private static boolean writeDim(Object engine, float dim) {
        resolve(engine.getClass());
        boolean touched = false;

        // 先调方法：它内部会在「新值 != 旧值」时才向 WindowManager 上报。
        // 若先写字段，这次判断就会跳过，字段变了画面却不变——正是上一版的症状。
        Method m = sMethod;
        if (m != null) {
            try {
                Class<?>[] pt = m.getParameterTypes();
                Object[] args = new Object[pt.length];
                args[0] = dim;
                for (int i = 1; i < pt.length; i++) {
                    args[i] = defaultValue(pt[i]);
                }
                m.invoke(engine, args);
                touched = true;
            } catch (Throwable t) {
                MainHook.logError("DimLayerHook: invoke " + m.getName() + " failed", t);
            }
        }

        // 再补写精确字段，确保合成侧读到的就是目标值
        Field f = sField;
        if (f != null) {
            try {
                f.setFloat(engine, dim);
                touched = true;
            } catch (Throwable t) {
                MainHook.logError("DimLayerHook: set " + f.getName() + " failed", t);
            }
        }
        return touched;
    }

    /** 多参数 setter 的附加参数取零值（boolean=false、int=0 等） */
    private static Object defaultValue(Class<?> t) {
        if (t == boolean.class) return false;
        if (t == int.class) return 0;
        if (t == long.class) return 0L;
        if (t == float.class) return 0f;
        if (t == double.class) return 0d;
        if (t == short.class) return (short) 0;
        if (t == byte.class) return (byte) 0;
        if (t == char.class) return (char) 0;
        return null;
    }

    private static synchronized void resolve(Class<?> engineClass) {
        if (sResolved && engineClass == sResolvedFor) {
            return;
        }
        sResolvedFor = engineClass;
        sResolved = true;
        // 换类时清空上一次的解析结果，否则第二个 Engine 会沿用第一个的值，
        // 且 sb 为空导致 resolve 日志看起来「没命中」
        sMethod = null;
        sField = null;
        StringBuilder sb = new StringBuilder();

        // 方法：优先真正的 setter（会向框架上报），最后才考虑回调
        // setWallpaperDimAmount > updateWallpaperDimming > onDimAmountChanged（兜底）
        pickSetter(engineClass, "setWallpaperDimAmount", sb);
        if (sMethod == null) {
            pickSetter(engineClass, "updateWallpaperDimming", sb);
        }
        if (sMethod == null) {
            pickSetter(engineClass, "onDimAmountChanged", sb);
        }

        // 字段：先按精确名找参与合成的 mWallpaperDimAmount，
        // 找不到再退回「名字含 dim 的 float」模糊匹配（并排除 mCustom* 动画字段）
        for (Class<?> k = engineClass; k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                Field exact = k.getDeclaredField(FIELD_SYNTHESIZED);
                if (exact.getType() == float.class) {
                    exact.setAccessible(true);
                    sField = exact;
                    sb.append("field=").append(k.getSimpleName()).append('.').append(exact.getName());
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
        if (sField == null) {
            for (Class<?> k = engineClass; k != null && k != Object.class; k = k.getSuperclass()) {
                for (Field f : k.getDeclaredFields()) {
                    String n = f.getName().toLowerCase(Locale.US);
                    if (f.getType() != float.class || !n.contains("dim") || n.startsWith("mcustom")) {
                        continue;
                    }
                    f.setAccessible(true);
                    sField = f;
                    sb.append("field=").append(k.getSimpleName()).append('.').append(f.getName());
                    break;
                }
                if (sField != null) {
                    break;
                }
            }
        }

        if (sMethod == null && sField == null) {
            sb.append("none");
        }
        sResolveLog = sb.toString().trim();
        MainHook.log("DimLayerHook: resolve on " + engineClass.getSimpleName() + " -> " + sResolveLog);
    }

    /** 按给定名字找「首参为 float」的方法，兼容任意附加参数 */
    private static void pickSetter(Class<?> engineClass, String name, StringBuilder sb) {
        for (Class<?> k = engineClass; k != null && k != Object.class; k = k.getSuperclass()) {
            for (Method m : k.getDeclaredMethods()) {
                if (!m.getName().equals(name) || m.getParameterCount() < 1
                        || m.getParameterTypes()[0] != float.class) {
                    continue;
                }
                m.setAccessible(true);
                sMethod = m;
                sb.append("method=").append(k.getSimpleName()).append('.').append(m.getName()).append(' ');
                return;
            }
        }
    }

    private static volatile Class<?> sResolvedFor;

    /** 供状态串展示：命中情况，例如 {@code method=Engine.setWallpaperDimAmount field=Engine.mWallpaperDimAmount} */
    static String describe() {
        return sResolveLog;
    }

    static boolean ready() {
        return sMethod != null || sField != null;
    }

    /** 已登记的 Engine 数量，供诊断判断钩子是否真的挂上了 */
    static int engineCount() {
        int n = 0;
        for (WeakReference<Object> ref : sEngines) {
            if (ref.get() != null) {
                n++;
            }
        }
        return n;
    }

    /** 诊断用：把每个 Engine 的实际字段值读回来，确认框架没把它改回去 */
    static String dumpEngines() {
        StringBuilder sb = new StringBuilder();
        for (WeakReference<Object> ref : sEngines) {
            Object e = ref.get();
            if (e == null) {
                continue;
            }
            sb.append("- ").append(e.getClass().getSimpleName());
            Field f = sField;
            if (f != null) {
                try {
                    sb.append(" dim=").append(f.getFloat(e));
                } catch (Throwable t) {
                    sb.append(" dim=?");
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** 反射遍历 Engine 类，把看到的 dim 相关成员列出来（诊断期用） */
    static String dumpMembers() {
        List<String> out = new ArrayList<>();
        Class<?> c = WallpaperService.Engine.class;
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (f.getName().toLowerCase(Locale.US).contains("dim")) {
                    out.add("field " + k.getSimpleName() + "." + f.getName() + " : " + f.getType().getSimpleName());
                }
            }
            for (Method m : k.getDeclaredMethods()) {
                if (m.getName().toLowerCase(Locale.US).contains("dim")) {
                    out.add("method " + k.getSimpleName() + "." + m.getName() + "(" + m.getParameterCount() + " args)");
                }
            }
        }
        return out.isEmpty() ? "(无 dim 相关成员)" : String.join("\n", out);
    }
}

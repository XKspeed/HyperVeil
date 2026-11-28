package com.hyperautodim.hook;

import android.app.Application;
import android.provider.Settings;
import android.view.SurfaceView;
import android.view.TextureView;

import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.reflect.Constructor;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * 作用域探针：<b>只观测，不改任何渲染行为</b>。
 *
 * <p>要回答的问题只有一个：<b>锁屏景深的那层前景主体，到底在哪个进程里画、由哪些类负责？</b>
 *
 * <p>背景：{@code com.miui.miwallpaper} 里 {@code GLES20.glShaderSource} 与
 * {@code glDrawArrays} 的调用数都是 0，说明渲染循环不在 Java 层；而纹理上传
 * （{@code GLUtils}）却有命中。若景深顶层由别的进程渲染，那在本进程里怎么调都
 * 碰不到它——必须先定位进程与类，再谈 Hook。
 *
 * <p>采集项（全部低风险，失败即跳过）：
 * <ul>
 *   <li>进程名 / 包名；</li>
 *   <li>已加载的关键 native 库（flutter / GLES / Vulkan / 桌面引擎）；</li>
 *   <li>本进程的纹理上传次数与硬件位图次数（来自 {@link TextureDimHook}）；</li>
 *   <li>{@code SurfaceView} / {@code TextureView} 构造次数（判断是否走 Surface 绘制）；</li>
 *   <li><b>运行期加载过的、类名含景深关键字的类</b>——这是定位 Hook 目标的直接线索。</li>
 * </ul>
 *
 * <p>结果写入 {@code Settings.Secure} 的 {@link DimConfig#K_PROBE}，供 app 直接展示，
 * 免得用户去翻 logcat。多个进程按包名分段落写入，互不覆盖。
 */
final class Probe {

    /** 只关心这几类库：出现哪个就说明该进程用什么在画 */
    private static final String[] LIBS_OF_INTEREST = {
            "libflutter.so", "libGLESv2.so", "libGLESv3.so", "libvulkan.so",
            "libEGL.so", "libapp.so", "librust_aml_sdk.so", "libhwui.so",
    };

    /**
     * 类名关键字。景深在小米的内部叫法有 depth / occlusion（遮挡）/ portrait（人像）/
     * subject（主体）/ focus（对焦），另加 aod 侧常用的 keyguard / lock。
     * 只收「整名包含关键字的类」，不做猜测性调用，纯记录。
     */
    private static final String[] CLASS_KEYWORDS = {
            "depth", "occlusion", "occlude", "portrait", "subject",
            "blur", "parallax", "focus", "keyguard", "lock",
    };

    /** 最多记录多少个类名，防止状态串爆炸 */
    private static final int MAX_CLASSES = 40;

    private static volatile int sSurfaceViews = 0;
    private static volatile int sTextureViews = 0;
    private static volatile boolean sInstalled = false;

    /** 命中关键字的类名（去重、保序，超过上限即停止收集） */
    private static final Set<String> sClasses = ConcurrentHashMap.newKeySet();
    private static volatile boolean sClassOverflow = false;

    private Probe() {
    }

    /** 在任意作用域进程装配：计数与类名采集都用轻量 Hook */
    static void install(XposedInterface xp, ClassLoader cl) {
        if (sInstalled) {
            return;
        }
        sInstalled = true;
        hookCtorCount(xp, SurfaceView.class, true);
        hookCtorCount(xp, TextureView.class, false);
        hookClassLoad(xp, cl);
    }

    private static void hookCtorCount(XposedInterface xp, Class<?> cls, boolean surface) {
        try {
            for (Constructor<?> c : cls.getDeclaredConstructors()) {
                xp.hook(c).intercept(chain -> {
                    if (surface) {
                        sSurfaceViews++;
                    } else {
                        sTextureViews++;
                    }
                    return chain.proceed();
                });
            }
        } catch (Throwable t) {
            MainHook.logError("Probe: hook " + cls.getSimpleName() + " ctor failed", t);
        }
    }

    /**
     * 记录运行期加载的类名（只记命中关键字的）。
     *
     * <p>为什么用 {@code loadClass} 而不是枚举 dex：{@code DexFile} 的构造在
     * Android 10+ 属受限接口，且枚举结果是「所有可能加载的类」，噪音极大；
     * 实际加载过的类更能反映真实渲染路径。
     *
     * <p>hook 的是 {@code ClassLoader.loadClass} 而非具体子类，覆盖面最广；
     * 只做字符串包含判断，不改返回值、不吞异常。
     */
    private static void hookClassLoad(XposedInterface xp, ClassLoader cl) {
        try {
            java.lang.reflect.Method m = ClassLoader.class.getDeclaredMethod("loadClass", String.class);
            xp.hook(m).intercept(chain -> {
                Object arg = chain.getArg(0);
                if (arg instanceof String && !sClassOverflow) {
                    String name = (String) arg;
                    if (interesting(name)) {
                        if (sClasses.size() >= MAX_CLASSES) {
                            sClassOverflow = true;
                        } else {
                            sClasses.add(name);
                        }
                    }
                }
                return chain.proceed();
            });
        } catch (Throwable t) {
            MainHook.logError("Probe: hook ClassLoader.loadClass failed", t);
        }
    }

    private static boolean interesting(String name) {
        String lower = name.toLowerCase(java.util.Locale.US);
        for (String k : CLASS_KEYWORDS) {
            if (lower.contains(k)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 采集并写入状态。会延迟几秒再取一次快照——Application.onCreate 时渲染器
     * 往往还没建起来，立刻采集会全是 0，那是假阴性。
     */
    static void publish(final Application app, final String pkg) {
        Runnable once = () -> write(app, pkg);
        DimController.post(once, 0L);
        DimController.post(once, 4000L);
    }

    private static void write(Application app, String pkg) {
        try {
            String line = snapshot(pkg);
            MainHook.log("Probe[" + pkg + "]: " + line);
            // 按包名分行累积：aod 与 miwallpaper 各占一行，互不覆盖
            String all = Settings.Secure.getString(app.getContentResolver(), DimConfig.K_PROBE);
            String merged = merge(all, pkg, line);
            Settings.Secure.putString(app.getContentResolver(), DimConfig.K_PROBE, merged);
        } catch (Throwable t) {
            MainHook.logError("Probe: write failed for " + pkg, t);
        }
    }

    /** 合并同一包的旧行：同一进程二次快照覆盖上一次，避免越写越长 */
    private static String merge(String existing, String pkg, String line) {
        StringBuilder sb = new StringBuilder();
        String prefix = pkg + "::";
        if (existing != null) {
            for (String l : existing.split("\n")) {
                if (l.trim().isEmpty() || l.startsWith(prefix)) {
                    continue;
                }
                sb.append(l).append('\n');
            }
        }
        sb.append(prefix).append(line);
        return sb.toString();
    }

    private static String snapshot(String pkg) {
        return "proc=" + HostApp.proc()
                + "|libs=" + loadedLibs()
                + "|tex=" + TextureDimHook.uploads()
                + "|hw=" + TextureDimHook.hardwareSkips()
                + "|sv=" + sSurfaceViews
                + "|tv=" + sTextureViews
                + "|cls=" + classList();
    }

    /** 供解剖用：命中的类全名里，包含给定片段的那些 */
    static java.util.List<String> fullNamesContaining(String part) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String c : sClasses) {
            if (c.contains(part)) {
                out.add(c);
            }
        }
        return out;
    }

    private static String classList() {
        if (sClasses.isEmpty()) {
            return "none";
        }
        StringBuilder sb = new StringBuilder();
        for (String c : sClasses) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            // 只保留类名尾部，省字符
            int dot = c.lastIndexOf('.');
            sb.append(dot >= 0 ? c.substring(dot + 1) : c);
        }
        if (sClassOverflow) {
            sb.append(",+");
        }
        return sb.toString();
    }

    /** 从 /proc/self/maps 里挑出关心的库；自己读自己通常允许，失败返回 "?" */
    private static String loadedLibs() {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader("/proc/self/maps"));
            Set<String> found = new LinkedHashSet<>();
            String line;
            while ((line = br.readLine()) != null) {
                for (String lib : LIBS_OF_INTEREST) {
                    if (line.contains(lib)) {
                        found.add(lib);
                    }
                }
            }
            if (found.isEmpty()) {
                return "none";
            }
            StringBuilder sb = new StringBuilder();
            for (String s : found) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(s);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "?";
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}

package com.hyperautodim.hook;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * LSPosed 模块入口（现代 libxposed API 102）。
 *
 * <p>作用域为 {@code com.miui.miwallpaper} 与 {@code com.android.systemui}：
 * <ul>
 *   <li>壁纸进程：<b>底层</b>位图上传与系统压暗汇聚点都在这里（已实测生效）；</li>
 *   <li>SystemUI：<b>锁定景深前景层</b>的真正宿主。反编译确认 {@code KeyguardDepthInteractor}
 *       在这里创建两个 {@code TextureView}，把 Surface 交给壁纸进程的 native 播放器写帧，
 *       最终由 SystemUI 窗口合成——壁纸窗口的 dim 压不到它。</li>
 * </ul>
 * system_server 不需要：它只下发 Configuration，没有可调比例的切入点。
 * {@code com.miui.aod} 曾作为候选，已被图层证据证伪（152 条图层全部属于壁纸进程）。
 *
 * <p>入口类由 {@code META-INF/xposed/java_init.list} 指定，必须保留 public 无参构造器。
 */
public class MainHook extends XposedModule {

    static final String TAG = "HyperOS4AutoDim";
    static final String WALLPAPER_PKG = "com.miui.miwallpaper";
    /** 息屏显示进程：曾作为景深候选宿主，已被图层证据证伪，保留仅为兼容旧配置 */
    static final String AOD_PKG = "com.miui.aod";
    /** SystemUI：锁屏景深的前景/背景两层 TextureView 都在这里创建与合成 */
    static final String SYSTEMUI_PKG = "com.android.systemui";

    /** 纹理上传 Hook 是否挂上（供状态上报） */
    static volatile boolean sTextureHooked = false;
    /** 系统压暗汇聚点 Hook 是否挂上 */
    static volatile boolean sMaskHooked = false;

    private static volatile MainHook sInstance;

    public MainHook() {
        sInstance = this;
    }

    // ------------------------------------------------------------------
    // 静态日志：各 Hook 工具类都无实例，统一经此转发到框架日志
    // （落在 /data/adb/lspd/log/modules.log，TAG 见上）
    // ------------------------------------------------------------------
    static void log(String msg) {
        MainHook h = sInstance;
        if (h != null) {
            h.log(Log.INFO, TAG, msg);
        }
    }

    static void logError(String msg, Throwable t) {
        MainHook h = sInstance;
        if (h != null) {
            h.log(Log.ERROR, TAG, msg, t);
        }
    }

    static XposedInterface xposed() {
        MainHook h = sInstance;
        if (h == null) {
            throw new IllegalStateException("MainHook not attached");
        }
        return h;
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------
    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log("loaded into " + param.getProcessName()
                + " framework=" + getFrameworkName() + " " + getFrameworkVersion()
                + " api=" + getApiVersion());
    }

    /**
     * 当前进程名。用于区分 SystemUI 主进程与其子进程（recents 等）。
     * 取不到就返回 null，调用方按「主进程」处理——多注入一次无害，漏注入才有问题。
     */
    private static String currentProcess() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Method m = at.getDeclaredMethod("currentProcessName");
            m.setAccessible(true);
            Object v = m.invoke(null);
            return v instanceof String ? (String) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        String pkg = param.getPackageName();
        ClassLoader cl = param.getDefaultClassLoader();
        if (WALLPAPER_PKG.equals(pkg)) {
            try {
                WallpaperHooks.install(this, cl);
            } catch (Throwable t) {
                // 任何装配期异常都不能连累宿主进程启动
                logError("install failed in " + pkg + ", module inactive here", t);
            }
        } else if (SYSTEMUI_PKG.equals(pkg)) {
            // SystemUI 有 recents 等子进程，景深层只在主进程里创建。
            // 子进程注入纯属浪费（类根本不会加载），跳过。
            String proc = currentProcess();
            if (proc != null && proc.contains(":")) {
                return;
            }
            try {
                SystemUiHooks.install(this, cl);
            } catch (Throwable t) {
                logError("install failed in " + pkg + ", module inactive here", t);
            }
        } else if (AOD_PKG.equals(pkg)) {
            try {
                AodHooks.install(this, cl);
            } catch (Throwable t) {
                logError("install failed in " + pkg + ", module inactive here", t);
            }
        }
    }
}

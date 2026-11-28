package com.hyperautodim.hook;

import android.app.Application;
import android.content.ComponentCallbacks;
import android.content.Context;
import android.content.res.Configuration;
import android.database.ContentObserver;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * com.miui.miwallpaper 进程内的完整装配流程。
 *
 * <p>作用域说明：压暗只在壁纸 APP 进程发生，<b>不需要</b> system_server。
 * 系统框架层（system_server）只负责把 uiMode 通过 Configuration 派发给各应用，
 * 壁纸 APP 收到后自己在 GL 里压暗——所以 Hook 点落在 miwallpaper 一处即可，
 * 侵入面比跨进程改 system_server 小得多。
 */
final class WallpaperHooks {

    private static volatile Application sApp;
    private static volatile ContentObserver sObserver;
    private static volatile ComponentCallbacks sCallbacks;

    private WallpaperHooks() {
    }

    /** 宿主 Application（同时是 Context），供需要写 Settings 的组件取用 */
    static Application app() {
        return sApp;
    }

    static void install(XposedInterface xp, ClassLoader cl) {
        Probe.install(xp, cl);
        hookApplicationCreate(xp, cl);
        MainHook.sMaskHooked = SystemDimNeutralizer.install(xp, cl);
        TextureDimHook.install(xp, cl);
        ShaderDimHook.install(xp, cl);
        // 图层通道：压的是合成结果，与渲染路径无关，能覆盖 native 直接写的景深层
        DimLayerHook.install(xp, cl);
        MainHook.log("WallpaperHooks: install done (mask=" + MainHook.sMaskHooked
                + " texture=" + MainHook.sTextureHooked + ")");
    }

    /**
     * 用 Application.onCreate 拿到 Context（libxposed 在包载入阶段还没有 Context）。
     * 这个时机早于壁纸渲染器创建，配置读取与组件回调注册都来得及。
     */
    private static void hookApplicationCreate(XposedInterface xp, ClassLoader cl) {
        Class<?> appClass = XReflect.findClass("com.miui.miwallpaper.MiWallpaperApplication", cl);
        Method onCreate = XReflect.findMethodExact(appClass, "onCreate");
        if (onCreate == null) {
            // 类名漂移时退回标准 Application 基类：仍能拦到 onCreate，只是匹配不到具体类
            MainHook.log("WallpaperHooks: MiWallpaperApplication not found, hooking Application");
            onCreate = XReflect.findMethodExact(Application.class, "onCreate");
        }
        if (onCreate == null) {
            MainHook.log("WallpaperHooks: no onCreate target, hooks run without context");
            return;
        }
        final Method target = onCreate;
        try {
            xp.hook(target).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    if (self instanceof Application) {
                        onAppReady((Application) self);
                    }
                } catch (Throwable t) {
                    MainHook.logError("WallpaperHooks: init in onCreate failed", t);
                }
                return r;
            });
            MainHook.log("WallpaperHooks: hook " + target.getDeclaringClass().getName()
                    + ".onCreate OK");
        } catch (Throwable t) {
            MainHook.logError("WallpaperHooks: hook onCreate failed", t);
        }
    }

    private static void onAppReady(Application app) {
        sApp = app;
        String proc;
        try {
            proc = app.getProcessName();
        } catch (Throwable t) {
            proc = MainHook.WALLPAPER_PKG;
        }
        HostApp.set(app, MainHook.WALLPAPER_PKG, proc);
        DimController.init(app);
        ReloadTrigger.attach(app);
        VersionGuard.inspect(app);

        // 1) 监听 Configuration（深/浅色切换）
        ComponentCallbacks callbacks = new ComponentCallbacks() {
            @Override
            public void onConfigurationChanged(Configuration newConfig) {
                DimController.onConfigurationChanged(newConfig);
            }

            @Override
            public void onLowMemory() {
                // 低内存时主动丢掉压暗缓存，避免占着几十 MB 位图不放
                TextureDimHook.trimCache();
            }
        };
        sCallbacks = callbacks;
        try {
            app.registerComponentCallbacks(callbacks);
            MainHook.log("WallpaperHooks: ComponentCallbacks registered");
        } catch (Throwable t) {
            MainHook.logError("WallpaperHooks: registerComponentCallbacks failed", t);
        }

        // 2) 监听配置项（用户改比例/开关）
        DimController.setListener(ReloadTrigger::onRatioChanged);
        try {
            sObserver = DimConfig.register(app.getContentResolver(), () -> {
                long before = DimController.fingerprint();
                DimController.notifyConfigChanged(app.getContentResolver());
                long after = DimController.fingerprint();
                MainHook.log("WallpaperHooks: config changed -> k=" + DimController.effectiveRatio()
                        + " soft=" + DimController.config().softCurve
                        + " changed=" + (after != before));
                if (after != before) {
                    ReloadTrigger.onRatioChanged(DimController.isNight(),
                            DimController.effectiveRatio());
                }
                VersionGuard.publish(app);
            });
            MainHook.log("WallpaperHooks: Settings.Secure observer registered");
        } catch (Throwable t) {
            MainHook.logError("WallpaperHooks: register observer failed", t);
        }

        VersionGuard.publish(app);
        Probe.publish(app, MainHook.WALLPAPER_PKG);
        // 8s 后解剖锁屏画报（景深）类：等它被真正加载出来再反射，否则拿不到
        DimController.post(() -> {
            try {
                // 壳类 + 引擎基类 + 锁屏引擎服务，三个一起走类图：
                // 1.0.7 只解剖了壳类，它只有 a()/onCreate()/onDestroy()，拿不到渲染入口
                ClassProbe.inspect(MainHook.xposed(), sApp.getClassLoader(),
                        "com.miui.miwallpaper.wallpaperservice.MiuiKeyguardPictorialWallpaper",
                        "com.miui.miwallpaper.wallpaperservice.UniversalWallpaper",
                        "com.miui.miwallpaper.wallpaperservice.KeyguardEngineService");
            } catch (Throwable t) {
                MainHook.logError("WallpaperHooks: class probe failed", t);
            }
        }, 8000L);
        MainHook.log("WallpaperHooks: ready, enabled=" + DimController.config().enabled
                + " night=" + DimController.isNight()
                + " k=" + DimController.effectiveRatio());
    }
}

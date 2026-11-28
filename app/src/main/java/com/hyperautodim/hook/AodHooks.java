package com.hyperautodim.hook;

import android.app.Application;
import android.content.ComponentCallbacks;
import android.content.Context;
import android.content.res.Configuration;
import android.provider.Settings;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * {@code com.miui.aod}（息屏显示 / 锁屏前景）进程的装配。
 *
 * <p>为什么要扩到这个进程：1.0.5 的实测证据是——壁纸进程里纹理通道命中
 * （底层压暗有效），但 {@code GLES20.glShaderSource} 与 {@code glDrawArrays}
 * 的调用数都是 0，系统压暗（{@code updateMaskLayerStatus}）开了也不影响景深顶层。
 * 也就是说<b>顶层根本不在壁纸进程里画</b>。
 *
 * <p>已有第三方模块通过 hook 该进程来「忽略景深遮挡校验」，说明这里的逻辑
 * <b>在 Java 层</b>（否则 hook 无从下手），这才有继续做的可能。
 *
 * <p>本版只做<b>观测</b>：探针采集进程库/类/纹理计数，默认不改任何像素
 * （{@link TextureDimHook#setApplyDim} 置 false）。盲压会把息屏时钟一起压暗，
 * 必须先用 {@link DimConfig#K_PROBE} 的数据确认「顶层确实在这里、且走位图上传」，
 * 再打开 {@link DimConfig#K_AOD_DIM} 动手。
 */
final class AodHooks {

    private static volatile Application sApp;
    private static volatile boolean sWatching = false;

    private AodHooks() {
    }

    static void install(XposedInterface xp, ClassLoader cl) {
        Probe.install(xp, cl);
        TextureDimHook.install(xp, cl);
        // 默认只观测。确认归属后才由配置打开
        TextureDimHook.setApplyDim(false);
        hookAttach(xp);
        // 兜底：少数 ROM 的 Application 直接调 attachBaseContext 之外的重载，
        // 或 attachBaseContext 被内联；onCreate 一定会走到，重复调用由 onReady 判重挡住。
        hookOnCreate(xp);
    }

    private static void hookOnCreate(XposedInterface xp) {
        try {
            Method m = Application.class.getDeclaredMethod("onCreate");
            xp.hook(m).intercept(chain -> {
                Object r = chain.proceed();
                Object self = chain.getThisObject();
                if (self instanceof Application) {
                    try {
                        onReady((Application) self);
                    } catch (Throwable t) {
                        MainHook.logError("AodHooks: init in onCreate failed", t);
                    }
                }
                return r;
            });
        } catch (Throwable t) {
            MainHook.logError("AodHooks: hook onCreate failed", t);
        }
    }

    /**
     * hook {@code Application.attachBaseContext} 而不是 {@code onCreate}：
     * 前者所有 Application 都必然经过且更早（渲染器创建之前），
     * 后者可能被子类覆盖且不调 super。
     */
    private static void hookAttach(XposedInterface xp) {
        try {
            Method m = Application.class.getDeclaredMethod("attachBaseContext", Context.class);
            xp.hook(m).intercept(chain -> {
                Object r = chain.proceed();
                Object self = chain.getThisObject();
                if (self instanceof Application) {
                    try {
                        onReady((Application) self);
                    } catch (Throwable t) {
                        MainHook.logError("AodHooks: init failed", t);
                    }
                }
                return r;
            });
            MainHook.log("AodHooks: hook Application.attachBaseContext OK");
        } catch (Throwable t) {
            MainHook.logError("AodHooks: hook attachBaseContext failed", t);
        }
    }

    private static void onReady(Application app) {
        if (sApp != null) {
            return;
        }
        sApp = app;
        String proc;
        try {
            proc = app.getProcessName();
        } catch (Throwable t) {
            proc = MainHook.AOD_PKG;
        }
        HostApp.set(app, MainHook.AOD_PKG, proc);
        DimController.init(app);
        boolean apply = applyDim(app);
        TextureDimHook.setApplyDim(apply);
        MainHook.log("AodHooks: ready proc=" + proc + " applyDim=" + apply);
        Probe.publish(app, MainHook.AOD_PKG);
        watchConfig(app);
    }

    private static boolean applyDim(Context ctx) {
        try {
            return Settings.Secure.getInt(ctx.getContentResolver(), DimConfig.K_AOD_DIM, 0) == 1;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void watchConfig(Application app) {
        if (sWatching) {
            return;
        }
        sWatching = true;
        try {
            app.registerComponentCallbacks(new ComponentCallbacks() {
                @Override
                public void onConfigurationChanged(Configuration newConfig) {
                    DimController.onConfigurationChanged(newConfig);
                }

                @Override
                public void onLowMemory() {
                    TextureDimHook.trimCache();
                }
            });
            DimConfig.register(app.getContentResolver(), () -> {
                DimController.notifyConfigChanged(app.getContentResolver());
                TextureDimHook.setApplyDim(applyDim(app));
                Probe.publish(app, MainHook.AOD_PKG);
            });
            // K_AOD_DIM 不放进 DimConfig.register：那个观察者壁纸进程也在用，
            // 一旦壁纸进程也收到通知就会白白多跑一轮重载判定（甚至重启）。
            // 这个键只有本进程关心，单独监听。
            app.getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(DimConfig.K_AOD_DIM), false,
                    new android.database.ContentObserver(new android.os.Handler(
                            android.os.Looper.getMainLooper())) {
                        @Override
                        public void onChange(boolean selfChange) {
                            boolean on = applyDim(app);
                            TextureDimHook.setApplyDim(on);
                            MainHook.log("AodHooks: applyDim -> " + on);
                        }
                    });
            MainHook.log("AodHooks: config watcher registered");
        } catch (Throwable t) {
            MainHook.logError("AodHooks: register watcher failed", t);
        }
    }
}

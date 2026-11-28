package com.hyperautodim.hook;

import android.app.Application;
import android.content.ComponentCallbacks;
import android.content.Context;
import android.content.res.Configuration;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * {@code com.android.systemui} 进程的装配：只做锁屏景深前景层压暗。
 *
 * <p>为什么作用域必须加这个进程：景深的两层不是壁纸窗口里的图层。
 * {@code KeyguardDepthInteractor} 在 SystemUI 里 new 出两个 {@code TextureView}，
 * 绑定 {@code SurfaceTexture} 后把 Surface 交给壁纸进程的 native 播放器写帧，
 * 画面最终由 <b>SystemUI 窗口</b>合成。壁纸侧三条通道（纹理 / 着色器 / 壁纸 dim）
 * 都在这条链路之外，无论怎么调都压不到——这就是「底层暗、顶层不暗」的根因。
 *
 * <p>注入点在 {@link KeyguardDepthDimHook}：给那两个 TextureView 追加一层
 * {@code RenderEffect} 颜色矩阵。SystemUI 是整机 UI 宿主，本类只挂两个无参方法，
 * 全部 fail-soft，任何异常都退回原生表现。
 */
final class SystemUiHooks {

    private static volatile Application sApp;
    private static volatile boolean sWatching = false;

    private SystemUiHooks() {
    }

    static void install(XposedInterface xp, ClassLoader cl) {
        // 景深层注入本身（内部带 5s/20s 重试，等 keyguard 类初始化）
        KeyguardDepthDimHook.install(xp, cl);
        hookAttach(xp);
        hookOnCreate(xp);
    }

    /**
     * hook {@code Application.attachBaseContext}：所有 Application 必然经过且最早，
     * 能赶在锁屏渲染器创建之前完成配置读取。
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
                        MainHook.logError("SystemUiHooks: init failed", t);
                    }
                }
                return r;
            });
            MainHook.log("SystemUiHooks: hook Application.attachBaseContext OK");
        } catch (Throwable t) {
            MainHook.logError("SystemUiHooks: hook attachBaseContext failed", t);
        }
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
                        MainHook.logError("SystemUiHooks: init in onCreate failed", t);
                    }
                }
                return r;
            });
        } catch (Throwable t) {
            // 不致命：attachBaseContext 通常已经先到
            MainHook.log("SystemUiHooks: hook onCreate skipped (" + t.getMessage() + ")");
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
            proc = MainHook.SYSTEMUI_PKG;
        }
        HostApp.set(app, MainHook.SYSTEMUI_PKG, proc);
        DimController.init(app);
        MainHook.log("SystemUiHooks: ready proc=" + proc
                + " keyguardDim=" + DimController.config().keyguardDim);
        watchConfig(app);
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
                    // 深浅色切换：DimController 内部会顺带刷新景深层
                    DimController.onConfigurationChanged(newConfig);
                }

                @Override
                public void onLowMemory() {
                    // 景深层不缓存位图，无需处理
                }
            });
            DimConfig.register(app.getContentResolver(), () -> {
                DimController.notifyConfigChanged(app.getContentResolver());
                MainHook.log("SystemUiHooks: config changed, keyguardDim="
                        + DimController.config().keyguardDim
                        + " k=" + DimController.effectiveRatio());
            });
            MainHook.log("SystemUiHooks: config watcher registered");
        } catch (Throwable t) {
            MainHook.logError("SystemUiHooks: register watcher failed", t);
        }
    }
}

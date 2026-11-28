package com.hyperautodim.hook;

import android.app.Application;

/**
 * 当前作用域进程的宿主 Context 与身份。
 *
 * <p>为什么单独抽出来：1.0.6 起作用域不止 {@code com.miui.miwallpaper}，
 * 各 Hook 组件（纹理、着色器、探针）都要取 Context，不能再绑定到壁纸进程专用的
 * {@link WallpaperHooks}。
 */
final class HostApp {

    private static volatile Application sApp;
    private static volatile String sPkg = "";
    private static volatile String sProc = "";

    private HostApp() {
    }

    static void set(Application app, String pkg, String proc) {
        sApp = app;
        sPkg = pkg == null ? "" : pkg;
        sProc = proc == null ? "" : proc;
    }

    static Application app() {
        return sApp;
    }

    static String pkg() {
        return sPkg;
    }

    static String proc() {
        return sProc;
    }

    /** 当前进程是否是壁纸进程（完整压暗链路只在该进程装配） */
    static boolean isWallpaper() {
        return MainHook.WALLPAPER_PKG.equals(sPkg);
    }
}

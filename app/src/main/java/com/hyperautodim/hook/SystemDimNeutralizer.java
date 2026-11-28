package com.hyperautodim.hook;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 关掉系统自带压暗，把「亮度控制权」收回到本模块。
 *
 * <p>逆向结论（依据 HyperOS3ScrollSetter 的 AntiDarkenCompensator 与 WallpaperHostHook）：
 * 压暗发生在 {@code com.miui.miwallpaper} 进程的 OpenGL 片元着色器里，由两个 uniform 驱动：
 * <ul>
 *   <li>{@code uDarkMode}：轻量 tint，来源 {@code WallpaperServiceController.E(int)}
 *       / OS4 新版 {@code F(int)}；</li>
 *   <li>{@code uDarken}：强压暗，来源 {@code m(int)} / OS4 新版 {@code n(int)}，
 *       依据 WallpaperColors 的 dark hint。</li>
 * </ul>
 * 二者最终汇聚到同一入口
 * {@code com.miui.miwallpaper.opengl.ordinary.AnimImageGLProgram.updateMaskLayerStatus(boolean, boolean)}
 * ——桌面与锁屏两个渲染器都走这里，且该签名在 OS3 / OS4 / 7.1.3-ALPHA 三代保持不变。
 *
 * <p>所以只需要这一个汇聚点：强制两参为 false，着色器即恒输出原色。
 * 我们再用纹理层的 {@link TextureDimHook} 施加用户设定的比例，
 * 避免「系统固定公式 × 我们的系数」两层叠加导致比例不可控。
 *
 * <p>刻意 <b>不</b> hook {@code getIsDarkWallpaperColor} / {@code getWallpaperIsDark}：
 * 那两个方法除了喂着色器，还可能被壁纸 APP 内部用来决定图标/文字配色，
 * 一并改掉会带来额外副作用。只在汇聚点兜不住时才启用它们作为备份。
 */
final class SystemDimNeutralizer {

    private SystemDimNeutralizer() {
    }

    /** @return 是否至少挂上一个汇聚点 hook */
    static boolean install(XposedInterface xp, ClassLoader cl) {
        boolean maskOk = hookMaskLayerStatus(xp, cl);
        if (maskOk) {
            return true;
        }
        MainHook.log("SystemDimNeutralizer: updateMaskLayerStatus unavailable, trying controller fallbacks");
        boolean a = hookControllerFlag(xp, cl, "getIsDarkWallpaperColor");
        boolean b = hookControllerFlag(xp, cl, "getWallpaperIsDark");
        boolean c = hookControllerFlag(xp, cl, "F");
        boolean d = hookControllerFlag(xp, cl, "n");
        return a || b || c || d;
    }

    private static boolean hookMaskLayerStatus(XposedInterface xp, ClassLoader cl) {
        Class<?> program = XReflect.findClass(
                "com.miui.miwallpaper.opengl.ordinary.AnimImageGLProgram", cl);
        Method m = XReflect.findMethodExact(program, "updateMaskLayerStatus",
                boolean.class, boolean.class);
        // 签名漂移时退回按参数个数 + 全 boolean 匹配
        if (m == null && program != null) {
            try {
                for (Method cand : program.getDeclaredMethods()) {
                    if (cand.getParameterCount() != 2) {
                        continue;
                    }
                    Class<?>[] p = cand.getParameterTypes();
                    if (p[0] == boolean.class && p[1] == boolean.class) {
                        m = cand;
                        m.setAccessible(true);
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (m == null) {
            MainHook.log("SystemDimNeutralizer: AnimImageGLProgram.updateMaskLayerStatus not found");
            return false;
        }
        try {
            final Method target = m;
            xp.hook(target).intercept(chain -> {
                DimConfig c = DimController.config();
                // keepSystemDim：让系统压暗照常生效，顶层（景深主体）才不会比原生更亮
                if (c.enabled && !c.keepSystemDim) {
                    // uDarken=0, uDarkMode=0 → 着色器输出原色
                    return chain.proceed(new Object[]{false, false});
                }
                return chain.proceed();
            });
            MainHook.log("SystemDimNeutralizer: hook " + target.getName()
                    + "(boolean,boolean) OK");
            return true;
        } catch (Throwable t) {
            MainHook.logError("SystemDimNeutralizer: hook maskLayerStatus failed", t);
            return false;
        }
    }

    /** 备份路径：WallpaperServiceController 上的若干 int→boolean 标志方法，统一返回 false */
    private static boolean hookControllerFlag(XposedInterface xp, ClassLoader cl, String name) {
        Class<?> ctrl = XReflect.findClass(
                "com.miui.miwallpaper.manager.WallpaperServiceController", cl);
        Method m = XReflect.findMethodExact(ctrl, name, int.class);
        if (m == null) {
            return false;
        }
        try {
            xp.hook(m).intercept(chain -> {
                DimConfig c = DimController.config();
                return (c.enabled && !c.keepSystemDim) ? false : chain.proceed();
            });
            MainHook.log("SystemDimNeutralizer: hook " + name + "(int) -> false OK (fallback)");
            return true;
        } catch (Throwable t) {
            MainHook.logError("SystemDimNeutralizer: hook " + name + " failed", t);
            return false;
        }
    }
}

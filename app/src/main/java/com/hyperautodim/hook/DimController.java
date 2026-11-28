package com.hyperautodim.hook;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.Looper;

/**
 * 压暗状态中枢。宿主进程内唯一持有“当前应使用的亮度系数”，
 * 由两条输入驱动：
 * <ol>
 *   <li>Configuration（uiMode）变化 —— 深/浅色切换；</li>
 *   <li>Settings.Secure 配置变化 —— 用户改了比例或开关。</li>
 * </ol>
 * 任一路径都只做一件事：重算 {@link #ratio()}，若与上一版不同则
 * {@code generation++}，让纹理侧缓存失效并触发一次重载。
 */
public final class DimController {

    /** 纹理缓存的版本号：每次比例变化 +1，纹理 Hook 据此判断是否需要重新压暗 */
    private static volatile int sGeneration = 1;

    private static volatile DimConfig sConfig = DimConfig.defaults();
    private static volatile boolean sNight = false;
    private static volatile ContentResolver sCr;
    /** 宿主 Context：深浅色必须实时从它读，不能只信 onConfigurationChanged 的事件参数 */
    private static volatile Context sContext;
    private static volatile OnRatioChanged sListener;

    private DimController() {
    }

    interface OnRatioChanged {
        /** 深/浅色或比例发生变化，需要让引擎重新出图 */
        void onRatioChanged(boolean night, float ratio);
    }

    static void init(Context context) {
        if (context == null) {
            return;
        }
        sContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        sCr = sContext.getContentResolver();
        sConfig = DimConfig.load(sCr);
        sNight = currentNight();
    }

    /** 从宿主 Context 实时读取当前深浅色（不依赖任何事件参数） */
    static boolean currentNight() {
        Context ctx = sContext;
        if (ctx != null) {
            try {
                return isNight(ctx.getResources().getConfiguration());
            } catch (Throwable t) {
                return sNight;
            }
        }
        return sNight;
    }

    /**
     * hook 触发时同步一次深浅色。SystemUI 侧的 ComponentCallbacks 事件可能丢失，
     * 但宿主方法（updateRenderEffect / updateDeductedImageView）在切模式后仍会被调，
     * 借这个时机把 sNight 拉回当前真实值，浅色模式就不会残留压暗。
     */
    static void syncNightNow() {
        boolean night = currentNight();
        if (night != sNight) {
            sNight = night;
        }
    }

    static void notifyConfigChanged(ContentResolver cr) {
        if (cr == null) {
            return;
        }
        sCr = cr;
        sConfig = DimConfig.load(cr);
        // 系统切深浅色会写 Secure 的 ui_night_mode 并派发配置变化，
        // 但 SystemUI 侧的 ComponentCallbacks 未必送达（实测有丢失）。
        // 这里从 Context 实时重读一次，避免 sNight 停留在旧值导致浅色残留压暗。
        boolean night = currentNight();
        if (night != sNight) {
            sNight = night;
        }
        // 配置本身变了（例如关闭模块）也要让纹理失效
        sGeneration++;
        DimLayerHook.refresh();
        // 比例/开关变化：SystemUI 里的景深层也要跟着换
        KeyguardDepthDimHook.refresh();
    }

    static void onConfigurationChanged(Configuration newConfig) {
        boolean night = isNight(newConfig);
        if (night == sNight) {
            return;
        }
        sNight = night;
        sGeneration++;
        // 下面两条通道改的都是合成参数，不需要引擎重新出图，这里直接刷新即可
        DimLayerHook.refresh();
        KeyguardDepthDimHook.refresh();
        OnRatioChanged l = sListener;
        if (l != null) {
            l.onRatioChanged(night, effectiveRatio());
        }
    }

    static void setListener(OnRatioChanged listener) {
        sListener = listener;
    }

    static int generation() {
        return sGeneration;
    }

    static DimConfig config() {
        return sConfig;
    }

    static boolean isNight() {
        return sNight;
    }

    /**
     * 当前生效亮度系数。1.0 = 原图，0.7 = 压到 70%。
     * 模块关闭时恒为 1.0（等于完全不干预）。
     */
    static float effectiveRatio() {
        DimConfig c = sConfig;
        if (!c.enabled) {
            return 1f;
        }
        float r = sNight ? c.darkRatio : c.lightRatio;
        return Math.max(DimConfig.MIN_RATIO, Math.min(1f, r));
    }

    /** 是否需要执行压暗（等于 1 时直接跳过，省掉一次整图拷贝） */
    static boolean shouldDim() {
        return effectiveRatio() < 0.999f;
    }

    /**
     * 纹理通道是否必须撒手，把压暗完全让给着色器通道。
     *
     * <p>两条通道必须互斥，否则同一个系数会被乘两次（0.7×0.7=0.49）。
     * 但「互斥」不能只看用户开关：如果着色器通道实际上没命中（引擎在 native 层
     * 渲染，Java 层 GLES20 一次都没被调用），撒手就等于<b>彻底不压暗</b>。
     * 所以额外要求 {@link ShaderDimHook#confirmed()}——只有在着色器通道
     * 真的设过 uniform 之后，纹理通道才退出。
     */
    static boolean useShaderOnly() {
        return ShaderDimHook.requested() && ShaderDimHook.confirmed();
    }

    /**
     * 是否走图层 dim 通道。
     *
     * <p>与位图通道互斥：dim 已经按 {@code 1-ratio} 叠了黑，位图再乘一次就成了平方。
     * 与着色器通道同理互斥。
     */
    static boolean useDimLayer() {
        return sConfig.enabled && sConfig.dimLayer;
    }

    /**
     * 「生效指纹」：把影响最终像素的组合（开关 / 比例 / 曲线）压成一个 long。
     * 只比较比例会漏掉「只改了曲线」这种情形——比例没变但出图结果变了，
     * 仍然需要让引擎重新出图。
     */
    static long fingerprint() {
        DimConfig c = sConfig;
        long f = c.enabled ? 1L : 0L;
        f = f * 31 + Float.floatToIntBits(effectiveRatio());
        f = f * 31 + (c.softCurve ? 1 : 0);
        f = f * 31 + (useShaderOnly() ? 1 : 0);
        f = f * 31 + (c.keepSystemDim ? 1 : 0);
        f = f * 31 + (c.dimLayer ? 1 : 0);
        f = f * 31 + (c.keyguardDim ? 1 : 0);
        return f;
    }

    private static boolean isNight(Configuration cfg) {
        return cfg != null
                && (cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    /** 延时到主线程执行（宿主 Hook 常在 GL 线程被调用，不能直接碰 UI 相关锁） */
    static void post(Runnable r, long delayMs) {
        new Handler(Looper.getMainLooper()).postDelayed(r, delayMs);
    }
}

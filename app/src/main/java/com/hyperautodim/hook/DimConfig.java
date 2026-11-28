package com.hyperautodim.hook;

import android.content.ContentResolver;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

/**
 * 模块配置。存储位置为 {@link Settings.Secure}，原因：
 * <ul>
 *   <li>宿主进程 com.miui.miwallpaper 是系统应用，可读写 Secure 设置；</li>
 *   <li>配置跨重启持久，且 {@link ContentObserver} 能立即感知变更，
 *       无需在 app 与宿主进程之间维持广播通道；</li>
 *   <li>模块 app 侧用 root shell {@code settings put} 写入（LSPosed 环境必然有 root）。</li>
 * </ul>
 */
public final class DimConfig {

    public static final String K_ENABLED = "hyperautodim_enabled";
    public static final String K_DARK = "hyperautodim_ratio_dark";
    public static final String K_LIGHT = "hyperautodim_ratio_light";
    public static final String K_SOFT = "hyperautodim_soft_curve";
    public static final String K_FORCE_RESTART = "hyperautodim_force_restart";
    /** 着色器通道：纹理通道遇到硬件位图（景深顶层）时自动置 1，也可手动开启 */
    public static final String K_SHADER_ONLY = "hyperautodim_shader_only";
    /** 保留系统自带压暗：顶层（景深主体）不再被我们"提亮"，代价是底层会叠加系统系数 */
    public static final String K_KEEP_SYSTEM = "hyperautodim_keep_system_dim";
    /**
     * 图层压暗：改用 {@code WallpaperService.Engine} 的 dim 在合成阶段压暗。
     * 与位图通道互斥，开启后位图通道不再压暗。
     */
    public static final String K_DIM_LAYER = "hyperautodim_dim_layer";
    /**
     * 锁屏景深前景层压暗：作用于 {@code com.android.systemui} 里承载景深的两个 TextureView。
     *
     * <p>与壁纸侧三条通道互不干扰——那几条碰不到 SystemUI 窗口里的图层。
     * 默认开启，因为这是「顶层也要变暗」这个需求本身。
     */
    public static final String K_KEYGUARD_DIM = "hyperautodim_keyguard_dim";
    /** SystemUI 进程写入的景深层状态（{@code ok@2+1} = 2 个渲染器 + 1 个 ImageView） */
    public static final String K_KEYGUARD_STATUS = "hyperautodim_keyguard_status";
    /** 模块写、app 读的运行状态（诊断用，格式见 {@link VersionGuard#buildStatus}） */
    public static final String K_STATUS = "hyperautodim_status";
    /** 模块写、app 读的进程探针结果（定位景深顶层归属，格式见 {@link Probe}） */
    public static final String K_PROBE = "hyperautodim_probe";
    /** 模块写、app 读的目标类解剖结果（结构 + 调用记录，见 {@link ClassProbe}） */
    public static final String K_CLASSDUMP = "hyperautodim_classdump";
    /**
     * 是否也在 {@code com.miui.aod} 进程里执行压暗。默认 0（只探针不压）：
     * 该进程同时负责息屏显示，盲压会把息屏时钟一起压暗，需先确认归属再打开。
     */
    public static final String K_AOD_DIM = "hyperautodim_aod_dim";

    public static final float DEFAULT_DARK = 0.70f;
    public static final float DEFAULT_LIGHT = 1.00f;
    /** 允许的亮度下限：再低就完全看不清壁纸了 */
    public static final float MIN_RATIO = 0.20f;

    public final boolean enabled;
    public final float darkRatio;
    public final float lightRatio;
    /** 软曲线：高光端精确落在设定值，阴影端抬一点，避免暗部压成纯黑 */
    public final boolean softCurve;
    /** 切换深浅色后若引擎未重新上传纹理，是否允许重启壁纸进程兜底 */
    public final boolean forceRestart;
    /** 只走着色器通道：压暗作用在绘制输出上，可覆盖硬件位图（景深顶层） */
    public final boolean shaderOnly;
    /**
     * 保留系统自带压暗，不强制关闭。
     *
     * <p>为什么需要：系统压暗作用在着色器输出上，桌面/锁屏<b>两层都吃</b>（约 0.9）。
     * 我们把它关掉后自己只压底层，结果是顶层从 0.9 变成 1.0——<b>比不装模块还亮</b>。
     * 打开本项后顶层回到系统压暗水平，底层则是「系统 × 我们的系数」叠加。
     */
    public final boolean keepSystemDim;
    /** 改用合成层的 dim 压暗（整层生效，不需要引擎重新出图） */
    public final boolean dimLayer;
    /** 锁屏景深前景层压暗（SystemUI 侧 RenderEffect 通道） */
    public final boolean keyguardDim;

    private DimConfig(boolean enabled, float dark, float light, boolean soft,
                      boolean forceRestart, boolean shaderOnly, boolean keepSystemDim,
                      boolean dimLayer, boolean keyguardDim) {
        this.enabled = enabled;
        this.darkRatio = clamp(dark);
        this.lightRatio = clamp(light);
        this.softCurve = soft;
        this.forceRestart = forceRestart;
        this.shaderOnly = shaderOnly;
        this.keepSystemDim = keepSystemDim;
        this.dimLayer = dimLayer;
        this.keyguardDim = keyguardDim;
    }

    static DimConfig defaults() {
        return new DimConfig(false, DEFAULT_DARK, DEFAULT_LIGHT, true, true, false, false,
                false, true);
    }

    static DimConfig load(ContentResolver cr) {
        if (cr == null) {
            return defaults();
        }
        try {
            int enabled = Settings.Secure.getInt(cr, K_ENABLED, 0);
            float dark = getFloat(cr, K_DARK, DEFAULT_DARK);
            float light = getFloat(cr, K_LIGHT, DEFAULT_LIGHT);
            int soft = Settings.Secure.getInt(cr, K_SOFT, 1);
            int restart = Settings.Secure.getInt(cr, K_FORCE_RESTART, 1);
            int shaderOnly = Settings.Secure.getInt(cr, K_SHADER_ONLY, 0);
            int keepSystem = Settings.Secure.getInt(cr, K_KEEP_SYSTEM, 0);
            int dimLayer = Settings.Secure.getInt(cr, K_DIM_LAYER, 0);
            // 默认 1：这是用户的核心诉求（景深顶层也要暗），关掉即完全退回原生
            int keyguardDim = Settings.Secure.getInt(cr, K_KEYGUARD_DIM, 1);
            return new DimConfig(enabled == 1, dark, light, soft == 1, restart == 1,
                    shaderOnly == 1, keepSystem == 1, dimLayer == 1, keyguardDim == 1);
        } catch (Throwable t) {
            return defaults();
        }
    }

    private static float getFloat(ContentResolver cr, String key, float def) {
        try {
            String raw = Settings.Secure.getString(cr, key);
            if (raw == null || raw.isEmpty()) {
                return def;
            }
            return Float.parseFloat(raw);
        } catch (Throwable t) {
            return def;
        }
    }

    private static float clamp(float v) {
        if (Float.isNaN(v)) {
            return DEFAULT_DARK;
        }
        return Math.max(MIN_RATIO, Math.min(1f, v));
    }

    static ContentObserver register(final ContentResolver cr, final Runnable onChange) {
        ContentObserver observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                if (onChange != null) {
                    onChange.run();
                }
            }
        };
        try {
            cr.registerContentObserver(Settings.Secure.getUriFor(K_ENABLED), false, observer);
            cr.registerContentObserver(Settings.Secure.getUriFor(K_DARK), false, observer);
            cr.registerContentObserver(Settings.Secure.getUriFor(K_LIGHT), false, observer);
            cr.registerContentObserver(Settings.Secure.getUriFor(K_SOFT), false, observer);
            cr.registerContentObserver(Settings.Secure.getUriFor(K_FORCE_RESTART), false, observer);
            cr.registerContentObserver(Settings.Secure.getUriFor(K_SHADER_ONLY), false, observer);
            cr.registerContentObserver(Settings.Secure.getUriFor(K_KEEP_SYSTEM), false, observer);
            cr.registerContentObserver(Settings.Secure.getUriFor(K_DIM_LAYER), false, observer);
            cr.registerContentObserver(Settings.Secure.getUriFor(K_KEYGUARD_DIM), false, observer);
            // 系统深浅色开关：切深浅色时 SystemUI 的 ComponentCallbacks 未必送达，
            // 监听它可让 observer 兜底触发一次，实时重读 Configuration。
            cr.registerContentObserver(Settings.Secure.getUriFor("ui_night_mode"), false, observer);
        } catch (Throwable ignored) {
        }
        return observer;
    }
}

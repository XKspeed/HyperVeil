package com.hyperautodim.hook;

import android.app.Application;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.Looper;

/**
 * 深浅色切换 / 比例变化后，让壁纸引擎重新出一张纹理。
 *
 * <p>问题的来源：系统原生压暗是着色器 uniform，切换 uiMode 时引擎只改 uniform、
 * <b>不会</b>重新上传位图。而我们把压暗做在位图上，因此必须让引擎重传一次。
 *
 * <p>2026-11-28 实测（Xiaomi 2211133C / 7.1.5-ALPHA）暴露了两个事实：
 * <ol>
 *   <li>引擎<b>不会</b>因为配置变化而重传纹理——43 秒内 6 次配置变更，
 *       7 次 nudge 只有 1 次成功（14%）；</li>
 *   <li>因此常见路径是「重启进程」，而每次重启都会让桌面黑一下。</li>
 * </ol>
 * 所以策略调整为：<b>多给引擎几次机会，但严格限制重启频率</b>。
 * 宁可让某次调整晚一点生效（下次自然重载时一并生效），也不要连续杀进程。
 *
 * <p>四级兜底，全部 fail-soft：
 * <ol>
 *   <li><b>等</b>：很多机型收到 {@code onConfigurationChanged} 后会自己重建渲染器；</li>
 *   <li><b>催</b>：主动调用 {@link Application#onConfigurationChanged}，
 *       等价于把同一事件再喂给壁纸 APP 一次，走它自己的重载逻辑；</li>
 *   <li><b>再催</b>：再来一次。实测第二次命中率更高——引擎的重建往往要等上一帧画完；</li>
 *   <li><b>重启</b>：仍无新纹理，且用户允许时，结束壁纸进程。
 *       由系统按需拉起，进程启动时读到的就是新配置。代价是短暂黑屏，
 *       因此加了 {@link #RESTART_COOLDOWN_MS} 冷却，连续调整只重启一次。</li>
 * </ol>
 */
final class ReloadTrigger {

    /** 首次等待：给引擎自己重建渲染器的机会 */
    private static final long WAIT_FIRST_MS = 1200L;
    /** 每次 nudge 之后的等待 */
    private static final long WAIT_AFTER_NUDGE_MS = 1500L;
    /** nudge 次数上限 */
    private static final int MAX_NUDGES = 2;
    /**
     * 两次重启之间的最小间隔。
     *
     * <p>实测用户常会连续调几次亮度，若每次失败都重启，等于反复黑屏。
     * 冷却期内跳过重启，让下一次成功重载（或下一次冷却结束后的重启）一并生效。
     */
    private static final long RESTART_COOLDOWN_MS = 8000L;

    private static volatile Application sApp;
    private static volatile long sLastRestartAt = 0L;
    private static final Handler sHandler = new Handler(Looper.getMainLooper());

    private ReloadTrigger() {
    }

    static void attach(Application app) {
        sApp = app;
    }

    /** 比例变化（深/浅色切换或用户改配置）后调用 */
    static void onRatioChanged(boolean night, float ratio) {
        MainHook.log("ReloadTrigger: ratio changed -> night=" + night + " k=" + ratio
                + " gen=" + DimController.generation());
        // 图层 dim 通道改的是合成参数，画面立刻变，根本不需要引擎重新出图——
        // 这正好绕开了「每次调亮度都要重启壁纸进程」这个老问题。
        if (DimController.useDimLayer()) {
            DimLayerHook.refresh();
            return;
        }
        sHandler.postDelayed(ReloadTrigger::firstCheck, WAIT_FIRST_MS);
    }

    private static void firstCheck() {
        if (alreadyReuploaded()) {
            MainHook.log("ReloadTrigger: engine already re-uploaded, nothing to do");
            return;
        }
        nudgeAndWait(1);
    }

    private static void nudgeAndWait(int round) {
        nudge();
        sHandler.postDelayed(() -> {
            if (alreadyReuploaded()) {
                MainHook.log("ReloadTrigger: re-uploaded after nudge #" + round);
                return;
            }
            if (round < MAX_NUDGES) {
                nudgeAndWait(round + 1);
                return;
            }
            if (DimController.useDimLayer()) {
                MainHook.log("ReloadTrigger: dim layer active, skip restart");
                return;
            }
            MainHook.log("ReloadTrigger: engine did not re-upload after "
                    + MAX_NUDGES + " nudges");
            restartWallpaperProcess();
        }, WAIT_AFTER_NUDGE_MS);
    }

    /**
     * 是否已经有「不低于当前代号」的纹理上传。
     *
     * <p>每次都重新取 {@link DimController#generation()}：等待期间用户可能又改了一次，
     * 用旧代号判断会把「已经按新配置重传」误判成「还没重传」。
     */
    private static boolean alreadyReuploaded() {
        return TextureDimHook.lastUploadGen() >= DimController.generation();
    }

    private static void nudge() {
        Application app = sApp;
        if (app == null) {
            return;
        }
        try {
            Configuration cfg = app.getResources().getConfiguration();
            app.onConfigurationChanged(cfg);
            MainHook.log("ReloadTrigger: nudged Application.onConfigurationChanged");
        } catch (Throwable t) {
            MainHook.logError("ReloadTrigger: nudge failed", t);
        }
    }

    private static void restartWallpaperProcess() {
        if (!DimController.config().forceRestart) {
            MainHook.log("ReloadTrigger: force_restart disabled, waiting for next natural reload");
            return;
        }
        long now = System.currentTimeMillis();
        long since = now - sLastRestartAt;
        if (sLastRestartAt != 0L && since < RESTART_COOLDOWN_MS) {
            MainHook.log("ReloadTrigger: restart skipped, cooldown "
                    + (RESTART_COOLDOWN_MS - since) + "ms left");
            return;
        }
        try {
            sLastRestartAt = now;
            MainHook.log("ReloadTrigger: restarting wallpaper process to apply new ratio");
            android.os.Process.killProcess(android.os.Process.myPid());
        } catch (Throwable t) {
            MainHook.logError("ReloadTrigger: restart failed", t);
        }
    }
}

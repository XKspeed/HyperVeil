package com.hyperautodim.hook;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.provider.Settings;

import java.security.MessageDigest;

/**
 * 版本 / 签名探测，只为「不炸」服务，不为「防破解」。
 *
 * <p>目标：HyperOS 桌面或壁纸 APP 升级后，混淆名、类结构都可能变。
 * 本类的职责是把这些变化变成一条可读日志 + 一个降级标志，而不是让模块硬崩。
 * 所有 Hook 本身已经 fail-soft（找不到目标就跳过），这里再补一层：
 * 若探测到的签名不在已知白名单内，只标记 {@code known=false} 继续运行，
 * 由用户界面的状态栏提示「当前为未知版本，功能可能不完整」。
 */
final class VersionGuard {

    private static final String WALLPAPER_PKG = "com.miui.miwallpaper";

    /**
     * 已知可用的壁纸 APP 签名 SHA-256 前缀。
     * 首次在现场机型上跑通后，把 {@code hyperautodim_status} 里的 sig 值追加到这里。
     * 留空表示「不做签名门禁，仅记录」。
     */
    private static final String[] KNOWN_SIG_PREFIXES = new String[]{
            // 2026-11-28 实测：Xiaomi 2211133C / OS4.0.29.0.XEOCNXM
            //   miwallpaper 7.1.5-ALPHA-09222023 (500715000)
            "c9009d01",
    };

    static String sVersionName = "?";
    static long sVersionCode = -1L;
    static String sSig = "?";
    static boolean sKnownVersion = false;

    private VersionGuard() {
    }

    static void inspect(Context ctx) {
        if (ctx == null) {
            return;
        }
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(WALLPAPER_PKG,
                    PackageManager.GET_SIGNING_CERTIFICATES);
            sVersionName = pi.versionName == null ? "?" : pi.versionName;
            sVersionCode = pi.getLongVersionCode();
            sSig = sha256(pi);
            sKnownVersion = matchKnown(sSig);
            MainHook.log("VersionGuard: miwallpaper " + sVersionName
                    + " (" + sVersionCode + ") sig=" + sSig
                    + " known=" + sKnownVersion);
        } catch (Throwable t) {
            MainHook.logError("VersionGuard: inspect failed", t);
        }
    }

    private static String sha256(PackageInfo pi) {
        try {
            Signature[] signs = pi.signingInfo != null
                    ? pi.signingInfo.getApkContentsSigners()
                    : pi.signatures;
            if (signs == null || signs.length == 0) {
                return "?";
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(signs[0].toByteArray());
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static boolean matchKnown(String sig) {
        if (sig == null || sig.length() < 8) {
            return false;
        }
        if (KNOWN_SIG_PREFIXES.length == 0) {
            return false;
        }
        for (String p : KNOWN_SIG_PREFIXES) {
            if (sig.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    /** 把运行状态写进 Settings.Secure，供模块 app 展示（宿主进程有写权限） */
    static void publish(Context ctx) {
        if (ctx == null) {
            return;
        }
        try {
            String status = "v" + BuildInfo.VERSION
                    + "|tex=" + (MainHook.sTextureHooked ? "ok" : "fail")
                    + "|shd=" + ShaderDimHook.injectedPrograms()
                    + "|draw=" + ShaderDimHook.drawCount()
                    + "|act=" + (TextureDimHook.handedOver() ? "shd" : "tex")
                    + "|req=" + (ShaderDimHook.requested() ? 1 : 0)
                    + "|mask=" + (MainHook.sMaskHooked ? "ok" : "fail")
                    + "|wp=" + sVersionName + "(" + sVersionCode + ")"
                    + "|sig=" + (sSig == null || sSig.length() < 8 ? "?" : sSig.substring(0, 8))
                    + "|known=" + (sKnownVersion ? 1 : 0)
                    + "|night=" + (DimController.isNight() ? 1 : 0)
                    + "|k=" + DimController.effectiveRatio()
                    + "|dim=" + (DimController.useDimLayer()
                            ? (DimLayerHook.ready() ? "ok" : "nofield") + "@" + DimLayerHook.engineCount()
                            : "off");
            Settings.Secure.putString(ctx.getContentResolver(), DimConfig.K_STATUS, status);
        } catch (Throwable t) {
            MainHook.logError("VersionGuard: publish status failed", t);
        }
    }
}

package com.hyperautodim.hook;

import android.graphics.Bitmap;
import android.opengl.GLUtils;

import java.lang.reflect.Method;
import java.util.List;

import io.github.libxposed.api.XposedInterface;

/**
 * 压暗注入点：壁纸位图 → GL 纹理的上传路径。
 *
 * <p>为什么选这里：HyperOS 的压暗是片元着色器里的固定公式（见 README 的逆向结论），
 * 只有「开 / 关」两档，没有比例旋钮。而 {@code GLUtils.texImage2D} 是位图进显存的
 * 唯一必经之路，且它是 <b>Android 框架 API</b>——方法签名被系统冻结，
 * 不随壁纸 APP 混淆改名或小版本升级而失效，比 hook 引擎内部混淆方法稳得多。
 *
 * <p>做法：把宿主交给 GL 的位图替换成「已按比例压暗的副本」，纹理内容即最终颜色，
 * 着色器只需退回原色输出（见 {@link SystemDimNeutralizer}），于是压暗强度完全由
 * 我们的系数决定。
 *
 * <p><b>不做 recycle</b>：位图像素自 Android 8 起由 GC 托管。此处若手工 recycle，
 * 一旦宿主把同一 Bitmap 复用到别的纹理（或 GL 侧异步持有引用），就会触发
 * native 层 use-after-free——这是壁纸类模块最典型的崩溃来源。宁可多几次分配，
 * 让 GC 回收。
 *
 * <p>缓存策略：同一位图 + 同一代号（{@link DimController#generation()}）只算一次。
 * 引擎逐帧重传纹理会命中缓存，不会每帧做整图运算。
 */
final class TextureDimHook {

    /** 最近一次纹理上传时的代号，供 {@link ReloadTrigger} 判断引擎是否真的重新出图 */
    private static volatile int sLastUploadGen = -1;
    private static volatile long sLastUploadAt = 0L;

    /** 探针用累计值：本进程上传过多少次位图、遇到多少次硬件位图 */
    private static volatile int sUploads = 0;
    private static volatile int sHardwareSkips = 0;
    private static volatile boolean sApplyDim = true;

    /**
     * 本通道是否已撒手（把压暗完全交给着色器通道）。
     *
     * <p>着色器通道据此决定要不要乘系数：只有这里为 true 才乘，否则两层都乘会
     * 变成 0.7×0.7。这个标志必须由纹理侧单方面置位，着色器侧只读——
     * 否则两边互相等对方，谁也不动。
     */
    private static volatile boolean sHandedOver = false;

    private static Bitmap sCacheSrc;
    private static int sCacheGen = -1;
    private static float sCacheK = -1f;
    private static boolean sCacheSoft;
    private static Bitmap sCacheOut;

    private TextureDimHook() {
    }

    static void install(XposedInterface xp, ClassLoader cl) {
        // texImage2D：整张上传（首次出图、尺寸变化）
        int a = hookByName(xp, "texImage2D");
        // texSubImage2D：局部更新（部分引擎换图走这条）
        int b = hookByName(xp, "texSubImage2D");
        MainHook.sTextureHooked = (a + b) > 0;
    }

    /**
     * 是否真的替换位图。{@code com.miui.aod} 进程默认只计数不压暗——
     * 该进程同时负责息屏显示，盲压会把息屏时钟一起压暗。
     */
    static void setApplyDim(boolean apply) {
        sApplyDim = apply;
    }

    /** 本进程的纹理上传次数（供探针判断该进程是否自己上传位图） */
    static int uploads() {
        return sUploads;
    }

    /** 本进程遇到的硬件位图次数（>0 说明有一层是 GPU 独占位图） */
    static int hardwareSkips() {
        return sHardwareSkips;
    }

    private static int hookByName(XposedInterface xp, String name) {
        int count = 0;
        for (Method m : GLUtils.class.getDeclaredMethods()) {
            if (!m.getName().equals(name)) {
                continue;
            }
            try {
                xp.hook(m).intercept(chain -> {
                    int idx = indexOfBitmap(chain.getArgs());
                    if (idx < 0) {
                        return chain.proceed();
                    }
                    markUpload();
                    if (!sApplyDim) {
                        // 探针模式：只计数，不替换位图（aod 里盲压会把息屏时钟一起压暗）
                        return chain.proceed();
                    }
                    Bitmap replaced = maybeDim((Bitmap) chain.getArg(idx));
                    if (replaced == null) {
                        return chain.proceed();
                    }
                    Object[] args = chain.getArgs().toArray();
                    args[idx] = replaced;
                    return chain.proceed(args);
                });
                count++;
            } catch (Throwable t) {
                MainHook.logError("hook GLUtils#" + name + " failed", t);
            }
        }
        MainHook.log("TextureDimHook: hooked " + count + " overload(s) of GLUtils#" + name);
        return count;
    }

    /**
     * 用运行时扫描代替硬编码下标：各版本重载的参数顺序有差异，
     * 但「一定有一个 Bitmap 参数」是稳定的。
     */
    private static int indexOfBitmap(List<Object> args) {
        for (int i = 0; i < args.size(); i++) {
            if (args.get(i) instanceof Bitmap) {
                return i;
            }
        }
        return -1;
    }

    /** 是否已把压暗让给着色器通道 */
    static boolean handedOver() {
        return sHandedOver;
    }

    private static synchronized Bitmap maybeDim(Bitmap src) {
        if (src == null || src.isRecycled() || !DimController.shouldDim()) {
            dropCacheLocked();
            return null;
        }
        // 已改走图层 dim 通道：位图侧撒手，否则底层会被压两次（0.7 × 0.7）
        if (DimController.useDimLayer()) {
            dropCacheLocked();
            return null;
        }
        // 已切到着色器通道：纹理层必须撒手，否则同一系数会被乘两次
        if (DimController.useShaderOnly()) {
            sHandedOver = true;
            dropCacheLocked();
            return null;
        }
        sHandedOver = false;
        // 硬件位图：像素在显存里，CPU 读不到。这一层只能交给着色器通道，
        // 景深锁屏的顶层（前景主体）通常就是这种情况。
        if (src.getConfig() == Bitmap.Config.HARDWARE) {
            sHardwareSkips++;
            MainHook.log("TextureDimHook: HARDWARE bitmap " + src.getWidth() + "x" + src.getHeight()
                    + " cannot be dimmed on CPU, handing over to shader channel");
            ShaderDimHook.onHardwareTexture(HostApp.app());
            sHandedOver = true;
            dropCacheLocked();
            return null;
        }
        int gen = DimController.generation();
        float k = DimController.effectiveRatio();
        boolean soft = DimController.config().softCurve;
        if (src == sCacheSrc && gen == sCacheGen && k == sCacheK && soft == sCacheSoft
                && sCacheOut != null && !sCacheOut.isRecycled()) {
            return sCacheOut;
        }
        Bitmap dimmed = BitmapDimmer.dim(src, k, soft);
        if (dimmed == null) {
            MainHook.log("TextureDimHook: dim failed (hardware bitmap or OOM), fallback to original");
            dropCacheLocked();
            return null;
        }
        sCacheSrc = src;
        sCacheGen = gen;
        sCacheK = k;
        sCacheSoft = soft;
        sCacheOut = dimmed;
        MainHook.log("TextureDimHook: texture re-dimmed gen=" + gen + " k=" + k
                + (soft ? " soft" : " linear"));
        return dimmed;
    }

    /** 低内存时清缓存：下次上传会重新算，代价只是一次整图运算 */
    static synchronized void trimCache() {
        dropCacheLocked();
    }

    private static void dropCacheLocked() {
        sCacheSrc = null;
        sCacheOut = null;
        sCacheGen = -1;
        sCacheK = -1f;
    }

    private static void markUpload() {
        sUploads++;
        sLastUploadGen = DimController.generation();
        sLastUploadAt = System.currentTimeMillis();
    }

    static int lastUploadGen() {
        return sLastUploadGen;
    }

    static long lastUploadAt() {
        return sLastUploadAt;
    }
}

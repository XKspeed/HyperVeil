package com.hyperautodim.hook;

import android.graphics.Bitmap;

/**
 * 压暗算法。用 256 项查找表把「系数 k」翻译成逐通道映射，
 * 主循环只做查表 + 位拼接，避免浮点运算拖慢 4K 级壁纸的一次性处理。
 *
 * <p>两种曲线：
 * <ul>
 *   <li><b>linear</b>：{@code out = in * k}，语义最好理解，但暗部会被整体压暗，
 *       夜景/暗色壁纸容易压成一片纯黑；</li>
 *   <li><b>soft</b>（默认）：{@code out = in*k + (1-k)*LIFT*(1-x)²}。
 *       高光端严格落在 k（白色仍是 k×255，比例语义不变），
 *       阴影端抬一个随 x 平方衰减的偏移量，保住暗部层次。</li>
 * </ul>
 */
final class BitmapDimmer {

    /** 阴影抬升幅度，取 5% 是肉眼几乎不可见、但能避免暗部糊死的中庸值 */
    private static final float LIFT = 0.05f;

    private BitmapDimmer() {
    }

    static int[] buildLut(float k, boolean soft) {
        int[] lut = new int[256];
        float clamped = Math.max(0f, Math.min(1f, k));
        for (int i = 0; i < 256; i++) {
            float x = i / 255f;
            float y = x * clamped;
            if (soft) {
                float shadow = 1f - x;
                y += (1f - clamped) * LIFT * shadow * shadow;
            }
            int v = Math.round(y * 255f);
            lut[i] = v < 0 ? 0 : (v > 255 ? 255 : v);
        }
        return lut;
    }

    /**
     * 返回压暗后的新位图。失败（Hardware Bitmap、OOM）返回 null，
     * 调用方应回落到原图——宁可“这一帧不压暗”，也不要让壁纸变黑。
     */
    static Bitmap dim(Bitmap src, float k, boolean soft) {
        if (src == null || k >= 0.999f) {
            return null;
        }
        Bitmap out;
        try {
            // Hardware Bitmap 不可读像素，copy 会抛 IllegalStateException，直接放弃
            out = src.copy(Bitmap.Config.ARGB_8888, true);
        } catch (Throwable t) {
            return null;
        }
        if (out == null) {
            return null;
        }
        try {
            int w = out.getWidth();
            int h = out.getHeight();
            if (w <= 0 || h <= 0) {
                return out;
            }
            int[] lut = buildLut(k, soft);
            int[] px = new int[w * h];
            out.getPixels(px, 0, w, 0, 0, w, h);
            for (int i = 0; i < px.length; i++) {
                int p = px[i];
                int a = (p >>> 24) & 0xFF;
                int r = lut[(p >>> 16) & 0xFF];
                int g = lut[(p >>> 8) & 0xFF];
                int b = lut[p & 0xFF];
                px[i] = (a << 24) | (r << 16) | (g << 8) | b;
            }
            out.setPixels(px, 0, w, 0, 0, w, h);
            return out;
        } catch (OutOfMemoryError e) {
            return null;
        } catch (Throwable t) {
            return null;
        }
    }
}

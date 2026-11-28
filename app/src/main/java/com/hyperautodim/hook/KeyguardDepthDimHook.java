package com.hyperautodim.hook;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.RenderEffect;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Looper;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * 锁屏景深前景层压暗（宿主：{@code com.android.systemui}）。
 *
 * <p>为什么必须另开一条通道：景深不是壁纸窗口里的图层。SystemUI 在
 * {@code KeyguardDepthInteractor} 里新建两个 {@link TextureView}（前景主体 + 背景视频），
 * 各自绑一个 {@code SurfaceTexture} 生成 {@code Surface}，再通过
 * {@code setLockscreenVideoSurface(background, foreground, false)} 把 Surface 交给
 * {@code com.miui.miwallpaper} 的 native 播放器（{@code FastPlayer}）往里写帧。
 *
 * <p>所以像素链路是「native 解码 → SurfaceTexture → TextureView 合成到 SystemUI 窗口」，
 * 全程不经过壁纸窗口，也不经过 Java 位图。壁纸侧的三条通道（纹理 / 着色器 / dim）
 * 都碰不到它，这就是「底层变暗、顶层不变」的真正原因。
 *
 * <p>注入点选 {@code VideoDepthSurfaceHolder#updateRenderEffect()}：这是全类中
 * <b>唯一</b>给两个 TextureView 设 {@code RenderEffect} 的地方。在 {@code proceed()}
 * 之后追加一层颜色矩阵，等于在合成前对最终画面乘一个系数，两层一起生效，
 * 且改比例时只需重设一次，不需要引擎重新出图、更不需要重启。
 *
 * <p>同时覆盖非视频的静态景深：那条路径的前景是
 * {@code KeyguardDepthInteractor.deductedImageView}（普通 ImageView + BitmapDrawable），
 * 用 {@code setColorFilter} 压暗。不能用 {@code setAlpha}——宿主自己用
 * {@code ViewProperty.TRANSITION_ALPHA} 做显隐动画，会被覆盖。
 *
 * <p>SystemUI 是整机 UI 的宿主，注入必须绝对 fail-soft：本类所有入口都包 try-catch，
 * 只读字段、只调两个 public 方法，任何环节失败都退回系统原生表现，不影响锁屏可用性。
 */
public final class KeyguardDepthDimHook {

    /** 景深渲染器持有者（MIUI 未混淆此类名，字段名也保留） */
    private static final String HOLDER_CLASS = "com.miui.keyguard.VideoDepthSurfaceHolder";
    /** 景深交互器：持有静态景深的 ImageView */
    private static final String INTERACTOR_CLASS =
            "com.android.keyguard.depth.KeyguardDepthInteractor";

    /** 已托管的渲染器 / ImageView。WeakHashMap：视图销毁后自动出列，不必手动清 */
    private static final Map<Object, Boolean> sHolders =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> sImageViews =
            Collections.synchronizedMap(new WeakHashMap<>());
    /**
     * 已托管的抠像 ImageView 本身。反编译确认宿主 updateDeductedImageView() 会
     * 先 setImageDrawable(null) 再异步 setImageBitmap()——在方法返回时设的 filter
     * 会被随后落盘的图冲掉。因此在 ImageView.setImage* 之后补一次 filter。
     * WeakHashMap：视图销毁后自动出列。
     */
    private static final Map<ImageView, Boolean> sTrackedViews =
            Collections.synchronizedMap(new WeakHashMap<>());
    /** 背景层遮罩：holder -> 盖在 backgroundLayer 上的黑色半透明 View */
    private static final Map<Object, View> sMasks =
            Collections.synchronizedMap(new WeakHashMap<>());

    static volatile boolean sHolderHooked = false;
    static volatile boolean sInteractorHooked = false;
    private static volatile boolean sInstalled = false;

    private KeyguardDepthDimHook() {
    }

    static void install(final XposedInterface xp, final ClassLoader cl) {
        if (Build.VERSION.SDK_INT < 31) {
            // RenderEffect 是 API 31 引入的；低版本不装，避免调用即崩
            MainHook.log("KeyguardDepthDimHook: API " + Build.VERSION.SDK_INT
                    + " < 31, RenderEffect unavailable, skip");
            return;
        }
        // SystemUI 的 keyguard 类要等锁屏首次出现才初始化。注入太早会拿不到类，
        // 注入太晚则错过首个实例。5s / 20s 各试一次，成功即止（不轮询）。
        tryInstall(xp, cl);
        DimController.post(() -> tryInstall(xp, cl), 5000L);
        DimController.post(() -> tryInstall(xp, cl), 20000L);
        // ImageView 的 hook 不依赖 keyguard 类，可立即装：异步落盘的抠像图
        // 会在 setImageBitmap/Drawable 后由这里补一次 filter，修掉竞态。
        hookImageView(xp);
    }

    /**
     * hook ImageView.setImageBitmap / setImageDrawable：只在 this 是已托管的抠像 View
     * 时才补 filter，全局开销仅是一次 WeakHashMap 查询。
     */
    private static void hookImageView(XposedInterface xp) {
        try {
            Method mb = ImageView.class.getDeclaredMethod("setImageBitmap", Bitmap.class);
            xp.hook(mb).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    reapplyTracked(chain.getThisObject());
                } catch (Throwable t) {
                    MainHook.logError("KeyguardDepthDimHook: setImageBitmap post failed", t);
                }
                return r;
            });
            Method md = ImageView.class.getDeclaredMethod("setImageDrawable", Drawable.class);
            xp.hook(md).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    reapplyTracked(chain.getThisObject());
                } catch (Throwable t) {
                    MainHook.logError("KeyguardDepthDimHook: setImageDrawable post failed", t);
                }
                return r;
            });
            MainHook.log("KeyguardDepthDimHook: hooked ImageView.setImageBitmap/Drawable");
        } catch (Throwable t) {
            MainHook.log("KeyguardDepthDimHook: hook ImageView failed (" + t.getClass().getSimpleName() + ")");
        }
    }

    /** 图片落盘后，若 this 是已托管的抠像 View，按当前状态补/清 filter */
    private static void reapplyTracked(Object view) {
        if (!(view instanceof ImageView)) {
            return;
        }
        synchronized (sTrackedViews) {
            if (!sTrackedViews.containsKey(view)) {
                return;
            }
        }
        applyFilter((ImageView) view);
    }

    private static synchronized void tryInstall(XposedInterface xp, ClassLoader cl) {
        if (sHolderHooked && sInteractorHooked) {
            return;
        }
        if (!sHolderHooked) {
            sHolderHooked = hookNoArg(xp, cl, HOLDER_CLASS, "updateRenderEffect",
                    KeyguardDepthDimHook::applyToHolder);
        }
        if (!sInteractorHooked) {
            sInteractorHooked = hookNoArg(xp, cl, INTERACTOR_CLASS, "updateDeductedImageView",
                    KeyguardDepthDimHook::applyToInteractor);
        }
        if (!sInstalled) {
            sInstalled = true;
            MainHook.log("KeyguardDepthDimHook: holder=" + sHolderHooked
                    + " interactor=" + sInteractorHooked);
            publish();
        }
    }

    /**
     * 挂一个无参方法，proceed 之后把 this 交给 consumer。
     *
     * @return 是否挂上（类/方法不存在时返回 false，不抛）
     */
    private static boolean hookNoArg(XposedInterface xp, ClassLoader cl, String className,
                                     String methodName, java.util.function.Consumer<Object> after) {
        try {
            Class<?> c = Class.forName(className, false, cl);
            Method m = c.getDeclaredMethod(methodName);
            xp.hook(m).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    after.accept(chain.getThisObject());
                } catch (Throwable t) {
                    // 压暗失败绝不能影响宿主：锁屏还要正常解锁
                    MainHook.logError("KeyguardDepthDimHook: " + methodName + " post failed", t);
                }
                return r;
            });
            MainHook.log("KeyguardDepthDimHook: hooked " + className + "#" + methodName);
            return true;
        } catch (Throwable t) {
            MainHook.log("KeyguardDepthDimHook: " + className + "#" + methodName
                    + " unavailable (" + t.getClass().getSimpleName() + ":" + t.getMessage() + ")");
            return false;
        }
    }

    /**
     * 是否应当压暗景深层。
     *
     * <p>每次都先从宿主 Context 实时重读深浅色：宿主方法（如
     * {@code updateDeductedImageView}）在切回浅色后可能仍被调一次，若此时
     * {@code sNight} 还停在深色，就会把 ColorFilter 又压上去——这正是
     * 「浅色模式上层残留压暗」的来源。实时同步后浅色必然返回 false。
     */
    private static boolean shouldDim() {
        DimController.syncNightNow();
        DimConfig c = DimController.config();
        return c.enabled && c.keyguardDim && DimController.effectiveRatio() < 0.999f;
    }

    /** 构造「乘系数」的颜色矩阵效果；ratio=1 或无可用版本时返回 null */
    private static RenderEffect dimEffect() {
        if (!shouldDim()) {
            return null;
        }
        float k = DimController.effectiveRatio();
        ColorMatrix cm = new ColorMatrix();
        cm.setScale(k, k, k, 1f);
        return RenderEffect.createColorFilterEffect(new ColorMatrixColorFilter(cm));
    }

    /** 复刻宿主自己的 RenderEffect 组合：blackStatus 与 dimBlur 串联，顺序与宿主一致 */
    private static RenderEffect hostEffect(Object holder) {
        RenderEffect black = (RenderEffect) readField(holder, "blackStatusEffect");
        RenderEffect blur = (RenderEffect) readField(holder, "dimBlurEffect");
        if (blur == null) {
            return black;
        }
        return black == null ? blur : RenderEffect.createChainEffect(black, blur);
    }

    /**
     * 前景层与背景层分开处理——这不是优化，是必须。
     *
     * <p>前景 TextureView 挂 {@code RenderEffect} 正常（实测已验证），但背景那层
     * 显示的是 native 播放器直接写入 Surface 的<b>背景视频帧</b>，且两个 TextureView
     * 都声明了 {@code setOpaque(false)}。给背景层设 {@code RenderEffect} 会让它放弃
     * hardware overlay、把每一帧重新走一遍离屏合成，结果是背景整层不再出画面
     * （现象就是「上层暗了，下层没了」）。
     *
     * <p>所以背景层改用与合成路径完全无关的手段：在 {@code backgroundLayer} 上盖一层
     * 黑色半透明 View。alpha=(1-k) 的黑色叠加等价于 {@code RGB×k}，与纹理通道的
     * linear 曲线逐像素一致，而且只是普通 View，不会触碰 Surface 的合成方式。
     */
    private static void applyToHolder(Object holder) {
        RenderEffect dim = dimEffect();
        TextureView fg = (TextureView) readField(holder, "foregroundTextureView");
        TextureView bg = (TextureView) readField(holder, "backgroundTextureView");

        // 背景层：永远不走 RenderEffect，交给遮罩
        syncBackgroundMask(holder, bg != null);

        if (dim == null) {
            // 关闭或比例=1：宿主 proceed 里已经把自己的成效设回前景层了，
            // 我们什么都不做，等于把上次叠的那层清掉。
            return;
        }
        if (fg == null) {
            return;
        }
        // 记账要放在设效果之前：即使前景这次挂失败，refresh 也得能把它捞回来
        if (sHolders.put(holder, Boolean.TRUE) == null) {
            publish();
        }
        // View 没有 getRenderEffect()，读不回宿主刚设的值，所以按宿主
        // updateRenderEffect() 的同一逻辑自行重组后再叠一层。
        RenderEffect base = hostEffect(holder);
        RenderEffect out = base == null ? dim : RenderEffect.createChainEffect(dim, base);
        try {
            fg.setRenderEffect(out);
        } catch (Throwable t) {
            // 前景挂不上时不能连累宿主，也不能连累背景遮罩（它已经处理完了）
            MainHook.logError("KeyguardDepthDimHook: foreground setRenderEffect failed", t);
        }
    }

    /** 背景遮罩：k=1 或关闭景深压暗时移除，否则按当前比例加/更新 */
    private static void syncBackgroundMask(Object holder, boolean hasVideoLayer) {
        if (!hasVideoLayer || !shouldDim()) {
            removeBackgroundMask(holder);
            return;
        }
        Object layerObj = readField(holder, "backgroundLayer");
        if (!(layerObj instanceof ViewGroup)) {
            return;
        }
        final ViewGroup layer = (ViewGroup) layerObj;
        final float k = DimController.effectiveRatio();
        runOnMain(() -> attachMask(holder, layer, k));
    }

    /** 必须主线程：addView / setBackgroundColor 都碰 View 树 */
    private static void attachMask(Object holder, ViewGroup layer, float k) {
        try {
            int alpha = Math.round(Math.max(0f, Math.min(1f, 1f - k)) * 255f);
            View mask = sMasks.get(holder);
            if (mask != null && mask.getParent() != layer) {
                // 宿主重建了背景层：旧遮罩已不在树上，丢弃重挂
                ViewParent p = mask.getParent();
                if (p instanceof ViewGroup) {
                    ((ViewGroup) p).removeView(mask);
                }
                mask = null;
            }
            if (mask == null) {
                mask = new View(layer.getContext());
                mask.setClickable(false);
                mask.setFocusable(false);
                // 纯装饰层，不要让无障碍服务读到，也不要拦截锁屏手势
                mask.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                mask.setBackgroundColor(Color.argb(alpha, 0, 0, 0));
                layer.addView(mask, new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                sMasks.put(holder, mask);
                MainHook.log("KeyguardDepthDimHook: background mask attached alpha=" + alpha
                        + " k=" + k);
            } else {
                mask.setBackgroundColor(Color.argb(alpha, 0, 0, 0));
            }
        } catch (Throwable t) {
            MainHook.logError("KeyguardDepthDimHook: attach background mask failed", t);
        }
    }

    private static void removeBackgroundMask(Object holder) {
        final View mask = sMasks.remove(holder);
        if (mask == null) {
            return;
        }
        runOnMain(() -> {
            try {
                ViewParent p = mask.getParent();
                if (p instanceof ViewGroup) {
                    ((ViewGroup) p).removeView(mask);
                }
            } catch (Throwable t) {
                MainHook.logError("KeyguardDepthDimHook: remove background mask failed", t);
            }
        });
    }

    private static void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            DimController.post(r, 0L);
        }
    }

    /**
     * 静态景深（图片抠像）走 ImageView，用 ColorFilter 压暗。
     *
     * <p>关键点：登记必须先于 shouldDim 判断。旧版在浅色时 setColorFilter(null)
     * 后直接 return、从不 put——若首次触发恰好在浅色（或被 syncNightNow 误判），
     * interactor 永远进不了 sImageViews，之后切深色 refresh 也捞不到它，
     * 表现就是「上层永久不压暗」。现在无论当前深浅，都先登记再决定压/清。
     */
    private static void applyToInteractor(Object interactor) {
        ImageView iv = (ImageView) readField(interactor, "deductedImageView");
        if (iv == null) {
            return;
        }
        boolean addedInteractor = sImageViews.put(interactor, Boolean.TRUE) == null;
        boolean addedView = sTrackedViews.put(iv, Boolean.TRUE) == null;
        applyFilter(iv);
        if (addedInteractor || addedView) {
            publish();
        }
    }

    /** 按当前状态给抠像 View 设/清 filter；供 hook 与 refresh 共用 */
    private static void applyFilter(ImageView iv) {
        if (!shouldDim()) {
            iv.setColorFilter(null);
            return;
        }
        float k = DimController.effectiveRatio();
        ColorMatrix cm = new ColorMatrix();
        cm.setScale(k, k, k, 1f);
        iv.setColorFilter(new ColorMatrixColorFilter(cm));
    }

    /**
     * 配置变化后刷新（主线程）。
     *
     * <p>不直接重复 setRenderEffect——那会越叠越暗。做法是<b>让宿主自己再调一次</b>
     * {@code updateRenderEffect()}：它会把效果重置成宿主值，我们的 hook 随后按新比例
     * 叠加一次。这样「调比例」「开关切换」都能收敛到正确值，且不会累积。
     */
    static void refresh() {
        if (Build.VERSION.SDK_INT < 31) {
            return;
        }
        DimController.post(KeyguardDepthDimHook::refreshNow, 0L);
    }

    private static void refreshNow() {
        // 刷新先从宿主 Context 实时校准深浅色，再决定每一层该压还是该清
        DimController.syncNightNow();
        for (Object holder : snapshot(sHolders)) {
            try {
                Method m = holder.getClass().getMethod("updateRenderEffect");
                m.invoke(holder);
            } catch (Throwable t) {
                MainHook.logError("KeyguardDepthDimHook: refresh holder failed", t);
            }
        }
        for (Object interactor : snapshot(sImageViews)) {
            try {
                applyToInteractor(interactor);
            } catch (Throwable t) {
                MainHook.logError("KeyguardDepthDimHook: refresh image failed", t);
            }
        }
    }

    /**
     * 把托管情况写回 Settings，供模块 app 展示。
     * SystemUI 是系统应用，具备写 Secure 设置的权限；失败只记日志，不影响压暗。
     */
    private static void publish() {
        android.content.Context ctx = HostApp.app();
        if (ctx == null) {
            return;
        }
        try {
            String v = (sHolderHooked || sInteractorHooked)
                    ? "ok@" + sHolders.size() + "+" + sImageViews.size()
                    : "fail";
            android.provider.Settings.Secure.putString(ctx.getContentResolver(),
                    DimConfig.K_KEYGUARD_STATUS, v);
        } catch (Throwable t) {
            MainHook.log("KeyguardDepthDimHook: publish failed (" + t.getClass().getSimpleName() + ")");
        }
    }

    private static List<Object> snapshot(Map<Object, Boolean> map) {
        synchronized (map) {
            return new ArrayList<>(map.keySet());
        }
    }

    private static Object readField(Object target, String name) {
        if (target == null) {
            return null;
        }
        try {
            Field f = target.getClass().getField(name);
            return f.get(target);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 供状态串展示：已托管的渲染器数 / ImageView 数 */
    static String status() {
        if (Build.VERSION.SDK_INT < 31) {
            return "na";
        }
        if (!sHolderHooked && !sInteractorHooked) {
            return "fail";
        }
        return sHolders.size() + "+" + sImageViews.size();
    }

    static boolean hooked() {
        return sHolderHooked || sInteractorHooked;
    }
}

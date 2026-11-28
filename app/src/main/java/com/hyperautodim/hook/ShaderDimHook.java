package com.hyperautodim.hook;

import android.opengl.GLES20;
import android.provider.Settings;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * 着色器通道：在片元着色器末尾乘一个系数，直接作用在「画出来的结果」上。
 *
 * <h3>为什么需要它</h3>
 * 纹理通道（{@link TextureDimHook}）靠 CPU 改写位图像素，前提是<b>能读到像素</b>。
 * 而景深锁屏的顶层（前景主体/抠像层）往往是 {@code Bitmap.Config.HARDWARE}：
 * 像素在 GPU 显存里，{@code Bitmap.copy} 会抛 {@code IllegalStateException}，
 * 于是那一层被静默跳过——表现就是「底层暗了，顶层没变」。
 *
 * <p>着色器通道绕开像素读取：只要这一层最终是用 GLSL 画出来的，就在输出端乘系数，
 * 与它的来源（软件位图 / 硬件位图 / EGLImage）无关。
 *
 * <h3>做法</h3>
 * <ol>
 *   <li>hook {@code GLES20.glShaderSource}：给片元着色器加
 *       {@code uniform float uHyperAutoDim;}，并在 {@code main()} 结束前插入
 *       {@code gl_FragColor.rgb *= uHyperAutoDim;}；</li>
 *   <li>hook {@code GLES20.glAttachShader}：记住「被改过的 shader」挂到了哪个 program；</li>
 *   <li>hook {@code glDrawArrays / glDrawElements}：绘制前给该 program 设 uniform。</li>
 * </ol>
 *
 * <h3>安全阀</h3>
 * <ul>
 *   <li>只处理<b>同时含 {@code gl_FragColor} 与 {@code void main}</b> 的源码——
 *       GLSL ES 3.0 的 {@code out} 变量风格直接放弃，退回纹理通道；</li>
 *   <li>uniform <b>每次绘制都显式赋值</b>（不用时赋 1.0）。GLSL 的 uniform 无默认值，
 *       若漏设会取 0 把画面乘成纯黑——这是本类最需要小心的地方；</li>
 *   <li>任何解析失败都返回 null，源码原样放行。</li>
 * </ul>
 */
final class ShaderDimHook {

    static final String UNIFORM = "uHyperAutoDim";

    /** 超过这个时长没有成功设过 uniform，就认为通道已失效，纹理通道自动接手 */
    private static final long CONFIRM_WINDOW_MS = 10_000L;

    private static final Set<Integer> sInjectedShaders = Collections.synchronizedSet(new HashSet<>());
    private static final Set<Integer> sInjectedPrograms = Collections.synchronizedSet(new HashSet<>());
    private static final Map<Integer, Integer> sLocations = new ConcurrentHashMap<>();

    /** 纹理通道遇到硬件位图后自动切到本通道（并持久化，避免每次启动重新踩一遍） */
    private static volatile boolean sAutoSwitched = false;
    private static volatile int sDrawCount = 0;

    /**
     * 最近一次「成功给注入过的 program 设 uniform」的时刻。
     *
     * <p>这是本通道是否<b>真的在工作</b>的唯一证据——只看 {@code sInjectedPrograms}
     * 是不够的：shader 可能注入了，但绘制压根没走 Java 层 GLES20（Flutter / Rust
     * 引擎直接在 native 调 libGLESv2），此时 program 集合非空却一次 uniform 都没设。
     */
    private static volatile long sLastUniformAt = 0L;

    private static final ThreadLocal<int[]> sIntBuf = ThreadLocal.withInitial(() -> new int[1]);

    private ShaderDimHook() {
    }

    static boolean autoSwitched() {
        return sAutoSwitched;
    }

    static int injectedPrograms() {
        return sInjectedPrograms.size();
    }

    static int drawCount() {
        return sDrawCount;
    }

    /**
     * 本通道是否确认在生效：最近 {@link #CONFIRM_WINDOW_MS} 内成功设过 uniform。
     *
     * <p>为什么用「时间窗」而不是布尔值：壁纸进程会因配置变化/低内存重建渲染器，
     * 重建后若新 program 没被注入（shader 源码变了、或换回 native 渲染），
     * 通道就悄悄失效了。布尔值需要有人主动翻回去，而时间窗会自动过期，
     * 纹理通道随之恢复工作——不需要任何额外的清理逻辑。
     */
    static boolean confirmed() {
        long t = sLastUniformAt;
        return t != 0L && System.currentTimeMillis() - t < CONFIRM_WINDOW_MS;
    }

    /** 用户是否「要求」走着色器通道（只看意图，不看是否真的生效） */
    static boolean requested() {
        return DimController.config().shaderOnly || sAutoSwitched;
    }

    static void install(XposedInterface xp, ClassLoader cl) {
        hookShaderSource(xp);
        hookAttachShader(xp);
        hookDraw(xp, "glDrawArrays", int.class, int.class, int.class);
        hookDraw(xp, "glDrawElements", int.class, int.class, int.class, int.class);
        MainHook.log("ShaderDimHook: installed, uniform=" + UNIFORM);
    }

    // ------------------------------------------------------------------
    // 1) glShaderSource：改写片元着色器
    // ------------------------------------------------------------------
    private static void hookShaderSource(XposedInterface xp) {
        Method m = XReflect.findMethodExact(GLES20.class, "glShaderSource",
                int.class, String.class);
        if (m == null) {
            MainHook.log("ShaderDimHook: glShaderSource not found");
            return;
        }
        try {
            xp.hook(m).intercept(chain -> {
                Object src = chain.getArg(1);
                if (!(src instanceof String)) {
                    return chain.proceed();
                }
                String patched = patch((String) src);
                if (patched == null) {
                    return chain.proceed();
                }
                int shaderId = (Integer) chain.getArg(0);
                sInjectedShaders.add(shaderId);
                MainHook.log("ShaderDimHook: patched fragment shader #" + shaderId);
                return chain.proceed(new Object[]{shaderId, patched});
            });
        } catch (Throwable t) {
            MainHook.logError("ShaderDimHook: hook glShaderSource failed", t);
        }
    }

    /**
     * 在 main() 的收尾大括号前插入一次乘法，并在源码头部声明 uniform。
     * 无法安全插入时返回 null。
     */
    private static String patch(String src) {
        if (src == null || src.indexOf("gl_FragColor") < 0) {
            // 顶点着色器、或 GLSL ES 3.0 的 out 变量风格：不碰
            return null;
        }
        int mainIdx = src.indexOf("void main");
        if (mainIdx < 0) {
            return null;
        }
        int open = src.indexOf('{', mainIdx);
        if (open < 0) {
            return null;
        }
        int close = matchBrace(src, open);
        if (close < 0) {
            return null;
        }
        int declAt = afterPreamble(src);
        String decl = "uniform float " + UNIFORM + ";\n";
        String body = "  gl_FragColor.rgb *= " + UNIFORM + ";\n";
        return src.substring(0, declAt) + decl
                + src.substring(declAt, close) + body
                + src.substring(close);
    }

    /** 跳过 `#version` / `#extension` 等必须位于最前的预处理指令 */
    private static int afterPreamble(String src) {
        int pos = 0;
        int len = src.length();
        while (pos < len) {
            int lineEnd = src.indexOf('\n', pos);
            if (lineEnd < 0) {
                lineEnd = len;
            }
            String line = src.substring(pos, lineEnd).trim();
            if (line.isEmpty()) {
                pos = lineEnd + 1;
                continue;
            }
            if (line.startsWith("#")) {
                pos = lineEnd + 1;
                continue;
            }
            break;
        }
        return Math.min(pos, len);
    }

    private static int matchBrace(String s, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------
    // 2) glAttachShader：建立 shader → program 的关联
    // ------------------------------------------------------------------
    private static void hookAttachShader(XposedInterface xp) {
        Method m = XReflect.findMethodExact(GLES20.class, "glAttachShader",
                int.class, int.class);
        if (m == null) {
            return;
        }
        try {
            xp.hook(m).intercept(chain -> {
                int program = (Integer) chain.getArg(0);
                int shader = (Integer) chain.getArg(1);
                if (sInjectedShaders.contains(shader)) {
                    sInjectedPrograms.add(program);
                    MainHook.log("ShaderDimHook: program #" + program + " uses patched shader");
                }
                return chain.proceed();
            });
        } catch (Throwable t) {
            MainHook.logError("ShaderDimHook: hook glAttachShader failed", t);
        }
    }

    // ------------------------------------------------------------------
    // 3) 绘制前设置 uniform
    // ------------------------------------------------------------------
    private static void hookDraw(XposedInterface xp, String name, Class<?>... sig) {
        Method m = XReflect.findMethodExact(GLES20.class, name, sig);
        if (m == null) {
            MainHook.log("ShaderDimHook: " + name + " not found");
            return;
        }
        try {
            xp.hook(m).intercept(chain -> {
                applyUniform();
                return chain.proceed();
            });
        } catch (Throwable t) {
            MainHook.logError("ShaderDimHook: hook " + name + " failed", t);
        }
    }

    private static void applyUniform() {
        if (sInjectedPrograms.isEmpty()) {
            return;
        }
        int program;
        try {
            int[] buf = sIntBuf.get();
            GLES20.glGetIntegerv(GLES20.GL_CURRENT_PROGRAM, buf, 0);
            program = buf[0];
        } catch (Throwable t) {
            return;
        }
        if (program == 0 || !sInjectedPrograms.contains(program)) {
            return;
        }
        Integer loc = sLocations.get(program);
        if (loc == null) {
            try {
                loc = GLES20.glGetUniformLocation(program, UNIFORM);
            } catch (Throwable t) {
                return;
            }
            sLocations.put(program, loc);
        }
        if (loc < 0) {
            return;
        }
        // 关键：只有纹理通道真的撒手了，这里才乘系数。
        // 否则两层都乘 → 0.7×0.7=0.49，用户会看到「比预期暗得多」。
        boolean dimHere = requested() && DimController.shouldDim() && TextureDimHook.handedOver();
        // 不用本通道时必须显式写 1.0：uniform 未赋值时为 0，会把画面乘成纯黑
        float k = dimHere ? DimController.effectiveRatio() : 1f;
        try {
            GLES20.glUniform1f(loc, k);
        } catch (Throwable t) {
            // 无 current context 等情况：忽略，绘制照常
            return;
        }
        sDrawCount++;
        sLastUniformAt = System.currentTimeMillis();
        persistIfConfirmed();

        // 用户要求走着色器通道，但纹理通道还在压暗 —— 需要让引擎重出一张
        // 未压暗的原图，本通道才能真正接手。限流，避免每次绘制都申请。
        if (requested() && !TextureDimHook.handedOver()) {
            maybeRequestHandover();
        }
    }

    private static volatile long sLastHandoverAt = 0L;
    private static volatile int sHandoverRequests = 0;

    /**
     * 申请一次「让纹理通道撒手」的重载。
     *
     * <p>限流 6 秒一次、最多 3 次：壁纸引擎对重载并不总是响应，无限申请会变成
     * 每帧一次的死循环。3 次之后仍不成功说明引擎有自己的重载节奏（或压根不重载），
     * 此时保持现状——纹理通道继续压暗，用户至少不会失去已有功能。
     */
    private static void maybeRequestHandover() {
        if (sHandoverRequests >= 3) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - sLastHandoverAt < 6000L) {
            return;
        }
        sLastHandoverAt = now;
        sHandoverRequests++;
        MainHook.log("ShaderDimHook: request handover (" + sHandoverRequests
                + "/3) so texture channel can release");
        final float r = DimController.effectiveRatio();
        DimController.post(() -> ReloadTrigger.onRatioChanged(DimController.isNight(), r), 0L);
    }

    /**
     * 纹理通道发现硬件位图时调用：请求切到本通道。
     *
     * <p><b>只改内存标志，不立即写 Settings。</b>持久化必须等到 {@link #confirmed()}
     * 之后（见 {@link #persistIfConfirmed()}）——否则遇到「引擎在 native 渲染、
     * 本通道压根不生效」的机型，写进 Settings 的开关会让纹理通道永久撒手，
     * 结果是<b>完全不压暗</b>，比不切还差。这正是 1.0.2 的故障原因。
     */
    static void onHardwareTexture(android.content.Context ctx) {
        if (sAutoSwitched) {
            return;
        }
        sAutoSwitched = true;
        MainHook.log("ShaderDimHook: hardware bitmap detected, requesting shader channel");
        persistIfConfirmed();
    }

    /**
     * 本通道确认生效后，才把「用着色器通道」写回配置。
     *
     * <p>为什么必须持久化：切换会让引擎重新出图一次，若只改内存，进程重启后
     * 又会先走纹理通道、再触发一次切换，形成「切通道 → 重载 → 重启 → 再切」的循环。
     */
    private static volatile boolean sPersisted = false;

    static void persistIfConfirmed() {
        if (sPersisted || !sAutoSwitched || !confirmed()) {
            return;
        }
        android.content.Context ctx = HostApp.app();
        if (ctx == null) {
            return;
        }
        try {
            Settings.Secure.putInt(ctx.getContentResolver(), DimConfig.K_SHADER_ONLY, 1);
            sPersisted = true;
            MainHook.log("ShaderDimHook: channel confirmed, persisted shader_only=1");
        } catch (Throwable t) {
            MainHook.logError("ShaderDimHook: persist shader_only failed", t);
        }
    }
}

package com.hyperautodim.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.database.ContentObserver;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.hyperautodim.R;
import com.hyperautodim.hook.DimConfig;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.InputStreamReader;

/**
 * 配置界面。
 *
 * <p>写入方式：模块 app 没有 WRITE_SECURE_SETTINGS，但 LSPosed 环境必然有 root，
 * 因此统一走 {@code su -c "settings put secure <key> <value>"}。
 * 宿主进程的 ContentObserver 会立刻感知并生效，无需重启。
 */
public class MainActivity extends Activity {
    private Switch mEnabled;
    private SeekBar mDarkBar;
    private SeekBar mLightBar;
    private Switch mSoftCurve;
    private Switch mForceRestart;
    private Switch mDimLayer;
    private Switch mKeyguardDim;
    private TextView mDarkValue;
    private TextView mLightValue;
    private TextView mStatus;

    private ContentObserver mStatusObserver;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        mEnabled = findViewById(R.id.sw_enabled);
        mDarkBar = findViewById(R.id.sb_dark);
        mLightBar = findViewById(R.id.sb_light);
        mSoftCurve = findViewById(R.id.sw_soft);
        mForceRestart = findViewById(R.id.sw_restart);
        mDimLayer = findViewById(R.id.sw_dim_layer);
        mKeyguardDim = findViewById(R.id.sw_keyguard_dim);
        mDarkValue = findViewById(R.id.tv_dark_value);
        mLightValue = findViewById(R.id.tv_light_value);
        mStatus = findViewById(R.id.tv_status);

        loadValues();
        bindListeners();

        Button apply = findViewById(R.id.btn_apply);
        apply.setOnClickListener(v -> applyAll());

        Button diag = findViewById(R.id.btn_diag);
        diag.setOnClickListener(v -> copyDiagnostics());

        View restartUi = findViewById(R.id.btn_restart_ui);
        restartUi.setOnClickListener(v -> restartSystemUi());

        mStatusObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override
            public void onChange(boolean selfChange) {
                refreshStatus();
            }
        };
        try {
            getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(DimConfig.K_STATUS), false, mStatusObserver);
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        loadValues();
        refreshStatus();
    }

    @Override
    protected void onDestroy() {
        if (mStatusObserver != null) {
            try {
                getContentResolver().unregisterContentObserver(mStatusObserver);
            } catch (Throwable ignored) {
            }
        }
        super.onDestroy();
    }

    private void loadValues() {
        boolean enabled = getInt(DimConfig.K_ENABLED, 1) == 1;
        float dark = getFloat(DimConfig.K_DARK, DimConfig.DEFAULT_DARK);
        float light = getFloat(DimConfig.K_LIGHT, DimConfig.DEFAULT_LIGHT);
        boolean soft = getInt(DimConfig.K_SOFT, 1) == 1;
        boolean restart = getInt(DimConfig.K_FORCE_RESTART, 1) == 1;
        boolean dimLayer = getInt(DimConfig.K_DIM_LAYER, 1) == 1;
        boolean keyguardDim = getInt(DimConfig.K_KEYGUARD_DIM, 1) == 1;

        mEnabled.setChecked(enabled);
        // SeekBar 用 20..100 表示 0.20..1.00
        mDarkBar.setProgress(Math.round(dark * 100f) - 20);
        mLightBar.setProgress(Math.round(light * 100f) - 20);
        mSoftCurve.setChecked(soft);
        mForceRestart.setChecked(restart);
        mDimLayer.setChecked(dimLayer);
        mKeyguardDim.setChecked(keyguardDim);
        updateLabels();
    }

    private void bindListeners() {
        SeekBar.OnSeekBarChangeListener l = new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                updateLabels();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                // 拖动结束就落盘，宿主立刻重算，用户能马上看到桌面变化
                applyAll();
            }
        };
        mDarkBar.setOnSeekBarChangeListener(l);
        mLightBar.setOnSeekBarChangeListener(l);

        View.OnClickListener toggle = v -> applyAll();
        mEnabled.setOnClickListener(toggle);
        mSoftCurve.setOnClickListener(toggle);
        mForceRestart.setOnClickListener(toggle);
        mDimLayer.setOnClickListener(toggle);
        mKeyguardDim.setOnClickListener(toggle);
    }

    private void updateLabels() {
        mDarkValue.setText(formatPercent(mDarkBar.getProgress()));
        mLightValue.setText(formatPercent(mLightBar.getProgress()));
    }

    private String formatPercent(int progress) {
        return (progress + 20) + "%";
    }

    private void applyAll() {
        float dark = (mDarkBar.getProgress() + 20) / 100f;
        float light = (mLightBar.getProgress() + 20) / 100f;
        StringBuilder cmd = new StringBuilder();
        // 只写真正变化的项：每个 `settings put` 都会触发一次宿主的 ContentObserver，
        // 无条件写 7 个键会让宿主连续收到 7 次回调，白白多跑几轮重载判定。
        putIfChanged(cmd, DimConfig.K_ENABLED, mEnabled.isChecked() ? "1" : "0");
        putIfChanged(cmd, DimConfig.K_DARK,
                String.format(java.util.Locale.US, "%.2f", dark));
        putIfChanged(cmd, DimConfig.K_LIGHT,
                String.format(java.util.Locale.US, "%.2f", light));
        putIfChanged(cmd, DimConfig.K_SOFT, mSoftCurve.isChecked() ? "1" : "0");
        putIfChanged(cmd, DimConfig.K_FORCE_RESTART, mForceRestart.isChecked() ? "1" : "0");
        putIfChanged(cmd, DimConfig.K_DIM_LAYER, mDimLayer.isChecked() ? "1" : "0");
        putIfChanged(cmd, DimConfig.K_KEYGUARD_DIM, mKeyguardDim.isChecked() ? "1" : "0");

        if (cmd.length() == 0) {
            Toast.makeText(this, "没有变化", Toast.LENGTH_SHORT).show();
            return;
        }
        Shell.Result r = Shell.runAsRoot(cmd.toString());
        if (!r.ok) {
            Toast.makeText(this, "写入失败，请确认已授予 root：" + r.message,
                    Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(this, mEnabled.isChecked() ? "已应用，约 2 秒生效" : "已关闭压暗",
                Toast.LENGTH_SHORT).show();
    }

    /** 重启系统界面：force-stop 后 system_server 会立即拉起，用于景深通道没刷新时手动兜底 */
    private void restartSystemUi() {
        Toast.makeText(this, "正在重启系统界面…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            Shell.Result r = Shell.runAsRoot("am force-stop com.android.systemui");
            runOnUiThread(() -> Toast.makeText(this,
                    r.ok ? "系统界面已重启" : "重启失败，请确认已授予 root：" + r.message,
                    Toast.LENGTH_SHORT).show());
        }, "restart-ui").start();
    }

    private void putIfChanged(StringBuilder cmd, String key, String value) {
        String cur = null;
        try {
            cur = Settings.Secure.getString(getContentResolver(), key);
        } catch (Throwable ignored) {
        }
        if (same(cur, value)) {
            return;
        }
        cmd.append("settings put secure ").append(key).append(' ').append(value).append("; ");
    }

    /** 字符串或数值相等都算「没变」：「0.7」与「0.70」不应触发一次重载 */
    private static boolean same(String a, String b) {
        if (a == null) {
            return false;
        }
        if (a.equals(b)) {
            return true;
        }
        try {
            return Float.compare(Float.parseFloat(a), Float.parseFloat(b)) == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private void refreshStatus() {
        String status = null;
        try {
            status = Settings.Secure.getString(getContentResolver(), DimConfig.K_STATUS);
        } catch (Throwable ignored) {
        }
        if (status == null || status.isEmpty()) {
            mStatus.setText("未检测到模块运行状态。\n请在 LSPosed 中启用模块，作用域勾选「壁纸」与「系统界面」；作用域进程重启后模块自动生效。");
            return;
        }
        String[] parts = status.split("\\|");
        StringBuilder sb = new StringBuilder("模块状态\n");
        for (String p : parts) {
            int eq = p.indexOf('=');
            if (eq > 0) {
                sb.append("· ").append(p, 0, eq).append(" : ").append(p.substring(eq + 1)).append('\n');
            } else {
                sb.append("· ").append(p).append('\n');
            }
        }
        boolean textureOk = status.contains("tex=ok");
        boolean maskOk = status.contains("mask=ok");
        String act = field(status, "act");
        int shd = intField(status, "shd");
        int draw = intField(status, "draw");

        sb.append('\n');
        if (textureOk && maskOk) {
            sb.append("Hook 全部就位。");
        } else if (!maskOk) {
            sb.append("系统压暗汇聚点未命中，功能可能无效（见说明文档「已知限制」）。");
        } else {
            sb.append("纹理注入未命中，压暗可能不生效。");
        }
        sb.append('\n');

        // 通道结论：优先报图层通道——它是唯一能覆盖景深前景的通道
        String dim = strField(status, "dim");
        if (dim.startsWith("ok@")) {
            sb.append("压暗通道：图层（合成阶段整层乘系数，含景深前景）。")
                    .append("已托管 ").append(dim.substring(3)).append(" 个渲染器");
        } else if ("nofield".equals(dim) || dim.startsWith("nofield@")) {
            sb.append("压暗通道：图层已启用，但没在该机型上找到 dim 字段，")
                    .append("已退回纹理通道。请把诊断信息发给开发者。");
        } else if ("shd".equals(act)) {
            sb.append("压暗通道：着色器（两层都乘，景深顶层可覆盖）");
        } else if (shd > 0 && draw == 0) {
            sb.append("压暗通道：纹理。着色器已注入但绘制从未经过 Java 层 "
                    + "→ 引擎在 native 渲染，纹理通道只能压到静态壁纸层");
        } else if (draw == 0) {
            sb.append("压暗通道：纹理。GL 绘制未经过 Java 层（native 渲染），"
                    + "景深前景压不到——建议打开「图层压暗」");
        } else {
            sb.append("压暗通道：纹理（硬件位图读不到像素，景深顶层不生效）");
        }

        // 景深层（SystemUI 通道）——这是唯一能压到前景主体的通道，单独报
        String kd = readSetting(DimConfig.K_KEYGUARD_STATUS);
        sb.append('\n');
        if (kd == null || kd.isEmpty()) {
            sb.append("景深层：未上报（SystemUI 尚未触发锁屏，或未勾选「System UI」作用域）");
        } else if (kd.startsWith("ok@")) {
            String[] kdParts = kd.substring(3).split("\\+");
            sb.append("景深层：已接管 ").append(kdParts[0]).append(" 个渲染器");
            if (kdParts.length > 1 && !"0".equals(kdParts[1])) {
                sb.append(" / ").append(kdParts[1]).append(" 个抠像视图");
            }
        } else if ("fail".equals(kd)) {
            sb.append("景深层：注入失败（SystemUI 版本差异），请把诊断信息发给开发者");
        } else if ("na".equals(kd)) {
            sb.append("景深层：系统版本低于 Android 12，无 RenderEffect，不支持");
        } else {
            sb.append("景深层：").append(kd);
        }

        String dump = readSetting(DimConfig.K_CLASSDUMP);
        if (dump != null && !dump.isEmpty()) {
            sb.append("\n\n景深类解剖（前 12 行，全文见「复制诊断信息」）\n");
            String[] lines = dump.split("\n");
            for (int i = 0; i < Math.min(12, lines.length); i++) {
                sb.append(lines[i]).append('\n');
            }
            if (lines.length > 12) {
                sb.append("…共 ").append(lines.length).append(" 行\n");
            }
        }

        String probe = readProbe();
        if (probe != null && !probe.isEmpty()) {
            sb.append("\n\n进程探针\n");
            for (String line : probe.split("\n")) {
                int sep = line.indexOf("::");
                if (sep <= 0) {
                    continue;
                }
                sb.append("· ").append(line, 0, sep).append('\n');
                for (String kv : line.substring(sep + 2).split("\\|")) {
                    sb.append("    ").append(kv).append('\n');
                }
            }
            sb.append("tex>0 表示该进程自己上传位图；cls 里出现 Depth/Occlusion 类名，\n")
                    .append("说明景深逻辑在该进程的 Java 层，可继续 Hook。");
        }
        mStatus.setText(sb.toString());
    }

    /**
     * 收集一份可以直接贴进聊天窗口的诊断报告。
     *
     * <p>设计目标：拿到这段文本就能判断「Hook 有没有命中、卡在哪一层」，
     * 不需要反复追问。因此包含机型/ROM/ABI（决定要不要走 native 方案）、
     * 状态串（决定两条通道的命中情况）、以及该进程自己的日志尾部。
     */
    private void copyDiagnostics() {
        Toast.makeText(this, "正在收集…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String text;
            try {
                text = buildDiagnostics();
            } catch (Throwable t) {
                text = "收集失败: " + t;
            }
            final String out = text;
            runOnUiThread(() -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("HyperOS4AutoDim", out));
                    Toast.makeText(this, "已复制 " + out.length() + " 字符，直接粘贴发送即可",
                            Toast.LENGTH_LONG).show();
                } catch (Throwable t) {
                    Toast.makeText(this, "复制失败: " + t, Toast.LENGTH_LONG).show();
                }
            });
        }, "diag").start();
    }

    private String buildDiagnostics() {
        StringBuilder sb = new StringBuilder();
        sb.append("## 环境\n");
        sb.append("机型: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("系统: Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("ROM: ").append(Build.DISPLAY).append('\n');
        sb.append("增量版本: ").append(Build.VERSION.INCREMENTAL).append('\n');
        sb.append("ABI: ").append(TextUtils.join(", ", Build.SUPPORTED_ABIS)).append('\n');
        try {
            sb.append("模块: ").append(getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName).append('\n');
        } catch (Throwable ignored) {
        }

        sb.append("\n## 状态串\n");
        String status = null;
        try {
            status = Settings.Secure.getString(getContentResolver(), DimConfig.K_STATUS);
        } catch (Throwable ignored) {
        }
        sb.append(status == null || status.isEmpty() ? "(空：模块未在该进程注入)" : status).append('\n');

        sb.append("\n## 锁屏景深层（SystemUI）\n");
        sb.append("状态：").append(readSetting(DimConfig.K_KEYGUARD_STATUS)).append('\n');
        sb.append("SystemUI 版本：").append(
                Shell.capture("dumpsys package com.android.systemui | grep -m1 versionName", 3))
                .append('\n');

        sb.append("\n## 图层通道（dim）\n");
        sb.append("Engine 里的 dim 相关成员：\n");
        sb.append(readSetting("hyperautodim_dim_members")).append('\n');

        String dump = readSetting(DimConfig.K_CLASSDUMP);
        sb.append("\n## 目标类解剖（MiuiKeyguardPictorialWallpaper）\n");
        sb.append(dump == null || dump.isEmpty()
                ? "(空：该类未被加载，或模块刚安装尚未重启壁纸进程)" : dump).append('\n');

        String probe = readProbe();
        sb.append("\n## 进程探针\n");
        sb.append(probe == null || probe.isEmpty() ? "(空：探针未上报)" : probe)
                .append('\n');

        sb.append("\n## SurfaceFlinger 图层（定位景深层归属）\n");
        String layers = Shell.capture(
                "dumpsys SurfaceFlinger --list 2>/dev/null "
                        + "| grep -iE 'wallpaper|aod|keyguard|dream|depth|scrim' | sort -u", 80);
        sb.append(layers.isEmpty() ? "(读不到，可能无权限)" : layers).append('\n');

        sb.append("\n## 日志（TAG HyperOS4AutoDim，最后 120 行）\n");
        String log = Shell.capture(
                "for f in /data/adb/lspd/log/*.log /data/adb/lspd/log/*/*.log; do "
                        + "[ -f \"$f\" ] && grep -a HyperOS4AutoDim \"$f\"; done 2>/dev/null | tail -120",
                120);
        sb.append(log.isEmpty() ? "(读不到日志：可能未授权 root，或日志路径不同)" : log);
        return sb.toString();
    }

    private String readSetting(String key) {
        try {
            return Settings.Secure.getString(getContentResolver(), key);
        } catch (Throwable t) {
            return null;
        }
    }

    private String readProbe() {
        try {
            return Settings.Secure.getString(getContentResolver(), DimConfig.K_PROBE);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 取状态串里某键的原始值（保留 "ok@2" 这类复合形式） */
    private static String strField(String status, String key) {
        for (String p : status.split("\\|")) {
            int eq = p.indexOf('=');
            if (eq > 0 && p.substring(0, eq).equals(key)) {
                return p.substring(eq + 1);
            }
        }
        return "";
    }

    private static String field(String status, String key) {
        for (String p : status.split("\\|")) {
            int eq = p.indexOf('=');
            if (eq > 0 && p.substring(0, eq).equals(key)) {
                return p.substring(eq + 1);
            }
        }
        return "";
    }

    private static int intField(String status, String key) {
        try {
            return Integer.parseInt(field(status, key));
        } catch (Throwable t) {
            return -1;
        }
    }

    private int getInt(String key, int def) {
        try {
            return Settings.Secure.getInt(getContentResolver(), key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    private float getFloat(String key, float def) {
        try {
            String raw = Settings.Secure.getString(getContentResolver(), key);
            return raw == null || raw.isEmpty() ? def : Float.parseFloat(raw);
        } catch (Throwable t) {
            return def;
        }
    }

    /** 极简 root shell 封装：只跑一条命令，读结束码 */
    static final class Shell {
        static final class Result {
            final boolean ok;
            final String message;

            Result(boolean ok, String message) {
                this.ok = ok;
                this.message = message;
            }
        }

        static Result runAsRoot(String command) {
            Process p = null;
            try {
                p = Runtime.getRuntime().exec("su");
                DataOutputStream os = new DataOutputStream(p.getOutputStream());
                os.writeBytes(command + "\nexit\n");
                os.flush();
                int code = p.waitFor();
                StringBuilder err = new StringBuilder();
                BufferedReader br = new BufferedReader(new InputStreamReader(p.getErrorStream()));
                String line;
                while ((line = br.readLine()) != null) {
                    err.append(line);
                }
                return new Result(code == 0, err.toString().trim());
            } catch (Throwable t) {
                return new Result(false, t.getMessage());
            } finally {
                if (p != null) {
                    p.destroy();
                }
            }
        }

        /** 跑一条命令并取 stdout 的最后 maxLines 行；失败返回空串 */
        static String capture(String command, int maxLines) {
            Process p = null;
            try {
                p = Runtime.getRuntime().exec("su");
                DataOutputStream os = new DataOutputStream(p.getOutputStream());
                os.writeBytes(command + "\nexit\n");
                os.flush();
                java.util.ArrayDeque<String> ring = new java.util.ArrayDeque<>();
                BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String line;
                while ((line = br.readLine()) != null) {
                    ring.addLast(line);
                    while (ring.size() > maxLines) {
                        ring.removeFirst();
                    }
                }
                p.waitFor();
                return String.join("\n", ring);
            } catch (Throwable t) {
                return "";
            } finally {
                if (p != null) {
                    p.destroy();
                }
            }
        }
    }
}

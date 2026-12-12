package com.thinkoff.tensorfold;

import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.PowerManager;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ChatActivity extends Activity {
    private static final String ENGINE_BUILD_VERSION = "v0.5.0-mali.1";

    // LocalFrontier / TensorFold dark theme (matching iPhone TFTheme)
    private static final int BG = 0xFF08080C;
    private static final int SURFACE = 0xFF15151E;
    private static final int SURFACE_RAISED = 0xFF1E1E2B;
    private static final int BORDER = 0x17FFFFFF;
    private static final int BORDER_STRONG = 0x29FFFFFF;
    private static final int MAGENTA = 0xFFFF00FF;
    private static final int HOTPINK = 0xFFFF69B4;
    private static final int LAVENDER = 0xFFE6B8FF;
    private static final int DEEP_MAGENTA = 0xFFC71585;
    private static final int PURPLE = 0xFF7C28B9;
    private static final int TEXT_SOFT = 0xFFD2D0DC;
    private static final int TEXT_MUTED = 0xFF9894A8;
    private static final int TEXT_DIM = 0xFF656178;
    private static final int DOT_READY = 0xFF4CD985;
    private static final int DOT_ERROR = 0xFFFF5252;

    private static final String MODEL_DISPLAY = "Qwen4-35B-A3B";
    private static final String CANVAS_SYSTEM =
            "Reply with one self-contained HTML page inside a single ```html code block using plain HTML5 canvas (sized to window.innerWidth x window.innerHeight) and vanilla JavaScript, with no external libraries or network calls.";

    private String defaultSystemInstruction() {
        String name = null;
        try {
            name = android.provider.Settings.Global.getString(getContentResolver(), "device_name");
        } catch (Throwable ignored) {}
        if (name == null || name.trim().isEmpty()) {
            String mfg = android.os.Build.MANUFACTURER == null ? "" : android.os.Build.MANUFACTURER.trim();
            String mod = android.os.Build.MODEL == null ? "" : android.os.Build.MODEL.trim();
            name = mod.toLowerCase().startsWith(mfg.toLowerCase()) ? mod : (mfg + " " + mod).trim();
        }
        String dev = (name == null || name.trim().isEmpty()) ? "this phone" : ("this phone (" + name.trim() + ")");
        return "You are Qwen4-35B-A3B running fully offline on " + dev
                + " on its own GPU with the TensorFold engine. No internet and no cloud are used. Keep replies to one or two short sentences.";
    }

    private static final String[] STARTER_PROMPTS = {
            "Explain why the sky is blue in 3 simple sentences.",
            "Write a clean Python function to check palindromes.",
            "Plan a 2-day weekend itinerary in Helsinki."
    };

    private static final Pattern HTML_FENCE =
            Pattern.compile("```(?:html|htm)?\\s*(.*?)```", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

    private SpeechLoop voice;
    private ModelDownloader downloader;
    private static final int NOTIFICATION_REQUEST = 7341;
    private boolean stoppedByUser;
    private boolean canvasMode = false;
    private boolean modelLoadedOnce = false;
    private boolean warmupTriggered = false;
    private volatile boolean warmupInFlight = false;
    private String lastCanvasHtml = null;

    private LinearLayout splitRow;
    private LinearLayout chatPane;
    private View splitDivider;
    private LinearLayout canvasPane;
    private WebView canvasWebView;
    private TextView canvasEmptyHint;

    private ScrollView scroll;
    private LinearLayout messages;
    private LinearLayout welcomeContainer;
    private LinearLayout errorCardContainer;

    private View statusDot;
    private TextView statusText;
    private PowerManager.WakeLock genWakeLock;
    private final java.util.List<String> transcriptEntries = new java.util.ArrayList<>();
    private ProgressBar statusSpinner;

    private LinearLayout composerBox;
    private EditText input;
    private TextView newChatBtn;
    private TextView canvasToggleBtn;
    private TextView settingsBtn;
    private TextView voiceBtn;
    private TextView actionBtn;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private volatile boolean busy = false;
    private boolean scrollPending = false;
    private int epoch = 0;
    private long genStartNano = 0;
    private long firstTokenNano = 0;
    private JSONArray history = new JSONArray();

    private final Runnable elapsedTicker = new Runnable() {
        @Override
        public void run() {
            if (!busy || firstTokenNano != 0) return;
            double secs = (System.nanoTime() - genStartNano) / 1e9;
            String label = modelLoadedOnce
                    ? String.format("Thinking on device… %.1fs", secs)
                    : String.format("Loading model & prefill… %.1fs", secs);
            statusText.setText(label);
            uiHandler.postDelayed(this, 300);
        }
    };

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private Drawable rounded(int fill, int radiusDp, int strokeColor, int strokePx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokePx > 0) d.setStroke(strokePx, strokeColor);
        return d;
    }

    private Drawable userGradient(int radiusDp) {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{DEEP_MAGENTA, PURPLE});
        d.setCornerRadius(dp(radiusDp));
        d.setStroke(1, 0x24FFFFFF);
        return d;
    }

    private Drawable circle(int fill, int strokeColor, int strokePx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fill);
        if (strokePx > 0) d.setStroke(strokePx, strokeColor);
        return d;
    }

    private Drawable circleGradient() {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{DEEP_MAGENTA, PURPLE});
        d.setShape(GradientDrawable.OVAL);
        return d;
    }

    /**
     * Engine switches read from the environment. Exact mode: 4-bit experts on the GPU, bit-identical output.
     * Fast mode: 2-bit experts, and the prompt is read in chunks of 128 tokens with the dense layers on the
     * Snapdragon NPU (Hexagon HMX); without that NPU the engine reads the prompt on the GPU.
     */

    private String readThermalSummary() {
        StringBuilder out = new StringBuilder();
        try {
            Intent bat = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bat != null) {
                int tempTenths = bat.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);
                if (tempTenths > 0) {
                    out.append(String.format(java.util.Locale.ROOT, "%.1f\u00b0C", tempTenths / 10.0f));
                }
            }
        } catch (Exception ignored) {}

        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    String state;
                    switch (pm.getCurrentThermalStatus()) {
                        case PowerManager.THERMAL_STATUS_NONE: state = "NONE"; break;
                        case PowerManager.THERMAL_STATUS_LIGHT: state = "LIGHT"; break;
                        case PowerManager.THERMAL_STATUS_MODERATE: state = "MOD"; break;
                        case PowerManager.THERMAL_STATUS_SEVERE: state = "SEV"; break;
                        case PowerManager.THERMAL_STATUS_CRITICAL: state = "CRIT"; break;
                        default: state = "OK"; break;
                    }
                    if (out.length() > 0) out.append(" ");
                    out.append("[").append(state).append("]");
                }
            } catch (Exception ignored) {}
        }
        return out.length() > 0 ? out.toString() : "n/a";
    }


    private void acquireGenWakeLock() {
        try {
            if (genWakeLock != null && genWakeLock.isHeld()) return;
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                genWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tensorfold:gen_wakelock");
                genWakeLock.setReferenceCounted(false);
                genWakeLock.acquire(15 * 60 * 1000L);
            }
        } catch (Exception ignored) {}
    }

    private void releaseGenWakeLock() {
        try {
            if (genWakeLock != null && genWakeLock.isHeld()) {
                genWakeLock.release();
            }
        } catch (Exception ignored) {}
    }

    @Override
    protected void onDestroy() {
        releaseGenWakeLock();
        super.onDestroy();
    }

    private String[] splitThinkAndAnswer(String raw) {
        return splitThinkAndAnswer(raw, !"off".equals(resolveEffectiveThinking()));
    }

    private static String[] splitThinkAndAnswer(String raw, boolean promptOpenedThink) {
        if (raw == null) return new String[]{"", ""};
        if (promptOpenedThink && !raw.contains("<think>") && !raw.contains("</think>")) {
            return new String[]{raw.trim(), ""};
        }
        StringBuilder thought = new StringBuilder();
        StringBuilder visible = new StringBuilder();
        int idx = 0;
        while (idx < raw.length()) {
            int open = raw.indexOf("<think>", idx);
            int close = raw.indexOf("</think>", idx);
            if (close >= 0 && (open < 0 || close < open)) {
                thought.append(raw, idx, close);
                idx = close + "</think>".length();
                continue;
            }
            if (open < 0) {
                visible.append(raw.substring(idx));
                break;
            }
            visible.append(raw, idx, open);
            int afterOpen = open + "<think>".length();
            int matchClose = raw.indexOf("</think>", afterOpen);
            if (matchClose < 0) {
                thought.append(raw.substring(afterOpen));
                idx = raw.length();
                break;
            }
            thought.append(raw, afterOpen, matchClose);
            idx = matchClose + "</think>".length();
        }

        String t = thought.toString().trim();
        String v = visible.toString().replace("<think>", "").replace("</think>", "").trim();

        return new String[]{t, v};
    }

    private void exportMarkdownBenchmark() {
        StringBuilder md = new StringBuilder();
        md.append("# TensorFold Chat & Benchmark Log\n\n");
        md.append("- **Build:** ").append(ENGINE_BUILD_VERSION).append("\n");
        md.append("- **SoC:** ").append(detectChipsetLabel()).append("\n");
        md.append("- **Preset:** ").append(resolveEffectivePreset()).append("\n");
        md.append("- **Thermal:** ").append(readThermalSummary()).append("\n\n");
        if (transcriptEntries.isEmpty()) {
            md.append("_No messages recorded in this session yet._\n");
        } else {
            for (String entry : transcriptEntries) {
                md.append(entry).append("\n\n");
            }
        }
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/markdown");
        send.putExtra(Intent.EXTRA_SUBJECT, "TensorFold Benchmark Log (" + ENGINE_BUILD_VERSION + ")");
        send.putExtra(Intent.EXTRA_TEXT, md.toString());
        startActivity(Intent.createChooser(send, "Export Chat & Benchmark"));
    }

    private String detectChipsetLabel() {
        String soc = (android.os.Build.VERSION.SDK_INT >= 31 && android.os.Build.SOC_MODEL != null)
                ? android.os.Build.SOC_MODEL.trim() : "";
        String hw = android.os.Build.HARDWARE != null ? android.os.Build.HARDWARE.trim() : "";
        if (!soc.isEmpty() && !hw.isEmpty() && !soc.equalsIgnoreCase(hw)) {
            return soc + " (" + hw + ")";
        }
        return !soc.isEmpty() ? soc : (!hw.isEmpty() ? hw : "Unknown SoC");
    }

    private String resolveEffectivePreset() {
        String pref = getPreferences(0).getString("perf_preset", "auto");
        if ("balanced".equals(pref) || "low_ram".equals(pref)) {
            return pref;
        }
        String sig = (detectChipsetLabel() + " " +
                (android.os.Build.MANUFACTURER != null ? android.os.Build.MANUFACTURER : "") + " " +
                (android.os.Build.DEVICE != null ? android.os.Build.DEVICE : "")).toLowerCase(java.util.Locale.ROOT);
        if (sig.contains("mt6899") || sig.contains("8400") || sig.contains("g720")
                || sig.contains("snapdragon") || sig.contains("sm8") || sig.contains("sm7")) {
            return "balanced";
        }
        if (sig.contains("mali") || sig.contains("mediatek") || sig.contains("mt6") || sig.contains("mt8")) {
            return "low_ram";
        }
        return "balanced";
    }

    private Boolean cachedModelSupportsThinking = null;

    private boolean modelSupportsThinking() {
        if (cachedModelSupportsThinking != null) return cachedModelSupportsThinking;
        try {
            java.io.File base = new java.io.File(getExternalFilesDir(null), "model");
            for (String rel : new String[]{"chat_template.jinja", "tokenizer-compat/chat_template.jinja"}) {
                java.io.File f = new java.io.File(base, rel);
                if (f.isFile()) {
                    String tpl = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                    cachedModelSupportsThinking = tpl.contains("enable_thinking") || tpl.contains("</think>");
                    return cachedModelSupportsThinking;
                }
            }
        } catch (Exception ignored) {}
        cachedModelSupportsThinking = false;
        return false;
    }

    private long getDeviceTotalRamGb() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                return Math.round(mi.totalMem / (1024.0 * 1024.0 * 1024.0));
            }
        } catch (Exception ignored) {}
        return 0;
    }

    private boolean deviceSupportsThinking() {
        boolean vulkanEnabled = !"1".equals(Os.getenv("TF_DISABLE_VULKAN"));
        return vulkanEnabled && getDeviceTotalRamGb() >= 8 && "balanced".equals(resolveEffectivePreset());
    }

    private String resolveEffectiveThinking() {
        if (!modelSupportsThinking()) return "off";
        String pref = getPreferences(0).getString("thinking_mode", "auto");
        if ("off".equals(pref) || "low".equals(pref) || "high".equals(pref)) {
            return pref;
        }
        return deviceSupportsThinking() ? "low" : "off";
    }

    private void applyEngineEnv(boolean fastMode) {
        boolean npu = fastMode;
        try {
            String preset = resolveEffectivePreset();
            String ioThreads = "low_ram".equals(preset) ? "4" : "8";
            int maxTok = getPreferences(0).getInt("max_tokens", 512);
            Os.setenv("TF_VK_EXP_Q2", fastMode ? "1" : "0", true);
            Os.setenv("TF_VK_HMX_PREFILL", npu ? "1" : "0", true);
            Os.setenv("TF_VK_PREFILL_CHUNK", "128", true);
            Os.setenv("TF_VK_IO_THREADS", ioThreads, true);
            Os.setenv("TF_VK_PF_MAX", "2", true);
            Os.setenv("TF_VK_EVICT", "lfu", true);
            Os.setenv("TF_VK_IO_CHUNKS", "2", true);
            String effThink = resolveEffectiveThinking();
            int effectiveMaxTok = !"off".equals(effThink) ? Math.min(1024, maxTok + 384) : maxTok;
            Os.setenv("TF_VK_CHAT_MAX_TOKENS", String.valueOf(effectiveMaxTok), true);
            Os.setenv("TF_VK_REASONING_EFFORT", resolveEffectiveThinking(), true);
            // The NPU looks for its kernel library in the app's own native library folder first.
            Os.setenv("ADSP_LIBRARY_PATH", getApplicationInfo().nativeLibraryDir
                    + ";/vendor/lib/rfsa/dsp/sdk;/vendor/lib/rfsa/adsp", true);
        } catch (Exception ignored) {}
    }

    @Override
    public void onCreate(Bundle b) {
        super.onCreate(b);

        Window w = getWindow();
        w.setStatusBarColor(BG);
        w.setNavigationBarColor(BG);

        applyEngineEnv(getPreferences(0).getBoolean("fast_mode_q2", false));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets sys = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars()
                                | android.view.WindowInsets.Type.ime()
                                | android.view.WindowInsets.Type.displayCutout());
                v.setPadding(sys.left, sys.top, sys.right, sys.bottom);
            } else {
                v.setPadding(
                        insets.getSystemWindowInsetLeft(),
                        insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(),
                        insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(root);

        // 1. Top Navigation Bar
        root.addView(buildTopBar(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        View topHairline = new View(this);
        topHairline.setBackgroundColor(BORDER);
        root.addView(topHairline, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 1));

        // 2. Main Body: Horizontal split (vertical divider) — Chat on left, Live Canvas on right
        splitRow = new LinearLayout(this);
        splitRow.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(splitRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Left pane: Chat (Scroll + Telemetry + Composer)
        chatPane = new LinearLayout(this);
        chatPane.setOrientation(LinearLayout.VERTICAL);
        splitRow.addView(chatPane, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout scrollContent = new LinearLayout(this);
        scrollContent.setOrientation(LinearLayout.VERTICAL);
        scrollContent.setPadding(dp(14), dp(14), dp(14), dp(12));
        scroll.addView(scrollContent, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        welcomeContainer = new LinearLayout(this);
        welcomeContainer.setOrientation(LinearLayout.VERTICAL);
        welcomeContainer.setGravity(Gravity.CENTER_HORIZONTAL);
        scrollContent.addView(welcomeContainer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        messages = new LinearLayout(this);
        messages.setOrientation(LinearLayout.VERTICAL);
        scrollContent.addView(messages, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        chatPane.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Telemetry bar
        chatPane.addView(buildTelemetryBar(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // Composer bar
        chatPane.addView(buildComposerBar(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // Vertical divider + Right pane: Live Canvas WebView (hidden until Canvas toggled ON)
        splitDivider = new View(this);
        splitDivider.setBackgroundColor(BORDER_STRONG);
        splitDivider.setVisibility(View.GONE);
        splitRow.addView(splitDivider, new LinearLayout.LayoutParams(
                dp(1), LinearLayout.LayoutParams.MATCH_PARENT));

        canvasPane = buildCanvasPane();
        canvasPane.setVisibility(View.GONE);
        splitRow.addView(canvasPane, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        // Setup voice loop
        voice = new SpeechLoop(this, new SpeechLoop.Host() {
            public void transcript(String text) {
                input.setText(text);
                submit();
            }

            public void voiceStatus(String text) {
                setStatus(text, DOT_READY, false);
            }

            public void voiceActive(boolean active) {
                if (active) {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                } else {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
                updateVoiceButton(active);
                updateActionButton();
            }
        });
        voice.silenceMillis(getPreferences(0).getInt("voice_silence_ms", 1500));

        buildWelcomeView();
        refreshModelCheck();
        updateActionButton();
        updateNewChatButton();
        updateVoiceButton(false);
    }

    private View buildTopBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xEB08080C);
        bar.setPadding(dp(12), dp(12), dp(12), dp(10));

        // Left: New chat pill
        newChatBtn = new TextView(this);
        newChatBtn.setText("+ New");
        newChatBtn.setTextSize(13);
        newChatBtn.setTypeface(null, Typeface.BOLD);
        newChatBtn.setTextColor(LAVENDER);
        newChatBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        newChatBtn.setBackground(rounded(SURFACE, 14, BORDER, 1));
        newChatBtn.setOnClickListener(v -> clearChat());
        bar.addView(newChatBtn);

        // Center: Model title + Powered by TensorFold · Android + heart
        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams centerLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        centerLp.setMargins(dp(8), 0, dp(8), 0);

        TextView title = new TextView(this);
        title.setText(MODEL_DISPLAY);
        title.setTextSize(15);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(Color.WHITE);
        title.setSingleLine(true);
        titleCol.addView(title);

        LinearLayout subRow = new LinearLayout(this);
        subRow.setOrientation(LinearLayout.HORIZONTAL);
        subRow.setGravity(Gravity.CENTER_VERTICAL);

        ImageView smallLogo = new ImageView(this);
        smallLogo.setImageResource(R.drawable.tensorfold_logo);
        subRow.addView(smallLogo, new LinearLayout.LayoutParams(dp(13), dp(13)));

        TextView sub = new TextView(this);
        sub.setText(" Powered by TensorFold · Android ");
        sub.setTextSize(10.5f);
        sub.setTextColor(TEXT_MUTED);
        sub.setSingleLine(true);
        subRow.addView(sub);

        ImageView heart = new ImageView(this);
        heart.setImageResource(R.drawable.thinkoff_heart);
        subRow.addView(heart, new LinearLayout.LayoutParams(dp(11), dp(11)));

        titleCol.addView(subRow);
        bar.addView(titleCol, centerLp);

        // Right: Canvas split toggle + Settings
        canvasToggleBtn = new TextView(this);
        canvasToggleBtn.setText("Canvas");
        canvasToggleBtn.setTextSize(12);
        canvasToggleBtn.setTypeface(null, Typeface.BOLD);
        canvasToggleBtn.setTextColor(TEXT_MUTED);
        canvasToggleBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        canvasToggleBtn.setBackground(rounded(SURFACE, 14, BORDER, 1));
        canvasToggleBtn.setOnClickListener(v -> toggleCanvasMode());
        LinearLayout.LayoutParams canvasLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        canvasLp.setMarginEnd(dp(6));
        bar.addView(canvasToggleBtn, canvasLp);

        settingsBtn = new TextView(this);
        settingsBtn.setText("···");
        settingsBtn.setTextSize(15);
        settingsBtn.setTypeface(null, Typeface.BOLD);
        settingsBtn.setTextColor(LAVENDER);
        settingsBtn.setGravity(Gravity.CENTER);
        settingsBtn.setBackground(rounded(SURFACE, 14, BORDER, 1));
        settingsBtn.setOnClickListener(v -> showVoiceSettings());
        bar.addView(settingsBtn, new LinearLayout.LayoutParams(dp(34), dp(30)));

        return bar;
    }

    private View buildTelemetryBar() {
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);

        View hairline = new View(this);
        hairline.setBackgroundColor(BORDER);
        wrapper.addView(hairline, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 1));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundColor(0xD115151E);
        row.setPadding(dp(12), dp(6), dp(12), dp(6));

        statusDot = new View(this);
        statusDot.setBackground(circle(DOT_READY, 0, 0));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(7), dp(7));
        dotLp.setMarginEnd(dp(8));
        row.addView(statusDot, dotLp);

        statusSpinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        statusSpinner.setIndeterminateTintList(ColorStateList.valueOf(HOTPINK));
        statusSpinner.setVisibility(View.GONE);
        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(dp(14), dp(14));
        spinLp.setMarginEnd(dp(7));
        row.addView(statusSpinner, spinLp);

        statusText = new TextView(this);
        statusText.setTextSize(11);
        statusText.setTypeface(Typeface.MONOSPACE);
        statusText.setTextColor(TEXT_MUTED);
        statusText.setMaxLines(2);
        row.addView(statusText, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        wrapper.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return wrapper;
    }

    private View buildComposerBar() {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(0xF208080C);
        outer.setPadding(dp(12), dp(8), dp(12), dp(10));

        composerBox = new LinearLayout(this);
        composerBox.setOrientation(LinearLayout.HORIZONTAL);
        composerBox.setGravity(Gravity.BOTTOM);
        composerBox.setBackground(rounded(SURFACE, 22, BORDER, 1));
        composerBox.setPadding(dp(14), dp(4), dp(6), dp(4));

        input = new EditText(this);
        input.setHint("Ask " + MODEL_DISPLAY + " anything…");
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(TEXT_DIM);
        input.setTextSize(15.5f);
        input.setLineSpacing(dp(3), 1.0f);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_ENTER_ACTION);
        input.setBackground(null);
        input.setMinLines(1);
        input.setMaxLines(6);
        input.setPadding(dp(2), dp(9), dp(8), dp(9));
        input.setOnFocusChangeListener((v, hasFocus) -> composerBox.setBackground(
                rounded(SURFACE, 22, hasFocus ? 0x8CFF69B4 : BORDER, 1)));
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(Editable s) { updateActionButton(); }
        });
        composerBox.addView(input, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        voiceBtn = new TextView(this);
        voiceBtn.setText("Mic");
        voiceBtn.setTextSize(11.5f);
        voiceBtn.setTypeface(null, Typeface.BOLD);
        voiceBtn.setGravity(Gravity.CENTER);
        voiceBtn.setOnClickListener(v -> {
            if (!EngineBridge.ready()) return;
            boolean wasActive = voice.active();
            voice.toggle();
            if (wasActive) setStatus("Voice paused", DOT_READY, false);
        });
        LinearLayout.LayoutParams micLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        micLp.setMargins(dp(2), dp(3), dp(6), dp(3));
        composerBox.addView(voiceBtn, micLp);

        actionBtn = new TextView(this);
        actionBtn.setTextSize(16);
        actionBtn.setTypeface(null, Typeface.BOLD);
        actionBtn.setGravity(Gravity.CENTER);
        actionBtn.setOnClickListener(v -> {
            if (busy) {
                stoppedByUser = true;
                voice.stop();
                EngineBridge.stop();
                setStatus("Stopping generation…", HOTPINK, true);
            } else {
                submit();
            }
        });
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        actLp.setMargins(0, dp(3), 0, dp(3));
        composerBox.addView(actionBtn, actLp);

        outer.addView(composerBox, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return outer;
    }

    private LinearLayout buildCanvasPane() {
        LinearLayout pane = new LinearLayout(this);
        pane.setOrientation(LinearLayout.VERTICAL);
        pane.setBackgroundColor(0xFF07060D);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(SURFACE);
        header.setPadding(dp(12), dp(8), dp(10), dp(8));

        TextView label = new TextView(this);
        label.setText("Live Canvas");
        label.setTextSize(13);
        label.setTypeface(null, Typeface.BOLD);
        label.setTextColor(LAVENDER);
        header.addView(label, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView reload = new TextView(this);
        reload.setText("Reload");
        reload.setTextSize(11.5f);
        reload.setTextColor(TEXT_SOFT);
        reload.setPadding(dp(8), dp(4), dp(8), dp(4));
        reload.setBackground(rounded(SURFACE_RAISED, 10, BORDER, 1));
        reload.setOnClickListener(v -> {
            if (lastCanvasHtml != null) loadCanvasHtml(lastCanvasHtml);
        });
        header.addView(reload);

        pane.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        FrameLayout frame = new FrameLayout(this);
        pane.addView(frame, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        canvasWebView = new WebView(this);
        canvasWebView.setBackgroundColor(0xFF07060D);
        WebSettings ws = canvasWebView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setDomStorageEnabled(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        frame.addView(canvasWebView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        canvasEmptyHint = new TextView(this);
        canvasEmptyHint.setText("Live HTML / Canvas Preview\n\nAsk TensorFold to build an interactive animation or page — it will render here automatically.");
        canvasEmptyHint.setTextColor(TEXT_MUTED);
        canvasEmptyHint.setTextSize(13.5f);
        canvasEmptyHint.setGravity(Gravity.CENTER);
        canvasEmptyHint.setPadding(dp(24), dp(24), dp(24), dp(24));
        frame.addView(canvasEmptyHint, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        return pane;
    }

    private void buildWelcomeView() {
        welcomeContainer.removeAllViews();

        // Logo badge
        FrameLayout logoBadge = new FrameLayout(this);
        logoBadge.setBackground(circle(SURFACE, 0x59FF69B4, dp(1)));
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.tensorfold_logo);
        FrameLayout.LayoutParams logoLp = new FrameLayout.LayoutParams(dp(44), dp(44));
        logoLp.gravity = Gravity.CENTER;
        logoBadge.addView(logo, logoLp);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(dp(66), dp(66));
        badgeLp.topMargin = dp(18);
        badgeLp.bottomMargin = dp(12);
        welcomeContainer.addView(logoBadge, badgeLp);

        // Model Title
        TextView modelTitle = new TextView(this);
        modelTitle.setText(MODEL_DISPLAY);
        modelTitle.setTextSize(22);
        modelTitle.setTypeface(null, Typeface.BOLD);
        modelTitle.setTextColor(Color.WHITE);
        welcomeContainer.addView(modelTitle);

        // Powered by TensorFold pill
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(rounded(SURFACE_RAISED, 18, 0x52FF69B4, 1));
        pill.setPadding(dp(12), dp(5), dp(12), dp(5));

        ImageView pillLogo = new ImageView(this);
        pillLogo.setImageResource(R.drawable.tensorfold_logo);
        pill.addView(pillLogo, new LinearLayout.LayoutParams(dp(14), dp(14)));

        TextView pillText = new TextView(this);
        pillText.setText("  Powered by TensorFold, Android edition  ");
        pillText.setTextSize(12);
        pillText.setTypeface(null, Typeface.BOLD);
        pillText.setTextColor(LAVENDER);
        pill.addView(pillText);

        ImageView pillHeart = new ImageView(this);
        pillHeart.setImageResource(R.drawable.thinkoff_heart);
        pill.addView(pillHeart, new LinearLayout.LayoutParams(dp(12), dp(12)));

        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pillLp.topMargin = dp(8);
        welcomeContainer.addView(pill, pillLp);

        // Subtitle
        TextView spec = new TextView(this);
        spec.setText("35B MoE · NVFP4 · On-device Vulkan");
        spec.setTextSize(12);
        spec.setTextColor(TEXT_MUTED);
        LinearLayout.LayoutParams specLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        specLp.topMargin = dp(6);
        specLp.bottomMargin = dp(16);
        welcomeContainer.addView(spec, specLp);

        // Error card container (shown when model is missing / unreadable)
        errorCardContainer = new LinearLayout(this);
        errorCardContainer.setOrientation(LinearLayout.VERTICAL);
        welcomeContainer.addView(errorCardContainer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // Starter prompt cards
        LinearLayout starters = new LinearLayout(this);
        starters.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams startersLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        startersLp.topMargin = dp(4);
        welcomeContainer.addView(starters, startersLp);

        for (String prompt : STARTER_PROMPTS) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackground(rounded(SURFACE, 14, BORDER, 1));
            card.setPadding(dp(14), dp(12), dp(14), dp(12));

            TextView t = new TextView(this);
            t.setText(prompt);
            t.setTextSize(14);
            t.setTextColor(TEXT_SOFT);
            card.addView(t, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView arrow = new TextView(this);
            arrow.setText("↗");
            arrow.setTextSize(14);
            arrow.setTypeface(null, Typeface.BOLD);
            arrow.setTextColor(HOTPINK);
            arrow.setPadding(dp(10), 0, 0, 0);
            card.addView(arrow);

            card.setOnClickListener(v -> {
                if (busy) return;
                input.setText(prompt);
                submit();
            });

            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            cardLp.bottomMargin = dp(8);
            starters.addView(card, cardLp);
        }
    }

    private String checkModelFiles() {
        if (!EngineBridge.ready()) {
            return "Native Vulkan engine library is not packaged in this build.";
        }
        File modelDir = new File(getExternalFilesDir(null), "model");
        if (!modelDir.exists()) {
            return "Model folder not found.\nCopy Qwen4-35B-A3B-NVFP4 files to:\n" + modelDir.getAbsolutePath();
        }
        if (!modelDir.canRead() || !modelDir.canExecute()) {
            return "Model folder exists but cannot be read by the app (check folder permissions):\n" + modelDir.getAbsolutePath();
        }
        File cfg = new File(modelDir, "config.json");
        File tok = new File(modelDir, "tokenizer.json");
        File idx = new File(modelDir, "model.safetensors.index.json");
        File lastShard = new File(modelDir, "model-00011-of-00011.safetensors");
        if (!cfg.isFile() || !tok.isFile() || !idx.isFile() || !lastShard.isFile()) {
            return "Model files incomplete in:\n" + modelDir.getAbsolutePath();
        }
        if (!DraftHeadBuilder.present(modelDir)) {
            return "Draft head not prepared yet (mtp_experts_nvfp4.safetensors).";
        }
        return null;
    }

    private void startBackgroundModelWarmup() {
        if (warmupTriggered || modelLoadedOnce || busy || !EngineBridge.ready()) return;
        warmupTriggered = true;
        final String modelPath = getExternalFilesDir(null).getAbsolutePath() + "/model";
        final String prevMaxTok = Os.getenv("TF_VK_CHAT_MAX_TOKENS");
        setStatus("Loading model in background…", MAGENTA, true);
        worker.execute(() -> {
            if (modelLoadedOnce) return;
            acquireGenWakeLock();
            long t0 = System.nanoTime();
            try {
                Os.setenv("TF_VK_CHAT_MAX_TOKENS", "1", true);
                EngineBridge.generate(modelPath, "[{\"role\":\"user\",\"content\":\"hi\"}]", delta -> {
                    // Let the 1-token warmup complete naturally so generateNative returns cleanly
                });
                EngineBridge.reset();
                modelLoadedOnce = true;
                double loadSec = (System.nanoTime() - t0) / 1e9;
                long pssMb = Debug.getPss() / 1024;
                runOnUiThread(() -> {
                    if (!busy) {
                        setStatus(String.format(java.util.Locale.ROOT,
                                "Ready · Model loaded in %.1fs (%dMB)", loadSec, pssMb), DOT_READY, false);
                    }
                });
            } catch (Throwable ignored) {
                warmupTriggered = false;
                runOnUiThread(() -> {
                    if (!busy) setStatus("Ready · Vulkan on-device", DOT_READY, false);
                });
            } finally {
                try {
                    if (prevMaxTok != null) Os.setenv("TF_VK_CHAT_MAX_TOKENS", prevMaxTok, true);
                    else Os.unsetenv("TF_VK_CHAT_MAX_TOKENS");
                } catch (Exception ignored) {}
                releaseGenWakeLock();
            }
        });
    }

    private boolean refreshModelCheck() {
        String err = checkModelFiles();
        errorCardContainer.removeAllViews();
        if (err != null) {
            boolean canDownload = EngineBridge.ready();
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setBackground(rounded(SURFACE, 16, canDownload ? 0x59FF00FF : 0x59FF5252, dp(1)));
            card.setPadding(dp(16), dp(14), dp(16), dp(14));

            TextView title = new TextView(this);
            title.setText(canDownload ? "Download Model (~43.7 GB)" : "Model Not Ready");
            title.setTextSize(15);
            title.setTypeface(null, Typeface.BOLD);
            title.setTextColor(canDownload ? LAVENDER : DOT_ERROR);
            card.addView(title);

            TextView msg = new TextView(this);
            msg.setTextSize(12.5f);
            msg.setTextColor(TEXT_SOFT);
            msg.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            msgLp.topMargin = dp(6);
            msgLp.bottomMargin = dp(10);
            card.addView(msg, msgLp);

            if (canDownload) {
                File modelDir = new File(getExternalFilesDir(null), "model");
                try {
                    if (downloader == null) downloader = ModelDownloader.get(this);
                    ModelDownloader.Manifest mf = downloader.getManifest();
                    long done = downloader.currentDownloadedBytes();
                    long avail = downloader.availableBytes();
                    String info = mf.name + " · " + ModelDownloader.formatBytes(mf.totalBytes)
                            + " · Free: " + ModelDownloader.formatBytes(avail)
                            + "\nResumable download from Hugging Face (" + mf.licenseName + "), SHA-256 verified.";
                    msg.setText(info);

                    ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
                    bar.setMax(1000);
                    int initPct = mf.totalBytes > 0 ? (int) ((done * 1000L) / mf.totalBytes) : 0;
                    bar.setProgress(initPct);
                    bar.setProgressTintList(ColorStateList.valueOf(HOTPINK));
                    bar.setProgressBackgroundTintList(ColorStateList.valueOf(SURFACE_RAISED));
                    LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, dp(8));
                    barLp.bottomMargin = dp(8);
                    card.addView(bar, barLp);

                    TextView dlDetail = new TextView(this);
                    dlDetail.setTextSize(11.5f);
                    dlDetail.setTextColor(TEXT_MUTED);
                    dlDetail.setGravity(Gravity.CENTER);
                    dlDetail.setText(done > 0
                            ? String.format(java.util.Locale.US, "Downloaded %s / %s (%.1f%%)",
                                ModelDownloader.formatBytes(done), ModelDownloader.formatBytes(mf.totalBytes),
                                100.0 * done / Math.max(1L, mf.totalBytes))
                            : "Keeps going with the screen off · runs 100% offline once downloaded");
                    LinearLayout.LayoutParams detLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    detLp.bottomMargin = dp(10);
                    card.addView(dlDetail, detLp);

                    LinearLayout btnRow = new LinearLayout(this);
                    btnRow.setOrientation(LinearLayout.HORIZONTAL);
                    btnRow.setGravity(Gravity.CENTER);

                    TextView dlBtn = new TextView(this);
                    dlBtn.setText(done > 0 ? "Resume Download" : "Download Model");
                    dlBtn.setTextSize(13.5f);
                    dlBtn.setTypeface(null, Typeface.BOLD);
                    dlBtn.setTextColor(Color.WHITE);
                    dlBtn.setBackground(userGradient(20));
                    dlBtn.setPadding(dp(22), dp(9), dp(22), dp(9));
                    btnRow.addView(dlBtn);

                    TextView recheckBtn = new TextView(this);
                    recheckBtn.setText("Recheck");
                    recheckBtn.setTextSize(12.5f);
                    recheckBtn.setTextColor(TEXT_SOFT);
                    recheckBtn.setBackground(rounded(SURFACE_RAISED, 20, BORDER_STRONG, dp(1)));
                    recheckBtn.setPadding(dp(14), dp(9), dp(14), dp(9));
                    LinearLayout.LayoutParams rcLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    rcLp.leftMargin = dp(8);
                    recheckBtn.setOnClickListener(v -> refreshModelCheck());
                    btnRow.addView(recheckBtn, rcLp);

                    card.addView(btnRow);

                    android.widget.CheckBox mobile = new android.widget.CheckBox(this);
                    mobile.setText("Use mobile data (off: Wi-Fi only)");
                    mobile.setTextSize(11.5f);
                    mobile.setTextColor(TEXT_MUTED);
                    mobile.setButtonTintList(ColorStateList.valueOf(HOTPINK));
                    mobile.setChecked(ModelDownloader.mobileDataAllowed(this));
                    mobile.setOnCheckedChangeListener((cb, on) -> ModelDownloader.setMobileDataAllowed(this, on));
                    LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    mLp.topMargin = dp(6);
                    mLp.gravity = Gravity.CENTER_HORIZONTAL;
                    card.addView(mobile, mLp);

                    ModelDownloader.Listener uiListener = new ModelDownloader.Listener() {
                            @Override
                            public void onProgress(long d, long tot, int idx, int cnt, String file, double mbps, String phase) {
                                uiHandler.post(() -> {
                                    int p = tot > 0 ? (int) ((d * 1000L) / tot) : 0;
                                    bar.setProgress(p);
                                    double pct = tot > 0 ? (100.0 * d / tot) : 0.0;
                                    String spd = mbps > 0.05 ? String.format(java.util.Locale.US, " · %.1f MB/s", mbps) : "";
                                    dlDetail.setText(String.format(java.util.Locale.US,
                                            "%s (%d/%d): %s\n%s / %s (%.1f%%)%s",
                                            phase, idx, cnt, file,
                                            ModelDownloader.formatBytes(d), ModelDownloader.formatBytes(tot), pct, spd));
                                    setStatus(String.format(java.util.Locale.US, "Downloading %.1f%%%s", pct, spd), HOTPINK, true);
                                });
                            }
                            @Override
                            public void onComplete() {
                                uiHandler.post(() -> {
                                    Toast.makeText(ChatActivity.this, "Model downloaded and verified!", Toast.LENGTH_LONG).show();
                                    refreshModelCheck();
                                    updateActionButton();
                                });
                            }
                            @Override
                            public void onPaused(long d, long tot) {
                                uiHandler.post(() -> {
                                    dlBtn.setEnabled(true);
                                    dlBtn.setText("Resume Download");
                                    double pct = tot > 0 ? (100.0 * d / tot) : 0.0;
                                    dlDetail.setText(String.format(java.util.Locale.US,
                                            "Paused at %s / %s (%.1f%%)",
                                            ModelDownloader.formatBytes(d), ModelDownloader.formatBytes(tot), pct));
                                    setStatus("Download paused", TEXT_MUTED, false);
                                });
                            }
                            @Override
                            public void onError(String errMsg) {
                                uiHandler.post(() -> {
                                    dlBtn.setEnabled(true);
                                    dlBtn.setText("Retry / Resume");
                                    dlDetail.setText("Error: " + errMsg);
                                    dlDetail.setTextColor(DOT_ERROR);
                                    setStatus("Download error — tap Retry", DOT_ERROR, false);
                                });
                            }
                    };
                    DownloadService.ui = uiListener;
                    if (downloader.isRunning()) {
                        dlBtn.setText("Pause");
                        setStatus("Downloading model…", HOTPINK, true);
                    }

                    dlBtn.setOnClickListener(v -> {
                        if (downloader.isRunning()) {
                            DownloadService.pause(this);
                            dlBtn.setText("Pausing…");
                            dlBtn.setEnabled(false);
                            return;
                        }
                        String net = ModelDownloader.networkProblem(this);
                        if (net != null) {
                            dlDetail.setText(net);
                            dlDetail.setTextColor(DOT_ERROR);
                            return;
                        }
                        dlDetail.setTextColor(TEXT_MUTED);
                        if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                                android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                            // Only for the progress notification; the download runs either way.
                            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_REQUEST);
                        }
                        dlBtn.setText("Pause");
                        setStatus("Downloading model…", HOTPINK, true);
                        DownloadService.ui = uiListener;
                        DownloadService.start(this);
                    });

                    TextView hint = new TextView(this);
                    hint.setText("Or copy files via PC to: " + modelDir.getAbsolutePath());
                    hint.setTextSize(10.5f);
                    hint.setTextColor(TEXT_DIM);
                    hint.setGravity(Gravity.CENTER);
                    LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    hLp.topMargin = dp(8);
                    card.addView(hint, hLp);
                } catch (Throwable t) {
                    msg.setText(err);
                }
            } else {
                msg.setText(err);
                TextView retry = new TextView(this);
                retry.setText("Retry Check");
                retry.setTextSize(13);
                retry.setTypeface(null, Typeface.BOLD);
                retry.setTextColor(Color.WHITE);
                retry.setBackground(userGradient(18));
                retry.setPadding(dp(20), dp(8), dp(20), dp(8));
                retry.setOnClickListener(v -> refreshModelCheck());
                card.addView(retry);
            }

            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            cardLp.bottomMargin = dp(12);
            errorCardContainer.addView(card, cardLp);

            setStatus(canDownload ? "Model not downloaded yet" : "Engine library unavailable", canDownload ? HOTPINK : DOT_ERROR, false);
            return false;
        }
        if (modelLoadedOnce) {
            setStatus("Ready · Model loaded", DOT_READY, false);
        } else if (warmupTriggered) {
            setStatus("Loading model in background…", MAGENTA, true);
        } else {
            setStatus("Loading model in background…", MAGENTA, true);
            startBackgroundModelWarmup();
        }
        return true;
    }

    private void setStatus(String text, int dotColor, boolean spinning) {
        statusText.setText(text);
        statusDot.setBackground(circle(dotColor, 0, 0));
        statusSpinner.setVisibility(spinning ? View.VISIBLE : View.GONE);
    }

    private void updateActionButton() {
        if (busy) {
            actionBtn.setText("■");
            actionBtn.setTextColor(Color.WHITE);
            actionBtn.setBackground(circle(DEEP_MAGENTA, 0x55FF00FF, 1));
            actionBtn.setEnabled(true);
            return;
        }
        boolean hasText = input != null && !input.getText().toString().trim().isEmpty();
        boolean canSend = EngineBridge.ready() && hasText;
        actionBtn.setText("↑");
        actionBtn.setTextColor(canSend ? Color.WHITE : TEXT_DIM);
        actionBtn.setBackground(canSend ? circleGradient() : circle(SURFACE_RAISED, BORDER, 1));
        actionBtn.setEnabled(canSend);
    }

    private void updateVoiceButton(boolean active) {
        if (active) {
            voiceBtn.setText("On");
            voiceBtn.setTextColor(Color.WHITE);
            voiceBtn.setBackground(circle(HOTPINK, 0x88FFFFFF, 1));
        } else {
            voiceBtn.setText("Mic");
            voiceBtn.setTextColor(EngineBridge.ready() && !busy ? LAVENDER : TEXT_DIM);
            voiceBtn.setBackground(circle(SURFACE_RAISED, BORDER, 1));
        }
        voiceBtn.setEnabled(EngineBridge.ready() && !busy);
    }

    private void updateNewChatButton() {
        boolean enabled = !busy && messages.getChildCount() > 0;
        newChatBtn.setEnabled(enabled);
        newChatBtn.setAlpha(enabled ? 1f : 0.45f);
    }

    private void toggleCanvasMode() {
        if (busy) {
            Toast.makeText(this, "Wait for generation to finish first", Toast.LENGTH_SHORT).show();
            return;
        }
        canvasMode = !canvasMode;
        if (canvasMode) {
            canvasToggleBtn.setText("Canvas ✓");
            canvasToggleBtn.setTextColor(Color.WHITE);
            canvasToggleBtn.setBackground(userGradient(14));
            splitDivider.setVisibility(View.VISIBLE);
            canvasPane.setVisibility(View.VISIBLE);
            try {
                Os.setenv("TF_VK_CHAT_MAX_TOKENS", "1024", true);
            } catch (Exception ignored) {}
            setStatus("Canvas split mode on (chat left, page right)", HOTPINK, false);
        } else {
            canvasToggleBtn.setText("Canvas");
            canvasToggleBtn.setTextColor(TEXT_MUTED);
            canvasToggleBtn.setBackground(rounded(SURFACE, 14, BORDER, 1));
            splitDivider.setVisibility(View.GONE);
            canvasPane.setVisibility(View.GONE);
            try {
                Os.unsetenv("TF_VK_CHAT_MAX_TOKENS");
            } catch (Exception ignored) {}
            if (modelLoadedOnce) {
                setStatus("Ready · Model loaded", DOT_READY, false);
            } else if (warmupTriggered) {
                setStatus("Loading model in background…", MAGENTA, true);
            } else {
                setStatus("Ready · Vulkan on-device", DOT_READY, false);
            }
        }
    }

    private android.graphics.drawable.Drawable asymmetricBubbleBg(int fill, int stroke, int rDp, int tightCornerIdx) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setColor(fill);
        float r = dp(rDp);
        float s = dp(6);
        float[] radii = {r, r, r, r, r, r, r, r};
        radii[tightCornerIdx * 2] = s;
        radii[tightCornerIdx * 2 + 1] = s;
        d.setCornerRadii(radii);
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private android.graphics.drawable.Drawable userBubbleGradient() {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                new int[]{PURPLE, DEEP_MAGENTA});
        float r = dp(18);
        float s = dp(6);
        d.setCornerRadii(new float[]{r, r, r, r, s, s, r, r});
        return d;
    }

    private android.graphics.drawable.Drawable thoughtRailBg() {
        android.graphics.drawable.GradientDrawable base = new android.graphics.drawable.GradientDrawable();
        base.setColor(0xFF121020);
        base.setCornerRadius(dp(10));
        base.setStroke(dp(1), BORDER);

        android.graphics.drawable.GradientDrawable bar = new android.graphics.drawable.GradientDrawable();
        bar.setColor(PURPLE);
        bar.setCornerRadius(dp(2));

        android.graphics.drawable.LayerDrawable ld = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{base, bar});
        ld.setLayerGravity(1, Gravity.START | Gravity.FILL_VERTICAL);
        ld.setLayerWidth(1, dp(3));
        ld.setLayerInset(1, dp(1), dp(6), 0, dp(6));
        return ld;
    }

    private android.graphics.drawable.Drawable metricsTopDividerBg() {
        android.graphics.drawable.GradientDrawable line = new android.graphics.drawable.GradientDrawable();
        line.setColor(BORDER);
        android.graphics.drawable.LayerDrawable ld = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{line});
        ld.setLayerGravity(0, Gravity.TOP | Gravity.FILL_HORIZONTAL);
        ld.setLayerHeight(0, dp(1));
        return ld;
    }

    private void addUserBubble(String text) {
        welcomeContainer.setVisibility(View.GONE);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.END);

        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(15.5f);
        v.setLineSpacing(dp(2), 1.0f);
        v.setTextColor(Color.WHITE);
        v.setBackground(userBubbleGradient());
        v.setPadding(dp(15), dp(10), dp(15), dp(10));
        v.setTextIsSelectable(true);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(48);
        row.addView(v, lp);

        TextView ts = new TextView(this);
        ts.setText(new java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).format(new java.util.Date()));
        ts.setTextSize(10f);
        ts.setTextColor(TEXT_DIM);
        LinearLayout.LayoutParams tsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tsLp.topMargin = dp(3);
        tsLp.rightMargin = dp(4);
        row.addView(ts, tsLp);

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(12);
        messages.addView(row, rowLp);
        scrollToBottom(true);
    }

    private boolean isNearBottom() {
        View child = scroll.getChildAt(0);
        if (child == null) return true;
        int remaining = child.getBottom() - (scroll.getScrollY() + scroll.getHeight());
        return remaining <= dp(72);
    }

    private void scrollToBottom(boolean force) {
        if (!force && !isNearBottom()) return;
        if (scrollPending) return;
        scrollPending = true;
        scroll.post(() -> {
            scrollPending = false;
            View child = scroll.getChildAt(0);
            if (child == null) return;
            int target = Math.max(0, child.getBottom() - scroll.getHeight());
            scroll.scrollTo(0, target);
        });
    }

    /** Reply text with code blocks coloured by syntax, `inline code` and **bold**; see RichText. */
    private CharSequence styled(String text) {
        return styled(text, false);
    }

    private CharSequence styled(String text, boolean finalize) {
        String srcText = text == null ? "" : text;
        RichText r = RichText.parse(srcText);
        return applyRuns(r);
    }

    private CharSequence styledProse(String text) {
        return applyRuns(RichText.parseProse(text));
    }

    private CharSequence styledCode(String code, String lang) {
        return applyRuns(RichText.parseCode(code, lang));
    }

    private CharSequence applyRuns(RichText r) {
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder(r.text);
        int flags = android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE;
        for (RichText.Run run : r.runs) {
            if (run.end <= run.start || run.end > sb.length()) continue;
            switch (run.kind) {
                case CODE_BLOCK:
                    sb.setSpan(new android.text.style.TypefaceSpan("monospace"), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.RelativeSizeSpan(0.86f), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.BackgroundColorSpan(0xFF0C0C13), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.ForegroundColorSpan(0xFFECECEC), run.start, run.end, flags);
                    break;
                case CODE_INLINE:
                    sb.setSpan(new android.text.style.TypefaceSpan("monospace"), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.RelativeSizeSpan(0.90f), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.BackgroundColorSpan(0x28FFFFFF), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.ForegroundColorSpan(0xFFFFB3E6), run.start, run.end, flags);
                    break;
                case BOLD:
                    sb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.ForegroundColorSpan(0xFFFFFFFF), run.start, run.end, flags);
                    break;
                case ITALIC:
                    sb.setSpan(new android.text.style.StyleSpan(Typeface.ITALIC), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.ForegroundColorSpan(TEXT_SOFT), run.start, run.end, flags);
                    break;
                case HEADING1:
                    sb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.RelativeSizeSpan(1.22f), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.ForegroundColorSpan(0xFFFFFFFF), run.start, run.end, flags);
                    break;
                case HEADING2:
                    sb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.RelativeSizeSpan(1.13f), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.ForegroundColorSpan(0xFFFFFFFF), run.start, run.end, flags);
                    break;
                case HEADING3:
                    sb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.RelativeSizeSpan(1.06f), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.ForegroundColorSpan(LAVENDER), run.start, run.end, flags);
                    break;
                case BULLET:
                    sb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.ForegroundColorSpan(LAVENDER), run.start, run.end, flags);
                    break;
                case LABEL:
                    sb.setSpan(new android.text.style.TypefaceSpan("monospace"), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.RelativeSizeSpan(0.72f), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.ForegroundColorSpan(TEXT_MUTED), run.start, run.end, flags);
                    break;
                case COMMENT:
                    sb.setSpan(new android.text.style.StyleSpan(Typeface.ITALIC), run.start, run.end, flags);
                    sb.setSpan(new android.text.style.ForegroundColorSpan(0xFF8C8C8C), run.start, run.end, flags);
                    break;
                default:
                    int color;
                    switch (run.kind) {
                        case KEYWORD: color = 0xFFE040FB; break;
                        case STRING: color = 0xFFB2FF59; break;
                        case NUMBER: color = 0xFFFF9800; break;
                        case TAG: color = 0xFFFF4F9A; break;
                        case ATTRIBUTE: color = 0xFFFFD740; break;
                        default: color = 0xFFFF80AB; break;
                    }
                    sb.setSpan(new android.text.style.ForegroundColorSpan(color), run.start, run.end, flags);
            }
        }
        return sb;
    }

    private void copyToClipboard(String label, String text, TextView feedbackBtn, String defaultLabel) {
        if (text == null || text.isEmpty()) return;
        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text));
            feedbackBtn.setText("Copied ✓");
            feedbackBtn.setTextColor(DOT_READY);
            feedbackBtn.postDelayed(() -> {
                feedbackBtn.setText(defaultLabel);
                feedbackBtn.setTextColor(TEXT_MUTED);
            }, 1500);
        }
    }

    private View buildCodeBlockView(String lang, String code) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(rounded(0xFF0B0B12, 12, BORDER_STRONG, 1));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        android.graphics.drawable.GradientDrawable hBg = new android.graphics.drawable.GradientDrawable();
        hBg.setColor(0xFF171726);
        float r = dp(11);
        hBg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        header.setBackground(hBg);
        header.setPadding(dp(12), dp(6), dp(8), dp(6));

        TextView langTv = new TextView(this);
        String displayLang = (lang == null || lang.trim().isEmpty()) ? "CODE" : lang.trim().toUpperCase(java.util.Locale.ROOT);
        langTv.setText(displayLang);
        langTv.setTextSize(10.5f);
        langTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        langTv.setTextColor(LAVENDER);
        header.addView(langTv);

        View spacer = new View(this);
        header.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        final TextView copyCodeBtn = new TextView(this);
        copyCodeBtn.setText("Copy");
        copyCodeBtn.setTextSize(10.5f);
        copyCodeBtn.setTextColor(TEXT_MUTED);
        copyCodeBtn.setBackground(rounded(SURFACE_RAISED, 8, BORDER, 1));
        copyCodeBtn.setPadding(dp(8), dp(3), dp(8), dp(3));
        copyCodeBtn.setOnClickListener(v -> copyToClipboard("Code Block", code, copyCodeBtn, "Copy"));
        header.addView(copyCodeBtn);

        box.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        View div = new View(this);
        div.setBackgroundColor(BORDER);
        box.addView(div, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));

        android.widget.HorizontalScrollView hsv = new android.widget.HorizontalScrollView(this);
        hsv.setFillViewport(true);
        hsv.setHorizontalScrollBarEnabled(true);

        TextView codeTv = new TextView(this);
        codeTv.setText(styledCode(code, lang));
        codeTv.setTypeface(Typeface.MONOSPACE);
        codeTv.setTextSize(12.5f);
        codeTv.setTextColor(0xFFECECEC);
        codeTv.setLineSpacing(dp(3), 1.0f);
        codeTv.setPadding(dp(12), dp(10), dp(12), dp(10));
        codeTv.setHorizontallyScrolling(true);
        codeTv.setTextIsSelectable(true);
        hsv.addView(codeTv, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT));

        box.addView(hsv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return box;
    }

    private View buildQuoteBlockView(String quoteText) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(thoughtRailBg());
        box.setPadding(dp(14), dp(8), dp(12), dp(8));

        TextView tv = new TextView(this);
        tv.setText(styledProse(quoteText));
        tv.setTextSize(14f);
        tv.setLineSpacing(dp(3), 1.0f);
        tv.setTextColor(TEXT_SOFT);
        tv.setTextIsSelectable(true);
        box.addView(tv);
        return box;
    }

    private static java.util.List<String> splitTableRow(String line) {
        String s = line.trim();
        if (s.startsWith("|")) s = s.substring(1);
        if (s.endsWith("|")) s = s.substring(0, s.length() - 1);
        String[] raw = s.split("\\|", -1);
        java.util.List<String> cells = new java.util.ArrayList<>(raw.length);
        for (String c : raw) cells.add(c.trim());
        return cells;
    }

    private static boolean isTableSeparator(String line) {
        String s = line.trim();
        return s.contains("-") && s.matches("^\\|?[\\s:-]+\\|[\\s|:-]*$");
    }

    private View buildTableBlockView(java.util.List<String> tableLines) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(0xFF0E0E18, 12, BORDER_STRONG, 1));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(12), dp(5), dp(8), dp(5));

        TextView lbl = new TextView(this);
        lbl.setText("TABLE");
        lbl.setTextSize(10f);
        lbl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        lbl.setTextColor(TEXT_MUTED);
        header.addView(lbl);

        View spacer = new View(this);
        header.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        final String rawTable = String.join("\n", tableLines);
        final TextView copyTbl = new TextView(this);
        copyTbl.setText("Copy");
        copyTbl.setTextSize(10.5f);
        copyTbl.setTextColor(TEXT_MUTED);
        copyTbl.setBackground(rounded(SURFACE_RAISED, 8, BORDER, 1));
        copyTbl.setPadding(dp(8), dp(2), dp(8), dp(2));
        copyTbl.setOnClickListener(v -> copyToClipboard("Table", rawTable, copyTbl, "Copy"));
        header.addView(copyTbl);
        card.addView(header);

        android.widget.HorizontalScrollView hsv = new android.widget.HorizontalScrollView(this);
        hsv.setFillViewport(true);
        android.widget.TableLayout tl = new android.widget.TableLayout(this);
        tl.setStretchAllColumns(true);

        int rowNum = 0;
        for (int i = 0; i < tableLines.size(); i++) {
            if (i == 1 && isTableSeparator(tableLines.get(i))) continue;
            android.widget.TableRow tr = new android.widget.TableRow(this);
            boolean isHdr = (rowNum == 0);
            tr.setBackgroundColor(isHdr ? 0xFF1A1A2C : (rowNum % 2 == 1 ? 0xFF0E0E18 : 0xFF131322));
            for (String cell : splitTableRow(tableLines.get(i))) {
                TextView tv = new TextView(this);
                tv.setText(styledProse(cell));
                tv.setTextSize(isHdr ? 12.5f : 13f);
                tv.setTextColor(isHdr ? Color.WHITE : TEXT_SOFT);
                if (isHdr) tv.setTypeface(null, Typeface.BOLD);
                tv.setPadding(dp(10), dp(7), dp(10), dp(7));
                tv.setTextIsSelectable(true);
                tr.addView(tv);
            }
            tl.addView(tr);
            rowNum++;
        }
        hsv.addView(tl);
        card.addView(hsv);
        return card;
    }

    private void addProseBlock(LinearLayout container, String text) {
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return;
        TextView tv = new TextView(this);
        tv.setText(styledProse(trimmed));
        tv.setTextSize(15.5f);
        tv.setLineSpacing(dp(4), 1.0f);
        tv.setTextColor(TEXT_SOFT);
        tv.setTextIsSelectable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (container.getChildCount() > 0) lp.topMargin = dp(8);
        container.addView(tv, lp);
    }

    private void renderFormattedReply(AssistantBubble reply, String markdown) {
        String md = markdown == null ? "" : markdown;
        reply.rawAnswer = md;
        reply.blocksContainer.removeAllViews();

        String[] lines = md.split("\\r?\\n", -1);
        StringBuilder proseBuf = new StringBuilder();
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            String trimmed = line.trim();

            // 1. Fenced code block
            if (trimmed.startsWith("```")) {
                if (proseBuf.length() > 0) {
                    addProseBlock(reply.blocksContainer, proseBuf.toString());
                    proseBuf.setLength(0);
                }
                String lang = trimmed.substring(3).trim();
                StringBuilder codeBuf = new StringBuilder();
                i++;
                while (i < lines.length && !lines[i].trim().startsWith("```")) {
                    if (codeBuf.length() > 0) codeBuf.append('\n');
                    codeBuf.append(lines[i]);
                    i++;
                }
                if (i < lines.length && lines[i].trim().startsWith("```")) i++;
                View codeView = buildCodeBlockView(lang, codeBuf.toString());
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                if (reply.blocksContainer.getChildCount() > 0) lp.topMargin = dp(8);
                reply.blocksContainer.addView(codeView, lp);
                continue;
            }

            // 2. Markdown table
            if (line.contains("|") && i + 1 < lines.length && isTableSeparator(lines[i + 1])) {
                if (proseBuf.length() > 0) {
                    addProseBlock(reply.blocksContainer, proseBuf.toString());
                    proseBuf.setLength(0);
                }
                java.util.List<String> tLines = new java.util.ArrayList<>();
                while (i < lines.length && lines[i].contains("|") && !lines[i].trim().isEmpty()) {
                    tLines.add(lines[i]);
                    i++;
                }
                View tblView = buildTableBlockView(tLines);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                if (reply.blocksContainer.getChildCount() > 0) lp.topMargin = dp(8);
                reply.blocksContainer.addView(tblView, lp);
                continue;
            }

            // 3. Blockquote
            if (trimmed.startsWith(">")) {
                if (proseBuf.length() > 0) {
                    addProseBlock(reply.blocksContainer, proseBuf.toString());
                    proseBuf.setLength(0);
                }
                StringBuilder qBuf = new StringBuilder();
                while (i < lines.length && lines[i].trim().startsWith(">")) {
                    String ql = lines[i].trim().substring(1);
                    if (ql.startsWith(" ")) ql = ql.substring(1);
                    if (qBuf.length() > 0) qBuf.append('\n');
                    qBuf.append(ql);
                    i++;
                }
                View qView = buildQuoteBlockView(qBuf.toString());
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                if (reply.blocksContainer.getChildCount() > 0) lp.topMargin = dp(8);
                reply.blocksContainer.addView(qView, lp);
                continue;
            }

            // 4. Horizontal rule
            if (trimmed.matches("^(---+|\\*\\*\\*+|___+)$")) {
                if (proseBuf.length() > 0) {
                    addProseBlock(reply.blocksContainer, proseBuf.toString());
                    proseBuf.setLength(0);
                }
                View hr = new View(this);
                hr.setBackgroundColor(BORDER_STRONG);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
                lp.topMargin = dp(10);
                lp.bottomMargin = dp(4);
                reply.blocksContainer.addView(hr, lp);
                i++;
                continue;
            }

            if (proseBuf.length() > 0) proseBuf.append('\n');
            proseBuf.append(line);
            i++;
        }

        if (proseBuf.length() > 0) {
            addProseBlock(reply.blocksContainer, proseBuf.toString());
        }

        reply.body.setVisibility(View.GONE);
        reply.blocksContainer.setVisibility(View.VISIBLE);
    }

    private static final class AssistantBubble {
        final TextView thoughtToggle;
        final TextView thoughtBody;
        final TextView body;
        final LinearLayout blocksContainer;
        final TextView metrics;
        final ProgressBar spinner;
        String rawAnswer = "";
        long thinkStartNano = 0;
        long thinkEndNano = 0;
        boolean userToggledThought = false;
        boolean autoCollapsedOnce = false;

        AssistantBubble(TextView thoughtToggle, TextView thoughtBody, TextView body, LinearLayout blocksContainer, TextView metrics, ProgressBar spinner) {
            this.thoughtToggle = thoughtToggle;
            this.thoughtBody = thoughtBody;
            this.body = body;
            this.blocksContainer = blocksContainer;
            this.metrics = metrics;
            this.spinner = spinner;
        }
    }

    private AssistantBubble addAssistantBubble() {
        welcomeContainer.setVisibility(View.GONE);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.START);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(asymmetricBubbleBg(SURFACE, BORDER_STRONG, 18, 0));
        card.setPadding(dp(15), dp(12), dp(15), dp(12));

        // Header: logo + model name + spinner + right-aligned Copy pill
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.tensorfold_logo);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(16), dp(16));
        logoLp.setMarginEnd(dp(7));
        header.addView(logo, logoLp);

        TextView name = new TextView(this);
        name.setText(MODEL_DISPLAY);
        name.setTextSize(12f);
        name.setTypeface(null, Typeface.BOLD);
        name.setTextColor(LAVENDER);
        header.addView(name);

        ProgressBar spinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(HOTPINK));
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(dp(14), dp(14));
        spLp.setMarginStart(dp(8));
        header.addView(spinner, spLp);

        View spacer = new View(this);
        header.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        final TextView copyBtn = new TextView(this);
        copyBtn.setText("Copy");
        copyBtn.setTextSize(11f);
        copyBtn.setTextColor(TEXT_MUTED);
        copyBtn.setBackground(rounded(SURFACE_RAISED, 10, BORDER, 1));
        copyBtn.setPadding(dp(9), dp(3), dp(9), dp(3));
        header.addView(copyBtn);

        card.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        final TextView thoughtBody = new TextView(this);
        thoughtBody.setTextSize(12.5f);
        thoughtBody.setLineSpacing(dp(3), 1.0f);
        thoughtBody.setTextColor(TEXT_MUTED);
        thoughtBody.setBackground(thoughtRailBg());
        thoughtBody.setPadding(dp(14), dp(9), dp(12), dp(9));
        thoughtBody.setTextIsSelectable(true);
        thoughtBody.setVisibility(View.GONE);
        LinearLayout.LayoutParams thoughtBodyLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        thoughtBodyLp.topMargin = dp(6);

        final TextView thoughtToggle = new TextView(this);
        thoughtToggle.setText("▸ Thought");
        thoughtToggle.setTextSize(12f);
        thoughtToggle.setTypeface(null, Typeface.BOLD);
        thoughtToggle.setTextColor(LAVENDER);
        thoughtToggle.setBackground(rounded(0xFF1D1736, 12, BORDER_STRONG, 1));
        thoughtToggle.setPadding(dp(11), dp(5), dp(11), dp(5));
        thoughtToggle.setVisibility(View.GONE);
        LinearLayout.LayoutParams thoughtToggleLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        thoughtToggleLp.topMargin = dp(10);
        card.addView(thoughtToggle, thoughtToggleLp);
        card.addView(thoughtBody, thoughtBodyLp);

        // Body
        final TextView body = new TextView(this);
        body.setText(modelLoadedOnce ? "Thinking…" : "Loading model & thinking…");
        body.setTextSize(15.5f);
        body.setLineSpacing(dp(4), 1.0f);
        body.setTextColor(TEXT_MUTED);
        body.setTypeface(null, Typeface.ITALIC);
        body.setTextIsSelectable(true);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bodyLp.topMargin = dp(8);
        card.addView(body, bodyLp);

        final LinearLayout blocksContainer = new LinearLayout(this);
        blocksContainer.setOrientation(LinearLayout.VERTICAL);
        blocksContainer.setVisibility(View.GONE);
        LinearLayout.LayoutParams blocksLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blocksLp.topMargin = dp(8);
        card.addView(blocksContainer, blocksLp);

        TextView metrics = new TextView(this);
        metrics.setTextSize(10.5f);
        metrics.setTypeface(Typeface.MONOSPACE);
        metrics.setTextColor(TEXT_DIM);
        metrics.setBackground(metricsTopDividerBg());
        metrics.setPadding(0, dp(8), 0, 0);
        metrics.setVisibility(View.GONE);
        LinearLayout.LayoutParams metricsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        metricsLp.topMargin = dp(10);
        card.addView(metrics, metricsLp);

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.rightMargin = dp(12);
        row.addView(card, cardLp);

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(14);
        messages.addView(row, rowLp);
        scrollToBottom(true);

        final AssistantBubble bubble = new AssistantBubble(thoughtToggle, thoughtBody, body, blocksContainer, metrics, spinner);
        copyBtn.setOnClickListener(v -> {
            String replyText = (bubble.rawAnswer != null && !bubble.rawAnswer.trim().isEmpty())
                    ? bubble.rawAnswer.trim()
                    : (body.getText() == null ? "" : body.getText().toString().trim());
            copyToClipboard("TensorFold Reply", replyText, copyBtn, "Copy");
        });
        thoughtToggle.setOnClickListener(v -> {
            bubble.userToggledThought = true;
            boolean open = thoughtBody.getVisibility() == View.VISIBLE;
            thoughtBody.setVisibility(open ? View.GONE : View.VISIBLE);
            String cur = thoughtToggle.getText().toString();
            thoughtToggle.setText(open ? cur.replaceFirst("^[▸▾]", "▸") : cur.replaceFirst("^[▸▾]", "▾"));
        });
        return bubble;
    }

    private void loadCanvasHtml(String html) {
        lastCanvasHtml = html;
        canvasEmptyHint.setVisibility(View.GONE);
        String fitHead = "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<style>html,body{margin:0;padding:0;max-width:100vw;max-height:100vh;overflow:hidden;}"
                + "canvas{max-width:100vw!important;max-height:100vh!important;width:auto!important;height:auto!important;object-fit:contain!important;}</style>";
        String wrapped;
        int headIdx = html.toLowerCase().indexOf("<head>");
        if (headIdx >= 0) {
            wrapped = html.substring(0, headIdx + 6) + fitHead + html.substring(headIdx + 6);
        } else {
            wrapped = fitHead + html;
        }
        canvasWebView.loadDataWithBaseURL("about:blank", wrapped, "text/html", "utf-8", null);
    }

    private String extractHtml(String text) {
        if (text == null) return null;
        Matcher m = HTML_FENCE.matcher(text);
        if (m.find()) {
            String block = m.group(1).trim();
            if (block.contains("<") && block.contains(">")) return block;
        }
        String lower = text.toLowerCase();
        int idx = lower.indexOf("<!doctype html");
        if (idx < 0) idx = lower.indexOf("<html");
        if (idx >= 0) {
            int end = lower.lastIndexOf("</html>");
            return end > idx ? text.substring(idx, end + 7) : text.substring(idx);
        }
        return null;
    }

    private void clearChat() {
        if (busy) return;
        voice.stop();
        epoch++;
        history = new JSONArray();
        transcriptEntries.clear();
        messages.removeAllViews();
        welcomeContainer.setVisibility(View.VISIBLE);
        EngineBridge.reset();
        refreshModelCheck();
        updateNewChatButton();
    }

    private void submit() {
        String prompt = input.getText().toString().trim();
        if (busy || prompt.isEmpty()) return;

        if (!refreshModelCheck()) {
            voice.stop();
            welcomeContainer.setVisibility(View.VISIBLE);
            scroll.post(() -> scroll.fullScroll(View.FOCUS_UP));
            return;
        }

        input.setText("");
        addUserBubble(prompt);

        final boolean tools = !canvasMode && getPreferences(0).getBoolean(AgentTools.PREF, true);
        try {
            if (history.length() == 0) {
                String system = canvasMode
                        ? CANVAS_SYSTEM
                        : getPreferences(0).getString("system_text", defaultSystemInstruction()).trim();
                if (tools) {
                    system = (system.isEmpty() ? "" : system + "\n") + AgentTools.systemBlock(new java.util.Date());
                }
                if (!system.isEmpty()) {
                    history.put(new JSONObject().put("role", "system").put("content", system));
                }
            }
            history.put(new JSONObject().put("role", "user").put("content", prompt));
        } catch (JSONException e) {
            setStatus("Message could not be encoded", DOT_ERROR, false);
            return;
        }
        generate(addAssistantBubble(), 0, tools);
    }

    /**
     * One model turn on the history. With tools on, a reply that calls a tool runs it, and a lookup (the notes)
     * starts one more turn so the model can answer from the result; at most two such turns follow a question.
     */
    private void generate(final AssistantBubble reply, final int depth, final boolean tools) {
        final String formatted = history.toString();
        final StringBuilder answer = new StringBuilder();
        final int[] count = {0};
        final long[] lastTokenNano = {0};
        final boolean[] success = {false};
        final boolean wasLoadedBeforeTurn = modelLoadedOnce;

        busy = true;
        stoppedByUser = false;
        genStartNano = System.nanoTime();
        firstTokenNano = 0;
        acquireGenWakeLock();
        acquireGenWakeLock();

        voice.generationStarted();
        updateActionButton();
        updateVoiceButton(false);
        updateNewChatButton();

        final int turn = epoch;
        setStatus(modelLoadedOnce ? "Thinking on device…" : "Loading model & prefill…", MAGENTA, true);
        uiHandler.removeCallbacks(elapsedTicker);
        uiHandler.postDelayed(elapsedTicker, 300);

        final String modelPath = getExternalFilesDir(null).getAbsolutePath() + "/model";

        worker.execute(() -> {
            try {
                EngineBridge.generate(modelPath, formatted, delta -> runOnUiThread(() -> {
                    if (epoch != turn) return;
                    long nowNano = System.nanoTime();
                    if (firstTokenNano == 0) {
                        firstTokenNano = nowNano;
                        modelLoadedOnce = true;
                        uiHandler.removeCallbacks(elapsedTicker);
                        reply.body.setTextColor(TEXT_SOFT);
                        reply.body.setTypeface(null, Typeface.NORMAL);
                    }
                    lastTokenNano[0] = nowNano;
                    count[0]++;
                    String text = new String(delta, StandardCharsets.UTF_8);
                    answer.setLength(0);
                    answer.append(text);
                    String baseVis = tools ? AgentTools.visible(text) : text;
                    String[] parts = splitThinkAndAnswer(baseVis);
                    boolean hasThought = !parts[0].isEmpty();
                    boolean hasAnswer = !parts[1].isEmpty();
                    if (hasThought) {
                        if (reply.thinkStartNano == 0) reply.thinkStartNano = nowNano;
                        if (!hasAnswer) reply.thinkEndNano = nowNano;
                        else if (reply.thinkEndNano == 0) reply.thinkEndNano = nowNano;
                        double thinkSec = Math.max(0.1, (reply.thinkEndNano - reply.thinkStartNano) / 1e9);
                        reply.thoughtToggle.setVisibility(View.VISIBLE);
                        reply.thoughtBody.setText(parts[0]);
                        if (!hasAnswer) {
                            if (!reply.userToggledThought) reply.thoughtBody.setVisibility(View.VISIBLE);
                            reply.thoughtToggle.setText(String.format(java.util.Locale.ROOT, "▾ Thinking… %.1fs", thinkSec));
                        } else {
                            if (!reply.userToggledThought && !reply.autoCollapsedOnce) {
                                reply.thoughtBody.setVisibility(View.GONE);
                                reply.autoCollapsedOnce = true;
                            }
                            boolean isOpen = reply.thoughtBody.getVisibility() == View.VISIBLE;
                            reply.thoughtToggle.setText(String.format(java.util.Locale.ROOT,
                                    "%s Thought for %.1fs", isOpen ? "▾" : "▸", thinkSec));
                        }
                    }
                    String shown = parts[1];
                    reply.rawAnswer = shown;
                    if (shown.isEmpty() && hasThought) {
                        reply.body.setVisibility(View.GONE);
                    } else {
                        reply.body.setVisibility(View.VISIBLE);
                        reply.body.setText(shown.isEmpty() ? "…" : styled(shown));
                    }
                    voice.generationText(shown);

                    double secs = (System.nanoTime() - firstTokenNano) / 1e9;
                    double tps = secs > 0.05 ? Math.max(0, count[0] - 1) / secs : 0;
                    setStatus(String.format("Generating · %d tok · %.1f tok/s", count[0], tps), MAGENTA, true);
                    scrollToBottom(false);
                }));

                runOnUiThread(() -> {
                    success[0] = true;
                    double secs = firstTokenNano == 0 ? 0 : (System.nanoTime() - firstTokenNano) / 1e9;
                    double tps = secs > 0 ? Math.max(0, count[0] - 1) / secs : 0;
                    setStatus(String.format(java.util.Locale.ROOT,
                            "%d tok · %.2f tok/s · PSS %dMB · %s",
                            count[0], tps, Debug.getPss() / 1024, readThermalSummary()),
                            DOT_READY, false);
                });
            } catch (Throwable e) {
                runOnUiThread(() -> {
                    reply.blocksContainer.setVisibility(View.GONE);
                    reply.body.setVisibility(View.VISIBLE);
                    reply.body.setTextColor(DOT_ERROR);
                    reply.body.setTypeface(null, Typeface.NORMAL);
                    reply.body.setText("Engine error: " + e.getMessage());
                    setStatus("Engine error: " + e.getMessage(), DOT_ERROR, false);
                });
            } finally {
                releaseGenWakeLock();
                releaseGenWakeLock();
                runOnUiThread(() -> {
                    uiHandler.removeCallbacks(elapsedTicker);
                    reply.spinner.setVisibility(View.GONE);
                    if (success[0] && count[0] > 0) {
                        double prefillSec = firstTokenNano > genStartNano
                                ? (firstTokenNano - genStartNano) / 1e9 : 0.0;
                        double decodeSec = (firstTokenNano > 0 && lastTokenNano[0] > firstTokenNano)
                                ? (lastTokenNano[0] - firstTokenNano) / 1e9 : 0.0;
                        double decodeTps = decodeSec > 0.05 && count[0] > 1
                                ? (count[0] - 1) / decodeSec : 0.0;
                        String stageLabel = wasLoadedBeforeTurn ? "Prefill" : "Load+Prefill";
                        String metricLine = String.format(java.util.Locale.ROOT,
                                "%s %.1fs · Decode %.2f tok/s · %d tok · %s · %dMB",
                                stageLabel, prefillSec, decodeTps, count[0], resolveEffectivePreset(), Debug.getPss() / 1024);
                        reply.metrics.setText(metricLine);
                        reply.metrics.setVisibility(View.VISIBLE);
                        String[] finalParts = splitThinkAndAnswer(answer.toString());
                        if (!finalParts[0].isEmpty()) {
                            if (reply.thinkStartNano == 0) reply.thinkStartNano = genStartNano;
                            if (reply.thinkEndNano == 0) reply.thinkEndNano = lastTokenNano[0] > 0 ? lastTokenNano[0] : System.nanoTime();
                            double thinkSec = Math.max(0.1, (reply.thinkEndNano - reply.thinkStartNano) / 1e9);
                            reply.thoughtToggle.setVisibility(View.VISIBLE);
                            reply.thoughtBody.setText(finalParts[0]);
                            if (!reply.userToggledThought) reply.thoughtBody.setVisibility(View.GONE);
                            boolean isOpen = reply.thoughtBody.getVisibility() == View.VISIBLE;
                            reply.thoughtToggle.setText(String.format(java.util.Locale.ROOT,
                                    "%s Thought for %.1fs", isOpen ? "▾" : "▸", thinkSec));
                        }
                        String finalAnswer = finalParts[1].isEmpty() ? finalParts[0] : finalParts[1];
                        if (!finalAnswer.isEmpty()) {
                            renderFormattedReply(reply, finalAnswer);
                        }
                        transcriptEntries.add("## Assistant\n" + finalAnswer + "\n\n_" + metricLine + "_");
                    }

                    String spoken = answer.toString();
                    boolean followUp = false;
                    if (success[0]) {
                        String fullReply = answer.toString();
                        AgentTools.Parsed parsed = tools && !stoppedByUser ? AgentTools.parse(fullReply) : null;
                        try {
                            if (parsed != null && !parsed.calls.isEmpty()) {
                                JSONArray calls = new JSONArray();
                                for (AgentTools.Call c : parsed.calls) calls.put(c.toJson());
                                history.put(new JSONObject().put("role", "assistant")
                                        .put("content", parsed.text).put("tool_calls", calls));
                                StringBuilder lines = new StringBuilder(parsed.text);
                                StringBuilder said = new StringBuilder(parsed.text);
                                for (AgentTools.Call c : parsed.calls) {
                                    AgentTools.Result r = AgentTools.run(this, c);
                                    history.put(new JSONObject().put("role", "tool").put("content", r.forModel));
                                    lines.append(lines.length() > 0 ? "\n" : "").append(r.shown);
                                    if (!r.answer) said.append(said.length() > 0 ? ". " : "").append(r.shown.replaceFirst("^\\S+\\s", ""));
                                    followUp |= r.answer;
                                }
                                followUp &= depth < 2;
                                renderFormattedReply(reply, lines.toString());
                                spoken = said.toString();
                            } else {
                                history.put(new JSONObject().put("role", "assistant").put("content", fullReply));
                                if (tools) spoken = parsed == null ? AgentTools.visible(fullReply) : parsed.text;
                                if (parsed != null && depth < 2 && AgentTools.claimsAction(parsed.text)) {
                                    // Said it did something, ran nothing: ask once more, out of the user's sight.
                                    history.put(new JSONObject().put("role", "user").put("content", AgentTools.NUDGE));
                                    renderFormattedReply(reply, parsed.text + "\n⚠️ Not done yet: no tool ran. Asking the model to make the call…");
                                    followUp = true;
                                }
                            }
                        } catch (JSONException e) {
                            history = new JSONArray();
                            followUp = false;
                            setStatus("Reply could not be saved", DOT_ERROR, false);
                        }
                        if (canvasMode) {
                            String html = extractHtml(fullReply);
                            if (html != null) {
                                loadCanvasHtml(html);
                            }
                        }
                    } else {
                        history = new JSONArray();
                    }

                    busy = false;
                    if (followUp && epoch == turn) {
                        generate(addAssistantBubble(), depth + 1, true);
                        return;
                    }
                    updateActionButton();
                    updateVoiceButton(voice.active());
                    updateNewChatButton();
                    voice.generationFinished(spoken, success[0] && !stoppedByUser);
                });
            }
        });
    }

    private android.graphics.drawable.GradientDrawable settingsCardBg(int fill, int stroke, int radiusDp) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        d.setStroke(dp(1), stroke);
        return d;
    }

    private android.widget.LinearLayout makeSettingsSection(String title) {
        android.widget.LinearLayout card = new android.widget.LinearLayout(this);
        card.setOrientation(android.widget.LinearLayout.VERTICAL);
        card.setBackground(settingsCardBg(SURFACE_RAISED, BORDER, 14));
        card.setPadding(dp(14), dp(12), dp(14), dp(14));
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);

        android.widget.TextView hdr = new android.widget.TextView(this);
        hdr.setText(title.toUpperCase(java.util.Locale.ROOT));
        hdr.setTextColor(LAVENDER);
        hdr.setTextSize(11);
        hdr.setTypeface(null, android.graphics.Typeface.BOLD);
        hdr.setLetterSpacing(0.08f);
        hdr.setPadding(0, 0, 0, dp(8));
        card.addView(hdr);
        return card;
    }

    private android.widget.TextView makeFieldLabel(String text, int topMarginDp) {
        android.widget.TextView tv = new android.widget.TextView(this);
        tv.setText(text);
        tv.setTextColor(TEXT_SOFT);
        tv.setTextSize(12.5f);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topMarginDp);
        lp.bottomMargin = dp(5);
        tv.setLayoutParams(lp);
        return tv;
    }

    private void styleSettingsInput(android.widget.EditText et) {
        et.setTextColor(android.graphics.Color.WHITE);
        et.setHintTextColor(TEXT_DIM);
        et.setTextSize(14);
        et.setBackground(settingsCardBg(BG, BORDER_STRONG, 10));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
    }

    private android.widget.Spinner makeStyledSpinner(String[] items, int selectedIdx, boolean enabled) {
        android.widget.Spinner sp = new android.widget.Spinner(this);
        android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<String>(
                this, android.R.layout.simple_spinner_item, items) {
            @Override
            public android.view.View getView(int position, android.view.View convertView, android.view.ViewGroup parent) {
                android.widget.TextView v = (android.widget.TextView) super.getView(position, convertView, parent);
                v.setTextColor(enabled ? android.graphics.Color.WHITE : TEXT_DIM);
                v.setTextSize(13.5f);
                v.setSingleLine(false);
                v.setPadding(dp(12), dp(10), dp(28), dp(10));
                return v;
            }
            @Override
            public android.view.View getDropDownView(int position, android.view.View convertView, android.view.ViewGroup parent) {
                android.widget.TextView v = (android.widget.TextView) super.getDropDownView(position, convertView, parent);
                v.setBackgroundColor(SURFACE_RAISED);
                v.setTextColor(android.graphics.Color.WHITE);
                v.setTextSize(13.5f);
                v.setSingleLine(false);
                v.setPadding(dp(14), dp(12), dp(14), dp(12));
                return v;
            }
        };
        sp.setAdapter(adapter);
        sp.setSelection(selectedIdx);
        sp.setEnabled(enabled);
        sp.setBackground(settingsCardBg(BG, BORDER_STRONG, 10));
        sp.setPopupBackgroundDrawable(settingsCardBg(SURFACE_RAISED, BORDER_STRONG, 10));
        return sp;
    }

    private android.widget.Switch addSwitchRow(android.widget.LinearLayout parent, String title, String subtitle, boolean checked, int topMarginDp) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        android.widget.LinearLayout.LayoutParams rlp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(topMarginDp);
        row.setLayoutParams(rlp);

        android.widget.LinearLayout textCol = new android.widget.LinearLayout(this);
        textCol.setOrientation(android.widget.LinearLayout.VERTICAL);
        android.widget.LinearLayout.LayoutParams tlp = new android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.rightMargin = dp(10);
        textCol.setLayoutParams(tlp);

        android.widget.TextView titleTv = new android.widget.TextView(this);
        titleTv.setText(title);
        titleTv.setTextColor(android.graphics.Color.WHITE);
        titleTv.setTextSize(14);
        titleTv.setTypeface(null, android.graphics.Typeface.BOLD);
        textCol.addView(titleTv);

        android.widget.TextView subTv = new android.widget.TextView(this);
        subTv.setText(subtitle);
        subTv.setTextColor(TEXT_MUTED);
        subTv.setTextSize(12);
        subTv.setPadding(0, dp(2), 0, 0);
        textCol.addView(subTv);

        android.widget.Switch sw = new android.widget.Switch(this);
        sw.setChecked(checked);

        row.addView(textCol);
        row.addView(sw);
        parent.addView(row);
        return sw;
    }

    private void showVoiceSettings() {
        if (busy) {
            Toast.makeText(this, "Wait for generation to finish before changing settings", Toast.LENGTH_SHORT).show();
            return;
        }
        voice.stop();

        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setBackground(settingsCardBg(SURFACE, BORDER_STRONG, 18));

        // Header
        android.widget.LinearLayout header = new android.widget.LinearLayout(this);
        header.setOrientation(android.widget.LinearLayout.VERTICAL);
        header.setPadding(dp(18), dp(16), dp(18), dp(12));

        android.widget.TextView titleTv = new android.widget.TextView(this);
        titleTv.setText("Settings");
        titleTv.setTextColor(android.graphics.Color.WHITE);
        titleTv.setTextSize(19);
        titleTv.setTypeface(null, android.graphics.Typeface.BOLD);
        header.addView(titleTv);

        android.widget.TextView subHeader = new android.widget.TextView(this);
        subHeader.setText(MODEL_DISPLAY + " · " + ENGINE_BUILD_VERSION + " · " + detectChipsetLabel());
        subHeader.setTextColor(TEXT_MUTED);
        subHeader.setTextSize(12);
        subHeader.setPadding(0, dp(2), 0, 0);
        header.addView(subHeader);
        root.addView(header);

        android.view.View topDiv = new android.view.View(this);
        topDiv.setBackgroundColor(BORDER);
        root.addView(topDiv, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));

        // Scrollable content
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(true);

        android.widget.LinearLayout fields = new android.widget.LinearLayout(this);
        fields.setOrientation(android.widget.LinearLayout.VERTICAL);
        fields.setPadding(dp(16), dp(14), dp(16), dp(8));

        // --- Card 1: Reasoning & Performance ---
        android.widget.LinearLayout perfCard = makeSettingsSection("Reasoning & Performance");

        final boolean canThinkModel = modelSupportsThinking();
        final boolean canThinkDevice = deviceSupportsThinking();
        final long ramGb = getDeviceTotalRamGb();
        final String autoThinkTarget = (canThinkModel && canThinkDevice) ? "low" : "off";
        final String autoThinkReason = !canThinkModel
                ? "model unsupported"
                : (canThinkDevice ? (ramGb + "GB Vulkan") : (ramGb + "GB / low-ram"));
        final String[] thinkLabels = {
                "Auto (" + autoThinkReason + " -> " + autoThinkTarget + ")",
                "Off (fastest, no reasoning)",
                "Low (brief reasoning)",
                "High (deep reasoning)"
        };
        final String[] thinkKeys = {"auto", "off", "low", "high"};
        String savedThink = getPreferences(0).getString("thinking_mode", "auto");
        int thinkIdx = "off".equals(savedThink) ? 1 : ("low".equals(savedThink) ? 2 : ("high".equals(savedThink) ? 3 : 0));

        perfCard.addView(makeFieldLabel("Thinking (Reasoning)", 0));
        android.widget.Spinner thinkSpinner = makeStyledSpinner(thinkLabels, canThinkModel ? thinkIdx : 0, canThinkModel);
        perfCard.addView(thinkSpinner);

        final String detectedChip = detectChipsetLabel();
        final String resolvedName = resolveEffectivePreset();
        final String[] presetLabels = {
                "Auto (" + detectedChip + " -> " + resolvedName + ")",
                "Balanced (IO=8, PF=2, LFU, Chunk=128)",
                "Low-RAM (IO=4, PF=2, LFU, Chunk=128)"
        };
        final String[] presetKeys = {"auto", "balanced", "low_ram"};
        String savedPreset = getPreferences(0).getString("perf_preset", "auto");
        int curIdx = "balanced".equals(savedPreset) ? 1 : ("low_ram".equals(savedPreset) ? 2 : 0);

        perfCard.addView(makeFieldLabel("Performance preset", 12));
        android.widget.Spinner presetSpinner = makeStyledSpinner(presetLabels, curIdx, true);
        perfCard.addView(presetSpinner);

        android.widget.Switch fastBox = addSwitchRow(
                perfCard,
                "Fast Mode (2-bit experts)",
                "Faster decode; enables NPU prefill on Snapdragon phones (slightly less exact).",
                getPreferences(0).getBoolean("fast_mode_q2", false),
                12);

        perfCard.addView(makeFieldLabel("Max reply tokens (1–1024)", 12));
        EditText maxTokensInput = new EditText(this);
        maxTokensInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        maxTokensInput.setText(String.valueOf(getPreferences(0).getInt("max_tokens", 512)));
        styleSettingsInput(maxTokensInput);
        perfCard.addView(maxTokensInput);

        fields.addView(perfCard);

        // --- Card 2: Assistant & Tools ---
        android.widget.LinearLayout assistantCard = makeSettingsSection("Assistant & Tools");

        android.widget.Switch toolsBox = addSwitchRow(
                assistantCard,
                "Device Tools",
                "Timer, alarm, calendar, messages, notes (confirmed in each app; +140 prompt tokens).",
                getPreferences(0).getBoolean(AgentTools.PREF, true),
                0);

        android.widget.LinearLayout sysRow = new android.widget.LinearLayout(this);
        sysRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        sysRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        android.widget.LinearLayout.LayoutParams srlp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        srlp.topMargin = dp(12);
        srlp.bottomMargin = dp(5);
        sysRow.setLayoutParams(srlp);

        android.widget.TextView sysLbl = new android.widget.TextView(this);
        sysLbl.setText("System instruction (saving starts a new chat)");
        sysLbl.setTextColor(TEXT_SOFT);
        sysLbl.setTextSize(12.5f);
        sysRow.addView(sysLbl, new android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        android.widget.TextView resetSys = new android.widget.TextView(this);
        resetSys.setText("Reset");
        resetSys.setTextColor(HOTPINK);
        resetSys.setTextSize(12.5f);
        resetSys.setTypeface(null, android.graphics.Typeface.BOLD);
        resetSys.setPadding(dp(8), dp(2), dp(2), dp(2));
        sysRow.addView(resetSys);
        assistantCard.addView(sysRow);

        EditText system = new EditText(this);
        system.setMinLines(3);
        system.setMaxLines(6);
        system.setGravity(android.view.Gravity.TOP | android.view.Gravity.START);
        system.setFilters(new InputFilter[]{new InputFilter.LengthFilter(2000)});
        system.setText(getPreferences(0).getString("system_text", defaultSystemInstruction()));
        styleSettingsInput(system);
        resetSys.setOnClickListener(v -> system.setText(defaultSystemInstruction()));
        assistantCard.addView(system);

        fields.addView(assistantCard);

        // --- Card 3: Voice ---
        android.widget.LinearLayout voiceCard = makeSettingsSection("Voice");
        voiceCard.addView(makeFieldLabel("Silence before sending, seconds (0.5–5.0)", 0));
        EditText silence = new EditText(this);
        silence.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        silence.setText(String.valueOf(getPreferences(0).getInt("voice_silence_ms", 1500) / 1000.0));
        styleSettingsInput(silence);
        voiceCard.addView(silence);
        fields.addView(voiceCard);

        // --- Card 4: Diagnostics ---
        android.widget.LinearLayout diagCard = makeSettingsSection("Diagnostics");
        android.widget.TextView verLabel = new android.widget.TextView(this);
        verLabel.setText("Build " + ENGINE_BUILD_VERSION + " · " + ramGb + "GB RAM · Thinking " + resolveEffectiveThinking());
        verLabel.setTextColor(TEXT_MUTED);
        verLabel.setTextSize(12.5f);
        verLabel.setPadding(0, 0, 0, dp(10));
        diagCard.addView(verLabel);

        android.widget.Button exportBtn = new android.widget.Button(this);
        exportBtn.setText("Export Chat & Benchmark (.md)");
        exportBtn.setTextColor(LAVENDER);
        exportBtn.setTextSize(13.5f);
        exportBtn.setAllCaps(false);
        exportBtn.setBackground(settingsCardBg(BG, BORDER_STRONG, 10));
        exportBtn.setOnClickListener(v -> exportMarkdownBenchmark());
        diagCard.addView(exportBtn, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        fields.addView(diagCard);

        scroll.addView(fields);
        android.widget.LinearLayout.LayoutParams scrollLp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(scroll, scrollLp);

        // Sticky Footer
        android.view.View botDiv = new android.view.View(this);
        botDiv.setBackgroundColor(BORDER);
        root.addView(botDiv, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));

        android.widget.LinearLayout footer = new android.widget.LinearLayout(this);
        footer.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        footer.setGravity(android.view.Gravity.END | android.view.Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(16), dp(10), dp(16), dp(12));

        android.widget.Button cancelBtn = new android.widget.Button(this);
        cancelBtn.setText("Cancel");
        cancelBtn.setTextColor(TEXT_SOFT);
        cancelBtn.setTextSize(13.5f);
        cancelBtn.setAllCaps(false);
        cancelBtn.setBackground(settingsCardBg(SURFACE_RAISED, BORDER, 10));
        android.widget.LinearLayout.LayoutParams clp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, dp(40));
        clp.rightMargin = dp(10);
        cancelBtn.setPadding(dp(18), 0, dp(18), 0);
        footer.addView(cancelBtn, clp);

        android.widget.Button saveBtn = new android.widget.Button(this);
        saveBtn.setText("Save");
        saveBtn.setTextColor(android.graphics.Color.WHITE);
        saveBtn.setTextSize(13.5f);
        saveBtn.setTypeface(null, android.graphics.Typeface.BOLD);
        saveBtn.setAllCaps(false);
        android.graphics.drawable.GradientDrawable saveBg = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{PURPLE, DEEP_MAGENTA});
        saveBg.setCornerRadius(dp(10));
        saveBtn.setBackground(saveBg);
        saveBtn.setPadding(dp(22), 0, dp(22), 0);
        footer.addView(saveBtn, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)));

        root.addView(footer);

        AlertDialog dialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setView(root)
                .create();

        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        saveBtn.setOnClickListener(v -> {
            double seconds;
            try {
                seconds = Double.parseDouble(silence.getText().toString().replace(',', '.'));
            } catch (NumberFormatException e) {
                silence.setError("Enter 0.5 to 5.0 seconds");
                return;
            }
            if (!Double.isFinite(seconds) || seconds < 0.5 || seconds > 5) {
                silence.setError("Enter 0.5 to 5.0 seconds");
                return;
            }
            int ms = (int) Math.round(seconds * 1000);
            int maxTok;
            try {
                maxTok = Integer.parseInt(maxTokensInput.getText().toString().trim());
            } catch (NumberFormatException e) {
                maxTokensInput.setError("Enter 1 to 1024");
                return;
            }
            if (maxTok < 1 || maxTok > 1024) {
                maxTokensInput.setError("Enter 1 to 1024");
                return;
            }
            String prevSystem = getPreferences(0).getString("system_text", "");
            boolean prevTools = getPreferences(0).getBoolean(AgentTools.PREF, false);
            String nextSystem = system.getText().toString();
            boolean nextTools = toolsBox.isChecked();
            boolean fastMode = fastBox.isChecked();
            getPreferences(0).edit()
                    .putString("system_text", nextSystem)
                    .putInt("voice_silence_ms", ms)
                    .putBoolean("fast_mode_q2", fastMode)
                    .putBoolean(AgentTools.PREF, nextTools)
                    .putInt("max_tokens", maxTok)
                    .putString("perf_preset", presetKeys[presetSpinner.getSelectedItemPosition()])
                    .putString("thinking_mode", canThinkModel ? thinkKeys[thinkSpinner.getSelectedItemPosition()] : "off")
                    .apply();
            applyEngineEnv(fastMode);
            voice.silenceMillis(ms);
            if (!prevSystem.equals(nextSystem) || prevTools != nextTools) {
                clearChat();
            }
            setStatus((fastMode ? "Fast Mode" : "Exact Mode") + " · Thinking: " + resolveEffectiveThinking(), DOT_READY, false);
            dialog.dismiss();
        });

        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.86f);
            int maxW = (int) (getResources().getDisplayMetrics().widthPixels * 0.94f);
            dialog.getWindow().setLayout(maxW, maxH);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (voice != null) voice.foreground();
        if (!busy && messages.getChildCount() == 0) refreshModelCheck();
    }

    @Override
    public void onPause() {
        if (voice != null) voice.background();
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == SpeechLoop.MICROPHONE_REQUEST) {
            voice.permissionResult(results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
        }
    }
}

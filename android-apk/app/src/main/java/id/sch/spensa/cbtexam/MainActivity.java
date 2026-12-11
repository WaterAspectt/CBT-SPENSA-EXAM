package id.sch.spensa.cbtexam;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.admin.DevicePolicyManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.accessibility.AccessibilityManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final String EXPECTED_PACKAGE = "id.sch.spensa.cbtexam";
    private static final String PREFS_NAME = "spensa_cbt_guard_prefs";
    private static final String KEY_PENDING_LOGS = "pending_violation_logs_v9";
    private static final String KEY_LEFT_AT_MS = "exam_left_at_ms";
    private static final String KEY_LEFT_QNUM = "exam_left_qnum";
    private static final String KEY_ORIENTATION_MODE = "orientation_mode_v9";
    private static final int MAX_SERVER_LOGS = 150;

    private FrameLayout rootContainer;
    private WebView webView;
    private FrameLayout privacyCurtain;

    private volatile boolean isExamLocked = false;
    private volatile boolean isDeviceOwnerKiosk = false;
    private volatile boolean wasPinnedDuringExam = false;
    private volatile boolean pinBypassApprovedForDevice = false;
    private volatile boolean pinUnsupportedDetected = false;
    private volatile boolean alarmEnabled = true;
    private volatile boolean isAlarmRinging = false;
    private volatile boolean openingSystemSettingsIntent = false;
    private volatile boolean suppressOwnClipboardEvent = false;
    private volatile int currentQuestionNumber = 1;
    private volatile int lastKnownOrientation = Configuration.ORIENTATION_UNDEFINED;

    private volatile String activeDbUrl = "";
    private volatile String activeSesiId = "";
    private volatile String activeParticipantId = "";
    private volatile String activeClientKey = "";
    private volatile String activeStudentName = "";
    private volatile int activeMaxViolations = 3;
    private volatile boolean activeViolationEnabled = true;
    private volatile int localViolationCount = 0;

    private final Handler securityWatchdog = new Handler(Looper.getMainLooper());
    private final ExecutorService networkExecutor = Executors.newSingleThreadExecutor();
    private final Object logLock = new Object();
    private final Map<String, Long> lastCategoryEventMs = new HashMap<>();

    private long lastDepartureRecordedMs = 0L;
    private long pinPromptFocusGraceUntilMs = 0L;
    private long orientationGraceUntilMs = 0L;
    private int alarmPulseRemaining = 0;

    private ClipboardManager clipboardManager;
    private ClipboardManager.OnPrimaryClipChangedListener clipListener;
    private DisplayManager displayManager;
    private DisplayManager.DisplayListener displayListener;
    private Activity.ScreenCaptureCallback screenCaptureCallback;
    private ToneGenerator alarmToneGenerator;

    private final Runnable alarmPulseTask = new Runnable() {
        @Override
        public void run() {
            if (!isAlarmRinging || !alarmEnabled || alarmPulseRemaining <= 0) {
                stopProctorAlarm();
                return;
            }
            try {
                if (alarmToneGenerator == null) {
                    alarmToneGenerator = new ToneGenerator(AudioManager.STREAM_ALARM, 95);
                }
                alarmToneGenerator.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 420);
            } catch (Exception ignored) {
            }
            alarmPulseRemaining -= 1;
            if (alarmPulseRemaining > 0 && isAlarmRinging) {
                securityWatchdog.postDelayed(this, 680L);
            } else {
                securityWatchdog.postDelayed(MainActivity.this::stopProctorAlarm, 500L);
            }
        }
    };

    private final Runnable securityCheckTask = new Runnable() {
        @Override
        public void run() {
            if (!isExamLocked) return;
            try {
                boolean pinnedNow = isCurrentlyPinned();
                long now = System.currentTimeMillis();

                if (isDeviceOwnerKiosk) {
                    if (!pinnedNow) {
                        try {
                            startLockTask();
                        } catch (Exception ignored) {
                        }
                    }
                    notifyPinGateToJs(false, false);
                } else {
                    if (pinnedNow) {
                        wasPinnedDuringExam = true;
                        pinUnsupportedDetected = false;
                        notifyPinGateToJs(false, false);
                    } else if (wasPinnedDuringExam) {
                        // Siswa baru saja melepas Sematan Layar (geser bawah-ke-atas & tahan)
                        wasPinnedDuringExam = false;
                        setPrivacyCurtainVisible(true);
                        markDepartureTimestamp();
                        triggerProctorAlarm(5);
                        recordSensitiveEvent(
                                "PIN_RELEASED",
                                "Melepas Sematan Layar",
                                "Siswa melepas kunci Sematkan Layar (Screen Pinning) saat ujian sedang berlangsung",
                                true,
                                "danger"
                        );
                        notifyPinGateToJs(true, false);
                    } else if (!pinBypassApprovedForDevice && !openingSystemSettingsIntent) {
                        notifyPinGateToJs(true, pinUnsupportedDetected);
                    }
                }

                // Abaikan cek rasio sesaat ketika orientasi Portrait <-> Landscape baru berubah
                boolean inOrientationGrace = now < orientationGraceUntilMs;
                if (!inOrientationGrace) {
                    if (isInMultiWindowCompat() || isInPipCompat()) {
                        triggerProctorAlarm(4);
                        recordSensitiveEvent(
                                "SPLIT_SCREEN",
                                "Belah Layar / Split-Screen",
                                "Terdeteksi mode Belah Layar (Split-Screen / Picture-in-Picture) aktif saat ujian",
                                true,
                                "danger"
                        );
                    } else if (isFloatingOrShrunkWindow()) {
                        triggerProctorAlarm(4);
                        recordSensitiveEvent(
                                "FLOATING_WINDOW",
                                "Floating Window / Bubble Screen",
                                "Terdeteksi layar mengecil / Floating Window / Pop-up View (Bubble Screen)",
                                true,
                                "danger"
                        );
                    }
                }

                if (hasSecondaryOrVirtualDisplay()) {
                    triggerProctorAlarm(4);
                    recordSensitiveEvent(
                            "VIRTUAL_DISPLAY",
                            "Layar Virtual / Screen Mirroring",
                            "Terdeteksi layar tambahan / screen mirroring / perekam layar aktif selama ujian",
                            true,
                            "danger"
                    );
                }

                enableImmersiveFullscreen();
            } catch (Exception ignored) {
            }
            securityWatchdog.postDelayed(this, 500L);
        }
    };

    private final Runnable pendingFlushTask = new Runnable() {
        @Override
        public void run() {
            if (isExamLocked) {
                networkExecutor.execute(MainActivity.this::flushPendingViolationsBlocking);
                securityWatchdog.postDelayed(this, 4500L);
            }
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        applySavedOrientationMode();
        lastKnownOrientation = getResources().getConfiguration().orientation;
        WebView.setWebContentsDebuggingEnabled(false);

        getWindow().setFlags(
                WindowManager.LayoutParams.FLAG_SECURE | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                WindowManager.LayoutParams.FLAG_SECURE | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        );

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                getWindow().setHideOverlayWindows(true);
            } catch (Exception ignored) {
            }
        }

        rootContainer = new FrameLayout(this);
        webView = new WebView(this);
        webView.setFilterTouchesWhenObscured(true);
        rootContainer.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
        ));

        privacyCurtain = new FrameLayout(this);
        privacyCurtain.setBackgroundColor(Color.parseColor("#0B2A4A"));
        privacyCurtain.setVisibility(View.GONE);
        TextView curtainText = new TextView(this);
        curtainText.setText("CBT SPENSA-EXAM — LAYAR UJIAN TERLINDUNGI");
        curtainText.setTextColor(Color.WHITE);
        curtainText.setTextSize(15f);
        curtainText.setGravity(Gravity.CENTER);
        curtainText.setPadding(32, 32, 32, 32);
        privacyCurtain.addView(curtainText, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
        ));
        rootContainer.addView(privacyCurtain, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
        ));

        setContentView(rootContainer);
        webView.post(() -> {
            enableImmersiveFullscreen();
            applyGestureExclusionSafely();
        });

        setupDeviceOwnerCheck();
        setupClipboardMonitor();
        setupDisplayMonitor();
        setupScreenCaptureDetector();

        final WebViewAssetLoader assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSupportMultipleWindows(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setUserAgentString(settings.getUserAgentString() + " SpensaCBT-Android/9.0");

        webView.setOnLongClickListener(v -> {
            if (isExamLocked) {
                recordSensitiveEvent(
                        "LONG_PRESS",
                        "Tekan Lama / Percobaan Salin",
                        "Siswa mencoba menekan lama layar soal (indikasi percobaan seleksi/salin teks)",
                        false,
                        "warn"
                );
            }
            return true;
        });
        webView.setLongClickable(false);
        webView.setHapticFeedbackEnabled(false);
        webView.addJavascriptInterface(new SpensaJsBridge(), "SpensaAndroid");

        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (request == null || request.getUrl() == null) return true;
                String host = request.getUrl().getHost();
                return host == null || !host.equals("appassets.androidplatform.net");
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (isExamLocked) {
                    recordSensitiveEvent(
                            "BACK_BUTTON",
                            "Menekan Tombol Kembali",
                            "Siswa menekan tombol/gestur Kembali (Back) di HP Android saat ujian berlangsung",
                            true,
                            "danger"
                    );
                    Toast.makeText(
                            MainActivity.this,
                            "Ujian sedang berlangsung. Tindakan ini dicatat pada log pengawas.",
                            Toast.LENGTH_SHORT
                    ).show();
                } else {
                    finishAndRemoveTask();
                }
            }
        });

        webView.loadUrl("https://appassets.androidplatform.net/assets/ujian.html");
    }

    private String getSavedOrientationMode() {
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            String m = prefs.getString(KEY_ORIENTATION_MODE, "auto");
            if ("portrait".equals(m) || "landscape".equals(m) || "auto".equals(m)) return m;
        } catch (Exception ignored) {
        }
        return "auto";
    }

    private void applyOrientationModeInternal(String mode) {
        String clean = ("portrait".equals(mode) || "landscape".equals(mode)) ? mode : "auto";
        try {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putString(KEY_ORIENTATION_MODE, clean)
                    .apply();
        } catch (Exception ignored) {
        }
        orientationGraceUntilMs = System.currentTimeMillis() + 1500L;
        if ("portrait".equals(clean)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        } else if ("landscape".equals(clean)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        } else {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR);
        }
        if (webView != null) {
            webView.postDelayed(this::applyGestureExclusionSafely, 350L);
        }
    }

    private void applySavedOrientationMode() {
        applyOrientationModeInternal(getSavedOrientationMode());
    }

    private void triggerProctorAlarm(final int pulses) {
        if (!alarmEnabled || !isExamLocked || !activeViolationEnabled) return;
        runOnUiThread(() -> {
            alarmPulseRemaining = Math.max(alarmPulseRemaining, pulses);
            if (!isAlarmRinging) {
                isAlarmRinging = true;
                securityWatchdog.removeCallbacks(alarmPulseTask);
                securityWatchdog.post(alarmPulseTask);
            }
        });
    }

    private void stopProctorAlarm() {
        runOnUiThread(() -> {
            isAlarmRinging = false;
            alarmPulseRemaining = 0;
            securityWatchdog.removeCallbacks(alarmPulseTask);
            if (alarmToneGenerator != null) {
                try {
                    alarmToneGenerator.stopTone();
                    alarmToneGenerator.release();
                } catch (Exception ignored) {
                }
                alarmToneGenerator = null;
            }
        });
    }

    private boolean canDrawOverlayCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                return Settings.canDrawOverlays(this);
            } catch (Exception ignored) {
                return false;
            }
        }
        return true;
    }

    private void notifyPinGateToJs(final boolean show, final boolean unsupported) {
        if (webView == null) return;
        final boolean canOverlay = canDrawOverlayCompat();
        runOnUiThread(() -> webView.evaluateJavascript(
                "window.__spensaAndroidPinGate && window.__spensaAndroidPinGate("
                        + (show ? "true" : "false") + ","
                        + (unsupported ? "true" : "false") + ","
                        + (canOverlay ? "true" : "false") + ");",
                null
        ));
    }

    private boolean isGateBlockingActive() {
        return isExamLocked && !isDeviceOwnerKiosk && !isCurrentlyPinned() && !pinBypassApprovedForDevice;
    }

    private void setupDeviceOwnerCheck() {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
            isDeviceOwnerKiosk = dpm != null && dpm.isDeviceOwnerApp(getPackageName());
            if (isDeviceOwnerKiosk) {
                ComponentName admin = new ComponentName(this, KioskDeviceAdminReceiver.class);
                dpm.setLockTaskPackages(admin, new String[]{getPackageName()});
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE);
                }
            }
        } catch (Exception ignored) {
            isDeviceOwnerKiosk = false;
        }
    }

    private void setupClipboardMonitor() {
        try {
            clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboardManager != null) {
                clipListener = () -> {
                    if (!isExamLocked || suppressOwnClipboardEvent) return;
                    clearClipboardSafely();
                    recordSensitiveEvent(
                            "CLIPBOARD_CHANGE",
                            "Perubahan Clipboard Terdeteksi",
                            "Terdeteksi aktivitas salin/ubah isi clipboard selama ujian (clipboard langsung dikosongkan)",
                            false,
                            "warn"
                    );
                };
                clipboardManager.addPrimaryClipChangedListener(clipListener);
            }
        } catch (Exception ignored) {
        }
    }

    private void setupDisplayMonitor() {
        try {
            displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            if (displayManager != null) {
                displayListener = new DisplayManager.DisplayListener() {
                    @Override
                    public void onDisplayAdded(int displayId) {
                        if (isExamLocked && displayId != Display.DEFAULT_DISPLAY) {
                            triggerProctorAlarm(4);
                            recordSensitiveEvent(
                                    "VIRTUAL_DISPLAY",
                                    "Layar Eksternal / Rekam Layar Ditambahkan",
                                    "Terdeteksi layar virtual/mirroring/screen recorder baru tersambung (ID " + displayId + ")",
                                    true,
                                    "danger"
                            );
                        }
                    }
                    @Override public void onDisplayRemoved(int displayId) {}
                    @Override public void onDisplayChanged(int displayId) {}
                };
                displayManager.registerDisplayListener(displayListener, securityWatchdog);
            }
        } catch (Exception ignored) {
        }
    }

    private void setupScreenCaptureDetector() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                screenCaptureCallback = () -> {
                    if (isExamLocked) {
                        triggerProctorAlarm(3);
                        recordSensitiveEvent(
                                "SCREENSHOT_ATTEMPT",
                                "Percobaan Screenshot Layar",
                                "Sistem Android mendeteksi percobaan tangkapan layar (screenshot) saat ujian",
                                true,
                                "danger"
                        );
                    }
                };
                registerScreenCaptureCallback(getMainExecutor(), screenCaptureCallback);
            } catch (Exception ignored) {
            }
        }
    }

    private void setPrivacyCurtainVisible(final boolean show) {
        runOnUiThread(() -> {
            if (privacyCurtain != null) {
                privacyCurtain.setVisibility(show ? View.VISIBLE : View.GONE);
            }
        });
    }

    private void applyGestureExclusionSafely() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        try {
            View decor = getWindow() != null ? getWindow().getDecorView() : null;
            if (decor == null || decor.getWidth() <= 0 || decor.getHeight() <= 0) return;
            int w = decor.getWidth();
            int h = decor.getHeight();
            int edge = Math.min(200, Math.min(w, h) / 4);
            List<Rect> rects = new ArrayList<>();
            rects.add(new Rect(0, Math.max(0, h - edge), w, h));
            rects.add(new Rect(0, 0, edge, h));
            rects.add(new Rect(Math.max(0, w - edge), 0, w, h));
            decor.setSystemGestureExclusionRects(rects);
        } catch (Exception ignored) {
        }
    }

    private boolean isNetworkAvailableNow() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network active = cm.getActiveNetwork();
                if (active == null) return false;
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            } else {
                NetworkInfo info = cm.getActiveNetworkInfo();
                return info != null && info.isConnected();
            }
        } catch (Exception ignored) {
            return true;
        }
    }

    private boolean isVpnActiveNow() {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false;
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network active = cm.getActiveNetwork();
            if (active == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isCurrentlyPinned() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                return am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE;
            }
            return am.isInLockTaskMode();
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isInMultiWindowCompat() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInMultiWindowMode();
    }

    private boolean isInPipCompat() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode();
    }

    private boolean isFloatingOrShrunkWindow() {
        try {
            View decor = getWindow() != null ? getWindow().getDecorView() : null;
            if (decor == null) return false;
            int curW = decor.getWidth();
            int curH = decor.getHeight();
            if (curW <= 0 || curH <= 0) return false;

            int screenW;
            int screenH;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowMetrics maxMetrics = getWindowManager().getMaximumWindowMetrics();
                Rect bounds = maxMetrics.getBounds();
                screenW = bounds.width();
                screenH = bounds.height();
            } else {
                DisplayMetrics dm = new DisplayMetrics();
                getWindowManager().getDefaultDisplay().getRealMetrics(dm);
                screenW = dm.widthPixels;
                screenH = dm.heightPixels;
            }
            if (screenW <= 0 || screenH <= 0) return false;

            float widthRatio = (float) curW / (float) screenW;
            float heightRatio = (float) curH / (float) screenH;
            return widthRatio < 0.90f || heightRatio < 0.86f;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean hasSecondaryOrVirtualDisplay() {
        try {
            if (displayManager == null) return false;
            Display[] displays = displayManager.getDisplays();
            if (displays == null) return false;
            for (Display d : displays) {
                if (d != null && d.getDisplayId() != Display.DEFAULT_DISPLAY) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean isRootedDevice() {
        try {
            String tags = Build.TAGS;
            if (tags != null && tags.contains("test-keys")) return true;
            String[] paths = {
                    "/system/app/Superuser.apk", "/sbin/su", "/system/bin/su",
                    "/system/xbin/su", "/data/local/xbin/su", "/data/local/bin/su",
                    "/su/bin/su", "/sbin/magisk"
            };
            for (String p : paths) {
                if (new File(p).exists()) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean isEmulatorDevice() {
        try {
            String fp = Build.FINGERPRINT != null ? Build.FINGERPRINT.toLowerCase(Locale.ROOT) : "";
            String model = Build.MODEL != null ? Build.MODEL.toLowerCase(Locale.ROOT) : "";
            String prod = Build.PRODUCT != null ? Build.PRODUCT.toLowerCase(Locale.ROOT) : "";
            return fp.contains("generic") || fp.contains("emulator") || model.contains("emulator")
                    || model.contains("android sdk built for") || prod.contains("sdk_gphone")
                    || prod.contains("vbox") || prod.contains("nox");
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean hasActiveAccessibilityServices() {
        try {
            AccessibilityManager am = (AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am == null) return false;
            List<AccessibilityServiceInfo> list = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
            return list != null && !list.isEmpty();
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isVirtualOrClonedEnvironment() {
        try {
            String path = getFilesDir().getAbsolutePath().toLowerCase(Locale.ROOT);
            String[] markers = {
                    "parallel", "virtual", "dualapp", "dualspace", "cloner",
                    "lbe", "dkplugin", "xposed", "lsposed", "taichi", "vmos", "vphone", "sandbox"
            };
            for (String m : markers) {
                if (path.contains(m)) return true;
            }
            return !path.contains(EXPECTED_PACKAGE);
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isAdbEnabled() {
        try {
            return Settings.Global.getInt(getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isDeveloperOptionsEnabled() {
        try {
            return Settings.Global.getInt(getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void clearClipboardSafely() {
        try {
            suppressOwnClipboardEvent = true;
            if (clipboardManager != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    clipboardManager.clearPrimaryClip();
                } else {
                    clipboardManager.setPrimaryClip(ClipData.newPlainText("", ""));
                }
            }
        } catch (Exception ignored) {
        } finally {
            securityWatchdog.postDelayed(() -> suppressOwnClipboardEvent = false, 400L);
        }
    }

    private void markDepartureTimestamp() {
        long now = System.currentTimeMillis();
        synchronized (logLock) {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            if (prefs.getLong(KEY_LEFT_AT_MS, 0L) == 0L) {
                prefs.edit()
                        .putLong(KEY_LEFT_AT_MS, now)
                        .putInt(KEY_LEFT_QNUM, currentQuestionNumber)
                        .apply();
            }
        }
    }

    private void checkAndLogReturnDuration() {
        long leftAt;
        int leftQ;
        synchronized (logLock) {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            leftAt = prefs.getLong(KEY_LEFT_AT_MS, 0L);
            leftQ = prefs.getInt(KEY_LEFT_QNUM, currentQuestionNumber);
            if (leftAt > 0L) {
                prefs.edit().remove(KEY_LEFT_AT_MS).remove(KEY_LEFT_QNUM).apply();
            }
        }
        if (leftAt > 0L && isExamLocked) {
            long awayMs = Math.max(0L, System.currentTimeMillis() - leftAt);
            if (awayMs >= 450L) {
                String secStr = String.format(Locale.US, "%.1f", awayMs / 1000.0);
                recordSensitiveEvent(
                        "RETURN_AFTER_LEAVE",
                        "Kembali Setelah Keluar Layar",
                        "Siswa berada di luar aplikasi ujian selama " + secStr + " detik (meninggalkan pada Soal No. " + leftQ + ")",
                        false,
                        "danger"
                );
            }
        }
    }

    private void recordSensitiveEvent(
            final String categoryKey,
            final String aksi,
            final String rawDetail,
            final boolean isViolationEvent,
            final String tipeLog
    ) {
        if (!isExamLocked) return;
        long now = System.currentTimeMillis();

        synchronized (logLock) {
            Long prevCatTs = lastCategoryEventMs.get(categoryKey);
            if (prevCatTs != null && (now - prevCatTs) < 850L) {
                return;
            }
            boolean isLeaveGroup = "LEAVE_HINT".equals(categoryKey)
                    || "ON_PAUSE".equals(categoryKey)
                    || "ON_STOP".equals(categoryKey)
                    || "UI_HIDDEN".equals(categoryKey)
                    || "TOP_RESUMED_LOST".equals(categoryKey)
                    || "PIN_RELEASED".equals(categoryKey)
                    || "TASK_REMOVED".equals(categoryKey);
            boolean shouldCountViolation = isViolationEvent && activeViolationEnabled;
            if (isLeaveGroup) {
                if (now - lastDepartureRecordedMs < 1500L) {
                    shouldCountViolation = false;
                } else {
                    lastDepartureRecordedMs = now;
                }
            }
            lastCategoryEventMs.put(categoryKey, now);

            final String detailWithQ = "[Soal No. " + currentQuestionNumber + "] " + rawDetail;
            final String dbUrl = activeDbUrl;
            final String sesiId = activeSesiId;
            final String pid = activeParticipantId;
            final String cKey = activeClientKey;
            final int maxP = activeMaxViolations;

            if (dbUrl.isEmpty() || sesiId.isEmpty() || pid.isEmpty()) {
                reportNativeAttemptToJs(detailWithQ, aksi);
                return;
            }

            enqueuePendingViolation(dbUrl, sesiId, pid, cKey, maxP, shouldCountViolation, tipeLog, aksi, detailWithQ, now);
        }

        networkExecutor.execute(this::flushPendingViolationsBlocking);
    }

    private void enqueuePendingViolation(
            String dbUrl, String sesiId, String pid, String clientKey,
            int maxP, boolean countViolation, String tipe, String aksi, String detail, long waktu
    ) {
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            JSONArray arr = new JSONArray(prefs.getString(KEY_PENDING_LOGS, "[]"));
            JSONObject item = new JSONObject();
            item.put("dbUrl", dbUrl);
            item.put("sesiId", sesiId);
            item.put("pid", pid);
            item.put("clientKey", clientKey);
            item.put("maxP", maxP);
            item.put("countViolation", countViolation);
            item.put("tipe", tipe);
            item.put("aksi", aksi);
            item.put("detail", detail);
            item.put("waktu", waktu);
            arr.put(item);
            prefs.edit().putString(KEY_PENDING_LOGS, arr.toString()).commit();
        } catch (Exception ignored) {
        }
    }

    private void flushPendingViolationsBlocking() {
        JSONArray pending;
        synchronized (logLock) {
            try {
                SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                pending = new JSONArray(prefs.getString(KEY_PENDING_LOGS, "[]"));
            } catch (Exception ignored) {
                return;
            }
        }
        if (pending.length() == 0) return;

        JSONArray remaining = new JSONArray();
        for (int i = 0; i < pending.length(); i++) {
            JSONObject ev = pending.optJSONObject(i);
            if (ev == null) continue;
            if (!sendSingleViolationToFirebase(ev)) {
                remaining.put(ev);
            }
        }

        synchronized (logLock) {
            try {
                SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                prefs.edit().putString(KEY_PENDING_LOGS, remaining.toString()).apply();
            } catch (Exception ignored) {
            }
        }
    }

    private boolean sendSingleViolationToFirebase(JSONObject ev) {
        HttpURLConnection getConn = null;
        HttpURLConnection patchConn = null;
        try {
            String baseUrl = ev.optString("dbUrl", "").replaceAll("/+$", "");
            String sesiId = ev.optString("sesiId", "");
            String pid = ev.optString("pid", "");
            if (baseUrl.isEmpty() || sesiId.isEmpty() || pid.isEmpty()) return true;

            String endpoint = baseUrl + "/peserta_sesi/" + sesiId + "/" + pid + ".json";

            getConn = (HttpURLConnection) new URL(endpoint).openConnection();
            getConn.setRequestMethod("GET");
            getConn.setConnectTimeout(3500);
            getConn.setReadTimeout(3500);
            int getCode = getConn.getResponseCode();
            if (getCode < 200 || getCode >= 300) return false;

            String body = readStream(getConn.getInputStream());
            if (body == null || body.trim().equals("null") || body.trim().isEmpty()) return true;

            JSONObject current = new JSONObject(body);
            String curStatus = current.optString("status", "mengerjakan");
            if ("selesai".equals(curStatus)) return true;

            int serverViol = current.optInt("pelanggaran", 0);
            boolean countViolation = ev.optBoolean("countViolation", true);
            int maxP = Math.max(1, ev.optInt("maxP", 3));
            String tipe = ev.optString("tipe", countViolation ? "danger" : "warn");
            String aksi = ev.optString("aksi", "Aktivitas Mencurigakan");
            String detail = ev.optString("detail", "Siswa meninggalkan layar ujian.");
            long waktu = ev.optLong("waktu", System.currentTimeMillis());

            int nextViol = serverViol;
            String nextStatus = curStatus;
            boolean lockedNow = "terkunci".equals(curStatus);

            if (countViolation && !lockedNow) {
                nextViol = Math.max(serverViol, localViolationCount) + 1;
                if (nextViol >= maxP) {
                    nextStatus = "terkunci";
                    lockedNow = true;
                }
            }

            JSONArray nextLogs = new JSONArray();
            if (lockedNow && !"terkunci".equals(curStatus) && countViolation) {
                JSONObject lockEntry = new JSONObject();
                lockEntry.put("waktu", waktu + 1);
                lockEntry.put("tipe", "danger");
                lockEntry.put("aksi", "Layar Terkunci Otomatis");
                lockEntry.put("detail", "Batas pelanggaran tercapai (" + nextViol + "/" + maxP + "). Menunggu pengawas membuka kunci.");
                nextLogs.put(lockEntry);
            }

            JSONObject entry = new JSONObject();
            entry.put("waktu", waktu);
            entry.put("tipe", tipe);
            entry.put("aksi", aksi);
            entry.put("detail", countViolation
                    ? detail + " (Pelanggaran ke-" + nextViol + " dari " + maxP + ")"
                    : detail);
            nextLogs.put(entry);

            Object existingLogsObj = current.opt("logAktivitas");
            if (existingLogsObj instanceof JSONArray) {
                JSONArray prevArr = (JSONArray) existingLogsObj;
                for (int j = 0; j < prevArr.length() && nextLogs.length() < MAX_SERVER_LOGS; j++) {
                    Object item = prevArr.opt(j);
                    if (item != null && item != JSONObject.NULL) {
                        nextLogs.put(item);
                    }
                }
            }

            JSONObject patchPayload = new JSONObject();
            String existingKey = current.optString("clientKey", ev.optString("clientKey", ""));
            if (!existingKey.isEmpty()) patchPayload.put("clientKey", existingKey);
            patchPayload.put("izinkanKeluar", false);
            patchPayload.put("izinkanLoginUlang", false);
            patchPayload.put("pelanggaran", nextViol);
            patchPayload.put("status", nextStatus);
            patchPayload.put("terakhirAktif", waktu);
            patchPayload.put("aktivitasTerakhir", aksi);
            patchPayload.put("logAktivitas", nextLogs);

            patchConn = (HttpURLConnection) new URL(endpoint).openConnection();
            patchConn.setRequestMethod("POST");
            patchConn.setRequestProperty("X-HTTP-Method-Override", "PATCH");
            patchConn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            patchConn.setConnectTimeout(4000);
            patchConn.setReadTimeout(4000);
            patchConn.setDoOutput(true);

            byte[] outBytes = patchPayload.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = patchConn.getOutputStream()) {
                os.write(outBytes);
                os.flush();
            }

            int patchCode = patchConn.getResponseCode();
            if (patchCode >= 200 && patchCode < 300) {
                localViolationCount = nextViol;
                notifyJsViolationSynced(nextViol, lockedNow, aksi, detail);
                return true;
            }
            return false;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (getConn != null) try { getConn.disconnect(); } catch (Exception ignored) {}
            if (patchConn != null) try { patchConn.disconnect(); } catch (Exception ignored) {}
        }
    }

    private String readStream(InputStream is) {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        } catch (Exception ignored) {
        }
        return sb.toString();
    }

    private void notifyJsViolationSynced(final int violCount, final boolean lockedNow, final String aksi, final String detail) {
        if (webView == null) return;
        final String safeAksi = escapeJs(aksi);
        final String safeDetail = escapeJs(detail);
        runOnUiThread(() -> webView.evaluateJavascript(
                "window.__spensaNativeViolationSynced && window.__spensaNativeViolationSynced("
                        + violCount + "," + (lockedNow ? "true" : "false") + ",'"
                        + safeAksi + "','" + safeDetail + "');",
                null
        ));
    }

    private void reportNativeAttemptToJs(final String reason, final String aksi) {
        if (webView == null) return;
        final String safeReason = escapeJs(reason);
        final String safeAksi = escapeJs(aksi);
        runOnUiThread(() -> webView.evaluateJavascript(
                "window.__spensaNativeAttempt && window.__spensaNativeAttempt('" + safeReason + "','" + safeAksi + "');",
                null
        ));
    }

    private String escapeJs(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ").replace("\r", " ");
    }

    private void enableImmersiveFullscreen() {
        try {
            if (getWindow() == null) return;
            View decorView = getWindow().getDecorView();
            if (decorView == null) return;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                getWindow().setDecorFitsSystemWindows(false);
                WindowInsetsController controller = decorView.getWindowInsetsController();
                if (controller == null) controller = getWindow().getInsetsController();
                if (controller != null) {
                    controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            } else {
                decorView.setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_FULLSCREEN
                );
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev != null && isExamLocked) {
            int flags = ev.getFlags();
            boolean obscured = (flags & MotionEvent.FLAG_WINDOW_IS_OBSCURED) != 0;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                obscured = obscured || ((flags & MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0);
            }
            if (obscured) {
                triggerProctorAlarm(4);
                recordSensitiveEvent(
                        "OVERLAY_TOUCH",
                        "Bubble Screen / Overlay Terdeteksi",
                        "Terdeteksi Bubble Screen / Floating App / Game Turbo menutupi sentuhan layar ujian",
                        true,
                        "danger"
                );
                return true;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public void onTopResumedActivityChanged(boolean isTopResumedActivity) {
        super.onTopResumedActivityChanged(isTopResumedActivity);
        if (!isExamLocked || openingSystemSettingsIntent) return;
        if (!isTopResumedActivity) {
            setPrivacyCurtainVisible(true);
            markDepartureTimestamp();
            triggerProctorAlarm(5);
            recordSensitiveEvent(
                    "TOP_RESUMED_LOST",
                    "Geser Keluar / Pindah Aplikasi",
                    "Aplikasi kehilangan status aktif teratas (geser dari bawah ke atas, Recent Apps, atau aplikasi lain muncul)",
                    true,
                    "danger"
            );
            scheduleAggressivePullback();
        } else {
            setPrivacyCurtainVisible(false);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            setPrivacyCurtainVisible(false);
            enableImmersiveFullscreen();
            applyGestureExclusionSafely();
            boolean inOrientGrace = System.currentTimeMillis() < orientationGraceUntilMs;
            if (isExamLocked && !inOrientGrace && (isInMultiWindowCompat() || isFloatingOrShrunkWindow())) {
                recordSensitiveEvent(
                        "FLOATING_WINDOW",
                        "Belah Layar / Floating Window",
                        "Terdeteksi Belah Layar / Floating Window saat kembali ke layar ujian",
                        true,
                        "danger"
                );
            }
        } else if (isExamLocked && !openingSystemSettingsIntent) {
            // Hanya abaikan FOCUS_LOST sesaat untuk dialog sistem "Sematkan aplikasi ini?" setelah klik tombol
            if (System.currentTimeMillis() > pinPromptFocusGraceUntilMs) {
                setPrivacyCurtainVisible(true);
                recordSensitiveEvent(
                        "FOCUS_LOST",
                        "Kehilangan Fokus / Tarik Notifikasi",
                        "Fokus layar terambil oleh gestur geser, bilah notifikasi, panel cepat, Game Turbo, atau bubble chat",
                        true,
                        "danger"
                );
            }
        }
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (newConfig.orientation != lastKnownOrientation && !isInMultiWindowCompat() && !isInPipCompat()) {
            lastKnownOrientation = newConfig.orientation;
            orientationGraceUntilMs = System.currentTimeMillis() + 1500L;
        }
        if (isExamLocked) {
            enableImmersiveFullscreen();
            if (webView != null) webView.postDelayed(this::applyGestureExclusionSafely, 300L);
            if (System.currentTimeMillis() >= orientationGraceUntilMs
                    && (isInMultiWindowCompat() || isInPipCompat() || isFloatingOrShrunkWindow())) {
                recordSensitiveEvent(
                        "CONFIG_RESIZE",
                        "Perubahan Ukuran Jendela",
                        "Mencoba mengubah ukuran jendela (Belah Layar / Floating Window)",
                        true,
                        "danger"
                );
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean cameFromSettings = openingSystemSettingsIntent;
        openingSystemSettingsIntent = false;
        setPrivacyCurtainVisible(false);
        enableImmersiveFullscreen();
        applyGestureExclusionSafely();

        if (!cameFromSettings) {
            checkAndLogReturnDuration();
        }
        networkExecutor.execute(this::flushPendingViolationsBlocking);

        if (isExamLocked) {
            if (isDeviceOwnerKiosk && !isCurrentlyPinned()) {
                try { startLockTask(); } catch (Exception ignored) {}
            } else if (!isDeviceOwnerKiosk && isCurrentlyPinned()) {
                wasPinnedDuringExam = true;
                pinUnsupportedDetected = false;
                notifyPinGateToJs(false, false);
            } else if (!isDeviceOwnerKiosk && !pinBypassApprovedForDevice) {
                notifyPinGateToJs(true, pinUnsupportedDetected);
            }
        }

        if (webView != null) {
            webView.postDelayed(() -> webView.evaluateJavascript(
                    "window.__spensaOnResumeSync && window.__spensaOnResumeSync();",
                    null
            ), 300L);
        }
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (isExamLocked && !openingSystemSettingsIntent) {
            setPrivacyCurtainVisible(true);
            markDepartureTimestamp();
            triggerProctorAlarm(5);
            recordSensitiveEvent(
                    "LEAVE_HINT",
                    "Geser Bawah-ke-Atas / Tombol Home",
                    "Siswa menggeser layar dari bawah ke atas atau menekan tombol Home untuk keluar dari layar ujian",
                    true,
                    "danger"
            );
            scheduleAggressivePullback();
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (isExamLocked && !openingSystemSettingsIntent && level == TRIM_MEMORY_UI_HIDDEN) {
            setPrivacyCurtainVisible(true);
            markDepartureTimestamp();
            triggerProctorAlarm(5);
            recordSensitiveEvent(
                    "UI_HIDDEN",
                    "Layar Ujian Disembunyikan",
                    "Antarmuka ujian berpindah ke latar belakang (siswa membuka layar Home atau aplikasi lain)",
                    true,
                    "danger"
            );
        }
    }

    @Override
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode, @NonNull Configuration newConfig) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig);
        if (isExamLocked && isInMultiWindowMode) {
            triggerProctorAlarm(4);
            recordSensitiveEvent("SPLIT_SCREEN", "Belah Layar / Split-Screen", "Mencoba membuka mode Belah Layar saat ujian", true, "danger");
        }
    }

    @Override
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode) {
        super.onMultiWindowModeChanged(isInMultiWindowMode);
        if (isExamLocked && isInMultiWindowMode) {
            triggerProctorAlarm(4);
            recordSensitiveEvent("SPLIT_SCREEN", "Belah Layar / Split-Screen", "Mencoba membuka mode Belah Layar saat ujian", true, "danger");
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode, @NonNull Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);
        if (isExamLocked && isInPictureInPictureMode) {
            triggerProctorAlarm(4);
            recordSensitiveEvent("PIP_MODE", "Picture-in-Picture", "Mencoba membuka mode Picture-in-Picture saat ujian", true, "danger");
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (isExamLocked && !openingSystemSettingsIntent) {
            setPrivacyCurtainVisible(true);
            markDepartureTimestamp();
            triggerProctorAlarm(5);
            recordSensitiveEvent(
                    "ON_PAUSE",
                    "Keluar / Berpindah Aplikasi",
                    "Aplikasi ujian terjeda karena siswa menggeser ke Home/Recent Apps atau membuka aplikasi lain",
                    true,
                    "danger"
            );
            scheduleAggressivePullback();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (isExamLocked && !openingSystemSettingsIntent) {
            markDepartureTimestamp();
            recordSensitiveEvent(
                    "ON_STOP",
                    "Aplikasi Diletakkan ke Background",
                    "Aplikasi ujian ditutup sementara ke latar belakang (Background)",
                    true,
                    "danger"
            );
            pullTaskToFront();
        }
    }

    private void scheduleAggressivePullback() {
        pullTaskToFront();
        securityWatchdog.postDelayed(() -> {
            if (isExamLocked && !openingSystemSettingsIntent) pullTaskToFront();
        }, 220L);
        securityWatchdog.postDelayed(() -> {
            if (isExamLocked && !openingSystemSettingsIntent) pullTaskToFront();
        }, 550L);
    }

    private void pullTaskToFront() {
        try {
            if (canDrawOverlayCompat()) {
                Intent relaunch = new Intent(getApplicationContext(), MainActivity.class);
                relaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                getApplicationContext().startActivity(relaunch);
                return;
            }
        } catch (Exception ignored) {
        }
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                am.moveTaskToFront(getTaskId(), ActivityManager.MOVE_TASK_WITH_HOME);
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onDestroy() {
        if (isExamLocked) {
            markDepartureTimestamp();
            recordSensitiveEvent(
                    "TASK_REMOVED",
                    "Aplikasi Ditutup Paksa / Clear RAM",
                    "Aplikasi ujian dihentikan dari Recent Apps atau Clear RAM saat sesi ujian masih aktif",
                    true,
                    "danger"
            );
        }
        stopProctorAlarm();
        securityWatchdog.removeCallbacksAndMessages(null);
        try {
            if (clipboardManager != null && clipListener != null) {
                clipboardManager.removePrimaryClipChangedListener(clipListener);
            }
            if (displayManager != null && displayListener != null) {
                displayManager.unregisterDisplayListener(displayListener);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && screenCaptureCallback != null) {
                unregisterScreenCaptureCallback(screenCaptureCallback);
            }
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (isExamLocked && event != null) {
            int kc = event.getKeyCode();
            if (kc == KeyEvent.KEYCODE_BACK
                    || kc == KeyEvent.KEYCODE_APP_SWITCH
                    || kc == KeyEvent.KEYCODE_MENU
                    || kc == KeyEvent.KEYCODE_SEARCH
                    || kc == KeyEvent.KEYCODE_ASSIST
                    || kc == KeyEvent.KEYCODE_VOICE_ASSIST
                    || kc == KeyEvent.KEYCODE_WINDOW
                    || kc == KeyEvent.KEYCODE_NOTIFICATION) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    recordSensitiveEvent(
                            "SYSTEM_KEY",
                            "Menekan Tombol Sistem",
                            "Siswa menekan tombol sistem (Back / Recent Apps / Asisten) saat ujian",
                            true,
                            "danger"
                    );
                }
                return true;
            }
            if (kc == KeyEvent.KEYCODE_VOLUME_DOWN || kc == KeyEvent.KEYCODE_VOLUME_UP) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    recordSensitiveEvent(
                            "VOLUME_KEY",
                            "Menekan Tombol Volume",
                            "Siswa menekan tombol volume fisik (sering dipakai kombinasi screenshot/mengecilkan alarm)",
                            false,
                            "warn"
                    );
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    public class SpensaJsBridge {
        @JavascriptInterface
        public boolean isNetworkConnected() {
            return isNetworkAvailableNow();
        }

        @JavascriptInterface
        public void setOrientationMode(final String mode) {
            runOnUiThread(() -> applyOrientationModeInternal(mode));
        }

        @JavascriptInterface
        public String getOrientationMode() {
            return getSavedOrientationMode();
        }

        @JavascriptInterface
        public void setAlarmEnabled(final boolean enabled) {
            alarmEnabled = enabled;
            if (!enabled) stopProctorAlarm();
        }

        @JavascriptInterface
        public void stopAlarm() {
            stopProctorAlarm();
        }

        @JavascriptInterface
        public void requestPinWithVerification() {
            if (!isExamLocked) return;
            runOnUiThread(() -> {
                if (isCurrentlyPinned()) {
                    wasPinnedDuringExam = true;
                    pinUnsupportedDetected = false;
                    notifyPinGateToJs(false, false);
                    return;
                }
                pinPromptFocusGraceUntilMs = System.currentTimeMillis() + 2600L;
                try {
                    startLockTask();
                } catch (Exception ignored) {
                }
                securityWatchdog.postDelayed(() -> {
                    if (!isExamLocked) return;
                    if (isCurrentlyPinned()) {
                        wasPinnedDuringExam = true;
                        pinUnsupportedDetected = false;
                        notifyPinGateToJs(false, false);
                    } else {
                        pinUnsupportedDetected = true;
                        notifyPinGateToJs(true, true);
                    }
                }, 1600L);
            });
        }

        @JavascriptInterface
        public void openSecuritySettings() {
            runOnUiThread(() -> {
                if (!isGateBlockingActive()) return;
                openingSystemSettingsIntent = true;
                try {
                    startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
                } catch (Exception e) {
                    try {
                        startActivity(new Intent(Settings.ACTION_SETTINGS));
                    } catch (Exception ignored) {
                        openingSystemSettingsIntent = false;
                    }
                }
            });
        }

        @JavascriptInterface
        public void openOverlayPermissionSettings() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
            runOnUiThread(() -> {
                if (!isGateBlockingActive()) return;
                openingSystemSettingsIntent = true;
                try {
                    Intent intent = new Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName())
                    );
                    startActivity(intent);
                } catch (Exception ignored) {
                    openingSystemSettingsIntent = false;
                }
            });
        }

        @JavascriptInterface
        public void bypassPinGateForUnsupportedDevice() {
            if (!isExamLocked) return;
            pinBypassApprovedForDevice = true;
            notifyPinGateToJs(false, false);
        }

        @JavascriptInterface
        public void setCurrentQuestion(final int questionNumber) {
            currentQuestionNumber = Math.max(1, questionNumber);
        }

        @JavascriptInterface
        public void setExamContext(
                final String dbUrl,
                final String sesiId,
                final String participantId,
                final String clientKey,
                final String studentName,
                final int maxViolations,
                final boolean violationEnabled,
                final int currentViolations
        ) {
            activeDbUrl = dbUrl != null ? dbUrl : "";
            activeSesiId = sesiId != null ? sesiId : "";
            activeParticipantId = participantId != null ? participantId : "";
            activeClientKey = clientKey != null ? clientKey : "";
            activeStudentName = studentName != null ? studentName : "";
            activeMaxViolations = Math.max(1, maxViolations);
            activeViolationEnabled = violationEnabled;
            localViolationCount = Math.max(0, currentViolations);
        }

        @JavascriptInterface
        public void syncExamProgress(final int currentViolations, final String status) {
            localViolationCount = Math.max(0, currentViolations);
            if (!"terkunci".equals(status)) {
                stopProctorAlarm();
            }
        }

        @JavascriptInterface
        public String getSecurityReport() {
            JSONObject obj = new JSONObject();
            try {
                String pkg = getPackageName();
                boolean isDebuggable = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
                obj.put("platform", "android-apk");
                obj.put("versionName", "9.0-Final");
                obj.put("packageName", pkg);
                obj.put("packageMismatch", !EXPECTED_PACKAGE.equals(pkg) && !pkg.equals(EXPECTED_PACKAGE + ".debug"));
                obj.put("debuggableFlag", isDebuggable && EXPECTED_PACKAGE.equals(pkg));
                obj.put("debuggerAttached", Debug.isDebuggerConnected() || Debug.waitingForDebugger());
                obj.put("adbEnabled", isAdbEnabled());
                obj.put("devOptionsEnabled", isDeveloperOptionsEnabled());
                obj.put("rooted", isRootedDevice());
                obj.put("emulator", isEmulatorDevice());
                obj.put("accessibilityActive", hasActiveAccessibilityServices());
                obj.put("vpnActive", isVpnActiveNow());
                obj.put("virtualDisplay", hasSecondaryOrVirtualDisplay());
                obj.put("virtualSpace", isVirtualOrClonedEnvironment());
                obj.put("multiWindowNow", isInMultiWindowCompat() || isInPipCompat());
                obj.put("floatingWindowNow", isFloatingOrShrunkWindow());
                obj.put("deviceOwnerKiosk", isDeviceOwnerKiosk);
                obj.put("canDrawOverlay", canDrawOverlayCompat());
                obj.put("isPinned", isCurrentlyPinned());
            } catch (Exception ignored) {
            }
            return obj.toString();
        }

        @JavascriptInterface
        public void setExamLocked(final boolean locked) {
            isExamLocked = locked;
            runOnUiThread(() -> {
                enableImmersiveFullscreen();
                applyGestureExclusionSafely();
                securityWatchdog.removeCallbacks(securityCheckTask);
                securityWatchdog.removeCallbacks(pendingFlushTask);
                if (locked) {
                    clearClipboardSafely();
                    pinBypassApprovedForDevice = false;
                    pinUnsupportedDetected = false;
                    if (isDeviceOwnerKiosk) {
                        try { startLockTask(); } catch (Exception ignored) {}
                        notifyPinGateToJs(false, false);
                    } else if (isCurrentlyPinned()) {
                        wasPinnedDuringExam = true;
                        notifyPinGateToJs(false, false);
                    } else {
                        wasPinnedDuringExam = false;
                        // Tampilkan gerbang 1-ketuk sebelum soal terlihat (tanpa spam dialog berulang)
                        notifyPinGateToJs(true, false);
                    }
                    securityWatchdog.postDelayed(securityCheckTask, 500L);
                    securityWatchdog.postDelayed(pendingFlushTask, 4500L);
                } else {
                    wasPinnedDuringExam = false;
                    pinBypassApprovedForDevice = false;
                    pinUnsupportedDetected = false;
                    openingSystemSettingsIntent = false;
                    stopProctorAlarm();
                    setPrivacyCurtainVisible(false);
                    notifyPinGateToJs(false, false);
                    try {
                        if (isCurrentlyPinned()) stopLockTask();
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void requestPinAgain() {
            requestPinWithVerification();
        }

        @JavascriptInterface
        public void exitApp() {
            if (isExamLocked) {
                triggerProctorAlarm(4);
                recordSensitiveEvent(
                        "FORCE_EXIT_API",
                        "Percobaan Keluar Paksa",
                        "Percobaan memanggil keluar aplikasi saat ujian masih terkunci",
                        true,
                        "danger"
                );
                return;
            }
            runOnUiThread(() -> {
                stopProctorAlarm();
                securityWatchdog.removeCallbacksAndMessages(null);
                try {
                    if (isCurrentlyPinned()) stopLockTask();
                } catch (Exception ignored) {
                }
                finishAndRemoveTask();
                System.exit(0);
            });
        }
    }
}

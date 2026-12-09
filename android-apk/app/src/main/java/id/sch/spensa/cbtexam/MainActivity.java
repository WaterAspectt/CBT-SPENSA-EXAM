package id.sch.spensa.cbtexam;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final String EXPECTED_PACKAGE = "id.sch.spensa.cbtexam";
    private static final String PREFS_NAME = "spensa_cbt_guard_prefs";
    private static final String KEY_PENDING_LOGS = "pending_violation_logs_v7";

    private WebView webView;
    private volatile boolean isExamLocked = false;

    // Konteks sesi ujian aktif agar pelanggaran tetap tercatat langsung ke Firebase via HTTPS
    // bahkan saat siswa menggeser layar dari bawah ke atas (Home/Recent Apps) atau menutup paksa app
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

    private long lastPinPromptMs = 0L;
    private long pinDialogGraceUntilMs = 0L;
    private long lastWindowAlertMs = 0L;
    private long lastOverlayAlertMs = 0L;
    private long lastNativeViolationMs = 0L;

    private final Runnable securityCheckTask = new Runnable() {
        @Override
        public void run() {
            if (!isExamLocked) return;
            try {
                boolean isPinned = isCurrentlyPinned();
                notifyPinStateToJs(!isPinned);
                if (!isPinned) {
                    long now = System.currentTimeMillis();
                    if (now - lastPinPromptMs > 7000L) {
                        requestLockTaskSafely();
                    }
                }

                if (isInMultiWindowCompat() || isInPipCompat()) {
                    reportWindowViolationThrottled(
                            "Belah Layar / Split-Screen",
                            "Terdeteksi mode Belah Layar (Split-Screen / Picture-in-Picture) aktif saat ujian"
                    );
                } else if (isFloatingOrShrunkWindow()) {
                    reportWindowViolationThrottled(
                            "Floating Window / Bubble Screen",
                            "Terdeteksi layar mengecil / Floating Window / Pop-up View (Bubble Screen)"
                    );
                }

                enableImmersiveFullscreen();
            } catch (Exception ignored) {
            }
            securityWatchdog.postDelayed(this, 1800L);
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Langsung masuk ke mode Landscape sejak awal aplikasi dibuka
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);

        // Matikan remote debugging WebView agar tidak bisa di-inspect lewat USB / chrome://inspect
        WebView.setWebContentsDebuggingEnabled(false);

        // Blokir Screenshot, Screen Recording, dan jaga layar tetap menyala
        getWindow().setFlags(
                WindowManager.LayoutParams.FLAG_SECURE | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                WindowManager.LayoutParams.FLAG_SECURE | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        );

        // Android 12+ (API 31+): Sembunyikan seluruh jendela overlay/bubble non-sistem di atas layar ujian
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                getWindow().setHideOverlayWindows(true);
            } catch (Exception ignored) {
            }
        }

        webView = new WebView(this);
        // Tolak sentuhan saat ada overlay/bubble mengambang menutupi layar
        webView.setFilterTouchesWhenObscured(true);
        setContentView(webView);
        webView.post(() -> {
            enableImmersiveFullscreen();
            applyGestureExclusionSafely();
        });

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
        settings.setUserAgentString(settings.getUserAgentString() + " SpensaCBT-Android/7.0");

        webView.setOnLongClickListener(v -> true);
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
                    recordNativeViolation(
                            "Menekan Tombol Kembali",
                            "Siswa menekan tombol Kembali (Back) di HP Android saat ujian berjalan"
                    );
                    Toast.makeText(
                            MainActivity.this,
                            "Ujian sedang berlangsung. Selesaikan dan kumpulkan ujian terlebih dahulu.",
                            Toast.LENGTH_SHORT
                    ).show();
                } else {
                    finishAndRemoveTask();
                }
            }
        });

        webView.loadUrl("https://appassets.androidplatform.net/assets/ujian.html");
    }

    private void requestLockTaskSafely() {
        lastPinPromptMs = System.currentTimeMillis();
        // Beri jeda 5 detik agar dialog sistem "Sematkan aplikasi ini?" tidak terhitung pelanggaran kehilangan fokus
        pinDialogGraceUntilMs = lastPinPromptMs + 5000L;
        try {
            startLockTask();
        } catch (Exception ignored) {
        }
    }

    private void applyGestureExclusionSafely() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        try {
            View decor = getWindow() != null ? getWindow().getDecorView() : null;
            if (decor == null || decor.getWidth() <= 0 || decor.getHeight() <= 0) return;
            int w = decor.getWidth();
            int h = decor.getHeight();
            int barHeight = Math.min(200, h / 5);
            Rect bottomStrip = new Rect(0, Math.max(0, h - barHeight), w, h);
            decor.setSystemGestureExclusionRects(Collections.singletonList(bottomStrip));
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
                if (caps == null) return false;
                return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            } else {
                NetworkInfo info = cm.getActiveNetworkInfo();
                return info != null && info.isConnected();
            }
        } catch (Exception ignored) {
            return true;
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            return isInMultiWindowMode();
        }
        return false;
    }

    private boolean isInPipCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return isInPictureInPictureMode();
        }
        return false;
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
            return widthRatio < 0.85f || heightRatio < 0.80f;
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

    private void clearClipboardSafely() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    cm.clearPrimaryClip();
                } else {
                    cm.setPrimaryClip(ClipData.newPlainText("", ""));
                }
            }
        } catch (Exception ignored) {
        }
    }

    // =========================================================================
    // PENCATATAN PELANGGARAN JALUR GANDA (NATIVE HTTPS REST + QUEUE + JS SYNC)
    // Menjamin geser dari bawah ke atas / keluar app TETAP tercatat di log guru!
    // =========================================================================
    private void recordNativeViolation(final String aksi, final String detail) {
        if (!isExamLocked) return;
        long now = System.currentTimeMillis();
        synchronized (logLock) {
            if (now - lastNativeViolationMs < 2000L) {
                return;
            }
            lastNativeViolationMs = now;
        }

        final String dbUrl = activeDbUrl;
        final String sesiId = activeSesiId;
        final String pid = activeParticipantId;
        final String cKey = activeClientKey;
        final int maxP = activeMaxViolations;
        final boolean violOn = activeViolationEnabled;

        // Jika konteks sesi belum tersedia (fallback), kirim lewat JS biasa
        if (dbUrl.isEmpty() || sesiId.isEmpty() || pid.isEmpty()) {
            reportNativeAttemptToJs(detail, aksi);
            return;
        }

        // Jika guru menonaktifkan pelanggaran untuk sesi ini, tetap catat info tanpa mengunci
        final boolean countViolation = violOn;
        final long eventTime = now;

        // 1. Simpan dulu ke antrean lokal SharedPreferences (tahan jika sinyal putus atau app ditutup paksa)
        enqueuePendingViolation(dbUrl, sesiId, pid, cKey, maxP, countViolation, aksi, detail, eventTime);

        // 2. Langsung kirim ke Firebase RTDB di background thread native (tidak terhenti meski WebView dijeda OS)
        networkExecutor.execute(this::flushPendingViolationsBlocking);
    }

    private void enqueuePendingViolation(
            String dbUrl, String sesiId, String pid, String clientKey,
            int maxP, boolean countViolation, String aksi, String detail, long waktu
    ) {
        synchronized (logLock) {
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
                item.put("aksi", aksi);
                item.put("detail", detail);
                item.put("waktu", waktu);
                arr.put(item);
                prefs.edit().putString(KEY_PENDING_LOGS, arr.toString()).apply();
            } catch (Exception ignored) {
            }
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
            boolean ok = sendSingleViolationToFirebase(ev);
            if (!ok) {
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

            // Langkah 1: GET data peserta saat ini dari server
            getConn = (HttpURLConnection) new URL(endpoint).openConnection();
            getConn.setRequestMethod("GET");
            getConn.setConnectTimeout(3500);
            getConn.setReadTimeout(3500);
            int getCode = getConn.getResponseCode();
            if (getCode < 200 || getCode >= 300) return false;

            String body = readStream(getConn.getInputStream());
            if (body == null || body.trim().equals("null") || body.trim().isEmpty()) {
                return true;
            }

            JSONObject current = new JSONObject(body);
            String curStatus = current.optString("status", "mengerjakan");
            if ("selesai".equals(curStatus)) {
                return true;
            }

            int serverViol = current.optInt("pelanggaran", 0);
            boolean countViolation = ev.optBoolean("countViolation", true);
            int maxP = Math.max(1, ev.optInt("maxP", 3));
            String aksi = ev.optString("aksi", "Keluar / Geser Layar");
            String detail = ev.optString("detail", "Siswa meninggalkan layar ujian.");
            long waktu = ev.optLong("waktu", System.currentTimeMillis());

            int nextViol = serverViol;
            String nextStatus = curStatus;
            boolean lockedNow = "terkunci".equals(curStatus);

            if (countViolation) {
                if (!lockedNow) {
                    nextViol = Math.max(serverViol, localViolationCount) + 1;
                    if (nextViol >= maxP) {
                        nextStatus = "terkunci";
                        lockedNow = true;
                    }
                }
            }

            // Susun logAktivitas baru (paling baru di indeks 0, maks 80 entri)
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
            entry.put("tipe", countViolation ? "danger" : "warn");
            entry.put("aksi", aksi);
            entry.put("detail", countViolation
                    ? detail + " (Pelanggaran ke-" + nextViol + " dari " + maxP + ")"
                    : detail + " (Mode tanpa pelanggaran)");
            nextLogs.put(entry);

            Object existingLogsObj = current.opt("logAktivitas");
            if (existingLogsObj instanceof JSONArray) {
                JSONArray prevArr = (JSONArray) existingLogsObj;
                for (int j = 0; j < prevArr.length() && nextLogs.length() < 80; j++) {
                    Object item = prevArr.opt(j);
                    if (item != null && item != JSONObject.NULL) {
                        nextLogs.put(item);
                    }
                }
            }

            JSONObject patchPayload = new JSONObject();
            patchPayload.put("pelanggaran", nextViol);
            patchPayload.put("status", nextStatus);
            patchPayload.put("terakhirAktif", waktu);
            patchPayload.put("aktivitasTerakhir", aksi);
            patchPayload.put("logAktivitas", nextLogs);

            // Langkah 2: PATCH ke Firebase RTDB via POST + X-HTTP-Method-Override: PATCH (kompatibel di semua versi Android)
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
            if (getConn != null) {
                try { getConn.disconnect(); } catch (Exception ignored) {}
            }
            if (patchConn != null) {
                try { patchConn.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    private String readStream(InputStream is) {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
        } catch (Exception ignored) {
        }
        return sb.toString();
    }

    private void reportWindowViolationThrottled(final String aksi, final String reason) {
        long now = System.currentTimeMillis();
        if (now - lastWindowAlertMs < 2500L) return;
        lastWindowAlertMs = now;
        recordNativeViolation(aksi, reason);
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

    private void notifyPinStateToJs(final boolean needPin) {
        if (webView == null) return;
        runOnUiThread(() -> webView.evaluateJavascript(
                "window.__spensaAndroidPinNotice && window.__spensaAndroidPinNotice(" + (needPin ? "true" : "false") + ");",
                null
        ));
    }

    private void enableImmersiveFullscreen() {
        try {
            if (getWindow() == null) return;
            View decorView = getWindow().getDecorView();
            if (decorView == null) return;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                getWindow().setDecorFitsSystemWindows(false);
                WindowInsetsController controller = decorView.getWindowInsetsController();
                if (controller == null) {
                    controller = getWindow().getInsetsController();
                }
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
                long now = System.currentTimeMillis();
                if (now - lastOverlayAlertMs > 2500L) {
                    lastOverlayAlertMs = now;
                    recordNativeViolation(
                            "Bubble Screen / Overlay Terdeteksi",
                            "Terdeteksi Bubble Screen / Floating App / Overlay menutupi layar ujian"
                    );
                }
                return true;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            enableImmersiveFullscreen();
            applyGestureExclusionSafely();
            if (isExamLocked && (isInMultiWindowCompat() || isFloatingOrShrunkWindow())) {
                reportWindowViolationThrottled(
                        "Belah Layar / Floating Window",
                        "Terdeteksi Belah Layar / Floating Window saat kembali ke layar ujian"
                );
            }
        } else if (isExamLocked) {
            // Abaikan kehilangan fokus sesaat tepat ketika dialog sistem Screen Pinning muncul
            if (System.currentTimeMillis() > pinDialogGraceUntilMs) {
                recordNativeViolation(
                        "Kehilangan Fokus Layar",
                        "Fokus layar terambil oleh geseran gestur, Bubble Chat, Bilah Notifikasi, atau Aplikasi Mengambang"
                );
            }
        }
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (isExamLocked) {
            enableImmersiveFullscreen();
            applyGestureExclusionSafely();
            if (isInMultiWindowCompat() || isInPipCompat() || isFloatingOrShrunkWindow()) {
                reportWindowViolationThrottled(
                        "Belah Layar / Floating Window",
                        "Mencoba mengubah ukuran jendela (Belah Layar / Floating Window)"
                );
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        enableImmersiveFullscreen();
        applyGestureExclusionSafely();
        networkExecutor.execute(this::flushPendingViolationsBlocking);
        if (isExamLocked && !isCurrentlyPinned()) {
            long now = System.currentTimeMillis();
            if (now - lastPinPromptMs > 4000L) {
                requestLockTaskSafely();
            }
        }
        if (webView != null) {
            webView.postDelayed(() -> webView.evaluateJavascript(
                    "window.__spensaOnResumeSync && window.__spensaOnResumeSync();",
                    null
            ), 350L);
        }
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (isExamLocked) {
            recordNativeViolation(
                    "Keluar / Geser Layar (Home / Recent Apps)",
                    "Siswa menggeser layar dari bawah ke atas atau menekan tombol Home untuk meninggalkan aplikasi ujian"
            );
            pullTaskToFront();
        }
    }

    @Override
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode, @NonNull Configuration newConfig) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig);
        if (isExamLocked && isInMultiWindowMode) {
            reportWindowViolationThrottled(
                    "Belah Layar / Split-Screen",
                    "Mencoba membuka mode Belah Layar (Split-Screen / Multi-Window) saat ujian"
            );
        }
    }

    @Override
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode) {
        super.onMultiWindowModeChanged(isInMultiWindowMode);
        if (isExamLocked && isInMultiWindowMode) {
            reportWindowViolationThrottled(
                    "Belah Layar / Split-Screen",
                    "Mencoba membuka mode Belah Layar (Split-Screen / Multi-Window) saat ujian"
            );
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode, @NonNull Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);
        if (isExamLocked && isInPictureInPictureMode) {
            reportWindowViolationThrottled(
                    "Picture-in-Picture / Jendela Mengambang",
                    "Mencoba membuka mode Picture-in-Picture / Jendela Mengambang"
            );
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (isExamLocked) {
            recordNativeViolation(
                    "Keluar / Berpindah Aplikasi",
                    "Aplikasi ujian terjeda karena siswa keluar ke Home / Recent Apps atau membuka aplikasi lain"
            );
            pullTaskToFront();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (isExamLocked) {
            recordNativeViolation(
                    "Aplikasi Diletakkan ke Background",
                    "Aplikasi ujian berpindah ke latar belakang (Background)"
            );
            pullTaskToFront();
        }
    }

    private void pullTaskToFront() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                am.moveTaskToFront(getTaskId(), 0);
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onDestroy() {
        securityWatchdog.removeCallbacksAndMessages(null);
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
                    recordNativeViolation(
                            "Menekan Tombol Sistem",
                            "Siswa menekan tombol sistem (Back / Recent Apps / Asisten) di HP Android"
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
        }

        @JavascriptInterface
        public String getSecurityReport() {
            JSONObject obj = new JSONObject();
            try {
                String pkg = getPackageName();
                boolean isDebuggable = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
                obj.put("platform", "android-apk");
                obj.put("versionName", "7.0-Final");
                obj.put("packageName", pkg);
                obj.put("packageMismatch", !EXPECTED_PACKAGE.equals(pkg) && !pkg.equals(EXPECTED_PACKAGE + ".debug"));
                obj.put("debuggableFlag", isDebuggable && EXPECTED_PACKAGE.equals(pkg));
                obj.put("debuggerAttached", Debug.isDebuggerConnected() || Debug.waitingForDebugger());
                obj.put("adbEnabled", isAdbEnabled());
                obj.put("virtualSpace", isVirtualOrClonedEnvironment());
                obj.put("multiWindowNow", isInMultiWindowCompat() || isInPipCompat());
                obj.put("floatingWindowNow", isFloatingOrShrunkWindow());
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
                try {
                    if (locked) {
                        clearClipboardSafely();
                        requestLockTaskSafely();
                        securityWatchdog.postDelayed(securityCheckTask, 1800L);
                    } else {
                        notifyPinStateToJs(false);
                        stopLockTask();
                    }
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void requestPinAgain() {
            if (!isExamLocked) return;
            runOnUiThread(MainActivity.this::requestLockTaskSafely);
        }

        @JavascriptInterface
        public void exitApp() {
            if (isExamLocked) {
                recordNativeViolation(
                        "Percobaan Keluar Paksa",
                        "Percobaan memanggil keluar aplikasi saat ujian masih terkunci"
                );
                return;
            }
            runOnUiThread(() -> {
                securityWatchdog.removeCallbacksAndMessages(null);
                try {
                    stopLockTask();
                } catch (Exception ignored) {
                }
                finishAndRemoveTask();
                System.exit(0);
            });
        }
    }
}

package app.sheinpatches.extension.shein;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

/**
 * Runtime code for the "Auto claim daily coins" patch.
 *
 * All app-side details below were read from the public SHEIN APK
 * com.zzkko 15.8.2 (versionCode 2997). SHEIN has no native claim API:
 * the daily check-in is an H5 page ("/h5/check_in") opened in the app
 * WebView. The only native check-in API is the status endpoint
 * "/user/checkin/show_widget".
 *
 * Flow:
 * 1. install(Context) is called from the patched Application.onCreate.
 *    It registers ActivityLifecycleCallbacks so every return to the
 *    foreground (including the return from sign-in) runs the check.
 * 2. claimIfDue() reads the real SHEIN account id and token from the app
 *    storage, checks the once-per-day guard, then calls the real status
 *    endpoint with the app's own headers and the real JSON body.
 * 3. If the status says the account is not checked in today, it loads the
 *    real H5 check-in page in an invisible WebView so the page itself
 *    sends the claim request. No claim URL or body is guessed.
 * 4. A short popup message (Toast) tells the user when today's reward is
 *    already done, when the claim page opens, and whether the status
 *    endpoint then confirms the claim. No notification permission is needed.
 * 5. All errors are swallowed. The patch must not disturb the app.
 */
@SuppressWarnings("unused")
public final class SheinDailyCoinsPatch {

    /**
     * Real status endpoint used by the app's check-in widget
     * (CheckInRequest + BaseUrlConstant.a + "/user/checkin/show_widget").
     */
    private static final String STATUS_ENDPOINT =
        "https://api-service.shein.com/user/checkin/show_widget";

    /**
     * Default check-in H5 page. The app reads its URL from MMKV
     * "regulars_mmkv_id" / "key_check_in_url_v2" and falls back to this.
     */
    private static final String DEFAULT_CHECK_IN_URL =
        "https://api-shein.shein.com/h5/check_in";

    private static final String PREFS_NAME = "morphe_shein_daily_coins";
    private static final String KEY_ATTEMPTED_PREFIX = "attempted_";

    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 15000;
    private static final long H5_CLAIM_LIFETIME_MS = 30000L;
    private static final long CLAIM_VERIFY_FIRST_DELAY_MS = 12000L;
    private static final long CLAIM_VERIFY_RETRY_DELAY_MS = 8000L;
    private static final int CLAIM_VERIFY_ATTEMPTS = 2;

    private static final String TOAST_ALREADY_DONE =
        "SHEIN daily check-in: already done today";
    private static final String TOAST_CLAIMING =
        "SHEIN daily check-in: claiming coins...";
    private static final String TOAST_DONE =
        "SHEIN daily check-in: done today";
    private static final String TOAST_NOT_CONFIRMED =
        "SHEIN daily check-in: could not confirm";

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor((runnable) -> {
        Thread thread = new Thread(runnable, "morpheSheinDailyCoins");
        thread.setDaemon(true);
        return thread;
    });

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static final AtomicBoolean QUEUED = new AtomicBoolean();
    private static final Object GUARD_LOCK = new Object();
    private static final Set<WebView> ACTIVE_WEBVIEWS =
        Collections.newSetFromMap(new ConcurrentHashMap<WebView, Boolean>());

    private static volatile Context appContext;

    private SheinDailyCoinsPatch() {
    }

    /** Called from the patched Application.onCreate. Must never throw. */
    public static void install(Context context) {
        if (context == null || !INSTALLED.compareAndSet(false, true)) {
            return;
        }
        try {
            Context app = context.getApplicationContext();
            if (app == null) {
                app = context;
            }
            appContext = app;
            if (app instanceof Application) {
                ((Application) app).registerActivityLifecycleCallbacks(new Lifecycle());
            }
        } catch (Throwable ignored) {
            // Keep the app working even if registration fails.
        }
        scheduleClaim();
    }

    private static final class Lifecycle implements Application.ActivityLifecycleCallbacks {
        @Override
        public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
        }

        @Override
        public void onActivityStarted(Activity activity) {
        }

        @Override
        public void onActivityResumed(Activity activity) {
            // Covers opening the app and coming back from the sign-in flow.
            scheduleClaim();
        }

        @Override
        public void onActivityPaused(Activity activity) {
        }

        @Override
        public void onActivityStopped(Activity activity) {
        }

        @Override
        public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
        }

        @Override
        public void onActivityDestroyed(Activity activity) {
        }
    }

    private static void scheduleClaim() {
        if (appContext == null || !QUEUED.compareAndSet(false, true)) {
            return;
        }
        try {
            WORKER.execute(() -> {
                QUEUED.set(false);
                try {
                    claimIfDue();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
            QUEUED.set(false);
        }
    }

    private static void claimIfDue() {
        Context context = appContext;
        if (context == null) {
            return;
        }
        Session session = readSession(context);
        if (session == null) {
            // Not signed in. No guard is written, so a later resume after
            // sign-in can still claim today.
            return;
        }
        String accountKey = sha256Hex(session.memberId);
        String today = today();

        SharedPreferences guard = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        synchronized (GUARD_LOCK) {
            // Once-per-day-per-account guard. Written BEFORE any request,
            // so repeated resumes or app restarts cannot run twice today,
            // even when the first attempt failed or was interrupted.
            if (today.equals(guard.getString(KEY_ATTEMPTED_PREFIX + accountKey, null))) {
                return;
            }
            guard.edit()
                .putString(KEY_ATTEMPTED_PREFIX + accountKey, today)
                .commit();
        }

        Map<String, String> headers = collectAppHeaders(STATUS_ENDPOINT, session);
        if (isSignedInToday(requestStatus(headers))) {
            // Reward is already claimed for today. Do not open the H5 page.
            pruneOldEntries(guard, today);
            showToast(TOAST_ALREADY_DONE);
            return;
        }

        // No native claim API exists. Open the real check-in H5 page in an
        // invisible WebView; the page itself sends the claim request with
        // the app's session cookies.
        launchH5Claim(context);
        pruneOldEntries(guard, today);
        showToast(TOAST_CLAIMING);
        showToast(waitForClaimResult(headers) ? TOAST_DONE : TOAST_NOT_CONFIRMED);
    }

    /**
     * Checks the real status endpoint again after the H5 page loaded.
     * Returns true when the status now says the account is checked in today.
     */
    private static boolean waitForClaimResult(Map<String, String> headers) {
        for (int attempt = 0; attempt < CLAIM_VERIFY_ATTEMPTS; attempt++) {
            try {
                Thread.sleep(attempt == 0
                    ? CLAIM_VERIFY_FIRST_DELAY_MS
                    : CLAIM_VERIFY_RETRY_DELAY_MS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (isSignedInToday(requestStatus(headers))) {
                return true;
            }
        }
        return false;
    }

    /** Shows a short popup message over the app. Works without notification permission. */
    private static void showToast(final String message) {
        final Context context = appContext;
        if (context == null) {
            return;
        }
        try {
            Handler main = new Handler(Looper.getMainLooper());
            main.post(() -> {
                try {
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /**
     * Reads the real account id and token from the app's own getters.
     * SharedPref.getMemberId(Context) reads MMKV "userInfo" key "member_id".
     * SharedPref.getUserToken(Context) reads MMKV default id key "key_user_token".
     */
    private static Session readSession(Context context) {
        try {
            Class<?> sharedPref = Class.forName("com.zzkko.base.util.SharedPref");
            Method getMemberId = sharedPref.getMethod("getMemberId", Context.class);
            Method getUserToken = sharedPref.getMethod("getUserToken", Context.class);
            Object rawId = getMemberId.invoke(null, context);
            Object rawToken = getUserToken.invoke(null, context);
            if (!(rawId instanceof String) || !(rawToken instanceof String)) {
                return null;
            }
            String memberId = ((String) rawId).trim();
            String token = ((String) rawToken).trim();
            if (memberId.isEmpty() || token.isEmpty()) {
                // Signed out, or login is still in progress.
                return null;
            }
            return new Session(memberId, token);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Builds the same headers the app sends: RequestBuilder type 2 (POST with
     * a JSON body) plus HeaderUtil.addGlobalHeaderToSingleRequest(...), which
     * adds token, sessionkey, NewUid, SmDeviceId, armorToken, user-agent and
     * the other global headers. Falls back to the global header map if the
     * app classes differ.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, String> collectAppHeaders(String url, Session session) {
        HashMap<String, String> headers = new HashMap<>();
        try {
            Class<?> builderClass = Class.forName("com.zzkko.base.network.base.RequestBuilder");
            Object builder = builderClass.getConstructor(int.class).newInstance(2);
            builderClass.getField("h").set(builder, url);
            Class<?> headerUtil = Class.forName("com.zzkko.base.network.HeaderUtil");
            headerUtil
                .getMethod("addGlobalHeaderToSingleRequest", builderClass, boolean.class)
                .invoke(null, builder, true);
            Object raw = builderClass.getField("l").get(builder);
            if (raw instanceof Map) {
                headers.putAll((Map<String, String>) raw);
            }
        } catch (Throwable ignored) {
        }
        if (headers.isEmpty()) {
            try {
                Class<?> headerUtil = Class.forName("com.zzkko.base.network.HeaderUtil");
                Object raw = headerUtil.getMethod("getGlobalHeaders").invoke(null);
                if (raw instanceof Map) {
                    headers.putAll((Map<String, String>) raw);
                }
            } catch (Throwable ignored) {
            }
            putIfAbsent(headers, "Accept", "application/json");
            putIfAbsent(headers, "SiteUID", "android");
            putIfAbsent(headers, "AppName", "shein app");
            putIfAbsent(headers, "ClientId", "100");
            putIfAbsent(headers, "platform", "app-native");
            putIfAbsent(headers, "token", session.token);
            putIfAbsent(headers, "NewUid", session.memberId);
        }
        putIfAbsent(headers, "Accept", "application/json");
        headers.put("Content-Type", "application/json; charset=utf-8");
        return headers;
    }

    private static void putIfAbsent(Map<String, String> map, String key, String value) {
        if (value == null) {
            return;
        }
        for (String existing : map.keySet()) {
            if (existing != null && existing.equalsIgnoreCase(key)) {
                return;
            }
        }
        map.put(key, value);
    }

    /**
     * POSTs the real status request body {"time_zone":"<tz>"} and returns the
     * "info" object of the response, or null on any failure.
     */
    private static JSONObject requestStatus(Map<String, String> headers) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(STATUS_ENDPOINT);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setDoOutput(true);
            connection.setUseCaches(false);

            for (Map.Entry<String, String> header : headers.entrySet()) {
                if (header.getKey() != null && header.getValue() != null) {
                    connection.setRequestProperty(header.getKey(), header.getValue());
                }
            }

            JSONObject body = new JSONObject();
            body.put("time_zone", TimeZone.getDefault().getID());
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(bytes);
            }

            int status = connection.getResponseCode();
            String responseBody = readBody(connection, status);
            if (status < 200 || status >= 300) {
                return null;
            }
            JSONObject root = new JSONObject(responseBody);
            if (!"0".equals(root.optString("code", ""))) {
                return null;
            }
            JSONObject info = root.optJSONObject("info");
            return info != null ? info : new JSONObject();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    /** Real CheckInResult fields: is_checkin == "1" and timestamp is today. */
    private static boolean isSignedInToday(JSONObject info) {
        if (info == null) {
            return false;
        }
        try {
            if (!"1".equals(info.optString("is_checkin", ""))) {
                return false;
            }
            String timestamp = info.optString("timestamp", "").trim();
            if (timestamp.isEmpty()) {
                return true;
            }
            long millis = Long.parseLong(timestamp);
            if (millis > 0 && millis < 100000000000L) {
                millis *= 1000L;
            }
            Calendar signed = Calendar.getInstance();
            signed.setTimeInMillis(millis);
            Calendar now = Calendar.getInstance();
            return signed.get(Calendar.YEAR) == now.get(Calendar.YEAR)
                && signed.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Reads the real check-in H5 URL cached by the app, or the default
     * https://api-shein.shein.com/h5/check_in.
     */
    private static String readCheckInUrl() {
        try {
            Class<?> mmkvUtils = Class.forName("com.zzkko.base.util.MMkvUtils");
            Method m = mmkvUtils.getMethod(
                "m", String.class, String.class, String.class);
            Object value = m.invoke(null, "regulars_mmkv_id", "key_check_in_url_v2",
                DEFAULT_CHECK_IN_URL);
            if (value instanceof String) {
                String url = ((String) value).trim();
                if (url.startsWith("https://") && url.contains("check_in")) {
                    return url;
                }
            }
        } catch (Throwable ignored) {
        }
        return DEFAULT_CHECK_IN_URL;
    }

    /** Loads the real H5 check-in page in an invisible WebView. */
    private static void launchH5Claim(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        final Context webContext = app;
        try {
            Handler main = new Handler(Looper.getMainLooper());
            main.post(() -> {
                WebView webView = null;
                try {
                    webView = new WebView(webContext);
                    WebSettings settings = webView.getSettings();
                    settings.setJavaScriptEnabled(true);
                    settings.setDomStorageEnabled(true);
                    webView.setVisibility(View.GONE);
                    webView.setWebViewClient(new WebViewClient());
                    final WebView kept = webView;
                    ACTIVE_WEBVIEWS.add(kept);
                    kept.loadUrl(readCheckInUrl());
                    main.postDelayed(() -> {
                        try {
                            kept.stopLoading();
                            kept.destroy();
                        } catch (Throwable ignored) {
                        }
                        ACTIVE_WEBVIEWS.remove(kept);
                    }, H5_CLAIM_LIFETIME_MS);
                } catch (Throwable ignored) {
                    if (webView != null) {
                        try {
                            webView.destroy();
                        } catch (Throwable ignored2) {
                        }
                        ACTIVE_WEBVIEWS.remove(webView);
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static String readBody(HttpURLConnection connection, int status) {
        try (InputStream stream = (status >= 200 && status < 300)
            ? connection.getInputStream()
            : connection.getErrorStream()) {
            if (stream == null) {
                return "";
            }
            StringBuilder builder = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    builder.append(line);
                }
            }
            return builder.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Removes guard entries from previous days so the prefs file does not grow. */
    private static void pruneOldEntries(SharedPreferences guard, String today) {
        try {
            SharedPreferences.Editor editor = null;
            for (Map.Entry<String, ?> entry : guard.getAll().entrySet()) {
                String key = entry.getKey();
                if (!key.startsWith(KEY_ATTEMPTED_PREFIX)) {
                    continue;
                }
                if (today.equals(entry.getValue())) {
                    continue;
                }
                if (editor == null) {
                    editor = guard.edit();
                }
                editor.remove(key);
            }
            if (editor != null) {
                editor.commit();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Throwable ignored) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private static final class Session {
        /** Real account id (member_id) from MMKV "userInfo". */
        final String memberId;
        /** Real token from MMKV key "key_user_token". */
        final String token;

        Session(String memberId, String token) {
            this.memberId = memberId;
            this.token = token;
        }
    }
}

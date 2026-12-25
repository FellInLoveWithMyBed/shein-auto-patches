package app.sheinpatches.extension.shein;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

/**
 * Runtime code for the "Auto claim daily coins" patch.
 *
 * Flow:
 * 1. install(Context) is called from the patched Application.onCreate.
 *    It registers ActivityLifecycleCallbacks so every return to the foreground
 *    (including the return from the sign-in screens) runs the claim check.
 * 2. claimIfDue() looks up the signed-in account, checks the once-per-day guard
 *    and, only when no attempt was made today for this account, sends the claim.
 * 3. All errors are swallowed. The patch must not disturb the app.
 *
 * ASSUMPTION: the claim endpoint, method, payload and auth headers below are
 * NOT confirmed against a real SHEIN build. See CLAIM_ENDPOINT, buildHeaders()
 * and buildBody(). Verify them with a proxy capture of the in-app coins page
 * and update the constants here.
 */
@SuppressWarnings("unused")
public final class SheinDailyCoinsPatch {

    /**
     * Best-effort claim endpoint. The SHEIN web check-in page is served from
     * https://api-shein.shein.com/h5/check_in/check_share, so the claim is
     * assumed to live under the same h5/check_in path on api-shein.shein.com.
     * NOT CONFIRMED. Change this single constant after capturing the real request.
     */
    private static final String CLAIM_ENDPOINT = "https://api-shein.shein.com/h5/check_in/check_in";

    private static final String PREFS_NAME = "morphe_shein_daily_coins";
    private static final String KEY_ATTEMPTED_PREFIX = "attempted_";
    private static final String KEY_CLAIMED_PREFIX = "claimed_";

    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 15000;

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor((runnable) -> {
        Thread thread = new Thread(runnable, "morpheSheinDailyCoins");
        thread.setDaemon(true);
        return thread;
    });

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static final AtomicBoolean QUEUED = new AtomicBoolean();
    private static final Object GUARD_LOCK = new Object();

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
        Session session = SessionReader.read(context);
        if (session == null) {
            // Not signed in. No guard is written, so a later resume after
            // sign-in can still claim today.
            return;
        }
        String accountKey = sha256Hex(session.identity);
        String today = today();

        SharedPreferences guard = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        synchronized (GUARD_LOCK) {
            // Once-per-day-per-account guard. Written BEFORE the request is sent,
            // so repeated resumes or app restarts cannot send a second request
            // today, even when the first one failed or was interrupted.
            if (today.equals(guard.getString(KEY_ATTEMPTED_PREFIX + accountKey, null))) {
                return;
            }
            guard.edit()
                .putString(KEY_ATTEMPTED_PREFIX + accountKey, today)
                .commit();
        }

        ClaimResult result = sendClaim(session);
        if (result == ClaimResult.CLAIMED || result == ClaimResult.ALREADY_CLAIMED) {
            guard.edit()
                .putString(KEY_CLAIMED_PREFIX + accountKey, today)
                .commit();
        }
        pruneOldEntries(guard, today);
    }

    private static ClaimResult sendClaim(Session session) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(CLAIM_ENDPOINT);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setDoOutput(true);
            connection.setUseCaches(false);

            for (Map.Entry<String, String> header : buildHeaders(session).entrySet()) {
                connection.setRequestProperty(header.getKey(), header.getValue());
            }

            byte[] body = buildBody().getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }

            int status = connection.getResponseCode();
            String responseBody = readBody(connection, status);
            if (status < 200 || status >= 300) {
                return ClaimResult.FAILED;
            }
            if (looksAlreadyClaimed(responseBody)) {
                return ClaimResult.ALREADY_CLAIMED;
            }
            if (looksAccepted(responseBody)) {
                return ClaimResult.CLAIMED;
            }
            return ClaimResult.FAILED;
        } catch (Throwable ignored) {
            return ClaimResult.FAILED;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static Map<String, String> buildHeaders(Session session) {
        java.util.HashMap<String, String> headers = new java.util.HashMap<>();
        headers.put("Accept", "application/json");
        headers.put("Content-Type", "application/json; charset=utf-8");
        headers.put("User-Agent", "SHEIN");
        if (session.cookie != null) {
            // Cookie string as stored by the app (contains the auth cookies).
            headers.put("Cookie", session.cookie);
        }
        if (session.token != null) {
            headers.put("Authorization", "Bearer " + session.token);
        }
        return headers;
    }

    /** Assumed request payload. NOT CONFIRMED against the real app. */
    private static String buildBody() {
        return "{\"source\":\"app\",\"activity\":\"daily_check_in\"}";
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

    private static boolean looksAccepted(String body) {
        if (body == null || body.isEmpty()) {
            return false;
        }
        String lower = body.toLowerCase(Locale.US);
        return lower.contains("\"code\":0")
            || lower.contains("\"code\":\"0\"")
            || lower.contains("\"success\":true")
            || lower.contains("\"msg\":\"ok\"");
    }

    private static boolean looksAlreadyClaimed(String body) {
        if (body == null || body.isEmpty()) {
            return false;
        }
        String lower = body.toLowerCase(Locale.US);
        return lower.contains("already")
            || lower.contains("claimed")
            || lower.contains("has received")
            || lower.contains("has_received")
            || lower.contains("duplicate")
            || body.contains("\u5df2\u9886\u53d6")
            || body.contains("\u91cd\u590d\u9886\u53d6");
    }

    /** Removes guard entries from previous days so the prefs file does not grow. */
    private static void pruneOldEntries(SharedPreferences guard, String today) {
        try {
            SharedPreferences.Editor editor = null;
            for (Map.Entry<String, ?> entry : guard.getAll().entrySet()) {
                String key = entry.getKey();
                if (!key.startsWith(KEY_ATTEMPTED_PREFIX) && !key.startsWith(KEY_CLAIMED_PREFIX)) {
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

    private enum ClaimResult {
        CLAIMED,
        ALREADY_CLAIMED,
        FAILED
    }

    private static final class Session {
        /** Stable per-account value used to key the daily guard. */
        final String identity;
        /** Raw cookie string stored by the app, or null. */
        final String cookie;
        /** Bearer token stored by the app, or null. */
        final String token;

        Session(String identity, String cookie, String token) {
            this.identity = identity;
            this.cookie = cookie;
            this.token = token;
        }
    }

    /**
     * Reads the signed-in account and auth material from the app's own
     * SharedPreferences. Key names differ between SHEIN releases and are not
     * confirmed, so this scans every preferences file for plausible keys.
     */
    private static final class SessionReader {
        private static final String[] IDENTITY_MARKERS = {
            "user_id", "userid", "member_id", "memberid", "customer_id", "customerid",
            "account_id", "accountid", "open_id", "openid", "uid", "session_id", "sessionid",
        };
        private static final String[] COOKIE_MARKERS = {"cookie", "cookies"};
        private static final String[] TOKEN_MARKERS = {"token", "session_key", "access_token"};

        private SessionReader() {
        }

        static Session read(Context context) {
            try {
                List<SharedPreferences> prefsList = appPreferences(context);
                String identity = null;
                String cookie = null;
                String token = null;
                for (SharedPreferences prefs : prefsList) {
                    for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                        Object value = entry.getValue();
                        if (!(value instanceof String)) {
                            continue;
                        }
                        String text = ((String) value).trim();
                        if (text.isEmpty() || text.length() > 4096) {
                            continue;
                        }
                        String key = entry.getKey().toLowerCase(Locale.US);
                        if (isCookieKey(key) && looksLikeCookie(text)) {
                            if (cookie == null) {
                                cookie = text;
                            }
                            if (identity == null) {
                                identity = text;
                            }
                        } else if (isTokenKey(key) && looksLikeToken(text)) {
                            if (token == null) {
                                token = text;
                            }
                            if (identity == null) {
                                identity = text;
                            }
                        } else if (isIdentityKey(key) && looksLikeId(text)) {
                            if (identity == null) {
                                identity = text;
                            }
                        }
                    }
                }
                if (identity == null) {
                    // No auth material found: treat as signed out.
                    return null;
                }
                return new Session(identity, cookie, token);
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static List<SharedPreferences> appPreferences(Context context) {
            List<SharedPreferences> result = new ArrayList<>();
            Set<String> names = new HashSet<>();
            try {
                File dir = new File(context.getApplicationInfo().dataDir, "shared_prefs");
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File file : files) {
                        String name = file.getName();
                        if (name.endsWith(".xml")) {
                            names.add(name.substring(0, name.length() - 4));
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            // Keep the extension's own guard file out of the scan.
            names.remove(PREFS_NAME);
            for (String name : names) {
                try {
                    result.add(context.getSharedPreferences(name, Context.MODE_PRIVATE));
                } catch (Throwable ignored) {
                }
            }
            return result;
        }

        private static boolean isIdentityKey(String key) {
            for (String marker : IDENTITY_MARKERS) {
                if (key.contains(marker)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isCookieKey(String key) {
            for (String marker : COOKIE_MARKERS) {
                if (key.contains(marker)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isTokenKey(String key) {
            for (String marker : TOKEN_MARKERS) {
                if (key.contains(marker)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean looksLikeId(String value) {
            if (value.length() < 4 || value.length() > 128) {
                return false;
            }
            if (value.contains("\n") || value.contains("\r")) {
                return false;
            }
            return value.matches("[A-Za-z0-9_.:@-]+");
        }

        private static boolean looksLikeCookie(String value) {
            // Cookie strings contain at least one '='.
            return value.contains("=") && value.length() >= 8;
        }

        private static boolean looksLikeToken(String value) {
            if (value.length() < 16 || value.length() > 2048) {
                return false;
            }
            return !value.contains(" ") && !value.contains("\n");
        }
    }
}

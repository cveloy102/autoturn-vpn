package app.autoturn.vpn;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Network;
import android.util.AtomicFile;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;

/**
 * VK account for qWDTT. VK closed anonymous call joining on 02.12.2026, so TURN
 * credentials are taken through the user's own VK session (the same three API
 * requests as qWDTT 1.4.6, VkApiJoin.kt, GPL-3.0):
 *  1. login.vk.ru/?act=web_token with the session cookies -> VK web access token;
 *  2. api.vk.ru messages.getCallToken -> call token and OK API host;
 *  3. OK auth.anonymLogin + vchat.joinConversationByLink -> turn_server.
 * The session cookies are stored encrypted with the app's Keystore key. Cookies,
 * tokens and TURN credentials are never logged or put into user-visible text.
 */
final class VkAccount {
    static final int LOGIN = 1, SESSION = 2, CAPTCHA = 3, CALL_ENDED = 4, TEMPORARY = 5;
    static final int PROBLEM_NOTIFICATION = 104;
    private static final String FILE = "vk-account.enc";
    private static final String PROBLEM_FILE = "vk-account-problem.txt";
    private static final byte[] AAD = "autoturn-vk-account-v1".getBytes(StandardCharsets.US_ASCII);
    private static final String WEB_APP_ID = "6287487";
    private static final String API_VERSION = "5.275";
    private static final String OK_APP_KEY = "CGMMEJLGDIHBABABA";
    private static final String DEFAULT_OK_BASE = "https://calls.okcdn.ru/";
    private static final long TOKEN_TTL_MS = 30 * 60_000L;
    private static final Object LOCK = new Object();
    private static String cachedToken;
    private static long cachedTokenAt;

    /** Failure that is shown to the user as is; the message never contains secrets. */
    static final class AuthException extends Exception {
        final int kind;
        AuthException(int kind, String message) { super(message); this.kind = kind; }
        boolean needsLogin() { return kind == LOGIN || kind == SESSION || kind == CAPTCHA; }
    }

    static final class TurnCreds {
        final String user, pass;
        final List<String> urls;
        TurnCreds(String user, String pass, List<String> urls) { this.user = user; this.pass = pass; this.urls = urls; }
        /** Line for the native client's stdin: TURN_CREDS|hash|base64(json). */
        String stdinLine(String hash) throws Exception {
            JSONObject json = new JSONObject().put("u", user).put("p", pass).put("urls", new JSONArray(urls));
            return "TURN_CREDS|" + hash + "|" + Base64.encodeToString(
                    json.toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP) + "\n";
        }
    }

    private VkAccount() { }

    // ---- Session storage -------------------------------------------------------------

    /** Cheap check for the UI: a session file exists (it is decrypted only when used). */
    static boolean saved(Context context) { return new File(context.getFilesDir(), FILE).isFile(); }

    static boolean loggedIn(Context context) {
        JSONObject session = read(context);
        return !session.optString("ru").isEmpty() || !session.optString("com").isEmpty();
    }

    /** Called by the login screen in the main process; the VPN processes read the file. */
    static void save(Context context, String cookiesRu, String cookiesCom, String userAgent) throws Exception {
        JSONObject session = new JSONObject().put("ru", cookiesRu == null ? "" : cookiesRu)
                .put("com", cookiesCom == null ? "" : cookiesCom)
                .put("ua", userAgent == null ? "" : userAgent).put("savedAt", System.currentTimeMillis());
        synchronized (LOCK) {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, SecureStore.key());
            cipher.updateAAD(AAD);
            JSONObject envelope = new JSONObject().put("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                    .put("data", Base64.encodeToString(cipher.doFinal(session.toString()
                            .getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP));
            AtomicFile file = new AtomicFile(new File(context.getFilesDir(), FILE));
            FileOutputStream out = null;
            try {
                out = file.startWrite();
                out.write(envelope.toString().getBytes(StandardCharsets.UTF_8));
                file.finishWrite(out);
            } catch (Exception e) { if (out != null) file.failWrite(out); throw e; }
            cachedToken = null;
        }
        clearProblem(context);
    }

    static void forget(Context context) {
        synchronized (LOCK) {
            new AtomicFile(new File(context.getFilesDir(), FILE)).delete();
            cachedToken = null;
        }
        clearProblem(context);
    }

    private static JSONObject read(Context context) {
        synchronized (LOCK) {
            try (InputStream in = new AtomicFile(new File(context.getFilesDir(), FILE)).openRead()) {
                JSONObject envelope = new JSONObject(new String(readAll(in, 65536), StandardCharsets.UTF_8));
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, SecureStore.key(), new GCMParameterSpec(128,
                        Base64.decode(envelope.getString("iv"), Base64.NO_WRAP)));
                cipher.updateAAD(AAD);
                return new JSONObject(new String(cipher.doFinal(Base64.decode(envelope.getString("data"),
                        Base64.NO_WRAP)), StandardCharsets.UTF_8));
            } catch (Exception ignored) { return new JSONObject(); }
        }
    }

    // ---- Problem marker for the UI (plain text, no secrets) ------------------------------

    static void reportProblem(Context context, AuthException problem) {
        if (!problem.needsLogin()) return;
        try {
            AtomicFile file = new AtomicFile(new File(context.getFilesDir(), PROBLEM_FILE));
            FileOutputStream out = file.startWrite();
            try { out.write(problem.getMessage().getBytes(StandardCharsets.UTF_8)); file.finishWrite(out); }
            catch (Exception e) { file.failWrite(out); throw e; }
        } catch (Exception ignored) { /* The status line still carries the message. */ }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("qwdtt-vk-login", "Вход в VK",
                NotificationManager.IMPORTANCE_HIGH));
        Intent open = new Intent(context, VkLoginActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        manager.notify(PROBLEM_NOTIFICATION, new Notification.Builder(context, "qwdtt-vk-login")
                .setSmallIcon(R.drawable.ic_stat_autoturn).setColor(TerminalUi.NOTIFICATION_COLOR)
                .setContentTitle("AutoTurn · вход в VK для qWDTT").setContentText(problem.getMessage())
                .setStyle(new Notification.BigTextStyle().bigText(problem.getMessage()))
                .setContentIntent(PendingIntent.getActivity(context, 104, open,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true).build());
    }

    static String problem(Context context) {
        try (InputStream in = new AtomicFile(new File(context.getFilesDir(), PROBLEM_FILE)).openRead()) {
            return new String(readAll(in, 1024), StandardCharsets.UTF_8);
        } catch (Exception ignored) { return ""; }
    }

    static void clearProblem(Context context) {
        new AtomicFile(new File(context.getFilesDir(), PROBLEM_FILE)).delete();
        context.getSystemService(NotificationManager.class).cancel(PROBLEM_NOTIFICATION);
    }

    // ---- TURN credentials -----------------------------------------------------------------

    /**
     * Joins one call through the account. {@code network} binds the requests to the
     * physical network (null: process default). {@code installId} keeps the OK device id
     * stable per phone and call, so a refresh looks like the same device rejoining.
     */
    static TurnCreds join(Context context, Network network, String hash, String installId)
            throws AuthException, IOException, InterruptedException, org.json.JSONException {
        JSONObject session = read(context);
        if (session.optString("ru").isEmpty() && session.optString("com").isEmpty())
            throw new AuthException(LOGIN, "qWDTT · войдите в VK: VK закрыл анонимный вход в звонки");
        String ua = session.optString("ua");
        if (ua.isEmpty()) ua = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
        JSONObject call = null;
        for (int attempt = 0; attempt < 2 && call == null; attempt++) {
            String token = token(network, session, ua, attempt > 0);
            JSONObject response = post(network, "https://api.vk.ru/method/messages.getCallToken?v=" + API_VERSION,
                    form("access_token", token), ua);
            int code = vkErrorCode(response);
            if (code == 5 && attempt == 0) continue; // Token expired: take a fresh one once.
            if (code != 0) throw vkError(code);
            call = response.optJSONObject("response");
        }
        if (call == null || call.optString("token").isEmpty())
            throw new AuthException(SESSION, "qWDTT · VK отклонил вход — войдите в VK заново");
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        String endpoint = okEndpoint(call.optString("api_base_url"));
        String sessionData = new JSONObject().put("version", 3)
                .put("device_id", UUID.nameUUIDFromBytes(("qwdtt:" + installId + ":" + hash)
                        .getBytes(StandardCharsets.UTF_8)).toString())
                .put("client_version", 1.1).put("client_type", "SDK_JS")
                .put("auth_token", call.optString("token")).toString();
        JSONObject login = post(network, endpoint, form("session_data", sessionData, "method", "auth.anonymLogin",
                "format", "JSON", "application_key", OK_APP_KEY), ua);
        if (vkErrorCode(login) != 0 || login.optString("session_key").isEmpty())
            throw new AuthException(SESSION, "qWDTT · VK отклонил вход в звонок (" + okError(login) + ")");
        JSONObject joined = post(network, endpoint, form("joinLink", hash, "isVideo", "false",
                "protocolVersion", "5", "capabilities", "2F7F", "method", "vchat.joinConversationByLink",
                "format", "JSON", "application_key", OK_APP_KEY, "session_key", login.optString("session_key")), ua);
        if (vkErrorCode(joined) != 0) throw joinError(joined);
        TurnCreds creds = parseTurn(joined.optJSONObject("turn_server"));
        if (creds == null) throw new AuthException(TEMPORARY, "qWDTT · VK не выдал TURN-сервер");
        return creds;
    }

    /** Checks that the saved session still yields a VK token. */
    static void verify(Context context, Network network) throws AuthException, IOException {
        JSONObject session = read(context);
        if (session.optString("ru").isEmpty() && session.optString("com").isEmpty())
            throw new AuthException(LOGIN, "Вход в VK не выполнен");
        token(network, session, session.optString("ua"), true);
    }

    private static String token(Network network, JSONObject session, String ua, boolean fresh)
            throws AuthException, IOException {
        synchronized (LOCK) {
            if (!fresh && cachedToken != null && System.currentTimeMillis() - cachedTokenAt < TOKEN_TTL_MS)
                return cachedToken;
            cachedToken = null;
        }
        IOException network_error = null;
        for (String domain : new String[]{"vk.ru", "vk.com"}) {
            String cookies = session.optString(domain.equals("vk.ru") ? "ru" : "com");
            if (cookies.isEmpty()) continue;
            JSONObject response;
            try {
                response = post(network, "https://login." + domain + "/?act=web_token",
                        form("version", "1", "app_id", WEB_APP_ID, "access_token", ""), ua,
                        "Cookie", cookies, "Origin", "https://" + domain, "Referer", "https://" + domain + "/");
            } catch (IOException e) { network_error = e; continue; }
            JSONObject data = response.optJSONObject("data");
            String token = data == null ? "" : data.optString("access_token");
            if (!token.isEmpty()) {
                synchronized (LOCK) { cachedToken = token; cachedTokenAt = System.currentTimeMillis(); }
                return token;
            }
        }
        if (network_error != null) throw network_error;
        throw new AuthException(SESSION, "qWDTT · сессия VK истекла — войдите в VK заново");
    }

    // ---- HTTP -------------------------------------------------------------------------

    private static String form(String... pairs) throws IOException {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < pairs.length; i += 2) {
            if (out.length() > 0) out.append('&');
            out.append(URLEncoder.encode(pairs[i], "UTF-8")).append('=').append(URLEncoder.encode(pairs[i + 1], "UTF-8"));
        }
        return out.toString();
    }

    private static JSONObject post(Network network, String url, String body, String ua, String... headers)
            throws IOException {
        URL target = new URL(url);
        if (!"https".equals(target.getProtocol())) throw new IOException("HTTPS required");
        HttpsURLConnection connection = (HttpsURLConnection) (network == null ? target.openConnection() : network.openConnection(target));
        try {
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(10_000);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setDoOutput(true);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            connection.setRequestProperty("User-Agent", ua);
            connection.setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8");
            connection.setRequestProperty("Origin", "https://vk.ru");
            connection.setRequestProperty("Referer", "https://vk.ru/");
            for (int i = 0; i < headers.length; i += 2) connection.setRequestProperty(headers[i], headers[i + 1]);
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = connection.getOutputStream()) { out.write(payload); }
            int status = connection.getResponseCode();
            InputStream in = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            if (in == null) throw new IOException("HTTP " + status);
            try (InputStream stream = in) {
                String text = new String(readAll(stream, 1 << 20), StandardCharsets.UTF_8);
                try { return new JSONObject(text); }
                catch (Exception e) { throw new IOException("HTTP " + status + ": not JSON"); }
            }
        } finally { connection.disconnect(); }
    }

    private static byte[] readAll(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] block = new byte[8192];
        int count;
        while ((count = in.read(block)) != -1) {
            if (bytes.size() + count > limit) throw new IOException("Response too large");
            bytes.write(block, 0, count);
        }
        return bytes.toByteArray();
    }

    // ---- Response parsing (unit-tested) ----------------------------------------------------

    /** VK: {"error":{"error_code":N}}; OK: {"error_code":N,"error_msg":...}. 0 = no error. */
    static int vkErrorCode(JSONObject json) {
        JSONObject error = json.optJSONObject("error");
        if (error != null) return Math.max(1, error.optInt("error_code", 1));
        if (json.has("error_code")) return Math.max(1, json.optInt("error_code", 1));
        return 0;
    }

    static AuthException vkError(int code) {
        switch (code) {
            case 5: return new AuthException(SESSION, "qWDTT · VK отклонил вход — войдите в VK заново");
            case 14: return new AuthException(CAPTCHA, "qWDTT · VK просит капчу — откройте вход в VK и войдите заново");
            case 6: case 9: case 10: case 29:
                return new AuthException(TEMPORARY, "qWDTT · VK ограничил частоту запросов, повторим позже");
            default: return new AuthException(SESSION, "qWDTT · VK отклонил вход (код " + code + ")");
        }
    }

    static AuthException joinError(JSONObject json) {
        // OK writes errors as "error.conversation.not.found" or "not_found": compare as words.
        String message = okErrorMessage(json).toLowerCase(Locale.ROOT).replaceAll("[._]", " ");
        if (message.contains("not found") || message.contains("finish") ||
                message.contains("ended") || message.contains("expired") || message.contains("invalid link") ||
                message.contains("wrong link"))
            return new AuthException(CALL_ENDED, "qWDTT · звонок VK завершён — обновите ссылки на звонки в панели");
        if (vkErrorCode(json) == 14) return vkError(14);
        return new AuthException(TEMPORARY, "qWDTT · VK не пустил в звонок (" + okError(json) + ")");
    }

    private static String okErrorMessage(JSONObject json) {
        JSONObject error = json.optJSONObject("error");
        return error != null ? error.optString("error_msg") : json.optString("error_msg");
    }

    /** Error code and the first words of VK's message, with anything token-like removed. */
    static String okError(JSONObject json) {
        String text = vkErrorCode(json) + " " + okErrorMessage(json);
        text = text.replaceAll("[A-Za-z0-9_$\\-]{24,}", "…").replaceAll("[\\r\\n]", " ").trim();
        return text.length() > 80 ? text.substring(0, 80) : text;
    }

    /** OK host from VK's answer, only for known call hosts. */
    static String okEndpoint(String apiBaseUrl) {
        String host = "";
        try { host = new URI(apiBaseUrl).getHost(); } catch (Exception ignored) { }
        if (host == null) host = "";
        host = host.toLowerCase(Locale.ROOT);
        boolean trusted = host.endsWith(".okcdn.ru") || host.endsWith(".ok.ru") || host.equals("ok.ru");
        String base = apiBaseUrl != null && apiBaseUrl.startsWith("https://") && trusted ? apiBaseUrl : DEFAULT_OK_BASE;
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + "/fb.do";
    }

    static TurnCreds parseTurn(JSONObject turn) {
        if (turn == null) return null;
        String user = turn.optString("username");
        String pass = turn.optString("credential");
        if (pass.isEmpty()) pass = turn.optString("password");
        List<String> urls = new ArrayList<>();
        JSONArray list = turn.optJSONArray("urls");
        if (list != null) for (int i = 0; i < list.length(); i++) {
            String url = list.optString(i);
            if (!url.isEmpty() && !url.contains("\n")) urls.add(url);
        }
        String single = turn.optString("url");
        if (!single.isEmpty()) urls.add(single);
        if (user.isEmpty() || pass.isEmpty() || urls.isEmpty() || user.contains("\n") || pass.contains("\n")) return null;
        return new TurnCreds(user, pass, urls);
    }

    /** Joins all calls in parallel (at most four). Ended calls are left out of the result. */
    static Map<String, TurnCreds> joinAll(Context context, Network network, List<String> hashes, String installId)
            throws AuthException, IOException, InterruptedException {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(
                Math.max(1, Math.min(4, hashes.size())));
        try {
            Map<String, java.util.concurrent.Future<TurnCreds>> tasks = new LinkedHashMap<>();
            for (String hash : hashes) tasks.put(hash, pool.submit(() -> join(context, network, hash, installId)));
            Map<String, TurnCreds> result = new LinkedHashMap<>();
            Exception first = null;
            for (Map.Entry<String, java.util.concurrent.Future<TurnCreds>> task : tasks.entrySet()) {
                try { result.put(task.getKey(), task.getValue().get()); }
                catch (java.util.concurrent.ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof AuthException && ((AuthException) cause).needsLogin()) throw (AuthException) cause;
                    if (first == null || (first instanceof AuthException && ((AuthException) first).kind == CALL_ENDED &&
                            !(cause instanceof AuthException)))
                        first = cause instanceof Exception ? (Exception) cause : new IOException("VK request failed");
                }
            }
            if (result.isEmpty()) {
                if (first instanceof AuthException) throw (AuthException) first;
                if (first instanceof IOException) throw (IOException) first;
                throw new IOException("VK request failed");
            }
            return result;
        } finally { pool.shutdownNow(); }
    }
}

package app.autoturn.vpn;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Owns one native process; raw native output and configuration are never logged. */
final class QwdttTransport implements AutoCloseable {
    private final Context context;
    private final String attemptId;
    private final JSONObject state = new JSONObject();
    private Process process;
    private BootstrapNetworkDns bootstrapDns;
    private volatile boolean ready, closed, vpnActive, outputEnded, anonDisabled;
    // Account mode: the VK call hashes the native client may ask fresh credentials for.
    private volatile java.util.Set<String> accountHashes;
    private final java.util.concurrent.ExecutorService refresher =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "qwdtt-vk-refresh"));
    private final String session = UUID.randomUUID().toString();
    static final int CAPTCHA_NOTIFICATION = 103;
    // VK gives 10 relays per account and call link, and keeps the relays of a killed or
    // disconnected client for several minutes. With 5 per link a restart (update, network
    // change) still fits: 5 held + 5 new = 10. With qWDTT 1.4.6's 8, VK answered 486
    // "Allocation Quota Reached" for about 5 minutes after every restart (phone, 06.12.2026).
    static final int ACCOUNT_WORKERS_PER_HASH = 5;
    // While VK reports relay quota, the transport is waiting for VK, not broken.
    static final long QUOTA_WAIT_MS = 45_000, QUOTA_WAIT_MAX_MS = 600_000;

    QwdttTransport(Context context, String attemptId) { this.context = context; this.attemptId = attemptId; }

    JSONArray start(Profile profile, BooleanSupplier current) throws Exception {
        if (!current.getAsBoolean()) throw new InterruptedException("Connection cancelled");
        QwdttConfig config = QwdttConfig.parse(profile.config);
        java.net.URI remote=new java.net.URI("udp://"+config.peer);
        String peerIp=new EndpointResolver(context,current,context instanceof ProtectedVpnService).resolve(remote.getHost());
        String resolvedPeer=(peerIp.contains(":")?"["+peerIp+"]":peerIp)+":"+remote.getPort();
        File binary = new File(context.getApplicationInfo().nativeLibraryDir, "libqwdtt.so");
        if (!binary.isFile()) throw new IllegalStateException("qWDTT requires Android arm64");
        int socksPort;
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            socksPort = socket.getLocalPort();
        }
        int probePort;
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            probePort = socket.getLocalPort();
        }
        if (probePort == socksPort) throw new IllegalStateException("Local port collision");
        // VK closed anonymous call joining on 02.12.2026. With a VK session the client gets
        // TURN credentials from AutoTurn (stdin, never a file); without one it tries
        // anonymous joining, in case VK opens it again, and reports VK_ANON_DISABLED.
        String hashes = config.hashes;
        int workers = config.workers;
        java.util.Map<String, VkAccount.TurnCreds> accountCreds = null;
        if (VkAccount.loggedIn(context)) {
            try {
                accountCreds = VkAccount.joinAll(context, EndpointResolver.physicalNetwork(context),
                        java.util.Arrays.asList(config.hashes.split(",")), deviceId());
            } catch (VkAccount.AuthException e) {
                if (current.getAsBoolean()) VkAccount.reportProblem(context, e);
                throw e;
            }
            if (!current.getAsBoolean()) throw new InterruptedException("Connection cancelled");
            VkAccount.clearProblem(context);
            hashes = String.join(",", accountCreds.keySet());
            workers = ACCOUNT_WORKERS_PER_HASH * accountCreds.size();
            accountHashes = java.util.Collections.unmodifiableSet(new java.util.HashSet<>(accountCreds.keySet()));
        }
        String password = UUID.randomUUID().toString();
        synchronized (this) {
            if (closed) throw new InterruptedException("Connection cancelled");
            state.put("profileId", profile.id).put("session", session).put("port", probePort)
                    .put("ownerPid", android.os.Process.myPid())
                    .put("user", "autoturn").put("password", password).put("phase", "starting");
            QwdttState.write(context, state);
        }
        java.util.List<String> arguments = new java.util.ArrayList<>(java.util.Arrays.asList(binary.getAbsolutePath(),
                "-peer", resolvedPeer, "-listen", "127.0.0.1:" + config.port,
                "-n", String.valueOf(workers), "-device-id", deviceId(),
                "-captcha-mode", "wv", "-mode", "socks", "-socks", "127.0.0.1:" + socksPort,
                "-socks-auth", "-socks-user", "autoturn"));
        if (accountCreds != null) arguments.addAll(java.util.Arrays.asList("-vk-auth", "account",
                "-account-per-hash", String.valueOf(ACCOUNT_WORKERS_PER_HASH)));
        else arguments.addAll(java.util.Arrays.asList("-vk-auth", "anonymous", "-vk-anon-path", "vkcalls"));
        File workingDirectory = new File(context.getCacheDir(), "qwdtt");
        if (!workingDirectory.isDirectory() && !workingDirectory.mkdirs())
            throw new IllegalStateException("qWDTT private directory unavailable");
        bootstrapDns=new BootstrapNetworkDns(context,workingDirectory,session);
        arguments.add("-go-dns");arguments.add(bootstrapDns.argument());
        ProcessBuilder builder = new ProcessBuilder(arguments);
        builder.environment().put("AUTOTURN_PASSWORD", config.password);
        builder.environment().put("AUTOTURN_VK_HASHES", hashes);
        builder.environment().put("AUTOTURN_SOCKS_PASSWORD", password);
        builder.directory(workingDirectory);
        builder.redirectErrorStream(true);
        process = builder.start();
        // Credentials go in before the workers start; the client keeps them ~9 minutes and
        // asks for fresh ones with VK_AUTH_REQUIRED|<hash>.
        if (accountCreds != null) for (java.util.Map.Entry<String, VkAccount.TurnCreds> item : accountCreds.entrySet())
            writeStdin(item.getValue().stdinLine(item.getKey()));
        Thread reader = new Thread(() -> readOutput(profile.id), "qwdtt-output");
        reader.setDaemon(true);
        reader.start();
        long deadline = SystemClock.elapsedRealtime() + 150_000;
        long started = SystemClock.elapsedRealtime(), maximum = started + 300_000;
        while (!ready) {
            if (!current.getAsBoolean() || closed) throw new InterruptedException("Connection cancelled");
            if (anonDisabled) {
                VkAccount.AuthException login = new VkAccount.AuthException(VkAccount.LOGIN,
                        "qWDTT · войдите в VK: VK закрыл анонимный вход в звонки");
                VkAccount.reportProblem(context, login);
                throw login;
            }
            if (!process.isAlive() || outputEnded) throw new IllegalStateException("qWDTT transport exited");
            synchronized (this) {
                deadline = Math.min(maximum, Math.max(deadline, state.optLong("captchaUntil") + 15_000));
                // VK frees relays of an earlier session within minutes: keep waiting for them
                // instead of restarting, which would leave yet more relays held.
                deadline = Math.max(deadline, Math.min(started + QUOTA_WAIT_MAX_MS, state.optLong("quotaUntil")));
            }
            if (SystemClock.elapsedRealtime() >= deadline) throw new IllegalStateException("qWDTT start timed out");
            Thread.sleep(100);
        }
        if (!current.getAsBoolean()) throw new InterruptedException("Connection cancelled");
        return new JSONArray().put(new JSONObject().put("tag", "qwdtt-out").put("protocol", "socks")
                .put("settings", new JSONObject().put("servers", new JSONArray().put(new JSONObject()
                        .put("address", "127.0.0.1").put("port", socksPort)
                        .put("users", new JSONArray().put(new JSONObject().put("user", "autoturn")
                                .put("pass", password)))))));
    }

    synchronized JSONObject probeInbound() throws Exception {
        return new JSONObject().put("tag", "qwdtt-probe-in").put("listen", "127.0.0.1")
                .put("port", state.getInt("port")).put("protocol", "socks")
                .put("settings", new JSONObject().put("auth", "password").put("udp", false)
                        .put("accounts", new JSONArray().put(new JSONObject().put("user", state.getString("user"))
                                .put("pass", state.getString("password")))));
    }

    synchronized void markVpnReady() throws Exception {
        if (closed || !ready || outputEnded || process == null || !process.isAlive())
            throw new IllegalStateException("qWDTT stopped before VPN setup");
        state.put("phase", "active");
        QwdttState.write(context, state);
        vpnActive = true;
    }

    private String deviceId() {
        // Stable per AutoTurn installation, independent from the native client's working directory.
        android.content.SharedPreferences prefs = context.getSharedPreferences("qwdtt-device", Context.MODE_PRIVATE);
        String id = prefs.getString("id", "");
        if (id.isEmpty()) {
            id = UUID.randomUUID().toString();
            if (!prefs.edit().putString("id", id).commit()) throw new IllegalStateException("Cannot save device id");
        }
        return id;
    }

    private void readOutput(String profileId) {
        try (BufferedReader input = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!closed && (line = input.readLine()) != null) {
                // Do not expose native logs: they can include keys, hashes and TURN credentials.
                if (line.startsWith("VK_AUTH_REQUIRED|")) {
                    refreshCreds(line.substring("VK_AUTH_REQUIRED|".length()).trim());
                } else if (line.startsWith("VK_ANON_DISABLED|")) {
                    anonDisabled = true;
                    if (vpnActive) VkAccount.reportProblem(context, new VkAccount.AuthException(VkAccount.LOGIN,
                            "qWDTT · войдите в VK: VK закрыл анонимный вход в звонки"));
                } else if (line.contains("[TURN] Квота relay")) {
                    noteRelayQuota();
                } else if (line.startsWith("CAPTCHA_SOLVE|")) {
                    String[] parts = line.split("\\|", 4);
                    if (parts.length == 4) requestCaptcha(parts[2]);
                } else if (line.contains("[SOCKS] listening")) {
                    synchronized (this) {
                        if (closed) return;
                        state.put("phase", "ready").remove("captchaUrl");
                        state.remove("captchaUntil");
                        QwdttState.write(context, state);
                        ready = true;
                    }
                    context.getSystemService(NotificationManager.class).cancel(CAPTCHA_NOTIFICATION);
                }
            }
        } catch (Exception ignored) { /* Exit is handled below without logging sensitive output. */ }
        outputEnded = true;
        // Startup failures are reported by start()/markVpnReady(), once. This callback
        // only reports loss of an already active transport, avoiding duplicate failover.
        if (!closed && vpnActive) {
            try {
                synchronized (this) {
                    if (closed) return;
                    state.put("phase", "failed");
                    QwdttState.write(context, state);
                }
                StatusStore.set(context, StatusStore.ERROR, "qWDTT · транспорт остановлен");
                context.startService(new Intent(context, AutomationService.class)
                        .setAction(AutomationService.ACTION_TUNNEL_FAILED)
                        .putExtra(XrayVpnService.EXTRA_PROFILE_ID, profileId)
                        .putExtra(XrayVpnService.EXTRA_ATTEMPT_ID, attemptId));
            } catch (Exception ignored) { /* Guard's next probe also detects the loss. */ }
        }
    }

    /** VK answered 486 for a relay: mark a quota wait for the start loop and the connection guard. */
    private synchronized void noteRelayQuota() {
        if (closed) return;
        long now = SystemClock.elapsedRealtime(), until = state.optLong("quotaUntil");
        try {
            if (until <= now) state.put("quotaSince", now);
            // Writes are cross-process file writes: refresh at most every few seconds.
            if (now + QUOTA_WAIT_MS - until < 5_000) return;
            state.put("quotaUntil", now + QUOTA_WAIT_MS);
            QwdttState.write(context, state);
        } catch (Exception ignored) { /* The guard then simply treats the tunnel as failed. */ }
    }

    /** Fresh TURN credentials for one call, asked by the client when its set expires. */
    private void refreshCreds(String hash) {
        java.util.Set<String> allowed = accountHashes;
        if (allowed == null || !allowed.contains(hash)) return;
        try {
            refresher.execute(() -> {
                String line;
                try {
                    line = VkAccount.join(context, EndpointResolver.physicalNetwork(context), hash, deviceId()).stdinLine(hash);
                } catch (VkAccount.AuthException e) {
                    if (closed) return;
                    VkAccount.reportProblem(context, e);
                    line = "TURN_CREDS|error:auth\n";
                } catch (Exception e) {
                    line = "TURN_CREDS|error:network\n";
                }
                if (!closed) writeStdin(line);
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) { /* Closing. */ }
    }

    private synchronized void writeStdin(String line) {
        if (closed || process == null) return;
        try {
            process.getOutputStream().write(line.getBytes(StandardCharsets.UTF_8));
            process.getOutputStream().flush();
        } catch (Exception ignored) { /* Process exit is handled by the output reader. */ }
    }

    private synchronized void requestCaptcha(String url) throws Exception {
        if (closed || !QwdttCaptchaActivity.allowedUrl(url)) return;
        state.put("captchaUrl", url).put("captchaUntil", SystemClock.elapsedRealtime() + 110_000)
                .put("captchaRequest", UUID.randomUUID().toString());
        QwdttState.write(context, state);
        StatusStore.set(context, StatusStore.CONNECTING, "qWDTT · требуется капча VK — откройте AutoTurn");
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("qwdtt-captcha", "Капча VK", NotificationManager.IMPORTANCE_HIGH));
        Intent open = new Intent(context, QwdttCaptchaActivity.class)
                .putExtra("session", session).putExtra("request", state.getString("captchaRequest"));
        manager.notify(CAPTCHA_NOTIFICATION, new Notification.Builder(context, "qwdtt-captcha")
                .setSmallIcon(R.drawable.ic_stat_autoturn).setColor(TerminalUi.NOTIFICATION_COLOR).setContentTitle("AutoTurn · капча VK")
                .setContentText("Нажмите, чтобы продолжить подключение qWDTT")
                .setContentIntent(PendingIntent.getActivity(context, 103, open,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)).setAutoCancel(true).build());
    }

    synchronized void captchaResult(String expectedSession, String request, String token) {
        if (closed || !session.equals(expectedSession) || request == null || !request.equals(state.optString("captchaRequest")) ||
                token == null || token.length() > 16384 || token.contains("\n") || token.contains("\r") ||
                SystemClock.elapsedRealtime() >= state.optLong("captchaUntil")) return;
        try {
            process.getOutputStream().write(("CAPTCHA_RESULT|" + token + "\n").getBytes(StandardCharsets.UTF_8));
            process.getOutputStream().flush();
            state.remove("captchaUrl"); state.remove("captchaUntil"); state.remove("captchaRequest");
            QwdttState.write(context, state);
            context.getSystemService(NotificationManager.class).cancel(CAPTCHA_NOTIFICATION);
        } catch (Exception ignored) { }
    }

    @Override public synchronized void close() {
        if(bootstrapDns!=null){bootstrapDns.close();bootstrapDns=null;}
        closed = true;
        refresher.shutdownNow();
        // Invalidate the challenge and probe immediately, before native shutdown can wait.
        if (session.equals(QwdttState.read(context).optString("session"))) {
            try { QwdttState.write(context, new JSONObject()); } catch (Exception ignored) { }
            context.getSystemService(NotificationManager.class).cancel(CAPTCHA_NOTIFICATION);
        }
        if (process != null) {
            try {
                process.getOutputStream().close();
                process.destroy();
                if (!process.waitFor(1500, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(1500, TimeUnit.MILLISECONDS);
                }
            } catch (Exception ignored) { process.destroyForcibly(); }
        }
    }
}

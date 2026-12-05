package app.autoturn.vpn;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Locale;

/**
 * The user signs in to VK on VK's own page. AutoTurn never sees the password: after
 * the sign-in it keeps only the session cookies VK set, encrypted (VkAccount), to
 * get TURN credentials for qWDTT. Login flow and fallbacks follow qWDTT 1.4.x
 * (VkAuthWebViewManager.kt, GPL-3.0).
 */
public final class VkLoginActivity extends Activity {
    private static final String[] START = {"https://m.vk.ru/login", "https://m.vk.ru/", "https://vk.ru/login"};
    private static final String DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private WebView web;
    private TextView status;
    private int attempt, errorHandledFor = -1;
    private boolean done;

    @Override public void onCreate(Bundle saved) {
        SecureStore store = null;
        try { store = new SecureStore(this); } catch (Exception ignored) { }
        String theme = store == null ? SecureStore.THEME_DARK : store.theme;
        ThemePalette.applyActivityTheme(this, theme);
        super.onCreate(saved);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        ThemePalette palette = ThemePalette.of(theme, getResources().getConfiguration());
        palette.applySystemBars(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(palette.bg);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            view.setPadding(0, bars.top, 0, bars.bottom);
            return WindowInsets.CONSUMED;
        });
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int pad = TerminalUi.dp(this, 12);
        bar.setPadding(pad + pad / 2, pad, pad, pad);
        status = TerminalUi.text(this, "Войдите в аккаунт VK для qWDTT", 13, palette.text);
        bar.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        Button close = TerminalUi.button(this, palette, "Закрыть", false, v -> finish());
        bar.addView(close, new LinearLayout.LayoutParams(-2, -2));
        root.addView(bar);
        TextView note = TerminalUi.text(this, "Пароль вводится на странице VK. AutoTurn хранит только сессию VK — " +
                "зашифрованно и только на этом телефоне.", 11, palette.muted);
        note.setPadding(pad + pad / 2, 0, pad, pad);
        root.addView(note);

        web = new WebView(this);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setSupportMultipleWindows(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(web, true);
        web.addJavascriptInterface(new Object() {
            @JavascriptInterface public void loginPageError() { handler.post(() -> retry()); }
        }, "AutoTurnVkLogin");
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !allowedUrl(request.getUrl().toString());
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (done) return;
                view.evaluateJavascript(ERROR_WATCHER, null);
                checkLoggedIn(url);
            }
        });
        root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        // Start from a clean session: a stale or rejected one is the usual reason to be here.
        WebStorage.getInstance().deleteAllData();
        cookies.removeAllCookies(ignored -> { if (!isDestroyed()) load(); });
    }

    private void load() {
        web.getSettings().setUserAgentString(attempt >= 2 ? DESKTOP_UA : null);
        web.loadUrl(START[Math.min(attempt, START.length - 1)]);
    }

    /** VK ID sometimes fails in WebView with "Unknown method": try the next entry page. */
    private void retry() {
        if (done || errorHandledFor == attempt) return;
        errorHandledFor = attempt;
        if (attempt >= START.length - 1) {
            status.setText("VK не открыл вход. Попробуйте позже.");
            return;
        }
        attempt++;
        CookieManager.getInstance().removeAllCookies(ignored -> { if (!isDestroyed() && !done) load(); });
    }

    private void checkLoggedIn(String url) {
        CookieManager manager = CookieManager.getInstance();
        boolean session = false;
        for (String site : new String[]{"https://vk.ru", "https://m.vk.ru", "https://vk.com", "https://m.vk.com"}) {
            String value = manager.getCookie(site);
            if (value != null && hasSession(value)) { session = true; break; }
        }
        String lower = url == null ? "" : url.toLowerCase(Locale.ROOT);
        boolean loginFlow = (lower.contains("id.vk.com") || lower.contains("id.vk.ru")) &&
                (lower.contains("auth") || lower.contains("login"));
        if (!session || loginFlow) return;
        done = true;
        manager.flush();
        String ru = manager.getCookie("https://login.vk.ru/");
        String com = manager.getCookie("https://login.vk.com/");
        String ua = WebSettings.getDefaultUserAgent(this);
        status.setText("Проверяем вход…");
        new Thread(() -> {
            String result;
            boolean ok = false;
            try {
                VkAccount.save(this, ru, com, ua);
                VkAccount.verify(this, null);
                result = "Вход в VK выполнен";
                ok = true;
            } catch (VkAccount.AuthException e) {
                VkAccount.forget(this);
                result = "VK не подтвердил вход. Попробуйте ещё раз.";
            } catch (Exception e) {
                // Saved, but the check could not reach VK; the next connection will tell.
                result = "Вход сохранён, но VK сейчас не ответил";
                ok = true;
            }
            String message = result;
            boolean success = ok;
            handler.post(() -> {
                if (isDestroyed()) return;
                android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show();
                if (success) { setResult(RESULT_OK); finish(); }
                else { done = false; status.setText(message); attempt = 0; errorHandledFor = -1;
                    CookieManager.getInstance().removeAllCookies(ignored -> { if (!isDestroyed()) load(); }); }
            });
        }, "vk-login-check").start();
    }

    static boolean hasSession(String cookieHeader) {
        for (String part : cookieHeader.split(";")) {
            String item = part.trim();
            if (item.startsWith("remixsid=") && item.length() > "remixsid=".length() + 8) return true;
        }
        return false;
    }

    /** Top-level navigation stays on VK's own sites (VK ID may offer Mail.ru and OK sign-in). */
    static boolean allowedUrl(String value) {
        Uri uri = Uri.parse(value);
        String host = uri.getHost();
        if (!"https".equals(uri.getScheme()) || host == null || uri.getUserInfo() != null) return false;
        host = host.toLowerCase(Locale.ROOT);
        for (String suffix : new String[]{"vk.com", "vk.ru", "vk.me", "vk.company", "vkontakte.ru", "userapi.com",
                "mail.ru", "ok.ru"})
            if (host.equals(suffix) || host.endsWith("." + suffix)) return true;
        return false;
    }

    @Override public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (web != null) {
            web.removeJavascriptInterface("AutoTurnVkLogin");
            web.stopLoading();
            web.destroy();
        }
        super.onDestroy();
    }

    private static final String ERROR_WATCHER = "(function(){if(window.__autoTurnVkLogin)return;" +
            "window.__autoTurnVkLogin=true;function c(){try{var t=(document.body&&document.body.innerText)||'';" +
            "if(t.toLowerCase().indexOf('unknown method')!==-1)AutoTurnVkLogin.loginPageError();}catch(e){}}" +
            "setInterval(c,900);c();})();";
}

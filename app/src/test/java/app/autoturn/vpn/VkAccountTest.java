package app.autoturn.vpn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class VkAccountTest {
    @Test public void errorCodesFromVkAndOk() throws Exception {
        assertEquals(0, VkAccount.vkErrorCode(new JSONObject("{\"response\":{\"token\":\"x\"}}")));
        assertEquals(5, VkAccount.vkErrorCode(new JSONObject("{\"error\":{\"error_code\":5,\"error_msg\":\"auth\"}}")));
        assertEquals(102, VkAccount.vkErrorCode(new JSONObject("{\"error_code\":102,\"error_msg\":\"bad\"}")));
    }

    @Test public void vkErrorsNeedLoginOrWait() {
        assertTrue(VkAccount.vkError(5).needsLogin());
        assertEquals(VkAccount.CAPTCHA, VkAccount.vkError(14).kind);
        assertEquals(VkAccount.TEMPORARY, VkAccount.vkError(6).kind);
        assertFalse(VkAccount.vkError(6).needsLogin());
    }

    @Test public void endedCallIsRecognised() throws Exception {
        VkAccount.AuthException ended = VkAccount.joinError(new JSONObject(
                "{\"error_code\":300,\"error_msg\":\"error.conversation.not.found\"}"));
        assertEquals(VkAccount.CALL_ENDED, ended.kind);
        assertEquals(VkAccount.TEMPORARY, VkAccount.joinError(new JSONObject(
                "{\"error_code\":1,\"error_msg\":\"Unknown\"}")).kind);
    }

    @Test public void errorTextHasNoTokens() throws Exception {
        String text = VkAccount.okError(new JSONObject("{\"error_code\":2,\"error_msg\":" +
                "\"bad session_data auth_token=abcdefghijklmnopqrstuvwxyz0123456789ABCDEF\"}"));
        assertFalse(text.contains("abcdefghijklmnopqrstuvwxyz"));
        assertTrue(text.startsWith("2 "));
    }

    @Test public void okEndpointOnlyForCallHosts() {
        assertEquals("https://calls.okcdn.ru/fb.do", VkAccount.okEndpoint("https://calls.okcdn.ru/"));
        assertEquals("https://api.ok.ru/fb.do", VkAccount.okEndpoint("https://api.ok.ru"));
        assertEquals("https://calls.okcdn.ru/fb.do", VkAccount.okEndpoint("https://evil.example/"));
        assertEquals("https://calls.okcdn.ru/fb.do", VkAccount.okEndpoint("http://calls.okcdn.ru/"));
        assertEquals("https://calls.okcdn.ru/fb.do", VkAccount.okEndpoint("https://okcdn.ru.evil.example/"));
        assertEquals("https://calls.okcdn.ru/fb.do", VkAccount.okEndpoint(""));
    }

    @Test public void turnServerParsing() throws Exception {
        VkAccount.TurnCreds creds = VkAccount.parseTurn(new JSONObject(
                "{\"username\":\"u\",\"credential\":\"p\",\"urls\":[\"turn:1.2.3.4:3478?transport=udp\",\"\"]}"));
        assertNotNull(creds);
        assertEquals("u", creds.user);
        assertEquals(1, creds.urls.size());
        assertNotNull(VkAccount.parseTurn(new JSONObject("{\"username\":\"u\",\"password\":\"p\",\"url\":\"turn:h\"}")));
        assertNull(VkAccount.parseTurn(new JSONObject("{\"username\":\"u\",\"credential\":\"p\",\"urls\":[]}")));
        assertNull(VkAccount.parseTurn(new JSONObject("{\"username\":\"u\\n\",\"credential\":\"p\",\"url\":\"turn:h\"}")));
        assertNull(VkAccount.parseTurn(null));
    }

    @Test public void sessionCookieDetection() {
        assertTrue(VkLoginActivity.hasSession("remixlang=0; remixsid=1_abcdefghijklmnop; other=1"));
        assertFalse(VkLoginActivity.hasSession("remixstid=123456789012; remixlang=0"));
        assertFalse(VkLoginActivity.hasSession("remixsid="));
    }
}

package com.claudegateway.core;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class GatewayTest {
    @Test
    public void firstToolUseReadsBothProtocols() throws Exception {
        JSONObject openai = new JSONObject("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"tool_calls\":"
                + "[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"get_weather\","
                + "\"arguments\":\"{\\\"city\\\":\\\"Tripoli\\\"}\"}}]}}]}");
        JSONObject a = Gateway.firstToolUse(null, openai);
        assertNotNull(a);
        assertEquals("call_1", a.optString("id"));
        assertEquals("get_weather", a.optString("name"));
        assertEquals("Tripoli", a.getJSONObject("input").optString("city"));

        JSONObject anthropic = new JSONObject("{\"content\":[{\"type\":\"text\",\"text\":\"hi\"},"
                + "{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"get_weather\",\"input\":{\"city\":\"X\"}}]}");
        JSONObject p = new JSONObject().put("type", "anthropic");
        JSONObject b = Gateway.firstToolUse(p, anthropic);
        assertEquals("toolu_1", b.optString("id"));
        assertEquals("X", b.getJSONObject("input").optString("city"));

        assertNull(Gateway.firstToolUse(null, new JSONObject("{\"choices\":[]}")));
    }

    @Test
    public void randomColorImageIsAValidPngWithMatchingWords() {
        for (int i = 0; i < 6; i++) {
            TestImages.ColorImage ci = TestImages.randomColorImage();
            assertTrue(ci.png.length() > 40);
            assertTrue(ci.png.startsWith("iVBORw0KGgo")); // PNG magic in base64
            assertTrue(ci.expected.matches("red\\|أحمر.*|green\\|أخضر.*|blue\\|أزرق.*"));
        }
    }

    @Test
    public void modelHealthUsesOnlyRecordedEvidence() throws Exception {
        long now = System.currentTimeMillis();
        JSONObject m = new JSONObject();
        assertEquals("unknown", Util.modelHealth(m, now));
        m.put("test", new JSONObject().put("chat", new JSONObject().put("ok", true).put("ms", 25000)));
        assertEquals("slow", Util.modelHealth(m, now));
        m.put("test", new JSONObject().put("chat", new JSONObject().put("ok", false)));
        assertEquals("failed", Util.modelHealth(m, now));
        m.put("cool", new JSONObject().put("until", now + 1000).put("err", "403 forbidden"));
        assertEquals("auth", Util.modelHealth(m, now));
        m.put("cool", new JSONObject().put("until", now + 1000).put("err", "429"));
        assertEquals("stopped", Util.modelHealth(m, now));
    }

    @Test
    public void errorKindClassifiesUpstreamFailures() {
        assertEquals("auth", Util.errorKind(401, "no"));
        assertEquals("auth", Util.errorKind(403, "no"));
        assertEquals("rate_limit", Util.errorKind(429, "no"));
        assertEquals("server", Util.errorKind(503, "no"));
        assertEquals("timeout", Util.errorKind(408, "no"));
        assertEquals("not_found", Util.errorKind(404, "no"));
        assertEquals("context", Util.errorKind(400, "maximum context length is 8192 tokens"));
        assertEquals("unsupported", Util.errorKind(400, "tool calling is not supported"));
        assertEquals("connection", Util.errorKind(0, "connection refused"));
        assertEquals("timeout", Util.errorKind(0, "read timeout"));
    }

    @Test
    public void reasoningHintsMatchDeclaredReasoningModels() {
        assertTrue(Util.reasoningHint("o1-mini"));
        assertTrue(Util.reasoningHint("deepseek-r1"));
        assertTrue(Util.reasoningHint("QwQ-32B"));
        assertTrue(Util.reasoningHint("model-reasoning-x"));
        assertFalse(Util.reasoningHint("gpt-4o"));
        assertFalse(Util.reasoningHint("llama-3.3-70b"));
        assertFalse(Util.reasoningHint(""));
    }

    @Test
    public void httpStatusIsExtractedFromExceptionMessages() {
        assertEquals(401, Util.httpStatusFromMessage("HTTP 401: {\"error\":\"bad key\"}"));
        assertEquals(429, Util.httpStatusFromMessage("HTTP 429: slow down"));
        assertEquals(500, Util.httpStatusFromMessage("HTTP 500"));
        assertEquals(0, Util.httpStatusFromMessage("connection refused"));
        assertEquals(0, Util.httpStatusFromMessage(null));
        // An HTTP-like number inside the body must not be mistaken for the status.
        assertEquals(0, Util.httpStatusFromMessage("read timeout after HTTP-ish text"));
    }
}

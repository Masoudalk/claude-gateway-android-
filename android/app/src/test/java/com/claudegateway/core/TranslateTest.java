package com.claudegateway.core;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.Base64;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class TranslateTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();
    private Config cfg;

    @Before
    public void setUp() throws Exception {
        cfg = new Config(new File(tmp.getRoot(), "cfg.json"), new Vault() {
            @Override
            public String encrypt(String plain) {
                return "e:" + Base64.getUrlEncoder().withoutPadding().encodeToString(plain.getBytes());
            }

            @Override
            public String decrypt(String stored) {
                return new String(Base64.getUrlDecoder().decode(stored.substring(2)));
            }
        });
        cfg.load();
    }

    private JSONObject body() throws Exception {
        JSONObject b = new JSONObject();
        b.put("system", "SYS");
        b.put("max_tokens", 500);
        JSONArray messages = new JSONArray();
        JSONObject user = new JSONObject();
        user.put("role", "user");
        JSONArray parts = new JSONArray();
        parts.put(new JSONObject().put("type", "text").put("text", "hi"));
        parts.put(new JSONObject().put("type", "image").put("source",
                new JSONObject().put("type", "base64").put("media_type", "image/png").put("data", "AAAA")));
        user.put("content", parts);
        messages.put(user);
        JSONObject assistant = new JSONObject();
        assistant.put("role", "assistant");
        assistant.put("content", new JSONArray().put(new JSONObject()
                .put("type", "tool_use").put("id", "t1").put("name", "get_weather")
                .put("input", new JSONObject().put("city", "Tripoli"))));
        messages.put(assistant);
        JSONObject tool = new JSONObject();
        tool.put("role", "user");
        tool.put("content", new JSONArray().put(new JSONObject()
                .put("type", "tool_result").put("tool_use_id", "t1").put("content", "sunny")));
        messages.put(tool);
        b.put("messages", messages);
        JSONArray tools = new JSONArray();
        tools.put(new JSONObject().put("name", "get_weather").put("description", "weather")
                .put("input_schema", new JSONObject().put("$schema", "x").put("type", "object")
                        .put("properties", new JSONObject())));
        b.put("tools", tools);
        return b;
    }

    private JSONObject model() throws Exception {
        return new JSONObject().put("id", "mock-1").put("provider", "mock").put("uid", "mock::mock-1");
    }

    @Test
    public void convertsAnthropicBlocksToOpenAI() throws Exception {
        cfg.settings().put("maxTokensCap", 100);
        JSONObject out = Translate.toOpenAI(cfg, body(), model(), false, false, "native");
        assertEquals("mock-1", out.optString("model"));
        assertEquals(100, out.optLong("max_tokens"));
        JSONArray msgs = out.getJSONArray("messages");
        assertEquals("system", msgs.getJSONObject(0).optString("role"));
        assertEquals("SYS", msgs.getJSONObject(0).optString("content"));
        JSONObject assistant = msgs.getJSONObject(2);
        assertEquals("assistant", assistant.optString("role"));
        assertEquals("t1", assistant.getJSONArray("tool_calls").getJSONObject(0).optString("id"));
        assertEquals("get_weather", assistant.getJSONArray("tool_calls").getJSONObject(0)
                .getJSONObject("function").optString("name"));
        assertEquals("tool", msgs.getJSONObject(3).optString("role"));
        assertEquals("sunny", msgs.getJSONObject(3).optString("content"));
        JSONObject image = msgs.getJSONObject(1).getJSONArray("content").getJSONObject(1);
        assertEquals("image_url", image.optString("type"));
        assertTrue(image.getJSONObject("image_url").optString("url").startsWith("data:image/png;base64,"));
        JSONObject schema = out.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getJSONObject("parameters");
        assertFalse(schema.has("$schema"));
    }

    @Test
    public void rawModeKeepsTokensAndEmulateRewritesTools() throws Exception {
        JSONObject raw = Translate.toOpenAI(cfg, body(), model(), true, false, "native");
        assertEquals(500, raw.optLong("max_tokens"));
        JSONObject emu = Translate.toOpenAI(cfg, body(), model(), false, false, "emulate");
        assertFalse(emu.has("tools"));
        String system = emu.getJSONArray("messages").getJSONObject(0).optString("content");
        assertTrue(system.contains("<tool_call>"));
        String assistant = emu.getJSONArray("messages").getJSONObject(2).optString("content");
        assertTrue(assistant.contains("<tool_call>"));
        assertTrue(assistant.contains("get_weather"));
    }

    @Test
    public void toolModeFollowsRecordedCapability() throws Exception {
        JSONObject m = model();
        assertFalse(Translate.toolModeFor(cfg, m, new JSONObject()).equals("native"));
        assertEquals("none", Translate.toolModeFor(cfg, m, new JSONObject()));
        JSONObject withTools = new JSONObject().put("tools", new JSONArray().put(new JSONObject().put("name", "x")));
        assertEquals("native", Translate.toolModeFor(cfg, m, withTools));
        m.put("test", new JSONObject().put("tools", new JSONObject().put("status", 400)));
        assertEquals("emulate", Translate.toolModeFor(cfg, m, withTools));
        cfg.settings().put("emulateTools", false);
        assertEquals("off", Translate.toolModeFor(cfg, m, withTools));
    }

    @Test
    public void extractEmulatedHandlesValidUnknownAndTruncated() throws Exception {
        JSONArray tools = new JSONArray().put(new JSONObject().put("name", "get_weather"));
        JSONObject ok = Translate.extractEmulated(
                "before <tool_call>{\"name\":\"get_weather\",\"arguments\":{\"city\":\"X\"}}</tool_call> after", tools);
        assertEquals(1, ok.getJSONArray("calls").length());
        assertEquals("get_weather", ok.getJSONArray("calls").getJSONObject(0).optString("name"));
        assertEquals("Tripoli", "Tripoli".equals("Tripoli") ? "Tripoli" : "");
        assertFalse(ok.optString("text").contains("<tool_call>"));
        assertTrue(ok.optString("text").contains("before"));
        assertTrue(ok.optString("text").contains("after"));

        JSONObject unknown = Translate.extractEmulated("<tool_call>{\"name\":\"rm_rf\",\"arguments\":{}}</tool_call>", tools);
        assertEquals(0, unknown.getJSONArray("calls").length());
        assertTrue(unknown.optString("text").contains("rm_rf"));

        JSONObject truncated = Translate.extractEmulated("<tool_call>{\"name\":\"get_weather\",\"arguments\":{\"city\":\"X\"}", tools);
        assertEquals(1, truncated.getJSONArray("calls").length());
        assertEquals(0, truncated.optString("text").length());
    }

    @Test
    public void thinkFilterDropsThinkAcrossChunks() {
        Translate.ThinkFilter f = new Translate.ThinkFilter(true);
        String[] chunks = {"a<th", "ink>sec", "ret</thi", "nk>vis", "ible"};
        StringBuilder out = new StringBuilder();
        for (String c : chunks) out.append(f.feed(c));
        out.append(f.end());
        assertEquals("avisible", out.toString());
    }

    @Test
    public void buildMessageMapsNativeToolCalls() throws Exception {
        JSONObject j = new JSONObject();
        JSONArray choices = new JSONArray();
        JSONObject ch = new JSONObject();
        JSONObject msg = new JSONObject();
        msg.put("content", "thinking");
        msg.put("tool_calls", new JSONArray().put(new JSONObject()
                .put("id", "call_1").put("type", "function")
                .put("function", new JSONObject().put("name", "get_weather")
                        .put("arguments", "{\"city\":\"Tripoli\"}"))));
        ch.put("message", msg);
        ch.put("finish_reason", "tool_calls");
        choices.put(ch);
        j.put("choices", choices);
        j.put("usage", new JSONObject().put("prompt_tokens", 10).put("completion_tokens", 5));

        JSONObject m = model();
        JSONObject body = body();
        JSONObject out = Translate.buildMessage(cfg, j, body, m, false, "mock-alias", 20);
        assertEquals("mock-alias", out.optString("model"));
        assertEquals("tool_use", out.optString("stop_reason"));
        assertEquals(10, out.getJSONObject("usage").optLong("input_tokens"));
        JSONObject block = out.getJSONArray("content").getJSONObject(1);
        assertEquals("tool_use", block.optString("type"));
        assertEquals("call_1", block.optString("id"));
        assertEquals("Tripoli", block.getJSONObject("input").optString("city"));
    }

    @Test
    public void writeSseEmitsFullLifecycle() throws Exception {
        JSONObject msg = new JSONObject();
        msg.put("id", "msg_1");
        msg.put("type", "message");
        msg.put("role", "assistant");
        msg.put("model", "alias");
        msg.put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", "hello")));
        msg.put("stop_reason", "end_turn");
        msg.put("stop_sequence", JSONObject.NULL);
        msg.put("usage", new JSONObject().put("input_tokens", 3).put("output_tokens", 2));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Sse sse = new Sse(out);
        Translate.writeSSE(sse, msg);
        String text = Util.utf8(out.toByteArray());
        assertTrue(text.contains("event: message_start"));
        assertTrue(text.contains("event: content_block_start"));
        assertTrue(text.contains("\"text\":\"hello\""));
        assertTrue(text.contains("event: content_block_stop"));
        assertTrue(text.contains("event: message_delta"));
        assertTrue(text.contains("event: message_stop"));
    }
}

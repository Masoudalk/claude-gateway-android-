package com.claudegateway.core;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LogBookTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void requestHistorySurvivesRestartAndShowsRequestedVsActualModel() throws Exception {
        File f = new File(tmp.getRoot(), "requests.json");
        LogBook first = new LogBook(f);
        String id = first.begin("claude-sonnet-4-5", true);
        JSONObject model = new JSONObject().put("alias", "Kimi K3.1").put("provider", "nvidia");
        first.attempt(id, model, 2, 3);
        first.complete(id, 200, 1500, "fallback success", 20, 40, 0.001);
        assertEquals(0, first.activeJson().length());

        LogBook second = new LogBook(f);
        JSONArray history = second.toJson();
        assertEquals(1, history.length());
        JSONObject row = history.getJSONObject(0);
        assertEquals("claude-sonnet-4-5", row.optString("requestedModel"));
        assertEquals("Kimi K3.1", row.optString("model"));
        assertEquals("nvidia", row.optString("provider"));
        assertEquals(2, row.optInt("attempt"));
        assertTrue(row.optBoolean("stream"));
    }

    @Test
    public void clearPersistsAndDoesNotLeaveActiveRequest() throws Exception {
        File f = new File(tmp.getRoot(), "requests.json");
        LogBook first = new LogBook(f);
        String id = first.begin("model-a", false);
        first.finish(id);
        first.add("model-a", 200, 5, "ok");
        first.clear();
        LogBook second = new LogBook(f);
        assertEquals(0, second.toJson().length());
        assertFalse(second.activeJson().length() > 0);
    }

    @Test
    public void fallbackReasonsAndRequestTypeAreRecorded() throws Exception {
        File f = new File(tmp.getRoot(), "requests.json");
        LogBook log = new LogBook(f);
        String id = log.begin("claude-sonnet-4-5", false);
        log.kind(id, false, true, false);
        JSONObject a = new JSONObject().put("alias", "Kimi").put("provider", "p1");
        JSONObject b = new JSONObject().put("alias", "GLM").put("provider", "p2");
        log.attempt(id, a, 1, 2);
        log.failAttempt(id, 429, "rate_limit", "tokens per minute exceeded");
        log.attempt(id, b, 2, 2);
        log.complete(id, 200, 900, "ok", 10, 20, 0.01);

        JSONObject row = new LogBook(f).toJson().getJSONObject(0);
        assertEquals("tools", row.optString("type"));
        assertTrue(row.optBoolean("hasTools"));
        assertTrue(row.optBoolean("fallback"));
        assertEquals(1, row.optInt("errors"));
        assertTrue(row.optString("fallbackReason").contains("rate_limit"));
        JSONObject failed = row.getJSONArray("attempts").getJSONObject(0);
        assertEquals(429, failed.optInt("status"));
        assertEquals("rate_limit", failed.optString("kind"));
        assertTrue(failed.optString("error").contains("tokens per minute"));
        assertEquals("GLM", row.optString("model"));
        assertEquals("claude-sonnet-4-5", row.optString("requestedModel"));
    }

    @Test
    public void failedRequestIsMarkedFailedAndStreamingStateIsLive() throws Exception {
        LogBook log = new LogBook();
        String id = log.begin("m", true);
        log.attempt(id, new JSONObject().put("id", "m1"), 1, 1);
        log.markStreaming(id);
        JSONObject live = log.activeJson().getJSONObject(0);
        assertEquals("streaming", live.optString("state"));
        assertEquals("streaming", live.optString("type"));
        log.complete(id, 529, 2500, "stalled", 0, 0, 0);
        assertEquals("failed", log.toJson().getJSONObject(0).optString("state"));
    }
}

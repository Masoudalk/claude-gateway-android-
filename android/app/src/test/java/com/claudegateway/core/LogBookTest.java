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
}

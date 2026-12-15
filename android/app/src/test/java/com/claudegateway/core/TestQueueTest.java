package com.claudegateway.core;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Test Center queue: sequential order, stop/resume, skip, failure isolation, restart persistence. */
public class TestQueueTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** Test seam: decides each fake result and may block (gate) or mutate config mid-run. */
    private interface Behave {
        JSONObject run(String uid, String kind) throws Exception;
    }

    private Config cfg;
    private String pid;
    private final List<String> calls = Collections.synchronizedList(new ArrayList<String>());
    private volatile Behave behavior;
    private volatile CountDownLatch gate;
    private TestQueue queue;
    private String uid1;
    private String uid2;
    private String uidOff;

    private static final class FakeVault implements Vault {
        @Override
        public String encrypt(String plain) {
            return "e:" + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(plain.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String decrypt(String stored) {
            if (!stored.startsWith("e:")) throw new IllegalArgumentException("bad ciphertext");
            return new String(Base64.getUrlDecoder().decode(stored.substring(2)), StandardCharsets.UTF_8);
        }
    }

    @Before
    public void setUp() throws Exception {
        cfg = new Config(new File(tmp.getRoot(), "config.json"), new FakeVault());
        cfg.load();
        JSONObject p = new JSONObject();
        p.put("name", "P");
        p.put("type", "openai");
        p.put("baseUrl", "https://example.com/v1");
        p.put("apiKey", "sk-x");
        pid = cfg.upsertProvider(p).optString("id");
        uid1 = enable(cfg.addManualModel(pid, "m-1", ""));
        uid2 = enable(cfg.addManualModel(pid, "m-2", ""));
        uidOff = cfg.addManualModel(pid, "m-off", "").optString("uid");
        behavior = new Behave() {
            @Override
            public JSONObject run(String uid, String kind) {
                try { return ok(); } catch (Exception e) { throw new RuntimeException(e); }
            }
        };
        queue = newQueue();
    }

    private TestQueue newQueue() {
        return newQueueFor(cfg);
    }

    private TestQueue newQueueFor(Config c) {
        return new TestQueue(c, new TestQueue.Runner() {
            @Override
            public JSONObject run(JSONObject model, String kind) throws Exception {
                String uid = model == null ? "" : model.optString("uid");
                calls.add(uid + ":" + kind);
                CountDownLatch g = gate;
                if (g != null) g.await(5, TimeUnit.SECONDS);
                return behavior.run(uid, kind);
            }
        });
    }

    private String enable(JSONObject m) throws Exception {
        String uid = m.optString("uid");
        cfg.updateModel(uid, new JSONObject().put("enabled", true));
        return uid;
    }

    private JSONObject status() throws Exception {
        return queue.control("status", null, null, null);
    }

    private JSONObject waitFor(String terminalState, long timeoutMs) throws Exception {
        return waitFor(queue, terminalState, timeoutMs);
    }

    private JSONObject waitFor(TestQueue q, String terminalState, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        JSONObject st = q.control("status", null, null, null);
        while (System.currentTimeMillis() < deadline && "running".equals(st.optString("state"))) {
            Thread.sleep(40);
            st = q.control("status", null, null, null);
        }
        assertEquals("queue did not reach " + terminalState + " in time: " + st, terminalState, st.optString("state"));
        return st;
    }

    private static JSONArray kinds(String... ks) {
        JSONArray a = new JSONArray();
        for (String k : ks) a.put(k);
        return a;
    }

    private static JSONObject ok() throws Exception {
        return new JSONObject().put("ok", true);
    }

    @Test
    public void runsSequentiallyInOrderAndCounts() throws Exception {
        behavior = new Behave() {
            @Override
            public JSONObject run(String uid, String kind) {
                try { return ok(); } catch (Exception e) { throw new RuntimeException(e); }
            }
        };
        // Explicit uids keep the expected order deterministic (JSONObject key order is not).
        queue.control("start", "selected", new JSONArray().put(uid1).put(uid2), kinds("chat", "tools"));
        JSONObject st = waitFor("done", 10000);
        assertEquals(4, st.optInt("done"));
        assertEquals(4, st.optInt("passed"));
        assertEquals(0, st.optInt("failed"));
        assertEquals(4, st.optInt("total"));
        assertEquals("live", st.optString("source"));
        synchronized (calls) {
            assertEquals(Arrays.asList(uid1 + ":chat", uid1 + ":tools", uid2 + ":chat", uid2 + ":tools"),
                    new ArrayList<>(calls));
        }
    }

    @Test
    public void scopesDecideWhichModelsRun() throws Exception {
        behavior = new Behave() {
            @Override
            public JSONObject run(String uid, String kind) {
                try { return ok(); } catch (Exception e) { throw new RuntimeException(e); }
            }
        };
        queue.control("start", "all", null, kinds("chat"));
        JSONObject st = waitFor("done", 10000);
        assertEquals("all includes disabled models", 3, st.optInt("total"));

        calls.clear();
        queue.control("start", "enabled", null, kinds("chat"));
        st = waitFor("done", 10000);
        assertEquals("enabled skips disabled", 2, st.optInt("total"));

        calls.clear();
        queue.control("start", "selected", new JSONArray().put(uid1).put("missing::x"), kinds("chat"));
        st = waitFor("done", 10000);
        assertEquals("unknown uids are filtered at build time", 1, st.optInt("total"));
        assertEquals(1, calls.size());
    }

    @Test
    public void stopHaltsAndResumeContinuesWithoutRepeating() throws Exception {
        String u3 = enable(cfg.addManualModel(pid, "m-3", ""));
        String u4 = enable(cfg.addManualModel(pid, "m-4", ""));
        behavior = new Behave() {
            @Override
            public JSONObject run(String uid, String kind) {
                try { return ok(); } catch (Exception e) { throw new RuntimeException(e); }
            }
        };
        // The gate blocks the first test inside the runner so the stop lands mid-run, deterministically.
        gate = new CountDownLatch(1);
        queue.control("start", "enabled", null, kinds("chat"));
        long deadline = System.currentTimeMillis() + 10000;
        while (calls.size() < 1 && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertEquals(1, calls.size());

        queue.control("stop", null, null, null);
        gate.countDown(); // let the in-flight test finish; the worker must then stay stopped
        waitFor("stopped", 10000);
        Thread.sleep(250);
        assertEquals("no test may run after the stop", 1, calls.size());

        queue.control("resume", null, null, null);
        JSONObject st = waitFor("done", 10000);
        assertEquals(4, st.optInt("total"));
        assertEquals(4, st.optInt("done"));
        assertEquals("every model runs exactly once", 4, calls.size());
        synchronized (calls) {
            assertEquals(4, new HashSet<>(calls).size());
            assertTrue(calls.contains(u3 + ":chat"));
            assertTrue(calls.contains(u4 + ":chat"));
        }
    }

    @Test
    public void modelDeletedMidRunIsSkippedNotFailed() throws Exception {
        behavior = new Behave() {
            @Override
            public JSONObject run(String uid, String kind) throws Exception {
                if (uid1.equals(uid)) cfg.bulkModels("delete", new JSONArray().put(uid2));
                return ok();
            }
        };
        queue.control("start", "enabled", null, kinds("chat"));
        JSONObject st = waitFor("done", 10000);
        assertEquals(1, st.optInt("done"));
        assertEquals(1, st.optInt("passed"));
        assertEquals(1, st.optInt("skipped"));
        assertEquals(0, st.optInt("failed"));
    }

    @Test
    public void oneFailureDoesNotStopTheQueue() throws Exception {
        behavior = new Behave() {
            @Override
            public JSONObject run(String uid, String kind) throws Exception {
                JSONObject r = new JSONObject().put("ok", uid2.equals(uid));
                if (!uid2.equals(uid)) { r.put("status", 500); r.put("error", "boom"); }
                return r;
            }
        };
        queue.control("start", "enabled", null, kinds("chat"));
        JSONObject st = waitFor("done", 10000);
        assertEquals(2, st.optInt("done"));
        assertEquals(1, st.optInt("passed"));
        assertEquals(1, st.optInt("failed"));
        assertEquals(2, calls.size());
    }

    @Test
    public void interruptedRunResumesAfterRestart() throws Exception {
        behavior = new Behave() {
            @Override
            public JSONObject run(String uid, String kind) {
                try { return ok(); } catch (Exception e) { throw new RuntimeException(e); }
            }
        };
        // Simulate a run that was mid-flight when the app died: idx already past the first model.
        JSONObject st = new JSONObject();
        st.put("items", new JSONArray()
                .put(new JSONObject().put("uid", uid1).put("kinds", kinds("chat")))
                .put(new JSONObject().put("uid", uid2).put("kinds", kinds("chat"))));
        st.put("idx", 1);
        st.put("kidx", 0);
        st.put("total", 2);
        st.put("done", 1);
        st.put("passed", 1);
        st.put("failed", 0);
        st.put("skipped", 0);
        st.put("state", "running");
        st.put("startedAt", System.currentTimeMillis());
        st.put("source", "live");
        cfg.setTestState(st);

        // The app really died: reload the config from disk like a fresh start would,
        // and a brand-new queue must continue the incomplete run from where it stopped.
        Config reloaded = new Config(new File(tmp.getRoot(), "config.json"), new FakeVault());
        reloaded.load();
        TestQueue restarted = newQueueFor(reloaded);
        restarted.resumeIfInterrupted();
        JSONObject fin = waitFor(restarted, "done", 10000);
        assertEquals(2, fin.optInt("done"));
        assertEquals(1, calls.size());
        assertEquals(uid2 + ":chat", calls.get(0));
    }

    @Test
    public void invalidActionIsRejected() throws Exception {
        try {
            queue.control("nonsense", null, null, null);
            throw new AssertionError("expected rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("action"));
        }
    }

    @Test
    public void emptyScopeIsRejected() throws Exception {
        try {
            queue.control("start", "selected", new JSONArray().put("nope::x"), kinds("chat"));
            throw new AssertionError("expected rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("نطاق"));
        }
    }
}

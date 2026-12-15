package com.claudegateway.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Test Center queue: sequential, persistent, stoppable and resumable.
 * The state lives under the config key "testState", so a run survives page closes,
 * app restarts and force-stop; an interrupted run resumes when the gateway starts again.
 * Results always come from the real provider (this queue is only ever started by the
 * user from the dashboard); CI exercises the queue against mock servers and never here.
 */
public final class TestQueue {
    public interface Runner {
        JSONObject run(JSONObject model, String kind) throws Exception;
    }

    public static final String[] KINDS = {"chat", "tools", "vision", "stream"};

    private final Config cfg;
    private final Runner runner;
    private final Object lock = new Object();
    private volatile boolean stopFlag;
    private volatile boolean workerBusy;
    private Thread worker;

    public TestQueue(Config cfg, Runner runner) {
        this.cfg = cfg;
        this.runner = runner;
    }

    /** Admin entry point: start | stop | resume | status. */
    public JSONObject control(String action, String scope, JSONArray uids, JSONArray kinds) throws Exception {
        synchronized (lock) {
            JSONObject st = cfg.testState();
            String act = action == null || action.isEmpty() ? "status" : action;
            if ("stop".equals(act)) {
                stopFlag = true;
                st.put("state", "stopped");
                st.put("current", "");
                st.put("currentKind", "");
                st.put("stoppedAt", System.currentTimeMillis());
                cfg.setTestState(st);
                return statusLocked();
            }
            if ("status".equals(act)) return statusLocked();
            if ("resume".equals(act)) {
                JSONArray items = st.optJSONArray("items");
                if (items == null || st.optInt("idx", 0) >= items.length()) {
                    st.put("state", st.optInt("done", 0) > 0 ? "done" : "idle");
                    cfg.setTestState(st);
                    return statusLocked();
                }
                st.put("state", "running");
                st.put("startedAt", System.currentTimeMillis());
                st.put("finishedAt", 0);
                cfg.setTestState(st);
                stopFlag = false;
                startWorkerLocked();
                return statusLocked();
            }
            if (!"start".equals(act)) throw new IllegalArgumentException("action غير معروف: " + act);
            JSONArray items = buildItems(scope, uids, kinds);
            if (items.length() == 0) throw new IllegalArgumentException("لا توجد نماذج مطابقة للنطاق المحدد");
            int total = 0;
            for (int i = 0; i < items.length(); i++) total += items.getJSONObject(i).optJSONArray("kinds").length();
            st.put("items", items);
            st.put("idx", 0);
            st.put("kidx", 0);
            st.put("total", total);
            st.put("done", 0);
            st.put("passed", 0);
            st.put("failed", 0);
            st.put("skipped", 0);
            st.put("state", "running");
            st.put("current", "");
            st.put("currentKind", "");
            st.put("startedAt", System.currentTimeMillis());
            st.put("finishedAt", 0);
            st.put("source", "live");
            cfg.setTestState(st);
            stopFlag = false;
            startWorkerLocked();
            return statusLocked();
        }
    }

    /** Resume an interrupted run after a restart. Called at gateway start-up. */
    public void resumeIfInterrupted() {
        try {
            JSONObject st = cfg.testState();
            JSONArray items = st.optJSONArray("items");
            if ("running".equals(st.optString("state")) && items != null
                    && st.optInt("idx", 0) < items.length()) {
                control("resume", null, null, null);
            }
        } catch (Exception ignored) {
            // Queue recovery is best-effort; the status endpoint reports the truth.
        }
    }

    /** Stop the worker between tests; used on gateway shutdown. */
    public void shutdown() {
        stopFlag = true;
    }

    private JSONArray buildItems(String scope, JSONArray uids, JSONArray kinds) throws JSONException {
        JSONArray ks = sanitizeKinds(kinds);
        List<String> targets = new ArrayList<>();
        JSONObject models = cfg.models();
        if (uids != null && uids.length() > 0) {
            for (int i = 0; i < uids.length(); i++) {
                String u = uids.optString(i, "");
                if (models.has(u)) targets.add(u);
            }
        } else {
            Iterator<String> it = models.keys();
            while (it.hasNext()) {
                String u = it.next();
                JSONObject m = models.optJSONObject(u);
                if (m == null) continue;
                // "all" includes disabled and hidden models; "enabled" filters them out.
                if ("enabled".equals(scope) && !m.optBoolean("enabled")) continue;
                targets.add(u);
            }
        }
        JSONArray items = new JSONArray();
        for (String u : targets) {
            JSONObject item = new JSONObject();
            item.put("uid", u);
            item.put("kinds", new JSONArray(ks.toString()));
            items.put(item);
        }
        return items;
    }

    private static JSONArray sanitizeKinds(JSONArray kinds) throws JSONException {
        JSONArray ks = new JSONArray();
        if (kinds == null) return new JSONArray().put("chat");
        for (int i = 0; i < kinds.length(); i++) {
            String k = kinds.optString(i, "");
            boolean known = false;
            for (String valid : KINDS) if (k.equals(valid)) known = true;
            if (!known) continue;
            boolean dup = false;
            for (int j = 0; j < ks.length(); j++) if (k.equals(ks.optString(j))) dup = true;
            if (!dup) ks.put(k);
        }
        if (ks.length() == 0) return new JSONArray().put("chat");
        return ks;
    }

    private void startWorkerLocked() {
        if (workerBusy) return; // a live worker re-reads state every iteration and picks the run up
        workerBusy = true;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    drain();
                } finally {
                    workerBusy = false;
                }
            }
        }, "test-center");
        worker.setDaemon(true);
        worker.start();
    }

    private void drain() {
        try {
            while (!stopFlag) {
                JSONObject model;
                String kind;
                long runId;
                synchronized (lock) {
                    JSONObject st = cfg.testState();
                    if (!"running".equals(st.optString("state"))) return;
                    JSONArray items = st.optJSONArray("items");
                    int idx = st.optInt("idx", 0);
                    if (items == null || idx >= items.length()) {
                        st.put("state", "done");
                        st.put("current", "");
                        st.put("currentKind", "");
                        st.put("finishedAt", System.currentTimeMillis());
                        cfg.setTestState(st);
                        return;
                    }
                    JSONObject item = items.optJSONObject(idx);
                    String uid = item == null ? "" : item.optString("uid");
                    JSONArray kinds = item == null ? new JSONArray() : item.optJSONArray("kinds");
                    int kidx = Math.max(0, st.optInt("kidx", 0));
                    model = cfg.model(uid);
                    if (model == null || kinds.length() == 0) {
                        // Deleted mid-run: skip the item's remaining kinds without failing the queue.
                        st.put("skipped", st.optInt("skipped", 0) + Math.max(0, kinds.length() - kidx));
                        st.put("idx", idx + 1);
                        st.put("kidx", 0);
                        cfg.setTestState(st);
                        continue;
                    }
                    kind = kinds.optString(kidx, "chat");
                    runId = st.optLong("startedAt", 0);
                    st.put("current", uid);
                    st.put("currentKind", kind);
                    cfg.setTestState(st);
                }
                // The real provider call happens outside the lock so control() stays responsive.
                JSONObject res;
                try {
                    res = runner.run(model, kind);
                } catch (Exception e) {
                    res = new JSONObject();
                    try {
                        res.put("ok", false);
                        res.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                    } catch (JSONException ignored) {
                    }
                }
                synchronized (lock) {
                    JSONObject cur = cfg.testState();
                    if (cur.optLong("startedAt", 0) != runId) return; // a newer run replaced this one
                    boolean ok = res != null && res.optBoolean("ok", false);
                    if (ok) cur.put("passed", cur.optInt("passed", 0) + 1);
                    else cur.put("failed", cur.optInt("failed", 0) + 1);
                    cur.put("done", cur.optInt("done", 0) + 1);
                    JSONArray items = cur.optJSONArray("items");
                    int idx = cur.optInt("idx", 0);
                    JSONObject item = items == null || idx >= items.length() ? null : items.optJSONObject(idx);
                    JSONArray kinds = item == null ? new JSONArray() : item.optJSONArray("kinds");
                    int kidx = Math.max(0, cur.optInt("kidx", 0));
                    if (kidx + 1 < kinds.length()) cur.put("kidx", kidx + 1);
                    else {
                        cur.put("idx", idx + 1);
                        cur.put("kidx", 0);
                    }
                    cur.put("current", "");
                    cur.put("currentKind", "");
                    cfg.setTestState(cur);
                }
            }
            if (stopFlag) {
                JSONObject st = cfg.testState();
                if ("running".equals(st.optString("state"))) {
                    st.put("state", "stopped");
                    st.put("current", "");
                    st.put("currentKind", "");
                    st.put("stoppedAt", System.currentTimeMillis());
                    cfg.setTestState(st);
                }
            }
        } catch (Exception e) {
            try {
                JSONObject st = cfg.testState();
                st.put("state", "error");
                st.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                st.put("current", "");
                st.put("currentKind", "");
                cfg.setTestState(st);
            } catch (Exception ignored) {
            }
        }
    }

    private JSONObject statusLocked() throws Exception {
        JSONObject st = cfg.testState();
        boolean running = "running".equals(st.optString("state"));
        if (running && !workerBusy && (worker == null || !worker.isAlive())) {
            // The worker died or a resume raced with its exit: heal via this (polled) status call.
            startWorkerLocked();
        }
        st.put("workerBusy", workerBusy);
        return st;
    }
}

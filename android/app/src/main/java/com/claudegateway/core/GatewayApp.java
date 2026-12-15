package com.claudegateway.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Wires the HTTP server to the gateway, the admin API and the dashboard. */
public final class GatewayApp implements Admin.Status {
    private final Config cfg;
    private final LogBook log;
    private final Gateway gw;
    private final Admin admin;
    private final GatewayServer server;
    private volatile boolean running;
    private volatile long startedAt;
    private volatile int port;

    public GatewayApp(Config cfg, LogBook log, Admin.Dashboard dashboard) {
        this.cfg = cfg;
        this.log = log;
        this.gw = new Gateway(cfg, log);
        this.admin = new Admin(cfg, gw, log, dashboard, this);
        this.server = new GatewayServer(new GatewayServer.Handler() {
            @Override
            public void handle(HttpRequest req, Exchange ex) throws Exception {
                route(req, ex);
            }
        }, null);
    }

    public synchronized int start() throws Exception {
        if (running) return port;
        port = server.start(cfg.port());
        startedAt = System.currentTimeMillis();
        running = true;
        return port;
    }

    public synchronized void stop() {
        running = false;
        server.stop();
    }

    public synchronized void shutdown() {
        stop();
        gw.close();
    }

    public boolean isRunning() {
        return running;
    }

    @Override
    public boolean running() {
        return running;
    }

    public int port() {
        return port;
    }

    public long uptimeSec() {
        long t = startedAt;
        return running && t > 0 ? (System.currentTimeMillis() - t) / 1000 : 0;
    }

    public Gateway gateway() {
        return gw;
    }

    public Admin admin() {
        return admin;
    }

    private void route(HttpRequest req, Exchange ex) throws Exception {
        String p = req.path;
        if (req.isOptions()) {
            ex.sendEmpty(204, p.startsWith("/v1/") ? v1Headers() : new HashMap<String, String>());
            return;
        }
        if (req.isGet() && ("/".equals(p) || "/index.html".equals(p))) {
            Map<String, String> h = new HashMap<>();
            h.put("content-type", "text/html; charset=utf-8");
            h.put("cache-control", "no-store");
            h.put("x-frame-options", "DENY");
            h.put("content-security-policy",
                    "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; "
                            + "img-src 'self' data:; connect-src 'self'; form-action 'none'; base-uri 'none'; frame-ancestors 'none'");
            ex.sendBytes(200, "text/html; charset=utf-8", Util.utf8(admin.dashboardHtml()), h);
            return;
        }
        if (req.isGet() && "/favicon.ico".equals(p)) {
            ex.sendEmpty(204, null);
            return;
        }
        if (p.startsWith("/api/")) {
            if (!admin.guard(req)) {
                ex.sendJson(403, Util.errObj("forbidden", "permission_error"));
                return;
            }
            admin.handle(req, ex);
            return;
        }
        if (p.startsWith("/v1/")) {
            if (!authOk(req)) {
                log.add("gateway", 401, 0, "invalid or missing access key from client");
                ex.sendJson(401, Util.errObj("invalid access key", "authentication_error"), v1Headers());
                return;
            }
            if (req.isPost() && "/v1/messages".equals(p)) {
                gw.handleMessages(req, ex);
                return;
            }
            if (req.isPost() && "/v1/messages/count_tokens".equals(p)) {
                JSONObject b;
                try {
                    b = req.json();
                } catch (Exception e) {
                    ex.sendJson(400, Util.errObj("invalid json", "invalid_request_error"), v1Headers());
                    return;
                }
                JSONObject r = new JSONObject();
                r.put("input_tokens", Util.estimateTokens(b));
                ex.sendJson(200, r, v1Headers());
                return;
            }
            if (req.isGet() && "/v1/models".equals(p)) {
                ex.sendJson(200, modelsList(), v1Headers());
                return;
            }
        }
        ex.sendJson(404, Util.errObj("not found: " + p, "not_found_error"));
    }

    private boolean authOk(HttpRequest req) {
        String key;
        try {
            key = cfg.accessKey();
        } catch (Exception e) {
            return false;
        }
        if (key == null || key.isEmpty()) return true;
        String got = req.header("x-api-key");
        if (got == null || got.isEmpty()) {
            String auth = req.header("authorization");
            if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) got = auth.substring(7).trim();
        }
        if (got == null) return false;
        return MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), got.getBytes(StandardCharsets.UTF_8));
    }

    private Map<String, String> v1Headers() throws Exception {
        Map<String, String> h = new HashMap<>();
        if (cfg.settings().optBoolean("corsOpen", false)) {
            h.put("access-control-allow-origin", "*");
            h.put("access-control-allow-headers", "*");
            h.put("access-control-allow-methods", "GET,POST,OPTIONS");
        }
        return h;
    }

    private JSONObject modelsList() throws Exception {
        JSONArray data = new JSONArray();
        java.util.Set<String> seen = new java.util.HashSet<>();
        JSONArray combos = cfg.combos();
        for (int i = 0; i < combos.length(); i++) {
            JSONObject c = combos.optJSONObject(i);
            if (c != null) addModel(data, seen, c.optString("name", ""));
        }
        JSONObject models = cfg.models();
        java.util.Iterator<String> it = models.keys();
        while (it.hasNext()) {
            JSONObject m = models.optJSONObject(it.next());
            if (m != null && m.optBoolean("enabled")) {
                String alias = m.optString("alias", "");
                addModel(data, seen, alias.isEmpty() ? m.optString("id") : alias);
            }
        }
        if (data.length() == 0) {
            JSONObject def = cfg.resolveSelection(cfg.settings().optString("defaultModel", ""));
            if (def != null) {
                JSONObject c = def.optJSONObject("combo");
                JSONObject m = def.optJSONObject("model");
                if (c != null) addModel(data, seen, c.optString("name"));
                else if (m != null) addModel(data, seen, m.optString("alias").isEmpty() ? m.optString("id") : m.optString("alias"));
            }
        }
        JSONObject out = new JSONObject();
        out.put("data", data);
        out.put("has_more", false);
        out.put("first_id", data.length() > 0 ? data.getJSONObject(0).optString("id") : JSONObject.NULL);
        out.put("last_id", data.length() > 0 ? data.getJSONObject(data.length() - 1).optString("id") : JSONObject.NULL);
        return out;
    }

    private static void addModel(JSONArray data, java.util.Set<String> seen, String id) throws Exception {
        if (id == null || id.isEmpty() || !seen.add(id)) return;
        JSONObject o = new JSONObject();
        o.put("type", "model");
        o.put("id", id);
        o.put("display_name", id);
        o.put("created_at", "2025-01-01T00:00:00Z");
        data.put(o);
    }

    /** MainActivity calls this after start failure to show one clean line. */
    public static String friendly(Throwable e) {
        String m = e == null ? "" : String.valueOf(e.getMessage());
        if (m.contains("EADDRINUSE") || m.contains("Address already in use") || m.contains("bind failed")) {
            return "المنفذ مستخدم من تطبيق آخر. غيّره من الإعدادات.";
        }
        return Util.redact(m.isEmpty() ? "تعذر تشغيل البوابة" : m);
    }

}

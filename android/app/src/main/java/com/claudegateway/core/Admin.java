package com.claudegateway.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Admin API: loopback-only guard, token check and JSON mutations.
 * The dashboard HTML embeds the token; every /api call must echo it in x-admin-token.
 */
public final class Admin {
    public interface Dashboard {
        String html(String adminToken) throws Exception;
    }

    public interface Status {
        boolean running();
        int port();
        long uptimeSec();
    }

    private final Config cfg;
    private final Gateway gw;
    private final LogBook log;
    private final Dashboard dashboard;
    private final Status status;

    public Admin(Config cfg, Gateway gw, LogBook log, Dashboard dashboard, Status status) {
        this.cfg = cfg;
        this.gw = gw;
        this.log = log;
        this.dashboard = dashboard;
        this.status = status;
    }

    /** True when the request is allowed to touch the admin surface at all. */
    public boolean guard(HttpRequest req) {
        String host = req.header("host");
        if (host == null || host.trim().isEmpty()) return false;
        String hostOnly = hostOnly(host);
        if (!Util.isLoopbackHost(hostOnly)) return false;
        String origin = req.header("origin");
        if (origin != null && !origin.isEmpty()) {
            try {
                String oh = new java.net.URI(origin).getHost();
                if (oh == null || !oh.equalsIgnoreCase(hostOnly)) return false;
            } catch (Exception e) {
                return false;
            }
        }
        String site = req.header("sec-fetch-site");
        if (site != null && !"same-origin".equals(site) && !"none".equals(site)) return false;
        return true;
    }

    public boolean tokenOk(HttpRequest req) {
        String expected = cfg.adminToken();
        String got = req.header("x-admin-token");
        if (expected == null || expected.isEmpty() || got == null) return false;
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), got.getBytes(StandardCharsets.UTF_8));
    }

    private static String hostOnly(String host) {
        String h = host.trim();
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            return end > 0 ? h.substring(0, end + 1) : h;
        }
        int colon = h.lastIndexOf(':');
        if (colon > 0 && h.indexOf(':') == colon) return h.substring(0, colon);
        return h;
    }

    public void handle(HttpRequest req, Exchange ex) throws Exception {
        if (!tokenOk(req)) {
            sendApiError(ex, 403, "admin token مطلوب");
            return;
        }
        String p = req.path;
        if (req.isGet()) {
            if ("/api/state".equals(p)) {
                ex.sendJson(200, cfg.publicState(status.running(), status.uptimeSec(), status.port()));
                return;
            }
            if ("/api/log".equals(p)) {
                JSONObject o = new JSONObject();
                o.put("log", log.toJson());
                ex.sendJson(200, o);
                return;
            }
            if ("/api/ops".equals(p)) {
                JSONObject o = new JSONObject();
                o.put("active", log.activeJson());
                JSONArray history = log.toJson();
                o.put("last", history.length() > 0 ? history.getJSONObject(0) : JSONObject.NULL);
                ex.sendJson(200, o);
                return;
            }
            if ("/api/export".equals(p)) {
                export(req, ex);
                return;
            }
            if ("/api/diagnostics".equals(p)) {
                ex.sendJson(200, cfg.diagnostics());
                return;
            }
            if ("/api/cc/info".equals(p)) {
                ex.sendJson(200, ccInfo());
                return;
            }
            if ("/api/ui-state".equals(p)) {
                ex.sendJson(200, cfg.uiState());
                return;
            }
            sendApiError(ex, 404, "not found");
            return;
        }
        if (!req.isPost()) {
            sendApiError(ex, 405, "method not allowed");
            return;
        }
        String ct = req.header("content-type");
        if (ct == null || !ct.toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) {
            sendApiError(ex, 415, "Content-Type: application/json مطلوب");
            return;
        }
        JSONObject b;
        try {
            b = req.json();
        } catch (Exception e) {
            sendApiError(ex, 400, "JSON غير صالح");
            return;
        }
        if ("/api/log/clear".equals(p)) {
            log.clear();
            ex.sendJson(200, ok());
            return;
        }
        if ("/api/stats/reset".equals(p)) {
            cfg.resetStats();
            cfg.markDirty();
            ex.sendJson(200, ok());
            return;
        }
        if ("/api/config/recover".equals(p)) {
            try {
                cfg.recover(b.optString("action", ""));
            } catch (Exception e) {
                sendApiError(ex, 400, Util.redact(e.getMessage()));
                return;
            }
            sendState(ex);
            return;
        }
        if ("/api/provider".equals(p)) {
            JSONObject saved;
            try {
                saved = cfg.upsertProvider(b);
            } catch (Exception e) {
                sendApiError(ex, 400, e.getMessage());
                return;
            }
            cfg.autoDefault();
            cfg.markDirty();
            sendState(ex);
            // Saving a provider or its key must really connect and pull the catalog (in background).
            gw.autoSyncProvider(saved);
            return;
        }
        if ("/api/provider/delete".equals(p)) {
            cfg.deleteProvider(b.optString("id"));
            cfg.autoDefault();
            cfg.markDirty();
            sendState(ex);
            return;
        }
        if ("/api/provider/fetch".equals(p)) {
            JSONObject pr = cfg.provider(b.optString("id"));
            if (pr == null) {
                sendApiError(ex, 404, "مزود غير موجود");
                return;
            }
            JSONObject r = gw.syncProvider(pr);
            r.put("state", cfg.publicState(status.running(), status.uptimeSec(), status.port()));
            if (!r.optBoolean("ok", false)) {
                sendApiError(ex, 502, r.optString("error", "fetch failed"));
                return;
            }
            ex.sendJson(200, r);
            return;
        }
        if ("/api/provider/test".equals(p)) {
            JSONObject pr = cfg.provider(b.optString("id"));
            if (pr == null) {
                sendApiError(ex, 404, "مزود غير موجود");
                return;
            }
            JSONObject result = new JSONObject();
            result.put("at", System.currentTimeMillis());
            long t0 = System.currentTimeMillis();
            try {
                JSONObject r = gw.fetchModels(pr);
                result.put("ok", true);
                result.put("kind", "connectivity");
                result.put("status", 200);
                result.put("message", "اتصال ناجح (" + r.optInt("total", 0) + " نموذج)");
            } catch (Exception e) {
                int status = e instanceof HttpError ? ((HttpError) e).status : Util.httpStatusFromMessage(e.getMessage());
                String msg = Util.redact(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                if (msg.length() > 220) msg = msg.substring(0, 220);
                result.put("ok", false);
                result.put("kind", Util.errorKind(status, msg));
                result.put("status", status);
                result.put("message", msg);
            }
            result.put("ms", System.currentTimeMillis() - t0);
            cfg.setProviderTest(pr.optString("id"), result);
            cfg.markDirty();
            ex.sendJson(200, result);
            return;
        }
        if ("/api/model/add".equals(p)) {
            JSONObject pr = cfg.provider(b.optString("provider"));
            String id = b.optString("id", "").trim();
            if (pr == null || id.isEmpty()) {
                sendApiError(ex, 400, "بيانات ناقصة");
                return;
            }
            String uid = pr.optString("id") + "::" + id;
            if (cfg.addManualModel(pr.optString("id"), id, b.optString("alias", "")) == null) {                sendApiError(ex, 400, "بيانات ناقصة");
                return;
            }
            cfg.markDirty();
            sendState(ex);
            return;
        }
        if ("/api/model/update".equals(p)) {
            JSONObject m = cfg.updateModel(b.optString("uid"), b.optJSONObject("patch"));
            if (m == null) {
                sendApiError(ex, 404, "not found");
                return;
            }
            cfg.autoDefault();
            cfg.markDirty();
            JSONObject r = new JSONObject();
            r.put("model", m);
            ex.sendJson(200, r);
            return;
        }
        if ("/api/model/bulk".equals(p)) {
            cfg.bulkModelsScoped(b.optString("action"), b.optJSONArray("uids"),
                    b.optString("scope", ""), b.optJSONObject("filters"));
            cfg.autoDefault();
            cfg.markDirty();
            sendState(ex);
            return;
        }
        if ("/api/cooldown/reset".equals(p)) {
            cfg.resetCooldowns(b.optString("uid", ""));
            cfg.markDirty();
            sendState(ex);
            return;
        }
        if ("/api/combo".equals(p)) {
            try {
                cfg.upsertCombo(b);
            } catch (Exception e) {
                sendApiError(ex, 400, e.getMessage());
                return;
            }
            cfg.markDirty();
            sendState(ex);
            return;
        }
        if ("/api/combo/delete".equals(p)) {
            cfg.deleteCombo(b.optString("id"));
            cfg.autoDefault();
            cfg.markDirty();
            sendState(ex);
            return;
        }
        if ("/api/test".equals(p)) {
            JSONObject m = cfg.model(b.optString("uid"));
            if (m == null) {
                sendApiError(ex, 404, "not found");
                return;
            }
            String kind = b.optString("kind", "chat");
            if (!"tools".equals(kind) && !"vision".equals(kind) && !"stream".equals(kind)) kind = "chat";
            gw.runTest(m, kind);
            cfg.markDirty();
            JSONObject r = new JSONObject();
            r.put("model", m);
            r.put("source", "live");
            ex.sendJson(200, r);
            return;
        }
        if ("/api/ui-state".equals(p)) {
            cfg.setUiState(b);
            ex.sendJson(200, ok());
            return;
        }
        if ("/api/test/queue".equals(p)) {
            try {
                JSONObject r = gw.testQueue().control(
                        b.optString("action", "status"),
                        b.optString("scope", ""),
                        b.optJSONArray("uids"),
                        b.optJSONArray("kinds"));
                ex.sendJson(200, r);
            } catch (Exception e) {
                sendApiError(ex, 400, Util.redact(e.getMessage() == null ? "queue error" : e.getMessage()));
            }
            return;
        }
        if ("/api/settings".equals(p)) {
            cfg.applySettings(b);
            cfg.autoDefault();
            cfg.markDirty();
            sendState(ex);
            return;
        }
        if ("/api/prompt".equals(p)) {
            JSONArray items = b.optJSONArray("items");
            if (items == null || items.length() == 0) {
                sendApiError(ex, 400, "invalid");
                return;
            }
            try {
                cfg.setPrompt(b);
            } catch (Exception e) {
                sendApiError(ex, 400, e.getMessage());
                return;
            }
            cfg.markDirty();
            sendState(ex);
            return;
        }
        if ("/api/import".equals(p)) {
            try {
                cfg.importConfig(b.optJSONObject("config") != null ? b.getJSONObject("config") : b);
            } catch (Exception e) {
                sendApiError(ex, 400, Util.redact(e.getMessage()));
                return;
            }
            cfg.autoDefault();
            cfg.markDirty();
            sendState(ex);
            return;
        }
        sendApiError(ex, 404, "not found");
    }

    private void sendState(Exchange ex) throws Exception {
        ex.sendJson(200, cfg.publicState(status.running(), status.uptimeSec(), status.port()));
    }

    private static JSONObject ok() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }

    private static void sendApiError(Exchange ex, int status, String message) throws IOException {
        ex.sendJson(status, Util.errObj(message == null ? "error" : message, Util.errorType(status)));
    }

    private void export(HttpRequest req, Exchange ex) throws Exception {
        String what = req.queryParam("what");
        if (what == null || what.isEmpty()) what = "models";
        String fmt = req.queryParam("format");
        if (fmt == null || fmt.isEmpty()) fmt = "json";
        Map<String, String> h = new LinkedHashMap<>();
        if ("config".equals(what)) {
            JSONObject c = cfg.exportConfig(false);
            h.put("content-disposition", "attachment; filename=\"gateway-config.json\"");
            ex.sendText(200, "application/json; charset=utf-8", pretty(c), h);
            return;
        }
        if ("log".equals(what)) {
            h.put("content-disposition", "attachment; filename=\"gateway-log.json\"");
            ex.sendText(200, "application/json; charset=utf-8", pretty(log.toJson()), h);
            return;
        }
        if ("results".equals(what)) {
            JSONArray rows = new JSONArray();
            JSONArray models = cfg.modelRows();
            for (int i = 0; i < models.length(); i++) {
                JSONObject m = models.optJSONObject(i);
                if (m == null) continue;
                JSONObject r = new JSONObject();
                r.put("provider", m.optString("provider"));
                r.put("id", m.optString("id"));
                JSONObject model = cfg.model(m.optString("provider") + "::" + m.optString("id"));
                r.put("test", model == null ? new JSONObject() : model.optJSONObject("test"));
                rows.put(r);
            }
            h.put("content-disposition", "attachment; filename=\"models-results.json\"");
            ex.sendText(200, "application/json; charset=utf-8", pretty(rows), h);
            return;
        }
        if ("csv".equals(fmt)) {
            h.put("content-disposition", "attachment; filename=\"models.csv\"");
            ex.sendText(200, "text/csv; charset=utf-8", cfg.modelsCsv(), h);
            return;
        }
        h.put("content-disposition", "attachment; filename=\"models.json\"");
        ex.sendText(200, "application/json; charset=utf-8", pretty(cfg.modelRows()), h);
    }

    private static String pretty(Object o) throws Exception {
        String compact = o instanceof JSONArray ? ((JSONArray) o).toString(2) : ((JSONObject) o).toString(2);
        return compact;
    }

    public String dashboardHtml() throws Exception {
        return dashboard.html(cfg.adminToken());
    }

    /**
     * Everything the Claude Code integration page needs. Never contains secrets: the access
     * key is reported as set/unset only, and the ready-made env block carries a placeholder.
     */
    private JSONObject ccInfo() throws Exception {
        JSONObject o = new JSONObject();
        String base = "http://127.0.0.1:" + cfg.port();
        o.put("baseUrl", base);
        o.put("accessKeySet", !cfg.accessKey().isEmpty());
        boolean cc = cfg.settings().optBoolean("ccAliases", true);
        o.put("discovery", cc);
        // Claude Code's /model picker only lists ids starting with claude or anthropic.
        JSONArray ccIds = new JSONArray();
        JSONArray listed = gw.modelsList().getJSONArray("data");
        for (int i = 0; i < listed.length(); i++) {
            String id = listed.getJSONObject(i).optString("id");
            if (id.startsWith("claude") || id.startsWith("anthropic")) ccIds.put(id);
        }
        o.put("ccIds", ccIds);
        o.put("expectedCount", ccIds.length());
        JSONObject map = cfg.settings().getJSONObject("map");
        JSONObject tiers = new JSONObject();
        for (String k : new String[]{"haiku", "sonnet", "opus"}) {
            String sel = map.optString(k, "");
            JSONObject t = new JSONObject();
            t.put("sel", sel);
            t.put("wire", wireId(sel));
            tiers.put(k, t);
        }
        o.put("tiers", tiers);
        o.put("defaultModel", cfg.settings().optString("defaultModel"));
        JSONObject env = new JSONObject();
        env.put("ANTHROPIC_BASE_URL", base);
        env.put("ANTHROPIC_API_KEY", "<your-gateway-access-key>");
        if (cc) env.put("CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY", "1");
        for (String k : new String[]{"haiku", "sonnet", "opus"}) {
            String wire = wireId(map.optString(k, ""));
            if (!wire.isEmpty()) env.put("ANTHROPIC_DEFAULT_" + k.toUpperCase(java.util.Locale.ROOT) + "_MODEL", wire);
        }
        o.put("env", env);
        return o;
    }

    /** The id Claude Code should send for a selection: original model id, combo name, or "". */
    private String wireId(String sel) throws Exception {
        if (sel == null || sel.isEmpty()) return "";
        if (sel.startsWith("c:")) {
            JSONObject c = cfg.combo(sel.substring(2));
            return c == null ? "" : c.optString("name", "");
        }
        JSONObject m = cfg.model(sel);
        return m == null ? "" : m.optString("id", "");
    }
}

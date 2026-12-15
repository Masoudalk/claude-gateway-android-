package com.claudegateway.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shared helpers ported from claude-gateway-v3.js. */
public final class Util {
    private Util() {}

    public static final String VERSION = "3.2.0";

    public static String trimU(String u) {
        if (u == null) return "";
        String s = u.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /** Extracts "HTTP 401: ..." style statuses from exception messages; 0 when absent. */
    public static int httpStatusFromMessage(String msg) {
        if (msg == null) return 0;
        Matcher m = Pattern.compile("HTTP (\\d{3})(?!\\d)").matcher(msg);
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
        }
        return 0;
    }

    public static String rid(String prefix) {
        return prefix + Long.toString(System.nanoTime(), 36) + Integer.toString((int) (Math.random() * 1_000_000), 36);
    }

    public static String slug(String s) {
        String v = s == null ? "p" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        return v.isEmpty() ? "p" : v;
    }

    public static double num(Object v, double lo, double hi, double def) {
        if (v == null || v == JSONObject.NULL) return def;
        if (v instanceof String && ((String) v).trim().isEmpty()) return def;
        double n;
        try { n = Double.parseDouble(String.valueOf(v)); } catch (Exception e) { return def; }
        if (Double.isNaN(n) || Double.isInfinite(n)) return def;
        return Math.min(hi, Math.max(lo, n));
    }

    public static int numInt(Object v, int lo, int hi, int def) {
        return (int) Math.round(num(v, lo, hi, def));
    }

    public static JSONObject errObj(String message, String type) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "error");
            JSONObject e = new JSONObject();
            e.put("type", type == null ? "api_error" : type);
            e.put("message", message == null ? "" : message);
            o.put("error", e);
            return o;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String errorType(int status) {
        switch (status) {
            case 400: return "invalid_request_error";
            case 401: return "authentication_error";
            case 402:
            case 403: return "permission_error";
            case 404: return "not_found_error";
            case 413: return "request_too_large";
            case 429: return "rate_limit_error";
            default: return status >= 500 ? "api_error" : "invalid_request_error";
        }
    }

    public static String safeToolName(String n) {
        String s = String.valueOf(n == null ? "" : n).replaceAll("[^a-zA-Z0-9_-]", "_");
        if (s.length() > 64) s = s.substring(0, 64);
        return s.isEmpty() ? "tool" : s;
    }

    public static JSONObject toolNameMaps(JSONArray tools) {
        try {
            JSONObject to = new JSONObject();
            JSONObject back = new JSONObject();
            Set<String> used = new LinkedHashSet<>();
            if (tools != null) {
                for (int i = 0; i < tools.length(); i++) {
                    JSONObject t = tools.optJSONObject(i);
                    if (t == null) continue;
                    String name = t.optString("name", "");
                    String safe = safeToolName(name);
                    String k = safe;
                    int n = 1;
                    while (used.contains(k)) k = safe.substring(0, Math.min(58, safe.length())) + "_" + (n++);
                    used.add(k);
                    to.put(name, k);
                    back.put(k, name);
                }
            }
            JSONObject o = new JSONObject();
            o.put("to", to);
            o.put("back", back);
            return o;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    public static Object cleanSchema(Object s) {
        try {
            return cleanSchemaInner(s);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object cleanSchemaInner(Object s) throws JSONException {
        if (s instanceof JSONArray) {
            JSONArray a = (JSONArray) s;
            JSONArray out = new JSONArray();
            for (int i = 0; i < a.length(); i++) out.put(cleanSchemaInner(a.opt(i)));
            return out;
        }
        if (!(s instanceof JSONObject)) return s;
        JSONObject o = (JSONObject) s;
        JSONObject out = new JSONObject();
        Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String k = it.next();
            if ("$schema".equals(k) || "$id".equals(k)) continue;
            out.put(k, cleanSchemaInner(o.opt(k)));
        }
        return out;
    }

    public static String blocksText(Object c) {
        if (c == null || c == JSONObject.NULL) return "";
        if (c instanceof String) return (String) c;
        if (!(c instanceof JSONArray)) return "";
        JSONArray a = (JSONArray) c;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < a.length(); i++) {
            JSONObject b = a.optJSONObject(i);
            if (b != null && "text".equals(b.optString("type"))) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(b.optString("text", ""));
            }
        }
        return sb.toString();
    }

    /** Port of repairJson(): fences, embedded object, truncated strings and brackets, trailing commas. */
    public static Object repairJson(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        List<String> tries = new ArrayList<>();
        tries.add(s);
        String stripped = s.replaceAll("(?is)^```(?:json)?\\s*", "").replaceAll("(?s)\\s*```$", "");
        tries.add(stripped);
        int a = stripped.indexOf('{'), b = stripped.lastIndexOf('}');
        if (a >= 0 && b > a) tries.add(stripped.substring(a, b + 1));
        int aa = stripped.indexOf('['), bb = stripped.lastIndexOf(']');
        if (aa >= 0 && bb > aa) tries.add(stripped.substring(aa, bb + 1));
        if (a >= 0) {
            String t = stripped.substring(a);
            boolean inStr = false, esc = false;
            StringBuilder stack = new StringBuilder();
            for (int i = 0; i < t.length(); i++) {
                char ch = t.charAt(i);
                if (inStr) {
                    if (esc) esc = false;
                    else if (ch == '\\') esc = true;
                    else if (ch == '"') inStr = false;
                } else if (ch == '"') inStr = true;
                else if (ch == '{') stack.append('}');
                else if (ch == '[') stack.append(']');
                else if ((ch == '}' || ch == ']') && stack.length() > 0) stack.setLength(stack.length() - 1);
            }
            if (inStr) t += '"';
            tries.add(t + new StringBuilder(stack).reverse());
        }
        Set<String> unique = new LinkedHashSet<>(tries);
        for (String c : unique) {
            for (String candidate : new String[]{c, c.replaceAll(",\\s*([}\\]])", "$1")}) {
                Object v = tryParse(candidate);
                if (v != null) return v;
            }
        }
        return null;
    }

    private static Object tryParse(String s) {
        String t = s.trim();
        if (t.isEmpty()) return null;
        try {
            if (t.startsWith("[")) return new JSONArray(t);
            if (t.startsWith("{")) return new JSONObject(t);
            Object v = new JSONTokener(t).nextValue();
            return v instanceof JSONObject || v instanceof JSONArray ? v : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static JSONObject objOrEmpty(Object o) {
        if (o instanceof JSONObject) return (JSONObject) o;
        JSONObject empty = new JSONObject();
        try {
            if (o instanceof JSONArray) empty.put("_array", o);
        } catch (JSONException ignored) {
            // Impossible for a fresh object with a valid key.
        }
        return empty;
    }

    public static String stripThinkText(String s) {
        if (s == null) return "";
        return s.replaceAll("(?s)<think>.*?</think>\\s*", "").replaceAll("(?s)<think>.*$", "");
    }

    public static String guessKind(String id) {
        String s = String.valueOf(id == null ? "" : id).toLowerCase(Locale.ROOT);
        if (Pattern.compile("embed|nvclip|rerank|retriever|bge-|e5-").matcher(s).find()) return "embedding";
        if (Pattern.compile("guard|safety|topic-control|gliner|pii|decider|shield").matcher(s).find()) return "safety";
        if (Pattern.compile("riva|tts|asr|whisper|parakeet|canary|speech|voice|audio").matcher(s).find()) return "speech";
        if (s.contains("translate")) return "translate";
        if (Pattern.compile("video|cosmos-predict|cosmos-reason|gen[ -]?video").matcher(s).find()) return "video";
        if (Pattern.compile("cosmos|ising|calibration|segment|ocr|parse|diffusion|stable|flux|sdxl").matcher(s).find()) return "other";
        return "chat";
    }

    public static boolean vlHint(String id) {
        return Pattern.compile("(-vl|vision|vlm|omni|pixtral|llava|neva|vila|paligemma|fuyu|multimodal|gemma-3|llama-4)",
                Pattern.CASE_INSENSITIVE).matcher(String.valueOf(id == null ? "" : id)).find();
    }

    /** Declared (never tested) hint that a model reasons: o-series, R1, QwQ, "reasoning", "thinking". */
    public static boolean reasoningHint(String id) {
        String s = String.valueOf(id == null ? "" : id).toLowerCase(Locale.ROOT);
        return Pattern.compile("(^|[^a-z0-9])(o[0-9](mini|preview|pro)?|r1|qwq)([^a-z0-9]|$)|reasoning|reasoner|thinking|sk-1",
                Pattern.CASE_INSENSITIVE).matcher(s).find();
    }

    public static int estimateTokens(JSONObject b) {
        int len = jsonLen(b.opt("system")) + messagesLen(b.optJSONArray("messages")) + jsonLen(b.opt("tools"));
        return (int) Math.ceil(len / 3.6);
    }

    private static int messagesLen(JSONArray messages) {
        if (messages == null) return 0;
        int total = 0;
        for (int i = 0; i < messages.length(); i++) {
            Object o = messages.opt(i);
            Object copy = shrinkData(o);
            total += String.valueOf(copy).length();
        }
        return total;
    }

    /** Mirrors the JSON.stringify replacer that swaps big base64 data for 3000 chars. */
    private static Object shrinkData(Object o) {
        if (o instanceof JSONObject) {
            try {
                JSONObject src = (JSONObject) o;
                JSONObject out = new JSONObject();
                Iterator<String> it = src.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = src.opt(k);
                    if ("data".equals(k) && v instanceof String && ((String) v).length() > 2000) {
                        StringBuilder sb = new StringBuilder(3000);
                        for (int i = 0; i < 3000; i++) sb.append('x');
                        out.put(k, sb.toString());
                    } else out.put(k, shrinkData(v));
                }
                return out;
            } catch (JSONException e) {
                return o;
            }
        }
        if (o instanceof JSONArray) {
            JSONArray src = (JSONArray) o;
            JSONArray out = new JSONArray();
            for (int i = 0; i < src.length(); i++) out.put(shrinkData(src.opt(i)));
            return out;
        }
        return o;
    }

    private static int jsonLen(Object o) {
        if (o == null || o == JSONObject.NULL) return 4;
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            return j.length() == 0 ? 2 : String.valueOf(j).length();
        }
        if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            if (a.length() == 0) return 2;
            return messagesLen(a);
        }
        return String.valueOf(o).length() + 2;
    }

    private static final Pattern CTX_RE = Pattern.compile(
            "context[_ ]?length|maximum context|too many tokens|prompt is too long|input (?:is )?too long|exceeds? (?:the )?(?:model'?s? )?(?:context|token|max)|reduce the length|max(?:imum)?[_ ]?seq|token limit|context window",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CTX_LIMIT = Pattern.compile(
            "(?:maximum context length is|context length of|context window of|max(?:imum)?(?: model)? (?:length|tokens?) (?:is|of)|limit of|up to)\\s*(\\d{3,7})",
            Pattern.CASE_INSENSITIVE);

    public static boolean isContextOverflow(String txt) {
        return txt != null && CTX_RE.matcher(txt).find();
    }

    /** @return learned context limit, or 0 when the error is an overflow with no usable number. */
    public static int contextLimit(String txt) {
        if (txt == null) return 0;
        Matcher m = CTX_LIMIT.matcher(txt);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    public static String contextError(int est, int limit) {
        return "prompt is too long: " + est + " tokens > " + (limit > 0 ? String.valueOf(limit) : "?") + " maximum";
    }

    public static String csvCell(Object v) {
        String s = v == null || v == JSONObject.NULL ? "" : String.valueOf(v);
        if (s.indexOf('"') >= 0 || s.indexOf(',') >= 0 || s.indexOf('\n') >= 0) {
            return '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }

    private static final Pattern[] SECRET_PATTERNS = new Pattern[]{
            Pattern.compile("(?i)(authorization|x-api-key|api[_-]?key|access[_-]?key|token)\\s*[:=]\\s*[\"']?[A-Za-z0-9._~+/-]{8,}"),
            Pattern.compile("(?i)bearer\\s+[A-Za-z0-9._~+/-]{8,}"),
            Pattern.compile("sk-[A-Za-z0-9_-]{8,}"),
            Pattern.compile("nvapi-[A-Za-z0-9_-]{8,}"),
    };

    public static String redact(String s) {
        if (s == null) return "";
        String out = s;
        out = SECRET_PATTERNS[0].matcher(out).replaceAll("$1=***");
        out = SECRET_PATTERNS[1].matcher(out).replaceAll("Bearer ***");
        out = SECRET_PATTERNS[2].matcher(out).replaceAll("sk-***");
        out = SECRET_PATTERNS[3].matcher(out).replaceAll("nvapi-***");
        return out;
    }

    public static String maskKey(String key) {
        if (key == null || key.isEmpty()) return "";
        if (key.length() > 10) return key.substring(0, 6) + "\u2026" + key.substring(key.length() - 4);
        return "\u2022\u2022\u2022\u2022";
    }

    public static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        return "127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h);
    }

    public static String utf8(byte[] b) {
        try {
            return new String(b, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return new String(b);
        }
    }

    public static byte[] utf8(String s) {
        try {
            return s.getBytes("UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s.getBytes();
        }
    }

    public static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (Exception ignored) {}
    }

    public static String pathWithSlash(String p) {
        if (p == null) return "";
        String s = p.trim();
        if (s.isEmpty()) return "";
        return s.startsWith("/") ? s : "/" + s;
    }

    /** Classifies an upstream failure for routing policy and the request log. */
    public static String errorKind(int status, String text) {        String t = text == null ? "" : text.toLowerCase(Locale.ROOT);
        if (status == 0) return t.contains("timeout") ? "timeout" : "connection";
        if (status == 401 || status == 403) return "auth";
        if (status == 402) return "budget";
        if (status == 404) return "not_found";
        if (status == 408 || status == 504) return "timeout";
        if (status == 429) return "rate_limit";
        if (status == 400 || status == 413 || status == 422) {
            if (isContextOverflow(text)) return "context";
            if (t.contains("tool") || t.contains("image") || t.contains("unsupported")) return "unsupported";
            return "invalid_request";
        }
        if (status >= 500) return "server";
        return "error";
    }

    /**
     * Health of one model, derived only from recorded evidence:
     * auth failure &gt; stopped (cooldown) &gt; tested ok (slow if &gt; 20s) &gt; unknown.
     */
    public static String modelHealth(JSONObject m, long now) {
        if (m == null) return "unknown";
        JSONObject cool = m.optJSONObject("cool");
        String coolErr = cool == null ? "" : cool.optString("err", "");
        if (coolErr.contains("401") || coolErr.contains("403")) return "auth";
        if (cool != null && cool.optLong("until", 0) > now) return "stopped";
        JSONObject test = m.optJSONObject("test");
        JSONObject chat = test == null ? null : test.optJSONObject("chat");
        if (chat != null && chat.has("ok")) {
            if (!chat.optBoolean("ok")) return "failed";
            return chat.optLong("ms", 0) > 20000 ? "slow" : "ok";
        }
        return "unknown";
    }
}

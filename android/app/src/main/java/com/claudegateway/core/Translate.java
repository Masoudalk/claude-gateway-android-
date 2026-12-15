package com.claudegateway.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Iterator;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Anthropic &lt;-&gt; OpenAI translation, tool emulation, SSE framing. */
public final class Translate {
    private Translate() {}

    public static final String[] STOP_KEYS = {"stop", "length", "tool_calls", "function_call", "content_filter"};
    public static final String[] STOP_VALUES = {"end_turn", "max_tokens", "tool_use", "tool_use", "end_turn"};

    public static String stopReason(String finish) {
        if (finish == null) return "end_turn";
        for (int i = 0; i < STOP_KEYS.length; i++) if (STOP_KEYS[i].equals(finish)) return STOP_VALUES[i];
        return "end_turn";
    }

    public static String injectSystem(Config cfg, Object orig) throws JSONException {
        JSONObject p = cfg.prompt();
        JSONArray items = p.optJSONArray("items");
        String active = p.optString("active", "");
        String text = "";
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it != null && active.equals(it.optString("id"))) {
                    text = it.optString("text", "");
                    break;
                }
            }
        }
        if (!p.optBoolean("enabled", false) || text.trim().isEmpty()) return stringify(orig);
        String o = stringify(orig);
        String mode = p.optString("mode", "append");
        if ("replace".equals(mode)) return text.trim();
        if ("prepend".equals(mode)) return text.trim() + (o.isEmpty() ? "" : "\n\n" + o);
        return (o.isEmpty() ? "" : o + "\n\n") + text.trim();
    }

    public static String stringify(Object o) {
        if (o == null || o == JSONObject.NULL) return "";
        if (o instanceof String) return (String) o;
        return Util.blocksText(o);
    }

    public static String toolModeFor(Config cfg, JSONObject m, JSONObject b) throws JSONException {
        JSONArray tools = b.optJSONArray("tools");
        if (tools == null || tools.length() == 0) return "none";
        String mode = m.optString("toolMode", "auto");
        if (!"auto".equals(mode)) return mode;
        JSONObject test = m.optJSONObject("test");
        JSONObject t = test == null ? null : test.optJSONObject("tools");
        if (t != null && t.optInt("status", 0) >= 400) {
            return cfg.settings().optBoolean("emulateTools", true) ? "emulate" : "off";
        }
        return "native";
    }

    public static String emuSystem(JSONArray tools) {
        StringBuilder sb = new StringBuilder();
        sb.append("You can call tools. To call a tool write exactly:\n");
        sb.append("<tool_call>{\"name\":\"TOOL_NAME\",\"arguments\":{...}}</tool_call>\n");
        sb.append("You may write a short sentence before it and may call several tools one after another. ");
        sb.append("Arguments must be valid JSON that matches the schema. ");
        sb.append("After the tool call(s) STOP and wait: the results come back in the next message inside <tool_result> tags. Only use the tools listed below.\n\nAvailable tools:\n");
        if (tools != null) for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t == null) continue;
            String desc = t.optString("description", "").replaceAll("\\s+", " ");
            if (desc.length() > 500) desc = desc.substring(0, 500);
            sb.append("- ").append(t.optString("name")).append(": ").append(desc).append('\n');
            sb.append("  schema: ").append(Util.cleanSchema(t.opt("input_schema")).toString()).append('\n');
        }
        return sb.toString();
    }

    private static final Pattern TOOL_CALL_RE = Pattern.compile("<tool_call>([\\s\\S]*?)(?:</tool_call>|$)");

    public static JSONObject extractEmulated(String text, JSONArray tools) throws JSONException {
        java.util.Set<String> names = new java.util.HashSet<>();
        if (tools != null) for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t != null) names.add(t.optString("name"));
        }
        JSONArray calls = new JSONArray();
        Matcher m = TOOL_CALL_RE.matcher(text == null ? "" : text);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (m.find()) {
            out.append(text, last, m.start());
            last = m.end();
            Object parsed = Util.repairJson(m.group(1));
            boolean handled = false;
            if (parsed instanceof JSONObject) {
                JSONObject j = (JSONObject) parsed;
                Object nameObj = j.opt("name");
                if (nameObj == null) nameObj = j.opt("tool");
                if (nameObj == null) nameObj = j.opt("function");
                if (nameObj instanceof JSONObject) nameObj = ((JSONObject) nameObj).opt("name");
                Object args = j.opt("arguments");
                if (args == null) args = j.opt("input");
                if (args == null) args = j.opt("parameters");
                if (args == null) args = j.opt("args");
                if (args instanceof String) {
                    Object r = Util.repairJson((String) args);
                    args = r == null ? new JSONObject() : r;
                }
                if (args == null) args = new JSONObject();
                String name = String.valueOf(nameObj);
                if (nameObj != null && names.contains(name) && args instanceof JSONObject) {
                    JSONObject call = new JSONObject();
                    call.put("name", name);
                    call.put("input", args);
                    calls.put(call);
                    handled = true;
                }
            }
            if (!handled) out.append(m.group(0));
        }
        out.append(text == null ? "" : text.substring(Math.min(last, text.length())));
        JSONObject r = new JSONObject();
        r.put("text", out.toString().trim());
        r.put("calls", calls);
        return r;
    }

    private static String safeName(JSONObject nm, String name) {
        JSONObject to = nm.optJSONObject("to");
        String mapped = to == null ? null : to.optString(name, null);
        return mapped == null || mapped.isEmpty() ? Util.safeToolName(name) : mapped;
    }

    public static JSONObject toOpenAI(Config cfg, JSONObject b, JSONObject m, boolean raw, boolean stream, String mode)
            throws JSONException {
        JSONObject settings = cfg.settings();
        JSONObject test = m.optJSONObject("test");
        JSONObject vision = test == null ? null : test.optJSONObject("vision");
        boolean noImages = !raw && ((settings.optBoolean("stripImages", true) && vision != null && vision.optInt("status", 0) >= 400)
                || m.optBoolean("noImages", false));
        boolean emu = "emulate".equals(mode);
        boolean off = "off".equals(mode);
        boolean asText = emu || off;
        JSONArray msgs = new JSONArray();
        JSONArray tools = b.optJSONArray("tools");
        JSONObject nm = Util.toolNameMaps(tools);

        String sys = raw ? stringify(b.opt("system")) : injectSystem(cfg, b.opt("system"));
        String s = sys == null ? "" : sys;
        if (emu) s = (s.isEmpty() ? "" : s + "\n\n") + emuSystem(tools);
        if (!s.isEmpty() && !m.optBoolean("noSystem", false)) {
            JSONObject sm = new JSONObject();
            sm.put("role", "system");
            sm.put("content", s);
            msgs.put(sm);
        }

        JSONArray in = b.optJSONArray("messages");
        if (in != null) for (int i = 0; i < in.length(); i++) {
            JSONObject mm = in.optJSONObject(i);
            if (mm == null) continue;
            String role = mm.optString("role", "user");
            Object content = mm.opt("content");
            if (content instanceof String) {
                JSONObject o = new JSONObject();
                o.put("role", role);
                o.put("content", content);
                msgs.put(o);
                continue;
            }
            JSONArray blocks = content instanceof JSONArray ? (JSONArray) content : new JSONArray();
            if ("assistant".equals(role)) {
                String text = Util.blocksText(blocks);
                JSONArray calls = new JSONArray();
                for (int k = 0; k < blocks.length(); k++) {
                    JSONObject x = blocks.optJSONObject(k);
                    if (x == null || !"tool_use".equals(x.optString("type"))) continue;
                    if (asText) {
                        JSONObject tc = new JSONObject();
                        tc.put("name", x.optString("name"));
                        tc.put("arguments", x.optJSONObject("input") != null ? x.getJSONObject("input") : new JSONObject());
                        text += (text.isEmpty() ? "" : "\n") + "<tool_call>" + tc + "</tool_call>";
                    } else {
                        JSONObject fn = new JSONObject();
                        fn.put("name", safeName(nm, x.optString("name")));
                        fn.put("arguments", (x.optJSONObject("input") != null ? x.getJSONObject("input") : new JSONObject()).toString());
                        JSONObject call = new JSONObject();
                        call.put("id", x.optString("id"));
                        call.put("type", "function");
                        call.put("function", fn);
                        calls.put(call);
                    }
                }
                JSONObject o = new JSONObject();
                o.put("role", "assistant");
                o.put("content", text.isEmpty() ? JSONObject.NULL : text);
                if (calls.length() > 0) o.put("tool_calls", calls);
                if (!text.isEmpty() || calls.length() > 0) msgs.put(o);
            } else {
                JSONArray parts = new JSONArray();
                for (int k = 0; k < blocks.length(); k++) {
                    JSONObject x = blocks.optJSONObject(k);
                    if (x == null || !"tool_result".equals(x.optString("type"))) continue;
                    String tr = stringify(x.opt("content"));
                    if (asText) {
                        JSONObject p = new JSONObject();
                        p.put("type", "text");
                        p.put("text", "<tool_result id=\"" + x.optString("tool_use_id") + "\">" + (tr.isEmpty() ? "(no output)" : tr) + "</tool_result>");
                        parts.put(p);
                    } else {
                        JSONObject t = new JSONObject();
                        t.put("role", "tool");
                        t.put("tool_call_id", x.optString("tool_use_id"));
                        t.put("content", tr.isEmpty() ? "(no output)" : tr);
                        msgs.put(t);
                    }
                }
                for (int k = 0; k < blocks.length(); k++) {
                    JSONObject x = blocks.optJSONObject(k);
                    if (x == null) continue;
                    if ("text".equals(x.optString("type"))) {
                        JSONObject p = new JSONObject();
                        p.put("type", "text");
                        p.put("text", x.optString("text", ""));
                        parts.put(p);
                    } else if ("image".equals(x.optString("type"))) {
                        JSONObject src = x.optJSONObject("source");
                        if (src == null || !"base64".equals(src.optString("type"))) continue;
                        if (noImages) {
                            JSONObject p = new JSONObject();
                            p.put("type", "text");
                            p.put("text", "[image omitted: this model does not accept images]");
                            parts.put(p);
                        } else {
                            JSONObject url = new JSONObject();
                            url.put("url", "data:" + src.optString("media_type") + ";base64," + src.optString("data"));
                            JSONObject p = new JSONObject();
                            p.put("type", "image_url");
                            p.put("image_url", url);
                            parts.put(p);
                        }
                    }
                }
                if (parts.length() > 0) {
                    boolean allText = true;
                    for (int k = 0; k < parts.length(); k++) {
                        JSONObject p = parts.optJSONObject(k);
                        if (p == null || !"text".equals(p.optString("type"))) { allText = false; break; }
                    }
                    JSONObject o = new JSONObject();
                    o.put("role", "user");
                    if (allText) {
                        StringBuilder sb = new StringBuilder();
                        for (int k = 0; k < parts.length(); k++) {
                            if (k > 0) sb.append('\n');
                            sb.append(parts.optJSONObject(k).optString("text"));
                        }
                        o.put("content", sb.toString());
                    } else {
                        o.put("content", parts);
                    }
                    msgs.put(o);
                }
            }
        }

        if (!s.isEmpty() && m.optBoolean("noSystem", false)) {
            JSONObject firstUser = null;
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject x = msgs.optJSONObject(i);
                if (x != null && "user".equals(x.optString("role"))) { firstUser = x; break; }
            }
            if (firstUser != null) {
                Object c = firstUser.opt("content");
                if (c instanceof String) firstUser.put("content", s + "\n\n" + c);
                else if (c instanceof JSONArray) ((JSONArray) c).put(0, textPart(s));
                else firstUser.put("content", s);
            } else {
                JSONObject o = new JSONObject();
                o.put("role", "user");
                o.put("content", s);
                msgs.put(o);
            }
        }

        if (m.optBoolean("mergeRoles", false)) {
            JSONArray out = new JSONArray();
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject x = msgs.optJSONObject(i);
                JSONObject last = out.length() > 0 ? out.optJSONObject(out.length() - 1) : null;
                if (last != null && x != null && last.optString("role").equals(x.optString("role"))
                        && ("user".equals(x.optString("role")) || "assistant".equals(x.optString("role")))
                        && last.opt("content") instanceof String && x.opt("content") instanceof String
                        && !last.has("tool_calls") && !x.has("tool_calls")) {
                    last.put("content", last.optString("content") + "\n\n" + x.optString("content"));
                } else out.put(x);
            }
            msgs = out;
        }

        long mt = raw ? b.optLong("max_tokens", 200) : Math.min(b.optLong("max_tokens", 4096), settings.optLong("maxTokensCap", 16384));
        if (!raw && m.optLong("maxOut", 0) > 0) mt = Math.min(mt, m.optLong("maxOut"));
        if (!raw && m.optLong("ctx", 0) > 0) mt = Math.max(256, Math.min(mt, (long) Math.floor(m.optLong("ctx") * 0.97) - Util.estimateTokens(b)));

        JSONObject o = new JSONObject();
        o.put("model", m.optString("id"));
        o.put("messages", msgs);
        o.put("stream", stream);
        o.put("max_tokens", mt);

        Object temp = b.opt("temperature");
        Object tp = b.opt("top_p");
        String st = settings.optString("temperature", "");
        String sp = settings.optString("topP", "");
        if (!raw && !st.isEmpty()) temp = Util.num(st, 0, 2, 0);
        if (!raw && !sp.isEmpty()) tp = Util.num(sp, 0, 1, 0);
        if (temp != null) o.put("temperature", temp);
        if (tp != null) o.put("top_p", tp);
        JSONArray stops = b.optJSONArray("stop_sequences");
        if (stops != null && stops.length() > 0) o.put("stop", stops);

        if ("native".equals(mode) && tools != null && tools.length() > 0) {
            JSONArray outTools = new JSONArray();
            for (int i = 0; i < tools.length(); i++) {
                JSONObject t = tools.optJSONObject(i);
                if (t == null) continue;
                JSONObject fn = new JSONObject();
                fn.put("name", safeName(nm, t.optString("name")));
                fn.put("description", t.optString("description", ""));
                Object schema = Util.cleanSchema(t.opt("input_schema"));
                if (schema == null) schema = new JSONObject().put("type", "object").put("properties", new JSONObject());
                fn.put("parameters", schema);
                JSONObject ot = new JSONObject();
                ot.put("type", "function");
                ot.put("function", fn);
                outTools.put(ot);
            }
            o.put("tools", outTools);
            JSONObject tc = b.optJSONObject("tool_choice");
            if (tc != null) {
                String type = tc.optString("type");
                if ("any".equals(type)) o.put("tool_choice", "required");
                else if ("tool".equals(type)) {
                    JSONObject fn = new JSONObject();
                    fn.put("name", safeName(nm, tc.optString("name")));
                    JSONObject choice = new JSONObject();
                    choice.put("type", "function");
                    choice.put("function", fn);
                    o.put("tool_choice", choice);
                } else if ("none".equals(type)) o.put("tool_choice", "none");
                else o.put("tool_choice", "auto");
            }
        }
        return o;
    }

    private static JSONObject textPart(String text) throws JSONException {
        JSONObject p = new JSONObject();
        p.put("type", "text");
        p.put("text", text);
        return p;
    }

    public static JSONObject buildMessage(Config cfg, JSONObject j, JSONObject body, JSONObject um, boolean emulated,
                                          String reqName, int inEst) throws JSONException {
        JSONArray choices = j.optJSONArray("choices");
        JSONObject ch = choices == null || choices.length() == 0 ? new JSONObject() : choices.optJSONObject(0);
        if (ch == null) ch = new JSONObject();
        JSONObject mg = ch.optJSONObject("message");
        if (mg == null) mg = new JSONObject();
        JSONObject nm = Util.toolNameMaps(body.optJSONArray("tools"));
        JSONObject back = nm.optJSONObject("back");

        String text = mg.opt("content") instanceof String ? mg.optString("content")
                : Util.blocksText(mg.opt("content"));
        if (cfg.settings().optBoolean("stripThink", true)) text = Util.stripThinkText(text);
        Object reasoningObj = mg.opt("reasoning_content");
        if (reasoningObj == null) reasoningObj = mg.opt("reasoning");
        String reasoning = reasoningObj == null ? "" : String.valueOf(reasoningObj);

        JSONArray calls = new JSONArray();
        JSONArray nativeCalls = mg.optJSONArray("tool_calls");
        if (nativeCalls != null) for (int i = 0; i < nativeCalls.length(); i++) {
            JSONObject c = nativeCalls.optJSONObject(i);
            if (c == null) continue;
            JSONObject fn = c.optJSONObject("function");
            String name = fn == null ? "" : fn.optString("name", "");
            String mapped = back == null ? null : back.optString(name, null);
            String finalName = mapped == null || mapped.isEmpty() ? name : mapped;
            JSONObject input = Util.objOrEmpty(Util.repairJson(fn == null ? "" : fn.optString("arguments", "")));
            JSONObject call = new JSONObject();
            call.put("id", c.optString("id", "").isEmpty() ? Util.rid("toolu_") : c.optString("id"));
            call.put("name", finalName);
            call.put("input", input);
            calls.put(call);
        }
        if (emulated) {
            JSONObject ex = extractEmulated(text, body.optJSONArray("tools"));
            text = ex.optString("text", "");
            JSONArray exCalls = ex.optJSONArray("calls");
            if (exCalls != null) for (int i = 0; i < exCalls.length(); i++) {
                JSONObject c = exCalls.optJSONObject(i);
                JSONObject call = new JSONObject();
                call.put("id", Util.rid("toolu_"));
                call.put("name", c.optString("name"));
                call.put("input", c.optJSONObject("input") != null ? c.getJSONObject("input") : new JSONObject());
                calls.put(call);
            }
        }
        if (text.isEmpty() && calls.length() == 0 && !reasoning.isEmpty()) text = reasoning;

        JSONArray content = new JSONArray();
        if (!text.isEmpty()) content.put(textPart(text));
        for (int i = 0; i < calls.length(); i++) {
            JSONObject c = calls.getJSONObject(i);
            JSONObject block = new JSONObject();
            block.put("type", "tool_use");
            block.put("id", c.optString("id"));
            block.put("name", c.optString("name"));
            block.put("input", c.optJSONObject("input"));
            content.put(block);
        }
        if (content.length() == 0) content.put(textPart(""));

        JSONObject usage = j.optJSONObject("usage");
        long it = usage != null && usage.optLong("prompt_tokens", 0) > 0 ? usage.optLong("prompt_tokens") : inEst;
        long ot = usage != null && usage.optLong("completion_tokens", 0) > 0
                ? usage.optLong("completion_tokens")
                : (long) Math.ceil((text.length() + calls.toString().length()) / 4.0);

        JSONObject out = new JSONObject();
        out.put("id", Util.rid("msg_"));
        out.put("type", "message");
        out.put("role", "assistant");
        out.put("model", reqName);
        out.put("content", content);
        out.put("stop_reason", calls.length() > 0 ? "tool_use" : stopReason(ch.optString("finish_reason", null)));
        out.put("stop_sequence", JSONObject.NULL);
        JSONObject u = new JSONObject();
        u.put("input_tokens", it);
        u.put("output_tokens", ot);
        out.put("usage", u);
        return out;
    }

    public static void writeSSE(Sse sse, JSONObject msg) throws IOException, JSONException {
        JSONObject m = new JSONObject(msg.toString());
        m.put("content", new JSONArray());
        m.put("stop_reason", JSONObject.NULL);
        m.remove("safeguard_results");
        JSONObject startUsage = new JSONObject();
        startUsage.put("input_tokens", msg.optJSONObject("usage") != null ? msg.getJSONObject("usage").optLong("input_tokens") : 0);
        startUsage.put("output_tokens", 0);
        m.put("usage", startUsage);
        JSONObject start = new JSONObject();
        start.put("type", "message_start");
        start.put("message", m);
        sse.event("message_start", start);

        JSONArray content = msg.optJSONArray("content");
        if (content != null) for (int i = 0; i < content.length(); i++) {
            JSONObject c = content.optJSONObject(i);
            if (c == null) continue;
            JSONObject cb = new JSONObject();
            cb.put("type", "content_block_start");
            cb.put("index", i);
            if ("text".equals(c.optString("type"))) {
                JSONObject block = new JSONObject();
                block.put("type", "text");
                block.put("text", "");
                cb.put("content_block", block);
                sse.event("content_block_start", cb);
                String text = c.optString("text", "");
                if (!text.isEmpty()) {
                    JSONObject d = new JSONObject();
                    d.put("type", "content_block_delta");
                    d.put("index", i);
                    JSONObject delta = new JSONObject();
                    delta.put("type", "text_delta");
                    delta.put("text", text);
                    d.put("delta", delta);
                    sse.event("content_block_delta", d);
                }
            } else {
                JSONObject block = new JSONObject();
                block.put("type", "tool_use");
                block.put("id", c.optString("id"));
                block.put("name", c.optString("name"));
                block.put("input", new JSONObject());
                cb.put("content_block", block);
                sse.event("content_block_start", cb);
                JSONObject d = new JSONObject();
                d.put("type", "content_block_delta");
                d.put("index", i);
                JSONObject delta = new JSONObject();
                delta.put("type", "input_json_delta");
                delta.put("partial_json", c.optJSONObject("input") != null ? c.getJSONObject("input").toString() : "{}");
                d.put("delta", delta);
                sse.event("content_block_delta", d);
            }
            JSONObject stop = new JSONObject();
            stop.put("type", "content_block_stop");
            stop.put("index", i);
            sse.event("content_block_stop", stop);
        }

        JSONObject md = new JSONObject();
        md.put("type", "message_delta");
        JSONObject delta = new JSONObject();
        delta.put("stop_reason", msg.opt("stop_reason"));
        delta.put("stop_sequence", JSONObject.NULL);
        if (msg.has("safeguard_results")) delta.put("safeguard_results", msg.opt("safeguard_results"));
        md.put("delta", delta);
        JSONObject usage = new JSONObject();
        usage.put("output_tokens", msg.optJSONObject("usage") != null ? msg.getJSONObject("usage").optLong("output_tokens") : 0);
        md.put("usage", usage);
        sse.event("message_delta", md);
        JSONObject stop = new JSONObject();
        stop.put("type", "message_stop");
        sse.event("message_stop", stop);
    }

    /** Filters &lt;think&gt; blocks across arbitrary chunk boundaries. */
    public static final class ThinkFilter {
        private final boolean on;
        private String buf = "";
        private boolean inThink;

        public ThinkFilter(boolean on) {
            this.on = on;
        }

        public String feed(String s) {
            if (!on) return s == null ? "" : s;
            buf += s == null ? "" : s;
            StringBuilder out = new StringBuilder();
            for (;;) {
                if (inThink) {
                    int i = buf.indexOf("</think>");
                    if (i < 0) {
                        buf = buf.length() > 8 ? buf.substring(buf.length() - 8) : buf;
                        return out.toString();
                    }
                    buf = buf.substring(i + 8).replaceFirst("^\\s+", "");
                    inThink = false;
                    continue;
                }
                int i = buf.indexOf("<think>");
                if (i >= 0) {
                    out.append(buf, 0, i);
                    buf = buf.substring(i + 7);
                    inThink = true;
                    continue;
                }
                int keep = 0;
                for (int k = Math.min(6, buf.length()); k > 0; k--) {
                    if ("<think>".startsWith(buf.substring(buf.length() - k))) { keep = k; break; }
                }
                out.append(buf, 0, buf.length() - keep);
                buf = buf.substring(buf.length() - keep);
                return out.toString();
            }
        }

        public String end() {
            String r = inThink ? "" : buf;
            buf = "";
            return r;
        }
    }

    public static boolean containsImage(JSONArray messages) {
        if (messages == null) return false;
        String s = messages.toString().toLowerCase(Locale.ROOT);
        return s.contains("\"type\":\"image\"") || s.contains("\"type\": \"image\"");
    }
}

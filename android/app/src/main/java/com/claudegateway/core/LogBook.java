package com.claudegateway.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Bounded persistent request history plus live request/attempt visibility. */
public final class LogBook {
    private static final int MAX = 200;
    private final List<JSONObject> entries = new ArrayList<>();
    private final Map<String, JSONObject> active = new LinkedHashMap<>();
    private final File file;

    public LogBook() {
        this(null);
    }

    public LogBook(File file) {
        this.file = file;
        load();
    }

    private synchronized void load() {
        if (file == null || !file.isFile()) return;
        try {
            long length = file.length();
            if (length <= 0 || length > 4L * 1024L * 1024L) return;
            byte[] bytes = new byte[(int) length];
            try (FileInputStream in = new FileInputStream(file)) {
                int off = 0, n;
                while (off < bytes.length && (n = in.read(bytes, off, bytes.length - off)) > 0) off += n;
                if (off != bytes.length) return;
            }
            JSONArray a = new JSONArray(new String(bytes, StandardCharsets.UTF_8));
            for (int i = 0; i < a.length() && entries.size() < MAX; i++) {
                JSONObject item = a.optJSONObject(i);
                if (item != null) entries.add(new JSONObject(item.toString()));
            }
        } catch (Exception ignored) {
            // A bad history file must never prevent the gateway from starting.
        }
    }

    private void saveLocked() {
        if (file == null) return;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) return;
            JSONArray a = new JSONArray();
            for (JSONObject item : entries) a.put(item);
            File tmp = new File(file.getAbsolutePath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(a.toString().getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                if (!tmp.renameTo(file)) {
                    Files.copy(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    if (!tmp.delete()) tmp.deleteOnExit();
                }
            }
        } catch (Exception ignored) {
            // Logging is best-effort and must never break model requests.
        }
    }

    public synchronized String begin(String requestedModel, boolean stream) {
        String id = UUID.randomUUID().toString();
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("requestedModel", Util.redact(requestedModel == null ? "" : requestedModel));
            o.put("model", "");
            o.put("provider", "");
            o.put("attempt", 0);
            o.put("totalAttempts", 0);
            o.put("stream", stream);
            o.put("type", stream ? "streaming" : "text");
            o.put("hasTools", false);
            o.put("hasImages", false);
            o.put("errors", 0);
            o.put("fallback", false);
            o.put("fallbackReason", "");
            o.put("resolutionSource", "");
            o.put("resolvedUid", "");
            o.put("upstreamModel", "");
            o.put("tier", "");
            o.put("combo", "");
            o.put("strategy", "");
            o.put("startedAt", System.currentTimeMillis());
            o.put("state", "queued");
            o.put("attempts", new JSONArray());
            active.put(id, o);
        } catch (Exception ignored) {}
        return id;
    }

    /** Records how the requested model name was resolved to the actual target. */
    public synchronized void resolution(String id, Gateway.Resolution res) {
        JSONObject o = id == null ? null : active.get(id);
        if (o == null || res == null) return;
        try {
            o.put("resolutionSource", res.source);
            o.put("resolvedUid", res.resolvedUid);
            o.put("tier", res.tier);
            o.put("combo", res.comboName);
            o.put("strategy", res.strategy);
            if (res.target != null && res.target.model != null) {
                o.put("upstreamModel", res.target.model.optString("id", ""));
            }
        } catch (Exception ignored) {}
    }

    /** Records what kind of request this is, derived from the actual Anthropic body. */
    public synchronized void kind(String id, boolean stream, boolean tools, boolean images) {
        JSONObject o = active.get(id);
        if (o == null) return;
        try {
            String type = tools ? "tools" : images ? "images" : stream ? "streaming" : "text";
            o.put("type", type);
            o.put("hasTools", tools);
            o.put("hasImages", images);
        } catch (Exception ignored) {}
    }

    public synchronized void attempt(String id, JSONObject model, int attempt, int total) {
        JSONObject o = active.get(id);
        if (o == null || model == null) return;
        try {
            String name = model.optString("alias", "");
            if (name.isEmpty()) name = model.optString("id", model.optString("uid", ""));
            o.put("model", Util.redact(name));
            o.put("provider", Util.redact(model.optString("provider", "")));
            o.put("attempt", attempt);
            o.put("totalAttempts", total);
            o.put("state", attempt > 1 ? "fallback" : "connecting");
            JSONArray history = o.optJSONArray("attempts");
            if (history == null) { history = new JSONArray(); o.put("attempts", history); }
            JSONObject step = new JSONObject();
            step.put("n", attempt);
            step.put("model", Util.redact(name));
            step.put("provider", Util.redact(model.optString("provider", "")));
            step.put("at", System.currentTimeMillis());
            step.put("tries", 0);
            history.put(step);
            o.put("updatedAt", System.currentTimeMillis());
        } catch (Exception ignored) {}
    }

    /** Marks the current attempt as failed with a status, a classified kind and a short reason. */
    public synchronized void failAttempt(String id, int status, String kind, String reason) {
        JSONObject o = active.get(id);
        if (o == null) return;
        try {
            JSONArray history = o.optJSONArray("attempts");
            JSONObject step = history == null || history.length() == 0 ? null : history.optJSONObject(history.length() - 1);
            String clean = Util.redact(reason == null ? "" : reason);
            if (clean.length() > 160) clean = clean.substring(0, 160);
            if (step != null) {
                step.put("tries", step.optInt("tries", 0) + 1);
                step.put("status", status);
                step.put("kind", kind == null ? "" : kind);
                step.put("error", clean);
            }
            o.put("errors", o.optInt("errors", 0) + 1);
            o.put("fallback", true);
            o.put("fallbackReason", (kind == null || kind.isEmpty() ? "" : kind + ": ") + clean);
            o.put("updatedAt", System.currentTimeMillis());
        } catch (Exception ignored) {}
    }

    public synchronized void markStreaming(String id) {
        JSONObject o = active.get(id);
        if (o == null) return;
        try {
            o.put("state", "streaming");
            o.put("updatedAt", System.currentTimeMillis());
        } catch (Exception ignored) {}
    }

    public synchronized JSONArray activeJson() {
        JSONArray out = new JSONArray();
        long now = System.currentTimeMillis();
        for (JSONObject item : active.values()) {
            try {
                JSONObject c = new JSONObject(item.toString());
                c.put("elapsedMs", Math.max(0, now - c.optLong("startedAt", now)));
                out.put(c);
            } catch (Exception ignored) {}
        }
        return out;
    }

    public synchronized boolean isActive(String id) {
        return id != null && active.containsKey(id);
    }

    public synchronized void finish(String id) {
        if (id != null) active.remove(id);
    }

    public synchronized void complete(String id, int status, long ms, String note,
                                      int inTok, int outTok, double cost) {
        JSONObject op = id == null ? null : active.remove(id);
        try {
            JSONObject o = new JSONObject();
            o.put("t", new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date()));
            o.put("requestedModel", op == null ? "" : op.optString("requestedModel", ""));
            o.put("model", op == null ? "" : op.optString("model", ""));
            o.put("provider", op == null ? "" : op.optString("provider", ""));
            o.put("attempt", op == null ? 0 : op.optInt("attempt", 0));
            o.put("totalAttempts", op == null ? 0 : op.optInt("totalAttempts", 0));
            o.put("attempts", op == null ? new JSONArray() : new JSONArray(op.optJSONArray("attempts") == null ? "[]" : op.optJSONArray("attempts").toString()));
            o.put("stream", op != null && op.optBoolean("stream"));
            o.put("type", op == null ? "text" : op.optString("type", "text"));
            o.put("hasTools", op != null && op.optBoolean("hasTools"));
            o.put("hasImages", op != null && op.optBoolean("hasImages"));
            o.put("errors", op == null ? 0 : op.optInt("errors", 0));
            o.put("fallback", op != null && op.optBoolean("fallback"));
            o.put("fallbackReason", op == null ? "" : op.optString("fallbackReason", ""));
            o.put("resolutionSource", op == null ? "" : op.optString("resolutionSource", ""));
            o.put("resolvedUid", op == null ? "" : op.optString("resolvedUid", ""));
            o.put("upstreamModel", op == null ? "" : op.optString("upstreamModel", ""));
            o.put("tier", op == null ? "" : op.optString("tier", ""));
            o.put("combo", op == null ? "" : op.optString("combo", ""));
            o.put("strategy", op == null ? "" : op.optString("strategy", ""));
            o.put("state", status >= 400 ? "failed" : "completed");
            o.put("status", status);
            o.put("ms", ms);
            String clean = Util.redact(note == null ? "" : note);
            if (clean.length() > 200) clean = clean.substring(0, 200);
            o.put("note", clean);
            if (inTok > 0) o.put("inTok", inTok);
            if (outTok > 0) o.put("outTok", outTok);
            if (cost > 0) o.put("cost", cost);
            entries.add(0, o);
            while (entries.size() > MAX) entries.remove(entries.size() - 1);
            saveLocked();
        } catch (Exception ignored) {
            // Logging must never break a request.
        }
    }

    public synchronized void add(String model, int status, long ms, String note) {
        add(model, status, ms, note, 0, 0, 0);
    }

    public synchronized void add(String model, int status, long ms, String note,
                                 int inTok, int outTok, double cost) {
        try {
            JSONObject o = new JSONObject();
            o.put("t", new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date()));
            o.put("model", model == null ? "" : Util.redact(model));
            o.put("requestedModel", "");
            o.put("status", status);
            o.put("ms", ms);
            String clean = Util.redact(note == null ? "" : note);
            if (clean.length() > 200) clean = clean.substring(0, 200);
            o.put("note", clean);
            if (inTok > 0) o.put("inTok", inTok);
            if (outTok > 0) o.put("outTok", outTok);
            if (cost > 0) o.put("cost", cost);
            entries.add(0, o);
            while (entries.size() > MAX) entries.remove(entries.size() - 1);
            saveLocked();
        } catch (Exception ignored) {
            // Logging must never break a request.
        }
    }

    public synchronized JSONArray toJson() {
        JSONArray a = new JSONArray();
        for (JSONObject o : entries) {
            try { a.put(new JSONObject(o.toString())); }
            catch (Exception ignored) { /* Skip an entry that cannot be serialized. */ }
        }
        return a;
    }

    public synchronized List<JSONObject> snapshot() {
        return new ArrayList<>(entries);
    }

    public synchronized void clear() {
        entries.clear();
        saveLocked();
    }
}

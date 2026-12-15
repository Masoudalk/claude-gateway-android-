package com.claudegateway.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Upstream HTTP transport with per-provider concurrency and requests-per-minute limits. */
public final class Upstream {
    public static final class Abort {
        private final AtomicBoolean aborted = new AtomicBoolean(false);
        private volatile HttpURLConnection conn;

        public void abort() {
            aborted.set(true);
            HttpURLConnection c = conn;
            if (c != null) {
                try { c.disconnect(); } catch (Exception ignored) {}
            }
        }

        public boolean isAborted() {
            return aborted.get();
        }

        void attach(HttpURLConnection c) {
            conn = c;
            if (aborted.get()) {
                try { c.disconnect(); } catch (Exception ignored) {}
            }
        }

        void detach() {
            conn = null;
        }
    }

    public static final class Call {
        public final HttpURLConnection conn;
        public final int status;
        public final InputStream in;
        public final boolean emulated;
        private final Runnable release;
        private boolean released;

        Call(HttpURLConnection conn, int status, InputStream in, boolean emulated, Runnable release) {
            this.conn = conn;
            this.status = status;
            this.in = in;
            this.emulated = emulated;
            this.release = release;
        }

        public boolean ok() {
            return status >= 200 && status < 300;
        }

        public String header(String name) {
            return conn.getHeaderField(name);
        }

        public synchronized void release() {
            if (released) return;
            released = true;
            try { if (in != null) in.close(); } catch (IOException ignored) {}
            try { conn.disconnect(); } catch (Exception ignored) {}
            release.run();
        }

        public JSONObject readJson() throws Exception {
            return new JSONObject(readText(16 * 1024 * 1024));
        }

        public String readText(int max) throws IOException {
            if (in == null) return "";
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                int take = Math.min(n, max - out.size());
                if (take > 0) out.write(buf, 0, take);
                if (out.size() >= max) break;
            }
            return Util.utf8(out.toByteArray());
        }
    }

    private final Config cfg;
    private final Map<String, Semaphore> semaphores = new ConcurrentHashMap<>();
    private final Map<String, ArrayDeque<Long>> stamps = new HashMap<>();

    public Upstream(Config cfg) {
        this.cfg = cfg;
    }

    public static String baseUrl(JSONObject p) {
        String b = Util.trimU(p.optString("baseUrl", ""));
        if ("anthropic".equals(p.optString("type")) && b.endsWith("/v1")) b = b.substring(0, b.length() - 3);
        return b;
    }

    public static String messagesUrl(JSONObject p) {
        String path = p.optString("messagesPath", "");
        if (path.startsWith("http://") || path.startsWith("https://")) return path;
        if (path.isEmpty()) path = "/v1/messages";
        return baseUrl(p) + path;
    }

    public static String chatUrl(JSONObject p) {
        String path = p.optString("chatPath", "");
        if (path.startsWith("http://") || path.startsWith("https://")) return path;
        if (path.isEmpty()) path = "/chat/completions";
        return Util.trimU(p.optString("baseUrl", "")) + path;
    }

    public static String modelsUrl(JSONObject p) {
        String path = p.optString("modelsPath", "");
        if (path.startsWith("http://") || path.startsWith("https://")) return path;
        if ("anthropic".equals(p.optString("type"))) {
            if (path.isEmpty()) path = "/v1/models";
            return baseUrl(p) + path;
        }
        if (path.isEmpty()) path = "/models";
        return Util.trimU(p.optString("baseUrl", "")) + path;
    }

    public static JSONObject headers(Config cfg, JSONObject p) throws JSONException {
        JSONObject h = new JSONObject();
        h.put("content-type", "application/json");
        h.put("accept", "application/json");
        h.put("user-agent", "ClaudeGateway/" + Util.VERSION);
        String key = cfg.apiKey(p);
        String auth = p.optString("auth", "bearer");
        if (!key.isEmpty() && !"none".equals(auth)) {
            if ("anthropic".equals(p.optString("type"))) {
                h.put("x-api-key", key);
                h.put("authorization", "Bearer " + key);
            } else if ("x-api-key".equals(auth)) h.put("x-api-key", key);
            else h.put("authorization", "Bearer " + key);
        }
        if ("anthropic".equals(p.optString("type"))) h.put("anthropic-version", "2023-06-01");
        JSONObject custom = p.optJSONObject("headers");
        if (custom != null) {
            Iterator<String> it = custom.keys();
            while (it.hasNext()) {
                String k = it.next();
                String lk = k.toLowerCase();
                if ("host".equals(lk) || "content-length".equals(lk) || "connection".equals(lk)) continue;
                h.put(k, custom.optString(k));
            }
        }
        return h;
    }

    public static void validateUrl(String url, JSONObject p) throws IOException {
        URI u;
        try {
            u = new URI(url);
        } catch (Exception e) {
            throw new IOException("رابط المزود غير صالح: " + url);
        }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
        if (!"http".equals(scheme) && !"https".equals(scheme)) throw new IOException("رابط المزود يجب أن يكون http أو https");
        if ("http".equals(scheme) && !Util.isLoopbackHost(u.getHost()) && !p.optBoolean("allowInsecure", false)) {
            throw new IOException("المزود الخارجي يتطلب HTTPS (أو فعّل السماح بـ HTTP غير آمن لشبكة محلية)");
        }
    }

    /** Acquires concurrency then applies RPM pacing. Caller must release before returning. */
    public Runnable acquire(JSONObject p) throws InterruptedException {
        String id = p.optString("id", "");
        int conc = Math.max(1, p.optInt("concurrency", 4));
        Semaphore sem = semaphores.get(id);
        if (sem == null) {
            semaphores.putIfAbsent(id, new Semaphore(conc));
            sem = semaphores.get(id);
        }
        if (!sem.tryAcquire(120, TimeUnit.SECONDS)) throw new InterruptedException("provider concurrency timeout");
        final Semaphore slot = sem;
        int rpm = Math.max(0, p.optInt("rpm", 0));
        if (rpm > 0) {
            try {
                synchronized (stamps) {
                    ArrayDeque<Long> q = stamps.get(id);
                    if (q == null) {
                        q = new ArrayDeque<>();
                        stamps.put(id, q);
                    }
                    for (;;) {
                        long now = System.currentTimeMillis();
                        while (!q.isEmpty() && now - q.peekFirst() >= 60000) q.pollFirst();
                        if (q.size() < rpm) {
                            q.addLast(now);
                            break;
                        }
                        long wait = q.peekFirst() + 60000 - now + 20;
                        stamps.wait(Math.max(20, Math.min(wait, 60000)));
                    }
                }
            } catch (InterruptedException e) {
                slot.release();
                throw e;
            }
        }
        final AtomicBoolean done = new AtomicBoolean(false);
        return new Runnable() {
            @Override
            public void run() {
                if (done.compareAndSet(false, true)) slot.release();
            }
        };
    }

    public Call callOnce(JSONObject m, JSONObject b, boolean stream, Abort abort, JSONObject opts) throws Exception {
        if (opts == null) opts = new JSONObject();
        boolean raw = opts.optBoolean("raw", false);
        int timeoutMs = opts.optInt("timeout", cfg.settings().optInt("timeoutSec", 180) * 1000);
        JSONObject p = cfg.provider(m.optString("provider"));
        if (p == null) throw new IOException("المزود غير موجود: " + m.optString("provider"));
        Runnable release = acquire(p);
        HttpURLConnection conn = null;
        try {
            String url;
            JSONObject body;
            boolean emulated = false;
            if ("anthropic".equals(p.optString("type"))) {
                url = messagesUrl(p);
                body = new JSONObject(b.toString());
                body.put("model", m.optString("id"));
                body.put("stream", stream);
                body.remove("safeguards");
                if (!raw) {
                    String s = Translate.injectSystem(cfg, b.opt("system"));
                    if (!s.isEmpty()) body.put("system", s);
                    else body.remove("system");
                    body.put("max_tokens", Math.min(b.optLong("max_tokens", 4096), cfg.settings().optLong("maxTokensCap", 16384)));
                }
            } else {
                url = chatUrl(p);
                String mode = raw ? (b.optJSONArray("tools") != null && b.getJSONArray("tools").length() > 0 ? "native" : "none")
                        : Translate.toolModeFor(cfg, m, b);
                emulated = "emulate".equals(mode);
                body = Translate.toOpenAI(cfg, b, m, raw, !emulated && stream, mode);
            }
            validateUrl(url, p);
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(Math.min(timeoutMs, 60000));
            conn.setReadTimeout(timeoutMs);
            conn.setDoInput(true);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            JSONObject headers = headers(cfg, p);
            headers.put("accept", stream ? "text/event-stream" : "application/json");
            headers.put("accept-encoding", "identity");
            Iterator<String> it = headers.keys();
            while (it.hasNext()) {
                String k = it.next();
                conn.setRequestProperty(k, headers.optString(k));
            }
            if (abort != null) abort.attach(conn);
            byte[] payload = Util.utf8(body.toString());
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
                out.flush();
            }
            int status = conn.getResponseCode();
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (stream && status >= 200 && status < 300) {
                conn.setReadTimeout(Math.max(10000, cfg.settings().optInt("streamIdleSec", 120) * 1000));
            }
            return new Call(conn, status, in, emulated, release);
        } catch (Exception e) {
            if (conn != null) {
                if (abort != null) abort.detach();
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
            release.run();
            throw e;
        }
    }

    public Object getAny(String url, JSONObject headers, int timeoutMs, JSONObject p) throws Exception {
        String text = getText(url, headers, timeoutMs, p);
        String t = text.trim();
        if (t.startsWith("[")) return new JSONArray(t);
        return new JSONObject(t);
    }

    public String getText(String url, JSONObject headers, int timeoutMs, JSONObject p) throws Exception {
        validateUrl(url, p);
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(Math.min(timeoutMs, 60000));
        conn.setReadTimeout(timeoutMs);
        conn.setUseCaches(false);
        conn.setInstanceFollowRedirects(false);
        Iterator<String> it = headers.keys();
        while (it.hasNext()) {
            String k = it.next();
            conn.setRequestProperty(k, headers.optString(k));
        }
        int status = conn.getResponseCode();
        InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String text = "";
        if (in != null) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > 8 * 1024 * 1024) break;
            }
            in.close();
            text = Util.utf8(out.toByteArray());
        }
        conn.disconnect();
        if (status < 200 || status >= 300) throw new IOException("HTTP " + status + ": " + Util.redact(text).substring(0, Math.min(200, text.length())));
        return text;
    }
}

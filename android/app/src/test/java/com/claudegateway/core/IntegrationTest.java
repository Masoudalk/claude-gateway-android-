package com.claudegateway.core;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** End-to-end: real loopback HTTP server, mocked upstream, no real keys. */
public class IntegrationTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private ServerSocket upstreamSocket;
    private Thread upstreamThread;
    private volatile boolean upstreamStopped;
    private GatewayApp app;
    private Config cfg;
    private int gwPort;
    private final AtomicReference<String> lastUpstreamBody = new AtomicReference<>("");
    private final AtomicReference<String> lastUpstreamPath = new AtomicReference<>("");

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
        startMockUpstream();

        cfg = new Config(new File(tmp.getRoot(), "config.json"), new FakeVault());
        cfg.load();

        JSONObject p = new JSONObject();
        p.put("name", "Mock");
        p.put("type", "openai");
        p.put("baseUrl", "http://127.0.0.1:" + upstreamSocket.getLocalPort() + "/v1");
        p.put("apiKey", "sk-mock-test-key");
        JSONObject prov = cfg.upsertProvider(p);
        String pid = prov.optString("id");

        JSONObject m = cfg.addManualModel(pid, "mock-1", "");
        String uid = m.optString("uid");
        cfg.updateModel(uid, new JSONObject().put("enabled", true));
        cfg.applySettings(new JSONObject().put("defaultModel", uid));
        cfg.applySettings(new JSONObject().put("port", freePort()));

        app = new GatewayApp(cfg, new LogBook(), new Admin.Dashboard() {
            @Override
            public String html(String token) {
                return "<!doctype html><title>Claude Gateway</title><script>var TOKEN=\""
                        + token + "\";</script>";
            }
        });
        gwPort = app.start();
    }

    private void startMockUpstream() throws Exception {
        upstreamSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        upstreamThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!upstreamStopped) {
                    try {
                        handleOne(upstreamSocket.accept());
                    } catch (Exception e) {
                        if (upstreamStopped) return;
                        return;
                    }
                }
            }
        }, "mock-upstream");
        upstreamThread.setDaemon(true);
        upstreamThread.start();
    }

    private void handleOne(Socket s) throws Exception {
        try {
            s.setSoTimeout(10000);
            InputStream in = s.getInputStream();
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) >= 0) {
                head.write(b);
                byte[] h = head.toByteArray();
                int n = h.length;
                if (n >= 4 && h[n - 4] == '\r' && h[n - 3] == '\n' && h[n - 2] == '\r' && h[n - 1] == '\n') break;
            }
            String headers = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
            String firstLine = headers.split("\r\n")[0];
            lastUpstreamPath.set(firstLine.split(" ")[1]);
            int len = 0;
            for (String line : headers.split("\r\n")) {
                int c = line.indexOf(':');
                if (c > 0 && "content-length".equalsIgnoreCase(line.substring(0, c).trim())) {
                    len = Integer.parseInt(line.substring(c + 1).trim());
                }
            }
            ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream();
            for (int i = 0; i < len; i++) {
                int x = in.read();
                if (x < 0) break;
                bodyBuf.write(x);
            }
            String body = new String(bodyBuf.toByteArray(), StandardCharsets.UTF_8);
            lastUpstreamBody.set(body);

            String type;
            String text;
            if (body.contains("\"stream\":true")) {
                type = "text/event-stream";
                text = "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"choices\":"
                        + "[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"po\"}}]}\n\n"
                        + "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"choices\":"
                        + "[{\"index\":0,\"delta\":{\"content\":\"ng\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":3}}\n\n"
                        + "data: [DONE]\n\n";
            } else {
                type = "application/json";
                text = "{\"id\":\"c1\",\"object\":\"chat.completion\",\"model\":\"mock-1\","
                        + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"pong\"},"
                        + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":3}}";
            }
            byte[] out = text.getBytes(StandardCharsets.UTF_8);
            String reply = "HTTP/1.1 200 OK\r\ncontent-type: " + type
                    + "\r\ncontent-length: " + out.length + "\r\nconnection: close\r\n\r\n";
            OutputStream os = s.getOutputStream();
            os.write(reply.getBytes(StandardCharsets.ISO_8859_1));
            os.write(out);
            os.flush();
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    @After
    public void tearDown() {
        if (app != null) app.shutdown();
        upstreamStopped = true;
        if (upstreamSocket != null) {
            try { upstreamSocket.close(); } catch (Exception ignored) {}
        }
    }

    private static int freePort() throws Exception {
        ServerSocket s = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
        try {
            return s.getLocalPort();
        } finally {
            s.close();
        }
    }

    private static final class Resp {
        int status;
        String body;
        String type;
    }

    private Resp call(String method, String path, String body, String... headers) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + gwPort + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(5000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(false);
        for (int i = 0; i + 1 < headers.length; i += 2) c.setRequestProperty(headers[i], headers[i + 1]);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("content-type", "application/json");
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(out.length);
            OutputStream os = c.getOutputStream();
            os.write(out);
            os.close();
        }
        Resp r = new Resp();
        r.status = c.getResponseCode();
        r.type = c.getContentType();
        InputStream in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        if (in != null) {
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            in.close();
        }
        r.body = new String(buf.toByteArray(), StandardCharsets.UTF_8);
        c.disconnect();
        return r;
    }

    private String messageBody(boolean stream) {
        return "{\"model\":\"claude-sonnet-4\",\"max_tokens\":64,\"stream\":" + stream
                + ",\"messages\":[{\"role\":\"user\",\"content\":\"ping\"}]}";
    }

    @Test
    public void translatesRequestAndResponseOverRealSockets() throws Exception {
        Resp r = call("POST", "/v1/messages", messageBody(false));
        assertEquals(200, r.status);

        JSONObject up = new JSONObject(lastUpstreamBody.get());
        assertEquals("mock-1", up.optString("model"));
        assertTrue(up.has("messages"));
        assertFalse(up.has("system"));

        JSONObject out = new JSONObject(r.body);
        assertEquals("message", out.optString("type"));
        assertEquals("assistant", out.optString("role"));
        assertEquals("pong", out.getJSONArray("content").getJSONObject(0).optString("text"));
        assertEquals("end_turn", out.optString("stop_reason"));
        assertEquals(7, out.getJSONObject("usage").optLong("input_tokens"));
        assertEquals(3, out.getJSONObject("usage").optLong("output_tokens"));

        Resp logResponse = call("GET", "/api/log", null, "x-admin-token", cfg.adminToken());
        assertEquals(200, logResponse.status);
        JSONObject logJson = new JSONObject(logResponse.body);
        JSONObject row = logJson.getJSONArray("log").getJSONObject(0);
        assertEquals("claude-sonnet-4", row.optString("requestedModel"));
        assertEquals("mock-1", row.optString("model"));
        assertEquals(1, row.getJSONArray("attempts").length());
        assertEquals("mock-1", row.getJSONArray("attempts").getJSONObject(0).optString("model"));
    }

    @Test
    public void streamsAnthropicEvents() throws Exception {
        Resp r = call("POST", "/v1/messages", messageBody(true), "accept", "text/event-stream");
        assertEquals(200, r.status);
        assertNotNull(r.type);
        assertTrue(r.type.contains("text/event-stream"));
        assertTrue(r.body.contains("event: message_start"));
        assertTrue(r.body.contains("event: content_block_delta"));
        assertTrue(r.body.contains("po"));
        assertTrue(r.body.contains("ng"));
        assertTrue(r.body.contains("event: message_stop"));
        assertTrue(lastUpstreamBody.get().contains("\"stream\":true"));
    }

    @Test
    public void modelsAndTokenCountAreServed() throws Exception {
        Resp models = call("GET", "/v1/models", null);
        assertEquals(200, models.status);
        assertTrue(models.body.contains("mock-1"));

        Resp tokens = call("POST", "/v1/messages/count_tokens", messageBody(false));
        assertEquals(200, tokens.status);
        assertTrue(new JSONObject(tokens.body).optLong("input_tokens") > 0);
    }

    @Test
    public void accessKeyIsEnforcedWhenSet() throws Exception {
        cfg.setAccessKey("test-key-123");
        Resp none = call("POST", "/v1/messages", messageBody(false));
        assertEquals(401, none.status);
        Resp wrong = call("POST", "/v1/messages", messageBody(false), "x-api-key", "nope");
        assertEquals(401, wrong.status);
        Resp ok = call("POST", "/v1/messages", messageBody(false), "x-api-key", "test-key-123");
        assertEquals(200, ok.status);
        Resp bearer = call("POST", "/v1/messages", messageBody(false), "authorization", "Bearer test-key-123");
        assertEquals(200, bearer.status);
    }

    @Test
    public void adminNeedsTokenAndStateHasNoSecrets() throws Exception {
        Resp noToken = call("GET", "/api/state", null);
        assertEquals(403, noToken.status);
        Resp bad = call("GET", "/api/state", null, "x-admin-token", "wrong");
        assertEquals(403, bad.status);

        Resp ok = call("GET", "/api/state", null, "x-admin-token", cfg.adminToken());
        assertEquals(200, ok.status);
        JSONObject st = new JSONObject(ok.body);
        assertTrue(st.optBoolean("running"));
        assertEquals(gwPort, st.optInt("port"));
        assertFalse(ok.body.contains("sk-mock-test-key"));
        assertFalse(ok.body.contains("apiKeyEnc"));
        assertFalse(ok.body.contains("adminToken"));
        assertTrue(st.getJSONArray("providers").getJSONObject(0).optBoolean("hasKey"));
    }

    @Test
    public void dashboardInjectsTokenAndHidesPlaceholder() throws Exception {
        Resp r = call("GET", "/", null);
        assertEquals(200, r.status);
        assertTrue(r.body.contains("Claude Gateway"));
        assertTrue(r.body.contains(cfg.adminToken()));
        assertFalse(r.body.contains("__GW_TOKEN__"));
    }

    @Test
    public void adminAddsAndUpdatesModels() throws Exception {
        String pid = cfg.providers().getJSONObject(0).optString("id");
        JSONObject body = new JSONObject().put("provider", pid).put("id", "added-model").put("alias", "Added");
        Resp r = call("POST", "/api/model/add", body.toString(), "x-admin-token", cfg.adminToken());
        assertEquals(200, r.status);
        JSONObject st = new JSONObject(r.body);
        JSONObject found = null;
        for (int i = 0; i < st.getJSONArray("models").length(); i++) {
            JSONObject m = st.getJSONArray("models").getJSONObject(i);
            if ("added-model".equals(m.optString("id"))) found = m;
        }
        assertNotNull(found);
        assertEquals("Added", found.optString("alias"));

        JSONObject patch = new JSONObject().put("uid", found.optString("uid"))
                .put("patch", new JSONObject().put("enabled", true));
        Resp upd = call("POST", "/api/model/update", patch.toString(), "x-admin-token", cfg.adminToken());
        assertEquals(200, upd.status);
        assertTrue(new JSONObject(upd.body).getJSONObject("model").optBoolean("enabled"));
    }

    @Test
    public void unknownPathAndBadJsonFailCleanly() throws Exception {
        Resp r = call("GET", "/nope", null);
        assertEquals(404, r.status);
        assertTrue(new JSONObject(r.body).has("error"));

        Resp bad = call("POST", "/api/settings", "{", "x-admin-token", cfg.adminToken());
        assertEquals(400, bad.status);
    }
}

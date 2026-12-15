package com.claudegateway.core;

import org.json.JSONArray;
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
    private String pid;
    private final AtomicReference<String> lastUpstreamBody = new AtomicReference<>("");
    private final AtomicReference<String> lastUpstreamPath = new AtomicReference<>("");
    private final java.util.concurrent.ConcurrentLinkedQueue<String> allPaths =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<String> forced = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicInteger upstreamCalls = new java.util.concurrent.atomic.AtomicInteger();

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
        this.pid = pid;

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
            allPaths.add(lastUpstreamPath.get());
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
            upstreamCalls.incrementAndGet();

            String forcedSpec = forced.poll();
            if (forcedSpec != null) {
                OutputStream os = s.getOutputStream();
                if (forcedSpec.startsWith("SSE_PARTIAL")) {
                    String partial = "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"choices\":"
                            + "[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"partial\"}}]}\n\n";
                    byte[] out = partial.getBytes(StandardCharsets.UTF_8);
                    os.write(("HTTP/1.1 200 OK\r\ncontent-type: text/event-stream\r\nconnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                    os.write(out);
                    os.flush();
                    return;
                }
                int sp = forcedSpec.indexOf(' ');
                int status = Integer.parseInt(forcedSpec.substring(0, sp));
                byte[] out = forcedSpec.substring(sp + 1).getBytes(StandardCharsets.UTF_8);
                os.write(("HTTP/1.1 " + status + " Error\r\ncontent-type: application/json\r\ncontent-length: "
                        + out.length + "\r\nconnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                os.write(out);
                os.flush();
                return;
            }

            String type;
            String text;
            if (body.contains("\"tool_call_id\"") || body.contains("\"role\":\"tool\"")) {
                // Second leg of the tool cycle: the gateway must send the result back.
                type = "application/json";
                text = "{\"id\":\"c2\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,"
                        + "\"message\":{\"role\":\"assistant\",\"content\":\"It is sunny in Tripoli.\"},"
                        + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":8,\"completion_tokens\":6}}";
            } else if (body.contains("get_weather") && body.contains("\"tools\"")) {
                // First leg: the model asks for the tool.
                type = "application/json";
                text = "{\"id\":\"c1\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,"
                        + "\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\","
                        + "\"type\":\"function\",\"function\":{\"name\":\"get_weather\","
                        + "\"arguments\":\"{\\\"city\\\":\\\"Tripoli\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}],"
                        + "\"usage\":{\"prompt_tokens\":6,\"completion_tokens\":8}}";
            } else if (body.contains("\"stream\":true")) {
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
        final java.util.Map<String, String> headers =
                new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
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
        for (java.util.Map.Entry<String, java.util.List<String>> e : c.getHeaderFields().entrySet()) {
            if (e.getKey() != null && e.getValue() != null && !e.getValue().isEmpty()) {
                r.headers.put(e.getKey(), e.getValue().get(0));
            }
        }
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
        return messageBody(stream, "mock-1");
    }

    private String messageBody(boolean stream, String model) {
        return "{\"model\":\"" + model + "\",\"max_tokens\":64,\"stream\":" + stream
                + ",\"messages\":[{\"role\":\"user\",\"content\":\"ping\"}]}";
    }

    /** Builds a two-model fallback route in the order the user chose: default model, then Backup. */
    private void chain() throws Exception {
        String first = cfg.settings().optString("defaultModel");
        JSONObject m2 = cfg.addManualModel(pid, "mock-2", "Backup");
        cfg.updateModel(m2.optString("uid"), new JSONObject().put("enabled", true));
        JSONObject combo = new JSONObject().put("name", "chain").put("strategy", "priority_sequential")
                .put("steps", new org.json.JSONArray().put(first).put(m2.optString("uid")));
        cfg.upsertCombo(combo);
    }

    private JSONObject lastLogEntry() throws Exception {
        Resp r = call("GET", "/api/log", null, "x-admin-token", cfg.adminToken());
        assertEquals(200, r.status);
        return new JSONObject(r.body).getJSONArray("log").getJSONObject(0);
    }

    @Test
    public void authFailureStopsTheRouteAndIsNotHiddenByFallback() throws Exception {
        chain();
        forced.add("401 {\"error\":{\"message\":\"invalid api key\"}}");
        Resp r = call("POST", "/v1/messages", messageBody(false, "chain"));
        assertEquals(401, r.status);
        assertEquals(1, upstreamCalls.get());
        JSONObject row = lastLogEntry();
        assertEquals("failed", row.optString("state"));
        assertTrue(row.optString("fallbackReason").contains("auth"));
        assertEquals("auth", row.getJSONArray("attempts").getJSONObject(0).optString("kind"));
    }

    @Test
    public void serverErrorFallsBackInUserOrderWithRecordedReason() throws Exception {
        chain();
        forced.add("500 {\"error\":{\"message\":\"upstream boom\"}}");
        Resp r = call("POST", "/v1/messages", messageBody(false, "chain"));
        assertEquals(200, r.status);
        assertEquals(2, upstreamCalls.get());
        JSONObject row = lastLogEntry();
        assertTrue(row.optBoolean("fallback"));
        assertEquals(1, row.optInt("errors"));
        JSONObject first = row.getJSONArray("attempts").getJSONObject(0);
        assertEquals("server", first.optString("kind"));
        assertEquals(500, first.optInt("status"));
        assertEquals("Backup", row.optString("model"));
    }

    @Test
    public void partialStreamNeverRestartsOnAnotherModel() throws Exception {
        chain();
        forced.add("SSE_PARTIAL");
        Resp r = call("POST", "/v1/messages", messageBody(true, "chain"), "accept", "text/event-stream");
        assertEquals(200, r.status);
        assertTrue(r.body.contains("message_start"));
        assertTrue(r.body.contains("partial"));
        assertEquals(1, upstreamCalls.get());
    }

    @Test
    public void disabledProviderIsExcludedFromRouting() throws Exception {
        cfg.upsertProvider(new JSONObject().put("id", pid).put("enabled", false));
        Resp r = call("POST", "/v1/messages", messageBody(false));
        assertEquals(409, r.status);
        assertEquals(0, upstreamCalls.get());
        assertTrue(r.body.contains("مفعّل"));
    }

    @Test
    public void providerTestEndpointPersistsConnectivityResult() throws Exception {
        Resp r = call("POST", "/api/provider/test", new JSONObject().put("id", pid).toString(),
                "x-admin-token", cfg.adminToken());
        assertEquals(200, r.status);
        JSONObject j = new JSONObject(r.body);
        assertTrue(j.optBoolean("ok"));
        JSONObject prov = cfg.provider(pid);
        assertTrue(prov.getJSONObject("lastTest").optBoolean("ok"));
    }

    @Test
    public void toolsTestRunsAFullToolCallCycle() throws Exception {
        JSONObject req = new JSONObject().put("uid", cfg.settings().optString("defaultModel")).put("kind", "tools");
        Resp r = call("POST", "/api/test", req.toString(), "x-admin-token", cfg.adminToken());
        assertEquals(200, r.status);
        JSONObject model = new JSONObject(r.body).getJSONObject("model");
        JSONObject tools = model.getJSONObject("test").getJSONObject("tools");
        assertTrue(tools.toString(), tools.optBoolean("ok"));
        assertTrue(tools.getJSONObject("cycle").optBoolean("ok"));
        assertEquals("get_weather", tools.optString("tool"));
        assertEquals("yes", model.getJSONObject("caps").optString("tools"));
    }

    @Test
    public void streamTestCountsIncrementalEvents() throws Exception {
        JSONObject req = new JSONObject().put("uid", cfg.settings().optString("defaultModel")).put("kind", "stream");
        Resp r = call("POST", "/api/test", req.toString(), "x-admin-token", cfg.adminToken());
        assertEquals(200, r.status);
        JSONObject stream = new JSONObject(r.body).getJSONObject("model").getJSONObject("test").getJSONObject("stream");
        assertTrue(stream.optBoolean("ok"));
        assertTrue(stream.optInt("events") >= 2);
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
        assertEquals("mock-1", row.optString("requestedModel"));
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

    // ---------------------------------------------------- model resolution (spec section 3)

    @Test
    public void unknownModelIsRejectedWithClearNotFound() throws Exception {
        Resp r = call("POST", "/v1/messages", messageBody(false, "totally-unknown-model"));
        assertEquals(404, r.status);
        JSONObject er = new JSONObject(r.body).getJSONObject("error");
        assertEquals("not_found_error", er.optString("type"));
        assertTrue(er.optString("message").contains("totally-unknown-model"));
        assertEquals(0, upstreamCalls.get());
    }

    @Test
    public void unmappedTierIsNotSilentlyDefaulted() throws Exception {
        // A default model exists, but an unmapped tier request must fail loudly, not hide behind it.
        assertFalse(cfg.settings().optString("defaultModel").isEmpty());
        Resp r = call("POST", "/v1/messages", messageBody(false, "claude-haiku-4-5"));
        assertEquals(404, r.status);
        assertEquals("not_found_error", new JSONObject(r.body).getJSONObject("error").optString("type"));
        assertEquals(0, upstreamCalls.get());
    }

    @Test
    public void tierMappingRoutesNativeClaudeNamesToConfiguredModel() throws Exception {
        String uid = cfg.settings().optString("defaultModel");
        cfg.applySettings(new JSONObject().put("map",
                new JSONObject().put("sonnet", uid)));
        Resp r = call("POST", "/v1/messages", messageBody(false, "claude-sonnet-4-5-20250929"));
        assertEquals(200, r.status);
        assertEquals("mock-1", new JSONObject(lastUpstreamBody.get()).optString("model"));
        JSONObject row = lastLogEntry();
        assertEquals("sonnet-tier", row.optString("resolutionSource"));
        assertEquals("sonnet", row.optString("tier"));
        assertEquals(uid, row.optString("resolvedUid"));
    }

    @Test
    public void disabledModelExplicitRequestGivesClear409() throws Exception {
        String uid = cfg.settings().optString("defaultModel");
        cfg.updateModel(uid, new JSONObject().put("enabled", false));
        Resp r = call("POST", "/v1/messages", messageBody(false, "mock-1"));
        assertEquals(409, r.status);
        assertTrue(r.body.contains("معطّل"));
        assertEquals(0, upstreamCalls.get());
    }

    @Test
    public void discoveryAliasResolvesAndNeverReachesTheProvider() throws Exception {
        Resp r = call("POST", "/v1/messages", messageBody(false, "claude/" + pid + "/mock-1"));
        assertEquals(200, r.status);
        // The alias is unwrapped: the provider must receive the original model id.
        assertEquals("mock-1", new JSONObject(lastUpstreamBody.get()).optString("model"));
        JSONObject row = lastLogEntry();
        assertEquals("discovery-alias", row.optString("resolutionSource"));
    }

    // ---------------------------------------------------- request tracing (spec section 8)

    @Test
    public void gatewayCorrelationHeadersArePresent() throws Exception {
        Resp r = call("POST", "/v1/messages", messageBody(false));
        assertEquals(200, r.status);
        assertFalse(r.headers.get("x-gateway-request-id").isEmpty());
        assertEquals(pid + "/mock-1", r.headers.get("x-gateway-routed-via"));
    }

    @Test
    public void resolutionDetailsAreLogged() throws Exception {
        Resp r = call("POST", "/v1/messages", messageBody(false));
        assertEquals(200, r.status);
        JSONObject row = lastLogEntry();
        assertEquals("direct", row.optString("resolutionSource"));
        assertEquals(cfg.settings().optString("defaultModel"), row.optString("resolvedUid"));
        assertEquals("mock-1", row.optString("upstreamModel"));
        assertEquals("single", row.optString("strategy"));
    }

    // ---------------------------------------------------- routing strategies (spec section 7)

    private String addEnabledModel(String id) throws Exception {
        JSONObject m = cfg.addManualModel(pid, id, "");
        String uid = m.optString("uid");
        cfg.updateModel(uid, new JSONObject().put("enabled", true));
        return uid;
    }

    @Test
    public void roundRobinStrategyRotatesThePrimaryPerRequest() throws Exception {
        String u1 = cfg.settings().optString("defaultModel");
        String u2 = addEnabledModel("mock-2");
        String u3 = addEnabledModel("mock-3");
        cfg.upsertCombo(new JSONObject().put("name", "rr").put("strategy", "round_robin")
                .put("steps", new org.json.JSONArray().put(u1).put(u2).put(u3)));
        String[] expected = {"mock-1", "mock-2", "mock-3"};
        for (int i = 0; i < 3; i++) {
            Resp r = call("POST", "/v1/messages", messageBody(false, "rr"));
            assertEquals(200, r.status);
            assertEquals("request " + i, expected[i], new JSONObject(lastUpstreamBody.get()).optString("model"));
        }
    }

    @Test
    public void randomFallbackKeepsPrimaryFirstAndVariesBackups() throws Exception {
        org.json.JSONArray steps = new org.json.JSONArray();
        String u1 = cfg.settings().optString("defaultModel");
        steps.put(u1);
        for (String id : new String[]{"mock-2", "mock-3", "mock-4", "mock-5"}) steps.put(addEnabledModel(id));
        cfg.upsertCombo(new JSONObject().put("name", "rf").put("strategy", "random_fallback").put("steps", steps));
        java.util.Set<String> seconds = new java.util.HashSet<>();
        for (int i = 0; i < 12; i++) {
            forced.add("500 {\"error\":{\"message\":\"boom\"}}");
            Resp r = call("POST", "/v1/messages", messageBody(false, "rf"));
            assertEquals(200, r.status);
            JSONObject row = lastLogEntry();
            assertEquals("primary must stay first", "mock-1", row.getJSONArray("attempts").getJSONObject(0).optString("model"));
            String second = row.getJSONArray("attempts").getJSONObject(1).optString("model");
            assertFalse("backup repeated the primary", "mock-1".equals(second));
            seconds.add(second);
        }
        assertTrue("backups must actually vary, got " + seconds, seconds.size() >= 2);
    }

    @Test
    public void prioritySequentialStrategyIsNotForcedOnSave() throws Exception {
        // Saving a combo must preserve the requested strategy instead of overwriting it.
        String u1 = cfg.settings().optString("defaultModel");
        String u2 = addEnabledModel("mock-2");
        JSONObject c = cfg.upsertCombo(new JSONObject().put("name", "keep-rf")
                .put("strategy", "random_fallback")
                .put("steps", new org.json.JSONArray().put(u1).put(u2)));
        assertEquals("random_fallback", c.optString("strategy"));
        cfg.upsertCombo(new JSONObject().put("id", c.optString("id")).put("name", "keep-rf")
                .put("strategy", "round_robin")
                .put("steps", new org.json.JSONArray().put(u1).put(u2)));
        assertEquals("round_robin", cfg.combo(c.optString("id")).optString("strategy"));
    }

    // ---------------------------------------------------- provider discovery (spec section 2.1)

    private JSONObject waitForSync(String providerName, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            for (int i = 0; i < cfg.providers().length(); i++) {
                JSONObject p = cfg.providers().getJSONObject(i);
                if (providerName.equals(p.optString("name")) && p.has("lastSync")) return p.getJSONObject("lastSync");
            }
            Thread.sleep(100);
        }
        return null;
    }

    @Test
    public void fetchModelsFollowsPagination() throws Exception {
        forced.add("200 {\"data\":[{\"id\":\"pg-1\",\"display_name\":\"PG One\"},{\"id\":\"pg-2\"}],\"has_more\":true,\"last_id\":\"pg-2\"}");
        forced.add("200 {\"data\":[{\"id\":\"pg-3\"}],\"has_more\":false}");
        Resp r = call("POST", "/api/provider/fetch", new JSONObject().put("id", pid).toString(),
                "x-admin-token", cfg.adminToken());
        assertEquals(200, r.status);
        JSONObject j = new JSONObject(r.body);
        assertTrue(j.toString(), j.optBoolean("ok"));
        assertEquals(3, j.optInt("added"));
        assertEquals(3, j.optInt("total"));
        assertEquals(2, j.optInt("pages"));
        boolean sawCursor = false;
        for (String path : allPaths) if (path.contains("after_id=pg-2")) sawCursor = true;
        assertTrue("second page must use the after_id cursor", sawCursor);
        // IDs are kept exactly as the provider returned them; display_name seeds an empty alias only.
        assertEquals("pg-1", cfg.model(pid + "::pg-1").optString("id"));
        assertEquals("PG One", cfg.model(pid + "::pg-1").optString("alias"));
        assertEquals("", cfg.model(pid + "::pg-2").optString("alias"));
    }

    @Test
    public void resyncKeepsUserSettingsAndAddsNothingTwice() throws Exception {
        forced.add("200 {\"data\":[{\"id\":\"rs-1\",\"context_length\":32000}]}");
        call("POST", "/api/provider/fetch", new JSONObject().put("id", pid).toString(),
                "x-admin-token", cfg.adminToken());
        String uid = pid + "::rs-1";
        cfg.updateModel(uid, new JSONObject().put("enabled", true).put("alias", "My Name"));
        long ctxBefore = cfg.model(uid).optLong("ctx", 0);

        forced.add("200 {\"data\":[{\"id\":\"rs-1\",\"context_length\":99000}]}");
        Resp r = call("POST", "/api/provider/fetch", new JSONObject().put("id", pid).toString(),
                "x-admin-token", cfg.adminToken());
        assertEquals(200, r.status);
        JSONObject j = new JSONObject(r.body);
        assertEquals(0, j.optInt("added"));
        assertEquals(0, j.optInt("updated"));
        assertEquals("My Name", cfg.model(uid).optString("alias"));
        assertTrue(cfg.model(uid).optBoolean("enabled"));
        assertEquals("an existing ctx must not be replaced by the catalog", ctxBefore, cfg.model(uid).optLong("ctx", 0));
    }

    @Test
    public void failedSyncKeepsCatalogAndRecordsReason() throws Exception {
        int before = cfg.models().length();
        forced.add("401 {\"error\":{\"message\":\"invalid key\"}}");
        Resp r = call("POST", "/api/provider/fetch", new JSONObject().put("id", pid).toString(),
                "x-admin-token", cfg.adminToken());
        assertEquals(502, r.status);
        assertEquals(before, cfg.models().length());
        JSONObject prov = cfg.provider(pid);
        assertFalse(prov.getJSONObject("lastSync").optBoolean("ok"));
        assertTrue(prov.getJSONObject("lastSync").optString("error").contains("invalid key"));
        assertFalse(prov.getJSONObject("lastTest").optBoolean("ok"));
    }

    @Test
    public void providerSaveTriggersAutoSync() throws Exception {
        forced.add("200 {\"data\":[{\"id\":\"auto-1\"}]}");
        Resp r = call("POST", "/api/provider", new JSONObject()
                .put("name", "Auto Sync Prov").put("type", "openai")
                .put("baseUrl", "http://127.0.0.1:" + upstreamSocket.getLocalPort() + "/v1/auto")
                .put("apiKey", "sk-auto").put("auth", "bearer").toString(),
                "x-admin-token", cfg.adminToken());
        assertEquals(200, r.status);
        JSONObject ls = waitForSync("Auto Sync Prov", 8000);
        assertNotNull("saving a provider must auto-sync its catalog", ls);
        assertTrue(ls.toString(), ls.optBoolean("ok"));
        assertEquals(1, ls.optInt("added"));
        String autoPid = null;
        for (int i = 0; i < cfg.providers().length(); i++) {
            JSONObject p = cfg.providers().getJSONObject(i);
            if ("Auto Sync Prov".equals(p.optString("name"))) autoPid = p.optString("id");
        }
        assertNotNull(autoPid);
        assertNotNull(cfg.model(autoPid + "::auto-1"));
    }

    // ---------------------------------------------------- Claude Code integration (spec sections 2.3/2.4)

    @Test
    public void modelsListServesAliasesAndHidesDisabledAndHidden() throws Exception {
        String u2 = addEnabledModel("mock-2");
        String u3 = addEnabledModel("mock-3");
        cfg.updateModel(u3, new JSONObject().put("hidden", true));
        cfg.addManualModel(pid, "mock-4", ""); // stays disabled
        cfg.upsertCombo(new JSONObject().put("name", "cc-combo")
                .put("steps", new org.json.JSONArray().put(cfg.settings().optString("defaultModel")).put(u2)));

        Resp r = call("GET", "/v1/models", null);
        assertEquals(200, r.status);
        JSONArray data = new JSONObject(r.body).getJSONArray("data");
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (int i = 0; i < data.length(); i++) {
            String id = data.getJSONObject(i).optString("id");
            assertFalse("duplicate id in /v1/models: " + id, ids.contains(id));
            ids.add(id);
        }
        // Original ids of enabled, visible models.
        assertTrue(ids.contains("mock-1"));
        assertTrue(ids.contains("mock-2"));
        // Discovery aliases.
        assertTrue(ids.contains("claude/" + pid + "/mock-1"));
        assertTrue(ids.contains("claude/" + pid + "/mock-2"));
        assertTrue(ids.contains("claude/combo/" + comboIdOf("cc-combo")));
        // Combo name is listed too.
        assertTrue(ids.contains("cc-combo"));
        // Disabled and hidden models never appear, in any form.
        assertFalse(ids.contains("mock-3"));
        assertFalse(ids.contains("claude/" + pid + "/mock-3"));
        assertFalse(ids.contains("mock-4"));
        assertFalse(ids.contains("claude/" + pid + "/mock-4"));
    }

    private String comboIdOf(String name) throws Exception {
        JSONArray combos = cfg.combos();
        for (int i = 0; i < combos.length(); i++) {
            JSONObject c = combos.getJSONObject(i);
            if (name.equals(c.optString("name"))) return c.optString("id");
        }
        throw new IllegalStateException("no combo " + name);
    }

    @Test
    public void discoveryToggleControlsTheListing() throws Exception {
        addEnabledModel("mock-2");
        Resp off = call("POST", "/api/settings", new JSONObject().put("ccAliases", false).toString(),
                "x-admin-token", cfg.adminToken());
        assertEquals(200, off.status);
        Resp r = call("GET", "/v1/models", null);
        assertFalse(r.body.contains("claude/"));
        assertTrue(r.body.contains("mock-1")); // originals stay listed
        Resp on = call("POST", "/api/settings", new JSONObject().put("ccAliases", true).toString(),
                "x-admin-token", cfg.adminToken());
        assertEquals(200, on.status);
        assertTrue(call("GET", "/v1/models", null).body.contains("claude/" + pid + "/mock-1"));
    }

    @Test
    public void perProviderAndPerModelTogglesRefineListing() throws Exception {
        addEnabledModel("mock-2");
        // Provider level off: no aliases for its models.
        call("POST", "/api/provider", new JSONObject().put("id", pid).put("ccAlias", false).toString(),
                "x-admin-token", cfg.adminToken());
        Resp r = call("GET", "/v1/models", null);
        assertFalse(r.body.contains("claude/" + pid));
        assertTrue(r.body.contains("mock-1"));
        // Back to inherit, then model-level off for mock-1 only.
        call("POST", "/api/provider", new JSONObject().put("id", pid).put("ccAlias", JSONObject.NULL).toString(),
                "x-admin-token", cfg.adminToken());
        call("POST", "/api/model/update", new JSONObject()
                .put("uid", cfg.settings().optString("defaultModel"))
                .put("patch", new JSONObject().put("ccAlias", false)).toString(),
                "x-admin-token", cfg.adminToken());
        r = call("GET", "/v1/models", null);
        assertFalse(r.body.contains("claude/" + pid + "/mock-1"));
        assertTrue("other models keep their alias", r.body.contains("claude/" + pid + "/mock-2"));
    }

    @Test
    public void ccInfoEndpointShapeAndNoSecrets() throws Exception {
        cfg.setAccessKey("super-secret-cc-key");
        String uid = cfg.settings().optString("defaultModel");
        cfg.applySettings(new JSONObject().put("map", new JSONObject().put("sonnet", uid)));
        Resp r = call("GET", "/api/cc/info", null, "x-admin-token", cfg.adminToken());
        assertEquals(200, r.status);
        JSONObject j = new JSONObject(r.body);
        assertEquals("http://127.0.0.1:" + gwPort, j.optString("baseUrl"));
        assertFalse("base url must not carry /v1", j.optString("baseUrl").contains("/v1"));
        assertTrue(j.optBoolean("accessKeySet"));
        assertTrue(j.optBoolean("discovery"));
        JSONArray ccIds = j.getJSONArray("ccIds");
        assertEquals(j.optInt("expectedCount"), ccIds.length());
        for (int i = 0; i < ccIds.length(); i++) {
            String id = ccIds.getString(i);
            assertTrue("picker ids must start with claude/anthropic: " + id,
                    id.startsWith("claude") || id.startsWith("anthropic"));
        }
        assertEquals("mock-1", j.getJSONObject("tiers").getJSONObject("sonnet").optString("wire"));
        JSONObject env = j.getJSONObject("env");
        assertEquals("mock-1", env.optString("ANTHROPIC_DEFAULT_SONNET_MODEL"));
        assertEquals("<your-gateway-access-key>", env.optString("ANTHROPIC_API_KEY"));
        assertFalse(r.body.contains("super-secret-cc-key"));
        assertFalse(r.body.contains("sk-mock-test-key"));
        assertFalse(r.body.contains(cfg.adminToken()));
        assertFalse(r.body.contains("apiKeyEnc"));
    }

    // ---------------------------------------------------- Claude Code tool protocol (spec section 5.3)

    private static final String TOOLS_BODY = "{\"model\":\"mock-1\",\"max_tokens\":64,\"messages\":["
            + "{\"role\":\"user\",\"content\":\"What is the weather in Tripoli?\"}],"
            + "\"tools\":[{\"name\":\"get_weather\",\"description\":\"Get weather for a city\","
            + "\"input_schema\":{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}},\"required\":[\"city\"]}}]}";

    private static JSONObject firstUse(JSONObject msg) throws Exception {
        JSONArray content = msg.getJSONArray("content");
        for (int i = 0; i < content.length(); i++) {
            JSONObject c = content.getJSONObject(i);
            if ("tool_use".equals(c.optString("type"))) return c;
        }
        return null;
    }

    @Test
    public void claudeCodeToolProtocolRoundTripsThroughTheGateway() throws Exception {
        // Leg 1: Anthropic request with tools -> Anthropic tool_use + stop_reason tool_use.
        Resp r = call("POST", "/v1/messages", TOOLS_BODY);
        assertEquals(200, r.status);
        JSONObject msg = new JSONObject(r.body);
        assertEquals("tool_use", msg.optString("stop_reason"));
        JSONObject tu = firstUse(msg);
        assertNotNull("gateway must return a tool_use block", tu);
        assertEquals("get_weather", tu.optString("name"));
        assertEquals("call_1", tu.optString("id"));
        assertEquals("Tripoli", tu.getJSONObject("input").optString("city"));

        // Leg 2: the client sends tool_result; the gateway must forward it as an OpenAI tool message.
        String followUp = "{\"model\":\"mock-1\",\"max_tokens\":64,\"messages\":["
                + "{\"role\":\"user\",\"content\":\"What is the weather in Tripoli?\"},"
                + "{\"role\":\"assistant\",\"content\":" + msg.getJSONArray("content").toString() + "},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"call_1\","
                + "\"content\":\"sunny 25C\"}]}]}";
        Resp r2 = call("POST", "/v1/messages", followUp);
        assertEquals(200, r2.status);
        String upBody = lastUpstreamBody.get();
        assertTrue("tool_call_id must reach the provider: " + upBody, upBody.contains("\"tool_call_id\":\"call_1\""));
        assertTrue("tool result content must reach the provider: " + upBody, upBody.contains("sunny 25C"));
        JSONObject msg2 = new JSONObject(r2.body);
        assertEquals("end_turn", msg2.optString("stop_reason"));
        assertTrue(msg2.getJSONArray("content").getJSONObject(0).optString("text").contains("sunny"));
    }

    @Test
    public void emulatedToolModeProducesToolUseFromTextProtocol() throws Exception {
        String uid = cfg.settings().optString("defaultModel");
        cfg.updateModel(uid, new JSONObject().put("toolMode", "emulate"));
        String inner = "<tool_call>{\"name\":\"get_weather\",\"arguments\":{\"city\":\"Tripoli\"}}</tool_call>";
        String content = inner.replace("\\", "\\\\").replace("\"", "\\\"");
        forced.add("200 {\"id\":\"c1\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,"
                + "\"message\":{\"role\":\"assistant\",\"content\":\"Let me check. " + content + "\"},"
                + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":5}}");
        Resp r = call("POST", "/v1/messages", TOOLS_BODY);
        assertEquals(200, r.status);
        JSONObject msg = new JSONObject(r.body);
        assertEquals("tool_use", msg.optString("stop_reason"));
        JSONObject tu = firstUse(msg);
        assertNotNull("emulated text must be extracted into tool_use", tu);
        assertEquals("get_weather", tu.optString("name"));
        assertEquals("Tripoli", tu.getJSONObject("input").optString("city"));
        // Emulation must not send OpenAI tools to the provider.
        assertFalse("emulated mode must not send tools upstream",
                new JSONObject(lastUpstreamBody.get()).has("tools"));
    }

    @Test
    public void uiStateEndpointRoundTripsAndStaysOutOfPublicState() throws Exception {
        Resp get0 = call("GET", "/api/ui-state", null, "x-admin-token", cfg.adminToken());
        assertEquals(200, get0.status);
        Resp post = call("POST", "/api/ui-state", new JSONObject()
                .put("q", "abc").put("selected", new JSONObject().put("u1", true)).toString(),
                "x-admin-token", cfg.adminToken());
        assertEquals(200, post.status);
        Resp get1 = call("GET", "/api/ui-state", null, "x-admin-token", cfg.adminToken());
        JSONObject st = new JSONObject(get1.body);
        assertEquals("abc", st.optString("q"));
        assertTrue(st.getJSONObject("selected").optBoolean("u1"));
        // UI state is runtime data: it must not leak into the public state.
        Resp state = call("GET", "/api/state", null, "x-admin-token", cfg.adminToken());
        assertFalse(state.body.contains("\"uiState\""));
    }

    @Test
    public void testQueueEndpointRunsRealRequestsAgainstUpstream() throws Exception {
        addEnabledModel("mock-2");
        Resp start = call("POST", "/api/test/queue", new JSONObject()
                .put("action", "start").put("scope", "enabled")
                .put("kinds", new org.json.JSONArray().put("chat")).toString(),
                "x-admin-token", cfg.adminToken());
        assertEquals(200, start.status);
        assertEquals("running", new JSONObject(start.body).optString("state"));
        JSONObject st = null;
        long deadline = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < deadline) {
            Resp s = call("POST", "/api/test/queue", new JSONObject().put("action", "status").toString(),
                    "x-admin-token", cfg.adminToken());
            assertEquals(200, s.status);
            st = new JSONObject(s.body);
            if (!"running".equals(st.optString("state"))) break;
            Thread.sleep(100);
        }
        assertNotNull(st);
        assertEquals("done", st.optString("state"));
        assertEquals(2, st.optInt("total"));
        assertEquals(2, st.optInt("passed"));
        assertEquals(0, st.optInt("failed"));
        assertEquals("live", st.optString("source"));
        assertEquals(2, upstreamCalls.get());
    }

    @Test
    public void periodicSyncRespectsInterval() throws Exception {
        app.gateway().periodicSync(); // interval 0 = off
        assertEquals(0, upstreamCalls.get());

        forced.add("200 {\"data\":[{\"id\":\"per-1\"}]}");
        cfg.applySettings(new JSONObject().put("syncIntervalMin", 60));
        app.gateway().periodicSync();
        JSONObject ls = waitForSync("Mock", 8000);
        assertNotNull("periodic sync must run when the interval elapsed", ls);
        assertTrue(ls.optBoolean("ok"));
        assertEquals(1, upstreamCalls.get());

        app.gateway().periodicSync(); // still inside the interval: no second call
        Thread.sleep(400);
        assertEquals(1, upstreamCalls.get());
    }
}

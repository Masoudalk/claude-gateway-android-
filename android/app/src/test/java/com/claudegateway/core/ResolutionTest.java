package com.claudegateway.core;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Model resolution unit tests (spec section 3): every resolution path must land on a known
 * model with a recorded source, and unknown names must fail loudly instead of falling back.
 */
public class ResolutionTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Config cfg;
    private Gateway gw;
    private String pid;
    private String uidA;
    private String uidB;
    private String comboId;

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
        gw = new Gateway(cfg, new LogBook());

        JSONObject p = new JSONObject();
        p.put("name", "NVIDIA Build");
        p.put("type", "openai");
        p.put("baseUrl", "https://example.com/v1");
        p.put("apiKey", "sk-unit-test");
        pid = cfg.upsertProvider(p).optString("id");

        uidA = enable(cfg.addManualModel(pid, "model-a", ""));
        uidB = enable(cfg.addManualModel(pid, "model-b", "beta"));
        enable(cfg.addManualModel(pid, "claude-sonnet-4-5", ""));
        cfg.addManualModel(pid, "disabled-m", "");
        // hidden-m is enabled but hidden; disabled-m stays disabled.
        enable(cfg.addManualModel(pid, "hidden-m", ""));
        cfg.updateModel(pid + "::hidden-m", new JSONObject().put("hidden", true));

        JSONObject combo = new JSONObject().put("name", "route1").put("strategy", "priority_sequential")
                .put("steps", new JSONArray().put(uidA).put(uidB));
        comboId = cfg.upsertCombo(combo).optString("id");
    }

    private String enable(JSONObject m) throws Exception {
        String uid = m.optString("uid");
        cfg.updateModel(uid, new JSONObject().put("enabled", true));
        return uid;
    }

    private String uid(String modelId) {
        return pid + "::" + modelId;
    }

    // ---------------------------------------------------- direct resolution

    @Test
    public void directByIdAndAliasAndUid() throws Exception {
        Gateway.Resolution byId = gw.resolve("model-a");
        assertEquals("direct", byId.source);
        assertEquals(uidA, byId.resolvedUid);
        assertNotNull(byId.target.model);

        assertEquals(uidB, gw.resolve("beta").resolvedUid);
        assertEquals(uidB, gw.resolve(uidB).resolvedUid);
    }

    @Test
    public void comboResolvesByName() throws Exception {
        Gateway.Resolution r = gw.resolve("route1");
        assertEquals("combo", r.source);
        assertNotNull(r.target.combo);
        assertEquals(comboId, r.comboId);
        assertEquals("priority_sequential", r.strategy);
    }

    @Test
    public void unknownModelFailsLoudly() throws Exception {
        cfg.applySettings(new JSONObject().put("defaultModel", uidA));
        Gateway.Resolution r = gw.resolve("no-such-model");
        assertNull(r.target);
        assertEquals(404, r.errorStatus);
        assertEquals("not_found_error", r.errorType);
        assertTrue(r.errorText.contains("no-such-model"));
    }

    @Test
    public void deletedModelIsUnknown() throws Exception {
        cfg.bulkModels("delete", new JSONArray().put(uid("disabled-m")));
        assertNull(cfg.model(uid("disabled-m")));
        Gateway.Resolution r = gw.resolve("disabled-m");
        assertNull(r.target);
        assertEquals(404, r.errorStatus);
    }

    @Test
    public void disabledAndHiddenModelsStillResolveExplicitly() throws Exception {
        // Resolution answers "is this a known model"; usability is decided by the routing chain.
        assertNotNull(gw.resolve("disabled-m").target);
        assertEquals("direct", gw.resolve("disabled-m").source);
        assertNotNull(gw.resolve("hidden-m").target);
    }

    // ---------------------------------------------------- default vs explicit

    @Test
    public void emptyModelUsesDefault() throws Exception {
        cfg.applySettings(new JSONObject().put("defaultModel", uidA));
        Gateway.Resolution r = gw.resolve("");
        assertEquals("default", r.source);
        assertEquals(uidA, r.resolvedUid);
    }

    @Test
    public void emptyModelWithoutDefaultIs400() throws Exception {
        // A config with no models at all can never auto-default, so an empty model name is a 400.
        Config empty = new Config(new File(tmp.getRoot(), "empty.json"), new FakeVault());
        empty.load();
        Gateway egw = new Gateway(empty, new LogBook());
        Gateway.Resolution r = egw.resolve("");
        assertNull(r.target);
        assertEquals(400, r.errorStatus);
        assertEquals("invalid_request_error", r.errorType);
    }

    @Test
    public void defaultNeverOverridesAnExplicitModel() throws Exception {
        cfg.applySettings(new JSONObject().put("defaultModel", uidA));
        Gateway.Resolution r = gw.resolve("model-b");
        assertEquals("direct", r.source);
        assertEquals(uidB, r.resolvedUid);
    }

    // ---------------------------------------------------- tier mapping (spec section 4)

    @Test
    public void tiersResolveIndependently() throws Exception {
        JSONObject map = new JSONObject().put("haiku", uidA).put("sonnet", uidB)
                .put("opus", "c:" + comboId);
        cfg.applySettings(new JSONObject().put("map", map));

        Gateway.Resolution h = gw.resolve("claude-haiku-4-5");
        assertEquals("haiku-tier", h.source);
        assertEquals("haiku", h.tier);
        assertEquals(uidA, h.resolvedUid);

        Gateway.Resolution s = gw.resolve("claude-sonnet-4-5-20250929");
        assertEquals("sonnet-tier", s.source);
        assertEquals(uidB, s.resolvedUid);

        Gateway.Resolution o = gw.resolve("claude-opus-4-1");
        assertEquals("opus-tier", o.source);
        assertNotNull(o.target.combo);
        assertEquals(comboId, o.comboId);
    }

    @Test
    public void realCatalogModelBeatsTierSubstring() throws Exception {
        // "claude-sonnet-4-5" exists in the catalog AND the sonnet tier points elsewhere:
        // an exact catalog match must win so real model names are never hijacked.
        cfg.applySettings(new JSONObject().put("map", new JSONObject().put("sonnet", uidA)));
        Gateway.Resolution r = gw.resolve("claude-sonnet-4-5");
        assertEquals("direct", r.source);
        assertEquals(uid("claude-sonnet-4-5"), r.resolvedUid);
    }

    @Test
    public void unmappedTierDoesNotFallBackToDefault() throws Exception {
        cfg.applySettings(new JSONObject().put("defaultModel", uidA));
        Gateway.Resolution r = gw.resolve("claude-sonnet-4-5-20250929");
        assertNull(r.target);
        assertEquals(404, r.errorStatus);
        assertTrue(r.errorText.contains("sonnet"));
    }

    // ---------------------------------------------------- discovery aliases (spec section 2.3)

    @Test
    public void providerIdsAreCleanStableSlugs() throws Exception {
        assertEquals("nvidia-build", pid);
    }

    @Test
    public void aliasRoundTripKeepsTheOriginalId() throws Exception {
        String alias = cfg.aliasFor(cfg.model(uidA));
        assertEquals("claude/" + pid + "/model-a", alias);
        assertEquals(uidA, cfg.unalias(alias));

        Gateway.Resolution r = gw.resolve(alias);
        assertEquals("discovery-alias", r.source);
        assertEquals(uidA, r.resolvedUid);
        // The object that will be sent upstream still carries the original id.
        assertEquals("model-a", r.target.model.optString("id"));
    }

    @Test
    public void realClaudeNamesAreNeverWrapped() throws Exception {
        assertNull(cfg.aliasFor(cfg.model(uid("claude-sonnet-4-5"))));
    }

    @Test
    public void comboAliasResolves() throws Exception {
        String alias = cfg.comboAlias(cfg.combo(comboId));
        assertEquals("claude/combo/" + comboId, alias);
        Gateway.Resolution r = gw.resolve(alias);
        assertEquals("discovery-alias", r.source);
        assertEquals(comboId, r.comboId);
    }

    @Test
    public void aliasToggleGatesListingButNotKnownAliases() throws Exception {
        cfg.applySettings(new JSONObject().put("ccAliases", false));
        assertNull(cfg.aliasFor(cfg.model(uidA)));
        assertNull(cfg.comboAlias(cfg.combo(comboId)));
        // A client that already knows an alias keeps working; the toggle only hides it from lists.
        assertEquals(uidA, cfg.unalias("claude/" + pid + "/model-a"));
    }

    @Test
    public void perModelAndProviderTogglesRefineTheGlobal() throws Exception {
        cfg.updateModel(uidA, new JSONObject().put("ccAlias", false));
        assertNull(cfg.aliasFor(cfg.model(uidA)));
        cfg.updateModel(uidA, new JSONObject().put("ccAlias", JSONObject.NULL));
        assertEquals("claude/" + pid + "/model-a", cfg.aliasFor(cfg.model(uidA)));

        cfg.upsertProvider(new JSONObject().put("id", pid).put("ccAlias", false));
        assertNull(cfg.aliasFor(cfg.model(uidA)));
        assertNull(cfg.aliasFor(cfg.model(uidB)));
        cfg.upsertProvider(new JSONObject().put("id", pid).put("ccAlias", JSONObject.NULL));
        assertEquals("claude/" + pid + "/model-b", cfg.aliasFor(cfg.model(uidB)));
    }

    // ---------------------------------------------------- chain strategies (spec section 7)

    private List<JSONObject> chainOf(String name) throws Exception {
        return gw.chainFor(gw.resolve(name).target);
    }

    private static Set<String> uids(List<JSONObject> chain) {
        Set<String> out = new HashSet<>();
        for (JSONObject m : chain) out.add(m.optString("uid"));
        return out;
    }

    @Test
    public void prioritySequentialKeepsUserOrder() throws Exception {
        List<JSONObject> chain = chainOf("route1");
        assertEquals(2, chain.size());
        assertEquals(uidA, chain.get(0).optString("uid"));
        assertEquals(uidB, chain.get(1).optString("uid"));
    }

    @Test
    public void randomFallbackKeepsPrimaryAndNeverRepeats() throws Exception {
        String u3 = enable(cfg.addManualModel(pid, "model-c", ""));
        String u4 = enable(cfg.addManualModel(pid, "model-d", ""));
        cfg.upsertCombo(new JSONObject().put("name", "rf").put("strategy", "random_fallback")
                .put("steps", new JSONArray().put(uidA).put(uidB).put(u3).put(u4)));
        Set<String> seenSeconds = new HashSet<>();
        for (int i = 0; i < 30; i++) {
            List<JSONObject> chain = chainOf("rf");
            assertEquals(4, chain.size());
            assertEquals("primary must stay first", uidA, chain.get(0).optString("uid"));
            assertEquals("no duplicates inside one request", 4, uids(chain).size());
            seenSeconds.add(chain.get(1).optString("uid"));
        }
        assertTrue("backups must vary, got " + seenSeconds.size(), seenSeconds.size() >= 2);
    }

    @Test
    public void roundRobinRotatesAcrossRequests() throws Exception {
        String u3 = enable(cfg.addManualModel(pid, "model-c", ""));
        cfg.upsertCombo(new JSONObject().put("name", "rr").put("strategy", "round_robin")
                .put("steps", new JSONArray().put(uidA).put(uidB).put(u3)));
        String[] expectFirst = {uidA, uidB, u3, uidA};
        for (int i = 0; i < 4; i++) {
            List<JSONObject> chain = chainOf("rr");
            assertEquals(3, chain.size());
            assertEquals("rotation step " + i, expectFirst[i], chain.get(0).optString("uid"));
            assertEquals(3, uids(chain).size());
        }
    }

    @Test
    public void legacyFallbackStrategyMigratesToPrioritySequential() throws Exception {
        JSONObject c = cfg.upsertCombo(new JSONObject().put("name", "legacy").put("strategy", "fallback")
                .put("steps", new JSONArray().put(uidA).put(uidB)));
        assertEquals("priority_sequential", c.optString("strategy"));
        // And it survives a reload of the same file.
        cfg.save();
        Config reloaded = new Config(new File(tmp.getRoot(), "config.json"), new FakeVault());
        reloaded.load();
        assertEquals("priority_sequential", reloaded.combo(c.optString("id")).optString("strategy"));
    }
}

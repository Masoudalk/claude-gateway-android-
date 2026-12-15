package com.claudegateway.core;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class ConfigTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final class FakeVault implements Vault {
        @Override
        public String encrypt(String plain) {
            return "enc:" + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(plain.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String decrypt(String stored) {
            if (!stored.startsWith("enc:")) throw new IllegalArgumentException("bad ciphertext");
            return new String(Base64.getUrlDecoder().decode(stored.substring(4)), StandardCharsets.UTF_8);
        }
    }

    private Config open() throws Exception {
        File f = new File(tmp.getRoot(), "config.json");
        Config c = new Config(f, new FakeVault());
        c.load();
        return c;
    }

    private JSONObject provider(Config c, String key) throws Exception {
        JSONObject b = new JSONObject();
        b.put("name", "Mock Provider");
        b.put("type", "openai");
        b.put("baseUrl", "https://example.com/v1");
        b.put("apiKey", key);
        return c.upsertProvider(b);
    }

    @Test
    public void freshConfigPersistsWithoutSecretsInState() throws Exception {
        Config c = open();
        assertTrue(new File(tmp.getRoot(), "config.json").isFile());
        JSONObject st = c.publicState(true, 5, 4000);
        assertFalse(st.has("adminToken"));
        assertEquals("http://127.0.0.1:4000", st.optString("baseUrl"));
        assertEquals(0, st.optJSONArray("providers").length());
        assertFalse(st.optJSONObject("settings").has("accessKeyEnc"));
    }

    @Test
    public void providerKeyIsEncryptedAndMasked() throws Exception {
        Config c = open();
        JSONObject p = provider(c, "sk-super-secret-123456");
        assertNotEquals("", p.optString("apiKeyEnc"));
        assertFalse(p.toString().contains("sk-super-secret"));
        assertEquals("sk-super-secret-123456", c.apiKey(p));

        JSONObject st = c.publicState(true, 5, 4000);
        JSONObject pub = st.getJSONArray("providers").getJSONObject(0);
        assertFalse(pub.has("apiKeyEnc"));
        assertFalse(pub.has("apiKey"));
        assertTrue(pub.optBoolean("hasKey"));
        assertTrue(pub.optString("keyHint").contains("\u2026"));
        assertFalse(pub.optString("keyHint").contains("super-secret"));
    }

    @Test
    public void exportNeverContainsKeys() throws Exception {
        Config c = open();
        provider(c, "sk-export-secret-9999");
        c.setAccessKey("admin-access-key");
        String json = c.exportConfig(false).toString();
        assertFalse(json.contains("sk-export-secret"));
        assertFalse(json.contains("admin-access-key"));
        assertFalse(json.contains("apiKeyEnc"));
        assertFalse(json.contains("accessKeyEnc"));
    }

    @Test
    public void importMergesAndKeepsLocalKey() throws Exception {
        Config c = open();
        provider(c, "sk-keep-me-123456");
        String id = c.providers().getJSONObject(0).optString("id");

        JSONObject imp = c.exportConfig(false);
        imp.getJSONArray("providers").getJSONObject(0).put("name", "Renamed");
        c.importConfig(imp);

        JSONObject p = c.provider(id);
        assertNotNull(p);
        assertEquals("Renamed", p.optString("name"));
        assertEquals("sk-keep-me-123456", c.apiKey(p));
    }

    @Test
    public void accessKeyStateHasFlagNotCiphertext() throws Exception {
        Config c = open();
        c.setAccessKey("secret-access");
        assertEquals("secret-access", c.accessKey());
        JSONObject s = c.publicState(true, 1, 4000).optJSONObject("settings");
        assertTrue(s.optBoolean("accessKeySet"));
        assertFalse(s.has("accessKeyEnc"));
        c.setAccessKey("");
        assertFalse(c.publicState(true, 1, 4000).optJSONObject("settings").optBoolean("accessKeySet"));
    }

    @Test
    public void modelFlagsAndPriceUpdate() throws Exception {
        Config c = open();
        JSONObject p = provider(c, "sk-abc-12345678");
        JSONObject m = c.newModel(p.optString("id"), "test-model", null);
        c.models().put(m.optString("uid"), m);

        JSONObject patch = new JSONObject();
        patch.put("enabled", true);
        patch.put("alias", "alias-1");
        patch.put("noImages", true);
        patch.put("noSystem", true);
        patch.put("mergeRoles", true);
        patch.put("price", new JSONObject().put("in", 1.5).put("out", 2.5));
        JSONObject up = c.updateModel(m.optString("uid"), patch);
        assertNotNull(up);
        assertTrue(up.optBoolean("enabled"));
        assertTrue(up.optBoolean("noImages"));
        assertTrue(up.optBoolean("noSystem"));
        assertTrue(up.optBoolean("mergeRoles"));
        assertEquals(1.5, up.getJSONObject("price").getDouble("in"), 0.0001);
        assertEquals(m.optString("uid"), c.settings().optString("defaultModel"));
    }

    @Test
    public void rebuildStateAfterReloadKeepsConfig() throws Exception {
        File f = new File(tmp.getRoot(), "config.json");
        Config a = new Config(f, new FakeVault());
        a.load();
        provider(a, "sk-reload-12345678");
        a.save();

        Config b = new Config(f, new FakeVault());
        b.load();
        assertEquals(1, b.providers().length());
        assertEquals("sk-reload-12345678", b.apiKey(b.providers().getJSONObject(0)));
        assertTrue(b.adminToken().length() >= 32);
    }

    @Test
    public void adminStyleMutationIsDurableWithoutManualSave() throws Exception {
        File f = new File(tmp.getRoot(), "config.json");
        Config a = new Config(f, new FakeVault());
        a.load();
        provider(a, "sk-auto-persist-123456");
        a.markDirty();

        Config b = new Config(f, new FakeVault());
        b.load();
        assertEquals(1, b.providers().length());
        assertEquals("sk-auto-persist-123456", b.apiKey(b.providers().getJSONObject(0)));
    }


    @Test
    public void corruptPrimaryRecoversFromLatestBackup() throws Exception {
        File f = new File(tmp.getRoot(), "config.json");
        Config a = new Config(f, new FakeVault());
        a.load();
        provider(a, "sk-backup-recovery-123456");
        a.markDirty();
        assertTrue(new File(f.getAbsolutePath() + ".bak").isFile());
        java.nio.file.Files.write(f.toPath(), "{broken".getBytes(StandardCharsets.UTF_8));

        Config recovered = new Config(f, new FakeVault());
        recovered.load();
        assertEquals(1, recovered.providers().length());
        assertEquals("sk-backup-recovery-123456", recovered.apiKey(recovered.providers().getJSONObject(0)));
    }

    @Test
    public void providerEditKeepsExistingApiKeyWhenKeyFieldIsBlank() throws Exception {
        Config c = open();
        JSONObject p = provider(c, "sk-edit-retain-123456");
        String id = p.optString("id");
        JSONObject edit = new JSONObject()
                .put("id", id)
                .put("name", "Updated Provider")
                .put("type", "openai")
                .put("baseUrl", "https://example.com/v1")
                .put("auth", "bearer");
        JSONObject updated = c.upsertProvider(edit);
        c.markDirty();
        assertEquals(id, updated.optString("id"));
        assertEquals("Updated Provider", updated.optString("name"));
        assertEquals("sk-edit-retain-123456", c.apiKey(updated));
    }

    @Test
    public void comboAlwaysPersistsUserDefinedFallbackOrder() throws Exception {
        Config c = open();
        JSONObject p = provider(c, "sk-route-12345678");
        JSONObject a = c.addManualModel(p.optString("id"), "model-a", "A");
        JSONObject b = c.addManualModel(p.optString("id"), "model-b", "B");
        JSONObject route = new JSONObject().put("name", "Priority").put("strategy", "round")
                .put("steps", new org.json.JSONArray().put(b.optString("uid")).put(a.optString("uid")));
        JSONObject combo = c.upsertCombo(route);
        c.markDirty();
        assertEquals("fallback", combo.optString("strategy"));
        assertEquals(b.optString("uid"), combo.getJSONArray("steps").optString(0));
        assertFalse(combo.has("rr"));
    }

    @Test
    public void csvContainsHeaderAndRows() throws Exception {
        Config c = open();
        String csv = c.modelsCsv();
        assertTrue(csv.startsWith("\ufeffprovider,id,alias"));
        assertTrue(csv.contains("chat_ok"));
    }
}

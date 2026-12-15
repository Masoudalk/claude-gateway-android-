package com.claudegateway.core;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.Assert.assertArrayEquals;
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
        // Unknown/legacy strategy names normalize to priority_sequential; the user's step order is the contract.
        assertEquals("priority_sequential", combo.optString("strategy"));
        assertEquals(b.optString("uid"), combo.getJSONArray("steps").optString(0));
        assertFalse(combo.has("rr"));
    }

    @Test
    public void hideUnselectedCoversWholeScopeAndScopedFiltersWork() throws Exception {
        Config c = open();
        JSONObject p = provider(c, "sk-bulk-123456");
        String pid = p.optString("id");
        JSONObject sel = c.addManualModel(pid, "keep-sel", "");
        c.updateModel(sel.optString("uid"), new JSONObject().put("enabled", true));
        String u1 = sel.optString("uid");
        java.util.List<String> others = new java.util.ArrayList<>();
        for (String id : new String[]{"bulk-2", "bulk-3", "bulk-4"}) {
            JSONObject m = c.addManualModel(pid, id, "");
            c.updateModel(m.optString("uid"), new JSONObject().put("enabled", true));
            others.add(m.optString("uid"));
        }
        JSONObject off = c.addManualModel(pid, "bulk-off", ""); // disabled: outside the enabled scope

        c.bulkModelsScoped("hideUnselected", new org.json.JSONArray().put(u1), "all",
                new JSONObject().put("enabled", true));
        assertFalse("the selected model stays visible", c.model(u1).optBoolean("hidden"));
        for (String u : others) assertTrue("unselected in-scope models are hidden: " + u, c.model(u).optBoolean("hidden"));
        assertFalse("disabled model is outside the enabled scope", c.model(off.optString("uid")).optBoolean("hidden"));

        // A query filter targets only the matching models, server-side.
        c.bulkModelsScoped("disable", null, "all", new JSONObject().put("query", "bulk-3"));
        assertFalse(c.model(others.get(1)).optBoolean("enabled"));
        assertTrue(c.model(others.get(0)).optBoolean("enabled"));
        assertTrue(c.model(others.get(2)).optBoolean("enabled"));
    }

    @Test
    public void uiStatePersistsAcrossReload() throws Exception {
        Config c = open();
        c.setUiState(new JSONObject().put("q", "kimi").put("sort", "latency")
                .put("selected", new JSONObject().put("x::y", true)));
        Config reloaded = new Config(new File(tmp.getRoot(), "config.json"), new FakeVault());
        reloaded.load();
        JSONObject st = reloaded.uiState();
        assertEquals("kimi", st.optString("q"));
        assertEquals("latency", st.optString("sort"));
        assertTrue(st.getJSONObject("selected").optBoolean("x::y"));
    }

    @Test
    public void providerSyncMetadataPersistsAcrossReload() throws Exception {
        Config c = open();
        JSONObject p = provider(c, "sk-sync-123456");
        String id = p.optString("id");
        c.setProviderSync(id, new JSONObject().put("ok", true).put("added", 3).put("at", 123L));
        c.save();
        Config reloaded = new Config(new File(tmp.getRoot(), "config.json"), new FakeVault());
        reloaded.load();
        JSONObject ls = reloaded.provider(id).getJSONObject("lastSync");
        assertTrue(ls.optBoolean("ok"));
        assertEquals(3, ls.optInt("added"));
        assertEquals(123L, ls.optLong("at"));
    }

    @Test
    public void csvContainsHeaderAndRows() throws Exception {
        Config c = open();
        String csv = c.modelsCsv();
        assertTrue(csv.startsWith("\ufeffprovider,id,alias"));
        assertTrue(csv.contains("chat_ok"));
    }

    @Test
    public void firstRunIsExplicitAndCreatesConfig() throws Exception {
        Config c = open();
        assertEquals("firstRun", c.loadState());
        assertTrue(new File(tmp.getRoot(), "config.json").isFile());
    }

    @Test
    public void corruptPrimaryWithoutBackupIsNeverOverwritten() throws Exception {
        File f = new File(tmp.getRoot(), "config.json");
        byte[] junk = "{broken".getBytes(StandardCharsets.UTF_8);
        java.nio.file.Files.write(f.toPath(), junk);

        Config c = new Config(f, new FakeVault());
        c.load();
        assertEquals("corrupt", c.loadState());
        assertEquals(0, c.providers().length());
        // The damaged file stays byte-identical: no silent reset to defaults without consent.
        assertArrayEquals(junk, java.nio.file.Files.readAllBytes(f.toPath()));
        assertFalse(new File(f.getAbsolutePath() + ".bak").isFile());
    }

    @Test
    public void transientReadFailureKeepsFilesUntouched() throws Exception {
        File f = new File(tmp.getRoot(), "config.json");
        Config a = new Config(f, new FakeVault());
        a.load();
        provider(a, "sk-transient-12345678");
        a.markDirty();
        byte[] before = java.nio.file.Files.readAllBytes(f.toPath());

        Config b = new Config(f, new FakeVault());
        b.setReader(new Config.FileReader() {
            @Override
            public JSONObject read(File source) throws Exception {
                throw new IOException("simulated transient I/O failure");
            }
        });
        b.load();
        assertEquals("ioError", b.loadState());
        assertEquals(0, b.providers().length());
        assertArrayEquals(before, java.nio.file.Files.readAllBytes(f.toPath()));
        assertFalse(new File(f.getAbsolutePath() + ".bak").isFile() && f.lastModified() == 0);
    }

    @Test
    public void oversizedPrimaryIsTreatedAsCorruptNotFirstRun() throws Exception {
        File f = new File(tmp.getRoot(), "config.json");
        byte[] big = new byte[(int) (16L * 1024 * 1024 + 1)];
        java.util.Arrays.fill(big, (byte) 'x');
        java.nio.file.Files.write(f.toPath(), big);

        Config c = new Config(f, new FakeVault());
        c.load();
        assertEquals("corrupt", c.loadState());
        assertEquals(big.length, f.length());
    }

    @Test
    public void recoverBackupAndFreshAreExplicitActions() throws Exception {
        File f = new File(tmp.getRoot(), "config.json");
        File bak = new File(f.getAbsolutePath() + ".bak");
        Config a = new Config(f, new FakeVault());
        a.load();
        provider(a, "sk-explicit-recovery-1");
        a.markDirty();
        byte[] goodBackup = java.nio.file.Files.readAllBytes(bak.toPath());
        java.nio.file.Files.write(f.toPath(), "{broken".getBytes(StandardCharsets.UTF_8));
        java.nio.file.Files.write(bak.toPath(), "{also-broken".getBytes(StandardCharsets.UTF_8));

        Config c = new Config(f, new FakeVault());
        c.load();
        assertEquals("corrupt", c.loadState());
        assertTrue(c.backupAvailable());

        java.nio.file.Files.write(bak.toPath(), goodBackup);
        JSONObject health = c.recover("backup");
        assertEquals("recovered", health.optString("state"));
        assertEquals(1, c.providers().length());
        assertTrue(health.optString("quarantined").length() > 0);

        JSONObject fresh = c.recover("fresh");
        assertEquals("firstRun", fresh.optString("state"));
        assertEquals(0, c.providers().length());
    }

    @Test
    public void saveFailureKeepsPrimaryAndReportsError() throws Exception {
        File f = new File(tmp.getRoot(), "config.json");
        Config c = open();
        provider(c, "sk-save-fail-123456");
        c.markDirty();
        JSONObject before = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        // Make the temp path unusable: the write must fail on every OS, not just where a
        // read-only target blocks a rename (Windows) but not a directory rename (Linux).
        File tmpPath = new File(f.getAbsolutePath() + ".tmp");
        assertTrue(tmpPath.mkdir() || tmpPath.isDirectory());
        try {
            c.setAccessKey("changed-during-failure");
            c.save();
            assertFalse(c.saveError() == null || c.saveError().isEmpty());
            JSONObject after = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            assertEquals(before.toString(), after.toString());
        } finally {
            assertTrue(tmpPath.delete() || !tmpPath.exists());
        }

        c.save();
        assertTrue(c.saveError() == null || c.saveError().isEmpty());
        assertFalse(c.health().optBoolean("dirty"));
    }

    @Test
    public void providerEditByIdenticalUrlDoesNotCreateDuplicate() throws Exception {
        Config c = open();
        JSONObject first = provider(c, "sk-dup-123456789");
        JSONObject edit = new JSONObject()
                .put("name", "Renamed")
                .put("type", "openai")
                .put("baseUrl", "https://example.com/v1");
        JSONObject updated = c.upsertProvider(edit);
        assertEquals(1, c.providers().length());
        assertEquals(first.optString("id"), updated.optString("id"));
        assertEquals("Renamed", c.providers().getJSONObject(0).optString("name"));
    }

    @Test
    public void providerTestResultPersistsAndKeyStaysMasked() throws Exception {
        File f = new File(tmp.getRoot(), "config.json");
        Config c = open();
        JSONObject p = provider(c, "sk-prov-test-123456");
        c.setProviderTest(p.optString("id"), new JSONObject()
                .put("ok", true).put("kind", "connectivity").put("at", 123L).put("message", "ok"));
        c.save();

        Config b = new Config(f, new FakeVault());
        b.load();
        JSONObject pub = b.publicState(true, 1, 4000).getJSONArray("providers").getJSONObject(0);
        assertTrue(pub.getJSONObject("lastTest").optBoolean("ok"));
        assertFalse(pub.has("apiKeyEnc"));
        assertFalse(pub.toString().contains("sk-prov-test"));
    }

    @Test
    public void providerEnabledFlagDefaultsTrueAndCanBeDisabled() throws Exception {
        Config c = open();
        JSONObject p = provider(c, "sk-enable-12345678");
        assertTrue(c.providerEnabled(p.optString("id")));
        c.upsertProvider(new JSONObject().put("id", p.optString("id")).put("enabled", false));
        assertFalse(c.providerEnabled(p.optString("id")));
        assertFalse(c.publicState(true, 1, 4000).getJSONArray("providers").getJSONObject(0).optBoolean("enabled", true));
    }

    @Test
    public void modelDeleteRemovesFromCombosAndSelections() throws Exception {
        Config c = open();
        JSONObject p = provider(c, "sk-del-123456789");
        JSONObject m1 = c.addManualModel(p.optString("id"), "m1", "");
        JSONObject m2 = c.addManualModel(p.optString("id"), "m2", "");
        c.updateModel(m1.optString("uid"), new JSONObject().put("enabled", true));
        c.applySettings(new JSONObject().put("defaultModel", m1.optString("uid")));
        JSONObject combo = c.upsertCombo(new JSONObject().put("name", "route")
                .put("steps", new org.json.JSONArray().put(m1.optString("uid")).put(m2.optString("uid"))));

        c.bulkModels("delete", new org.json.JSONArray().put(m1.optString("uid")));
        assertEquals(null, c.model(m1.optString("uid")));
        JSONObject saved = c.combo(combo.optString("id"));
        assertEquals(1, saved.getJSONArray("steps").length());
        assertEquals(m2.optString("uid"), saved.getJSONArray("steps").optString(0));
        org.junit.Assert.assertNotEquals(m1.optString("uid"), c.settings().optString("defaultModel"));
    }

    @Test
    public void favoriteHiddenDefaultAndHealthAreExposed() throws Exception {
        Config c = open();
        JSONObject p = provider(c, "sk-flags-12345678");
        JSONObject m = c.addManualModel(p.optString("id"), "flag-model", "");
        String uid = m.optString("uid");
        JSONObject up = c.updateModel(uid, new JSONObject()
                .put("favorite", true).put("hidden", true).put("default", true).put("enabled", true));
        assertTrue(up.optBoolean("favorite"));
        assertTrue(up.optBoolean("hidden"));
        assertEquals(uid, c.settings().optString("defaultModel"));

        JSONObject row = c.publicState(true, 1, 4000).getJSONArray("models").getJSONObject(0);
        assertEquals("unknown", row.optString("health"));

        JSONObject test = new JSONObject().put("chat", new JSONObject().put("ok", true).put("ms", 500));
        c.model(uid).put("test", test);
        assertEquals("ok", Util.modelHealth(c.model(uid), System.currentTimeMillis()));

        c.model(uid).put("cool", new JSONObject().put("until", System.currentTimeMillis() + 60000).put("err", "401 invalid key"));
        assertEquals("auth", Util.modelHealth(c.model(uid), System.currentTimeMillis()));
    }
}

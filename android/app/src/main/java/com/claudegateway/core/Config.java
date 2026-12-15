package com.claudegateway.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Durable gateway configuration. Secrets are stored only as Keystore-encrypted blobs
 * (apiKeyEnc / accessKeyEnc); publicState() never returns a secret.
 */
public final class Config {
    private final File file;
    private final Vault vault;
    private final Object lock = new Object();
    private final Map<String, String> keyCache = new HashMap<>();
    private JSONObject root;
    private volatile boolean dirty;
    private volatile String loadState = "ok";
    private volatile String loadError = "";
    private volatile String saveError = "";
    private volatile boolean backupAvailable;
    private volatile String quarantinedPath = "";
    private volatile long lastSavedAt;

    /** Test seam: lets tests simulate a transient read failure without touching the filesystem. */
    interface FileReader {
        JSONObject read(File f) throws Exception;
    }

    private FileReader reader = new FileReader() {
        @Override
        public JSONObject read(File f) throws Exception {
            return readConfigFile(f);
        }
    };

    void setReader(FileReader r) {
        this.reader = r == null ? new FileReader() {
            @Override
            public JSONObject read(File f) throws Exception {
                return readConfigFile(f);
            }
        } : r;
    }

    public Config(File file, Vault vault) {
        this.file = file;
        this.vault = vault;
    }

    // ------------------------------------------------------------ defaults

    public static JSONObject defaults() throws JSONException {
        JSONObject r = new JSONObject();
        r.put("version", 3);
        r.put("providers", new JSONArray());
        r.put("models", new JSONObject());
        r.put("combos", new JSONArray());

        JSONObject s = new JSONObject();
        s.put("defaultModel", "");
        JSONObject map = new JSONObject();
        map.put("haiku", "");
        map.put("sonnet", "");
        map.put("opus", "");
        s.put("map", map);
        s.put("ccAliases", true);
        s.put("syncIntervalMin", 0);
        s.put("fallbackModel", "");
        s.put("maxTokensCap", 16384);
        s.put("temperature", "");
        s.put("topP", "");
        s.put("timeoutSec", 180);
        s.put("streamIdleSec", 120);
        s.put("retries", 1);
        s.put("emulateTools", true);
        s.put("stripImages", true);
        s.put("stripThink", true);
        s.put("safeguardMode", "classifier");
        s.put("classifierModel", "");
        s.put("dailyBudgetUsd", 0);
        s.put("corsOpen", false);
        s.put("port", 4000);
        s.put("wakeLock", false);
        s.put("accessKeyEnc", "");
        r.put("settings", s);

        JSONObject p = new JSONObject();
        p.put("enabled", false);
        p.put("mode", "append");
        p.put("active", "p1");
        JSONArray items = new JSONArray();
        JSONObject item = new JSONObject();
        item.put("id", "p1");
        item.put("name", "افتراضي");
        item.put("text", "");
        items.put(item);
        p.put("items", items);
        r.put("prompt", p);

        JSONObject st = new JSONObject();
        st.put("requests", 0);
        st.put("errors", 0);
        st.put("inTok", 0);
        st.put("outTok", 0);
        st.put("cost", 0);
        st.put("day", "");
        st.put("dayCost", 0);
        st.put("byModel", new JSONObject());
        r.put("stats", st);

        r.put("adminToken", randomHex(24));
        return r;
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
        return sb.toString();
    }

    // ------------------------------------------------------------ load / save

    public void load() throws JSONException {
        synchronized (lock) {
            JSONObject parsed = null;
            boolean primaryExists = file != null && file.isFile();
            File backup = file == null ? null : new File(file.getAbsolutePath() + ".bak");
            boolean backupExists = backup != null && backup.isFile();
            backupAvailable = backupExists;
            String error = "";
            boolean corrupt = false;

            if (primaryExists) {
                Exception lastIo = null;
                for (int i = 0; i < 3 && parsed == null; i++) {
                    try {
                        parsed = reader.read(file);
                    } catch (org.json.JSONException pe) {
                        corrupt = true;
                        error = String.valueOf(pe.getMessage());
                        break;
                    } catch (IOException | IllegalStateException e) {
                        // Size/incomplete reads are structural problems, not transient ones.
                        if (e instanceof IllegalStateException) {
                            corrupt = true;
                            error = String.valueOf(e.getMessage());
                            break;
                        }
                        lastIo = e;
                    } catch (Exception e) {
                        lastIo = e;
                    }
                }
                if (parsed == null && !corrupt) {
                    // Transient read failure: leave every file untouched and never write defaults over it.
                    loadState = "ioError";
                    loadError = lastIo == null ? "read failed" : String.valueOf(lastIo.getMessage());
                    root = defaults();
                    normalize();
                    dirty = false;
                    return;
                }
            }

            if (parsed != null) {
                loadState = "ok";
            } else if (primaryExists || backupExists) {
                // A structurally damaged primary is kept on disk until we know a backup can replace it.
                if (backupExists) {
                    try { parsed = reader.read(backup); }
                    catch (Exception ignored) { parsed = null; }
                    if (parsed != null && primaryExists) {
                        File bad = new File(file.getAbsolutePath() + ".corrupt-" + System.currentTimeMillis());
                        try {
                            Files.move(file.toPath(), bad.toPath(), StandardCopyOption.REPLACE_EXISTING);
                            quarantinedPath = bad.getAbsolutePath();
                        } catch (Exception ignored) {
                            // Even if the move fails, the recovered copy is written atomically below.
                        }
                    }
                }
                loadState = parsed != null ? "recovered" : "corrupt";
                if (parsed == null) loadError = error.isEmpty() ? "config file and backup are unreadable" : error;
            } else {
                loadState = "firstRun";
            }

            root = defaults();
            if (parsed != null) {
                if (parsed.optJSONArray("providers") != null) {
                    merge(parsed);
                } else if (parsed.has("apiKey")) {
                    migrateV1(parsed);
                }
            }
            normalize();
            if (parsed != null || "firstRun".equals(loadState)) {
                dirty = true;
                saveLocked();
            } else {
                // Corrupt with no usable backup: serve defaults in memory, but do not overwrite the user's data.
                dirty = false;
            }
        }
    }

    /** Recovers from the backup copy, or starts fresh, only on an explicit user action. */
    public JSONObject recover(String action) throws JSONException {
        synchronized (lock) {
            if (file != null) {
                File backup = new File(file.getAbsolutePath() + ".bak");
                if ("backup".equals(action)) {
                    if (!backup.isFile()) throw new JSONException("no backup available");
                    JSONObject parsed;
                    try {
                        parsed = reader.read(backup);
                    } catch (Exception e) {
                        throw new JSONException("backup unreadable: " + e.getMessage());
                    }
                    if (file.isFile() && "corrupt".equals(loadState)) {
                        File bad = new File(file.getAbsolutePath() + ".corrupt-" + System.currentTimeMillis());
                        try {
                            Files.move(file.toPath(), bad.toPath(), StandardCopyOption.REPLACE_EXISTING);
                            quarantinedPath = bad.getAbsolutePath();
                        } catch (Exception ignored) {
                        }
                    }
                    root = defaults();
                    if (parsed.optJSONArray("providers") != null) merge(parsed);
                    else if (parsed.has("apiKey")) migrateV1(parsed);
                    normalize();
                    loadState = "recovered";
                    loadError = "";
                    dirty = true;
                    saveLocked();
                } else if ("fresh".equals(action)) {
                    if (file.isFile()) {
                        File bad = new File(file.getAbsolutePath() + ".corrupt-" + System.currentTimeMillis());
                        try { Files.move(file.toPath(), bad.toPath(), StandardCopyOption.REPLACE_EXISTING); }
                        catch (Exception ignored) {}
                    }
                    root = defaults();
                    normalize();
                    loadState = "firstRun";
                    loadError = "";
                    dirty = true;
                    saveLocked();
                } else {
                    throw new JSONException("action must be backup or fresh");
                }
            }
            return health();
        }
    }

    public String loadState() {
        return loadState;
    }

    public String loadError() {
        return loadError;
    }

    public String saveError() {
        return saveError;
    }

    public boolean backupAvailable() {
        return backupAvailable;
    }

    public JSONObject health() {
        JSONObject h = new JSONObject();
        try {
            h.put("state", loadState);
            h.put("error", loadError);
            h.put("saveError", saveError);
            h.put("backupAvailable", backupAvailable);
            h.put("quarantined", quarantinedPath);
            h.put("dirty", dirty);
            h.put("lastSavedAt", lastSavedAt);
        } catch (JSONException ignored) {
        }
        return h;
    }

    private static JSONObject readConfigFile(File source) throws Exception {
        long length = source.length();
        if (length <= 0 || length > 16L * 1024L * 1024L) throw new IllegalStateException("Invalid config size");
        byte[] buf = new byte[(int) length];
        try (FileInputStream in = new FileInputStream(source)) {
            int off = 0, n;
            while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            if (off != buf.length) throw new IllegalStateException("Incomplete config read");
        }
        return new JSONObject(new String(buf, StandardCharsets.UTF_8));
    }

    private boolean merge(JSONObject j) throws JSONException {
        boolean changed = false;
        if (j.has("version")) root.put("version", j.opt("version"));
        if (j.optJSONArray("providers") != null) root.put("providers", j.optJSONArray("providers"));
        if (j.optJSONObject("models") != null) root.put("models", j.optJSONObject("models"));
        if (j.optJSONArray("combos") != null) root.put("combos", j.optJSONArray("combos"));
        if (j.optJSONObject("prompt") != null) root.put("prompt", j.optJSONObject("prompt"));
        if (j.optJSONObject("stats") != null) {
            JSONObject st = root.getJSONObject("stats");
            JSONObject src = j.getJSONObject("stats");
            Iterator<String> it = src.keys();
            while (it.hasNext()) {
                String k = it.next();
                st.put(k, src.opt(k));
            }
        }
        if (j.optJSONObject("settings") != null) {
            JSONObject s = root.getJSONObject("settings");
            JSONObject src = j.getJSONObject("settings");
            Iterator<String> it = src.keys();
            while (it.hasNext()) {
                String k = it.next();
                s.put(k, src.opt(k));
            }
            if (src.optJSONObject("map") != null) {
                JSONObject m = s.getJSONObject("map");
                JSONObject sm = src.getJSONObject("map");
                Iterator<String> mk = sm.keys();
                while (mk.hasNext()) {
                    String k = mk.next();
                    m.put(k, sm.opt(k));
                }
            }
        }
        if (j.has("adminToken")) root.put("adminToken", j.optString("adminToken"));
        // Runtime state that must survive restarts: an interrupted test run and the user's UI view.
        if (j.optJSONObject("testState") != null) root.put("testState", j.getJSONObject("testState"));
        if (j.optJSONObject("uiState") != null) root.put("uiState", j.getJSONObject("uiState"));
        return changed;
    }

    private boolean migrateV1(JSONObject j) throws JSONException {
        JSONObject p = new JSONObject();
        p.put("id", "nvidia");
        p.put("name", "NVIDIA Build");
        p.put("type", "openai");
        p.put("baseUrl", "https://integrate.api.nvidia.com/v1");
        p.put("auth", "bearer");
        p.put("headers", new JSONObject());
        String k = j.optString("apiKey", "");
        if (!k.isEmpty()) {
            try { p.put("apiKeyEnc", vault.encrypt(k)); } catch (Exception ignored) {}
        }
        root.getJSONArray("providers").put(p);
        String dm = j.optString("defaultModel", "");
        if (!dm.isEmpty()) {
            JSONObject m = newModel("nvidia", dm, null);
            m.put("enabled", true);
            root.getJSONObject("models").put(m.getString("uid"), m);
            root.getJSONObject("settings").put("defaultModel", m.getString("uid"));
        }
        return true;
    }

    private void normalize() throws JSONException {
        JSONObject settings = root.getJSONObject("settings");
        // Legacy plaintext access key -> encrypted.
        if (settings.has("accessKey")) {
            String ak = settings.optString("accessKey", "");
            settings.remove("accessKey");
            if (!ak.isEmpty()) {
                try { settings.put("accessKeyEnc", vault.encrypt(ak)); } catch (Exception ignored) {}
            }
        }
        if (!settings.has("accessKeyEnc")) settings.put("accessKeyEnc", "");
        if (!settings.has("port")) settings.put("port", 4000);
        if (!settings.has("wakeLock")) settings.put("wakeLock", false);
        if (!settings.has("ccAliases")) settings.put("ccAliases", true);
        if (!settings.has("syncIntervalMin")) settings.put("syncIntervalMin", 0);
        settings.remove("stripTools");

        JSONArray providers = root.optJSONArray("providers");
        if (providers == null) { providers = new JSONArray(); root.put("providers", providers); }
        for (int i = 0; i < providers.length(); i++) {
            JSONObject p = providers.optJSONObject(i);
            if (p == null) continue;
            if (!p.has("headers") || !(p.opt("headers") instanceof JSONObject)) p.put("headers", new JSONObject());
            if (!p.has("auth")) p.put("auth", "anthropic".equals(p.optString("type")) ? "x-api-key" : "bearer");
            if (!p.has("rpm")) p.put("rpm", 0);
            if (!p.has("concurrency")) p.put("concurrency", 4);
            if (!p.has("modelsPath")) p.put("modelsPath", "");
            if (!p.has("chatPath")) p.put("chatPath", "");
            if (!p.has("messagesPath")) p.put("messagesPath", "");
            if (!p.has("allowInsecure")) p.put("allowInsecure", false);
            if (!p.has("enabled")) p.put("enabled", true);
            if (p.has("apiKey") && !p.optString("apiKey", "").isEmpty()) {
                String plain = p.optString("apiKey");
                try { p.put("apiKeyEnc", vault.encrypt(plain)); } catch (Exception ignored) {}
            }
            p.remove("apiKey");
        }

        JSONObject models = root.optJSONObject("models");
        if (models == null) { models = new JSONObject(); root.put("models", models); }
        List<String> bad = new ArrayList<>();
        Iterator<String> it = models.keys();
        while (it.hasNext()) {
            String k = it.next();
            JSONObject m = models.optJSONObject(k);
            if (m == null) { bad.add(k); continue; }
            String provider = m.optString("provider", "");
            String id = m.optString("id", "");
            if (provider.isEmpty() || id.isEmpty()) { bad.add(k); continue; }
            String uid = provider + "::" + id;
            m.put("uid", uid);
            if (!m.has("alias")) m.put("alias", "");
            if (!m.has("kind")) m.put("kind", Util.guessKind(id));
            if (!m.has("enabled")) m.put("enabled", false);
            if (!m.has("hidden")) m.put("hidden", false);
            if (!m.has("ctx")) m.put("ctx", 0);
            if (!(m.opt("price") instanceof JSONObject)) {
                JSONObject price = new JSONObject();
                price.put("in", 0);
                price.put("out", 0);
                m.put("price", price);
            }
            if (!m.has("toolMode")) m.put("toolMode", "auto");
            if (!m.has("vl")) m.put("vl", Util.vlHint(id));
            if (!(m.opt("test") instanceof JSONObject)) m.put("test", new JSONObject());
            JSONObject caps = m.optJSONObject("caps");
            if (caps == null) {
                caps = new JSONObject();
                caps.put("text", "unknown");
                caps.put("image", "unknown");
                caps.put("tools", "unknown");
                caps.put("stream", "unknown");
                caps.put("audio", "unknown");
                caps.put("video", "unknown");
                m.put("caps", caps);
            } else {
                if (!caps.has("audio")) caps.put("audio", "unknown");
                if (!caps.has("video")) caps.put("video", "unknown");
                if (!caps.has("reasoning")) caps.put("reasoning", "unknown");
            }
            JSONObject cool = new JSONObject();
            cool.put("until", 0);
            cool.put("fails", 0);
            cool.put("err", "");
            m.put("cool", cool);
            if (!k.equals(uid)) {
                models.put(uid, m);
                bad.add(k);
            }
        }
        for (String k : bad) models.remove(k);

        JSONArray combos = root.optJSONArray("combos");
        if (combos == null) { combos = new JSONArray(); root.put("combos", combos); }
        JSONArray cleanCombos = new JSONArray();
        for (int i = 0; i < combos.length(); i++) {
            JSONObject c = combos.optJSONObject(i);
            if (c == null || c.optString("id").isEmpty() || c.optString("name").isEmpty()) continue;
            JSONArray steps = new JSONArray();
            JSONArray src = c.optJSONArray("steps");
            if (src != null) for (int j = 0; j < src.length(); j++) {
                String u = src.optString(j, "");
                if (models.has(u)) steps.put(u);
            }
            c.put("steps", steps);
            // Legacy configs stored "fallback" or nothing: ordered steps mean priority_sequential.
            String strat = c.optString("strategy", "");
            if (!"random_fallback".equals(strat) && !"round_robin".equals(strat)) strat = "priority_sequential";
            c.put("strategy", strat);
            c.remove("rr");
            cleanCombos.put(c);
        }
        root.put("combos", cleanCombos);

        JSONObject prompt = root.optJSONObject("prompt");
        if (prompt == null || prompt.optJSONArray("items") == null || prompt.getJSONArray("items").length() == 0) {
            prompt = defaults().getJSONObject("prompt");
            root.put("prompt", prompt);
        }
        JSONArray items = prompt.getJSONArray("items");
        String active = prompt.optString("active", "");
        boolean found = false;
        for (int i = 0; i < items.length(); i++) if (items.optJSONObject(i) != null && active.equals(items.getJSONObject(i).optString("id"))) found = true;
        if (!found) prompt.put("active", items.getJSONObject(0).optString("id", "p1"));
        if (!prompt.has("mode")) prompt.put("mode", "append");

        if (root.optString("adminToken", "").length() < 16) root.put("adminToken", randomHex(24));
        settings.put("port", Util.numInt(settings.opt("port"), 1024, 65535, 4000));
    }

    public void save() {
        synchronized (lock) {
            saveLocked();
        }
    }

    private void saveLocked() {
        if (root == null) return;
        if (file == null) return;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            File tmp = new File(file.getAbsolutePath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            }
            // Back up the complete new snapshot before replacing the primary file.
            // After either rename, at least one valid copy exists across a process/power interruption.
            File backup = new File(file.getAbsolutePath() + ".bak");
            File backupTmp = new File(file.getAbsolutePath() + ".bak.tmp");
            try {
                Files.copy(tmp.toPath(), backupTmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
                try (FileOutputStream backupOut = new FileOutputStream(backupTmp, true)) {
                    backupOut.flush();
                    backupOut.getFD().sync();
                }
                try {
                    Files.move(backupTmp.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (Exception moveBackupError) {
                    Files.move(backupTmp.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception ignored) {
                // The primary atomic write is still attempted; the current primary remains untouched so far.
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                if (!tmp.renameTo(file)) {
                    Files.copy(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    if (!tmp.delete()) tmp.deleteOnExit();
                }
            }
            dirty = false;
            saveError = "";
            lastSavedAt = System.currentTimeMillis();
        } catch (Exception e) {
            // Keep running with in-memory config; the dashboard shows the failure via health().
            dirty = true;
            saveError = String.valueOf(e.getMessage());
        }
    }

    public void saveIfDirty() {
        if (dirty) save();
    }

    /** Test Center queue state (runtime, persisted with the config, never exported). */
    public JSONObject testState() throws JSONException {
        synchronized (lock) {
            JSONObject st = root.optJSONObject("testState");
            return st == null ? new JSONObject() : new JSONObject(st.toString());
        }
    }

    public void setTestState(JSONObject st) throws JSONException {
        synchronized (lock) {
            root.put("testState", st == null ? new JSONObject() : new JSONObject(st.toString()));
            dirty = true;
            saveLocked();
        }
    }

    /**
     * UI state (model filters, sort, selection): persisted with the config so navigation,
     * reloads, force-stop and device restarts never lose the user's view (spec section 10).
     * Runtime state, never exported.
     */
    public JSONObject uiState() throws JSONException {
        synchronized (lock) {
            JSONObject st = root.optJSONObject("uiState");
            return st == null ? new JSONObject() : new JSONObject(st.toString());
        }
    }

    public void setUiState(JSONObject st) throws JSONException {
        synchronized (lock) {
            root.put("uiState", st == null ? new JSONObject() : new JSONObject(st.toString()));
            dirty = true;
            saveLocked();
        }
    }

    public boolean isDirty() {
        return dirty;
    }

    public void markDirty() {
        synchronized (lock) {
            dirty = true;
            saveLocked();
        }
    }

    // ------------------------------------------------------------ accessors

    public JSONObject settings() throws JSONException { synchronized (lock) { return root.getJSONObject("settings"); } }
    public JSONObject prompt() throws JSONException { synchronized (lock) { return root.getJSONObject("prompt"); } }
    public JSONObject stats() throws JSONException { synchronized (lock) { return root.getJSONObject("stats"); } }
    public JSONObject models() throws JSONException { synchronized (lock) { return root.getJSONObject("models"); } }
    public JSONArray providers() throws JSONException { synchronized (lock) { return root.getJSONArray("providers"); } }
    public JSONArray combos() throws JSONException { synchronized (lock) { return root.getJSONArray("combos"); } }

    public JSONObject provider(String id) throws JSONException {
        synchronized (lock) {
            JSONArray a = root.getJSONArray("providers");
            for (int i = 0; i < a.length(); i++) {
                JSONObject p = a.optJSONObject(i);
                if (p != null && id != null && id.equals(p.optString("id"))) return p;
            }
            return null;
        }
    }

    public JSONObject model(String uid) throws JSONException {
        synchronized (lock) {
            return uid == null ? null : root.getJSONObject("models").optJSONObject(uid);
        }
    }

    public JSONObject combo(String id) throws JSONException {
        synchronized (lock) {
            JSONArray a = root.getJSONArray("combos");
            for (int i = 0; i < a.length(); i++) {
                JSONObject c = a.optJSONObject(i);
                if (c != null && id != null && id.equals(c.optString("id"))) return c;
            }
            return null;
        }
    }

    public String adminToken() {
        synchronized (lock) { return root.optString("adminToken", ""); }
    }

    public int port() throws JSONException {
        synchronized (lock) { return Util.numInt(root.getJSONObject("settings").opt("port"), 1024, 65535, 4000); }
    }

    public boolean wakeLock() throws JSONException {
        synchronized (lock) { return root.getJSONObject("settings").optBoolean("wakeLock", false); }
    }

    public String accessKey() throws JSONException {
        String enc;
        synchronized (lock) { enc = root.getJSONObject("settings").optString("accessKeyEnc", ""); }
        if (enc == null || enc.isEmpty()) return "";
        try { return vault.decrypt(enc); } catch (Exception e) { return ""; }
    }

    public void setAccessKey(String key) throws JSONException {
        synchronized (lock) {
            try {
                root.getJSONObject("settings").put("accessKeyEnc", key == null || key.isEmpty() ? "" : vault.encrypt(key));
            } catch (Exception e) {
                root.getJSONObject("settings").put("accessKeyEnc", "");
            }
            dirty = true;
        }
    }

    public String apiKey(JSONObject p) {
        if (p == null) return "";
        String enc = p.optString("apiKeyEnc", "");
        if (enc.isEmpty()) return "";
        synchronized (keyCache) {
            String cached = keyCache.get(enc);
            if (cached != null) return cached;
        }
        try {
            String plain = vault.decrypt(enc);
            synchronized (keyCache) { keyCache.put(enc, plain); }
            return plain;
        } catch (Exception e) {
            return "";
        }
    }

    public void setApiKey(JSONObject p, String key) {
        if (p == null) return;
        synchronized (lock) {
            if (key == null || key.trim().isEmpty()) {
                p.remove("apiKeyEnc");
                p.remove("apiKey");
            } else {
                String plain = key.trim();
                try {
                    p.put("apiKeyEnc", vault.encrypt(plain));
                    synchronized (keyCache) { keyCache.put(p.optString("apiKeyEnc"), plain); }
                } catch (Exception e) {
                    try { p.put("apiKeyEnc", ""); } catch (JSONException ignored) {}
                }
                p.remove("apiKey");
            }
            dirty = true;
        }
    }

    public String keyHint(JSONObject p) {
        return Util.maskKey(apiKey(p));
    }

    // ------------------------------------------------------------ models

    public JSONObject newModel(String provider, String id, JSONObject meta) throws JSONException {
        if (meta == null) meta = new JSONObject();
        JSONObject m = new JSONObject();
        m.put("uid", provider + "::" + id);
        m.put("provider", provider);
        m.put("id", id);
        m.put("alias", "");
        m.put("kind", Util.guessKind(id));
        m.put("vl", meta.optBoolean("vl", false) || Util.vlHint(id));
        m.put("enabled", false);
        m.put("hidden", false);
        m.put("favorite", false);
        m.put("ctx", meta.optLong("ctx", 0));
        m.put("price", meta.optJSONObject("price") != null ? meta.getJSONObject("price") : price(0, 0));
        m.put("toolMode", "auto");
        JSONObject cool = new JSONObject();
        cool.put("until", 0);
        cool.put("fails", 0);
        cool.put("err", "");
        m.put("cool", cool);
        m.put("test", new JSONObject());
        JSONObject caps = new JSONObject();
        caps.put("text", "unknown");
        caps.put("image", meta.optBoolean("vl", false) ? "yes" : "unknown");
        caps.put("tools", "unknown");
        caps.put("stream", "unknown");
        caps.put("audio", meta.optBoolean("audio", false) ? "yes" : "unknown");
        caps.put("video", meta.optBoolean("video", false) ? "yes" : "unknown");
        caps.put("reasoning", (meta.optBoolean("reasoning", false) || Util.reasoningHint(id)) ? "yes" : "unknown");
        m.put("caps", caps);
        return m;
    }

    public static JSONObject price(double in, double out) throws JSONException {
        JSONObject p = new JSONObject();
        p.put("in", in);
        p.put("out", out);
        return p;
    }

    public JSONObject addDiscoveredModel(String provider, String id, JSONObject meta) throws JSONException {
        synchronized (lock) {
            JSONObject models = root.getJSONObject("models");
            String uid = provider + "::" + id;
            JSONObject m = models.optJSONObject(uid);
            boolean added = false;
            boolean changed = false;
            if (m == null) {
                m = newModel(provider, id, meta);
                String displayName = meta == null ? "" : meta.optString("displayName", "").trim();
                if (!displayName.isEmpty() && m.optString("alias", "").isEmpty()) m.put("alias", displayName);
                models.put(uid, m);
                added = true;
            } else {
                // A catalog refresh may only fill gaps: user-owned settings are never replaced.
                long newCtx = meta.optLong("ctx", 0);
                if (newCtx > 0 && m.optLong("ctx", 0) == 0) { m.put("ctx", newCtx); changed = true; }
                if (meta.optJSONObject("price") != null && !isPaid(m)) { m.put("price", meta.getJSONObject("price")); changed = true; }
                JSONObject caps = m.optJSONObject("caps");
                if (caps == null) { caps = new JSONObject(); m.put("caps", caps); }
                if (meta.optBoolean("vl", false)) {
                    if (!m.optBoolean("vl", false)) { m.put("vl", true); changed = true; }
                    if ("unknown".equals(caps.optString("image"))) { caps.put("image", "yes"); changed = true; }
                }
                if (meta.optBoolean("audio", false) && "unknown".equals(caps.optString("audio"))) { caps.put("audio", "yes"); changed = true; }
                if (meta.optBoolean("video", false) && "unknown".equals(caps.optString("video"))) { caps.put("video", "yes"); changed = true; }
                if ("unknown".equals(caps.optString("reasoning"))
                        && (meta.optBoolean("reasoning", false) || Util.reasoningHint(m.optString("id", "")))) {
                    caps.put("reasoning", "yes");
                    changed = true;
                }
            }
            m.put("_added", added);
            m.put("_changed", changed);
            dirty = true;
            return m;
        }
    }

    public boolean isPaid(JSONObject m) {
        JSONObject p = m == null ? null : m.optJSONObject("price");
        return p != null && (p.optDouble("in", 0) > 0 || p.optDouble("out", 0) > 0);
    }

    public JSONObject addManualModel(String providerId, String id, String alias) throws JSONException {
        synchronized (lock) {
            if (provider(providerId) == null || id == null || id.trim().isEmpty()) return null;
            String clean = id.trim();
            String uid = providerId + "::" + clean;
            JSONObject models = root.getJSONObject("models");
            JSONObject m = models.optJSONObject(uid);
            if (m == null) {
                m = newModel(providerId, clean, null);
                models.put(uid, m);
            }
            if (alias != null && !alias.trim().isEmpty()) m.put("alias", alias.trim());
            dirty = true;
            return m;
        }
    }

    public JSONObject updateModel(String uid, JSONObject patch) throws JSONException {
        synchronized (lock) {
            JSONObject m = root.getJSONObject("models").optJSONObject(uid);
            if (m == null) return null;
            if (patch == null) patch = new JSONObject();
            if (patch.has("enabled")) m.put("enabled", patch.optBoolean("enabled"));
            if (patch.has("hidden")) m.put("hidden", patch.optBoolean("hidden"));
            if (patch.has("favorite")) m.put("favorite", patch.optBoolean("favorite"));
            if (patch.has("alias")) m.put("alias", patch.optString("alias", "").trim());
            if (patch.has("kind")) m.put("kind", patch.optString("kind"));
            if (patch.has("ctx")) m.put("ctx", Util.numInt(patch.opt("ctx"), 0, 10_000_000, 0));
            if (patch.has("price") && patch.optJSONObject("price") != null) {
                JSONObject pp = patch.getJSONObject("price");
                m.put("price", price(Util.num(pp.opt("in"), 0, 100000, 0), Util.num(pp.opt("out"), 0, 100000, 0)));
            }
            if (patch.has("toolMode")) {
                String tm = patch.optString("toolMode");
                if ("auto".equals(tm) || "native".equals(tm) || "emulate".equals(tm) || "off".equals(tm)) m.put("toolMode", tm);
            }
            for (String flag : new String[]{"noImages", "noSystem", "mergeRoles"}) {
                if (patch.has(flag)) m.put(flag, patch.optBoolean(flag));
            }
            if (patch.has("ccAlias")) {
                Object v = patch.opt("ccAlias");
                if (v == null || v == JSONObject.NULL) m.remove("ccAlias");
                else m.put("ccAlias", Boolean.valueOf(String.valueOf(v)));
            }
            if (patch.optBoolean("default", false)) root.getJSONObject("settings").put("defaultModel", uid);
            if (patch.has("enabled") && patch.optBoolean("enabled")) autoDefaultLocked();
            dirty = true;
            return m;
        }
    }

    public JSONObject bulkModels(String action, JSONArray uids) throws JSONException {
        return bulkModelsScoped(action, uids, "", null);
    }

    /**
     * Bulk model operations. Targets are either the given uids or — when uids is empty —
     * every model matching scope+filters, computed server-side so operations like
     * "hide unselected" really cover the whole scope and not just the first page
     * the dashboard happens to show.
     */
    public JSONObject bulkModelsScoped(String action, JSONArray uids, String scope, JSONObject filters) throws JSONException {
        synchronized (lock) {
            JSONObject models = root.getJSONObject("models");
            List<String> targets = new ArrayList<>();
            if ("hideUnselected".equals(action)) {
                // The scope comes from scope+filters; uids are the models to KEEP visible.
                Iterator<String> it = models.keys();
                while (it.hasNext()) {
                    String u = it.next();
                    JSONObject m = models.optJSONObject(u);
                    if (m == null) continue;
                    if ("enabled".equals(scope) && !m.optBoolean("enabled")) continue;
                    if (!matchesFilters(m, filters)) continue;
                    targets.add(u);
                }
                java.util.Set<String> sel = new java.util.HashSet<>();
                if (uids != null) for (int i = 0; i < uids.length(); i++) sel.add(uids.optString(i, ""));
                List<String> rest = new ArrayList<>();
                for (String u : targets) if (!sel.contains(u)) rest.add(u);
                targets = rest;
                action = "hide";
            } else if (uids != null && uids.length() > 0) {
                for (int i = 0; i < uids.length(); i++) {
                    String u = uids.optString(i, "");
                    if (models.has(u)) targets.add(u);
                }
            } else {
                Iterator<String> it = models.keys();
                while (it.hasNext()) {
                    String u = it.next();
                    JSONObject m = models.optJSONObject(u);
                    if (m == null) continue;
                    if ("enabled".equals(scope) && !m.optBoolean("enabled")) continue;
                    if (!matchesFilters(m, filters)) continue;
                    targets.add(u);
                }
            }
            for (String u : targets) {
                JSONObject m = models.optJSONObject(u);
                if (m == null) continue;
                JSONObject test = m.optJSONObject("test");
                JSONObject chat = test == null ? null : test.optJSONObject("chat");
                boolean ok = chat != null && chat.optBoolean("ok", false);
                boolean failed = chat != null && chat.has("ok") && !chat.optBoolean("ok", true);
                if ("enable".equals(action)) m.put("enabled", true);
                else if ("disable".equals(action)) m.put("enabled", false);
                else if ("hide".equals(action)) m.put("hidden", true);
                else if ("unhide".equals(action)) m.put("hidden", false);
                else if ("favorite".equals(action)) m.put("favorite", true);
                else if ("unfavorite".equals(action)) m.put("favorite", false);
                else if ("hideFailed".equals(action)) { if (failed) m.put("hidden", true); }
                else if ("enableWorking".equals(action)) { if (ok) m.put("enabled", true); }
                else if ("disableFailed".equals(action)) { if (failed) m.put("enabled", false); }
                else if ("delete".equals(action) || "deleteFailed".equals(action)) {
                    if ("delete".equals(action) || failed) models.remove(u);
                }
            }
            pruneCombosLocked();
            sanitizeSelectionsLocked();
            autoDefaultLocked();
            dirty = true;
            return publicStateLocked(false, 0, port(), 0);
        }
    }

    /** Server-side mirror of the dashboard model filters; null/empty filters match everything. */
    private boolean matchesFilters(JSONObject m, JSONObject f) throws JSONException {
        if (f == null) return true;
        String provider = f.optString("provider", "");
        if (!provider.isEmpty() && !provider.equals(m.optString("provider"))) return false;
        String kind = f.optString("kind", "");
        if (!kind.isEmpty() && !"all".equals(kind) && !kind.equals(m.optString("kind"))) return false;
        for (String flag : new String[]{"enabled", "hidden", "favorite"}) {
            if (f.has(flag) && f.opt(flag) instanceof Boolean && f.optBoolean(flag) != m.optBoolean(flag)) return false;
        }
        String query = f.optString("query", "").trim().toLowerCase(Locale.ROOT);
        if (!query.isEmpty()) {
            String hay = (m.optString("id", "") + " " + m.optString("alias", "") + " " + m.optString("uid", "")).toLowerCase(Locale.ROOT);
            if (!hay.contains(query)) return false;
        }
        String cap = f.optString("capability", "");
        if (cap.isEmpty() || "all".equals(cap)) return true;
        JSONObject caps = m.optJSONObject("caps");
        JSONObject test = m.optJSONObject("test");
        JSONObject chat = test == null ? null : test.optJSONObject("chat");
        boolean okChat = chat != null && chat.optBoolean("ok", false);
        boolean failChat = chat != null && chat.has("ok") && !chat.optBoolean("ok", true);
        if ("healthy".equals(cap) || "passed".equals(cap)) return okChat;
        if ("failed".equals(cap)) return failChat;
        if ("untested".equals(cap)) return chat == null;
        if (caps == null) return false;
        if ("image".equals(cap)) return "yes".equals(caps.optString("image"));
        if ("noImage".equals(cap)) return "no".equals(caps.optString("image"));
        if ("tools".equals(cap)) return "yes".equals(caps.optString("tools"));
        if ("noTools".equals(cap)) return "no".equals(caps.optString("tools"));
        if ("stream".equals(cap)) return "yes".equals(caps.optString("stream"));
        if ("noStream".equals(cap)) return "no".equals(caps.optString("stream"));
        if ("audio".equals(cap)) return "yes".equals(caps.optString("audio"));
        if ("video".equals(cap)) return "yes".equals(caps.optString("video"));
        if ("reasoning".equals(cap)) return "yes".equals(caps.optString("reasoning"));
        return true;
    }

    public void resetCooldowns(String uid) throws JSONException {
        synchronized (lock) {
            JSONObject models = root.getJSONObject("models");
            if (uid != null && !uid.isEmpty()) {
                JSONObject m = models.optJSONObject(uid);
                if (m != null) m.put("cool", emptyCool());
            } else {
                Iterator<String> it = models.keys();
                while (it.hasNext()) {
                    JSONObject m = models.optJSONObject(it.next());
                    if (m != null) m.put("cool", emptyCool());
                }
            }
            dirty = true;
        }
    }

    public static JSONObject emptyCool() throws JSONException {
        JSONObject c = new JSONObject();
        c.put("until", 0);
        c.put("fails", 0);
        c.put("err", "");
        return c;
    }

    private void pruneCombosLocked() throws JSONException {
        JSONArray combos = root.getJSONArray("combos");
        JSONObject models = root.getJSONObject("models");
        for (int i = 0; i < combos.length(); i++) {
            JSONObject c = combos.optJSONObject(i);
            if (c == null) continue;
            JSONArray steps = c.optJSONArray("steps");
            JSONArray keep = new JSONArray();
            if (steps != null) for (int j = 0; j < steps.length(); j++) {
                String u = steps.optString(j, "");
                if (models.has(u)) keep.put(u);
            }
            c.put("steps", keep);
        }
    }

    // ------------------------------------------------------------ Claude Code discovery aliases

    /**
     * The "claude/&lt;provider&gt;/&lt;id&gt;" mirror that lets non-Claude models pass Claude Code's
     * discovery filter (the /model picker only lists ids starting with claude/anthropic).
     * Returns null when aliasing is off, or when the id is already a real Claude-style name
     * that must never be wrapped.
     */
    public String aliasFor(JSONObject m) throws JSONException {
        if (m == null) return null;
        String id = m.optString("id", "");
        // Claude Code's discovery filter already accepts any claude*/anthropic* id, so real
        // Claude-style names must never be wrapped — wrapping them would only mangle them.
        if (id.startsWith("claude") || id.startsWith("anthropic")) return null;
        if (!ccAliasEnabled(m)) return null;
        return "claude/" + m.optString("provider", "") + "/" + id;
    }

    /** Combo mirror: "claude/combo/&lt;combo id&gt;". Gated by the global toggle only. */
    public String comboAlias(JSONObject c) throws JSONException {
        if (c == null) return null;
        synchronized (lock) {
            if (!root.getJSONObject("settings").optBoolean("ccAliases", true)) return null;
        }
        return "claude/combo/" + c.optString("id", "");
    }

    /** Three-level gate, most specific wins: model -> provider -> global setting. */
    private boolean ccAliasEnabled(JSONObject m) throws JSONException {
        synchronized (lock) {
            if (m.has("ccAlias")) return m.optBoolean("ccAlias");
            JSONObject p = providerLocked(m.optString("provider", ""));
            if (p != null && p.has("ccAlias")) return p.optBoolean("ccAlias");
            return root.getJSONObject("settings").optBoolean("ccAliases", true);
        }
    }

    /**
     * Reverse mapping for discovery aliases: model uid, "combo:&lt;id&gt;", or null.
     * Deliberately ignores the on/off toggles — a client that already knows an alias must keep
     * working after the toggle flips, and the alias never reaches the provider (resolution
     * returns the original model object, whose id is what Upstream sends).
     * A model match wins over a combo match when both could parse.
     */
    public String unalias(String name) throws JSONException {
        if (name == null || !name.startsWith("claude/")) return null;
        String rest = name.substring("claude/".length());
        if (rest.isEmpty()) return null;
        synchronized (lock) {
            int slash = rest.indexOf('/');
            if (slash > 0 && slash < rest.length() - 1) {
                String uid = rest.substring(0, slash) + "::" + rest.substring(slash + 1);
                if (root.getJSONObject("models").has(uid)) return uid;
            }
            if (rest.startsWith("combo/")) {
                String cid = rest.substring("combo/".length());
                JSONArray combos = root.getJSONArray("combos");
                for (int i = 0; i < combos.length(); i++) {
                    JSONObject c = combos.optJSONObject(i);
                    if (c != null && !cid.isEmpty() && cid.equals(c.optString("id"))) return "combo:" + cid;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------ providers / combos

    public JSONObject upsertProvider(JSONObject b) throws JSONException {
        synchronized (lock) {
            JSONArray arr = root.getJSONArray("providers");
            String id = b.optString("id", "");
            JSONObject p = null;
            if (!id.isEmpty()) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject x = arr.optJSONObject(i);
                    if (x != null && id.equals(x.optString("id"))) { p = x; break; }
                }
            }
            if (p == null) {
                // Editing must never create a duplicate: adopt an existing provider with the
                // same endpoint (or the same name) instead of appending a second copy.
                String wanted = Util.trimU(b.optString("baseUrl", ""));
                String wantedName = b.optString("name", "").trim();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject x = arr.optJSONObject(i);
                    if (x == null) continue;
                    boolean sameUrl = !wanted.isEmpty() && wanted.equals(Util.trimU(x.optString("baseUrl", "")));
                    boolean sameName = !wantedName.isEmpty() && wantedName.equals(x.optString("name", "").trim());
                    if (sameUrl || sameName) { p = x; break; }
                }
            }
            if (p == null) {
                p = new JSONObject();
                String name = b.optString("name", "مزود");
                // Clean, stable, unique ids: they appear inside Claude Code discovery aliases.
                p.put("id", uniqueProviderId(name));
                p.put("headers", new JSONObject());
                p.put("enabled", true);
                arr.put(p);
            }
            p.put("name", b.optString("name", p.optString("name", "مزود")).trim().substring(0, Math.min(60, b.optString("name", p.optString("name", "مزود")).trim().length())));
            String type = "anthropic".equals(b.optString("type")) ? "anthropic" : "openai";
            p.put("type", type);
            p.put("baseUrl", Util.trimU(b.optString("baseUrl", p.optString("baseUrl", ""))));
            String auth = b.optString("auth", "");
            if (!"bearer".equals(auth) && !"x-api-key".equals(auth) && !"none".equals(auth)) {
                auth = "anthropic".equals(type) ? "x-api-key" : "bearer";
            }
            p.put("auth", auth);
            if (b.optBoolean("clearKey", false)) setApiKey(p, "");
            else if (b.has("apiKey") && !b.optString("apiKey", "").trim().isEmpty()) setApiKey(p, b.optString("apiKey"));
            p.put("rpm", Util.num(b.opt("rpm"), 0, 100000, p.optInt("rpm", 0)));
            p.put("concurrency", Util.numInt(b.opt("concurrency"), 1, 32, p.optInt("concurrency", 4)));
            if (b.has("headers")) {
                Object h = b.opt("headers");
                if (h instanceof String) {
                    String s = ((String) h).trim();
                    if (s.isEmpty()) p.put("headers", new JSONObject());
                    else {
                        try { p.put("headers", new JSONObject(s)); }
                        catch (JSONException e) { throw new JSONException("خانة Headers ليست JSON صحيحاً"); }
                    }
                } else if (h instanceof JSONObject) p.put("headers", new JSONObject(h.toString()));
            }
            if (b.has("modelsPath")) p.put("modelsPath", Util.pathWithSlash(b.optString("modelsPath")));
            if (b.has("chatPath")) p.put("chatPath", Util.pathWithSlash(b.optString("chatPath")));
            if (b.has("messagesPath")) p.put("messagesPath", Util.pathWithSlash(b.optString("messagesPath")));
            if (b.has("allowInsecure")) p.put("allowInsecure", b.optBoolean("allowInsecure"));
            if (b.has("enabled")) p.put("enabled", b.optBoolean("enabled"));
            if (b.has("ccAlias")) {
                Object v = b.opt("ccAlias");
                if (v == null || v == JSONObject.NULL) p.remove("ccAlias");
                else p.put("ccAlias", Boolean.valueOf(String.valueOf(v)));
            }
            String base = p.optString("baseUrl", "");
            if (!base.isEmpty()) {
                if (!(base.startsWith("http://") || base.startsWith("https://"))) {
                    throw new JSONException("رابط المزود يجب أن يبدأ بـ http:// أو https://");
                }
                if (base.startsWith("http://") && !p.optBoolean("allowInsecure", false) && !isLoopbackUrl(base)) {
                    throw new JSONException("المزود الخارجي يحتاج HTTPS. فعّل \"السماح بـ HTTP غير آمن\" فقط لشبكة محلية موثوقة.");
                }
            }
            dirty = true;
            return p;
        }
    }

    private static boolean isLoopbackUrl(String base) {
        try {
            return Util.isLoopbackHost(new java.net.URI(base).getHost());
        } catch (Exception e) {
            return false;
        }
    }

    /** Clean, unique provider id derived from the name: "My Prov" -> "my-prov", then "my-prov-2", ... */
    private String uniqueProviderId(String name) throws JSONException {
        String base = Util.slug(name);
        JSONArray arr = root.getJSONArray("providers");
        String cand = base;
        for (int n = 2; ; n++) {
            boolean taken = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject x = arr.optJSONObject(i);
                if (x != null && cand.equals(x.optString("id"))) { taken = true; break; }
            }
            if (!taken) return cand;
            cand = base + "-" + n;
        }
    }

    /** Stores the outcome of a real connectivity/authentication test for the provider card. */
    public void setProviderTest(String id, JSONObject result) throws JSONException {
        synchronized (lock) {
            JSONObject p = providerLocked(id);
            if (p == null) return;
            p.put("lastTest", result == null ? new JSONObject() : new JSONObject(result.toString()));
            dirty = true;
        }
    }

    /** Stores the outcome of the last catalog sync (time, counts, connection state, error). */
    public void setProviderSync(String id, JSONObject result) throws JSONException {
        synchronized (lock) {
            JSONObject p = providerLocked(id);
            if (p == null) return;
            p.put("lastSync", result == null ? new JSONObject() : new JSONObject(result.toString()));
            dirty = true;
        }
    }

    /** Number of catalog models currently stored for one provider. */
    public int discoveredCount(String providerId) throws JSONException {
        synchronized (lock) {
            int n = 0;
            JSONObject models = root.getJSONObject("models");
            Iterator<String> it = models.keys();
            while (it.hasNext()) {
                JSONObject m = models.optJSONObject(it.next());
                if (m != null && providerId.equals(m.optString("provider"))) n++;
            }
            return n;
        }
    }

    private JSONObject providerLocked(String id) {
        JSONArray arr = root.optJSONArray("providers");
        if (arr == null) return null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.optJSONObject(i);
            if (p != null && id != null && id.equals(p.optString("id"))) return p;
        }
        return null;
    }

    public boolean providerEnabled(String id) {
        synchronized (lock) {
            JSONObject p = providerLocked(id);
            return p == null || p.optBoolean("enabled", true);
        }
    }

    public boolean deleteProvider(String id) throws JSONException {
        synchronized (lock) {
            JSONArray arr = root.getJSONArray("providers");
            JSONArray keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p = arr.optJSONObject(i);
                if (p != null && !id.equals(p.optString("id"))) keep.put(p);
            }
            root.put("providers", keep);
            JSONObject models = root.getJSONObject("models");
            List<String> drop = new ArrayList<>();
            Iterator<String> it = models.keys();
            while (it.hasNext()) {
                String u = it.next();
                JSONObject m = models.optJSONObject(u);
                if (m != null && id.equals(m.optString("provider"))) drop.add(u);
            }
            for (String u : drop) models.remove(u);
            pruneCombosLocked();
            sanitizeSelectionsLocked();
            dirty = true;
            return true;
        }
    }

    public JSONObject upsertCombo(JSONObject b) throws JSONException {
        synchronized (lock) {
            String name = b.optString("name", "").trim();
            if (name.isEmpty()) throw new JSONException("اسم المسار مطلوب");
            if (name.length() > 40) name = name.substring(0, 40);
            JSONArray stepsIn = b.optJSONArray("steps");
            JSONArray steps = new JSONArray();
            JSONObject models = root.getJSONObject("models");
            if (stepsIn != null) for (int i = 0; i < stepsIn.length(); i++) {
                String u = stepsIn.optString(i, "");
                if (models.has(u)) steps.put(u);
            }
            if (steps.length() == 0) throw new JSONException("أضف نموذجاً واحداً على الأقل");
            JSONArray arr = root.getJSONArray("combos");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject c = arr.optJSONObject(i);
                if (c != null && name.equals(c.optString("name")) && !c.optString("id").equals(b.optString("id"))) {
                    throw new JSONException("اسم مكرر");
                }
            }
            JSONObject c = null;
            String id = b.optString("id", "");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject x = arr.optJSONObject(i);
                if (x != null && id.equals(x.optString("id"))) { c = x; break; }
            }
            if (c == null) {
                c = new JSONObject();
                c.put("id", Util.slug(name) + "-" + Integer.toString((int) (Math.random() * 46656), 36));
                arr.put(c);
            }
            c.put("name", name);
            String strategy = b.optString("strategy", "");
            if (!"random_fallback".equals(strategy) && !"round_robin".equals(strategy)) strategy = "priority_sequential";
            c.put("strategy", strategy);
            c.remove("rr");
            c.put("steps", steps);
            dirty = true;
            return c;
        }
    }

    public boolean deleteCombo(String id) throws JSONException {
        synchronized (lock) {
            JSONArray arr = root.getJSONArray("combos");
            JSONArray keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject c = arr.optJSONObject(i);
                if (c != null && !id.equals(c.optString("id"))) keep.put(c);
            }
            root.put("combos", keep);
            sanitizeSelectionsLocked();
            dirty = true;
            return true;
        }
    }

    // ------------------------------------------------------------ settings / prompt

    public JSONObject applySettings(JSONObject n) throws JSONException {
        if (n == null) n = new JSONObject();
        synchronized (lock) {
            JSONObject s = root.getJSONObject("settings");
            if (n.has("defaultModel")) s.put("defaultModel", selOk(n.optString("defaultModel")));
            if (n.has("fallbackModel")) s.put("fallbackModel", selOk(n.optString("fallbackModel")));
            JSONObject nm = n.optJSONObject("map");
            if (nm != null) {
                JSONObject map = s.getJSONObject("map");
                for (String k : new String[]{"haiku", "sonnet", "opus"}) {
                    if (nm.has(k)) map.put(k, selOk(nm.optString(k)));
                }
            }
            if (n.has("maxTokensCap")) s.put("maxTokensCap", Util.numInt(n.opt("maxTokensCap"), 256, 200000, 16384));
            if (n.has("temperature")) s.put("temperature", n.optString("temperature", "").isEmpty() ? "" : Util.num(n.opt("temperature"), 0, 2, 0));
            if (n.has("topP")) s.put("topP", n.optString("topP", "").isEmpty() ? "" : Util.num(n.opt("topP"), 0, 1, 0));
            if (n.has("timeoutSec")) s.put("timeoutSec", Util.numInt(n.opt("timeoutSec"), 10, 900, 180));
            if (n.has("streamIdleSec")) s.put("streamIdleSec", Util.numInt(n.opt("streamIdleSec"), 20, 900, 120));
            if (n.has("retries")) s.put("retries", Util.numInt(n.opt("retries"), 0, 5, 1));
            if (n.has("dailyBudgetUsd")) s.put("dailyBudgetUsd", Util.num(n.opt("dailyBudgetUsd"), 0, 100000, 0));
            if (n.has("syncIntervalMin")) s.put("syncIntervalMin", Util.numInt(n.opt("syncIntervalMin"), 0, 10080, 0));
            for (String k : new String[]{"emulateTools", "stripImages", "stripThink", "corsOpen", "wakeLock", "ccAliases"}) {
                if (n.has(k)) s.put(k, n.optBoolean(k));
            }
            if (n.has("safeguardMode")) {
                String m = n.optString("safeguardMode");
                if ("classifier".equals(m) || "allow".equals(m) || "unsupported".equals(m)) s.put("safeguardMode", m);
            }
            if (n.has("classifierModel")) {
                String cm = n.optString("classifierModel");
                s.put("classifierModel", root.getJSONObject("models").has(cm) ? cm : "");
            }
            if (n.has("accessKey") && !n.optString("accessKey", "").trim().isEmpty()) setAccessKey(n.optString("accessKey").trim());
            if (n.optBoolean("clearAccessKey", false)) setAccessKey("");
            if (n.has("port")) s.put("port", Util.numInt(n.opt("port"), 1024, 65535, 4000));
            autoDefaultLocked();
            dirty = true;
            return publicStateLocked(false, 0, port(), 0);
        }
    }

    public JSONObject setPrompt(JSONObject b) throws JSONException {
        if (b == null || b.optJSONArray("items") == null || b.getJSONArray("items").length() == 0) {
            throw new JSONException("invalid prompt");
        }
        synchronized (lock) {
            JSONObject p = new JSONObject();
            p.put("enabled", b.optBoolean("enabled"));
            String mode = b.optString("mode");
            p.put("mode", "prepend".equals(mode) || "replace".equals(mode) ? mode : "append");
            String active = b.optString("active");
            JSONArray items = new JSONArray();
            JSONArray src = b.getJSONArray("items");
            for (int i = 0; i < src.length(); i++) {
                JSONObject it = src.optJSONObject(i);
                if (it == null) continue;
                JSONObject o = new JSONObject();
                String id = it.optString("id", "p" + i);
                o.put("id", id);
                o.put("name", it.optString("name", "برومبت"));
                o.put("text", it.optString("text", ""));
                items.put(o);
            }
            if (items.length() == 0) throw new JSONException("invalid prompt");
            boolean found = false;
            for (int i = 0; i < items.length(); i++) if (active.equals(items.getJSONObject(i).optString("id"))) found = true;
            p.put("items", items);
            p.put("active", found ? active : items.getJSONObject(0).optString("id"));
            root.put("prompt", p);
            dirty = true;
            return p;
        }
    }

    public void autoDefault() throws JSONException {
        synchronized (lock) {
            autoDefaultLocked();
            if (dirty) saveLocked();
        }
    }

    private void autoDefaultLocked() throws JSONException {
        JSONObject s = root.getJSONObject("settings");
        if (resolveSelectionLocked(s.optString("defaultModel")) != null) return;
        JSONObject models = root.getJSONObject("models");
        Iterator<String> it = models.keys();
        while (it.hasNext()) {
            JSONObject m = models.optJSONObject(it.next());
            if (m != null && m.optBoolean("enabled") && "chat".equals(m.optString("kind"))) {
                s.put("defaultModel", m.optString("uid"));
                dirty = true;
                return;
            }
        }
    }

    public String selOk(String v) throws JSONException {
        synchronized (lock) { return resolveSelectionLocked(v) != null ? v : ""; }
    }

    private JSONObject resolveSelectionLocked(String sel) throws JSONException {
        if (sel == null || sel.isEmpty()) return null;
        if (sel.startsWith("c:")) {
            String id = sel.substring(2);
            JSONArray combos = root.getJSONArray("combos");
            for (int i = 0; i < combos.length(); i++) {
                JSONObject c = combos.optJSONObject(i);
                if (c != null && id.equals(c.optString("id"))) {
                    JSONObject o = new JSONObject();
                    o.put("combo", c);
                    return o;
                }
            }
            return null;
        }
        JSONObject m = root.getJSONObject("models").optJSONObject(sel);
        if (m == null) return null;
        JSONObject o = new JSONObject();
        o.put("model", m);
        return o;
    }

    public JSONObject resolveSelection(String sel) throws JSONException {
        synchronized (lock) { return resolveSelectionLocked(sel); }
    }

    private void sanitizeSelectionsLocked() throws JSONException {
        JSONObject s = root.getJSONObject("settings");
        s.put("defaultModel", selOk(s.optString("defaultModel")));
        s.put("fallbackModel", selOk(s.optString("fallbackModel")));
        JSONObject map = s.getJSONObject("map");
        for (String k : new String[]{"haiku", "sonnet", "opus"}) map.put(k, selOk(map.optString(k)));
    }

    // ------------------------------------------------------------ stats

    public void rollDay() throws JSONException {
        synchronized (lock) {
            JSONObject st = root.getJSONObject("stats");
            String d = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new Date());
            if (!d.equals(st.optString("day", ""))) {
                st.put("day", d);
                st.put("dayCost", 0);
            }
        }
    }

    public boolean overBudget() throws JSONException {
        synchronized (lock) {
            rollDayLocked();
            double b = root.getJSONObject("settings").optDouble("dailyBudgetUsd", 0);
            return b > 0 && root.getJSONObject("stats").optDouble("dayCost", 0) >= b;
        }
    }

    private void rollDayLocked() throws JSONException {
        JSONObject st = root.getJSONObject("stats");
        String d = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new Date());
        if (!d.equals(st.optString("day", ""))) {
            st.put("day", d);
            st.put("dayCost", 0);
        }
    }

    public double usage(JSONObject m, int inTok, int outTok, boolean failed) throws JSONException {
        synchronized (lock) {
            rollDayLocked();
            JSONObject st = root.getJSONObject("stats");
            st.put("requests", st.optInt("requests", 0) + 1);
            if (failed) st.put("errors", st.optInt("errors", 0) + 1);
            st.put("inTok", st.optLong("inTok", 0) + Math.max(0, inTok));
            st.put("outTok", st.optLong("outTok", 0) + Math.max(0, outTok));
            double cost = 0;
            if (m != null) {
                JSONObject price = m.optJSONObject("price");
                double pin = price == null ? 0 : price.optDouble("in", 0);
                double pout = price == null ? 0 : price.optDouble("out", 0);
                cost = (Math.max(0, inTok) * pin + Math.max(0, outTok) * pout) / 1_000_000d;
                JSONObject by = st.optJSONObject("byModel");
                if (by == null) { by = new JSONObject(); st.put("byModel", by); }
                String uid = m.optString("uid", "");
                JSONObject b = by.optJSONObject(uid);
                if (b == null) {
                    b = new JSONObject();
                    b.put("n", 0); b.put("i", 0); b.put("o", 0); b.put("c", 0);
                    by.put(uid, b);
                }
                b.put("n", b.optInt("n") + 1);
                b.put("i", b.optLong("i") + Math.max(0, inTok));
                b.put("o", b.optLong("o") + Math.max(0, outTok));
                b.put("c", b.optDouble("c", 0) + cost);
            }
            st.put("cost", st.optDouble("cost", 0) + cost);
            st.put("dayCost", st.optDouble("dayCost", 0) + cost);
            dirty = true;
            saveLocked();
            return cost;
        }
    }

    public void resetStats() throws JSONException {
        synchronized (lock) {
            root.put("stats", defaults().getJSONObject("stats"));
            dirty = true;
        }
    }

    // ------------------------------------------------------------ export / import

    public JSONObject publicState(boolean running, long uptimeSec, int port) throws JSONException {
        synchronized (lock) { return publicStateLocked(running, uptimeSec, port, 0); }
    }

    private JSONObject publicStateLocked(boolean running, long uptimeSec, int port, long startedAt) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("version", Util.VERSION);
        o.put("port", port);
        o.put("running", running);
        o.put("uptimeSec", uptimeSec);
        o.put("now", System.currentTimeMillis());
        o.put("baseUrl", "http://127.0.0.1:" + port);
        o.put("persistencePending", dirty);
        o.put("configHealth", health());

        JSONArray provs = new JSONArray();
        JSONArray src = root.getJSONArray("providers");
        for (int i = 0; i < src.length(); i++) {
            JSONObject p = src.optJSONObject(i);
            if (p == null) continue;
            JSONObject c = new JSONObject(p.toString());
            c.remove("apiKeyEnc");
            c.remove("apiKey");
            boolean has = !p.optString("apiKeyEnc", "").isEmpty();
            c.put("hasKey", has);
            c.put("keyHint", has ? keyHint(p) : "");
            provs.put(c);
        }
        o.put("providers", provs);
        o.put("models", copyArray(modelsArrayLocked()));
        o.put("combos", new JSONArray(root.getJSONArray("combos").toString()));
        o.put("prompt", new JSONObject(root.getJSONObject("prompt").toString()));

        JSONObject s = new JSONObject(root.getJSONObject("settings").toString());
        s.remove("accessKeyEnc");
        s.put("accessKeySet", !root.getJSONObject("settings").optString("accessKeyEnc", "").isEmpty());
        o.put("settings", s);
        o.put("stats", new JSONObject(root.getJSONObject("stats").toString()));
        o.put("status", new JSONObject().put("running", running).put("port", port).put("uptimeSec", uptimeSec).put("startedAt", startedAt));
        return o;
    }

    private JSONArray modelsArrayLocked() throws JSONException {
        JSONArray a = new JSONArray();
        JSONObject models = root.getJSONObject("models");
        List<String> keys = new ArrayList<>();
        Iterator<String> it = models.keys();
        while (it.hasNext()) keys.add(it.next());
        java.util.Collections.sort(keys);
        for (String k : keys) {
            JSONObject m = models.optJSONObject(k);
            if (m != null) {
                JSONObject copy = new JSONObject(m.toString());
                copy.put("health", Util.modelHealth(m, System.currentTimeMillis()));
                a.put(copy);
            }
        }
        return a;
    }

    private static JSONArray copyArray(JSONArray a) throws JSONException {
        return new JSONArray(a.toString());
    }

    public JSONArray modelRows() throws JSONException {
        synchronized (lock) {
            JSONArray rows = new JSONArray();
            JSONObject models = root.getJSONObject("models");
            Iterator<String> it = models.keys();
            while (it.hasNext()) {
                JSONObject m = models.optJSONObject(it.next());
                if (m == null) continue;
                JSONObject test = m.optJSONObject("test");
                JSONObject chat = test == null ? null : test.optJSONObject("chat");
                JSONObject tools = test == null ? null : test.optJSONObject("tools");
                JSONObject vision = test == null ? null : test.optJSONObject("vision");
                JSONObject caps = m.optJSONObject("caps");
                JSONObject price = m.optJSONObject("price");
                JSONObject r = new JSONObject();
                r.put("provider", m.optString("provider"));
                r.put("id", m.optString("id"));
                r.put("alias", m.optString("alias", ""));
                r.put("kind", m.optString("kind", "chat"));
                r.put("enabled", m.optBoolean("enabled"));
                r.put("ctx", m.optLong("ctx", 0));
                r.put("price_in", price == null ? 0 : price.optDouble("in", 0));
                r.put("price_out", price == null ? 0 : price.optDouble("out", 0));
                r.put("chat_ok", chat == null || !chat.has("ok") ? "" : chat.optBoolean("ok"));
                r.put("chat_ms", chat == null ? "" : chat.optLong("ms", 0));
                r.put("tools_ok", tools == null || !tools.has("ok") ? "" : tools.optBoolean("ok"));
                r.put("vision_ok", vision == null || !vision.has("ok") ? "" : vision.optBoolean("ok"));
                r.put("text_cap", caps == null ? "unknown" : caps.optString("text", "unknown"));
                r.put("image_cap", caps == null ? "unknown" : caps.optString("image", "unknown"));
                r.put("tools_cap", caps == null ? "unknown" : caps.optString("tools", "unknown"));
                r.put("stream_cap", caps == null ? "unknown" : caps.optString("stream", "unknown"));
                r.put("error", Util.redact(chat == null ? "" : chat.optString("error", "")).length() > 120
                        ? Util.redact(chat.optString("error", "")).substring(0, 120)
                        : Util.redact(chat == null ? "" : chat.optString("error", "")));
                long at = test == null ? 0 : test.optLong("at", 0);
                r.put("tested_at", at > 0 ? new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).format(new Date(at)) : "");
                rows.put(r);
            }
            return rows;
        }
    }

    public String modelsCsv() throws JSONException {
        JSONArray rows = modelRows();
        StringBuilder sb = new StringBuilder("\ufeff");
        String[] cols = {"provider", "id", "alias", "kind", "enabled", "ctx", "price_in", "price_out",
                "chat_ok", "chat_ms", "tools_ok", "vision_ok", "text_cap", "image_cap", "tools_cap", "stream_cap", "error", "tested_at"};
        for (int i = 0; i < cols.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(cols[i]);
        }
        sb.append('\n');
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            for (int c = 0; c < cols.length; c++) {
                if (c > 0) sb.append(',');
                sb.append(Util.csvCell(r.opt(cols[c])));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    public JSONObject exportConfig(boolean withSecrets) throws JSONException {
        synchronized (lock) {
            JSONObject c = new JSONObject();
            c.put("version", 3);
            c.put("exportedAt", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).format(new Date()));
            JSONArray provs = new JSONArray();
            JSONArray src = root.getJSONArray("providers");
            for (int i = 0; i < src.length(); i++) {
                JSONObject p = src.optJSONObject(i);
                if (p == null) continue;
                JSONObject x = new JSONObject(p.toString());
                x.remove("apiKey");
                if (!withSecrets) x.remove("apiKeyEnc");
                provs.put(x);
            }
            c.put("providers", provs);
            c.put("models", modelsArrayLocked());
            c.put("combos", new JSONArray(root.getJSONArray("combos").toString()));
            JSONObject s = new JSONObject(root.getJSONObject("settings").toString());
            if (!withSecrets) s.remove("accessKeyEnc");
            c.put("settings", s);
            c.put("prompt", new JSONObject(root.getJSONObject("prompt").toString()));
            c.put("stats", new JSONObject(root.getJSONObject("stats").toString()));
            return c;
        }
    }

    public void importConfig(JSONObject c) throws JSONException {
        if (c == null) return;
        if (c.optJSONObject("config") != null) c = c.getJSONObject("config");
        synchronized (lock) {
            JSONArray provs = c.optJSONArray("providers");
            if (provs != null) for (int i = 0; i < provs.length(); i++) {
                JSONObject ip = provs.optJSONObject(i);
                if (ip == null || ip.optString("id").isEmpty()) continue;
                JSONObject p = provider(ip.optString("id"));
                if (p == null) {
                    p = new JSONObject();
                    p.put("id", ip.optString("id"));
                    p.put("apiKeyEnc", "");
                    p.put("headers", new JSONObject());
                    root.getJSONArray("providers").put(p);
                }
                p.put("name", ip.optString("name", p.optString("name", "مزود")));
                p.put("type", "anthropic".equals(ip.optString("type")) ? "anthropic" : "openai");
                p.put("baseUrl", Util.trimU(ip.optString("baseUrl", p.optString("baseUrl", ""))));
                p.put("auth", ip.optString("auth", "bearer"));
                p.put("headers", ip.optJSONObject("headers") != null ? ip.getJSONObject("headers") : new JSONObject());
                p.put("rpm", Util.num(ip.opt("rpm"), 0, 100000, 0));
                p.put("concurrency", Util.numInt(ip.opt("concurrency"), 1, 32, 4));
                if (ip.has("modelsPath")) p.put("modelsPath", Util.pathWithSlash(ip.optString("modelsPath")));
                if (ip.has("chatPath")) p.put("chatPath", Util.pathWithSlash(ip.optString("chatPath")));
                if (ip.has("messagesPath")) p.put("messagesPath", Util.pathWithSlash(ip.optString("messagesPath")));
                if (ip.has("allowInsecure")) p.put("allowInsecure", ip.optBoolean("allowInsecure"));
                if (ip.has("apiKey") && !ip.optString("apiKey", "").isEmpty()) setApiKey(p, ip.optString("apiKey"));
                else if (ip.has("apiKeyEnc") && !ip.optString("apiKeyEnc", "").isEmpty()) {
                    try {
                        vault.decrypt(ip.optString("apiKeyEnc"));
                        p.put("apiKeyEnc", ip.optString("apiKeyEnc"));
                    } catch (Exception ignored) {
                        // Backup was encrypted with another device key: keep the existing key.
                    }
                }
            }
            Object mo = c.opt("models");
            JSONArray modelArr = null;
            if (mo instanceof JSONArray) modelArr = (JSONArray) mo;
            else if (mo instanceof JSONObject) {
                modelArr = new JSONArray();
                JSONObject mobj = (JSONObject) mo;
                Iterator<String> it = mobj.keys();
                while (it.hasNext()) modelArr.put(mobj.opt(it.next()));
            }
            if (modelArr != null) for (int i = 0; i < modelArr.length(); i++) {
                JSONObject im = modelArr.optJSONObject(i);
                if (im == null || im.optString("provider").isEmpty() || im.optString("id").isEmpty()) continue;
                String uid = im.optString("provider") + "::" + im.optString("id");
                JSONObject m = newModel(im.optString("provider"), im.optString("id"), null);
                Iterator<String> it = im.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if ("cool".equals(k) || "uid".equals(k)) continue;
                    m.put(k, im.opt(k));
                }
                m.put("uid", uid);
                m.put("cool", emptyCool());
                root.getJSONObject("models").put(uid, m);
            }
            JSONArray combos = c.optJSONArray("combos");
            if (combos != null) for (int i = 0; i < combos.length(); i++) {
                JSONObject ic = combos.optJSONObject(i);
                if (ic == null || ic.optString("id").isEmpty() || ic.optString("name").isEmpty()) continue;
                JSONObject existing = null;
                JSONArray arr = root.getJSONArray("combos");
                for (int j = 0; j < arr.length(); j++) {
                    JSONObject x = arr.optJSONObject(j);
                    if (x != null && ic.optString("id").equals(x.optString("id"))) { existing = x; break; }
                }
                if (existing == null) arr.put(new JSONObject(ic.toString()));
                else existing.put("name", ic.optString("name"));
                existing = existing == null ? arr.optJSONObject(arr.length() - 1) : existing;
                existing.put("strategy", ic.optString("strategy", "fallback"));
                existing.put("steps", ic.optJSONArray("steps") != null ? ic.getJSONArray("steps") : new JSONArray());
            }
            JSONObject settings = c.optJSONObject("settings");
            if (settings != null) {
                String keep = root.getJSONObject("settings").optString("accessKeyEnc", "");
                JSONObject incoming = new JSONObject(settings.toString());
                incoming.remove("accessKeyEnc");
                incoming.remove("accessKey");
                applySettingsInternal(incoming);
                if (settings.has("accessKeyEnc") && !settings.optString("accessKeyEnc").isEmpty()) {
                    try {
                        vault.decrypt(settings.optString("accessKeyEnc"));
                        root.getJSONObject("settings").put("accessKeyEnc", settings.optString("accessKeyEnc"));
                    } catch (Exception ignored) {
                        root.getJSONObject("settings").put("accessKeyEnc", keep);
                    }
                } else {
                    root.getJSONObject("settings").put("accessKeyEnc", keep);
                }
            }
            if (c.optJSONObject("prompt") != null && c.getJSONObject("prompt").optJSONArray("items") != null) {
                try { setPrompt(c.getJSONObject("prompt")); } catch (JSONException ignored) {}
            }
            pruneCombosLocked();
            autoDefaultLocked();
            dirty = true;
        }
    }

    private void applySettingsInternal(JSONObject incoming) throws JSONException {
        // applySettings() is synchronized; this helper runs inside the lock and mirrors its whitelist.
        JSONObject s = root.getJSONObject("settings");
        if (incoming.has("defaultModel")) s.put("defaultModel", selOk(incoming.optString("defaultModel")));
        if (incoming.has("fallbackModel")) s.put("fallbackModel", selOk(incoming.optString("fallbackModel")));
        JSONObject nm = incoming.optJSONObject("map");
        if (nm != null) {
            JSONObject map = s.getJSONObject("map");
            for (String k : new String[]{"haiku", "sonnet", "opus"}) if (nm.has(k)) map.put(k, selOk(nm.optString(k)));
        }
        if (incoming.has("maxTokensCap")) s.put("maxTokensCap", Util.numInt(incoming.opt("maxTokensCap"), 256, 200000, 16384));
        if (incoming.has("temperature")) s.put("temperature", incoming.optString("temperature", "").isEmpty() ? "" : Util.num(incoming.opt("temperature"), 0, 2, 0));
        if (incoming.has("topP")) s.put("topP", incoming.optString("topP", "").isEmpty() ? "" : Util.num(incoming.opt("topP"), 0, 1, 0));
        if (incoming.has("timeoutSec")) s.put("timeoutSec", Util.numInt(incoming.opt("timeoutSec"), 10, 900, 180));
        if (incoming.has("streamIdleSec")) s.put("streamIdleSec", Util.numInt(incoming.opt("streamIdleSec"), 20, 900, 120));
        if (incoming.has("retries")) s.put("retries", Util.numInt(incoming.opt("retries"), 0, 5, 1));
        if (incoming.has("dailyBudgetUsd")) s.put("dailyBudgetUsd", Util.num(incoming.opt("dailyBudgetUsd"), 0, 100000, 0));
        for (String k : new String[]{"emulateTools", "stripImages", "stripThink", "corsOpen", "wakeLock"}) {
            if (incoming.has(k)) s.put(k, incoming.optBoolean(k));
        }
        if (incoming.has("safeguardMode")) {
            String m = incoming.optString("safeguardMode");
            if ("classifier".equals(m) || "allow".equals(m) || "unsupported".equals(m)) s.put("safeguardMode", m);
        }
        if (incoming.has("classifierModel")) {
            String cm = incoming.optString("classifierModel");
            s.put("classifierModel", root.getJSONObject("models").has(cm) ? cm : "");
        }
        if (incoming.has("port")) s.put("port", Util.numInt(incoming.opt("port"), 1024, 65535, 4000));
    }

    public JSONObject diagnostics() throws JSONException {
        synchronized (lock) {
            JSONObject d = new JSONObject();
            d.put("version", Util.VERSION);
            d.put("generatedAt", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).format(new Date()));
            d.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
            d.put("java", System.getProperty("java.version"));
            d.put("port", port());
            JSONArray provs = new JSONArray();
            JSONArray src = root.getJSONArray("providers");
            for (int i = 0; i < src.length(); i++) {
                JSONObject p = src.optJSONObject(i);
                if (p == null) continue;
                JSONObject x = new JSONObject();
                x.put("id", p.optString("id"));
                x.put("name", p.optString("name"));
                x.put("type", p.optString("type"));
                x.put("baseUrl", p.optString("baseUrl"));
                x.put("hasKey", !p.optString("apiKeyEnc", "").isEmpty());
                x.put("rpm", p.optInt("rpm"));
                x.put("concurrency", p.optInt("concurrency"));
                provs.put(x);
            }
            d.put("providers", provs);
            JSONObject models = root.getJSONObject("models");
            int enabled = 0;
            JSONArray tests = new JSONArray();
            Iterator<String> it = models.keys();
            while (it.hasNext()) {
                JSONObject m = models.optJSONObject(it.next());
                if (m == null) continue;
                if (m.optBoolean("enabled")) enabled++;
                JSONObject t = m.optJSONObject("test");
                if (t != null && t.length() > 0) {
                    JSONObject x = new JSONObject();
                    x.put("uid", m.optString("uid"));
                    x.put("test", new JSONObject(t.toString()));
                    tests.put(x);
                }
            }
            d.put("models", models.length());
            d.put("enabledModels", enabled);
            d.put("testResults", tests);
            JSONObject s = root.getJSONObject("settings");
            JSONObject safe = new JSONObject();
            safe.put("maxTokensCap", s.optInt("maxTokensCap"));
            safe.put("timeoutSec", s.optInt("timeoutSec"));
            safe.put("streamIdleSec", s.optInt("streamIdleSec"));
            safe.put("retries", s.optInt("retries"));
            safe.put("safeguardMode", s.optString("safeguardMode"));
            safe.put("emulateTools", s.optBoolean("emulateTools"));
            safe.put("stripImages", s.optBoolean("stripImages"));
            safe.put("corsOpen", s.optBoolean("corsOpen"));
            safe.put("accessKeySet", !s.optString("accessKeyEnc", "").isEmpty());
            d.put("settings", safe);
            d.put("stats", new JSONObject(root.getJSONObject("stats").toString()));
            Runtime rt = Runtime.getRuntime();
            JSONObject mem = new JSONObject();
            mem.put("maxMb", rt.maxMemory() / 1_048_576);
            mem.put("totalMb", rt.totalMemory() / 1_048_576);
            mem.put("freeMb", rt.freeMemory() / 1_048_576);
            d.put("memory", mem);
            d.put("threads", Thread.activeCount());
            return d;
        }
    }
}

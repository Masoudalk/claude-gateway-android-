# تقرير المشروع — Claude Gateway for Android

## ملخص عربي

تم تحويل تطبيق `claude-gateway-v3.js` (الإصدار 3.1) إلى تطبيق أندرويد أصلي باسم **Claude Gateway** بلغة Java 17:
خادم HTTP محلي على `127.0.0.1`، محرّك تحويل بين Anthropic وOpenAI، لوحة عربية من 10 تبويبات، خدمة أمامية (Foreground Service)
مع إشعار وزر إيقاف، وتشفير مفاتيح المزودين عبر Android Keystore.

- ملف APK (debug موقّع): `dist/Claude-Gateway-3.1.0-debug.apk` — 126 KiB تقريباً.
- نسخة release مضغوطة بـ R8 (غير موقعة): 85 KiB تقريباً.
- الاختبارات: **32 اختباراً ناجحاً** (تحليل HTTP، الترجمة، الإعدادات، وتكامل عبر sockets حقيقية مع مزود وهمي).
- لا توجد أي اعتماديات وقت التشغيل خارج `org.json` المدمج في أندرويد.

---

## English details

### What was built

A native Android port of the Node.js single-file gateway. The UI remains HTML/CSS/JS (as required)
served by the Java server and shown in a WebView; everything else is Java.

```
app/src/main/java/com/claudegateway/core   pure Java gateway (no android.* imports)
app/src/main/java/com/claudegateway/app    Android layer (Activity, Service, Keystore, SAF bridge)
app/src/main/assets/dashboard.html         Arabic RTL dark dashboard (10 tabs, no CDN)
app/src/test/java                         32 JVM tests (incl. real-socket integration)
```

### Feature parity

| Area | Node original (v3.1) | Android port | Status |
| --- | --- | --- | --- |
| Local gateway | `127.0.0.1:4000` default | Same, configurable port | ✅ |
| `POST /v1/messages` | Anthropic API | Same, streaming + non-streaming | ✅ |
| `GET /v1/models` | Enabled models/combos | Same | ✅ |
| `POST /v1/messages/count_tokens` | Estimate | Same | ✅ |
| Dashboard `GET /` | 7 tabs | 10 tabs (adds Test, Log, Backup, Diagnostics) | ✅ (extended) |
| Provider presets | NVIDIA, OpenRouter, DeepSeek OAI/Anth, Groq, Together, Ollama, LM Studio, custom | Same 9 presets | ✅ |
| Provider protocols | OpenAI + Anthropic | Same, plus custom paths/headers/auth | ✅ |
| URL handling | No auto `/v1` append | Same | ✅ |
| Anthropic→OpenAI translation | Messages, system, tools, images, tool results | Same | ✅ |
| OpenAI→Anthropic response | Text, tool calls, usage, stop reason | Same | ✅ |
| SSE streaming | Incremental events | Same (`message_start` … `message_stop`) | ✅ |
| Tool emulation | `<tool_call>` fallback | Same, per-model `toolMode` auto/native/emulate/off | ✅ |
| Thinking strip | `ThinkFilter` | Same, chunk-boundary safe | ✅ |
| Retries | 408/425/429/5xx, configurable | Same | ✅ |
| Cooldowns | 401/403=600s, 404=900s, 429 backoff, exponential | Same | ✅ |
| Combos | fallback / round strategies | Same | ✅ |
| Prompt templates | append / prepend / replace | Same | ✅ |
| Model management | add, update, bulk, CSV/JSON export | Same | ✅ |
| Import/export | config, models, results, log | Same; keys are **never** exported | ⚠️ by design |
| Safeguards | classifier, fail-closed, `dangerous_tool_use` | Same contract (`evaluated/flagged`, `evaluated/not_flagged`, `unavailable`, `unsupported`) | ✅ |
| Access key | Optional API auth | Same (`x-api-key` / Bearer) | ✅ |
| Admin API | Token-protected | Same + loopback Host/Origin/Fetch-Site checks | ✅ (hardened) |
| Stats / daily budget / CORS toggle | Present | Same | ✅ |
| Tests (chat/tools/vision/stream) | Per model | Same | ✅ |
| Secrets at rest | Plain JSON (Node) | AES/GCM via Android Keystore, backup disabled | ✅ (stronger) |
| File I/O | Desktop filesystem | Storage Access Framework (SAF) in app; blob download in external browser | ✅ (adapted) |
| Foreground service | n/a (desktop process) | Foreground service, notification + stop action, wake lock option | ✅ (Android) |

### Verification performed

- `gradlew testDebugUnitTest` → 32/32 passing:
  - `HttpParserTest` (9): GET/query, Content-Length, chunked, ambiguous length rejected, oversized
    rejected, malformed header, missing Host, EOF, empty body.
  - `TranslateTest` (7): Anthropic→OpenAI blocks, raw mode, tool emulation, capability-based tool mode,
    emulated extraction (valid/unknown/truncated), think filter across chunks, native tool calls,
    SSE lifecycle.
  - `ConfigTest` (8): encrypted provider key, masking, export redaction, import merge keeps local key,
    access-key flag, model flags/price, reload persistence, CSV.
  - `IntegrationTest` (8): real loopback server + mocked upstream over real sockets → request
    translation, SSE streaming, `/v1/models`, token count, access-key enforcement (401/200),
    admin token enforcement and state without secrets, dashboard token injection, model add/update,
    404 and invalid JSON handling.
- `gradlew lint` → passing (0 errors).
- Dashboard manually exercised in the in-app browser against the real server: all 10 tabs render
  with no console errors; add/rename/delete provider (with confirm dialog), model enable toggle,
  combo creation, prompt save, settings save, diagnostics and export all verified live.
- Two bugs were found this way and fixed: a JS syntax error in the prompt tab, and
  `/api/model/add` not inserting the model (now uses `Config.addManualModel`, covered by a test).

### Build artifacts

| Artifact | Size | Notes |
| --- | --- | --- |
| `app-debug.apk` | 128,818 bytes (126 KiB) | Debug-signed, installable |
| `app-release-unsigned.apk` | 87,079 bytes (85 KiB) | R8 minified + resource shrunk |
| Source ZIP | see `dist/SHA256SUMS.txt` | Full project incl. Gradle wrapper |

APK size is measured from the actual artifacts, not estimated: the debug APK is small because the app
has no runtime dependencies beyond the Android framework.

### Honest limitations

1. **Debug-signed APK only.** A release APK needs your own keystore; the CI workflow signs it from
   repository secrets when provided.
2. **No physical device in this environment.** The app was built and unit/integration tested on the
   JVM; the WebView UI was verified in a Chromium browser against the real server. The Android
   Keystore (`AndroidVault`), foreground service and SAF pickers are compiled and linted but were not
   exercised on a real phone here.
3. **No real provider keys** were used. Upstream behavior is tested against a local mocked HTTP server,
   which is exactly the protocol boundary the gateway talks to.
4. **Keys are never exported**, even with `keys=1`. A backup restored on another phone requires
   re-entering provider keys (the Keystore key is non-exportable by design).
5. **Loopback only.** A desktop browser cannot reach the phone's gateway without `adb forward`
   (e.g. `adb forward tcp:4000 tcp:4000`). This matches the original's security model.
6. **`specialUse` foreground service type.** Distribution on Google Play would require declaring the
   use case; sideloading is unaffected.
7. **Port changes need a service restart** (stop from the notification, reopen the app), as the server
   binds once at start.
8. The dashboard is HTML in a WebView (per the brief), not a native widget UI. Predictive back is
   disabled so WebView history back keeps working.

### Security properties

- Binds `127.0.0.1` only; remote provider calls require HTTPS unless loopback or explicitly allowed.
- Admin surface: per-install random token, loopback `Host` required, cross-origin/cross-site rejected,
  JSON content-type required for POST.
- Provider/access keys encrypted with a non-exportable Keystore key; never in state, logs, or exports;
  backup and device transfer disabled.
- Request bodies limited (32 MiB), upstream responses capped, secrets redacted in errors/logs.

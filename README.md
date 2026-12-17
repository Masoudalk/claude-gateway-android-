# Claude Gateway Android

Native Android gateway that exposes an Anthropic-compatible API on `127.0.0.1` and routes it to
OpenAI-compatible or Anthropic-compatible providers. Source lives in `android/`.

What it does (v3.2.0):

- **Provider catalogs**: saving a provider (or its key) really connects and pulls the model list —
  pagination, metadata (context, modalities, pricing), dedupe, per-provider sync stats, manual
  refresh and optional periodic re-sync.
- **Claude Code integration**: `/v1/models` discovery aliases (`claude/<provider>/<id>`) so
  non-Claude models appear in Claude Code's `/model` picker; aliases are unwrapped before the
  provider sees the request; an in-app integration page renders copy-ready env blocks (keys never shown).
- **Explicit model resolution**: combo name → model id/alias → discovery alias → tier mapping
  (haiku/sonnet/opus, each independent) → default (only when no model is named). Unknown models
  fail loudly with `model_not_found`; nothing is silently rerouted.
- **Routing strategies per combo**: strict priority order, random fallback behind a fixed primary,
  or round-robin; attempts, reasons and the actually-executed model are logged and returned in
  `X-Gateway-Request-Id` / `X-Gateway-Routed-Via` headers.
- **Test Center**: persistent, stoppable, resumable sequential queue over real providers
  (text/tools/vision/stream + provider connectivity), classified failures, scope-aware bulk
  model management, JSON export. CI never touches real keys — it runs against mocks.
- **Durable state**: providers, keys (Keystore-encrypted), models, combos, tier maps, test results,
  queue progress, request history and the UI view (filters/sort/selection) all survive restarts.

## Layout

- `android/` — the complete Gradle project (Java 17, no runtime dependencies beyond the Android framework).
- `claude-gateway-android-3.1.0-github-ready.zip` and `.patches/` — the original upload-and-patch
  mechanism kept for history. It is no longer used by CI.

## Build and test

```bash
cd android
./gradlew testDebugUnitTest     # 119 JVM tests (unit + real-socket integration, mocked upstream)
./gradlew lint                 # 0 errors
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease      # R8, unsigned unless a keystore is supplied
```

The GitHub Actions workflow (`.github/workflows/android.yml`) runs all of the above, uploads both
APKs as CI artifacts, prints SHA-256 checksums and keeps the test reports. A `v*` tag publishes
only a signature-verified release APK and checksums, and fails closed unless the
`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` repository secrets are set.
Do not distribute CI debug APKs as upgrades: their signing key is temporary. CodeQL scans Java
on pushes, pull requests and a weekly schedule; Dependabot checks Gradle and Actions updates weekly.

## Use with Claude Code

```
ANTHROPIC_BASE_URL=http://127.0.0.1:4000
ANTHROPIC_API_KEY=any-text   # or the Access Key configured in Settings
```

Endpoints: `POST /v1/messages`, `POST /v1/messages/count_tokens`, `GET /v1/models`, `GET /` (dashboard).

Do not commit real API keys, keystores or personal configuration.

See `android/docs/REPORT.md` for the current status and known limitations.

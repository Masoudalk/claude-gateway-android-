# Claude Gateway Android

Native Android gateway that exposes an Anthropic-compatible API on `127.0.0.1` and routes it to
OpenAI-compatible or Anthropic-compatible providers. Source lives in `android/`.

## Layout

- `android/` — the complete Gradle project (Java 17, no runtime dependencies beyond the Android framework).
- `claude-gateway-android-3.1.0-github-ready.zip` and `.patches/` — the original upload-and-patch
  mechanism kept for history. It is no longer used by CI.

## Build and test

```bash
cd android
./gradlew testDebugUnitTest     # 62 JVM tests
./gradlew lint                 # 0 errors
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease      # R8, unsigned unless a keystore is supplied
```

The GitHub Actions workflow (`.github/workflows/android.yml`) runs all of the above, uploads both
APKs, prints SHA-256 checksums and keeps the test reports. A `v*` tag additionally publishes a
release when `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` secrets exist.

## Use with Claude Code

```
ANTHROPIC_BASE_URL=http://127.0.0.1:4000
ANTHROPIC_API_KEY=any-text   # or the Access Key configured in Settings
```

Endpoints: `POST /v1/messages`, `POST /v1/messages/count_tokens`, `GET /v1/models`, `GET /` (dashboard).

Do not commit real API keys, keystores or personal configuration.

See `android/docs/REPORT.md` for the current status and known limitations.

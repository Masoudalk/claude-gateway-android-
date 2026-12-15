# Claude Gateway (Android)

Native Android port of `claude-gateway-v3.js` (v3.1). A local Anthropic-compatible gateway that runs
entirely on the phone and routes Claude Code (or any Anthropic API client) to OpenAI-compatible or
Anthropic-compatible providers.

- Local HTTP server on `127.0.0.1` (default port 4000), loopback only.
- Arabic RTL dashboard served from the app itself (10 tabs), no CDN, no external assets.
- Provider keys encrypted at rest with the Android Keystore (AES/GCM), excluded from backups.
- Foreground service keeps the gateway alive with a notification and a stop action.
- Pure Java 17, no Kotlin, no Compose, no runtime dependencies beyond `org.json` (bundled by Android).

## Build

Requirements: JDK 17, Android SDK with platform 36 and build-tools 36.

```bash
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest     # JVM unit + integration tests
./gradlew lint assembleRelease  # release APK is minified and shrunk
```

`gradlew` is committed (Gradle 8.14 wrapper). `local.properties` is machine specific and not committed.

## Using it with Claude Code

1. Start the app; the gateway starts with it (foreground service).
2. In the dashboard, add a provider (API key, base URL), fetch its models, enable a model.
3. Point Claude Code at the gateway:

```
ANTHROPIC_BASE_URL=http://127.0.0.1:4000
ANTHROPIC_API_KEY=any-text     # set an Access Key in Settings if you want real auth
```

Endpoints served:

| Endpoint | Purpose |
| --- | --- |
| `POST /v1/messages` | Anthropic Messages API (streaming and non-streaming) |
| `GET /v1/models` | enabled models and combos |
| `POST /v1/messages/count_tokens` | token estimate |
| `GET /` | dashboard |

## Architecture

```
com.claudegateway.core   pure Java, no android.* imports (JVM-testable)
  GatewayServer  HTTP/1.1 server (ServerSocket, keep-alive, chunked, limits)
  HttpParser     request parsing and validation
  GatewayApp     routing: dashboard, admin API, /v1 API
  Gateway        target selection, retries, cooldowns, safeguards, streaming
  Translate      Anthropic <-> OpenAI messages, tools, SSE
  Upstream       provider HTTP calls, URL building, auth headers, RPM limits
  Config         JSON config, secrets boundary, import/export, diagnostics
  Admin          admin API and dashboard serving
  LogBook        in-memory request log
com.claudegateway.app    Android layer
  MainActivity   WebView shell + Storage Access Framework import/export bridge
  GatewayService foreground service, notification, wake lock
  AndroidVault   AES/GCM key in the Android Keystore
```

## Security notes

- The API and dashboard bind to `127.0.0.1` only.
- Admin endpoints require a per-install random token (embedded in the served dashboard), and reject
  non-loopback `Host`, cross-origin `Origin`, and cross-site `Sec-Fetch-Site`.
- Provider keys are encrypted with a non-exportable Keystore key; cloud backup and device transfer are
  disabled for app data.
- Remote providers must use HTTPS; plain HTTP is only allowed for loopback addresses unless the
  provider explicitly opts in to insecure HTTP.

## Tests

`app/src/test/java` contains JVM tests: HTTP parsing (malformed, oversized, chunked), translation
(tools, images, emulation, think filter, SSE), config (encryption, masking, export redaction, import
merge, reload) and end-to-end integration tests that run the real server against a mocked upstream
over real sockets.

## Limitations

See `docs/REPORT.md`. The original Node app's 7-tab dashboard is replaced by a 10-tab version; a few
capabilities of the Node app (e.g. `.env` and file paths of the desktop host) do not apply on Android.

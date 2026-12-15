# Claude Gateway for Android — status report

Last verified: full `clean testDebugUnitTest lint assembleDebug assembleRelease` passes locally
(62 JVM tests, 0 failures, lint 0 errors).

## 1. Problems found in the repository state

- Source existed only inside `claude-gateway-android-3.1.0-github-ready.zip`; the real code was
  produced by a 75 KB base64 patch applied inside CI, so nobody could review what ran.
- The CI workflow applied the patch but never verified the patched build beyond tests, and did not
  build a release APK or keep test reports.
- Config persistence could still lose user settings: any unreadable primary file was quarantined,
  and when the backup was also unreadable the app silently saved defaults over the user's data.
- There was no way to tell a first run from a corrupt file from a transient I/O failure.
- Requests did not record why a route moved to the next model; the log had no per-attempt error,
  no request type, no failed state.
- An authentication error silently fell through to the next model, hiding a bad key.
- Providers had no enabled state, no persisted connection test, and editing by URL/name could
  create duplicates.
- Models had no favorite/default/delete actions, and health was not classified.
- Capability tests were shallow: tools only checked that a tool call appeared, vision used a
  fixed red image (guessable), streaming only checked that some data arrived.

## 2. Files changed

Committed on branch `agent/durability-tracing-routing` (4 commits):

- `.github/workflows/android.yml` — builds from `android/` directly, debug + release, checksums,
  artifacts for APKs and test reports, tag release job.
- `android/app/src/main/java/com/claudegateway/core/Config.java` — load states, safe recovery,
  provider enabled/test, model flags, deletion, health.
- `android/app/src/main/java/com/claudegateway/core/Gateway.java` — route reasons, auth fail-fast,
  full tool-cycle test, random-color vision test, incremental stream test.
- `android/app/src/main/java/com/claudegateway/core/LogBook.java` — request type, live states,
  per-attempt errors, fallback reason, persisted history.
- `android/app/src/main/java/com/claudegateway/core/Admin.java` — `/api/config/recover`,
  `/api/provider/test`.
- `android/app/src/main/java/com/claudegateway/core/Util.java` — error classification, model health.
- `android/app/src/main/java/com/claudegateway/core/TestImages.java` — random color PNG.
- `android/app/src/main/java/com/claudegateway/core/GatewayApp.java` — gateway rejections logged.
- `android/app/src/main/assets/dashboard.html` — recovery banner, provider badges/tests/toggle,
  model health/favorite/default/delete/bulk, per-attempt reasons, request type and state.
- Tests: `ConfigTest`, `IntegrationTest`, `LogBookTest`, new `GatewayTest`.
- Docs: this report and the READMEs.

## 3. Features that actually work (verified)

- Durable config: atomic write (tmp + fsync + atomic move), `.bak` snapshot, corrupt file kept as
  `.corrupt-*`, explicit `firstRun/ok/recovered/corrupt/ioError` states, no automatic overwrite,
  recovery only from the dashboard with confirmation.
- Request tracing: requested vs effective model, provider, fallback flag and reason, attempt list
  with status/kind/error, request type, live state, errors count; history survives restart.
- Routing: strict user order (no round-robin), fallback with recorded reasons, auth errors stop the
  chain, partial streams are never restarted on another model.
- Providers: add/edit/delete, enable/disable, persisted connectivity/auth test with time and result,
  duplicate-free edits, key kept when the field is blank, no key exposure.
- Models: add/edit/delete, enable/disable, hide/show, favorite, explicit default, bulk actions,
  capability filters, health classification from recorded evidence only.
- Test Center: chat, tools (full cycle), vision (random color), stream (event count), provider
  connectivity; failures do not stop other tests.
- Claude Code compatibility: Anthropic error shape, stop reasons, usage, tool_use/tool_result
  round-trip, images, system prompts, SSE, token count, `/v1/models`.

## 4. Tests

62 tests, all passing: HttpParser 9, Translate 7, Config 23, LogBook 4, Gateway 4, Integration 15.
They cover persistence/restart/corruption/recovery/write failure, duplicate-free provider edits,
model lifecycle, routing order, fallback reasons, auth fail-fast, streaming (including a partial
stream that must not restart), tool calling, images, the Anthropic API surface and the request log.

## 5. CI

Workflow updated and validated by running the exact same commands locally. It has not run on
GitHub from this machine because the current session has no credentials to push.

## 6/7. APK links

- Debug APK: `dist/Claude-Gateway-3.1.0-debug.apk` (debug-signed, installable)
- Release APK: `dist/Claude-Gateway-3.1.0-release-unsigned.apk` (R8 + resource shrinking, unsigned;
  the tag workflow signs it when keystore secrets exist)

## 8. SHA-256

See `dist/SHA256SUMS.txt`.

## 9. Limitations that still need a real Android phone

- The APK was built and linted here but not installed on a device: Android Keystore, foreground
  service/notification, WebView, and SAF import/export need on-device verification.
- No real provider API keys were used; upstream behavior was tested against a local mock server.
- No push/CI run on GitHub was possible from this session; the workflow is ready and local CI is green.
- Release APK is unsigned until a keystore is supplied.

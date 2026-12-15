# Claude Gateway Android — 3.1.0

Private personal-use repository for the native Android gateway.

## Add the Android source

Upload this archive to the repository root with the exact filename:

`claude-gateway-android-3.1.0-github-ready.zip`

Use **Add file → Upload files**, then commit the upload to `main`.

The archive contains the complete Gradle project. The root GitHub Actions workflow extracts it in the runner, executes the tests and lint, then builds the debug APK.

## Get the APK

1. Open **Actions → Android CI**.
2. Open the latest successful run triggered by the source ZIP upload.
3. Download the `claude-gateway-debug` artifact.
4. Extract the downloaded artifact ZIP to get `app-debug.apk`.

## Local build

After extracting the source archive:

```bash
bash ./gradlew testDebugUnitTest lint assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

Do not commit real API keys, keystores, or personal local configuration files.


CI workflow trigger verified after Android SDK setup correction.

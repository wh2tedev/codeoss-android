# Code OSS for Android

Code OSS (VS Code) running on Android. The app hosts the official VS Code **web** workbench
(`gulp vscode-web-min-ci`) in a WebView, served by a small HTTP server on `127.0.0.1` inside the app.
A bundled extension (`android-fs`) exposes the device's files to the editor.

## Get the APK

Every push to `main` runs `.github/workflows/build-apk.yml`, which builds VS Code web, packs it into
the app, runs a server smoke test, builds the APK and attaches it to a GitHub Release (and as a workflow
artifact). Run it manually from the *Actions* tab to build another VS Code version (`vscode_ref`).

The first build takes a long time (VS Code compiles from scratch); later builds reuse a cache for the
same VS Code ref.

## Layout

- `android/app/src/main/java/dev/codeoss/android/`
  - `MainActivity` – WebView host.
  - `LocalServer` – loopback HTTP server: static files, extension files, file API.
  - `FileApi` – file operations confined to the root folder.
  - `IndexPage` – renders the workbench page and its configuration.
- `android/app/src/main/assets/ext/android-fs/` – extension that registers the `androidfs:` file system.
- `android/tools/assemble-assets.mjs` – copies the web build into the app assets.
- `android/tests/ServerSmokeTest.java` – plain-Java test of the server.

## Storage

By default the editor works in the app's own folder. Run **Android: Grant All Files Access** (or accept the
prompt on first launch) to browse any folder on the device.

## Security

A random secret is generated at each launch and required by the page and the API; the server only accepts
loopback Host headers and rejects paths that escape the root.

## Signing

Builds use `android/app/codeoss-dev.jks`, a **public** development key, so anyone can sign an APK that
updates yours. For real use set the secrets `CODEOSS_KEYSTORE_BASE64`, `CODEOSS_KEYSTORE_PASSWORD`,
`CODEOSS_KEY_ALIAS` and `CODEOSS_KEY_PASSWORD`.

## Limitations and status

- **Not tested on a device.** The server and file API pass the smoke test; the VS Code build, the Gradle
  build and the WebView behavior (including `*.localhost` webview origins and service workers) have not been run.
- There is **no integrated terminal**: VS Code web has none, and this app does not add one yet.
- The server stops when the app process is killed.
- Extensions come from Open VSX and must be web extensions.

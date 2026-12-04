# Code OSS for Android

The full VS Code server (Code OSS) running **on the device**, with its own Node.js and Python, shown in a
WebView. The app is written in Kotlin + Jetpack Compose.

```
Compose UI ── WebView ── http://127.0.0.1:18789 ── Node.js (VS Code server) ── extensions (Node)
                                                         └─ Python, git, ripgrep
```

## Get the APK

Every push to `main` runs `.github/workflows/build-apk.yml`: it builds the VS Code server, downloads the
Node.js/Python runtime from the Termux package repository, builds the APK and attaches it to a GitHub Release
(and as a workflow artifact). The first build is long; the server and runtime packages are cached afterwards.

## How it works

- `tools/prepare-server.mjs` – packs `gulp vscode-reh-web-linux-x64-min-ci` into `server.zip` (drops x86-64
  binaries, points webviews at `*.localhost:18789`, selects the Open VSX gallery, patches the CSP).
- `tools/fetch-runtime.py` – builds `runtime.zip` (Node.js, Python + pip, git, ripgrep, CA certificates) from
  Termux's aarch64 packages, following their dependencies.
- On first launch the app unpacks both zips into its private storage (`ServerService`, `Installer`) and starts
  `node server-main.js` as a child process (`NodeServer`) inside a foreground service.
- `NODE_OPTIONS=--require preload.js` makes Termux's Node report `linux` instead of `android`.
- Settings, extensions and logs live in `files/data/`, and survive updates.

## Why `targetSdk 28`

Since Android 10, apps that target 29 or higher cannot run programs they unpacked themselves. Node.js and
Python are exactly that, so the app targets 28 like Termux does. It installs fine, but **cannot be published
on Google Play**.

## Updates

On launch the app checks the latest GitHub Release (every 6 hours at most) and offers to download and install
it. All builds are signed with the same key and have a growing `versionCode`, so the new APK installs over the
old one and the app's data (projects settings, extensions, pip packages) is kept. The first time, Android asks
to allow this app to install apps. If you ever switch to a different signing key, uninstall once.

## Python

Python is on the `PATH` of the server and set as `python.defaultInterpreterPath`. Install a Python extension
from the Extensions view (Open VSX). Microsoft's Python and Pylance extensions are not on Open VSX; use one
that is, such as a Pyright-based extension. `pip` works for pure-Python packages; there is no compiler.

## Storage

The first project is the app's own folder. Allow file access when asked (or run the prompt again from the
system settings) to open any folder with File > Open Folder. The last project is reopened on launch.

## Signing

Builds use `android/app/codeoss-dev.jks`, a **public** development key. For real use set the secrets
`CODEOSS_KEYSTORE_BASE64`, `CODEOSS_KEYSTORE_PASSWORD`, `CODEOSS_KEY_ALIAS` and `CODEOSS_KEY_PASSWORD`.

## Status and limitations

- **Untested on a device.** Nothing here has been run on Android; expect to fix things on the first runs.
  If the editor fails to start, the app shows the server's last output.
- No integrated terminal yet: `node-pty` has to be compiled for Android.
- Native modules built for x86-64 are removed. File watching (`@parcel/watcher`) and others are unavailable until
  they are built for Android, so changes made outside the editor may not show until you refresh the Explorer.
- The APK is large (hundreds of MB): it carries the editor, Node.js and Python.
- Android 12+ can stop background processes. Keep the notification ("Code OSS is running") and, if the server
  gets killed, exclude the app from battery optimization.

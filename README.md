# Code OSS for Android

The full VS Code server (Code - OSS) running **on your phone**, with its own Node.js, Python, git and bash,
shown in a WebView. The app is written in Kotlin + Jetpack Compose. A GitHub Actions workflow builds the APK
and publishes it on every push.

```
Compose app ── WebView ── http://127.0.0.1:18789 ── Node.js (VS Code server) ── extensions (Node)
                                                         ├─ terminal: bash through a Python pty bridge
                                                         └─ Python, pip, git, ripgrep
```

> Not affiliated with Microsoft. Built from the open-source Code - OSS repository. See
> [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## Install and update

1. Download the `.apk` from the [Releases](../../releases) page (not from the workflow's artifact zip).
2. Open it and allow your browser or file manager to install apps when Android asks.
3. First launch unpacks Node.js, Python and the editor. It happens again after each update, and takes a while.

Requirements: an **arm64 device** (almost every phone from the last years) with **Android 8.0 or newer**.

**Updates:** on launch the app checks the latest release (at most every 6 hours) and offers to download and
install it. Your projects, settings, extensions and `pip` packages are kept. The first time, Android asks you to
let this app install apps. Updates only work between builds signed with the same key (see *Signing*).

## Using it

- **Folders.** Allow "all files access" when asked to open any project with *File > Open Folder*. Without it the
  editor only sees the app's own folder. The last project is reopened on launch.
- **Terminal.** `bash` with colours, a short prompt, and `ls`, `grep`, `sed`, `nano`, `less`, `git`, `python3`, `pip`,
  `node` and `npm`. Your own settings go in `~/.bashrc`; `~/.codeoss-bashrc` belongs to the app. `~` is the app's
  private home, not your projects folder.
- **Python.** Python 3.14 is the default interpreter. Microsoft's Python extension and Pylance are not on Open VSX;
  install an Open VSX Python extension from the Extensions view. `pip install` works. NumPy, SciPy, pandas,
  Pillow, cryptography, lxml, Matplotlib and a few more come already built. There is no compiler, so other
  packages with native code cannot be built on the device.
- **Virtual environments** must live in the app's private storage, because shared storage allows neither symbolic
  links nor running programs. Python from Termux has no `ensurepip`, so create them like this and use the
  bundled pip:

  ```
  python3 -m venv --without-pip --system-site-packages ~/venvs/myproject
  source ~/venvs/myproject/bin/activate
  pip install rich
  ```

## Versioning

[Semantic Versioning](https://semver.org): `MAJOR.MINOR.PATCH`, read from the file `VERSION`. While the major
number is 0, a new **minor** number means new features or changes in behaviour and a new **patch** number means
only fixes. Every change is described in [CHANGELOG.md](CHANGELOG.md).

Each push to `main` builds the APK and publishes a release tagged `vX.Y.Z+N`, where `N` is the workflow's run
number. It is also the app's `versionCode`, which only goes up, and that is what lets Android install a new build
over an old one. To release a new version: change `VERSION`, add a `## [X.Y.Z] - date` section to the changelog
(its text becomes the release notes) and push.

## How it works

- `android/tools/prepare-server.mjs` packs the VS Code server (`gulp vscode-reh-web-linux-x64-min`) into
  `server.zip`: it drops the x86-64 binaries, installs the terminal replacement, selects the Open VSX gallery
  and allows webviews on `*.localhost`.
- `android/tools/fetch-runtime.py` builds `runtime.zip` from Termux's aarch64 packages (Node.js, Python and the
  libraries above, git, ripgrep, bash and tools, CA certificates), following their dependencies. It keeps the
  license of every package.
- `android/tools/make-icon.py` builds the launcher icon from the Code - OSS logo of the checkout.
- The workflow also patches VS Code a little: Node on Android reports `android` as its platform, which VS Code does
  not know, so it is treated as Linux, and the terminal uses the DOM renderer.
- `node-pty` has no Android build. `android/tools/node-pty-shim.js` replaces it and gets a pseudo-terminal from
  Python's `pty` module (`pty-bridge.py`).
- On first launch the app unpacks both zips into its private storage and starts `node server-main.js` inside a
  foreground service. It listens on `127.0.0.1` only, with a random token generated on every start.
- Settings, extensions and logs live in `files/data/` and survive updates.

Repository layout: `android/app` (the app), `android/tools` (build scripts), `.github/workflows/build-apk.yml`
(CI), `VERSION`, `CHANGELOG.md`, `LICENSE`, `THIRD_PARTY_NOTICES.md`.

### Why `targetSdk 28`

Since Android 10, apps that target 29 or higher cannot run programs they unpacked themselves. Node.js and Python
are exactly that, so the app targets 28, like Termux does. It installs and runs fine, but **cannot be published
on Google Play**; releases on GitHub are the way to get it.

## Building

Push to GitHub: `.github/workflows/build-apk.yml` does everything (the first build is long,
much shorter once the server and runtime packages are cached). Run it by hand from the *Actions* tab to build a
different VS Code commit or tag. Building locally is not supported: it needs the VS Code build (Node, pnpm and a
long compile) and the Android SDK.

## Signing

Builds are signed with `android/app/codeoss-dev.jks`, a **development key that is public** (it is in this
repository, with its password). It gives every build the same signature so that updates install, but it proves
nothing about who made the APK: **anyone can build an APK signed with it that Android will accept as an update
of this app and that gets the app's data.** Use your own key for anything beyond trying the app:

```
keytool -genkeypair -v -keystore release.jks -alias codeoss -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 release.jks     # paste the output in the secret CODEOSS_KEYSTORE_BASE64
```

Add the repository secrets `CODEOSS_KEYSTORE_BASE64`, `CODEOSS_KEYSTORE_PASSWORD`, `CODEOSS_KEY_ALIAS` and
`CODEOSS_KEY_PASSWORD`. Keep the keystore and its passwords safe and private: if you lose them, nobody can
update the app any more. Android does not allow a different key over an installed app, so changing the key
(for example from the development key to yours) needs **one uninstall**; copy your projects out first.

## Security and privacy

- The server only accepts connections on `127.0.0.1` with the session token. Other apps on the device can reach
  that port but cannot use it without the token, which only this app knows.
- Workspace Trust is turned off: opening a folder lets its tasks and extensions run code, as in any editor
  without that feature. Only open projects you trust.
- "All files access" is requested only to open folders outside the app. The app declares no other sensitive
  permission, except installing its own updates.
- No telemetry. The network is used for: the update check (`api.github.com`, `github.com`), extensions
  (`open-vsx.org`) and whatever you run in the terminal.

## Known limitations

- Android 12 and newer can stop background processes. Keep the notification ("Code OSS is running") and
  exclude the app from battery optimization if the server gets killed. Running the terminal and extension hosts
  inside Node would make it more robust (planned).
- The server writes no log files of its own (`@vscode/spdlog` has no Android build), so the *Output* panel's
  *Server* channel is empty. The server's console output is in `files/data/server.log`; from the terminal:
  `tail -n 50 ~/../server.log`. If the editor cannot start, the app shows the last lines of it.
- File watching (`@parcel/watcher`) and other native modules are unavailable; changes made outside the editor
  may need a refresh of the Explorer.
- No compiler on the device (see *Python*).
- The APK is large (hundreds of MB): it carries the editor, Node.js, Python and its libraries.

## Troubleshooting

- *"App not installed as package appears to be invalid"*: the download is incomplete or corrupt (download it
  again from Releases, not from the artifact zip), the phone is not arm64, or an app with the same name but another
  signature is installed (uninstall it first).
- *The editor does not start*: read the output shown on the screen, or press *Try again*.
- *`Permission denied` when running a command*: tell us which one; some Termux scripts point into Termux's own
  folder and the app rewrites them on install.

## License

The files in this repository: [MIT](LICENSE). The APK bundles other software under its own licenses
(including GPL programs): see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). *Visual Studio Code* is a
trademark of Microsoft; this project is not affiliated with it.

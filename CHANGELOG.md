# Changelog

All notable changes are listed here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/)
and the project uses [Semantic Versioning](https://semver.org/) (see "Versioning" in the README).

## [Unreleased]

## [0.2.0] - 2026-12-04

### Added
- In-app updates: on launch the app looks for a newer GitHub Release and installs it over the current one,
  keeping projects, settings and extensions.
- Packages installed with `pip` now survive app updates.
- Python libraries with native code, prebuilt for Android: numpy, scipy, pandas, pillow, cryptography, lxml,
  matplotlib, PyYAML, psutil, cffi, orjson, bcrypt, greenlet, pydantic-core and SQLAlchemy (those found in the
  Termux repository; missing ones are skipped by the build).
- `bash` is the terminal shell, with GNU coreutils, grep, sed, findutils, less and nano.
- The launcher icon is the Code - OSS logo.
- Licenses of the bundled runtime packages are kept inside the app (`usr/share/licenses`), with the list of
  packages and versions (`PACKAGES.txt`).
- LICENSE, THIRD_PARTY_NOTICES.md and this changelog.

### Changed
- The terminal now has colours: it gets `TERM=xterm-256color`, a short coloured prompt, and colour aliases for
  `ls`, `grep` and `diff`. `~/.bashrc` is yours; the app only manages `~/.codeoss-bashrc`.
- The terminal uses VS Code's DOM renderer instead of WebGL, which drew garbled text in Android's WebView.
- Versioning is semantic. Releases are tagged `vX.Y.Z+N`, where N is the build number.

### Fixed
- `pip` and other command scripts failed with "Permission denied" because they pointed into Termux's folder.
- Typing in the terminal looked broken: the terminal type was never passed to the shell.

## [0.1.0] - first builds (December 2026)

First working build: the Code OSS server runs on the device with its own Node.js and Python, an integrated
terminal, the Run button, syntax highlighting and project folders that reopen on launch.

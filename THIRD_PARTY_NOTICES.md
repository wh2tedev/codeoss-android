# Third-party notices

Code OSS for Android is an app that **bundles and runs other people's software**. This file says what, and
under which licenses. The license of this repository's own files is in [LICENSE](LICENSE) (MIT).

The licenses below are the ones the projects declare. The authoritative texts travel with the software:
the VS Code server brings its own `LICENSE.txt` and `ThirdPartyNotices.txt`, and the runtime brings a folder per
package in `usr/share/licenses/` (inside the app's private storage, `files/runtime/`), together with
`usr/share/licenses/PACKAGES.txt`, which lists every package of the runtime with its exact version. This
file is a summary, not legal advice.

## Not affiliated with Microsoft

This project is **not affiliated with, endorsed by or sponsored by Microsoft**. It is built from the
open-source repository [microsoft/vscode](https://github.com/microsoft/vscode) ("Code - OSS"), not from
Microsoft's "Visual Studio Code" product. *Visual Studio Code* and its logo are trademarks of Microsoft. This
app uses the name "Code OSS" and the Code - OSS logo from that repository, which is published under the MIT
license. It does not use Microsoft's Visual Studio Code branding, and it does **not** connect to the Visual
Studio Marketplace (whose terms only allow Microsoft's own products). Extensions come from
[Open VSX](https://open-vsx.org), a service of the Eclipse Foundation, under its own terms; each extension has
its own license. Extensions that Microsoft publishes only on its Marketplace (Pylance, C/C++, Remote
Development, ...) are not available.

## What the APK contains

| Software | License | Source |
|---|---|---|
| Code - OSS (VS Code server and web UI), Code - OSS logo | MIT, © Microsoft Corporation | https://github.com/microsoft/vscode |
| Node.js | MIT (and the licenses of its bundled dependencies) | https://github.com/nodejs/node |
| Python | PSF License 2.0 | https://github.com/python/cpython |
| pip | MIT (and its vendored libraries) | https://github.com/pypa/pip |
| Git | GPL-2.0-only | https://git-scm.com |
| ripgrep | MIT or Unlicense | https://github.com/BurntSushi/ripgrep |
| Mozilla CA certificates | MPL-2.0 | https://curl.se/docs/caextract.html |
| OpenSSL | Apache-2.0 | https://www.openssl.org |
| GNU Bash | GPL-3.0-or-later | https://www.gnu.org/software/bash/ |
| GNU coreutils, grep, sed, findutils | GPL-3.0-or-later | https://www.gnu.org/software/ |
| GNU nano | GPL-3.0-or-later | https://nano-editor.org |
| less | GPL-3.0-or-later or the less license | https://www.greenwoodsoftware.com/less/ |
| NumPy, SciPy, pandas, psutil, lxml | BSD-3-Clause | https://numpy.org, https://scipy.org, https://pandas.pydata.org |
| Pillow | HPND (MIT-CMU) | https://python-pillow.org |
| cryptography | Apache-2.0 or BSD-3-Clause | https://github.com/pyca/cryptography |
| Matplotlib | Matplotlib license (PSF-based) | https://matplotlib.org |
| PyYAML, cffi, pydantic-core, SQLAlchemy, greenlet | MIT (greenlet also PSF) | their project pages |
| orjson | Apache-2.0 or MIT | https://github.com/ijl/orjson |
| bcrypt | Apache-2.0 | https://github.com/pyca/bcrypt |
| AndroidX, Jetpack Compose, Kotlin standard library, kotlinx.coroutines | Apache-2.0 | https://developer.android.com, https://kotlinlang.org |

The runtime also contains the libraries those programs depend on (C and C++ runtimes, OpenBLAS, readline,
ncurses, zlib and others). They are all listed in `PACKAGES.txt`. Which Python libraries are present depends on
what the Termux repository offered when the build ran.

The programs of the runtime are Termux's **aarch64 builds for Android**, fetched from
`https://packages.termux.dev` while the APK is built. The Termux app itself is not used.

`node-pty-shim.js` and `pty-bridge.py` in `android/tools` were written for this project (MIT). They replace
Microsoft's `node-pty` module, which is not shipped.

## Source code for GPL software

The APK contains programs under the GNU General Public License (Bash, Git, GNU coreutils, grep, sed, findutils,
nano and others). They are separate programs that the app starts as child processes, not parts of the app's
own code. You can get their corresponding source code:

- from the upstream projects (links above), at the version given in `PACKAGES.txt`; and
- from the Termux build recipes and patches at https://github.com/termux/termux-packages.

If a source you need is not available there, open an issue in this repository and it will be provided.

## Updates and network use

On launch the app contacts `api.github.com` (and `github.com` to download) to look for a newer release of this
project. The editor sends no telemetry (`--telemetry-level off`). Extensions you install are downloaded from
`open-vsx.org`. Programs you run in the terminal use the network as they please.

#!/usr/bin/env python3
"""Patches a checkout of microsoft/vscode so that its server runs on Android. Run it in the checkout's
folder. The workflow caches the built server by the hash of this file: change it and the server is rebuilt.

- Node on Android reports process.platform === 'android'. The editor's forked helper processes (terminal host,
  extension host) are started without NODE_OPTIONS, so the app's preload cannot change that for them. Teach
  VS Code itself that Android is Linux.
- The terminal's WebGL renderer draws garbled glyphs in Android's WebView: default to the DOM renderer.
"""
import sys

def sub(path, old, new):
    text = open(path, encoding='utf-8').read()
    if old not in text:
        sys.exit('Patch target not found in ' + path)
    open(path, 'w', encoding='utf-8').write(text.replace(old, new, 1))

sub('src/vs/base/common/platform.ts',
    "_isLinux = (nodeProcess.platform === 'linux');",
    "_isLinux = (nodeProcess.platform === 'linux' || nodeProcess.platform === 'android');")
sub('src/vs/platform/environment/node/userDataPath.ts',
    "\t\tcase 'linux':\n\t\t\tappDataPath",
    "\t\tcase 'linux':\n\t\tcase 'android':\n\t\t\tappDataPath")

# The terminal's WebGL renderer draws garbled glyphs in Android's WebView. Use the DOM renderer.
sub('src/vs/workbench/contrib/terminal/common/terminalConfiguration.ts',
    "\t\t],\n\t\tdefault: 'auto',\n\t\tdescription: localize('terminal.integrated.gpuAcceleration',",
    "\t\t],\n\t\tdefault: 'off',\n\t\tdescription: localize('terminal.integrated.gpuAcceleration',")

# Forked helpers also run extensions (Python's among them), which read process.platform on their
# own. Make every forked process report 'linux'. This runs before any other module is loaded.
with open('src/bootstrap-android.ts', 'w', encoding='utf-8') as f:
    f.write("/* Android: Node reports 'android'; present it as 'linux' to everything in this process. */\n"
            "if (process.platform === 'android') {\n"
            "\tObject.defineProperty(process, 'platform', { value: 'linux', configurable: true });\n"
            "}\n"
            "export { };\n")
sub('src/bootstrap-fork.ts',
    "import * as performance from './vs/base/common/performance.js';",
    "import './bootstrap-android.js';\nimport * as performance from './vs/base/common/performance.js';")

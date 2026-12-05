// Turns the VS Code server build (`gulp vscode-reh-web-linux-x64-min-ci`, written next to the repository
// as `vscode-reh-web-linux-x64`) into the zip that the app unpacks and runs with its own Node.js.
//
// usage: node prepare-server.mjs <server-dir> <output.zip>
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';

// The port is fixed because webviews live on <id>.localhost:<port> and the page's CSP has to allow it.
const PORT = 18789;

const [dirArg, outArg] = process.argv.slice(2);
if (!dirArg || !outArg) {
	console.error('usage: node prepare-server.mjs <server-dir> <output.zip>');
	process.exit(2);
}
const dir = path.resolve(dirArg);
const output = path.resolve(outArg);

for (const f of ['out/server-main.js', 'out/vs/code/browser/workbench/workbench.html', 'package.json', 'product.json']) {
	if (!fs.existsSync(path.join(dir, f))) {
		console.error('The server build is incomplete. Missing: ' + f);
		process.exit(1);
	}
}
if (!fs.existsSync(path.join(dir, 'extensions'))) {
	console.error('The server build is incomplete. Missing: extensions/');
	process.exit(1);
}

// 1. Remove everything compiled for the build machine (x86-64): the app brings its own Node.js,
//    and a native module that cannot load is skipped by VS Code (watcher, terminal, ...).
let removed = 0;
(function walk(d) {
	for (const e of fs.readdirSync(d, { withFileTypes: true })) {
		const p = path.join(d, e.name);
		if (e.isDirectory()) {
			walk(p);
		} else if (e.name.endsWith('.node') || e.name.endsWith('.map')) {
			fs.rmSync(p);
			removed++;
		}
	}
})(dir);
for (const f of ['node', 'node.exe']) {
	fs.rmSync(path.join(dir, f), { force: true });
}
console.log(`Removed ${removed} native/map files`);
// Native executables that are not .node files: built for the build machine, 12 MB, cannot run on the phone.
for (const d of ['node_modules/@microsoft/copilot-sdk-linux-x64']) {
	fs.rmSync(path.join(dir, d), { recursive: true, force: true });
}

// 1b. node-pty (the terminal) has a native part that is not built for Android. Replace it with a module
//     that offers the same API and gets its pseudo-terminal from Python (see node-pty-shim.js).
const ptyDir = path.join(dir, 'node_modules', 'node-pty');
fs.rmSync(ptyDir, { recursive: true, force: true });
fs.mkdirSync(path.join(ptyDir, 'lib'), { recursive: true });
const here = path.dirname(new URL(import.meta.url).pathname);
fs.copyFileSync(path.join(here, 'node-pty-shim.js'), path.join(ptyDir, 'lib', 'index.js'));
fs.copyFileSync(path.join(here, 'pty-bridge.py'), path.join(ptyDir, 'lib', 'pty-bridge.py'));
fs.writeFileSync(path.join(ptyDir, 'package.json'),
	JSON.stringify({ name: 'node-pty', version: '1.2.0-android', main: './lib/index.js' }, null, 2));
console.log('Installed the Android terminal replacement for node-pty');

// 2. Product configuration: offline webviews and the Open VSX extension gallery.
const productPath = path.join(dir, 'product.json');
const product = JSON.parse(fs.readFileSync(productPath, 'utf8'));
product.webviewContentExternalBaseUrlTemplate =
	`http://{{uuid}}.localhost:${PORT}/static/out/vs/workbench/contrib/webview/browser/pre/`;
product.extensionsGallery = {
	serviceUrl: 'https://open-vsx.org/vscode/gallery',
	itemUrl: 'https://open-vsx.org/vscode/item',
	resourceUrlTemplate: 'https://open-vsx.org/vscode/unpkg/{publisher}/{name}/{version}/{path}',
	controlUrl: '',
	nlsBaseUrl: '',
	publisherUrl: '',
};
fs.writeFileSync(productPath, JSON.stringify(product, null, '\t'));

// 3. The page's Content-Security-Policy only lets webviews load from vscode-cdn.net. Allow the
//    local webview origin as well. The text is in the bundled server code.
const cspPattern = /frame-src 'self' https:\/\/\*\.vscode-cdn\.net data:;/g;
const cspReplacement = `frame-src 'self' http://*.localhost:${PORT} https://*.vscode-cdn.net data:;`;
let patched = 0;
(function walk(d) {
	for (const e of fs.readdirSync(d, { withFileTypes: true })) {
		const p = path.join(d, e.name);
		if (e.isDirectory()) {
			if (e.name !== 'node_modules' && e.name !== 'extensions') {
				walk(p);
			}
		} else if (e.name.endsWith('.js')) {
			const text = fs.readFileSync(p, 'utf8');
			if (cspPattern.test(text)) {
				cspPattern.lastIndex = 0;
				fs.writeFileSync(p, text.replace(cspPattern, cspReplacement));
				patched++;
			}
			cspPattern.lastIndex = 0;
		}
	}
})(path.join(dir, 'out'));
if (patched === 0) {
	console.error("Could not find the frame-src policy in the server code, so webviews would be blocked.");
	process.exit(1);
}
console.log(`Patched the Content-Security-Policy in ${patched} file(s)`);

// 4. Zip it (the app reads the zip with java.util.zip, so no symlinks and no special modes).
fs.mkdirSync(path.dirname(output), { recursive: true });
fs.rmSync(output, { force: true });
execFileSync('zip', ['-qr9X', output, '.'], { cwd: dir, stdio: 'inherit' });
console.log(`Wrote ${output} (${(fs.statSync(output).size / 1048576).toFixed(1)} MiB)`);

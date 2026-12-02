// Copies the VS Code web build (the "vscode-web" folder that `gulp vscode-web-min-ci` writes next
// to the repository) into the Android app's assets, and checks that the files the app needs exist.
//
// usage: node assemble-assets.mjs <vscode-web-dir> <assets/web-dir>
import fs from 'node:fs';
import path from 'node:path';

const [srcArg, destArg] = process.argv.slice(2);
if (!srcArg || !destArg) {
	console.error('usage: node assemble-assets.mjs <vscode-web-dir> <assets/web-dir>');
	process.exit(2);
}
const src = path.resolve(srcArg);
const dest = path.resolve(destArg);

const required = [
	'out/vs/code/browser/workbench/workbench.html',
	'out/vs/code/browser/workbench/workbench.js',
	'out/nls.messages.js',
	'out/vs/workbench/contrib/webview/browser/pre/index.html',
	'out/vs/workbench/services/extensions/worker/webWorkerExtensionHostIframe.html',
];
const missing = required.filter(f => !fs.existsSync(path.join(src, f)));
if (!fs.existsSync(path.join(src, 'extensions'))) {
	missing.push('extensions/');
}
if (missing.length) {
	console.error('The web build is incomplete. Missing:\n  ' + missing.join('\n  '));
	process.exit(1);
}

fs.rmSync(dest, { recursive: true, force: true });
fs.mkdirSync(dest, { recursive: true });

fs.cpSync(src, dest, {
	recursive: true,
	filter: source => {
		const rel = path.relative(src, source).split(path.sep).join('/');
		// The packaged Node dependencies of the web server are not needed in the browser.
		if (rel === 'node_modules' || rel.startsWith('node_modules/')) {
			return false;
		}
		return !rel.endsWith('.map');
	},
});

// The page asks for its icons under /static/resources/server/.
const resources = path.join(dest, 'resources', 'server');
fs.mkdirSync(resources, { recursive: true });
for (const f of ['favicon.ico', 'manifest.json', 'code-192.png', 'code-512.png']) {
	const from = path.join(src, f);
	if (fs.existsSync(from)) {
		fs.copyFileSync(from, path.join(resources, f));
	}
}

let files = 0;
let bytes = 0;
(function walk(dir) {
	for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
		const p = path.join(dir, entry.name);
		if (entry.isDirectory()) {
			walk(p);
		} else if (entry.isFile()) {
			files++;
			bytes += fs.statSync(p).size;
		}
	}
})(dest);

console.log(`Copied ${files} files (${(bytes / 1048576).toFixed(1)} MiB) into ${dest}`);
if (files < 100) {
	console.error('Far fewer files than expected for a VS Code web build.');
	process.exit(1);
}

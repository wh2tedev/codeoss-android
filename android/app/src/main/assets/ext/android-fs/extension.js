'use strict';

// Web extension that mounts the Android device's files as the "androidfs:" file system.
// It talks to the HTTP file API that the app serves on loopback. The API address and secret
// are taken from this extension's own location: http://127.0.0.1:<port>/x/<secret>/android-fs
const vscode = require('vscode');

const SCHEME = 'androidfs';
const ASKED_KEY = 'androidFs.askedAllFilesAccess';

function toFsError(status, payload, uri) {
	const message = (payload && payload.message) || ('HTTP ' + status);
	switch (payload && payload.error) {
		case 'ENOENT': return vscode.FileSystemError.FileNotFound(uri);
		case 'EEXIST': return vscode.FileSystemError.FileExists(uri);
		case 'ENOTDIR': return vscode.FileSystemError.FileNotADirectory(uri);
		case 'EISDIR': return vscode.FileSystemError.FileIsADirectory(uri);
		case 'EACCES':
		case 'EROFS': return vscode.FileSystemError.NoPermissions(message);
		default: return vscode.FileSystemError.Unavailable(message);
	}
}

class AndroidFileSystem {
	constructor(origin, secret) {
		this._api = origin + '/api/' + secret;
		this._changes = new vscode.EventEmitter();
		this.onDidChangeFile = this._changes.event;
	}

	_url(op, params) {
		const query = Object.keys(params)
			.map(k => encodeURIComponent(k) + '=' + encodeURIComponent(params[k]))
			.join('&');
		return this._api + '/' + op + (query ? '?' + query : '');
	}

	async _request(method, op, params, uri, body) {
		let res;
		try {
			res = await fetch(this._url(op, params), { method, body, cache: 'no-store' });
		} catch (e) {
			throw vscode.FileSystemError.Unavailable(String(e && e.message || e));
		}
		if (!res.ok) {
			let payload;
			try { payload = await res.json(); } catch { payload = undefined; }
			throw toFsError(res.status, payload, uri);
		}
		return res;
	}

	_fire(type, uri) {
		this._changes.fire([{ type, uri }]);
	}

	watch() {
		// Changes made through the editor are reported by the operations below.
		return new vscode.Disposable(() => { });
	}

	async stat(uri) {
		const res = await this._request('GET', 'stat', { path: uri.path }, uri);
		const s = await res.json();
		return { type: s.type, ctime: s.ctime, mtime: s.mtime, size: s.size };
	}

	async readDirectory(uri) {
		const res = await this._request('GET', 'list', { path: uri.path }, uri);
		return await res.json();
	}

	async readFile(uri) {
		const res = await this._request('GET', 'read', { path: uri.path }, uri);
		return new Uint8Array(await res.arrayBuffer());
	}

	async writeFile(uri, content, options) {
		let existed = true;
		try { await this.stat(uri); } catch { existed = false; }
		await this._request('PUT', 'write', {
			path: uri.path,
			create: options.create ? '1' : '0',
			overwrite: options.overwrite ? '1' : '0'
		}, uri, content);
		this._fire(existed ? vscode.FileChangeType.Changed : vscode.FileChangeType.Created, uri);
	}

	async createDirectory(uri) {
		await this._request('POST', 'mkdir', { path: uri.path }, uri);
		this._fire(vscode.FileChangeType.Created, uri);
	}

	async delete(uri, options) {
		await this._request('DELETE', 'delete', { path: uri.path, recursive: options.recursive ? '1' : '0' }, uri);
		this._fire(vscode.FileChangeType.Deleted, uri);
	}

	async rename(oldUri, newUri, options) {
		await this._request('POST', 'rename', {
			from: oldUri.path,
			to: newUri.path,
			overwrite: options.overwrite ? '1' : '0'
		}, oldUri);
		this._changes.fire([
			{ type: vscode.FileChangeType.Deleted, uri: oldUri },
			{ type: vscode.FileChangeType.Created, uri: newUri }
		]);
	}

	async info() {
		const res = await this._request('GET', 'info', {}, vscode.Uri.parse(SCHEME + ':/'));
		return await res.json();
	}

	async requestStorageAccess() {
		await this._request('POST', 'request-storage', {}, vscode.Uri.parse(SCHEME + ':/'));
	}
}

async function activate(context) {
	const location = context.extensionUri;
	const match = /^\/x\/([^/]+)\//.exec(location.path + '/');
	if (!match) {
		vscode.window.showErrorMessage('Android Files: could not read the API address from ' + location.toString());
		return;
	}
	const origin = location.scheme + '://' + location.authority;
	const fs = new AndroidFileSystem(origin, match[1]);

	context.subscriptions.push(
		vscode.workspace.registerFileSystemProvider(SCHEME, fs, { isCaseSensitive: true }),
		vscode.commands.registerCommand('androidFs.grantAllFilesAccess', async () => {
			await fs.requestStorageAccess();
		})
	);

	// Without "All files access" the editor only sees the app's own folder. Offer the upgrade once.
	try {
		const info = await fs.info();
		if (!info.allFiles && !context.globalState.get(ASKED_KEY)) {
			await context.globalState.update(ASKED_KEY, true);
			const grant = 'Grant access';
			const choice = await vscode.window.showInformationMessage(
				'Android Files: you are working in the app\'s private folder. Grant "All files access" to open any folder on this device.',
				grant
			);
			if (choice === grant) {
				await fs.requestStorageAccess();
			}
		}
	} catch (e) {
		console.warn('Android Files: could not read storage info', e);
	}
}

function deactivate() { }

module.exports = { activate, deactivate };

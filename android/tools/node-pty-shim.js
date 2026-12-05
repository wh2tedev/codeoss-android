'use strict';
// Replacement for node-pty on Android. The real module needs a native build; this one runs the program
// through pty-bridge.py (Python's pty module) and speaks the same API that VS Code's terminal uses.
const { spawn: spawnProcess } = require('child_process');
const { StringDecoder } = require('string_decoder');
const path = require('path');

const BRIDGE = path.join(__dirname, 'pty-bridge.py');

function emitter() {
	const listeners = [];
	const event = listener => {
		listeners.push(listener);
		return { dispose() { const i = listeners.indexOf(listener); if (i >= 0) { listeners.splice(i, 1); } } };
	};
	event.fire = value => listeners.slice().forEach(l => l(value));
	return event;
}

class Terminal {
	constructor(file, args, options) {
		options = options || {};
		this._cols = options.cols || 80;
		this._rows = options.rows || 24;
		this._file = file;
		this._closed = false;
		this._onData = emitter();
		this._onExit = emitter();
		this.onData = this._onData;
		this.onExit = this._onExit;
		this.handleFlowControl = false;

		const env = Object.assign({}, options.env || process.env);
		// node-pty sets TERM from the `name` option. Without it programs think the terminal is "dumb":
		// no colours, and shells redraw the line badly.
		env.TERM = options.name || env.TERM || 'xterm-256color';
		const prefix = env.PREFIX || process.env.PREFIX;
		const python = prefix ? path.join(prefix, 'bin', 'python3') : 'python3';
		const list = Array.isArray(args) ? args : (args ? [String(args)] : []);
		this._child = spawnProcess(python, ['-u', BRIDGE, String(this._cols), String(this._rows), file].concat(list), {
			cwd: options.cwd || process.env.HOME,
			env,
			stdio: ['pipe', 'pipe', 'pipe', 'pipe'],
		});
		this.pid = this._child.pid;
		this._decoder = new StringDecoder('utf8');
		const forward = chunk => {
			const text = this._decoder.write(chunk);
			if (text) { this._onData.fire(text); }
		};
		this._child.stdout.on('data', forward);
		this._child.stderr.on('data', forward);
		for (const stream of [this._child.stdin, this._child.stdio[3]]) {
			stream.on('error', () => { });
		}
		this._child.on('error', err => {
			this._onData.fire('Could not start the terminal: ' + err.message + '\r\n');
			this._finish(127, undefined);
		});
		this._child.on('close', (code, signal) => this._finish(code === null ? 1 : code, signal ? 1 : undefined));
	}

	get process() { return path.basename(this._file); }
	get cols() { return this._cols; }
	get rows() { return this._rows; }

	_finish(exitCode, signal) {
		if (this._closed) { return; }
		this._closed = true;
		const rest = this._decoder.end();
		if (rest) { this._onData.fire(rest); }
		this._onExit.fire({ exitCode, signal });
	}

	write(data) {
		if (!this._closed) { this._child.stdin.write(data); }
	}

	resize(cols, rows) {
		if (!(cols > 0 && rows > 0) || this._closed) { return; }
		this._cols = cols;
		this._rows = rows;
		this._child.stdio[3].write('R ' + cols + ' ' + rows + '\n');
	}

	clear() { }
	pause() { this._child.stdout.pause(); }
	resume() { this._child.stdout.resume(); }

	kill(signal) {
		if (this._closed) { return; }
		const numbers = { SIGHUP: 1, SIGINT: 2, SIGQUIT: 3, SIGKILL: 9, SIGTERM: 15 };
		const n = typeof signal === 'number' ? signal : (numbers[signal] || 1);
		try { this._child.stdio[3].write('K ' + n + '\n'); } catch { /* already gone */ }
		// If the bridge does not finish, stop it too.
		setTimeout(() => { if (!this._closed) { try { this._child.kill('SIGKILL'); } catch { /* gone */ } } }, 1500).unref();
	}
}

function spawn(file, args, options) {
	return new Terminal(file, args, options);
}

module.exports = { spawn, fork: spawn, createTerminal: spawn };

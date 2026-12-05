package dev.codeoss.android

import android.content.Context
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/** Unpacks the bundled runtime and VS Code server on first launch and after each update. */
object Installer {

    private const val RUNTIME_ZIP = "runtime.zip"
    private const val SERVER_ZIP = "server.zip"

    /** Loaded by Node.js before anything else (NODE_OPTIONS=--require). */
    private val PRELOAD = """
        // Termux's Node.js reports process.platform === 'android'. VS Code only knows 'linux'.
        Object.defineProperty(process, 'platform', { value: 'linux', configurable: true });
        // Reading network interfaces is blocked on recent Android versions and makes some code throw.
        const os = require('os');
        const original = os.networkInterfaces;
        os.networkInterfaces = function () {
          try { return original.apply(this, arguments); } catch (e) { return {}; }
        };
    """.trimIndent() + "\n"

    private val BASHRC = """
# Managed by Code OSS for Android: replaced on every start. Put your own settings in ~/.bashrc.
case ${'$'}- in *i*) ;; *) return ;; esac

shopt -s checkwinsize histappend 2>/dev/null
HISTFILE=~/.bash_history
HISTSIZE=5000
HISTCONTROL=ignoredups

# Short prompt: only the folder name, so it fits on a narrow screen.
PS1='\[\e[1;32m\]\W\[\e[0m\] \[\e[1;34m\]\${'$'}\[\e[0m\] '

# Colours
export CLICOLOR=1
if command -v dircolors >/dev/null 2>&1; then
  eval "${'$'}(dircolors -b)"
else
  export LS_COLORS='di=1;34:ln=1;36:ex=1;32:*.zip=1;31:*.gz=1;31:*.tar=1;31:*.py=33:*.js=33'
fi
alias ls='ls --color=auto'
alias ll='ls -alF'
alias la='ls -A'
alias grep='grep --color=auto'
alias egrep='grep -E --color=auto'
alias fgrep='grep -F --color=auto'
alias diff='diff --color=auto'
export GREP_COLORS='mt=1;33'
export LESS='-R'
export PYTHON_COLORS=1
""" 

    fun isInstalled(dirs: Dirs): Boolean =
        dirs.stamp.exists() && dirs.stamp.readText() == BuildConfig.BUILD_ID &&
            File(dirs.prefix, "bin/node").exists() && File(dirs.server, "out/server-main.js").exists()

    fun install(context: Context, dirs: Dirs, onProgress: (label: String, fraction: Float) -> Unit) {
        dirs.ensureDataDirs()
        if (!isInstalled(dirs)) {
            dirs.stamp.delete()
            rescueUserPackages(dirs)
            dirs.runtime.deleteRecursively()
            dirs.server.deleteRecursively()

            val total = sizeOf(context, RUNTIME_ZIP) + sizeOf(context, SERVER_ZIP)
            var done = 0L
            fun report(label: String, bytes: Long) {
                done += bytes
                onProgress(label, if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else -1f)
            }
            onProgress("Preparing the editor (first launch only)", 0f)
            unzip(context, RUNTIME_ZIP, dirs.runtime) { report("Unpacking Node.js and Python", it) }
            unzip(context, SERVER_ZIP, dirs.server) { report("Unpacking VS Code", it) }
            createLinks(dirs)
            patchBash(dirs)
            writeShippedManifest(dirs)
            restoreUserPackages(dirs)
            dirs.stamp.writeText(BuildConfig.BUILD_ID)
        }
        File(dirs.runtime, "preload.js").writeText(PRELOAD)
        installRipgrep(dirs)
        fixScriptInterpreters(dirs)
        writeDefaultSettings(dirs)
        writeShellConfig(dirs)
    }

    /**
     * runtime.zip stores identical files once (git's commands are all the same binary, libicudata has three
     * names, ...) and lists the copies in usr/.codeoss-links as "link<TAB>target". Make them symbolic links.
     */
    private fun createLinks(dirs: Dirs) {
        val list = File(dirs.runtime, "usr/.codeoss-links")
        if (!list.exists()) return
        val root = dirs.runtime.canonicalPath + File.separator
        for (line in list.readLines()) {
            val parts = line.split('\t')
            if (parts.size != 2) continue
            val link = File(dirs.runtime, parts[0])
            val target = File(dirs.runtime, parts[1])
            if (!link.canonicalPath.startsWith(root) || !target.canonicalPath.startsWith(root)) continue
            link.parentFile?.mkdirs()
            link.delete()
            try {
                val relative = link.parentFile!!.toPath().relativize(target.toPath())
                java.nio.file.Files.createSymbolicLink(link.toPath(), relative)
            } catch (e: Exception) {
                target.copyTo(link, overwrite = true)  // no symbolic links here: keep a full copy
                link.setExecutable(true, false)
            }
        }
        list.delete()
    }

    /**
     * Termux's bash reads a system bashrc from Termux's own folder and, if Termux is installed, prints
     * "Permission denied" at every start (that folder belongs to another app). Point Termux's prefix inside
     * the bash binary to a path that does not exist, which bash ignores silently. Same length, same file.
     */
    private fun patchBash(dirs: Dirs) {
        val bash = File(dirs.prefix, "bin/bash")
        if (!bash.isFile) return
        val from = "/data/data/com.termux/files/usr".toByteArray(Charsets.ISO_8859_1)
        val to = ("/nonexistent" + "/".repeat(from.size - 12)).toByteArray(Charsets.ISO_8859_1)
        if (to.size != from.size) return
        val data = bash.readBytes()
        var changed = false
        var i = 0
        while (i <= data.size - from.size) {
            var match = true
            for (j in from.indices) {
                if (data[i + j] != from[j]) { match = false; break }
            }
            if (match) {
                System.arraycopy(to, 0, data, i, to.size)
                changed = true
                i += from.size
            } else {
                i++
            }
        }
        if (changed) {
            bash.writeBytes(data)
            bash.setExecutable(true, false)
        }
    }

    // ---- Packages the user installed with pip survive an app update.
    // The runtime is unpacked again on every update. Before that, whatever is in site-packages and bin
    // that did not come from runtime.zip is set aside, and put back afterwards (a name that the new
    // runtime ships itself wins). runtime-files.txt lists what the last unpacking shipped.

    private fun pythonLib(prefix: File): File? =
        File(prefix, "lib").listFiles { f -> f.isDirectory && f.name.startsWith("python3") }
            ?.minByOrNull { it.name }

    private fun userDirs(prefix: File): List<String> {
        val py = pythonLib(prefix) ?: return emptyList()
        return listOf("lib/${py.name}/site-packages", "bin")
    }

    private fun rescueUserPackages(dirs: Dirs) {
        val manifest = File(dirs.data, "runtime-files.txt")
        if (!manifest.exists() || pythonLib(dirs.prefix) == null) return
        val shipped = manifest.readLines().toHashSet()
        val rescued = File(dirs.data, "rescued")
        rescued.deleteRecursively()
        for (rel in userDirs(dirs.prefix)) {
            for (name in File(dirs.prefix, rel).list() ?: emptyArray()) {
                if (name == "__pycache__" || "$rel/$name" in shipped) continue
                val target = File(rescued, "$rel/$name")
                target.parentFile?.mkdirs()
                File(File(dirs.prefix, rel), name).renameTo(target)
            }
        }
    }

    private fun writeShippedManifest(dirs: Dirs) {
        val lines = ArrayList<String>()
        for (rel in userDirs(dirs.prefix)) {
            for (name in File(dirs.prefix, rel).list() ?: emptyArray()) lines.add("$rel/$name")
        }
        File(dirs.data, "runtime-files.txt").writeText(lines.joinToString("\n"))
    }

    private fun restoreUserPackages(dirs: Dirs) {
        val rescued = File(dirs.data, "rescued")
        if (!rescued.exists()) return
        for (rel in userDirs(dirs.prefix)) {
            val from = File(rescued, rel)
            val to = File(dirs.prefix, rel)
            for (name in from.list() ?: emptyArray()) {
                val target = File(to, name)
                if (target.exists()) continue
                to.mkdirs()
                File(from, name).renameTo(target)
            }
        }
        rescued.deleteRecursively()
    }

    private fun sizeOf(context: Context, asset: String): Long = try {
        context.assets.openFd(asset).use { it.length }
    } catch (e: Exception) {
        0L
    }

    private fun unzip(context: Context, asset: String, dest: File, onBytes: (Long) -> Unit) {
        dest.mkdirs()
        val root = dest.canonicalFile
        val counter = CountingStream(context.assets.open(asset), onBytes)
        ZipInputStream(counter.buffered(1 shl 16)).use { zip ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = File(root, entry.name).canonicalFile
                if (out.path != root.path && !out.path.startsWith(root.path + File.separator)) {
                    throw IllegalStateException("Unsafe path in $asset: ${entry.name}")
                }
                if (entry.isDirectory) {
                    out.mkdirs()
                    continue
                }
                out.parentFile?.mkdirs()
                out.outputStream().buffered(1 shl 16).use { sink ->
                    while (true) {
                        val n = zip.read(buffer)
                        if (n < 0) break
                        sink.write(buffer, 0, n)
                    }
                }
                val slashed = "/" + entry.name
                if (slashed.contains("/bin/") || slashed.contains("/libexec/")) {
                    out.setExecutable(true, false)
                }
            }
        }
    }

    /**
     * The server ships a ripgrep for the build machine (x86-64). Replace it with the one for this
     * device, in every place the server might look for it.
     */
    /**
     * Termux's command scripts (pip, pip3, ...) start with `#!/data/data/com.termux/files/usr/bin/...`, a
     * path inside another app that this one cannot read, so running them fails with "Permission denied".
     * Point them at this app's own copy of the runtime.
     */
    private fun fixScriptInterpreters(dirs: Dirs) {
        val termux = "/data/data/com.termux/files/usr"
        val own = dirs.prefix.path
        val files = File(dirs.prefix, "bin").listFiles() ?: return
        for (f in files) {
            if (!f.isFile || f.length() > 1_000_000L) continue
            val head = ByteArray(2)
            val read = f.inputStream().use { it.read(head) }
            if (read != 2 || head[0] != '#'.code.toByte() || head[1] != '!'.code.toByte()) continue
            val text = String(f.readBytes(), Charsets.ISO_8859_1)
            if (!text.contains(termux)) continue
            f.writeBytes(text.replace(termux, own).toByteArray(Charsets.ISO_8859_1))
            f.setExecutable(true, false)
        }
    }

    private fun installRipgrep(dirs: Dirs) {
        val rg = File(dirs.prefix, "bin/rg")
        if (!rg.exists()) return
        val base = File(dirs.server, "node_modules/@vscode/ripgrep-universal/bin")
        // Node here reports its platform as "android" to some helpers, which then look under android-arm64.
        val targets = mutableListOf(File(base, "linux-arm64/rg"), File(base, "android-arm64/rg"))
        base.walkTopDown().filter { it.isFile && it.name == "rg" }.forEach { targets.add(it) }
        for (t in targets.distinct()) {
            t.parentFile?.mkdirs()
            rg.copyTo(t, overwrite = true)
            t.setExecutable(true, false)
        }
    }

    /**
     * Prompt and colours for bash. `.codeoss-bashrc` belongs to the app and is replaced on every start;
     * `.bashrc` is the user's, created once, and only loads the app's file.
     */
    private fun writeShellConfig(dirs: Dirs) {
        File(dirs.home, ".codeoss-bashrc").writeText(BASHRC)
        val user = File(dirs.home, ".bashrc")
        if (!user.exists()) {
            user.writeText(
                "# Your own settings go here. ~/.codeoss-bashrc (prompt, colours) is managed by the app.\n" +
                    "[ -f ~/.codeoss-bashrc ] && . ~/.codeoss-bashrc\n"
            )
        }
        val profile = File(dirs.home, ".bash_profile")
        if (!profile.exists()) {
            profile.writeText("[ -f ~/.bashrc ] && . ~/.bashrc\n")
        }
    }

    /** Default settings, written once so the user's later changes are kept. */
    private fun writeDefaultSettings(dirs: Dirs) {
        val python = File(dirs.prefix, "bin/python3").path
        val user = File(dirs.userData, "User/settings.json")
        if (!user.exists()) {
            user.parentFile?.mkdirs()
            user.writeText(
                """
                {
                  "files.autoSave": "afterDelay",
                  "files.autoSaveDelay": 1000,
                  "editor.minimap.enabled": false,
                  "editor.wordWrap": "on",
                  "editor.fontSize": 15,
                  "telemetry.telemetryLevel": "off",
                  "update.mode": "none",
                  "workbench.startupEditor": "none",
                  "extensions.verifySignature": false,
                  "python.defaultInterpreterPath": "${python.replace("\\", "\\\\")}"
                }
                """.trimIndent() + "\n"
            )
        }
        writeMachineSettings(dirs, python)
    }

    /**
     * Facts about this device that the editor must not guess. The server reads machine settings from
     * `<server-data-dir>/data/Machine/settings.json` (not from `<user-data-dir>`), and the workbench
     * takes them from the server. Only these keys are written, so the user's other keys are kept.
     */
    private fun writeMachineSettings(dirs: Dirs, python: String) {
        val file = File(dirs.serverData, "data/Machine/settings.json")
        file.parentFile?.mkdirs()
        val json = try {
            if (file.exists()) org.json.JSONObject(file.readText()) else org.json.JSONObject()
        } catch (e: org.json.JSONException) {
            org.json.JSONObject()
        }
        json.put("extensions.verifySignature", false)
        json.put("python.defaultInterpreterPath", python)
        // The Python extension's native environment locator is built for desktop systems and does not
        // run here. Use its JavaScript locator, and the classic interpreter picker.
        json.put("python.locator", "js")
        json.put("python.useEnvironmentsExtension", false)
        // The terminal runs bash from the bundled runtime instead of Android's basic /system/bin/sh.
        val bash = File(dirs.prefix, "bin/bash")
        if (bash.exists()) {
            json.put("terminal.integrated.defaultProfile.linux", "bash")
            val profile = org.json.JSONObject().put("path", bash.path).put("icon", "terminal-bash")
            json.put("terminal.integrated.profiles.linux", org.json.JSONObject().put("bash", profile))
        }
        file.writeText(json.toString(2) + "\n")
    }

    private class CountingStream(input: InputStream, private val onBytes: (Long) -> Unit) : FilterInputStream(input) {
        private var pending = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) add(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) add(n.toLong())
            return n
        }

        private fun add(n: Long) {
            pending += n
            if (pending >= 1 shl 20) {
                onBytes(pending)
                pending = 0
            }
        }
    }
}

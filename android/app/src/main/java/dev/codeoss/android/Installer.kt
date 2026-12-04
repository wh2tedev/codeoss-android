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
            writeShippedManifest(dirs)
            restoreUserPackages(dirs)
            dirs.stamp.writeText(BuildConfig.BUILD_ID)
        }
        File(dirs.runtime, "preload.js").writeText(PRELOAD)
        installRipgrep(dirs)
        fixScriptInterpreters(dirs)
        writeDefaultSettings(dirs)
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

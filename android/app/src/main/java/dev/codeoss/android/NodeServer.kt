package dev.codeoss.android

import android.os.Process as AndroidProcess
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentLinkedDeque

/** Runs the VS Code server with the bundled Node.js, as a child process of the app. */
class NodeServer(private val dirs: Dirs, private val token: String, val port: Int) {

    private var process: Process? = null
    private val tail = ConcurrentLinkedDeque<String>()

    val isAlive: Boolean get() = process?.isAlive == true

    fun logTail(): String = tail.joinToString("\n")

    fun start() {
        killStale()
        val node = File(dirs.prefix, "bin/node")
        val main = File(dirs.server, "out/server-main.js")
        val command = listOf(
            node.path,
            main.path,
            "--host", "127.0.0.1",
            "--port", port.toString(),
            "--connection-token", token,
            "--accept-server-license-terms",
            "--server-data-dir", dirs.serverData.path,
            "--user-data-dir", dirs.userData.path,
            "--extensions-dir", dirs.extensions.path,
            "--telemetry-level", "off",
            "--disable-workspace-trust",
        )
        val builder = ProcessBuilder(command)
        builder.directory(dirs.home)
        builder.redirectErrorStream(true)
        val env = builder.environment()
        val prefix = dirs.prefix.path
        env["PREFIX"] = prefix
        env["PATH"] = "$prefix/bin:/system/bin:/system/xbin"
        env["LD_LIBRARY_PATH"] = "$prefix/lib"
        env["HOME"] = dirs.home.path
        env["TMPDIR"] = dirs.tmp.path
        env["LANG"] = "en_US.UTF-8"
        // Android gives apps TERM=dumb, which makes bash redraw the line badly and switches colours off.
        env["TERM"] = "xterm-256color"
        env["COLORTERM"] = "truecolor"
        val bash = File(dirs.prefix, "bin/bash")
        env["SHELL"] = if (bash.exists()) bash.path else "/system/bin/sh"
        env["SSL_CERT_FILE"] = "$prefix/etc/tls/cert.pem"
        // Termux's builds look for their OpenSSL config under /data/data/com.termux, which this app cannot read.
        val opensslConf = File(dirs.runtime, "openssl.cnf")
        if (!opensslConf.exists()) {
            opensslConf.writeText("# Intentionally empty: use OpenSSL's built-in defaults.\n")
        }
        env["OPENSSL_CONF"] = opensslConf.path
        env["GIT_EXEC_PATH"] = "$prefix/libexec/git-core"
        env["GIT_TEMPLATE_DIR"] = "$prefix/share/git-core/templates"
        env["NODE_OPTIONS"] = "--require " + File(dirs.runtime, "preload.js").path
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        env["PYTHONHOME"] = prefix
        env["TERMINFO"] = "$prefix/share/terminfo"
        env["SSL_CERT_DIR"] = "$prefix/etc/tls"
        env.remove("LD_PRELOAD")

        dirs.logFile.parentFile?.mkdirs()
        val p = builder.start()
        process = p
        writePid(p)

        Thread({
            try {
                dirs.logFile.printWriter().use { log ->
                    p.inputStream.bufferedReader().forEachLine { line ->
                        log.println(line)
                        log.flush()
                        tail.addLast(line)
                        while (tail.size > 80) tail.pollFirst()
                    }
                }
            } catch (_: Exception) {
                // The process ended; nothing left to read.
            }
        }, "node-log").apply { isDaemon = true }.start()
    }

    /** Waits until the server answers HTTP. Returns false if it died or took too long. */
    fun waitUntilReady(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!isAlive) return false
            try {
                val c = URL("http://127.0.0.1:$port/version").openConnection() as HttpURLConnection
                c.connectTimeout = 1000
                c.readTimeout = 2000
                c.responseCode
                c.disconnect()
                return true
            } catch (_: Exception) {
                Thread.sleep(400)
            }
        }
        return false
    }

    fun waitFor(): Int = process?.waitFor() ?: -1

    fun stop() {
        process?.let {
            it.destroy()
            try {
                if (!it.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) it.destroyForcibly()
            } catch (_: Exception) {
            }
        }
        process = null
        dirs.pidFile.delete()
    }

    private fun writePid(p: Process) {
        val pid = try {
            val f = p.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            f.getInt(p)
        } catch (_: Exception) {
            -1
        }
        if (pid > 0) dirs.pidFile.writeText(pid.toString())
    }

    /** A server left behind by an app process that was killed still holds the port. */
    private fun killStale() {
        val pid = dirs.pidFile.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull()
        if (pid != null && pid > 0) {
            try {
                AndroidProcess.killProcess(pid)
            } catch (_: Exception) {
            }
            Thread.sleep(500)
        }
        dirs.pidFile.delete()
    }
}

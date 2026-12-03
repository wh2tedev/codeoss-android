package dev.codeoss.android

import android.content.Context
import java.io.File

/** Where everything lives inside the app's private storage. */
class Dirs(context: Context) {
    private val base: File = context.filesDir

    /** Node.js, Python, git... unpacked from runtime.zip. Its `usr` folder is the "prefix". */
    val runtime = File(base, "runtime")
    val prefix = File(runtime, "usr")

    /** The VS Code server, unpacked from server.zip. */
    val server = File(base, "server")

    /** Settings, installed extensions, logs. Survives updates. */
    val data = File(base, "data")
    val home = File(data, "home")
    val tmp = File(data, "tmp")
    val userData = File(data, "user-data")
    val serverData = File(data, "server-data")
    val extensions = File(data, "extensions")
    val logFile = File(data, "server.log")
    val pidFile = File(data, "server.pid")

    /** Remembers which build the unpacked files belong to. */
    val stamp = File(base, "installed.stamp")

    /** A folder that file managers can see, used as the first project. */
    val workspace: File = (context.getExternalFilesDir(null) ?: base).let { File(it, "workspace") }

    fun ensureDataDirs() {
        for (d in listOf(data, home, tmp, userData, serverData, extensions, workspace)) {
            d.mkdirs()
        }
    }
}

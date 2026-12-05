package dev.codeoss.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

class MainActivity : ComponentActivity() {

    private var webView: WebView? = null
    private var storageGeneration by mutableIntStateOf(0)
    private var askedStorage by mutableStateOf(false)
    private var hadStorage = false
    private var update by mutableStateOf<UpdateInfo?>(null)
    private var updateProgress by mutableStateOf<Float?>(null)
    private var updateError by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        askedStorage = prefs().getBoolean(PREF_ASKED_STORAGE, false)
        hadStorage = hasStorageAccess()
        ServerService.start(this)
        Thread { Updater.cleanup(this) }.start()
        checkForUpdate()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = EditorBackground, surface = EditorBackground)) {
                val state by ServerService.state.collectAsState()
                Column(Modifier.fillMaxSize().background(EditorBackground)) {
                    when (val s = state) {
                        is ServerState.Ready -> {
                            BackHandler { moveTaskToBack(true) }
                            val url = pageUrl(s, storageGeneration)
                            key(url, storageGeneration) { Editor(url) }
                            if (!askedStorage && !hasStorageAccess()) {
                                StoragePrompt()
                            }
                        }
                        is ServerState.Failed -> FailedScreen(s)
                        is ServerState.Installing -> ProgressScreen(s.label, s.fraction)
                        ServerState.Starting -> ProgressScreen("Starting the editor", -1f)
                        ServerState.Idle -> IdleScreen()
                    }
                    UpdateDialog()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from the system settings screen: reload so the editor sees the new access.
        val now = hasStorageAccess()
        if (now != hadStorage) {
            hadStorage = now
            storageGeneration++
        }
    }

    override fun onPause() {
        // Remember the open project so the next launch reopens it.
        val current = webView?.url
        if (current != null) {
            val uri = Uri.parse(current)
            if (uri.isHierarchical) {
                uri.getQueryParameter("folder")?.let { prefs().edit().putString(PREF_FOLDER, it).apply() }
            }
        }
        super.onPause()
    }

    override fun onDestroy() {
        webView = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ updates

    /** Looks for a newer build on GitHub (at most every few hours) and offers it. */
    private fun checkForUpdate() {
        val now = System.currentTimeMillis()
        if (now - prefs().getLong(PREF_UPDATE_CHECK, 0L) < Updater.CHECK_EVERY_MS) return
        Thread {
            try {
                val found = Updater.check()
                prefs().edit().putLong(PREF_UPDATE_CHECK, now).apply()
                if (found != null) runOnUiThread { update = found }
            } catch (e: Exception) {
                Log.w(TAG, "Update check failed: ${e.message}")
            }
        }.start()
    }

    private fun startUpdate(info: UpdateInfo) {
        if (!Updater.canInstall(this)) {
            updateError = "Allow this app to install updates in the screen that just opened, then tap Update again."
            Updater.openInstallSettings(this)
            return
        }
        updateError = null
        updateProgress = 0f
        Thread {
            try {
                val apk = Updater.download(this, info) { p -> runOnUiThread { updateProgress = p } }
                runOnUiThread {
                    updateProgress = null
                    update = null
                    Updater.install(this, apk)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    updateProgress = null
                    updateError = "The download failed: ${e.message}"
                }
            }
        }.start()
    }

    @Composable
    private fun UpdateDialog() {
        val info = update ?: return
        val progress = updateProgress
        AlertDialog(
            onDismissRequest = { if (progress == null) update = null },
            title = { Text("Update available") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "Version ${info.version} (build ${info.build}, ${info.size / 1_048_576} MB) is ready. " +
                            "Your projects, settings and extensions are kept."
                    )
                    if (progress != null) {
                        if (progress >= 0f) {
                            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                    updateError?.let { Text(it, color = Color(0xFFF48771)) }
                }
            },
            confirmButton = {
                TextButton(enabled = progress == null, onClick = { startUpdate(info) }) { Text("Update") }
            },
            dismissButton = {
                TextButton(enabled = progress == null, onClick = { update = null }) { Text("Later") }
            },
        )
    }

    // ------------------------------------------------------------------ storage

    private fun prefs() = getSharedPreferences("codeoss", Context.MODE_PRIVATE)

    private fun hasStorageAccess(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            return true
        }
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
                )
            } catch (e: RuntimeException) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestPermissions(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1
            )
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val now = hasStorageAccess()
        if (now != hadStorage) {
            hadStorage = now
            storageGeneration++
        }
    }

    /**
     * Without access to shared storage the editor opens the app's own folder. With it, it reopens the
     * last project, or starts empty so the user picks one with File > Open Folder.
     */
    private fun pageUrl(state: ServerState.Ready, @Suppress("UNUSED_PARAMETER") generation: Int): String {
        var url = "http://127.0.0.1:${state.port}/?tkn=${state.token}"
        val folder = if (hasStorageAccess()) {
            prefs().getString(PREF_FOLDER, null)
        } else {
            Dirs(this).also { it.ensureDataDirs() }.workspace.path
        }
        if (folder != null) {
            url += "&folder=" + Uri.encode(folder)
        }
        return url
    }

    // ------------------------------------------------------------------ screens

    @SuppressLint("SetJavaScriptEnabled")
    @Composable
    private fun ColumnScope.Editor(url: String) {
        AndroidView(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            factory = { context ->
                WebView(context).also { view ->
                    webView = view
                    view.setBackgroundColor(0xFF1F1F1F.toInt())
                    view.overScrollMode = WebView.OVER_SCROLL_NEVER
                    view.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        allowFileAccess = false
                        allowContentAccess = false
                        mediaPlaybackRequiresUserGesture = false
                        textZoom = 100
                    }
                    WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
                    view.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                            val uri = request.url
                            if (isLocal(uri)) return false
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, uri))
                            } catch (e: RuntimeException) {
                                Log.w(TAG, "No app can open $uri")
                            }
                            return true
                        }

                        override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                            Log.e(TAG, "WebView renderer gone (crashed=${detail.didCrash()})")
                            runOnUiThread { storageGeneration++ }
                            return true
                        }
                    }
                    view.webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                            Log.d(TAG, "${m.sourceId()}:${m.lineNumber()} ${m.message()}")
                            return true
                        }
                    }
                    view.loadUrl(url)
                }
            },
            onRelease = { it.destroy() },
        )
    }

    private fun isLocal(uri: Uri): Boolean {
        val host = uri.host ?: return false
        return uri.port == ServerService.PORT &&
            (host == "127.0.0.1" || host == "localhost" || host.endsWith(".localhost"))
    }

    @Composable
    private fun StoragePrompt() {
        AlertDialog(
            onDismissRequest = { dismissStoragePrompt() },
            title = { Text("Open folders from your device?") },
            text = {
                Text(
                    "Allow access to files so you can open any project folder. " +
                        "Without it the editor only uses its own folder."
                )
            },
            confirmButton = {
                TextButton(onClick = { dismissStoragePrompt(); requestStorageAccess() }) { Text("Allow") }
            },
            dismissButton = { TextButton(onClick = { dismissStoragePrompt() }) { Text("Not now") } },
        )
    }

    private fun dismissStoragePrompt() {
        askedStorage = true
        prefs().edit().putBoolean(PREF_ASKED_STORAGE, true).apply()
    }

    @Composable
    private fun ProgressScreen(label: String, fraction: Float) {
        Column(
            Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Code OSS", color = Color.White, fontSize = 28.sp)
            Text(label, color = Color(0xFFCCCCCC), modifier = Modifier.padding(top = 16.dp, bottom = 16.dp))
            if (fraction >= 0f) {
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }

    @Composable
    private fun FailedScreen(state: ServerState.Failed) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("The editor could not start", color = Color.White, fontSize = 22.sp)
            Text(state.message, color = Color(0xFFF48771))
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Text(
                    state.log.ifBlank { "(no output from the server)" },
                    color = Color(0xFFCCCCCC), fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                )
            }
            Button(onClick = { ServerService.retry(this@MainActivity) }) { Text("Try again") }
        }
    }

    @Composable
    private fun IdleScreen() {
        Column(
            Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("The editor server is stopped", color = Color.White, fontSize = 20.sp)
            Button(onClick = { ServerService.start(this@MainActivity) }, modifier = Modifier.padding(top = 16.dp)) {
                Text("Start")
            }
        }
    }

    companion object {
        private const val TAG = "CodeOSS"
        private const val PREF_FOLDER = "folder"
        private const val PREF_ASKED_STORAGE = "asked_storage"
        private const val PREF_UPDATE_CHECK = "update_check"
        private val EditorBackground = Color(0xFF1F1F1F)
    }
}

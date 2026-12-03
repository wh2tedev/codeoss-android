package dev.codeoss.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.security.SecureRandom

/**
 * Foreground service that owns the Node.js server. Being a foreground service keeps Android from
 * freezing or killing the process while the editor is in the background.
 */
class ServerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var worker: Job? = null
    private var server: NodeServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, notification())
        when (intent?.action) {
            ACTION_STOP -> {
                stopServer()
                mutableState.value = ServerState.Idle
                stopForeground(true)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RETRY -> {
                stopServer()
                launch()
            }
            else -> if (worker?.isActive != true && mutableState.value !is ServerState.Ready) launch()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopServer()
        scope.cancel()
        super.onDestroy()
    }

    private fun stopServer() {
        worker?.cancel()
        worker = null
        server?.stop()
        server = null
    }

    private fun launch() {
        worker = scope.launch {
            val dirs = Dirs(applicationContext)
            var node: NodeServer? = null
            try {
                mutableState.value = ServerState.Installing("Preparing the editor", 0f)
                Installer.install(applicationContext, dirs) { label, fraction ->
                    mutableState.value = ServerState.Installing(label, fraction)
                }

                mutableState.value = ServerState.Starting
                val token = newToken()
                node = NodeServer(dirs, token, PORT)
                server = node
                node.start()

                if (!node.waitUntilReady(120_000)) {
                    mutableState.value = ServerState.Failed(
                        if (node.isAlive) "The server did not answer in time" else "The server stopped while starting",
                        node.logTail()
                    )
                    node.stop()
                    return@launch
                }
                mutableState.value = ServerState.Ready(PORT, token)

                val code = node.waitFor()
                if (worker?.isActive == true && mutableState.value is ServerState.Ready) {
                    mutableState.value = ServerState.Failed("The editor server stopped (exit code $code)", node.logTail())
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                mutableState.value = ServerState.Failed(e.message ?: e.javaClass.simpleName, node?.logTail().orEmpty())
            }
        }
    }

    private fun newToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun notification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Editor server", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ServerService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return builder
            .setContentTitle("Code OSS is running")
            .setContentText("The editor server is active")
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(0, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        /** Fixed, because webviews use <id>.localhost:<port> and the server's policy names the port. */
        const val PORT = 18789
        private const val CHANNEL = "server"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "dev.codeoss.android.STOP"
        private const val ACTION_RETRY = "dev.codeoss.android.RETRY"

        private val mutableState = MutableStateFlow<ServerState>(ServerState.Idle)
        val state: StateFlow<ServerState> = mutableState

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ServerService::class.java))
        }

        fun retry(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, ServerService::class.java).setAction(ACTION_RETRY)
            )
        }
    }
}

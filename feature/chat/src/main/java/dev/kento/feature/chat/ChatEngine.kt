package dev.kento.feature.chat

import dev.kento.core.text.tr

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.os.Build
import android.os.IBinder
import dev.kento.data.db.ChatDao
import dev.kento.data.net.Provider
import dev.kento.data.settings.Settings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/**
 * Replies outlive the chat screen. The engine lives as long as the app process: a reply keeps streaming when the
 * user leaves the chat, presses back or switches apps, and [GenerationService] keeps the process in the foreground
 * meanwhile. When the app is not on screen at the end, a notification says the answer is ready and opens that chat.
 */
class ChatEngine(private val app: Context, private val db: ChatDao, api: Provider, context: dev.kento.data.memory.ChatContext,
    research: dev.kento.data.web.Research, media: dev.kento.data.media.LocalMedia, scheduleMemory: () -> Unit,
    nameChat: suspend (Settings, String) -> String? = dev.kento.data.memory.ChatTitles(api)::suggest) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val generation = Generation(db, api, context, research, media, scheduleMemory, scope, nameChat)
    val sending = MutableStateFlow(false)
    internal var task: Job? = null
    /** Whether an activity of the app is started; set by the application's lifecycle callbacks. */
    @Volatile var visible = true

    init {
        // A pre-1.0 installation may still have notifications containing snippets of a conversation.
        scope.launch(Dispatchers.IO) {
            runCatching {
                val manager = app.getSystemService(NotificationManager::class.java)
                manager.activeNotifications.filter {
                    it.notification.channelId == READY && !it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).isNullOrBlank()
                }.forEach { manager.cancel(it.tag, it.id) }
            }
        }
    }

    /** A local inference server on the phone can work in airplane mode. LANs need no validated Internet. */
    internal fun canReach(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host }.getOrNull()
        if (host.equals("localhost", true) || host == "127.0.0.1" || host == "[::1]" || host == "::1") return true
        return runCatching { app.getSystemService(ConnectivityManager::class.java).activeNetwork != null }
            .getOrDefault(true)
    }

    /** Called by the privacy reset before the database is wiped. Leave this engine usable after welcome. */
    suspend fun stop() {
        val parent = scope.coroutineContext.job
        while (true) {
            val jobs = parent.children.toList()
            if (jobs.isEmpty()) break
            jobs.forEach { it.cancel() }
            jobs.joinAll()
        }
        task = null
        sending.value = false
        generation.live.value = null
        generation.trail.value = null
        generation.progress.value = ""
        GenerationService.release(app)
        runCatching {
            val manager = app.getSystemService(NotificationManager::class.java)
            manager.activeNotifications.filter { it.notification.channelId == READY }.forEach { manager.cancel(it.tag, it.id) }
        }
    }

    internal fun begin() = GenerationService.hold(app)

    internal fun end(chat: String) {
        GenerationService.release(app)
        if (visible) return
        scope.launch(Dispatchers.IO) {
            if (db.conversation(chat)?.temporary != false) return@launch
            val reply = runCatching { db.recent(chat, 1).first().firstOrNull() }.getOrNull() ?: return@launch
            if (reply.role != "assistant" || reply.state == "stopped") return@launch
            ready(chat, reply.state == "done")
        }
    }

    private fun ready(chat: String, ok: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(READY, tr("Готовые ответы"), NotificationManager.IMPORTANCE_DEFAULT))
        val open = app.packageManager.getLaunchIntentForPackage(app.packageName)?.apply {
            putExtra(OPEN_CHAT, chat)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val notification = Notification.Builder(app, READY)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(if (ok) tr("Ответ готов") else tr("Ответ не получен"))
            .setContentText(if (ok) null else tr("Откройте чат, чтобы повторить"))
            .setAutoCancel(true)
            .apply { open?.let { setContentIntent(PendingIntent.getActivity(app, chat.hashCode(), it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)) } }
            .build()
        runCatching { manager.notify(chat.hashCode(), notification) }
    }

    companion object {
        /** Intent extra with the chat a "ready" notification opens. */
        const val OPEN_CHAT = "dev.kento.OPEN_CHAT"
        private const val READY = "replies"
    }
}

/** Keeps the process in the foreground while a reply is being written, so Android does not cut it off. */
class GenerationService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, tr("Ответ в работе"), NotificationManager.IMPORTANCE_MIN))
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(tr("Kento отвечает…"))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .apply {
                packageManager.getLaunchIntentForPackage(packageName)?.let {
                    setContentIntent(PendingIntent.getActivity(this@GenerationService, 0, it, PendingIntent.FLAG_IMMUTABLE))
                }
            }.build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(2, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(2, notification)
            foreground = true
        } catch (_: RuntimeException) {
            // Android refused a foreground start (background limits): the reply still runs while the process lives.
            stopSelfResult(startId)
        }
        // The reply ended before Android delivered this start; only now may the service go (see [release]).
        if (!wanted) release(this)
        return START_NOT_STICKY
    }

    /** Android 15 lets data-sync work hold the foreground for six hours a day; the reply goes on without it. */
    override fun onTimeout(startId: Int, fgsType: Int) = release(this)

    override fun onDestroy() {
        foreground = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    internal companion object {
        private const val CHANNEL = "generation"
        /** A reply is being written, and the service has reached the foreground. Both change on the main thread. */
        private var wanted = false
        private var foreground = false

        fun hold(context: Context) {
            wanted = true
            runCatching { context.startForegroundService(Intent(context, GenerationService::class.java)) }
        }

        /**
         * Android crashes the app when a service started for the foreground is stopped before it got there, which a
         * reply stopped or refused at once would do. Such a start is let through and ends itself in onStartCommand.
         */
        fun release(context: Context) {
            wanted = false
            if (!foreground) return
            foreground = false
            runCatching { context.stopService(Intent(context, GenerationService::class.java)) }
        }
    }
}

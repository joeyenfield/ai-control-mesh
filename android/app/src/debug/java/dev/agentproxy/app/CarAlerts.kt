package dev.agentproxy.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import androidx.car.app.connection.CarConnection
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.lifecycle.Observer
import org.json.JSONException
import java.io.IOException
import java.time.Instant
import java.util.Collections

/**
 * Agents waiting for you, as car messages you can answer by voice (private debug build only).
 *
 * While the phone is in the car, [AttentionPoller] asks each saved server every few seconds which
 * agents wait (`/api/terminals?open=1`), and posts each new wait as a MessagingStyle notification
 * with Reply and Mark as read: Android Auto reads it aloud, takes a dictated reply, reads it back,
 * and [CarReplyReceiver] types it into that terminal ([TerminalInput]). Reply is offered only where
 * the server says this user may type (`you.control`), and the server checks that again on send.
 */
internal object CarAlerts {
    const val CHANNEL = "car_agents"
    const val WATCH_CHANNEL = "car_watch"
    const val WATCH_ID = 7_301
    const val REPLY_KEY = "reply"
    const val ACTION_REPLY = "dev.agentproxy.app.CAR_REPLY"
    const val ACTION_READ = "dev.agentproxy.app.CAR_READ"
    const val EXTRA_SERVER = "server"
    const val EXTRA_SESSION = "session"
    const val EXTRA_KEY = "key"

    /** Waits answered or marked read, so the poller doesn't announce them again. Process lifetime. */
    val handled: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    fun notificationId(server: Server, sessionId: String) = (server.url + "#" + sessionId).hashCode()

    fun channels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL,
            context.getString(R.string.car_alerts_channel), NotificationManager.IMPORTANCE_HIGH))
        manager.createNotificationChannel(NotificationChannel(WATCH_CHANNEL,
            context.getString(R.string.car_watch_channel), NotificationManager.IMPORTANCE_MIN))
    }

    fun enabled(context: Context) = NotificationManagerCompat.from(context).areNotificationsEnabled()

    /**
     * Keeps watching for the rest of the drive. False when Android won't start a foreground service
     * from the background (Android 12+, unless the app's battery use is Unrestricted): the caller then
     * watches only while it is bound.
     */
    fun start(context: Context): Boolean = try {
        context.startForegroundService(Intent(context, CarAlertService::class.java))
        true
    } catch (exception: IllegalStateException) {
        // ForegroundServiceStartNotAllowedException (Android 12+) is one of these.
        Log.i("CarAlerts", "Foreground watch not allowed; watching while the car app is bound", exception)
        false
    }

    fun post(context: Context, server: Server, waiting: Waiting) {
        if (!enabled(context)) return
        val id = notificationId(server, waiting.sessionId)
        val me = Person.Builder().setName(context.getString(R.string.car_you)).build()
        val agent = Person.Builder().setKey(waiting.sessionId)
            .setName(if (waiting.machine.isBlank()) waiting.agent else context.getString(R.string.car_agent_on, waiting.agent, waiting.machine))
            .build()
        val text = when {
            waiting.kind == "question" && waiting.question.isNotBlank() -> waiting.question
            waiting.kind == "question" -> context.getString(R.string.car_asks)
            else -> context.getString(R.string.car_done)
        }
        val at = runCatching { Instant.parse(waiting.since).toEpochMilli() }.getOrDefault(System.currentTimeMillis())
        val style = NotificationCompat.MessagingStyle(me)
            .setConversationTitle(waiting.project.ifBlank { waiting.agent })
            .setGroupConversation(false)
            .addMessage(text, at, agent)
        val open = Intent(context, ConsoleActivity::class.java)
            .putExtra(ConsoleActivity.EXTRA_URL, server.url)
            .putExtra(ConsoleActivity.EXTRA_NAME, server.name)
            .putExtra(ConsoleActivity.EXTRA_PATH, "/terminals/" + Uri.encode(waiting.sessionId))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setSubText(server.name)
            .setContentIntent(PendingIntent.getActivity(context, id, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
            .addInvisibleAction(NotificationCompat.Action.Builder(0, context.getString(R.string.car_mark_read),
                broadcast(context, ACTION_READ, server, waiting, id, mutable = false))
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
                .setShowsUserInterface(false).build())
        if (waiting.canReply) {
            val input = RemoteInput.Builder(REPLY_KEY).setLabel(context.getString(R.string.car_reply)).build()
            builder.addAction(NotificationCompat.Action.Builder(0, context.getString(R.string.car_reply),
                broadcast(context, ACTION_REPLY, server, waiting, id, mutable = true))
                .addRemoteInput(input)
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                .setShowsUserInterface(false).build())
        }
        try {
            NotificationManagerCompat.from(context).notify(id, builder.build())
        } catch (exception: SecurityException) {
            Log.w("CarAlerts", "Notification permission withdrawn", exception)
        }
    }

    /** What happened to a reply, shown (and read out) in the same conversation. */
    fun result(context: Context, server: Server, sessionId: String, message: String) {
        if (!enabled(context)) return
        val me = Person.Builder().setName(context.getString(R.string.car_you)).build()
        val app = Person.Builder().setName(context.getString(R.string.car_media_name)).build()
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setStyle(NotificationCompat.MessagingStyle(me).addMessage(message, System.currentTimeMillis(), app))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setSubText(server.name)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(notificationId(server, sessionId), notification)
        } catch (exception: SecurityException) {
            Log.w("CarAlerts", "Notification permission withdrawn", exception)
        }
    }

    private fun broadcast(context: Context, action: String, server: Server, waiting: Waiting, id: Int, mutable: Boolean): PendingIntent {
        val intent = Intent(context, CarReplyReceiver::class.java).setAction(action)
            .putExtra(EXTRA_SERVER, server.url).putExtra(EXTRA_SESSION, waiting.sessionId).putExtra(EXTRA_KEY, waiting.key)
        // RemoteInput fills in the reply, so Reply's intent must be mutable; Mark as read's needn't be.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE)
        return PendingIntent.getBroadcast(context, id * 2 + if (mutable) 1 else 0, intent, flags)
    }
}

/** Polls the saved servers for waiting agents and keeps one notification per wait. */
internal class AttentionPoller(private val context: Context) {
    private val thread = HandlerThread("CarAttention").apply { start() }
    private val handler = Handler(thread.looper)
    // Notification id -> (server URL, the wait it shows).
    private val posted = mutableMapOf<Int, Pair<String, String>>()
    @Volatile private var running = false
    private val poll = object : Runnable {
        override fun run() {
            if (!running) return
            check()
            handler.postDelayed(this, POLL_MS)
        }
    }

    fun start() {
        if (running) return
        running = true
        CarAlerts.channels(context)
        handler.post(poll)
    }

    fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
        handler.post {
            // Leaving the car: its messages are stale now. The console's own alerts still work on the phone.
            posted.keys.forEach { NotificationManagerCompat.from(context).cancel(it) }
            posted.clear()
            thread.quitSafely()
        }
    }

    private fun check() {
        for (server in ServerStore(context).all().take(6)) {
            val waiting = try {
                getSignedIn(server, "/api/terminals?open=1")?.second?.let(Waiting::parse) ?: continue
            } catch (exception: IOException) {
                Log.w("CarAlerts", "Couldn't ask ${server.host} for waiting agents", exception)
                continue
            } catch (exception: JSONException) {
                continue
            }
            val ids = mutableSetOf<Int>()
            for (item in waiting) {
                val id = CarAlerts.notificationId(server, item.sessionId)
                ids += id
                if (posted[id]?.second == item.key || item.key in CarAlerts.handled) continue
                posted[id] = server.url to item.key
                CarAlerts.post(context, server, item)
            }
            // Agents that moved on: their question was answered, maybe on another screen.
            posted.filter { (id, wait) -> wait.first == server.url && id !in ids }.keys.forEach { id ->
                posted.remove(id)
                NotificationManagerCompat.from(context).cancel(id)
            }
        }
    }

    private companion object {
        const val POLL_MS = 8_000L
    }
}

/**
 * Keeps [AttentionPoller] running while the phone is projecting to a car, also when another app
 * is the car's media source, and stops when the car disconnects.
 */
class CarAlertService : Service() {
    private lateinit var poller: AttentionPoller
    private lateinit var connection: CarConnection
    private var seenCar = false
    private val main = Handler(android.os.Looper.getMainLooper())
    private val watch = Observer<Int> { type ->
        if (type == CarConnection.CONNECTION_TYPE_PROJECTION) seenCar = true
        else if (type == CarConnection.CONNECTION_TYPE_NOT_CONNECTED && seenCar) stopSelf()
    }

    override fun onCreate() {
        super.onCreate()
        CarAlerts.channels(this)
        val notification = NotificationCompat.Builder(this, CarAlerts.WATCH_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.car_watching))
            .setOngoing(true)
            .build()
        startForeground(CarAlerts.WATCH_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        poller = AttentionPoller(this).also { it.start() }
        connection = CarConnection(this)
        connection.type.observeForever(watch)
        // Started without a car connection (it never reported one): don't linger.
        main.postDelayed({ if (!seenCar) stopSelf() }, 120_000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        connection.type.removeObserver(watch)
        poller.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

/** A dictated reply (typed into the agent's terminal) or Mark as read, from the car or the phone. */
class CarReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val server = ServerStore(context).all().firstOrNull { it.url == intent.getStringExtra(CarAlerts.EXTRA_SERVER) } ?: return
        val sessionId = intent.getStringExtra(CarAlerts.EXTRA_SESSION) ?: return
        intent.getStringExtra(CarAlerts.EXTRA_KEY)?.let { CarAlerts.handled += it }
        val id = CarAlerts.notificationId(server, sessionId)
        if (intent.action == CarAlerts.ACTION_READ) {
            NotificationManagerCompat.from(context).cancel(id)
            return
        }
        if (intent.action != CarAlerts.ACTION_REPLY) return
        val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CarAlerts.REPLY_KEY)?.toString()?.trim()
        if (reply.isNullOrEmpty()) return
        val pending = goAsync()
        Thread {
            try {
                val error = TerminalInput.send(server, sessionId, Waiting.input(reply))
                if (error == null) {
                    NotificationManagerCompat.from(context).cancel(id)
                } else {
                    CarAlerts.result(context, server, sessionId, context.getString(R.string.car_reply_failed, error))
                }
            } finally {
                pending.finish()
            }
        }.start()
    }
}

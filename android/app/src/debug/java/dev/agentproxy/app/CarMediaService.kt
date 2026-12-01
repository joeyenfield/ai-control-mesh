package dev.agentproxy.app

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.browse.MediaBrowser.MediaItem
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.service.media.MediaBrowserService
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.concurrent.Executors

/**
 * Private debug build only: the session monitor as an Android Auto media app.
 *
 * Android Auto lists sideloaded Car App Library apps in real cars only when Play installed
 * them, but it still lists sideloaded media apps once its developer setting Unknown sources is
 * on. So the same read-only monitor is offered as a browse tree: servers, then each server's
 * recent sessions. Playing a session reads its summary aloud and shows its shared terminal as the
 * now-playing artwork (TerminalWatcher, TerminalArt), redrawn every couple of seconds while it changes.
 * Media artwork is the one picture Android Auto shows a sideloaded app; maps draw on a surface only
 * Car App Library navigation apps get, which real cars hide unless Play installed them.
 */
class CarMediaService : MediaBrowserService() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val refreshes = mutableMapOf<String, Runnable>()
    // What each listed item says when played, filled as the tree is browsed.
    private val speech = mutableMapOf<String, Pair<String, String>>()
    // Which session's terminal each listed session item opens.
    private val terminals = mutableMapOf<String, Pair<Server, String>>()
    private var watcher: TerminalWatcher? = null
    private var nowTitle = ""
    private var nowSubtitle = ""
    private var art: Bitmap? = null
    private var redrawPending = false
    // Watching for waiting agents here, when Android won't let CarAlertService run on its own.
    private var poller: AttentionPoller? = null
    private lateinit var session: MediaSession
    private lateinit var audio: AudioManager
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: Pair<String, String>? = null
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(speechAttributes).build()

    override fun onCreate() {
        super.onCreate()
        audio = getSystemService(AudioManager::class.java)
        session = MediaSession(this, "AgentSessions").apply {
            setCallback(Callbacks())
            setPlaybackState(state(PlaybackState.STATE_STOPPED))
        }
        sessionToken = session.sessionToken
        // Android Auto binds this service when the car opens the app: from then on, watch for agents
        // waiting for an answer, for the rest of the drive if Android allows a foreground service.
        if (!CarAlerts.start(this)) poller = AttentionPoller(this).also { it.start() }
    }

    override fun onDestroy() {
        poller?.stop()
        stopWatching()
        main.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        tts?.shutdown()
        audio.abandonAudioFocusRequest(focus)
        session.release()
        super.onDestroy()
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot? {
        if (!trusted(clientPackageName, clientUid)) {
            Log.w(TAG, "Refused media browser client $clientPackageName")
            return null
        }
        // Nothing to resume after a restart: sessions are live state, not a playlist.
        if (rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) == true) return null
        return BrowserRoot(ROOT, Bundle().apply {
            putBoolean(CONTENT_STYLE_SUPPORTED, true)
            putInt(CONTENT_STYLE_BROWSABLE, CONTENT_STYLE_LIST)
            putInt(CONTENT_STYLE_PLAYABLE, CONTENT_STYLE_LIST)
        })
    }

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaItem>>) {
        val servers = ServerStore(this).all()
        if (parentId == ROOT) {
            if (servers.isEmpty()) {
                result.sendResult(mutableListOf(message(SETUP, getString(R.string.car_setup))))
                return
            }
            val items = servers.take(MAX_SERVERS).mapTo(mutableListOf()) { server ->
                MediaItem(MediaDescription.Builder().setMediaId(SERVER + server.url)
                    .setTitle(server.name.take(64)).setSubtitle(server.host.take(64)).build(),
                    MediaItem.FLAG_BROWSABLE)
            }
            if (!CarAlerts.enabled(this)) items.add(0, message(NOTIFICATIONS, getString(R.string.car_notifications_off)))
            result.sendResult(items)
            return
        }
        val server = servers.firstOrNull { SERVER + it.url == parentId }
        if (server == null) {
            result.sendResult(mutableListOf(message(SETUP, getString(R.string.car_setup))))
            return
        }
        result.detach()
        worker.execute {
            val fetched = fetchSessions(server)
            main.post {
                result.sendResult(items(server, fetched))
                scheduleRefresh(parentId)
            }
        }
    }

    /** Only Android Auto itself, checked by its signing certificate, or this app. */
    private fun trusted(packageName: String, uid: Int): Boolean {
        if (uid == Process.myUid()) return true
        if (packageManager.getPackagesForUid(uid)?.contains(packageName) != true) return false
        return packageName == AUTO_PACKAGE && runCatching {
            packageManager.hasSigningCertificate(packageName, AUTO_CERT, PackageManager.CERT_INPUT_SHA256)
        }.getOrDefault(false)
    }

    // Re-list while Android Auto is subscribed: a notify with no subscriber loads nothing, so the
    // chain stops by itself once the server's list is closed.
    private fun scheduleRefresh(parentId: String) {
        refreshes.remove(parentId)?.let(main::removeCallbacks)
        val refresh = Runnable { refreshes.remove(parentId); notifyChildrenChanged(parentId) }
        refreshes[parentId] = refresh
        main.postDelayed(refresh, REFRESH_MS)
    }

    private fun items(server: Server, fetched: SessionFetch): MutableList<MediaItem> {
        if (fetched is SessionFetch.Failed) return mutableListOf(message(ERROR + server.url, getString(fetched.message)))
        val sessions = (fetched as SessionFetch.Loaded).sessions
        if (sessions.isEmpty()) return mutableListOf(message(EMPTY + server.url, getString(R.string.car_empty)))
        val open = sessions.count { !it.ended }
        val overview = getString(R.string.car_overview, open, sessions.size - open)
        val items = mutableListOf(message(OVERVIEW + server.url, overview, server.name.take(64)))
        sessions.take(MAX_SESSIONS).forEachIndexed { index, item ->
            val status = getString(when {
                item.failed -> R.string.car_error
                item.ended -> R.string.car_ended
                else -> R.string.car_open
            })
            val title = listOf(item.client, item.project).filter { it.isNotBlank() }.joinToString(" - ").take(64)
            val detail = getString(R.string.car_session_status, status, item.requests)
            val subtitle = listOf(detail, item.model.take(64)).filter { it.isNotBlank() }.joinToString(" · ")
            val spoken = getString(R.string.car_session_spoken, item.client,
                item.project.ifBlank { getString(R.string.car_no_project) }, status, item.requests) +
                if (item.model.isBlank()) "" else " " + getString(R.string.car_model_spoken, item.model)
            val id = "$SESSION$index|${server.url}"
            speech[id] = title to spoken
            if (item.id.isNotBlank()) terminals[id] = server to item.id else terminals.remove(id)
            items += MediaItem(MediaDescription.Builder().setMediaId(id).setTitle(title)
                .setSubtitle(subtitle).build(), MediaItem.FLAG_PLAYABLE)
        }
        return items
    }

    private fun message(id: String, text: String, title: String? = null): MediaItem {
        speech[id] = (title ?: text) to text
        return MediaItem(MediaDescription.Builder().setMediaId(id).setTitle(title ?: text)
            .apply { if (title != null) setSubtitle(text) }.build(), MediaItem.FLAG_PLAYABLE)
    }

    private fun speak(item: Pair<String, String>) {
        val engine = tts ?: TextToSpeech(this) { status ->
            main.post {
                ttsReady = status == TextToSpeech.SUCCESS
                val waiting = pendingSpeech
                pendingSpeech = null
                if (ttsReady && waiting != null) speak(waiting) else if (!ttsReady) stopSpeaking()
            }
        }.also { created ->
            created.setAudioAttributes(speechAttributes)
            created.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { main.post { stopSpeaking() } }
                @Deprecated("Required override") override fun onError(utteranceId: String?) { main.post { stopSpeaking() } }
            })
            tts = created
        }
        if (watcher == null) publish(item.first, item.second, null)
        session.isActive = true
        session.setPlaybackState(state(PlaybackState.STATE_PLAYING))
        if (!ttsReady) {
            pendingSpeech = item
            return
        }
        audio.requestAudioFocus(focus)
        engine.speak(item.second, TextToSpeech.QUEUE_FLUSH, null, "session")
    }

    private fun stopSpeaking() {
        pendingSpeech = null
        tts?.stop()
        audio.abandonAudioFocusRequest(focus)
        // A terminal being watched stays on the now-playing screen after the summary is read.
        if (watcher == null) session.setPlaybackState(state(PlaybackState.STATE_STOPPED))
    }

    private fun publish(title: String, subtitle: String, picture: Bitmap?) {
        nowTitle = title
        nowSubtitle = subtitle
        session.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, getString(R.string.car_media_name))
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, subtitle)
            .apply {
                if (picture != null) {
                    putBitmap(MediaMetadata.METADATA_KEY_ART, picture)
                    putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, picture)
                }
            }.build())
    }

    /** Shows this session's terminal as the artwork until stopped or another session is played. */
    private fun watch(server: Server, sessionId: String, title: String, subtitle: String) {
        stopWatching()
        art = TerminalArt.message(getString(R.string.car_terminal_connecting))
        publish(title, subtitle, art)
        session.isActive = true
        session.setPlaybackState(state(PlaybackState.STATE_PLAYING))
        lateinit var created: TerminalWatcher
        created = TerminalWatcher(server, sessionId) { change -> main.post { changed(created, change) } }
        watcher = created
        created.start()
    }

    private fun changed(source: TerminalWatcher, change: TerminalWatcher.State) {
        if (watcher !== source) return
        when (change) {
            is TerminalWatcher.State.Connecting -> {}
            is TerminalWatcher.State.Problem -> {
                art = TerminalArt.message(getString(change.message))
                publish(nowTitle, nowSubtitle, art)
            }
            is TerminalWatcher.State.Updated -> if (!redrawPending) {
                // Output arrives in bursts: draw at most every REDRAW_MS, with what's there by then.
                redrawPending = true
                main.postDelayed({ redraw(source) }, REDRAW_MS)
            }
        }
    }

    private fun redraw(source: TerminalWatcher) {
        redrawPending = false
        if (watcher !== source) return
        art = synchronized(source.screen) { TerminalArt.render(source.screen) }
        publish(nowTitle, nowSubtitle, art)
    }

    private fun stopWatching() {
        watcher?.stop()
        watcher = null
        art = null
        redrawPending = false
    }

    private fun state(value: Int) = PlaybackState.Builder()
        .setActions(PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PLAY_FROM_SEARCH or
            PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP)
        .setState(value, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build()

    private inner class Callbacks : MediaSession.Callback() {
        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            val item = speech[mediaId] ?: return
            val terminal = terminals[mediaId]
            if (terminal != null) watch(terminal.first, terminal.second, item.first, item.second) else stopWatching()
            speak(item)
        }

        override fun onPlay() {
            // Play with nothing chosen repeats the last thing listed, else says how to start.
            val last = speech.entries.lastOrNull()?.value
            speak(last ?: (getString(R.string.car_media_name) to getString(R.string.car_media_hint)))
        }

        // "Play <server> on AI Control Mesh sessions": that server's open and ended counts, read aloud.
        override fun onPlayFromSearch(query: String?, extras: Bundle?) {
            val servers = ServerStore(this@CarMediaService).all()
            val wanted = query.orEmpty().trim()
            val server = servers.firstOrNull { wanted.isNotEmpty() && it.name.contains(wanted, ignoreCase = true) }
                ?: servers.firstOrNull()
            if (server == null) {
                speak(getString(R.string.car_media_name) to getString(R.string.car_setup))
                return
            }
            worker.execute {
                val text = when (val fetched = fetchSessions(server)) {
                    is SessionFetch.Failed -> getString(fetched.message)
                    is SessionFetch.Loaded -> fetched.sessions.count { !it.ended }.let { open ->
                        getString(R.string.car_overview, open, fetched.sessions.size - open)
                    }
                }
                main.post { speak(server.name.take(64) to "${server.name}. $text") }
            }
        }

        override fun onPause() { stopWatching(); stopSpeaking() }
        override fun onStop() { stopWatching(); stopSpeaking() }
    }

    private companion object {
        const val TAG = "CarMedia"
        const val ROOT = "root"
        const val SERVER = "server|"
        const val SESSION = "session|"
        const val OVERVIEW = "overview|"
        const val ERROR = "error|"
        const val EMPTY = "empty|"
        const val SETUP = "setup"
        const val NOTIFICATIONS = "notifications"
        const val MAX_SERVERS = 6
        const val MAX_SESSIONS = 8
        const val REFRESH_MS = 15_000L
        const val REDRAW_MS = 2_000L
        const val AUTO_PACKAGE = "com.google.android.projection.gearhead"
        // Android Auto's release signing certificate (SHA-256), as in CarSessionsService.
        val AUTO_CERT: ByteArray = "fdb00c43dbde8b51cb312aa81d3b5fa17713adb94b28f598d77f8eb89daceedf"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        const val CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        const val CONTENT_STYLE_BROWSABLE = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        const val CONTENT_STYLE_PLAYABLE = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        const val CONTENT_STYLE_LIST = 1
        val speechAttributes: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    }
}

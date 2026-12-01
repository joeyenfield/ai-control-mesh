package dev.agentproxy.app

import android.util.Log
import android.webkit.CookieManager
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.net.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Watches one session's shared terminal, read-only, through the console's own viewer socket
 * (`/api/terminals/<id>/view`), with the WebView's sign-in cookie for that API. The server replays
 * the terminal's output and then streams it; this feeds it into a [TerminalScreen]. It never sends
 * input: the only messages it could send are input and kill, and it sends neither.
 *
 * The server closes a viewer whose sign-in expired (4410) or was refused (4401); the watcher then
 * renews the sign-in as the console does and reconnects. Any other drop reconnects after a pause.
 */
internal class TerminalWatcher(
    private val server: Server,
    private val sessionId: String,
    private val changed: (State) -> Unit,
) {
    sealed class State {
        object Connecting : State()
        object Updated : State()
        data class Problem(val message: Int) : State()
    }

    val screen = TerminalScreen(80, 24)
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var active = true
    private var socket: WebSocket? = null
    private var failures = 0

    fun start() {
        changed(State.Connecting)
        worker.execute { connect() }
    }

    fun stop() {
        active = false
        socket?.close(1000, null)
        socket = null
        worker.shutdownNow()
    }

    private fun connect() {
        if (!active) return
        val api = apiBase(server)
        val http = "$api/api/terminals/${android.net.Uri.encode(sessionId)}/view"
        val request = Request.Builder().url(http.replaceFirst("http", "ws"))
            .apply { CookieManager.getInstance().getCookie(http)?.let { header("Cookie", it) } }
            .build()
        socket = client.newWebSocket(request, Listener(api))
    }

    private fun retry(delaySeconds: Long, renew: String? = null) {
        if (!active) return
        failures++
        try {
            worker.execute {
                if (renew != null && !renewSignIn(renew)) {
                    changed(State.Problem(R.string.car_sign_in))
                    return@execute
                }
                try {
                    Thread.sleep(TimeUnit.SECONDS.toMillis(delaySeconds * failures.coerceAtMost(6)))
                } catch (interrupted: InterruptedException) {
                    return@execute
                }
                connect()
            }
        } catch (rejected: java.util.concurrent.RejectedExecutionException) {
            // Stopped meanwhile.
        }
    }

    private inner class Listener(private val api: String) : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!active) return
            val message = runCatching { JSONObject(text) }.getOrNull() ?: return
            val size = message.optJSONObject("terminal") ?: message
            synchronized(screen) {
                when (message.optString("type")) {
                    // A fresh replay starts the screen over, at the terminal's size.
                    "replay" -> if (!message.optBoolean("resumed")) screen.feed(RESET)
                    "state", "resize" -> if (size.has("cols") && size.has("rows")) screen.resize(size.optInt("cols"), size.optInt("rows"))
                }
            }
            if (message.optString("type") == "replayed") {
                failures = 0
                changed(State.Updated)
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!active) return
            synchronized(screen) { screen.feed(bytes.toByteArray()) }
            changed(State.Updated)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            closed(code)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w("CarTerminal", "Terminal view failed (${response?.code})", t)
            if (!active) return
            if (response?.code == 401 || response?.code == 403) {
                retry(1, renew = api)
            } else {
                changed(State.Problem(R.string.car_terminal_reconnecting))
                retry(3)
            }
        }

        private fun closed(code: Int) {
            if (!active) return
            when (code) {
                CLOSE_NOT_FOUND -> changed(State.Problem(R.string.car_terminal_none))
                CLOSE_FORBIDDEN -> changed(State.Problem(R.string.car_terminal_none))
                CLOSE_UNAUTHORIZED, CLOSE_EXPIRED -> retry(1, renew = api)
                else -> retry(2)
            }
        }
    }

    private companion object {
        const val CLOSE_UNAUTHORIZED = 4401
        const val CLOSE_FORBIDDEN = 4403
        const val CLOSE_NOT_FOUND = 4404
        const val CLOSE_EXPIRED = 4410
        val RESET = "\u001bc".toByteArray()
        val client: OkHttpClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}

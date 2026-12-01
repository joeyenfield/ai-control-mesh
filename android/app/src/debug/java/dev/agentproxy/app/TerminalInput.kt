package dev.agentproxy.app

import android.webkit.CookieManager
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Types one message into a session's terminal, as the console's text box does: the viewer socket,
 * then `{"type": "input", ...}`. The server checks on every message that this user may type into
 * the session (sharing), and answers `{"type": "error"}` when it can't deliver it.
 *
 * Blocking; run it off the main thread. Returns null once sent, else why not.
 */
internal object TerminalInput {
    private const val CLOSE_EXPIRED = 4410
    private const val CLOSE_UNAUTHORIZED = 4401

    private val client: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    fun send(server: Server, sessionId: String, message: JSONObject): String? {
        val api = apiBase(server)
        val first = attempt(api, sessionId, message)
        if (first != SIGN_IN) return first
        if (!renewSignIn(api)) return "Sign in on the phone while parked."
        return attempt(api, sessionId, message).takeIf { it != SIGN_IN } ?: "Sign in on the phone while parked."
    }

    private const val SIGN_IN = "\u0000sign-in"

    private fun attempt(api: String, sessionId: String, message: JSONObject): String? {
        val http = "$api/api/terminals/${android.net.Uri.encode(sessionId)}/view"
        val request = Request.Builder().url(http.replaceFirst("http", "ws"))
            .apply { CookieManager.getInstance().getCookie(http)?.let { header("Cookie", it) } }
            .build()
        val done = CountDownLatch(1)
        var outcome: String? = "The agent's terminal didn't answer."
        val socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!webSocket.send(message.toString())) {
                    outcome = "Couldn't send to the agent."
                    done.countDown()
                    return
                }
                // Sent; give the server a moment to say it couldn't deliver it.
                outcome = null
                Thread {
                    try { Thread.sleep(2500) } catch (_: InterruptedException) {}
                    done.countDown()
                }.start()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val reply = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (reply.optString("type") == "error") {
                    outcome = reply.optString("message").ifBlank { "The agent didn't take it." }.take(200)
                    done.countDown()
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (outcome == null && code < 4000) return
                outcome = when (code) {
                    CLOSE_EXPIRED, CLOSE_UNAUTHORIZED -> SIGN_IN
                    4403 -> "You can watch this session but not type into it."
                    4404 -> "This session has no shared terminal."
                    else -> outcome ?: reason.ifBlank { "The connection closed." }
                }
                done.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (outcome == null) { done.countDown(); return }
                outcome = if (response?.code == 401 || response?.code == 403) SIGN_IN else "Couldn't reach the server."
                done.countDown()
            }
        })
        done.await(20, TimeUnit.SECONDS)
        socket.close(1000, null)
        return outcome
    }
}

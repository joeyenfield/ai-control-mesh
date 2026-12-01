package dev.agentproxy.app

import android.util.Log
import android.webkit.CookieManager
import org.json.JSONException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** What one `GET /api/sessions` gave the car screens: the sessions, or a message to show instead. */
internal sealed class SessionFetch {
    data class Loaded(val sessions: List<CarSessionData>) : SessionFetch()
    data class Failed(val message: Int) : SessionFetch()
}

/** The WebView's cookie for this exact API URL. Call it on the main thread. */
internal fun sessionCookie(server: Server): String? =
    CookieManager.getInstance().getCookie(sessionsUrl(server))

private fun sessionsUrl(server: Server) = "${server.url}/api/sessions"

/** Blocking; run it off the main thread. Shared by the template and media car services. */
internal fun fetchSessions(server: Server, cookie: String?): SessionFetch {
    try {
        val connection = URL(sessionsUrl(server)).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 4000
            connection.readTimeout = 4000
            // Never forward the WebView's sign-in to a redirect destination.
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            if (cookie != null) connection.setRequestProperty("Cookie", cookie)
            return when (connection.responseCode) {
                200 -> connection.inputStream.use { input ->
                    val body = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (body.size() + count > 2_000_000) throw IOException("Session response too large")
                        body.write(buffer, 0, count)
                    }
                    SessionFetch.Loaded(CarSessionData.parse(body.toString("UTF-8")))
                }
                401, 403 -> SessionFetch.Failed(R.string.car_sign_in)
                else -> throw IOException("Session HTTP status ${connection.responseCode}")
            }
        } finally {
            connection.disconnect()
        }
    } catch (exception: IOException) {
        Log.w("CarSessions", "Session request failed", exception)
        return SessionFetch.Failed(R.string.car_failed)
    } catch (exception: JSONException) {
        Log.w("CarSessions", "Invalid session response", exception)
        return SessionFetch.Failed(R.string.car_bad_response)
    }
}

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

private fun sessionsUrl(api: String) = "$api/api/sessions"
private fun refreshUrl(api: String) = "$api/api/auth/refresh"

// The API each saved address resolved to, so the status lookup isn't repeated on every refresh.
private val apiBases = java.util.concurrent.ConcurrentHashMap<String, String>()

/**
 * Where this server's sign-in cookies live. With split hosting the saved address (example.com) isn't
 * the API the console calls (api.example.com), and the cookies are only on the latter. The saved
 * address names that API in its sign-in callbacks (`authIssuer`), as the console WebView uses them,
 * so take the first of the saved address and those callbacks' origins that holds a cookie.
 */
internal fun apiBase(server: Server): String {
    apiBases[server.url]?.takeIf { hasSignIn(it) }?.let { return it }
    if (hasSignIn(server.url)) return server.url.also { apiBases[server.url] = it }
    val candidates = runCatching { authIssuer(server.url)?.apis }.getOrNull().orEmpty()
        .mapNotNull { address -> runCatching { URL(address) }.getOrNull() }
        .map { url -> URL(url.protocol, url.host, url.port, "").toString().trimEnd('/') }
        .distinct()
    val found = candidates.firstOrNull { it != server.url && hasSignIn(it) } ?: return server.url
    apiBases[server.url] = found
    return found
}

private fun hasSignIn(api: String): Boolean {
    val cookies = CookieManager.getInstance()
    return !cookies.getCookie(sessionsUrl(api)).isNullOrEmpty() || !cookies.getCookie(refreshUrl(api)).isNullOrEmpty()
}

/**
 * Blocking; run it off the main thread. Shared by the template and media car services.
 *
 * The access cookie lasts only as long as its token (30 minutes), and the console page renews it
 * while it is open. In the car the console usually isn't, so a 401 renews it here the same way
 * (`POST /api/auth/refresh` with the refresh cookie, which is scoped to /api/auth), stores the
 * rotated cookies back in the WebView's cookie jar for the console to use too, and retries once.
 */
internal fun fetchSessions(server: Server): SessionFetch {
    try {
        val api = apiBase(server)
        val first = getSessions(api)
        if (first != null) return first
        if (!renewSignIn(api)) return SessionFetch.Failed(R.string.car_sign_in)
        return getSessions(api) ?: SessionFetch.Failed(R.string.car_sign_in)
    } catch (exception: IOException) {
        Log.w("CarSessions", "Session request failed", exception)
        return SessionFetch.Failed(R.string.car_failed)
    } catch (exception: JSONException) {
        Log.w("CarSessions", "Invalid session response", exception)
        return SessionFetch.Failed(R.string.car_bad_response)
    }
}

/**
 * Any signed-in GET on the server's API (path starts with /api/), renewing the sign-in once as
 * [fetchSessions] does. Returns the API it used and the body, or null when the phone isn't signed in.
 * Blocking; throws IOException on network and server errors.
 */
internal fun getSignedIn(server: Server, path: String): Pair<String, String>? {
    val api = apiBase(server)
    getBody(api + path)?.let { return api to it }
    if (!renewSignIn(api)) return null
    return getBody(api + path)?.let { api to it }
}

private fun getBody(url: String): String? {
    val connection = open(url)
    try {
        connection.setRequestProperty("Accept", "application/json")
        return when (connection.responseCode) {
            200 -> readBounded(connection)
            401, 403 -> null
            else -> throw IOException("HTTP status ${connection.responseCode}")
        }
    } finally {
        connection.disconnect()
    }
}

/** The sessions, or null when the server wants a (renewed) sign-in. */
private fun getSessions(api: String): SessionFetch? {
    val connection = open(sessionsUrl(api))
    try {
        connection.setRequestProperty("Accept", "application/json")
        return when (connection.responseCode) {
            200 -> SessionFetch.Loaded(CarSessionData.parse(readBounded(connection)))
            401, 403 -> null
            else -> throw IOException("Session HTTP status ${connection.responseCode}")
        }
    } finally {
        connection.disconnect()
    }
}

/** Renews the access cookie from the refresh cookie, as the console does. False when that sign-in is gone. */
internal fun renewSignIn(api: String): Boolean {
    val url = refreshUrl(api)
    if (CookieManager.getInstance().getCookie(url).isNullOrEmpty()) return false
    val connection = open(url)
    try {
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("Content-Type", "application/json")
        connection.outputStream.use { it.write("{}".toByteArray()) }
        val status = connection.responseCode
        // Store the rotated cookies even on a 401: the server then clears the sign-in it dropped.
        val cookies = CookieManager.getInstance()
        connection.headerFields.entries
            .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
            .flatMap { it.value }
            .forEach { cookies.setCookie(url, it) }
        cookies.flush()
        if (status == 200) return true
        if (status == 401 || status == 403) return false
        throw IOException("Sign-in renewal HTTP status $status")
    } finally {
        connection.disconnect()
    }
}

// Each request carries the WebView's cookies for its own exact URL and nothing else.
private fun open(url: String): HttpURLConnection {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 4000
    connection.readTimeout = 6000
    // Never forward the WebView's sign-in to a redirect destination.
    connection.instanceFollowRedirects = false
    connection.useCaches = false
    CookieManager.getInstance().getCookie(url)?.let { connection.setRequestProperty("Cookie", it) }
    return connection
}

private fun readBounded(connection: HttpURLConnection): String = connection.inputStream.use { input ->
    val body = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (body.size() + count > 2_000_000) throw IOException("Session response too large")
        body.write(buffer, 0, count)
    }
    body.toString("UTF-8")
}

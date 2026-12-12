package pl.lawinski.xiaomicam

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Native Xiaomi QR sign-in for the alert authorization, the same login the Xiaomi OAuth page
 * would show: the authorize URL redirects to `pass/serviceLogin`, that response carries the
 * signed login parameters, and `longPolling/loginUrl` returns the QR URL and the long-poll URL.
 * After the phone approves, the redirect chain either reaches `homeassistant.local` with the
 * authorization code, or stops at Xiaomi's front-end consent page. The consent page is a
 * JavaScript app, so the caller hands it to [AlertAuthActivity] once; after that the same
 * device is remembered and later logins go straight through.
 *
 * Cookies are kept here instead of in the process-wide [java.net.CookieHandler]: the alert
 * service may refresh its own token at the same time, and a shared handler would mix the two
 * sessions. The [webViewCookies] string is also what the consent WebView needs.
 */
class AlertQrLogin(private val deviceId: String) {

    private val cookies = LinkedHashMap<String, String>()
    private var lastUserId: String? = null
    private var lastPassToken: String? = null

    data class Challenge(val loginUrl: String, val pollUrl: String, val timeoutSeconds: Long)

    sealed class Resolution {
        data class Code(val code: String) : Resolution()
        data class Consent(val url: String, val cookies: String) : Resolution()
        data class Failure(val message: String) : Resolution()
    }

    fun start(): Challenge {
        val first = request(XiaomiOAuth.authUrl(deviceId) + "&skip_confirm=true")
        val loginPage = first.location
            ?: throw IOException("authorize answered ${first.status} without a login page")
        val service = getJson(appendJson(loginPage))
        val code = service.optInt("code", -1)
        if (code != 0 && code != 70016) {
            throw IOException(service.optString("description", "login parameters failed"))
        }
        val sign = service.optString("_sign")
        val sid = service.optString("sid")
        val qs = service.optString("qs")
        val callback = service.optString("callback")
        val serviceParam = service.optString("serviceParam")
        if (sign.isEmpty() || sid.isEmpty() || qs.isEmpty() || callback.isEmpty()) {
            throw IOException("login parameters are incomplete")
        }
        val query = listOf(
            "_group" to "DEFAULT",
            "_qrsize" to "480",
            "qs" to qs,
            "bizDeviceType" to "",
            "callback" to callback,
            "_hasLogo" to "false",
            "theme" to "",
            "sid" to sid,
            "needTheme" to "false",
            "showActiveX" to "false",
            "serviceParam" to serviceParam,
            "_locale" to "zh_CN",
            "_sign" to sign,
            "_dc" to System.currentTimeMillis().toString(),
        ).joinToString("&") { (key, value) -> "$key=${encode(value)}" }

        val data = getJson("https://account.xiaomi.com/longPolling/loginUrl?$query")
        if (data.optInt("code", -1) != 0) {
            throw IOException(data.optString("description", "QR request failed"))
        }
        val loginUrl = data.optString("loginUrl")
        val pollUrl = data.optString("lp")
        if (loginUrl.isEmpty() || pollUrl.isEmpty()) throw IOException("QR response has no image or poll URL")
        return Challenge(loginUrl, pollUrl, data.optLong("timeout", 300L).coerceIn(30L, 300L))
    }

    /** Returns the redirect URL once the phone approves; null while the QR is still waiting. */
    fun poll(challenge: Challenge): String? {
        val response = request(challenge.pollUrl, readTimeoutMs = 40_000)
        // Some Xiaomi sessions answer the long poll with the STS redirect itself instead of a
        // JSON body; the browser flow follows that redirect, so accept it here too.
        if (response.status in 300..399 && !response.location.isNullOrEmpty()) {
            return response.location
        }
        if (response.status != 200) throw IOException("HTTP ${response.status}")
        val data = JSONObject(response.body.substringAfter("&&&START&&&").trim())
        data.optString("userId").takeIf { it.isNotEmpty() }?.let { lastUserId = it }
        data.optString("passToken").takeIf { it.isNotEmpty() }?.let { lastPassToken = it }
        val code = data.optInt("code", -1)
        if (code != 0 && code != 70016) {
            throw IOException(data.optString("description", "QR was not approved"))
        }
        return data.optString("location").takeIf { it.isNotEmpty() }
    }

    /**
     * Follows the approval redirect. The code is captured without requesting the unreachable
     * `homeassistant.local`; the consent page is reported so the caller can show it once.
     */
    fun resolve(location: String): Resolution {
        var url = location
        repeat(12) {
            val parsed = runCatching { URI(url) }.getOrNull()
                ?: return Resolution.Failure("invalid redirect")
            if (parsed.host.equals("homeassistant.local", ignoreCase = true)) {
                val code = queryValue(parsed.rawQuery, "code")
                    ?: return Resolution.Failure("authorization code missing")
                val state = queryValue(parsed.rawQuery, "state")
                if (state != null && state != XiaomiOAuth.stateFor(deviceId)) {
                    return Resolution.Failure("authorization state changed")
                }
                return Resolution.Code(code)
            }
            val response = request(url)
            val path = parsed.path.orEmpty()
            if (response.status in 200..299 && path.contains("/fe/service/oauth2/authorize")) {
                return Resolution.Consent(url, cookieHeader())
            }
            val next = response.location
                ?: return Resolution.Failure("redirect chain stopped at $path")
            url = runCatching { URL(URL(url), next).toString() }
                .getOrElse { return Resolution.Failure("invalid redirect target") }
        }
        return Resolution.Failure("too many redirects")
    }

    fun userId(): String? = cookies["userId"]?.takeIf { it.isNotEmpty() } ?: lastUserId

    fun passToken(): String? = cookies["passToken"]?.takeIf { it.isNotEmpty() } ?: lastPassToken

    fun webViewCookies(): String = cookieHeader()

    private fun getJson(url: String, readTimeoutMs: Int = 20_000): JSONObject {
        val response = request(url, readTimeoutMs)
        if (response.status != 200) throw IOException("HTTP ${response.status}")
        val text = response.body.substringAfter("&&&START&&&").trim()
        return JSONObject(text)
    }

    private data class Response(val status: Int, val location: String?, val body: String)

    private fun request(url: String, readTimeoutMs: Int = 20_000): Response {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = readTimeoutMs
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept-Encoding", "identity")
            cookieHeader().takeIf { it.isNotEmpty() }?.let {
                connection.setRequestProperty("Cookie", it)
            }
            val status = connection.responseCode
            absorbCookies(connection.headerFields)
            val body = if (status in 200..299) {
                connection.inputStream.bufferedReader().use { it.readText() }
            } else {
                connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            }
            return Response(status, connection.getHeaderField("Location"), body)
        } finally {
            connection.disconnect()
        }
    }

    private fun absorbCookies(fields: Map<String, List<String>>?) {
        fields?.forEach { (key, values) ->
            if (key.equals("Set-Cookie", ignoreCase = true)) {
                values.forEach { raw ->
                    val first = raw.substringBefore(';').trim()
                    val name = first.substringBefore('=', "").trim()
                    val value = first.substringAfter('=', "").trim()
                    if (name.isNotEmpty()) {
                        if (value.isEmpty() || value == "EXPIRED") cookies.remove(name)
                        else cookies[name] = value
                    }
                }
            }
        }
    }

    private fun cookieHeader(): String =
        cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

    private fun appendJson(url: String): String =
        url + (if ('?' in url) "&" else "?") + "_json=true"

    private fun queryValue(rawQuery: String?, name: String): String? =
        rawQuery?.split('&')?.firstOrNull { it.substringBefore('=') == name }
            ?.substringAfter('=', "")
            ?.takeIf { it.isNotEmpty() }
            ?.let { URLDecoder.decode(it, "UTF-8") }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 12; Xiaomi Pad) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}

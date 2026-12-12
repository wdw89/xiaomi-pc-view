package pl.lawinski.xiaomicam

import android.annotation.SuppressLint
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The Xiaomi OAuth token for the cloud MQTT broker. It is not the Mi Home token the camera
 * engine uses: Xiaomi has no documented path from one to the other (see the Aerial camera
 * design), so the alerts need their own authorization. Tokens are encrypted with a key that
 * never leaves the Android Keystore.
 */
data class MqttAuth(
    val deviceId: String,
    val region: String,
    val accessToken: String?,
    val refreshToken: String?,
    val expiresAt: Long,
    val lifetimeMs: Long,
    val needsReauth: Boolean,
) {
    val authorized: Boolean get() = !accessToken.isNullOrEmpty()
    val expiresInSeconds: Long get() = ((expiresAt - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
    val refreshDue: Boolean
        get() = authorized && System.currentTimeMillis() >= expiresAt - (lifetimeMs * (1.0 - XiaomiOAuth.REFRESH_AT)).toLong()
}

object MqttAuthStore {
    private const val PREFS = "camera_alert_auth"
    private const val KEY_ALIAS = "xiaomi_cam_alert_mqtt"

    private const val KEY_DEVICE = "device_id"
    private const val KEY_REGION = "region"
    private const val KEY_ACCESS = "access_token"
    private const val KEY_REFRESH = "refresh_token"
    private const val KEY_EXPIRES = "expires_at"
    private const val KEY_LIFETIME = "lifetime_ms"
    private const val KEY_REAUTH = "needs_reauth"

    fun deviceId(context: Context): String {
        val prefs = prefs(context)
        prefs.getString(KEY_DEVICE, null)?.let { return it }
        val id = "ha." + UUID.randomUUID().toString().replace("-", "")
        prefs.edit().putString(KEY_DEVICE, id).apply()
        return id
    }

    fun load(context: Context): MqttAuth {
        val prefs = prefs(context)
        val device = deviceId(context)
        val region = prefs.getString(KEY_REGION, null) ?: "cn"
        val access = prefs.getString(KEY_ACCESS, null)?.let { KeystoreSecret.decrypt(KEY_ALIAS, it) }
        val refresh = prefs.getString(KEY_REFRESH, null)?.let { KeystoreSecret.decrypt(KEY_ALIAS, it) }
        return MqttAuth(
            deviceId = device,
            region = region,
            accessToken = access,
            refreshToken = refresh,
            expiresAt = prefs.getLong(KEY_EXPIRES, 0L),
            lifetimeMs = prefs.getLong(KEY_LIFETIME, 0L),
            needsReauth = prefs.getBoolean(KEY_REAUTH, false),
        )
    }

    fun save(context: Context, region: String, accessToken: String, refreshToken: String?, expiresInSeconds: Long) {
        val now = System.currentTimeMillis()
        val lifetime = (expiresInSeconds * 1000).coerceAtLeast(60_000)
        prefs(context).edit()
            .putString(KEY_REGION, region)
            .putString(KEY_ACCESS, KeystoreSecret.encrypt(KEY_ALIAS, accessToken))
            .apply {
                if (!refreshToken.isNullOrEmpty()) putString(KEY_REFRESH, KeystoreSecret.encrypt(KEY_ALIAS, refreshToken))
            }
            .putLong(KEY_EXPIRES, now + lifetime)
            .putLong(KEY_LIFETIME, lifetime)
            .putBoolean(KEY_REAUTH, false)
            .apply()
    }

    fun markNeedsReauth(context: Context, needed: Boolean) {
        prefs(context).edit().putBoolean(KEY_REAUTH, needed).apply()
    }

    fun clear(context: Context) {
        prefs(context).edit()
            .remove(KEY_ACCESS)
            .remove(KEY_REFRESH)
            .remove(KEY_EXPIRES)
            .remove(KEY_LIFETIME)
            .remove(KEY_REAUTH)
            .apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/**
 * AES-GCM with a key that never leaves the Android Keystore. A token that cannot be decrypted
 * (keystore reset, restored backup) is treated as no token.
 */
@SuppressLint("NewApi")
internal object KeystoreSecret {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_SIZE = 12

    fun encrypt(alias: String, plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(alias))
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + body, Base64.NO_WRAP)
    }

    fun decrypt(alias: String, encoded: String): String? = try {
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(alias), GCMParameterSpec(128, raw, 0, IV_SIZE))
        String(cipher.doFinal(raw, IV_SIZE, raw.size - IV_SIZE), Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }

    private fun key(alias: String): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }
}

class OAuthException(message: String) : Exception(message)

/**
 * Xiaomi's OAuth2 endpoints for the cloud MQTT broker, the same client the Home Assistant
 * integration uses. The redirect target does not exist on purpose: after approving, the app
 * reads the `?code=` from the failed `homeassistant.local` address.
 */
object XiaomiOAuth {
    const val CLIENT_ID = "2882303761520251711"
    const val REDIRECT = "http://homeassistant.local:8123"
    const val REFRESH_AT = 0.7
    private const val USER_AGENT = "xiaomi-cam/android"

    fun oauthHost(region: String): String =
        if (region == "cn") "ha.api.io.mi.com" else "$region.ha.api.io.mi.com"

    fun brokerHost(region: String): String = "$region-ha.mqtt.io.mi.com"

    fun stateFor(deviceId: String): String =
        MessageDigest.getInstance("SHA-1").digest("d=$deviceId".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun authUrl(deviceId: String): String = "https://account.xiaomi.com/oauth2/authorize?" + query(
        "client_id" to CLIENT_ID,
        "response_type" to "code",
        "redirect_uri" to REDIRECT,
        "device_id" to deviceId,
        "state" to stateFor(deviceId),
    )

    fun exchange(context: Context, code: String, region: String): MqttAuth {
        val clean = code.trim().split("code=").last().split("&").first().trim()
        if (clean.isEmpty()) throw OAuthException("empty authorization code")
        val deviceId = MqttAuthStore.deviceId(context)
        val result = try {
            tokenRequest(
                region,
                JSONObject()
                    .put("client_id", CLIENT_ID)
                    .put("redirect_uri", REDIRECT)
                    .put("code", clean)
                    .put("device_id", deviceId),
            )
        } catch (e: RejectedRefresh) {
            throw OAuthException("authorization code rejected")
        }
        MqttAuthStore.save(
            context,
            region,
            result.getString("access_token"),
            result.optString("refresh_token").takeIf { it.isNotEmpty() },
            result.optLong("expires_in", 259_200L),
        )
        return MqttAuthStore.load(context)
    }

    fun refreshIfNeeded(context: Context, force: Boolean = false): MqttAuth {
        val before = MqttAuthStore.load(context)
        val refresh = before.refreshToken
        if (refresh.isNullOrEmpty()) {
            if (before.authorized) MqttAuthStore.markNeedsReauth(context, true)
            throw OAuthException("no refresh token; authorize again")
        }
        if (!force && !before.refreshDue) return before
        val result = try {
            tokenRequest(
                before.region,
                JSONObject()
                    .put("client_id", CLIENT_ID)
                    .put("redirect_uri", REDIRECT)
                    .put("refresh_token", refresh)
                    .put("region", before.region),
            )
        } catch (e: RejectedRefresh) {
            MqttAuthStore.markNeedsReauth(context, true)
            throw OAuthException("refresh rejected; authorize again")
        }
        MqttAuthStore.save(
            context,
            before.region,
            result.getString("access_token"),
            result.optString("refresh_token").takeIf { it.isNotEmpty() } ?: refresh,
            result.optLong("expires_in", 259_200L),
        )
        return MqttAuthStore.load(context)
    }

    private class RejectedRefresh : Exception()

    private fun tokenRequest(region: String, payload: JSONObject): JSONObject {
        val data = payload.toString()
        val url = URL("https://${oauthHost(region)}/app/v2/ha/oauth/get_token?" + query("data" to data))
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 20_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.setRequestProperty("User-Agent", USER_AGENT)
            val status = connection.responseCode
            if (status == 401) throw RejectedRefresh()
            if (status != 200) throw OAuthException("authorization server answered $status")
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            if (json.optInt("code", -1) != 0) {
                val problem = json.optString("message") + " " + json.toString()
                if (problem.contains("96009") || problem.contains("70016") ||
                    problem.contains("refresh token", ignoreCase = true) ||
                    problem.contains("invalid token", ignoreCase = true)
                ) throw RejectedRefresh()
                throw OAuthException(json.optString("message", "token request failed"))
            }
            return json.optJSONObject("result") ?: throw OAuthException("token response has no result")
        } finally {
            connection.disconnect()
        }
    }

    private fun query(vararg pairs: Pair<String, String>): String =
        pairs.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
}

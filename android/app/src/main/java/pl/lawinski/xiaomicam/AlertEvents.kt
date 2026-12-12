package pl.lawinski.xiaomicam

import android.content.Context
import org.json.JSONObject

/** The event kinds the camera alert catalog knows how to present. */
enum class AlertKind(val key: String) {
    BabyCry("baby_cry"),
    Motion("motion"),
    Person("person"),
    LoudSound("loud"),
    Pet("pet");

    companion object {
        fun of(key: String?): AlertKind? = entries.firstOrNull { it.key == key }
    }
}

/** A Xiaomi cloud event: the camera, the MIoT service/property ids and the kind (null: unknown). */
data class AlertEvent(
    val did: String,
    val siid: Int,
    val eiid: Int,
    val kind: AlertKind?,
)

/**
 * Camera model -> siid/eiid -> alert kind, from assets/camera_events.json. A model or triple
 * that is not in the file is unknown and must not be guessed: the C700 China and global
 * variants use different ids for the same baby-cry event.
 */
class AlertCatalog private constructor(
    private val models: Map<String, Map<Pair<Int, Int>, AlertKind>>,
) {
    fun kind(model: String, siid: Int, eiid: Int): AlertKind? = models[model]?.get(siid to eiid)

    companion object {
        @Volatile private var cached: AlertCatalog? = null

        fun load(context: Context): AlertCatalog {
            cached?.let { return it }
            val text = context.assets.open("camera_events.json").bufferedReader().use { it.readText() }
            return parse(text).also { cached = it }
        }

        fun parse(text: String): AlertCatalog {
            val models = JSONObject(text).getJSONObject("models")
            val result = mutableMapOf<String, Map<Pair<Int, Int>, AlertKind>>()
            models.keys().forEach { model ->
                val entries = models.getJSONObject(model).getJSONArray("events")
                val map = mutableMapOf<Pair<Int, Int>, AlertKind>()
                for (i in 0 until entries.length()) {
                    val e = entries.getJSONObject(i)
                    AlertKind.of(e.optString("kind"))?.let { map[e.getInt("siid") to e.getInt("eiid")] = it }
                }
                result[model] = map
            }
            return AlertCatalog(result)
        }
    }
}

data class AlertSettings(
    val kinds: Set<AlertKind>,
    val cooldownMs: Long,
)

/**
 * The alert choices, kept next to the camera list. Alerts are off until the owner turns them
 * on; baby cry is the only kind on by default.
 */
object AlertPrefs {
    private const val PREFS = "camera_alerts"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_KINDS = "kinds"
    private const val KEY_CAMERAS_OFF = "cameras_off"
    private const val KEY_COOLDOWN = "cooldown_seconds"
    private const val KEY_POPUP = "popup"
    private const val KEY_POPUP_SECONDS = "popup_seconds"

    const val DEFAULT_COOLDOWN = 60
    const val DEFAULT_POPUP_SECONDS = 25
    val DEFAULT_KINDS = setOf(AlertKind.BabyCry)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    fun kinds(context: Context): Set<AlertKind> {
        val stored = prefs(context).getString(KEY_KINDS, null) ?: return DEFAULT_KINDS
        return stored.split(",").mapNotNull { AlertKind.of(it) }.toSet()
    }

    fun setKinds(context: Context, kinds: Set<AlertKind>) {
        prefs(context).edit().putString(KEY_KINDS, kinds.joinToString(",") { it.key }).apply()
    }

    /** A camera the owner switched off keeps its events out of the notifications. */
    fun cameraEnabled(context: Context, did: String): Boolean =
        did.isNotEmpty() && !prefs(context).getStringSet(KEY_CAMERAS_OFF, emptySet()).orEmpty().contains(did)

    fun setCameraEnabled(context: Context, did: String, on: Boolean) {
        if (did.isEmpty()) return
        val off = prefs(context).getStringSet(KEY_CAMERAS_OFF, emptySet()).orEmpty().toMutableSet()
        if (on) off.remove(did) else off.add(did)
        prefs(context).edit().putStringSet(KEY_CAMERAS_OFF, off).apply()
    }

    /** A live window over the current app; the notification is the fallback. */
    fun popupEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_POPUP, true)

    fun setPopupEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_POPUP, on).apply()
    }

    fun popupSeconds(context: Context): Int =
        prefs(context).getInt(KEY_POPUP_SECONDS, DEFAULT_POPUP_SECONDS).coerceIn(5, 120)

    fun cooldownSeconds(context: Context): Int =
        prefs(context).getInt(KEY_COOLDOWN, DEFAULT_COOLDOWN).coerceIn(0, 3600)

    fun setCooldownSeconds(context: Context, seconds: Int) {
        prefs(context).edit().putInt(KEY_COOLDOWN, seconds.coerceIn(0, 3600)).apply()
    }

    fun settings(context: Context): AlertSettings = AlertSettings(
        kinds = kinds(context),
        cooldownMs = cooldownSeconds(context) * 1000L,
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/**
 * The gate between an MQTT event and a notification: camera enablement, event kinds and a
 * cooldown for a duplicate burst. One policy per service process. Unlike the TV popup, a
 * notification is useful while the screen is off, so the screen state is not a filter here.
 */
class AlertPolicy(private val now: () -> Long = System::currentTimeMillis) {
    private val lastShown = mutableMapOf<String, Long>()

    @Synchronized
    fun allow(camera: Camera, event: AlertEvent, settings: AlertSettings): Boolean {
        val kind = event.kind ?: return false
        if (!camera.xiaomi || camera.did.isEmpty()) return false
        if (kind !in settings.kinds) return false
        val at = now()
        val previous = lastShown[camera.did]
        if (previous != null && at - previous < settings.cooldownMs) return false
        lastShown[camera.did] = at
        return true
    }

    @Synchronized
    fun reset() = lastShown.clear()
}

/** Whether the app is in front and which camera's full-screen view is open. */
object AppForeground {
    @Volatile var visible = false
    @Volatile var liveCamera = ""
}

/** The service's diagnostics, read by the settings screen (same process). */
object AlertStatus {
    @Volatile var running = false
    @Volatile var connected = false
    @Volatile var state = "stopped"
    @Volatile var lastEvent = ""
    @Volatile var lastError = ""
    @Volatile var lastEventAt = 0L

    fun reset() {
        connected = false
        state = "stopped"
        lastEvent = ""
        lastError = ""
        lastEventAt = 0L
    }
}

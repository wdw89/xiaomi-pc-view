package pl.lawinski.xiaomicam

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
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
 * Camera model -> siid/eiid -> alert kind. The catalog starts with assets/camera_events.json
 * and is completed at runtime from the public MIoT spec for models that are not listed there
 * (https://home.miot-spec.com/api/spec/<model>). A model or triple that is still unknown is
 * never guessed: the same event has different ids on different models.
 */
class AlertCatalog private constructor(
    initial: Map<String, Map<Pair<Int, Int>, AlertKind>>,
) {
    @Volatile private var models = initial

    fun kind(model: String, siid: Int, eiid: Int): AlertKind? =
        models[model]?.get(siid to eiid)

    fun hasModel(model: String): Boolean = models.containsKey(model)

    @Synchronized
    fun put(model: String, events: Map<Pair<Int, Int>, AlertKind>) {
        models = models + (model to events)
    }

    fun snapshot(): Map<String, Map<Pair<Int, Int>, AlertKind>> = models

    companion object {
        private const val TAG = "CameraAlertCatalog"
        private const val AUTO_FILE = "camera_events_auto.json"

        @Volatile private var cached: AlertCatalog? = null
        @Volatile private var refreshing = false

        fun load(context: Context): AlertCatalog {
            cached?.let { return it }
            synchronized(this) {
                cached?.let { return it }
                val base = parse(
                    context.assets.open("camera_events.json").bufferedReader().use { it.readText() },
                )
                val auto = runCatching { File(context.filesDir, AUTO_FILE).readText() }.getOrNull()
                val merged = base.snapshot().toMutableMap()
                auto?.let {
                    val parsed = runCatching { parse(it) }.getOrNull()
                    parsed?.snapshot()?.forEach { (model, events) ->
                        merged.putIfAbsent(model, events)
                    }
                    if (parsed != null) Log.i(TAG, "auto cache: ${parsed.snapshot().size} models")
                }
                return AlertCatalog(merged).also { cached = it }
            }
        }

        /**
         * Fetches the MIoT spec for models that are not in the asset or the cache. Call on a
         * background thread: MQTT starts immediately and later events use the completed map.
         */
        fun refresh(context: Context, cameraModels: Collection<String>) {
            if (refreshing) return
            val catalog = load(context)
            val missing = cameraModels.map { it.trim() }
                .filter { it.isNotEmpty() && !catalog.hasModel(it) }
                .distinct()
            if (missing.isEmpty()) return
            refreshing = true
            try {
                val added = mutableMapOf<String, Map<Pair<Int, Int>, AlertKind>>()
                for (model in missing) {
                    val events = fetchSpec(model) ?: continue
                    catalog.put(model, events)
                    added[model] = events
                }
                if (added.isNotEmpty()) saveAuto(context, added)
            } finally {
                refreshing = false
            }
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

        private fun fetchSpec(model: String): Map<Pair<Int, Int>, AlertKind>? {
            val connection = try {
                URL("https://home.miot-spec.com/api/spec/$model").openConnection() as HttpURLConnection
            } catch (e: Exception) {
                return null
            }
            return try {
                connection.requestMethod = "GET"
                connection.connectTimeout = 6_000
                connection.readTimeout = 6_000
                connection.setRequestProperty("User-Agent", "xiaomi-cam/android")
                if (connection.responseCode != 200) return null
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                val out = parseAutoEvents(body) ?: return null
                Log.i(TAG, "auto catalog $model: ${out.size} events")
                out
            } catch (e: Exception) {
                Log.w(TAG, "auto catalog $model failed", e)
                null
            } finally {
                connection.disconnect()
            }
        }

        /** Maps the events of the public MIoT spec; null when the model has no spec. */
        fun parseAutoEvents(text: String): Map<Pair<Int, Int>, AlertKind>? {
            val json = JSONObject(text)
            if (json.optJSONObject("spec")?.optBoolean("available", false) != true) return null
            val services = json.optJSONArray("services") ?: return null
            val out = mutableMapOf<Pair<Int, Int>, AlertKind>()
            for (i in 0 until services.length()) {
                val service = services.optJSONObject(i) ?: continue
                val siid = service.optInt("iid", -1)
                val events = service.optJSONArray("events") ?: continue
                for (j in 0 until events.length()) {
                    val event = events.optJSONObject(j) ?: continue
                    val eiid = event.optInt("iid", -1)
                    val kind = kindOfType(event.optString("type")) ?: continue
                    if (siid >= 0 && eiid >= 0) out[siid to eiid] = kind
                }
            }
            return out
        }

        private fun kindOfType(type: String): AlertKind? = when (type) {
            "detected-babycry-event" -> AlertKind.BabyCry
            "object-motion" -> AlertKind.Motion
            "someone-appeared" -> AlertKind.Person
            "abnormal-sound", "louder-sound" -> AlertKind.LoudSound
            "pet-appeared" -> AlertKind.Pet
            else -> null
        }

        private fun saveAuto(
            context: Context,
            added: Map<String, Map<Pair<Int, Int>, AlertKind>>,
        ) {
            val file = File(context.filesDir, AUTO_FILE)
            val root = runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }
            val models = root.optJSONObject("models") ?: JSONObject().also { root.put("models", it) }
            added.forEach { (model, events) ->
                val array = JSONArray()
                events.forEach { (key, kind) ->
                    array.put(
                        JSONObject()
                            .put("siid", key.first)
                            .put("eiid", key.second)
                            .put("kind", kind.key),
                    )
                }
                models.put(model, JSONObject().put("events", array))
            }
            runCatching {
                val tmp = File(context.filesDir, "$AUTO_FILE.tmp")
                tmp.writeText(root.toString())
                if (!tmp.renameTo(file)) {
                    file.writeText(root.toString())
                    tmp.delete()
                }
            }.onFailure { Log.w(TAG, "cannot save auto catalog", it) }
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

package pl.lawinski.xiaomicam

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlin.math.absoluteValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the Xiaomi cloud MQTT subscription alive while the app is not in front and turns a
 * qualifying event into a notification. This is a normal Android foreground service: the
 * ongoing notification is what keeps the process alive, no root is needed.
 */
class AlertService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var client: CameraMqttClient? = null
    private var clientJob: Job? = null
    private val policy = AlertPolicy()

    override fun onCreate() {
        super.onCreate()
        AlertStatus.running = true
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AlertPrefs.setEnabled(this, false)
            AlertPopup.dismiss()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!AlertPrefs.enabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, serviceNotification())
        if (intent?.action == ACTION_FAKE_EVENT && BuildConfig.DEBUG) {
            // Debug hook: the same policy/popup path as a real MQTT event, without an account.
            scope.launch {
                val camera = runCatching { Core.cameras() }.getOrDefault(emptyList())
                    .firstOrNull {
                        it.xiaomi && it.did.isNotEmpty() &&
                            AlertPrefs.cameraEnabled(this@AlertService, it.did)
                    }
                if (camera != null) handle(camera, AlertEvent(camera.did, 8, 7, AlertKind.BabyCry))
            }
            return START_STICKY
        }
        if (intent?.action == ACTION_RELOAD) {
            stopClient()
            startClient()
            return START_STICKY
        }
        if (client == null) startClient()
        return START_STICKY
    }

    /**
     * Only one MQTT client may run: the broker treats a second connection with the same client
     * id as a session takeover, and two clients then reconnect in a loop. `startClient` can be
     * called by the boot receiver, the activity and a settings reload at almost the same time.
     */
    private fun startClient() {
        if (clientJob?.isActive == true) return
        stopClient()
        AlertStatus.reset()
        AlertStatus.running = true
        clientJob = scope.launch {
            val cameras = runCatching { Core.cameras() }.getOrDefault(emptyList())
                .filter { it.xiaomi && it.did.isNotEmpty() && AlertPrefs.cameraEnabled(this@AlertService, it.did) }
            if (cameras.isEmpty()) {
                AlertStatus.state = "no cameras"
                AlertStatus.lastError = stringsFor(this@AlertService).alertNoCameras
                return@launch
            }
            val c = CameraMqttClient(applicationContext, cameras) { camera, event -> handle(camera, event) }
            client = c
            c.start()
            // Unknown models: add their siid/eiid -> kind map from the public MIoT spec. The
            // MQTT connection starts now; events before the fetch finishes stay unknown.
            val models = cameras.map { it.model }
            scope.launch(Dispatchers.IO) { AlertCatalog.refresh(applicationContext, models) }
        }
    }

    private fun stopClient() {
        clientJob?.cancel()
        clientJob = null
        client?.stop()
        client = null
    }

    private fun handle(camera: Camera, event: AlertEvent) {
        if (!AlertPrefs.enabled(this)) return
        // The owner is already watching this camera full screen: a popup would only open a
        // second RTSP session (the camera allows one) and repeat what is on the screen.
        if (AppForeground.visible && AppForeground.liveCamera == camera.name) return
        if (!policy.allow(camera, event, AlertPrefs.settings(this))) return
        val kind = event.kind ?: return
        // A popup replaces the notification while the screen is on and the overlay is granted;
        // otherwise (screen off, popup off, no permission) the notification is the fallback.
        val popup = AlertPrefs.popupEnabled(this) && AlertPopup.show(this, camera, kind)
        if (!popup) notifyEvent(camera, event)
    }

    private fun notifyEvent(camera: Camera, event: AlertEvent) {
        if (!canNotify()) {
            AlertStatus.lastError = stringsFor(this).alertNotificationsDenied
            return
        }
        val s = stringsFor(this)
        val kind = event.kind ?: return
        val title = s.alertEventTitle.format(camera.name.ifEmpty { camera.did }, s.alertKind(kind))
        val text = s.alertEventText
        val open = PendingIntent.getActivity(
            this,
            camera.did.hashCode(),
            Intent(this, MainActivity::class.java)
                .putExtra(Widgets.EXTRA_CAMERA, camera.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_EVENTS)
            .setSmallIcon(R.drawable.ic_notify_camera)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setGroup(GROUP_EVENTS)
            .build()
        NotificationManagerCompat.from(this).notify(EVENT_ID + (camera.did.hashCode().absoluteValue % 1000), notification)
    }

    private fun serviceNotification(): Notification {
        val s = stringsFor(this)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, AlertService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_notify_camera)
            .setContentTitle(s.alertServiceTitle)
            .setContentText(s.alertServiceText)
            .setContentIntent(open)
            .addAction(0, s.alertServiceStop, stop)
            .setOngoing(true)
            .setShowWhen(false)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = getSystemService(NotificationManager::class.java)
        val s = stringsFor(this)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, s.alertServiceChannel, NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_EVENTS, s.alertEventsChannel, NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                setShowBadge(true)
            },
        )
    }

    private fun canNotify(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    override fun onDestroy() {
        stopClient()
        AlertPopup.dismiss()
        AlertStatus.connected = false
        AlertStatus.running = false
        AlertStatus.state = "stopped"
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_SERVICE = "alerts_service"
        private const val CHANNEL_EVENTS = "camera_events"
        private const val GROUP_EVENTS = "camera_events_group"
        private const val NOTIFICATION_ID = 8
        private const val EVENT_ID = 1000

        const val ACTION_RELOAD = "pl.lawinski.xiaomicam.action.ALERT_RELOAD"
        const val ACTION_STOP = "pl.lawinski.xiaomicam.action.ALERT_STOP"
        const val ACTION_FAKE_EVENT = "pl.lawinski.xiaomicam.action.ALERT_FAKE_EVENT"

        fun start(context: Context) {
            if (!AlertPrefs.enabled(context)) return
            val intent = Intent(context, AlertService::class.java)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun reload(context: Context) {
            if (!AlertPrefs.enabled(context)) return
            val intent = Intent(context, AlertService::class.java).setAction(ACTION_RELOAD)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AlertService::class.java))
        }

        /** Debug only: feed a fake baby-cry event through the policy/popup path. */
        fun fakeEvent(context: Context) {
            if (!AlertPrefs.enabled(context)) return
            val intent = Intent(context, AlertService::class.java).setAction(ACTION_FAKE_EVENT)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        /** A notification through the same channel, to check the system settings before a real event. */
        fun test(context: Context, cameraName: String?): Boolean {
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return false
            val s = stringsFor(context)
            val open = PendingIntent.getActivity(
                context, 2, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val text = s.alertEventText
            val notification = NotificationCompat.Builder(context, CHANNEL_EVENTS)
                .setSmallIcon(R.drawable.ic_notify_camera)
                .setContentTitle(s.alertTestTitle.format(cameraName ?: s.alertTestCamera))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build()
            NotificationManagerCompat.from(context).notify(EVENT_ID + 999, notification)
            return true
        }
    }
}

/** Boot and app update: bring the foreground service back if alerts are on. */
class AlertReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (AlertPrefs.enabled(context)) AlertService.start(context)
            }
        }
    }
}

package pl.lawinski.xiaomicam

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Login
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PictureInPicture
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay

/**
 * Camera alerts: the cloud MQTT authorization, the event kinds and the foreground-service
 * state. The camera stream and the Mi Home login are separate; a camera is already in the
 * app's list before this screen can do anything.
 */
@Composable
fun AlertsScreen(
    cameras: List<Camera>,
    onClose: () -> Unit,
    onRequestNotifications: () -> Unit,
) {
    val s = strings()
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(AlertPrefs.enabled(context)) }
    var kinds by remember { mutableStateOf(AlertPrefs.kinds(context)) }
    var cooldown by remember { mutableIntStateOf(AlertPrefs.cooldownSeconds(context)) }
    var auth by remember { mutableStateOf(MqttAuthStore.load(context)) }
    var popup by remember { mutableStateOf(AlertPrefs.popupEnabled(context)) }
    var canOverlay by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var version by remember { mutableIntStateOf(0) }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                auth = MqttAuthStore.load(context)
                enabled = AlertPrefs.enabled(context)
                kinds = AlertPrefs.kinds(context)
                cooldown = AlertPrefs.cooldownSeconds(context)
                popup = AlertPrefs.popupEnabled(context)
                canOverlay = Settings.canDrawOverlays(context)
                version++
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            version++
        }
    }

    val xiaomi = cameras.filter { it.xiaomi && it.did.isNotEmpty() }
    val region = xiaomi.firstOrNull { it.region.isNotEmpty() }?.region ?: "cn"
    val power = context.getSystemService(PowerManager::class.java)
    val ignoringBattery = power?.isIgnoringBatteryOptimizations(context.packageName) == true

    fun openOverlaySettings() {
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}"),
                ),
            )
        } catch (e: ActivityNotFoundException) {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            }
        }
    }

    FormScreen(s.alerts) {
        Text(s.alertsNote, style = MaterialTheme.typography.bodyMedium, color = Palette.muted)
        BigButton(
            if (enabled) s.alertsOn else s.alertsOff,
            Icons.Rounded.Notifications,
            primary = enabled,
        ) {
            enabled = !enabled
            AlertPrefs.setEnabled(context, enabled)
            if (enabled) {
                onRequestNotifications()
                AlertService.start(context)
            } else {
                AlertService.stop(context)
            }
        }

        if (enabled) {
            Text(s.alertAuthNote, style = MaterialTheme.typography.bodySmall)
            if (!auth.authorized) {
                BigButton(s.authorizeAlerts, Icons.Rounded.QrCode2, primary = true) {
                    context.startActivity(
                        Intent(context, AlertQrActivity::class.java)
                            .putExtra(AlertQrActivity.EXTRA_REGION, region),
                    )
                }
                BigButton(s.alertPasswordSignIn, Icons.Rounded.Login) {
                    context.startActivity(
                        Intent(context, AlertAuthActivity::class.java)
                            .putExtra(AlertAuthActivity.EXTRA_REGION, region),
                    )
                }
            } else {
                Text(
                    if (auth.needsReauth) s.alertNeedsReauth else s.alertAuthorized,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (auth.needsReauth) Palette.rec else Palette.live,
                )
                BigButton(s.authorizeAgain, Icons.Rounded.QrCode2) {
                    context.startActivity(
                        Intent(context, AlertQrActivity::class.java)
                            .putExtra(AlertQrActivity.EXTRA_REGION, auth.region.ifEmpty { region }),
                    )
                }
                BigButton(s.alertPasswordSignIn, Icons.Rounded.Login) {
                    context.startActivity(
                        Intent(context, AlertAuthActivity::class.java)
                            .putExtra(AlertAuthActivity.EXTRA_REGION, auth.region.ifEmpty { region }),
                    )
                }
            }

            Text(s.alertKinds, style = MaterialTheme.typography.titleMedium)
            AlertKind.entries.forEach { kind ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = kind in kinds,
                        onCheckedChange = { on ->
                            kinds = if (on) kinds + kind else kinds - kind
                            AlertPrefs.setKinds(context, kinds)
                            AlertService.reload(context)
                        },
                    )
                    Text(s.alertKind(kind), style = MaterialTheme.typography.bodyLarge)
                }
            }

            Text(s.alertCooldown, style = MaterialTheme.typography.titleMedium)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(0, 30, 60, 120, 300).forEach { seconds ->
                    XcButton(
                        onClick = {
                            cooldown = seconds
                            AlertPrefs.setCooldownSeconds(context, seconds)
                        },
                        text = when {
                            seconds == 0 -> s.alertCooldownOff
                            seconds < 60 -> "$seconds s"
                            else -> "${seconds / 60} min"
                        },
                        active = cooldown == seconds,
                        size = SizeNormal,
                    )
                }
            }
            Text(s.alertCooldownNote, style = MaterialTheme.typography.bodySmall)

            if (xiaomi.isNotEmpty()) {
                Text(s.camerasForAlerts, style = MaterialTheme.typography.titleMedium)
                xiaomi.forEach { camera ->
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = AlertPrefs.cameraEnabled(context, camera.did),
                            onCheckedChange = { on ->
                                AlertPrefs.setCameraEnabled(context, camera.did, on)
                                AlertService.reload(context)
                            },
                        )
                        Text(camera.name, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }

            Text(s.alertPopupNote, style = MaterialTheme.typography.bodySmall)
            BigButton(
                if (popup) s.alertPopupOn else s.alertPopupOff,
                Icons.Rounded.PictureInPicture,
            ) {
                popup = !popup
                AlertPrefs.setPopupEnabled(context, popup)
                if (popup && !canOverlay) openOverlaySettings()
            }
            if (!canOverlay) {
                BigButton(s.allowPopups, Icons.Rounded.OpenInNew) { openOverlaySettings() }
                Text(s.popupPermissionNote, style = MaterialTheme.typography.bodySmall)
            }
            val testCamera = cameras.firstOrNull { it.xiaomi && AlertPrefs.cameraEnabled(context, it.did) }
                ?: cameras.firstOrNull { !it.xiaomi }
                ?: cameras.firstOrNull()
            if (testCamera != null) {
                BigButton(s.testPopup, Icons.Rounded.PlayCircle) {
                    if (!AlertPopup.show(context, testCamera, AlertKind.BabyCry)) {
                        openOverlaySettings()
                    }
                }
            }
            if (xiaomi.isNotEmpty() && BuildConfig.DEBUG) {
                BigButton(s.testEvent, Icons.Rounded.BugReport) { AlertService.fakeEvent(context) }
            }

            BigButton(s.testNotification, Icons.Rounded.Notifications) {
                if (!AlertService.test(context, xiaomi.firstOrNull()?.name)) onRequestNotifications()
            }
            BigButton(
                if (ignoringBattery) s.backgroundAllowed else s.allowBackground,
                Icons.Rounded.BatteryFull,
            ) {
                try {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}"),
                        ),
                    )
                } catch (e: ActivityNotFoundException) {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                }
            }
            Text(s.backgroundNote, style = MaterialTheme.typography.bodySmall)

            key(version) {
                val state = when (AlertStatus.state) {
                    "connected", "reconnected" -> s.alertConnected
                    "connecting", "retrying", "reconnecting" -> s.alertConnecting
                    "reauth", "unauthorized" -> s.alertReauth
                    "no cameras" -> s.alertNoCameras
                    else -> s.alertStopped
                }
                Text(
                    s.alertStatus.format(
                        state,
                        AlertStatus.lastEvent.ifEmpty { "—" },
                        AlertStatus.lastError.ifEmpty { "—" },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (AlertStatus.connected) Palette.muted else Palette.rec,
                )
            }
        }

        BigButton(s.close, null, primary = true, onClick = onClose)
    }
}

# Camera alerts on Android

The Android app can show a notification when a Xiaomi camera reports an event. The video,
the Mi Home sign-in and the camera list stay in the existing app; this is only the event
listener.

## What it uses

- Xiaomi's cloud MQTT broker (`<region>-ha.mqtt.io.mi.com:8883`, MQTT v5 over TLS). The event
  topic is `device/<did>/up/event_occured/<siid>/<eiid>`.
- Xiaomi's Home Assistant OAuth client (`2882303761520251711`). This is a **separate**
  authorization from the Mi Home token the camera engine uses; Xiaomi has no documented path
  from one to the other.
- A `specialUse` foreground service with an ongoing notification. No root is required; this is
  the normal Android way to keep a listener alive.
- A JSON catalog (`app/src/main/assets/camera_events.json`) mapping model, `siid` and `eiid`
  to an event kind. Unknown models/events are ignored rather than guessed.

## Setup on the tablet

1. Install the APK and add a camera (Mi Home QR/password, import from the PC app, or an IP
   camera). Alerts need a Xiaomi camera with a DID and a model in the catalog.
2. Open **Menu → Camera alerts** (or the bell in the grid) and turn the alerts on.
3. Grant the notification permission when Android asks. On Android 13+ the foreground service
   still runs without it, but no notification is visible.
4. Tap **Authorize alerts with Xiaomi** and scan the QR code with a phone signed in to the
   account that owns the camera (Mi Home → + → Scan, or the Xiaomi account page on a Xiaomi
   phone). The page redirects to the deliberately unreachable `homeassistant.local`; the app
   reads the `?code=` from the address and finishes. The first authorization may show Xiaomi's
   consent page once. If the QR path cannot start, **Sign in with a password in the browser**
   is the fallback.
5. Choose the event kinds. Baby cry is on by default; person, motion, loud sound and pet are
   off until selected. **Cooldown between alerts** sets how long the same camera stays quiet
   after one popup: 30 seconds, 1, 2 or 5 minutes (default 1 minute, the same four choices as
   Aerial).
6. Tap **Allow running in the background** and allow the app to ignore battery optimization.
7. For the live popup: tap **Allow windows over other apps** and grant
   `SYSTEM_ALERT_WINDOW`. On a rooted tablet this can also be granted with
   `adb shell appops set pl.lawinski.xiaomicam SYSTEM_ALERT_WINDOW allow`.

The ongoing notification means the listener is running. While the screen is on, a qualifying
event shows a small live window over the current app; when the screen is off, or the overlay
permission is missing, the app posts the notification instead. Tapping the window or the
notification opens the camera in the app.

## Keeping it alive without root

A foreground service with an ongoing notification is the standard non-root mechanism:

- `startForeground()` with `setOngoing(true)` (the service notification cannot be swiped away
  on most builds; Android 13+ lets the user hide foreground-service notifications, but the
  service keeps running).
- `START_STICKY` and a `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` receiver bring it back.
- The battery-optimization exemption keeps Doze from delaying the MQTT socket. On Xiaomi,
  Huawei, Oppo and similar tablets also enable the vendor's **Autostart** / **No restrictions**
  switch for the app.
- Android 14+ requires the matching foreground-service type and permission;
  `specialUse` with `FOREGROUND_SERVICE_SPECIAL_USE` is declared. Do not use `dataSync` for a
  permanent listener: Android 15 limits it to six hours per day for apps targeting API 35.

## Rooted tablet (optional)

Root is not needed. If the tablet is rooted, these `adb`/root commands make the service harder
to kill; they are optional:

```sh
adb shell pm grant pl.lawinski.xiaomicam android.permission.POST_NOTIFICATIONS
adb shell cmd deviceidle whitelist +pl.lawinski.xiaomicam
adb shell am set-standby-bucket pl.lawinski.xiaomicam active
adb shell appops set pl.lawinski.xiaomicam RUN_ANY_IN_BACKGROUND allow
```

Installing the APK as a system app (`/system/priv-app`) and adding `android:persistent="true"`
is possible on a rooted tablet, but it complicates updates and is not required for a foreground
service. The app does **not** need root, `SYSTEM_ALERT_WINDOW`, or a privileged install for
notifications. An overlay popup with live video would need `SYSTEM_ALERT_WINDOW` (which root can
grant with `appops set ... SYSTEM_ALERT_WINDOW allow`), but the notification flow does not.

## Limits

- The catalog starts with `assets/camera_events.json` and is completed at runtime from
  `https://home.miot-spec.com/api/spec/<model>` for a model that is not listed there. The
  fetched map is cached in the app's files, so later starts work offline. The first lookup
  needs network; if it fails, the model still streams, but its events stay unknown until the
  next attempt. A model's baby-cry support depends on its own spec: if it only reports
  abnormal sound, enable **Loud sound** for that camera.
- PTZ follows the same idea: a model not in the built-in `modelSpecs` gets its `ptz-camera`
  property read from the public spec; the result is cached in `model_specs.json`. Without the
  property (or while offline), the camera stays video-only until the next attempt.
- The camera's own "Baby cry" switch must be on in Mi Home, and its alarm interval
  (3/5/10/30 minutes) throttles events at the device.
- The OAuth token is per region. With cameras in more than one region, authorize the region of
  the cameras that should raise alerts.
- The popup is an overlay (`TYPE_APPLICATION_OVERLAY`), not a full-screen activity. It is shown
  only while the screen is on; with the screen off the notification is posted and the system
  decides whether to wake the display.
- The camera accepts one session at a time. If another app is already watching the camera, the
  popup shows **No video** until the session is free.

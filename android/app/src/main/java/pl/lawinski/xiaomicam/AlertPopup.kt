package pl.lawinski.xiaomicam

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.app.KeyguardManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import android.graphics.Outline
import android.view.TextureView
import kotlin.math.abs
import kotlin.math.min

/**
 * The small live window over whatever is on the screen. A `TYPE_APPLICATION_OVERLAY` window
 * needs `SYSTEM_ALERT_WINDOW` (the owner grants it once, or a rooted tablet grants it with
 * `appops`). The window is not focusable, so the app underneath keeps the keyboard and the
 * D-pad; touches inside the window open the camera or close it.
 *
 * One window at a time: a newer event replaces the current one. The camera session is opened
 * only while the window is visible and is released on close/timeout, so it does not fight
 * the full-screen player.
 */
@OptIn(UnstableApi::class)
object AlertPopup {
    private val main = Handler(Looper.getMainLooper())
    private var window: WindowManager? = null
    private var root: View? = null
    private var player: ExoPlayer? = null
    private var autoHide: Runnable? = null
    private var movingOp = 0L

    /** Whether a popup can be shown now: overlay permission and the screen is on. */
    fun canShow(context: Context): Boolean {
        if (!Settings.canDrawOverlays(context)) return false
        val power = context.getSystemService(PowerManager::class.java)
        if (power?.isInteractive == false) return false
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return keyguard?.isKeyguardLocked != true
    }

    fun isShowing(): Boolean = root != null

    /** Returns false when the caller should fall back to a notification. */
    fun show(context: Context, camera: Camera, kind: AlertKind): Boolean {
        if (!canShow(context)) return false
        main.post { showOnMain(context.applicationContext, camera, kind) }
        return true
    }

    fun dismiss() {
        main.post { dismissNow() }
    }

    private fun showOnMain(context: Context, camera: Camera, kind: AlertKind) {
        dismissNow()
        val wm = context.getSystemService(WindowManager::class.java) ?: return
        val s = stringsFor(context)
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val screenWidth = context.resources.displayMetrics.widthPixels
        val width = min((screenWidth * 0.70f).toInt(), dp(480))
        val height = (width * 9 / 16) + dp(42)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.rgb(14, 17, 22))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.rgb(70, 76, 88))
            }
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                }
            }
            elevation = dp(12).toFloat()
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(8), 0)
        }
        val title = TextView(context).apply {
            text = "${camera.name.ifEmpty { camera.did }} · ${s.alertKind(kind)}"
            setTextColor(Color.rgb(232, 234, 238))
            textSize = 14f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val close = TextView(context).apply {
            text = "×"
            setTextColor(Color.rgb(154, 163, 178))
            textSize = 24f
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { dismissNow() }
        }
        header.addView(close, LinearLayout.LayoutParams(dp(44), dp(42)))
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)))

        val frame = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        val texture = TextureView(context).apply { isClickable = true }
        frame.addView(texture, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val status = TextView(context).apply {
            text = s.alertPopupConnecting
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setOnClickListener { openCamera(context, camera) }
        }
        frame.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        var downX = 0f
        var downY = 0f
        var dragged = false
        texture.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    downY = e.y
                    dragged = false
                    movingOp = 0
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.x - downX
                    val dy = e.y - downY
                    val threshold = dp(20).toFloat()
                    if (abs(dx) > threshold || abs(dy) > threshold) {
                        dragged = true
                        val op = if (abs(dx) > abs(dy)) {
                            if (dx < 0) Core.MOTOR_RIGHT else Core.MOTOR_LEFT
                        } else {
                            if (dy < 0) Core.MOTOR_DOWN else Core.MOTOR_UP
                        }
                        if (op != movingOp) {
                            if (movingOp != 0L) Core.motorRelease()
                            movingOp = op
                            Core.motorPress(camera.name, op)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (movingOp != 0L) {
                        Core.motorRelease()
                        movingOp = 0
                    }
                    if (!dragged && e.actionMasked == MotionEvent.ACTION_UP) openCamera(context, camera)
                    true
                }
                else -> false
            }
        }
        root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        val params = WindowManager.LayoutParams(width, height, type, flags, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = dp(24)
            y = dp(24)
        }
        try {
            wm.addView(root, params)
        } catch (e: Exception) {
            return
        }
        window = wm
        this.root = root

        val p = ExoPlayer.Builder(context, DefaultRenderersFactory(context).setEnableDecoderFallback(true))
            .build()
            .apply { volume = 0f }
        player = p
        p.setVideoTextureView(texture)
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) status.visibility = View.GONE
            }

            override fun onPlayerError(error: PlaybackException) {
                status.text = s.alertPopupNoVideo
                status.visibility = View.VISIBLE
            }
        })
        val source = RtspMediaSource.Factory()
            .setForceUseRtpTcp(true)
            .setTimeoutMs(30_000)
            .createMediaSource(MediaItem.fromUri(Core.rtspUrl(camera.name)))
        p.setMediaSource(source)
        p.prepare()
        p.playWhenReady = true

        val hide = Runnable { dismissNow() }
        autoHide = hide
        main.postDelayed(hide, AlertPrefs.popupSeconds(context) * 1000L)
    }

    private fun openCamera(context: Context, camera: Camera) {
        dismissNow()
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .putExtra(Widgets.EXTRA_CAMERA, camera.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
    }

    private fun dismissNow() {
        if (movingOp != 0L) {
            Core.motorRelease()
            movingOp = 0
        }
        autoHide?.let { main.removeCallbacks(it) }
        autoHide = null
        player?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        player = null
        root?.let { view ->
            runCatching { window?.removeView(view) }
        }
        root = null
        window = null
    }
}

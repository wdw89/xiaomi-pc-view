package pl.lawinski.xiaomicam

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlin.concurrent.thread

/**
 * Native Xiaomi QR sign-in for alerts. The phone scans the code; the app polls the long-poll
 * URL and exchanges the OAuth code itself. If Xiaomi asks for its one-time consent page, that
 * page opens in [AlertAuthActivity] with the same cookies; later logins go straight through.
 */
class AlertQrActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var qr: ImageView
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var retry: TextView

    @Volatile private var running = false
    private var attempt = 0
    private val region by lazy { intent.getStringExtra(EXTRA_REGION)?.takeIf { it.isNotEmpty() } ?: "cn" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val s = stringsFor(this)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.rgb(14, 17, 22)
        window.navigationBarColor = Color.rgb(14, 17, 22)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.rgb(14, 17, 22))
            setPadding(dp(32), dp(18), dp(32), dp(24))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(TextView(this).apply {
            text = s.alertAuthTitle
            setTextColor(Color.rgb(232, 234, 238))
            textSize = 20f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(TextView(this).apply {
            text = s.close
            setTextColor(Color.rgb(245, 165, 36))
            textSize = 16f
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { finish() }
        })
        root.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        status = TextView(this).apply {
            setTextColor(Color.rgb(232, 234, 238))
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(8))
        }
        root.addView(status)
        qr = ImageView(this).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        root.addView(qr, LinearLayout.LayoutParams(dp(300), dp(300)))
        detail = TextView(this).apply {
            setTextColor(Color.rgb(154, 163, 178))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(detail)
        retry = TextView(this).apply {
            text = s.alertQrNew
            setTextColor(Color.rgb(245, 165, 36))
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            setOnClickListener { startSession() }
        }
        root.addView(retry)
        root.addView(TextView(this).apply {
            text = s.alertQrInstruction
            setTextColor(Color.rgb(154, 163, 178))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        })
        setContentView(root)
        startSession()
    }

    private fun startSession() {
        running = false
        val mine = ++attempt
        running = true
        val s = stringsFor(this)
        retry.visibility = View.GONE
        qr.setImageBitmap(null)
        detail.text = ""
        status.text = s.alertAuthOpening
        thread(name = "xiaomi-alert-qr", isDaemon = true) {
            val client = AlertQrLogin(MqttAuthStore.deviceId(this))
            val challenge = runCatching { client.start() }.getOrElse {
                if (running && mine == attempt) ui {
                    status.text = s.alertQrFailed
                    detail.text = it.message.orEmpty()
                    retry.visibility = View.VISIBLE
                }
                return@thread
            }
            val bitmap = runCatching { qrBitmap(challenge.loginUrl) }.getOrNull()
            if (!running || mine != attempt) return@thread
            ui {
                qr.setImageBitmap(bitmap)
                status.text = s.alertQrScan
            }

            val deadline = System.currentTimeMillis() + challenge.timeoutSeconds * 1000L
            var location: String? = null
            while (running && mine == attempt && System.currentTimeMillis() < deadline) {
                location = runCatching { client.poll(challenge) }.getOrNull()
                if (location != null) break
                ui { status.text = s.alertQrWaiting }
                Thread.sleep(1000)
            }
            if (!running || mine != attempt) return@thread
            if (location == null) {
                ui {
                    status.text = s.alertQrExpired
                    retry.visibility = View.VISIBLE
                }
                return@thread
            }

            ui { status.text = s.alertQrApproved }
            when (val resolution = client.resolve(location)) {
                is AlertQrLogin.Resolution.Code -> finishSignIn(client, resolution.code)
                is AlertQrLogin.Resolution.Consent -> {
                    ui { status.text = s.alertQrConsent }
                    startActivity(
                        Intent(this, AlertAuthActivity::class.java)
                            .putExtra(AlertAuthActivity.EXTRA_URL, resolution.url)
                            .putExtra(AlertAuthActivity.EXTRA_COOKIES, resolution.cookies)
                            .putExtra(AlertAuthActivity.EXTRA_REGION, region),
                    )
                    finish()
                }
                is AlertQrLogin.Resolution.Failure -> {
                    if (running && mine == attempt) ui {
                        status.text = s.alertQrFailed
                        detail.text = resolution.message
                        retry.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun finishSignIn(client: AlertQrLogin, code: String) {
        val s = stringsFor(this)
        thread(name = "xiaomi-alert-oauth", isDaemon = true) {
            val result = runCatching { XiaomiOAuth.exchange(this, code, region) }
            ui {
                if (result.isSuccess) {
                    status.text = s.alertAuthDone
                    AlertService.reload(this)
                    setResult(RESULT_OK)
                    main.postDelayed({ finish() }, 800)
                } else {
                    status.text = s.alertAuthFailed.format(result.exceptionOrNull()?.message.orEmpty())
                    retry.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun qrBitmap(text: String): Bitmap {
        val size = 512
        val matrix = QRCodeWriter().encode(
            text, BarcodeFormat.QR_CODE, size, size,
            mapOf(
                EncodeHintType.MARGIN to 0,
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            ),
        )
        val bitmap = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        return bitmap
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
            finish()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    private fun ui(block: () -> Unit) = main.post(block)

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_REGION = "pl.lawinski.xiaomicam.extra.ALERT_REGION"
    }
}

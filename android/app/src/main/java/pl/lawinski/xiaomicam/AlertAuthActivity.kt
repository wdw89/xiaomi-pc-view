package pl.lawinski.xiaomicam

import android.app.Activity
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * Xiaomi's OAuth page in a WebView. On a tablet the owner types the password (or confirms in
 * the Mi Home app), which is easier than the TV's native QR flow. The redirect to the
 * deliberately unreachable `homeassistant.local` carries the authorization code; the page
 * never loads it.
 */
class AlertAuthActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private lateinit var status: TextView
    private var handling = false
    private val region by lazy { intent.getStringExtra(EXTRA_REGION)?.takeIf { it.isNotEmpty() } ?: "cn" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val s = stringsFor(this)
        window.statusBarColor = Color.rgb(14, 17, 22)
        window.navigationBarColor = Color.rgb(14, 17, 22)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(14, 17, 22))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setBackgroundColor(Color.rgb(23, 27, 34))
        }
        top.addView(TextView(this).apply {
            text = s.alertAuthTitle
            setTextColor(Color.rgb(232, 234, 238))
            textSize = 18f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(TextView(this).apply {
            text = s.close
            setTextColor(Color.rgb(245, 165, 36))
            textSize = 16f
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { finish() }
        })
        root.addView(top)

        status = TextView(this).apply {
            text = s.alertAuthOpening
            setTextColor(Color.rgb(154, 163, 178))
            textSize = 14f
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        root.addView(status)

        val webView = runCatching { WebView(this) }.getOrNull()
        if (webView == null) {
            root.addView(TextView(this).apply {
                text = s.alertAuthWebFailed
                setTextColor(Color.rgb(239, 68, 68))
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(24), dp(24), dp(24))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            setContentView(root)
            return
        }
        web = webView
        webView.apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    handleRedirect(request.url.toString())

                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    if (handleRedirect(url)) view.stopLoading()
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (handleRedirect(request.url.toString())) {
                        view.stopLoading()
                    } else if (request.isForMainFrame) {
                        status.text = stringsFor(this@AlertAuthActivity)
                            .alertAuthFailed.format(error.description?.toString().orEmpty())
                    }
                }
            }
            webChromeClient = WebChromeClient()
        }
        root.addView(
            webView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
        }
        root.addView(progress)
        setContentView(root)
        val startUrl = intent.getStringExtra(EXTRA_URL)
        val cookies = intent.getStringExtra(EXTRA_COOKIES)
        if (!cookies.isNullOrEmpty()) seedCookies(cookies)
        webView.loadUrl(startUrl ?: XiaomiOAuth.authUrl(MqttAuthStore.deviceId(this)))
    }

    /**
     * The native QR flow already has the login cookies. The consent page is the only part that
     * needs a browser, so copy that session into the WebView before loading it.
     */
    private fun seedCookies(raw: String) {
        val manager = CookieManager.getInstance()
        manager.setAcceptCookie(true)
        raw.split(';').forEach { part ->
            val pair = part.trim()
            if (pair.contains('=')) {
                manager.setCookie("https://account.xiaomi.com", "$pair; path=/")
                manager.setCookie("https://xiaomi.com", "$pair; path=/")
                manager.setCookie("https://sts.api.io.mi.com", "$pair; path=/")
            }
        }
        manager.flush()
    }

    /** The OAuth redirect is deliberately an unreachable host; the code is what matters. */
    private fun handleRedirect(url: String): Boolean {
        if (handling) return true
        val uri = Uri.parse(url)
        if (!uri.host.equals("homeassistant.local", ignoreCase = true)) return false
        val code = uri.getQueryParameter("code")
            ?: uri.fragment?.let { Uri.parse("?$it").getQueryParameter("code") }
            ?: return false
        val state = uri.getQueryParameter("state")
        if (state != null && state != XiaomiOAuth.stateFor(MqttAuthStore.deviceId(this))) {
            status.text = stringsFor(this).alertAuthFailed.format("state changed")
            return true
        }
        handling = true
        status.text = stringsFor(this).alertAuthFinishing
        thread(name = "xiaomi-alert-oauth", isDaemon = true) {
            val result = runCatching { XiaomiOAuth.exchange(this, code, region) }
            ui {
                if (result.isSuccess) {
                    status.text = stringsFor(this).alertAuthDone
                    AlertService.reload(this)
                    setResult(RESULT_OK)
                    main.postDelayed({ finish() }, 800)
                } else {
                    status.text = stringsFor(this).alertAuthFailed.format(
                        result.exceptionOrNull()?.message ?: "",
                    )
                    handling = false
                }
            }
        }
        return true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (web?.canGoBack() == true) web?.goBack() else finish()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun ui(block: () -> Unit) = main.post(block)

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_REGION = "pl.lawinski.xiaomicam.extra.ALERT_REGION"
        const val EXTRA_URL = "pl.lawinski.xiaomicam.extra.ALERT_URL"
        const val EXTRA_COOKIES = "pl.lawinski.xiaomicam.extra.ALERT_COOKIES"
    }
}

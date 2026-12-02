/* SPDX-License-Identifier: Apache-2.0 */
package com.wireguard.android.activity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.view.MenuItem
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceError
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.wireguard.android.R
import com.wireguard.android.turn.VkAccountSession
import com.wireguard.android.turn.VkAccountStore
import java.util.concurrent.TimeUnit

/** VK owns all password, CAPTCHA and OTP screens. No JavaScript bridge or form interception. */
open class VkLoginActivity : AppCompatActivity() {
    private var webView: WebView? = null
    private var receiver: ResultReceiver? = null
    private var requestId = ""
    private var completed = false
    private var previousNetwork: Network? = null
    private var didBind = false
    private val handler = Handler(Looper.getMainLooper())
    private var cancelRegistered = false
    private val cancelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.getStringExtra("request_id") == requestId) finish()
        }
    }
    private val poll = object : Runnable {
        override fun run() {
            captureSession()
            if (!completed) handler.postDelayed(this, 1200)
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        supportActionBar?.setTitle(R.string.vk_account_title)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        receiver = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra("receiver", ResultReceiver::class.java)
            else intent.getParcelableExtra("receiver")
        requestId = intent.getStringExtra("request_id").orEmpty()
        if (receiver == null || requestId.isEmpty()) { finish(); return }
        ContextCompat.registerReceiver(this, cancelReceiver, IntentFilter(VkAccountCoordinator.CANCEL_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
        cancelRegistered = true
        bindPhysicalNetwork()

        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        layout.addView(TextView(this).apply {
            setText(R.string.vk_account_login_help)
            val padding = (12 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        })
        val cookies = CookieManager.getInstance()
        val view = WebView(this)
        webView = view
        layout.addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(layout)
        view.settings.apply {
            javaScriptEnabled = true // Required by VK ID's ordinary login and 2FA pages.
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // Present the installed Chromium version, rather than a stale hard-coded UA.
            userAgentString = WebSettings.getDefaultUserAgent(this@VkLoginActivity)
                .replace("; wv", "").replace("Version/4.0 ", "")
        }
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(view, true)
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                request == null || !allowedNavigation(request.url)
            override fun onPageFinished(view: WebView?, url: String?) {
                emitStage("page_finished", url?.let { Uri.parse(it).host })
                captureSession()
            }
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) emitStage("network_error", request.url.host, error?.errorCode ?: 0)
            }
            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, response: WebResourceResponse?) {
                if (request?.isForMainFrame == true) emitStage("http_error", request.url.host, response?.statusCode ?: 0)
            }
        }
        emitStage("opened")
        // The isolated WebView profile is ephemeral, including after a cancelled login.
        cookies.removeAllCookies {
            if (!isFinishing && !isDestroyed) {
                view.loadUrl("https://vk.ru/")
                handler.post(poll)
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (view.canGoBack()) view.goBack() else finish()
            }
        })
        handler.postDelayed({ if (!completed) finish() }, TimeUnit.MINUTES.toMillis(10))
    }

    private fun captureSession() {
        val view = webView ?: return
        if (completed || isFinishing) return
        val cookies = CookieManager.getInstance()
        for (domain in arrayOf("vk.ru", "vk.com")) {
            val pair = VkAccountSession.cookiePair(cookies.getCookie("https://$domain/"), cookies.getCookie("https://login.$domain/")) ?: continue
            // Android's CookieManager does not expose cookie expiry. Validate with VK
            // on use, re-login on rejection, and keep a conservative local maximum.
            val session = VkAccountSession(pair, view.settings.userAgentString, System.currentTimeMillis() + TimeUnit.DAYS.toMillis(30))
            if (!session.isUsable()) continue
            completed = true
            emitStage("session_ready")
            restoreNetwork()
            receiver?.send(1, Bundle().apply { putString("session", VkAccountStore.encode(session)) })
            finish()
            return
        }
    }

    private fun bindPhysicalNetwork() {
        val manager = getSystemService(ConnectivityManager::class.java)
        previousNetwork = manager.boundNetworkForProcess
        val network = manager.allNetworks.firstOrNull {
            val caps = manager.getNetworkCapabilities(it)
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        if (network != null) didBind = manager.bindProcessToNetwork(network)
    }

    private fun restoreNetwork() {
        if (didBind) getSystemService(ConnectivityManager::class.java).bindProcessToNetwork(previousNetwork)
        didBind = false
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) { finish(); return true }
        return super.onOptionsItemSelected(item)
    }

    override fun onDestroy() {
        emitStage("closed")
        handler.removeCallbacksAndMessages(null)
        if (cancelRegistered) unregisterReceiver(cancelReceiver)
        if (!completed) receiver?.send(0, null)
        webView?.apply {
            stopLoading()
            loadUrl("about:blank")
            clearCache(true)
            clearHistory()
            removeAllViews()
            destroy()
        }
        webView = null
        val resultReceiver = receiver
        CookieManager.getInstance().removeAllCookies {
            CookieManager.getInstance().flush()
            resultReceiver?.send(3, null)
        }
        WebStorage.getInstance().deleteAllData()
        restoreNetwork()
        super.onDestroy()
    }

    private fun emitStage(stage: String, host: String? = null, code: Int = 0) {
        // Forward only bounded diagnostics to the main process's existing log viewer.
        // No full URL, form field, cookie, OTP, or page contents cross this path.
        receiver?.send(2, Bundle().apply {
            putString("stage", stage)
            putString("host", host)
            putInt("code", code)
        })
    }

    companion object {
        fun allowedNavigation(uri: Uri): Boolean {
            val host = uri.host?.lowercase() ?: return false
            return uri.scheme == "https" && arrayOf("vk.ru", "vk.com", "vk.me", "vk.id").any { host == it || host.endsWith(".$it") }
        }
    }
}

/** Its own process and WebView data directory keep login separate from CAPTCHA. */
class VkIsolatedLoginActivity : VkLoginActivity()

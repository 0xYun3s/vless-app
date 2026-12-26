package com.yunes.myvlessapp

import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.text.TextUtils
import android.util.Log
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import go.Seq
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private var coreController: CoreController? = null
    private var configJson: String = ""
    private val coreMutex = Mutex()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var lastNetwork: Network? = null
    private var startupJob: Job? = null
    private var watchdogJob: Job? = null
    private var lastError: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Seq.setContext(applicationContext)
        Libv2ray.initCoreEnv(filesDir.absolutePath, "")
        Log.i(TAG, "Initialized ${Libv2ray.checkVersionX()}")

        coreController = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long {
                Log.i(TAG, "Xray core started")
                return 0
            }

            override fun shutdown(): Long {
                Log.i(TAG, "Xray core stopped")
                return 0
            }

            override fun onEmitStatus(l: Long, s: String?): Long {
                Log.d(TAG, "Xray status [$l]: $s")
                return 0
            }
        })

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    if (request.url.toString() == RETRY_URL) {
                        bootAndLoad()
                        return true
                    }
                    return false
                }
            }
            webChromeClient = WebChromeClient()
        }
        setContentView(webView)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        configJson = try {
            assets.open("config.json").bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read config.json", e)
            showError("Failed to load config.json: ${e.message ?: "unknown error"}")
            return
        }

        bootAndLoad()
    }

    private fun bootAndLoad() {
        startupJob?.cancel()
        showStatus("Connecting...")
        startupJob = lifecycleScope.launch {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                showError("Android System WebView does not support proxy override. Please update WebView.")
                return@launch
            }

            val started = startXray(forceRestart = false)
            if (!started) {
                showError("Failed to start Xray core: ${lastError ?: "unknown error"}")
                return@launch
            }

            applyWebViewProxy()
            webView.loadUrl(TARGET_URL)
            startNetworkWatcher()
            startWatchdog()
        }
    }

    private suspend fun startXray(forceRestart: Boolean): Boolean = withContext(Dispatchers.IO) {
        coreMutex.withLock {
            val controller = coreController ?: run {
                lastError = "CoreController is not initialized"
                return@withLock false
            }
            try {
                if (!forceRestart && controller.isRunning) {
                    return@withLock true
                }
                if (controller.isRunning) {
                    controller.stopLoop()
                }
                controller.startLoop(configJson, 0)
                lastError = null
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start Xray core", e)
                lastError = e.message ?: e.javaClass.simpleName
                false
            }
        }
    }

    private suspend fun applyWebViewProxy(): Unit = suspendCancellableCoroutine { cont ->
        val proxyConfig = ProxyConfig.Builder()
            .addProxyRule(PROXY_URL)
            .build()
        ProxyController.getInstance().setProxyOverride(
            proxyConfig,
            { it.run() },
            {
                if (cont.isActive) cont.resume(Unit)
            }
        )
    }

    private fun startNetworkWatcher() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        lastNetwork = cm.activeNetwork
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (network == lastNetwork) return
                lastNetwork = network
                lifecycleScope.launch(Dispatchers.IO) {
                    delay(1000)
                    startXray(forceRestart = true)
                }
            }

            override fun onLost(network: Network) {
                if (lastNetwork == network) {
                    lastNetwork = null
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register network callback", e)
        }
    }

    private fun startWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(25_000)
                val running = coreController?.isRunning == true
                if (!running || !isTunnelAlive()) {
                    Log.w(TAG, "Tunnel check failed (running=$running), restarting Xray")
                    startXray(forceRestart = true)
                }
            }
        }
    }

    private fun isTunnelAlive(): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(PROBE_URL)
                .openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress(PROXY_HOST, PROXY_PORT))) as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.responseCode == HttpURLConnection.HTTP_NO_CONTENT
        } catch (e: Exception) {
            Log.w(TAG, "Tunnel probe failed: ${e.message}")
            false
        } finally {
            conn?.disconnect()
        }
    }

    private fun showStatus(message: String) {
        val safe = TextUtils.htmlEncode(message)
        val html = """
            <!doctype html>
            <html>
              <head><meta name="viewport" content="width=device-width,initial-scale=1"></head>
              <body style="background:#111;color:#eee;font-family:sans-serif;display:flex;align-items:center;justify-content:center;height:100vh;margin:0;padding:24px;text-align:center;">
                <p>$safe</p>
              </body>
            </html>
        """.trimIndent()
        webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    private fun showError(message: String) {
        val safe = TextUtils.htmlEncode(message)
        val html = """
            <!doctype html>
            <html>
              <head><meta name="viewport" content="width=device-width,initial-scale=1"></head>
              <body style="background:#111;color:#eee;font-family:sans-serif;display:flex;flex-direction:column;align-items:center;justify-content:center;height:100vh;margin:0;padding:24px;text-align:center;">
                <h3 style="margin:0 0 12px;">Proxy Error</h3>
                <p style="margin:0 0 20px;color:#ccc;word-break:break-word;">$safe</p>
                <a href="$RETRY_URL" style="background:#2563eb;color:#fff;padding:10px 20px;border-radius:6px;text-decoration:none;">Retry</a>
              </body>
            </html>
        """.trimIndent()
        webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) webView.onResume()
    }

    override fun onPause() {
        if (::webView.isInitialized) webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        startupJob?.cancel()
        watchdogJob?.cancel()
        networkCallback?.let { cb ->
            try {
                getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
            } catch (_: Exception) {}
            networkCallback = null
        }
        try {
            coreController?.stopLoop()
        } catch (_: Exception) {}
        if (::webView.isInitialized) {
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MyVlessApp"
        private const val PROXY_HOST = "127.0.0.1"
        private const val PROXY_PORT = 10809
        private const val PROXY_URL = "http://$PROXY_HOST:$PROXY_PORT"
        private const val TARGET_URL = "https://m.youtube.com"
        private const val PROBE_URL = "https://www.google.com/generate_204"
        private const val RETRY_URL = "app://retry"
    }
}

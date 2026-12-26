package com.yunes.myvlessapp

import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import go.Seq
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private var coreController: CoreController? = null
    private var configJson: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Seq.setContext(applicationContext)
        Libv2ray.initCoreEnv(filesDir.absolutePath, "")
        configJson = assets.open("config.json").bufferedReader().use { it.readText() }

        coreController = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0
            override fun shutdown(): Long = 0
            override fun onEmitStatus(l: Long, s: String?): Long = 0
        })

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
        }
        setContentView(webView)

        startXray()
        setupWebViewProxy()
        webView.loadUrl("https://m.youtube.com")
        startNetworkWatcher()
        startWatchdog()
    }

    private fun startXray() {
        try {
            coreController?.stopLoop()
            coreController?.startLoop(configJson, 0)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun setupWebViewProxy() {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            val proxyConfig = ProxyConfig.Builder().addProxyRule("http://127.0.0.1:10809").build()
            ProxyController.getInstance().setProxyOverride(proxyConfig, { it.run() }) {}
        }
    }

    private fun startNetworkWatcher() {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                lifecycleScope.launch(Dispatchers.IO) {
                    delay(1000)
                    startXray()
                }
            }
        })
    }

    private fun startWatchdog() {
        lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(25_000)
                if (!isTunnelAlive()) startXray()
            }
        }
    }

    private fun isTunnelAlive(): Boolean = try {
        val conn = URL("https://www.google.com/generate_204")
            .openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 10809))) as HttpURLConnection
        conn.connectTimeout = 4000
        conn.readTimeout = 4000
        conn.responseCode == 204
    } catch (e: Exception) {
        false
    }

    override fun onDestroy() {
        try { coreController?.stopLoop() } catch (_: Exception) {}
        super.onDestroy()
    }
}

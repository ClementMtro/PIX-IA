package com.pixia.litertserver

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import com.pixia.litertserver.ktor.APP_COOKIE
import com.pixia.litertserver.ktor.appToken

/**
 * MainActivity: WebView pointing to the local admin server (http://localhost:3000/admin).
 * Single UI code: HTML is served by KtorServer.
 */
class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        fileUploadCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        fileUploadCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestPermissions()

        // Start the service automatically
        startServerService()

        // Create the WebView programmatically (no Compose)
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return false // Keep navigation inside the WebView
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    fileUploadCallback?.onReceiveValue(null)
                    fileUploadCallback = filePathCallback
                    fileChooserLauncher.launch("*/*")
                    return true
                }
            }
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

        CookieManager.getInstance().setCookie(
            "http://localhost:3000", "$APP_COOKIE=$appToken; Path=/; HttpOnly; SameSite=Strict"
        )

        // Wait for the server to be ready before loading the page
        loadAdminWithRetry(0)
    }

    private fun loadAdminWithRetry(attempt: Int) {
        if (attempt > 20) { // Max 10 seconds
            webView.loadData(
                "<html><body style='background:#111827;color:#dc2626;font-family:sans-serif;text-align:center;padding:50px'>" +
                "<h2>Error</h2><p>Unable to connect to local server (port 3000).</p>" +
                "<p>Make sure the service is running.</p></body></html>",
                "text/html", "UTF-8"
            )
            return
        }

        Handler(Looper.getMainLooper()).postDelayed({
            try {
                val url = java.net.URL("http://localhost:3000/admin")
                Thread {
                    try {
                        val conn = url.openConnection() as java.net.HttpURLConnection
                        conn.setRequestProperty("Cookie", "$APP_COOKIE=$appToken")
                        conn.connectTimeout = 500
                        conn.readTimeout = 500
                        val code = conn.responseCode
                        conn.disconnect()
                        if (code == 200) {
                            runOnUiThread { webView.loadUrl("http://localhost:3000/admin") }
                        } else {
                            runOnUiThread { loadAdminWithRetry(attempt + 1) }
                        }
                    } catch (_: Exception) {
                        runOnUiThread { loadAdminWithRetry(attempt + 1) }
                    }
                }.start()
            } catch (_: Exception) {
                loadAdminWithRetry(attempt + 1)
            }
        }, 500)
    }

    private fun requestPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }
    }

    private fun startServerService() {
        val intent = Intent(this, LiteRTService::class.java).apply {
            action = LiteRTService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

}

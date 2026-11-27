package com.resolvetela.app

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

class AuthWebViewActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var notifiedConnected = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_auth_webview)

        val serverUrl = intent.getStringExtra(EXTRA_SERVER_URL)
            ?: MainActivity.DEFAULT_SERVER_URL
        val targetHost = Uri.parse(serverUrl).host.orEmpty()

        webView = findViewById(R.id.authWebView)
        val btnDone = findViewById<MaterialButton>(R.id.btnDoneAuth)

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = userAgentString.replace("; wv", "")
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                cookieManager.flush()
                if (url != null && targetHost.isNotBlank()) {
                    val currentHost = Uri.parse(url).host.orEmpty()
                    if (currentHost == targetHost && !url.contains("/__cookie_check.html")) {
                        btnDone.text = "Concluído ✓"
                        if (!notifiedConnected) {
                            notifiedConnected = true
                            Toast.makeText(
                                this@AuthWebViewActivity,
                                "Sessão conectada! Toque em Concluído.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        }

        btnDone.setOnClickListener {
            cookieManager.flush()
            finish()
        }

        webView.loadUrl(serverUrl)
    }

    override fun onDestroy() {
        CookieManager.getInstance().flush()
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SERVER_URL = "extra_server_url"
    }
}

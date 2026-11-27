package com.resolvetela.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.method.ScrollingMovementMethod
import android.util.Base64
import android.util.DisplayMetrics
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

class OverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var windowManager: WindowManager

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var resultView: View? = null
    private var resultParams: WindowManager.LayoutParams? = null

    private var serverUrl: String = MainActivity.DEFAULT_SERVER_URL
    private var captureWidth: Int = 720
    private var captureHeight: Int = 1280
    private var captureDensity: Int = DisplayMetrics.DENSITY_HIGH
    private var isCapturing: Boolean = false
    private var activeJob: Job? = null

    private var warmWebView: WebView? = null
    private var warmPageReady: CompletableDeferred<String>? = null
    private var warmLastUrl: String = ""
    private var activeFetchDeferred: CompletableDeferred<String>? = null
    private var skipDirectHttp: Boolean = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            serviceScope.launch {
                stopSelf()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        val foregroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundType)

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
        serverUrl = normalizeServerUrl(
            intent.getStringExtra(EXTRA_SERVER_URL) ?: MainActivity.DEFAULT_SERVER_URL
        )

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        setupMediaProjection(resultCode, resultData)
        showFloatingBubble()

        skipDirectHttp = serverUrl.contains(".run.app", ignoreCase = true)
        serviceScope.launch {
            ensureWarmWebViewReady()
        }

        return START_NOT_STICKY
    }

    private fun normalizeServerUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return MainActivity.DEFAULT_SERVER_URL
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val parsed = Uri.parse(withScheme)
        val scheme = parsed.scheme ?: "https"
        val authority = parsed.authority
        return if (!authority.isNullOrBlank()) "$scheme://$authority" else withScheme
    }

    private fun setupMediaProjection(resultCode: Int, resultData: Intent) {
        releaseProjectionResources()

        val (screenW, screenH, density) = getScreenDimensions()
        val maxDim = 1280
        val scale = if (maxOf(screenW, screenH) > maxDim) {
            maxDim.toFloat() / maxOf(screenW, screenH).toFloat()
        } else {
            1f
        }
        captureWidth = (screenW * scale).roundToInt().coerceAtLeast(320)
        captureHeight = (screenH * scale).roundToInt().coerceAtLeast(320)
        captureDensity = density

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = manager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            stopSelf()
            return
        }
        mediaProjection = projection
        projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

        val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "ResolveTelaCapture",
            captureWidth,
            captureHeight,
            captureDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            Handler(Looper.getMainLooper())
        )
    }

    private fun getScreenDimensions(): Triple<Int, Int, Int> {
        val density = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            Triple(bounds.width(), bounds.height(), density)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            Triple(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
        }
    }

    private fun showFloatingBubble() {
        if (bubbleView != null) return

        val themedContext = ContextThemeWrapper(this, R.style.Theme_ResolveTela)
        val view = LayoutInflater.from(themedContext).inflate(R.layout.overlay_bubble, null)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 320
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).roundToInt()
                    val dy = (event.rawY - initialTouchY).roundToInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        moved = true
                    }
                    params.x = initialX + dx
                    params.y = initialY + dy
                    windowManager.updateViewLayout(view, params)
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        captureAndSolve()
                    }
                    true
                }

                else -> false
            }
        }

        bubbleView = view
        bubbleParams = params
        windowManager.addView(view, params)
    }

    private fun ensureResultOverlay(): View {
        resultView?.let { return it }

        val themedContext = ContextThemeWrapper(this, R.style.Theme_ResolveTela)
        val view = LayoutInflater.from(themedContext).inflate(R.layout.overlay_result, null)

        val screenW = resources.displayMetrics.widthPixels
        val cardWidth = min(screenW - dpToPx(24), dpToPx(380))

        val params = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dpToPx(56)
        }

        view.findViewById<TextView>(R.id.tvEssayAnswer).movementMethod = ScrollingMovementMethod()
        view.findViewById<TextView>(R.id.btnCloseOverlay).setOnClickListener { hideResultOverlay() }
        view.findViewById<Button>(R.id.btnDismiss).setOnClickListener { hideResultOverlay() }
        view.findViewById<Button>(R.id.btnRecapture).setOnClickListener { captureAndSolve() }

        resultView = view
        resultParams = params
        windowManager.addView(view, params)
        return view
    }

    private fun hideResultOverlay() {
        resultView?.visibility = View.GONE
    }

    private fun captureAndSolve() {
        if (isCapturing) return
        isCapturing = true
        activeJob?.cancel()

        activeJob = serviceScope.launch {
            try {
                bubbleView?.visibility = View.GONE
                resultView?.visibility = View.GONE
                delay(110)

                val base64Image = captureScreenBase64()
                bubbleView?.visibility = View.VISIBLE

                if (base64Image == null) {
                    showErrorOverlay("Não foi possível capturar a tela. Tente novamente.")
                    return@launch
                }

                showLoadingOverlay()

                val finalOutcome = if (skipDirectHttp) {
                    postSolveViaWarmWebView(base64Image)
                } else {
                    val directOutcome = withContext(Dispatchers.IO) {
                        postSolveRequest(base64Image)
                    }
                    if (directOutcome.needsWebViewFallback) {
                        skipDirectHttp = true
                        postSolveViaWarmWebView(base64Image)
                    } else {
                        directOutcome
                    }
                }

                if (finalOutcome.errorMessage != null) {
                    showErrorOverlay(finalOutcome.errorMessage, finalOutcome.needsAuth)
                } else {
                    showResultOverlay(finalOutcome)
                }
            } finally {
                bubbleView?.visibility = View.VISIBLE
                isCapturing = false
            }
        }
    }

    private suspend fun captureScreenBase64(): String? {
        val reader = imageReader ?: return null
        var image: Image? = null

        for (attempt in 0 until 6) {
            image = reader.acquireLatestImage()
            if (image != null) break
            delay(65)
        }

        if (image == null) return null

        return withContext(Dispatchers.Default) {
            var fullBitmap: Bitmap? = null
            var croppedBitmap: Bitmap? = null
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * captureWidth
                val paddedWidth = captureWidth + rowPadding / pixelStride

                fullBitmap = Bitmap.createBitmap(paddedWidth, captureHeight, Bitmap.Config.ARGB_8888)
                fullBitmap.copyPixelsFromBuffer(buffer)

                croppedBitmap = if (paddedWidth != captureWidth) {
                    Bitmap.createBitmap(fullBitmap, 0, 0, captureWidth, captureHeight)
                } else {
                    fullBitmap
                }

                val output = ByteArrayOutputStream()
                croppedBitmap.compress(Bitmap.CompressFormat.JPEG, 80, output)
                Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
            } catch (_: Exception) {
                null
            } finally {
                if (croppedBitmap != null && croppedBitmap !== fullBitmap) {
                    croppedBitmap.recycle()
                }
                fullBitmap?.recycle()
                image.close()
            }
        }
    }

    private data class SolveOutcome(
        val type: String = "not_found",
        val summary: String = "",
        val optionLetter: String = "",
        val optionText: String = "",
        val answer: String = "",
        val message: String = "",
        val errorMessage: String? = null,
        val needsAuth: Boolean = false,
        val needsWebViewFallback: Boolean = false
    )

    private fun isHtmlPayload(body: String, contentType: String?): Boolean {
        val ct = contentType?.lowercase().orEmpty()
        if (ct.contains("text/html")) return true
        val trimmed = body.trimStart()
        return trimmed.startsWith("<!doctype", ignoreCase = true) ||
            trimmed.startsWith("<html", ignoreCase = true) ||
            trimmed.startsWith("<")
    }

    private fun parseSolveJson(status: Int, body: String, contentType: String?): SolveOutcome {
        if (body.isBlank()) {
            return SolveOutcome(errorMessage = "Resposta vazia do servidor (HTTP $status).")
        }
        if (isHtmlPayload(body, contentType)) {
            val isAuthHtml = body.contains("Cookie check", ignoreCase = true) ||
                body.contains("accounts.google.com", ignoreCase = true) ||
                body.contains("applet-auth-bridge", ignoreCase = true)
            return if (isAuthHtml) {
                SolveOutcome(
                    errorMessage = "Sessão expirada ou login necessário. Toque em 'Autenticar Agora' para conectar sua conta.",
                    needsAuth = true
                )
            } else {
                SolveOutcome(
                    errorMessage = "O servidor retornou uma página HTML (HTTP $status) em vez de JSON. Verifique se a URL do servidor termina em .run.app e se o app está ativo."
                )
            }
        }

        return try {
            val json = JSONObject(body)
            val err = json.optString("error", "")
            if (status !in 200..299 || err.isNotBlank()) {
                SolveOutcome(
                    errorMessage = err.ifBlank { "Erro HTTP $status ao analisar a questão." }
                )
            } else {
                SolveOutcome(
                    type = json.optString("type", "not_found"),
                    summary = json.optString("questionSummary", ""),
                    optionLetter = json.optString("optionLetter", ""),
                    optionText = json.optString("optionText", ""),
                    answer = json.optString("answer", ""),
                    message = json.optString("message", "")
                )
            }
        } catch (e: Exception) {
            SolveOutcome(
                errorMessage = "Resposta inválida do servidor (HTTP $status): ${e.localizedMessage ?: "formato inesperado"}"
            )
        }
    }

    private fun postSolveRequest(imageBase64: String): SolveOutcome {
        var connection: HttpURLConnection? = null
        return try {
            val endpoint = URL("$serverUrl/api/solve")
            connection = (endpoint.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                connectTimeout = 15000
                readTimeout = 45000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json")

                val cookies = CookieManager.getInstance().getCookie(serverUrl)
                if (!cookies.isNullOrBlank()) {
                    setRequestProperty("Cookie", cookies)
                }
            }

            val payload = JSONObject().apply {
                put("imageBase64", imageBase64)
                put("mimeType", "image/jpeg")
            }.toString()

            connection.outputStream.use { os ->
                os.write(payload.toByteArray(Charsets.UTF_8))
                os.flush()
            }

            val status = connection.responseCode
            val contentType = connection.contentType
            if (status in 300..399 || status == 401 || status == 403) {
                return SolveOutcome(needsWebViewFallback = true)
            }

            val stream = if (status in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }

            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (isHtmlPayload(body, contentType)) {
                return SolveOutcome(needsWebViewFallback = true)
            }

            parseSolveJson(status, body, contentType)
        } catch (e: Exception) {
            SolveOutcome(
                errorMessage = "Falha de conexão com o servidor: ${e.localizedMessage ?: "erro desconhecido"}"
            )
        } finally {
            connection?.disconnect()
        }
    }

    private inner class JsBridge {
        @JavascriptInterface
        fun onFetchResult(payload: String) {
            activeFetchDeferred?.complete(payload)
        }
    }

    private fun destroyWarmWebView() {
        warmWebView?.let {
            try {
                it.stopLoading()
                it.destroy()
            } catch (_: Exception) {
            }
        }
        warmWebView = null
        warmPageReady = null
        warmLastUrl = ""
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun ensureWarmWebViewReady(forceReload: Boolean = false): String {
        val currentDeferred = warmPageReady
        if (!forceReload && warmWebView != null && currentDeferred != null) {
            if (currentDeferred.isCompleted) {
                if (currentDeferred.await() == "READY") {
                    return "READY"
                }
            } else {
                return withTimeoutOrNull(16000) { currentDeferred.await() } ?: "TIMEOUT"
            }
        }

        destroyWarmWebView()

        val targetHost = Uri.parse(serverUrl).host.orEmpty()
        val readyDeferred = CompletableDeferred<String>()
        warmPageReady = readyDeferred
        warmLastUrl = ""

        val wv = WebView(applicationContext)
        warmWebView = wv

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(wv, true)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = userAgentString.replace("; wv", "")
        }

        wv.addJavascriptInterface(JsBridge(), "ResolveTelaBridge")

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                cookieManager.flush()
                if (url == null || readyDeferred.isCompleted) return
                warmLastUrl = url
                if (url.contains("/__cookie_check.html") ||
                    url.contains("applet-auth-bridge")
                ) {
                    return
                }

                val currentHost = Uri.parse(url).host.orEmpty()
                if (currentHost.contains("accounts.google.com", ignoreCase = true)) {
                    readyDeferred.complete("AUTH_REQUIRED")
                } else if (targetHost.isBlank() || currentHost == targetHost) {
                    serviceScope.launch {
                        delay(80)
                        if (!readyDeferred.isCompleted) {
                            readyDeferred.complete("READY")
                        }
                    }
                } else {
                    readyDeferred.complete("AUTH_REQUIRED")
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request?.isForMainFrame == true && !readyDeferred.isCompleted) {
                    val code = errorResponse?.statusCode ?: 500
                    if (code == 401 || code == 403) {
                        readyDeferred.complete("AUTH_REQUIRED")
                    } else if (code >= 400) {
                        readyDeferred.complete("HTTP_ERROR:$code")
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true && !readyDeferred.isCompleted) {
                    readyDeferred.complete("NET_ERROR:${error?.description ?: "falha de rede"}")
                }
            }
        }

        wv.loadUrl("$serverUrl/")
        return withTimeoutOrNull(16000) { readyDeferred.await() } ?: "TIMEOUT"
    }

    private suspend fun executeSolveInWarmWebView(imageBase64: String): JSONObject? {
        val wv = warmWebView ?: return null
        val fetchDeferred = CompletableDeferred<String>()
        activeFetchDeferred = fetchDeferred

        val quotedImage = JSONObject.quote(imageBase64)
        val js = """
            (async function() {
              try {
                const res = await fetch('/api/solve', {
                  method: 'POST',
                  credentials: 'include',
                  headers: { 'Content-Type': 'application/json' },
                  body: JSON.stringify({ imageBase64: $quotedImage, mimeType: 'image/jpeg' })
                });
                const text = await res.text();
                ResolveTelaBridge.onFetchResult(JSON.stringify({
                  status: res.status,
                  redirected: res.redirected,
                  ct: res.headers.get('content-type') || '',
                  body: text
                }));
              } catch (e) {
                ResolveTelaBridge.onFetchResult(JSON.stringify({
                  status: 0,
                  redirected: false,
                  ct: '',
                  body: '',
                  err: String(e)
                }));
              }
            })();
        """.trimIndent()

        wv.evaluateJavascript(js, null)
        val rawBridgePayload = withTimeoutOrNull(45000) { fetchDeferred.await() } ?: return null
        CookieManager.getInstance().flush()
        return JSONObject(rawBridgePayload)
    }

    private suspend fun postSolveViaWarmWebView(imageBase64: String): SolveOutcome {
        return try {
            for (attempt in 0..1) {
                val readyState = ensureWarmWebViewReady(forceReload = attempt > 0)
                if (readyState == "AUTH_REQUIRED") {
                    destroyWarmWebView()
                    return SolveOutcome(
                        errorMessage = "Sessão expirada ou login necessário. Toque em 'Autenticar Agora' para conectar sua conta.",
                        needsAuth = true
                    )
                }
                if (readyState == "TIMEOUT") {
                    val stuckOnAuth = warmLastUrl.contains("__cookie_check") ||
                        warmLastUrl.contains("applet-auth-bridge") ||
                        warmLastUrl.contains("accounts.google.com")
                    destroyWarmWebView()
                    return SolveOutcome(
                        errorMessage = if (stuckOnAuth) {
                            "Sessão expirada ou login necessário. Toque em 'Autenticar Agora' para conectar sua conta."
                        } else {
                            "Tempo esgotado ao conectar no servidor ResolveTela."
                        },
                        needsAuth = stuckOnAuth
                    )
                }
                if (readyState.startsWith("HTTP_ERROR:")) {
                    val code = readyState.removePrefix("HTTP_ERROR:")
                    destroyWarmWebView()
                    return SolveOutcome(
                        errorMessage = "O servidor respondeu HTTP $code. Verifique se o link ($serverUrl) está publicado e ativo."
                    )
                }
                if (readyState.startsWith("NET_ERROR:")) {
                    val msg = readyState.removePrefix("NET_ERROR:")
                    destroyWarmWebView()
                    return SolveOutcome(
                        errorMessage = "Não foi possível alcançar o servidor: $msg"
                    )
                }

                val envelope = executeSolveInWarmWebView(imageBase64)
                    ?: return SolveOutcome(
                        errorMessage = "Tempo esgotado aguardando resposta da análise."
                    )

                val jsErr = envelope.optString("err", "")
                val status = envelope.optInt("status", 0)
                val redirected = envelope.optBoolean("redirected", false)
                val ct = envelope.optString("ct", "")
                val body = envelope.optString("body", "")

                if ((redirected || status == 401 || status == 403 || isHtmlPayload(body, ct)) && attempt == 0) {
                    continue
                }

                if (jsErr.isNotBlank() || status == 0) {
                    return SolveOutcome(
                        errorMessage = "Falha ao enviar captura pelo navegador interno: ${jsErr.ifBlank { "erro de rede" }}"
                    )
                }

                return parseSolveJson(status, body, ct)
            }

            SolveOutcome(
                errorMessage = "Sessão expirada. Toque em 'Autenticar Agora' para conectar sua conta.",
                needsAuth = true
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SolveOutcome(
                errorMessage = "Erro ao consultar servidor: ${e.localizedMessage ?: "erro desconhecido"}"
            )
        }
    }

    private fun showLoadingOverlay() {
        val view = ensureResultOverlay()
        view.visibility = View.VISIBLE
        view.findViewById<LinearLayout>(R.id.layoutLoading).visibility = View.VISIBLE
        view.findViewById<LinearLayout>(R.id.layoutResult).visibility = View.GONE
        view.findViewById<LinearLayout>(R.id.layoutActions).visibility = View.GONE
    }

    private fun showErrorOverlay(message: String, needsAuth: Boolean = false) {
        val view = ensureResultOverlay()
        view.visibility = View.VISIBLE
        view.findViewById<LinearLayout>(R.id.layoutLoading).visibility = View.GONE
        view.findViewById<LinearLayout>(R.id.layoutResult).visibility = View.VISIBLE
        view.findViewById<LinearLayout>(R.id.layoutActions).visibility = View.VISIBLE

        view.findViewById<TextView>(R.id.tvQuestionType).text = "Aviso"
        view.findViewById<TextView>(R.id.tvQuestionSummary).text = ""
        view.findViewById<LinearLayout>(R.id.layoutMultipleChoice).visibility = View.GONE
        view.findViewById<LinearLayout>(R.id.layoutEssay).visibility = View.GONE

        val tvError = view.findViewById<TextView>(R.id.tvErrorMessage)
        tvError.visibility = View.VISIBLE
        tvError.text = message

        val btnRecapture = view.findViewById<Button>(R.id.btnRecapture)
        if (needsAuth) {
            btnRecapture.text = "Autenticar Agora"
            btnRecapture.setOnClickListener {
                hideResultOverlay()
                val authIntent = Intent(this, AuthWebViewActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(AuthWebViewActivity.EXTRA_SERVER_URL, serverUrl)
                }
                startActivity(authIntent)
            }
        } else {
            btnRecapture.setText(R.string.new_capture)
            btnRecapture.setOnClickListener { captureAndSolve() }
        }
    }

    private fun showResultOverlay(outcome: SolveOutcome) {
        val view = ensureResultOverlay()
        view.visibility = View.VISIBLE
        view.findViewById<LinearLayout>(R.id.layoutLoading).visibility = View.GONE
        view.findViewById<LinearLayout>(R.id.layoutResult).visibility = View.VISIBLE
        view.findViewById<LinearLayout>(R.id.layoutActions).visibility = View.VISIBLE

        val btnRecapture = view.findViewById<Button>(R.id.btnRecapture)
        btnRecapture.setText(R.string.new_capture)
        btnRecapture.setOnClickListener { captureAndSolve() }

        val tvType = view.findViewById<TextView>(R.id.tvQuestionType)
        val tvSummary = view.findViewById<TextView>(R.id.tvQuestionSummary)
        val layoutMc = view.findViewById<LinearLayout>(R.id.layoutMultipleChoice)
        val layoutEssay = view.findViewById<LinearLayout>(R.id.layoutEssay)
        val tvError = view.findViewById<TextView>(R.id.tvErrorMessage)

        tvSummary.text = outcome.summary
        layoutMc.visibility = View.GONE
        layoutEssay.visibility = View.GONE
        tvError.visibility = View.GONE

        when (outcome.type) {
            "multiple_choice" -> {
                tvType.text = "Alternativa Correta"
                layoutMc.visibility = View.VISIBLE
                val tvLetter = view.findViewById<TextView>(R.id.tvOptionLetter)
                val tvOption = view.findViewById<TextView>(R.id.tvOptionText)
                tvLetter.text = if (outcome.optionLetter.isNotBlank()) "${outcome.optionLetter})" else ""
                tvOption.text = outcome.optionText
            }

            "essay" -> {
                tvType.text = "Resposta Direta"
                layoutEssay.visibility = View.VISIBLE
                val tvEssay = view.findViewById<TextView>(R.id.tvEssayAnswer)
                val btnCopy = view.findViewById<Button>(R.id.btnCopyAnswer)
                tvEssay.text = outcome.answer
                tvEssay.scrollTo(0, 0)
                btnCopy.setText(R.string.copy_answer)
                btnCopy.setOnClickListener {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("ResolveTela", outcome.answer))
                    btnCopy.setText(R.string.copied)
                    serviceScope.launch {
                        delay(1500)
                        btnCopy.setText(R.string.copy_answer)
                    }
                }
            }

            else -> {
                tvType.text = "Questão não identificada"
                tvError.visibility = View.VISIBLE
                tvError.text = outcome.message.ifBlank {
                    "Não foi possível localizar um exercício legível nesta tela."
                }
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ResolveTela Captura Flutuante",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ResolveTela ativo")
            .setContentText("Toque no botão flutuante para resolver uma questão.")
            .setSmallIcon(R.drawable.ic_bubble)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .build()
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).roundToInt()
    }

    private fun releaseProjectionResources() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
    }

    override fun onDestroy() {
        activeJob?.cancel()
        serviceScope.cancel()
        destroyWarmWebView()
        bubbleView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        bubbleView = null

        resultView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        resultView = null

        releaseProjectionResources()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_SERVER_URL = "extra_server_url"
        private const val CHANNEL_ID = "resolvetela_capture"
        private const val NOTIFICATION_ID = 1042
    }
}

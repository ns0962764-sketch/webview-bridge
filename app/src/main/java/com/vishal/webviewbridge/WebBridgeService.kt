package com.vishal.webviewbridge

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

class WebBridgeService : Service() {
    companion object {
        const val PORT = 8765
        const val CHANNEL_ID = "mc_webview_bridge"
    }

    private lateinit var windowManager: WindowManager
    private lateinit var webView: WebView
    private lateinit var layoutParams: WindowManager.LayoutParams
    private val mainHandler = Handler(Looper.getMainLooper())
    private val encodeExecutor = Executors.newSingleThreadExecutor()
    private val encodingBusy = AtomicBoolean(false)
    private val latestPng = AtomicReference<ByteArray>(ByteArray(0))
    private var serverSocket: ServerSocket? = null

    @Volatile private var running = false
    @Volatile private var loopEnabled = true
    @Volatile private var fullscreenVideo = true
    @Volatile private var viewW = 960
    @Volatile private var viewH = 540
    @Volatile private var outW = 426
    @Volatile private var outH = 240
    private var frameTick = 0

    // Reused software bitmap for direct scaled draw (minimal GC, low latency)
    private var drawBitmap: Bitmap? = null
    private var drawCanvas: Canvas? = null

    private fun buildHelperJs(): String {
        val fsFlag = if (fullscreenVideo) "true" else "false"
        val lpFlag = if (loopEnabled) "true" else "false"
        return """
        (function(){
          window.__mcFs = $fsFlag;
          window.__mcLoop = $lpFlag;
          if (window.__mcCinemaInit) return;
          window.__mcCinemaInit = true;
          var fsCanvas = document.createElement('canvas');
          fsCanvas.style.position = 'fixed';
          fsCanvas.style.left = '0';
          fsCanvas.style.top = '0';
          fsCanvas.style.width = '100vw';
          fsCanvas.style.height = '100vh';
          fsCanvas.style.background = '#000';
          fsCanvas.style.pointerEvents = 'none';
          fsCanvas.style.zIndex = '2147483647';
          fsCanvas.style.display = 'none';
          document.body.appendChild(fsCanvas);

          setInterval(function(){
            var vids = Array.prototype.slice.call(document.querySelectorAll('video'));
            var best = null;
            var bestArea = 0;
            vids.forEach(function(v){
              if (window.__mcLoop) {
                v.loop = true;
                if (v.ended) { try { v.currentTime = 0; v.play(); } catch(e){} }
              } else {
                v.loop = false;
              }
              var r = v.getBoundingClientRect();
              var area = r.width * r.height;
              if (area > bestArea && v.readyState >= 2) {
                bestArea = area;
                best = v;
              }
            });

            if (best && window.__mcFs) {
              fsCanvas.style.display = 'block';
              var cw = 426, ch = 240;
              if (window.innerHeight > window.innerWidth) { cw = 240; ch = 426; }
              if (fsCanvas.width !== cw || fsCanvas.height !== ch) { fsCanvas.width = cw; fsCanvas.height = ch; }
              var ctx = fsCanvas.getContext('2d');
              ctx.fillStyle = '#000';
              ctx.fillRect(0, 0, cw, ch);
              var vw = best.videoWidth || cw, vh = best.videoHeight || ch;
              var scale = Math.min(cw / vw, ch / vh);
              var dw = vw * scale, dh = vh * scale;
              var dx = (cw - dw) / 2, dy = (ch - dh) / 2;
              try { ctx.drawImage(best, dx, dy, dw, dh); } catch(e){}
            } else if (best && !window.__mcFs) {
              var r = best.getBoundingClientRect();
              fsCanvas.style.display = 'block';
              fsCanvas.style.left = r.left + 'px';
              fsCanvas.style.top = r.top + 'px';
              fsCanvas.style.width = r.width + 'px';
              fsCanvas.style.height = r.height + 'px';
              var cw = Math.min(426, Math.max(64, Math.round(r.width)));
              var ch = Math.min(426, Math.max(64, Math.round(r.height)));
              if (fsCanvas.width !== cw || fsCanvas.height !== ch) { fsCanvas.width = cw; fsCanvas.height = ch; }
              try { fsCanvas.getContext('2d').drawImage(best, 0, 0, cw, ch); } catch(e){}
            } else {
              fsCanvas.style.display = 'none';
              fsCanvas.style.left = '0';
              fsCanvas.style.top = '0';
              fsCanvas.style.width = '100vw';
              fsCanvas.style.height = '100vh';
            }
          }, 60);
        })();
        """.trimIndent()
    }

    private fun normalizeVideoUrl(raw: String): String {
        if (!fullscreenVideo) return raw
        val ytRegex = Regex("""(?:youtu\.be/|youtube\.com/(?:watch\?v=|shorts/|embed/))([A-Za-z0-9_-]{11})""")
        val m = ytRegex.find(raw)
        if (m != null) {
            val id = m.groupValues[1]
            val loopPart = if (loopEnabled) "&loop=1&playlist=$id" else ""
            return "https://www.youtube.com/embed/$id?autoplay=1&playsinline=1&controls=0&rel=0$loopPart"
        }
        return raw
    }

    private val captureRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            frameTick++
            if (frameTick % 20 == 0) {
                webView.evaluateJavascript(buildHelperJs(), null)
            }
            captureFrameFast()
            mainHandler.postDelayed(this, 60L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate() {
        super.onCreate()
        startAsForeground()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        webView = WebView(this).apply {
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            setInitialScale(85)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.userAgentString =
                "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = false
                override fun onPageFinished(view: WebView, url: String?) {
                    super.onPageFinished(view, url)
                    view.evaluateJavascript(buildHelperJs(), null)
                }
            }
            webChromeClient = WebChromeClient()
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        layoutParams = WindowManager.LayoutParams(
            viewW,
            viewH,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            alpha = 0.005f
        }
        windowManager.addView(webView, layoutParams)
        webView.onResume()
        webView.resumeTimers()

        running = true
        mainHandler.postDelayed(captureRunnable, 300L)
        startHttpServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startUrl = intent?.getStringExtra("start_url").orEmpty().ifBlank { "https://www.google.com" }
        mainHandler.post {
            webView.onResume()
            webView.resumeTimers()
            webView.loadUrl(startUrl)
        }
        return START_STICKY
    }

    private fun resizeToAspect(bw: Float, bh: Float) {
        val ratio = (bw / bh).coerceIn(0.35f, 3.0f)
        if (ratio >= 1.0f) {
            viewW = 960
            viewH = (960f / ratio).roundToInt().coerceIn(320, 960)
            outW = 426
            outH = (426f / ratio).roundToInt().coerceIn(160, 426)
        } else {
            viewH = 960
            viewW = (960f * ratio).roundToInt().coerceIn(320, 960)
            outH = 426
            outW = (426f * ratio).roundToInt().coerceIn(160, 426)
        }
        mainHandler.post {
            try {
                layoutParams.width = viewW
                layoutParams.height = viewH
                windowManager.updateViewLayout(webView, layoutParams)
            } catch (_: Exception) {
            }
        }
    }

    private fun startAsForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "MC WebView Bridge", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MC WebView Bridge v4 Cinema")
            .setContentText("Fast Video + Loop + Fullscreen on 127.0.0.1:$PORT")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, 101, notif, fgsType)
    }

    private fun captureFrameFast() {
        if (encodingBusy.get()) return
        try {
            val w = if (webView.width > 0) webView.width else viewW
            val h = if (webView.height > 0) webView.height else viewH
            val tw = outW
            val th = outH

            var bmp = drawBitmap
            if (bmp == null || bmp.isRecycled || bmp.width != tw || bmp.height != th) {
                bmp?.recycle()
                bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
                drawBitmap = bmp
                drawCanvas = Canvas(bmp)
            }
            val canvas = drawCanvas ?: return
            canvas.save()
            canvas.scale(tw.toFloat() / w.toFloat(), th.toFloat() / h.toFloat())
            webView.draw(canvas)
            canvas.restore()

            val copyForEncode = bmp.copy(Bitmap.Config.ARGB_8888, false)
            if (encodingBusy.compareAndSet(false, true)) {
                encodeExecutor.execute {
                    try {
                        val out = ByteArrayOutputStream(32768)
                        copyForEncode.compress(Bitmap.CompressFormat.PNG, 0, out)
                        latestPng.set(out.toByteArray())
                    } catch (_: Exception) {
                    } finally {
                        copyForEncode.recycle()
                        encodingBusy.set(false)
                    }
                }
            } else {
                copyForEncode.recycle()
            }
        } catch (_: Exception) {
        }
    }

    private fun applyVolumeJs(level: Float) {
        val v = level.coerceIn(0f, 1f)
        val muted = if (v <= 0.01f) "true" else "false"
        val js = "(function(){document.querySelectorAll('video,audio').forEach(function(m){m.muted=$muted;m.volume=$v;});})();"
        mainHandler.post { webView.evaluateJavascript(js, null) }
    }

    private fun startHttpServer() {
        Thread {
            try {
                serverSocket = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))
                while (running) {
                    val client = serverSocket?.accept() ?: break
                    Thread { handleClient(client) }.start()
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                val reqLine = reader.readLine() ?: return
                val parts = reqLine.split(" ")
                if (parts.size < 2) return
                val fullPath = parts[1]
                val path = fullPath.substringBefore("?")
                val query = fullPath.substringAfter("?", "")
                val params = parseQuery(query)

                when (path) {
                    "/frame" -> {
                        val png = latestPng.get()
                        if (png.isNotEmpty()) {
                            writeBytes(s, "200 OK", "image/png", png)
                        } else {
                            writeText(s, "503 Service Unavailable", "warming up")
                        }
                    }
                    "/url" -> {
                        params["fs"]?.let { fullscreenVideo = (it == "1") }
                        params["loop"]?.let { loopEnabled = (it == "1") }
                        val raw = params["target"] ?: "https://www.google.com"
                        val finalUrl = normalizeVideoUrl(raw)
                        mainHandler.post {
                            webView.onResume()
                            webView.resumeTimers()
                            webView.loadUrl(finalUrl)
                        }
                        writeText(s, "200 OK", "ok")
                    }
                    "/loop" -> {
                        loopEnabled = (params["on"] == "1")
                        mainHandler.post { webView.evaluateJavascript("window.__mcLoop=${loopEnabled};", null) }
                        writeText(s, "200 OK", "ok")
                    }
                    "/fullscreen" -> {
                        fullscreenVideo = (params["on"] == "1")
                        mainHandler.post { webView.evaluateJavascript("window.__mcFs=${fullscreenVideo};", null) }
                        writeText(s, "200 OK", "ok")
                    }
                    "/resize" -> {
                        val bw = params["bw"]?.toFloatOrNull() ?: 3f
                        val bh = params["bh"]?.toFloatOrNull() ?: 2f
                        resizeToAspect(bw, bh)
                        writeText(s, "200 OK", "ok")
                    }
                    "/click" -> {
                        val w = if (webView.width > 0) webView.width else viewW
                        val h = if (webView.height > 0) webView.height else viewH
                        val x = (params["x"]?.toFloatOrNull() ?: 0.5f) * w
                        val y = (params["y"]?.toFloatOrNull() ?: 0.5f) * h
                        mainHandler.post {
                            val now = SystemClock.uptimeMillis()
                            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
                            val up = MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_UP, x, y, 0)
                            webView.dispatchTouchEvent(down)
                            webView.dispatchTouchEvent(up)
                            down.recycle()
                            up.recycle()
                        }
                        writeText(s, "200 OK", "ok")
                    }
                    "/scroll" -> {
                        val dy = params["dy"]?.toIntOrNull() ?: 250
                        mainHandler.post { webView.scrollBy(0, dy) }
                        writeText(s, "200 OK", "ok")
                    }
                    "/volume" -> {
                        val lvl = params["level"]?.toFloatOrNull() ?: 1.0f
                        applyVolumeJs(lvl)
                        writeText(s, "200 OK", "ok")
                    }
                    "/back" -> {
                        mainHandler.post { if (webView.canGoBack()) webView.goBack() }
                        writeText(s, "200 OK", "ok")
                    }
                    "/forward" -> {
                        mainHandler.post { if (webView.canGoForward()) webView.goForward() }
                        writeText(s, "200 OK", "ok")
                    }
                    "/reload" -> {
                        mainHandler.post { webView.reload() }
                        writeText(s, "200 OK", "ok")
                    }
                    "/type" -> {
                        val txt = JSONObject.quote(params["text"] ?: "")
                        val js = "(function(){var el=document.activeElement;if(el&&(el.tagName==='INPUT'||el.tagName==='TEXTAREA')){el.value=$txt;el.dispatchEvent(new Event('input',{bubbles:true}));el.dispatchEvent(new Event('change',{bubbles:true}));if(el.form)el.form.submit();}})();"
                        mainHandler.post { webView.evaluateJavascript(js, null) }
                        writeText(s, "200 OK", "ok")
                    }
                    else -> writeText(s, "200 OK", "MC WebView Bridge v4 Ready")
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        return query.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                 URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        }.toMap()
    }

    private fun writeText(socket: Socket, status: String, body: String) {
        writeBytes(socket, status, "text/plain", body.toByteArray())
    }

    private fun writeBytes(socket: Socket, status: String, contentType: String, body: ByteArray) {
        val out = socket.getOutputStream()
        val header = "HTTP/1.1 $status\r\nContent-Type: $contentType\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray())
        out.write(body)
        out.flush()
    }

    override fun onDestroy() {
        running = false
        mainHandler.removeCallbacksAndMessages(null)
        encodeExecutor.shutdownNow()
        try { serverSocket?.close() } catch (_: Exception) {}
        try { windowManager.removeView(webView) } catch (_: Exception) {}
        drawBitmap?.recycle()
        webView.destroy()
        super.onDestroy()
    }
}

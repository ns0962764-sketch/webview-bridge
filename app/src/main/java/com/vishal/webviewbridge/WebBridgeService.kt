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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

class WebBridgeService : Service() {
    companion object {
        const val PORT = 8765
        const val MAX_SCREENS = 4
        const val CHANNEL_ID = "mc_webview_bridge"
    }

    inner class ScreenInst(val id: String, val webView: WebView, val params: WindowManager.LayoutParams) {
        val latestPng = AtomicReference<ByteArray>(ByteArray(0))
        val encodingBusy = AtomicBoolean(false)
        @Volatile var lastActiveMs = System.currentTimeMillis()
        @Volatile var loopEnabled = true
        @Volatile var fullscreenVideo = true
        @Volatile var viewW = 854
        @Volatile var viewH = 480
        @Volatile var outW = 360
        @Volatile var outH = 202
        var drawBitmap: Bitmap? = null
        var drawCanvas: Canvas? = null
    }

    private lateinit var windowManager: WindowManager
    private val screens = ConcurrentHashMap<String, ScreenInst>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val encodeExecutor = Executors.newFixedThreadPool(2)
    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    @Volatile private var defaultStartUrl = "https://www.google.com"
    private var frameTick = 0

    private fun buildHelperJs(inst: ScreenInst): String {
        val fsFlag = if (inst.fullscreenVideo) "true" else "false"
        val lpFlag = if (inst.loopEnabled) "true" else "false"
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
            var best = null, bestArea = 0;
            vids.forEach(function(v){
              if (window.__mcLoop) {
                v.loop = true;
                if (v.ended) { try { v.currentTime = 0; v.play(); } catch(e){} }
              } else {
                v.loop = false;
              }
              var r = v.getBoundingClientRect();
              var area = r.width * r.height;
              if (area > bestArea && v.readyState >= 2) { bestArea = area; best = v; }
            });
            if (best && window.__mcFs) {
              fsCanvas.style.display = 'block';
              var cw = 360, ch = 202;
              if (window.innerHeight > window.innerWidth) { cw = 202; ch = 360; }
              if (fsCanvas.width !== cw || fsCanvas.height !== ch) { fsCanvas.width = cw; fsCanvas.height = ch; }
              var ctx = fsCanvas.getContext('2d');
              ctx.fillStyle = '#000';
              ctx.fillRect(0, 0, cw, ch);
              var vw = best.videoWidth || cw, vh = best.videoHeight || ch;
              var scale = Math.min(cw / vw, ch / vh);
              var dw = vw * scale, dh = vh * scale;
              try { ctx.drawImage(best, (cw - dw) / 2, (ch - dh) / 2, dw, dh); } catch(e){}
            } else if (best && !window.__mcFs) {
              var r = best.getBoundingClientRect();
              fsCanvas.style.display = 'block';
              fsCanvas.style.left = r.left + 'px';
              fsCanvas.style.top = r.top + 'px';
              fsCanvas.style.width = r.width + 'px';
              fsCanvas.style.height = r.height + 'px';
              var cw = Math.min(360, Math.max(64, Math.round(r.width)));
              var ch = Math.min(360, Math.max(64, Math.round(r.height)));
              if (fsCanvas.width !== cw || fsCanvas.height !== ch) { fsCanvas.width = cw; fsCanvas.height = ch; }
              try { fsCanvas.getContext('2d').drawImage(best, 0, 0, cw, ch); } catch(e){}
            } else {
              fsCanvas.style.display = 'none';
              fsCanvas.style.left = '0'; fsCanvas.style.top = '0';
              fsCanvas.style.width = '100vw'; fsCanvas.style.height = '100vh';
            }
          }, 33);
        })();
        """.trimIndent()
    }

    private fun normalizeVideoUrl(inst: ScreenInst, raw: String): String {
        if (!inst.fullscreenVideo) return raw
        val ytRegex = Regex("""(?:youtu\.be/|youtube\.com/(?:watch\?v=|shorts/|embed/))([A-Za-z0-9_-]{11})""")
        val m = ytRegex.find(raw)
        if (m != null) {
            val id = m.groupValues[1]
            val loopPart = if (inst.loopEnabled) "&loop=1&playlist=$id" else ""
            return "https://www.youtube.com/embed/$id?autoplay=1&playsinline=1&controls=0&rel=0$loopPart"
        }
        return raw
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun getOrCreateScreen(id: String): ScreenInst? {
        val existing = screens[id]
        if (existing != null) {
            existing.lastActiveMs = System.currentTimeMillis()
            return existing
        }
        // Create on main thread synchronously if called from HTTP thread
        val holder = AtomicReference<ScreenInst?>(null)
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                screens[id]?.let { holder.set(it); return@post }
                if (screens.size >= MAX_SCREENS) {
                    val oldest = screens.values.minByOrNull { it.lastActiveMs }
                    if (oldest != null) {
                        screens.remove(oldest.id)
                        try { windowManager.removeView(oldest.webView) } catch (_: Exception) {}
                        oldest.drawBitmap?.recycle()
                        oldest.webView.destroy()
                    }
                }
                val lp = WindowManager.LayoutParams(
                    854, 480,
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
                    x = 0; y = 0; alpha = 0.005f
                }

                lateinit var inst: ScreenInst
                val wv = WebView(this).apply {
                    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    setInitialScale(80)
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
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = false
                        override fun onPageFinished(view: WebView, url: String?) {
                            super.onPageFinished(view, url)
                            view.evaluateJavascript(buildHelperJs(inst), null)
                        }
                    }
                    webChromeClient = WebChromeClient()
                }
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
                inst = ScreenInst(id, wv, lp)
                windowManager.addView(wv, lp)
                wv.onResume()
                wv.resumeTimers()
                wv.loadUrl(defaultStartUrl)
                screens[id] = inst
                holder.set(inst)
            } catch (_: Exception) {
            } finally {
                latch.countDown()
            }
        }
        try { latch.await(3, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) {}
        return holder.get()
    }

    private val captureRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            frameTick++
            val now = System.currentTimeMillis()
            for (inst in screens.values) {
                if (now - inst.lastActiveMs > 15000L) continue
                if (frameTick % 30 == 0) {
                    inst.webView.evaluateJavascript(buildHelperJs(inst), null)
                }
                captureScreenFast(inst)
            }
            mainHandler.postDelayed(this, 33L) // ~30 FPS!
        }
    }

    private fun captureScreenFast(inst: ScreenInst) {
        if (inst.encodingBusy.get()) return
        try {
            val wv = inst.webView
            val w = if (wv.width > 0) wv.width else inst.viewW
            val h = if (wv.height > 0) wv.height else inst.viewH
            val tw = inst.outW
            val th = inst.outH

            var bmp = inst.drawBitmap
            if (bmp == null || bmp.isRecycled || bmp.width != tw || bmp.height != th) {
                bmp?.recycle()
                bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
                inst.drawBitmap = bmp
                inst.drawCanvas = Canvas(bmp)
            }
            val canvas = inst.drawCanvas ?: return
            canvas.save()
            canvas.scale(tw.toFloat() / w.toFloat(), th.toFloat() / h.toFloat())
            wv.draw(canvas)
            canvas.restore()

            val copyForEncode = bmp.copy(Bitmap.Config.ARGB_8888, false)
            if (inst.encodingBusy.compareAndSet(false, true)) {
                encodeExecutor.execute {
                    try {
                        val out = ByteArrayOutputStream(24576)
                        copyForEncode.compress(Bitmap.CompressFormat.PNG, 0, out)
                        inst.latestPng.set(out.toByteArray())
                    } catch (_: Exception) {
                    } finally {
                        copyForEncode.recycle()
                        inst.encodingBusy.set(false)
                    }
                }
            } else {
                copyForEncode.recycle()
            }
        } catch (_: Exception) {
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        running = true
        mainHandler.postDelayed(captureRunnable, 300L)
        startHttpServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val u = intent?.getStringExtra("start_url").orEmpty()
        if (u.isNotBlank()) defaultStartUrl = u
        return START_STICKY
    }

    private fun startAsForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "MC WebView Bridge", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MC WebView Bridge v5 (30 FPS)")
            .setContentText("Multi-Screen Cinema Active on 127.0.0.1:$PORT")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, 101, notif, fgsType)
    }

    private fun resizeScreen(inst: ScreenInst, bw: Float, bh: Float) {
        val ratio = (bw / bh).coerceIn(0.35f, 3.0f)
        if (ratio >= 1.0f) {
            inst.viewW = 854
            inst.viewH = (854f / ratio).roundToInt().coerceIn(300, 854)
            inst.outW = 360
            inst.outH = (360f / ratio).roundToInt().coerceIn(140, 360)
        } else {
            inst.viewH = 854
            inst.viewW = (854f * ratio).roundToInt().coerceIn(300, 854)
            inst.outH = 360
            inst.outW = (360f * ratio).roundToInt().coerceIn(140, 360)
        }
        mainHandler.post {
            try {
                inst.params.width = inst.viewW
                inst.params.height = inst.viewH
                windowManager.updateViewLayout(inst.webView, inst.params)
            } catch (_: Exception) {}
        }
    }

    private fun startHttpServer() {
        Thread {
            try {
                serverSocket = ServerSocket(PORT, 32, InetAddress.getByName("127.0.0.1"))
                while (running) {
                    val client = serverSocket?.accept() ?: break
                    Thread { handleClient(client) }.start()
                }
            } catch (_: Exception) {}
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
                val params = parseQuery(fullPath.substringAfter("?", ""))
                val sid = params["id"].orEmpty().ifBlank { "default" }

                if (path == "/volume") {
                    val v = (params["level"]?.toFloatOrNull() ?: 1.0f).coerceIn(0f, 1f)
                    val muted = if (v <= 0.01f) "true" else "false"
                    val js = "(function(){document.querySelectorAll('video,audio').forEach(function(m){m.muted=$muted;m.volume=$v;});})();"
                    mainHandler.post { screens.values.forEach { it.webView.evaluateJavascript(js, null) } }
                    writeText(s, "200 OK", "ok")
                    return
                }

                val inst = getOrCreateScreen(sid) ?: run {
                    writeText(s, "503 Service Unavailable", "init")
                    return
                }

                when (path) {
                    "/frame" -> {
                        val png = inst.latestPng.get()
                        if (png.isNotEmpty()) writeBytes(s, "200 OK", "image/png", png)
                        else writeText(s, "503 Service Unavailable", "warming")
                    }
                    "/url" -> {
                        params["fs"]?.let { inst.fullscreenVideo = (it == "1") }
                        params["loop"]?.let { inst.loopEnabled = (it == "1") }
                        val finalUrl = normalizeVideoUrl(inst, params["target"] ?: defaultStartUrl)
                        mainHandler.post {
                            inst.webView.onResume()
                            inst.webView.resumeTimers()
                            inst.webView.loadUrl(finalUrl)
                        }
                        writeText(s, "200 OK", "ok")
                    }
                    "/loop" -> {
                        inst.loopEnabled = (params["on"] == "1")
                        mainHandler.post { inst.webView.evaluateJavascript("window.__mcLoop=${inst.loopEnabled};", null) }
                        writeText(s, "200 OK", "ok")
                    }
                    "/fullscreen" -> {
                        inst.fullscreenVideo = (params["on"] == "1")
                        mainHandler.post { inst.webView.evaluateJavascript("window.__mcFs=${inst.fullscreenVideo};", null) }
                        writeText(s, "200 OK", "ok")
                    }
                    "/resize" -> {
                        resizeScreen(inst, params["bw"]?.toFloatOrNull() ?: 3f, params["bh"]?.toFloatOrNull() ?: 2f)
                        writeText(s, "200 OK", "ok")
                    }
                    "/click" -> {
                        val w = if (inst.webView.width > 0) inst.webView.width else inst.viewW
                        val h = if (inst.webView.height > 0) inst.webView.height else inst.viewH
                        val x = (params["x"]?.toFloatOrNull() ?: 0.5f) * w
                        val y = (params["y"]?.toFloatOrNull() ?: 0.5f) * h
                        mainHandler.post {
                            val now = SystemClock.uptimeMillis()
                            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
                            val up = MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_UP, x, y, 0)
                            inst.webView.dispatchTouchEvent(down)
                            inst.webView.dispatchTouchEvent(up)
                            down.recycle(); up.recycle()
                        }
                        writeText(s, "200 OK", "ok")
                    }
                    "/scroll" -> {
                        val dy = params["dy"]?.toIntOrNull() ?: 250
                        mainHandler.post { inst.webView.scrollBy(0, dy) }
                        writeText(s, "200 OK", "ok")
                    }
                    "/back" -> { mainHandler.post { if (inst.webView.canGoBack()) inst.webView.goBack() }; writeText(s, "200 OK", "ok") }
                    "/forward" -> { mainHandler.post { if (inst.webView.canGoForward()) inst.webView.goForward() }; writeText(s, "200 OK", "ok") }
                    "/reload" -> { mainHandler.post { inst.webView.reload() }; writeText(s, "200 OK", "ok") }
                    "/type" -> {
                        val txt = JSONObject.quote(params["text"] ?: "")
                        val js = "(function(){var el=document.activeElement;if(el&&(el.tagName==='INPUT'||el.tagName==='TEXTAREA')){el.value=$txt;el.dispatchEvent(new Event('input',{bubbles:true}));el.dispatchEvent(new Event('change',{bubbles:true}));if(el.form)el.form.submit();}})();"
                        mainHandler.post { inst.webView.evaluateJavascript(js, null) }
                        writeText(s, "200 OK", "ok")
                    }
                    else -> writeText(s, "200 OK", "MC WebView Bridge v5 Ready")
                }
            } catch (_: Exception) {}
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

    private fun writeText(socket: Socket, status: String, body: String) =
        writeBytes(socket, status, "text/plain", body.toByteArray())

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
        for (inst in screens.values) {
            try { windowManager.removeView(inst.webView) } catch (_: Exception) {}
            inst.drawBitmap?.recycle()
            inst.webView.destroy()
        }
        screens.clear()
        super.onDestroy()
    }
}

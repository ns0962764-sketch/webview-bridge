package com.vishal.webviewbridge

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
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
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.app.NotificationCompat
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicReference

class WebBridgeService : Service() {
    companion object {
        const val PORT = 8765
        const val VIEW_W = 640
        const val VIEW_H = 360
        const val CHANNEL_ID = "mc_webview_bridge"
    }

    private lateinit var windowManager: WindowManager
    private lateinit var webView: WebView
    private val mainHandler = Handler(Looper.getMainLooper())
    private val latestPng = AtomicReference<ByteArray>(ByteArray(0))
    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false

    private val captureRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            captureFrame()
            mainHandler.postDelayed(this, 160L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate() {
        super.onCreate()
        startAsForeground()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.userAgentString =
                "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
        }

        // Attach WebView to a 1px transparent overlay window so Android keeps rendering frames in background
        val params = WindowManager.LayoutParams(
            VIEW_W,
            VIEW_H,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = -VIEW_W + 1
            y = -VIEW_H + 1
            alpha = 0.01f
        }
        windowManager.addView(webView, params)

        running = true
        mainHandler.postDelayed(captureRunnable, 500L)
        startHttpServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startUrl = intent?.getStringExtra("start_url").orEmpty().ifBlank { "https://www.google.com" }
        mainHandler.post { webView.loadUrl(startUrl) }
        return START_STICKY
    }

    private fun startAsForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "MC WebView Bridge", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MC WebView Bridge Active")
            .setContentText("Serving Android WebView on 127.0.0.1:$PORT")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        startForeground(101, notif)
    }

    private fun captureFrame() {
        try {
            if (webView.width <= 0 || webView.height <= 0) return
            val bmp = Bitmap.createBitmap(VIEW_W, VIEW_H, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            webView.draw(canvas)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 80, out)
            bmp.recycle()
            latestPng.set(out.toByteArray())
        } catch (_: Exception) {
        }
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
                        val target = params["target"] ?: "https://www.google.com"
                        mainHandler.post { webView.loadUrl(target) }
                        writeText(s, "200 OK", "ok")
                    }
                    "/click" -> {
                        val x = (params["x"]?.toFloatOrNull() ?: 0.5f) * VIEW_W
                        val y = (params["y"]?.toFloatOrNull() ?: 0.5f) * VIEW_H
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
                        val txt = (params["text"] ?: "").replace("\", "\\").replace("'", "\'")
                        val js = "(function(){var el=document.activeElement;if(el&&(el.tagName==='INPUT'||el.tagName==='TEXTAREA')){el.value='" + txt + "';el.dispatchEvent(new Event('input',{bubbles:true}));el.dispatchEvent(new Event('change',{bubbles:true}));if(el.form)el.form.submit();}})();"
                        mainHandler.post { webView.evaluateJavascript(js, null) }
                        writeText(s, "200 OK", "ok")
                    }
                    else -> writeText(s, "200 OK", "MC WebView Bridge Ready")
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
        try { serverSocket?.close() } catch (_: Exception) {}
        try { windowManager.removeView(webView) } catch (_: Exception) {}
        webView.destroy()
        super.onDestroy()
    }
}

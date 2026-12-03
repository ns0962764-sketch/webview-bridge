package com.vishal.webviewbridge

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 48, 40, 40)
        }

        val title = TextView(this).apply {
            text = "Minecraft WebView Bridge (Port 8765)"
            textSize = 20f
        }

        val info = TextView(this).apply {
            text = "1. Overlay permission allow karo\n2. Start Bridge dabao\n3. Zalith Launcher (Fabric 1.21.1) open karke Web Screen block lagao!"
            setPadding(0, 20, 0, 24)
        }

        val urlInput = EditText(this).apply {
            setText("https://www.google.com")
            hint = "Start URL"
        }

        val permBtn = Button(this).apply {
            text = "1. Allow Overlay Permission"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    val i = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(i)
                } else {
                    Toast.makeText(this@MainActivity, "Overlay already granted!", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val startBtn = Button(this).apply {
            text = "2. Start WebView Bridge"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "Pehle Overlay permission allow karo!", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val i = Intent(this@MainActivity, WebBridgeService::class.java).apply {
                    putExtra("start_url", urlInput.text.toString().trim())
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(i)
                } else {
                    startService(i)
                }
                Toast.makeText(this@MainActivity, "Bridge started on 127.0.0.1:8765", Toast.LENGTH_SHORT).show()
            }
        }

        val stopBtn = Button(this).apply {
            text = "Stop Bridge"
            setOnClickListener {
                stopService(Intent(this@MainActivity, WebBridgeService::class.java))
                Toast.makeText(this@MainActivity, "Bridge stopped", Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(title)
        root.addView(info)
        root.addView(urlInput)
        root.addView(permBtn)
        root.addView(startBtn)
        root.addView(stopBtn)
        setContentView(root)
    }
}

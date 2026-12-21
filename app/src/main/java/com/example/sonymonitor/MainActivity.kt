package com.example.sonymonitor

import android.app.Activity
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : Activity() {

    private var transport: SonyTransport? = null
    private var job: Job? = null
    private var imageView: ImageView? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showConnectScreen()
    }

    private fun showConnectScreen() {
        job?.cancel()
        val old = transport
        transport = null
        if (old != null) {
            scope.launch { old.disconnect() }
        }
        imageView = null

        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        ll.addView(TextView(this).apply {
            text = "连接索尼相机"
            textSize = 24f
        })

        val etIp = EditText(this).apply {
            hint = "相机 IP"
            setText("192.168.122.1")
        }
        ll.addView(etIp)

        val etPort = EditText(this).apply {
            hint = "端口（默认 10000）"
            setText("10000")
        }
        ll.addView(etPort)

        val status = TextView(this).apply {
            text = "未连接"
            setPadding(0, 24, 0, 24)
        }
        ll.addView(status)

        ll.addView(Button(this).apply {
            text = "连接"
            setOnClickListener {
                val host = etIp.text.toString().trim()
                val port = etPort.text.toString().trim().toIntOrNull() ?: 10000
                connect(host, port, status)
            }
        })

        setContentView(ll)
    }

    private fun connect(host: String, port: Int, status: TextView) {
        job?.cancel()
        job = scope.launch {
            try {
                status.text = "连接中..."
                val t = SonyTransport()
                transport = t
                withContext(Dispatchers.IO) { t.connect(host, port) }
                showMonitorScreen()
                t.liveViewFrames().collect { frame ->
                    val bmp = withContext(Dispatchers.Default) {
                        BitmapFactory.decodeByteArray(frame, 0, frame.size)
                    }
                    if (bmp != null) imageView?.setImageBitmap(bmp)
                }
            } catch (e: Exception) {
                if (imageView == null) {
                    status.text = "失败: ${e.message}"
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "取流中断: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun showMonitorScreen() {
        val fl = FrameLayout(this)
        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
        }
        fl.addView(iv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        val back = Button(this).apply {
            text = "断开"
            setOnClickListener { showConnectScreen() }
        }
        fl.addView(back, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            setMargins(24, 24, 24, 24)
        })
        imageView = iv
        setContentView(fl)
    }

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        super.onDestroy()
    }
}

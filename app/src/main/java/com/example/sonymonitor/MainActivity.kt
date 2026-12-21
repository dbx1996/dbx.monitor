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
import android.widget.ScrollView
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

        val root = ScrollView(this)
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        root.addView(ll)

        ll.addView(TextView(this).apply {
            text = "连接索尼 A7CR（PC Remote）"
            textSize = 22f
        })

        val etIp = EditText(this).apply {
            hint = "相机 IP"
            setText("192.168.122.1")
        }
        ll.addView(etIp)

        val etPort = EditText(this).apply {
            hint = "端口"
            setText("15740")
        }
        ll.addView(etPort)

        val status = TextView(this).apply {
            text = "未连接"
            textSize = 14f
            setPadding(0, 24, 0, 24)
        }
        ll.addView(status)

        ll.addView(Button(this).apply {
            text = "连接"
            setOnClickListener {
                val host = etIp.text.toString().trim()
                val port = etPort.text.toString().trim().toIntOrNull() ?: 15740
                connect(host, port, status)
            }
        })

        setContentView(root)
    }

    private fun connect(host: String, port: Int, status: TextView) {
        job?.cancel()
        job = scope.launch {
            try {
                status.text = "正在连接..."
                val t = SonyTransport(applicationContext)
                transport = t
                t.onLog = { msg ->
                    runOnUiThread { status.text = "${status.text}\n$msg" }
                }
                withContext(Dispatchers.IO) { t.connect(host, port) }
                showMonitorScreen(status.text.toString())
                t.liveViewFrames().collect { frame ->
                    val bmp = withContext(Dispatchers.Default) {
                        BitmapFactory.decodeByteArray(frame, 0, frame.size)
                    }
                    if (bmp != null) imageView?.setImageBitmap(bmp)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    status.text = "${status.text}\n失败: ${e.message}"
                }
            }
        }
    }

    private fun showMonitorScreen(initialLog: String) {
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
        Toast.makeText(this, "连接成功，等待画面", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        super.onDestroy()
    }
}

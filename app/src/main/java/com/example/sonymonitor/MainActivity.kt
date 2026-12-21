package com.example.sonymonitor

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : Activity() {

    private var transport: SonyTransport? = null
    private var job: Job? = null
    private var imageView: ImageView? = null
    private var logView: TextView? = null
    private var logScroll: ScrollView? = null
    private val logBuilder = StringBuilder()

    private var currentPreview: Bitmap? = null
    private var currentLut: CubeLut? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showConnectScreen()
    }

    private fun dp(v: Int): Int {
        return (v * resources.displayMetrics.density).toInt()
    }

    private fun appendLog(msg: String) {
        runOnUiThread {
            logBuilder.append(msg).append('\n')
            logView?.text = logBuilder.toString()
            logScroll?.post { logScroll?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun showConnectScreen() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        job?.cancel()
        val old = transport
        transport = null
        if (old != null) {
            scope.launch { old.disconnect() }
        }
        imageView = null
        logView = null
        logScroll = null
        currentPreview = null

        val root = ScrollView(this)
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        root.addView(ll)

        ll.addView(TextView(this).apply {
            text = "连接索尼 A7CR（全屏监视器）"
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

        ll.addView(TextView(this).apply {
            text = "提示：手机连相机 Wi-Fi 后关闭 VPN 和移动数据。"
            textSize = 13f
            setPadding(0, 16, 0, 16)
        })

        ll.addView(Button(this).apply {
            text = "连接相机"
            setOnClickListener {
                val host = etIp.text.toString().trim()
                val port = etPort.text.toString().trim().toIntOrNull() ?: 15740
                startDiagnose(host, port)
            }
        })

        setContentView(root)
    }

    private fun startDiagnose(host: String, port: Int) {
        job?.cancel()
        logBuilder.setLength(0)
        currentPreview = null

        showMonitorScreen()
        appendLog("=== 开始连接 $host:$port ===")

        job = scope.launch {
            val t = SonyTransport(applicationContext)
            transport = t
            t.onLog = { msg -> appendLog(msg) }

            val ok = withContext(Dispatchers.IO) { t.connectAndDiagnose(host, port) }
            if (ok) {
                appendLog("开始接收实时取景...")
                t.liveViewFrames().collect { frame ->
                    val bmp = withContext(Dispatchers.Default) {
                        val raw = BitmapFactory.decodeByteArray(frame, 0, frame.size)
                        if (raw == null) null else applyLut(scaleDown(raw, 960), currentLut)
                    }
                    if (bmp != null) {
                        currentPreview = bmp
                        imageView?.setImageBitmap(bmp)
                    }
                }
            } else {
                appendLog("诊断结束：连接未完成，请点“日志”查看，或复制发我。")
            }
        }
    }

    private fun showMonitorScreen() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // 取景框全屏
        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
        }
        root.addView(iv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 半透明日志浮层
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.argb(190, 0, 0, 0))
            visibility = View.VISIBLE
        }
        val tv = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setTextIsSelectable(true)
            setPadding(24, 24, 24, 24)
            text = logBuilder.toString()
        }
        scroll.addView(tv)
        val logParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(260)
        ).apply {
            gravity = Gravity.BOTTOM
            bottomMargin = dp(64)
        }
        root.addView(scroll, logParams)

        // 底部按钮条
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(200, 0, 0, 0))
            setPadding(8, 6, 8, 6)
        }

        bottomBar.addView(Button(this).apply {
            text = "拍照存LUT"
            setOnClickListener { capturePhoto() }
        })

        bottomBar.addView(Button(this).apply {
            text = "加载LUT"
            setOnClickListener { pickLut() }
        })

        bottomBar.addView(Button(this).apply {
            text = "日志"
            setOnClickListener {
                scroll.visibility = if (scroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        })

        bottomBar.addView(Button(this).apply {
            text = "复制日志"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SonyMonitorLog", logBuilder.toString()))
                Toast.makeText(this@MainActivity, "日志已复制", Toast.LENGTH_SHORT).show()
            }
        })

        bottomBar.addView(Button(this).apply {
            text = "返回"
            setOnClickListener { showConnectScreen() }
        })

        val barParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM
        }
        root.addView(bottomBar, barParams)

        imageView = iv
        logView = tv
        logScroll = scroll
        setContentView(root)
    }

    private fun pickLut() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, 1001)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001 && resultCode == RESULT_OK && data?.data != null) {
            val uri: Uri = data.data!!
            try {
                val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                if (text != null) {
                    val lut = parseCubeLut(text)
                    if (lut != null) {
                        currentLut = lut
                        appendLog("LUT 已加载：${uri.lastPathSegment}")
                        currentPreview?.let {
                            imageView?.setImageBitmap(applyLut(it, currentLut))
                        }
                        Toast.makeText(this, "LUT 已加载", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "不是有效的 .cube LUT", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Throwable) {
                Toast.makeText(this, "读取 LUT 失败: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun capturePhoto() {
        val t = transport
        if (t == null) {
            Toast.makeText(this, "未连接相机", Toast.LENGTH_SHORT).show()
            return
        }

        scope.launch {
            Toast.makeText(this@MainActivity, "拍照中，等待相机回传...", Toast.LENGTH_SHORT).show()
            val jpeg = t.captureAndDownload()

            val saved = withContext(Dispatchers.Default) {
                var finalBmp: Bitmap? = null
                if (jpeg != null) {
                    val raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                    if (raw != null) {
                        finalBmp = applyLut(raw, currentLut)
                    }
                }
                if (finalBmp == null) {
                    val fallback = currentPreview
                    if (fallback != null) {
                        appendLog("未取到相机原图，使用当前取景帧保存")
                        finalBmp = applyLut(fallback, currentLut)
                    }
                }
                if (finalBmp != null) {
                    saveBitmapToGallery(finalBmp, "SonyLUT_${System.currentTimeMillis()}.jpg")
                } else {
                    null
                }
            }

            if (saved != null) {
                Toast.makeText(this@MainActivity, "已保存套好 LUT 的照片到相册", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this@MainActivity, "保存失败：没有取到照片", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun saveBitmapToGallery(bmp: Bitmap, name: String): Uri? {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/SonyMonitor")
                }
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
            }
            uri
        } catch (e: Throwable) {
            null
        }
    }

    private fun scaleDown(src: Bitmap, maxWidth: Int): Bitmap {
        if (src.width <= maxWidth) return src
        val h = (src.height * maxWidth / src.width).coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, maxWidth, h, true)
    }

    private fun applyLut(src: Bitmap, lut: CubeLut?): Bitmap {
        if (lut == null) return src
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val size = lut.size
        val data = lut.data

        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF

            val ri = (r * (size - 1) / 255f).toInt().coerceIn(0, size - 1)
            val gi = (g * (size - 1) / 255f).toInt().coerceIn(0, size - 1)
            val bi = (b * (size - 1) / 255f).toInt().coerceIn(0, size - 1)

            val idx = ((ri * size + gi) * size + bi) * 3
            val nr = (data[idx] * 255f).toInt().coerceIn(0, 255)
            val ng = (data[idx + 1] * 255f).toInt().coerceIn(0, 255)
            val nb = (data[idx + 2] * 255f).toInt().coerceIn(0, 255)

            pixels[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun parseCubeLut(text: String): CubeLut? {
        var size = -1
        val values = ArrayList<Float>()
        for (line in text.lineSequence()) {
            val l = line.trim()
            if (l.isEmpty() || l.startsWith("#")) continue
            if (l.startsWith("LUT_3D_SIZE")) {
                size = l.split("\\s+".toRegex()).getOrNull(1)?.toIntOrNull() ?: -1
                continue
            }
            if (l.startsWith("TITLE") || l.startsWith("DOMAIN_")) continue
            val parts = l.split("\\s+".toRegex())
            if (parts.size >= 3) {
                val r = parts[0].toFloatOrNull()
                val g = parts[1].toFloatOrNull()
                val b = parts[2].toFloatOrNull()
                if (r != null && g != null && b != null) {
                    values.add(r)
                    values.add(g)
                    values.add(b)
                }
            }
        }
        if (size <= 1) return null
        if (values.size < size * size * size * 3) return null
        val data = FloatArray(size * size * size * 3)
        for (i in data.indices) data[i] = values[i]
        return CubeLut(size, data)
    }

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    data class CubeLut(val size: Int, val data: FloatArray)
}

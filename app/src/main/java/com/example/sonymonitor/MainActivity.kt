package com.example.sonymonitor

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : Activity() {

    private var transport: SonyTransport? = null
    private var job: Job? = null

    private var previewImage: ImageView? = null
    private var histogramView: HistogramView? = null
    private var lutListContainer: LinearLayout? = null
    private var logScroll: ScrollView? = null
    private var logTextView: TextView? = null

    private val logBuilder = StringBuilder()
    private var rawPreview: Bitmap? = null
    private var displayedPreview: Bitmap? = null
    private var currentLut: CubeLut? = null
    private var currentLutName: String = "原图"
    private val lutCache = HashMap<String, CubeLut>()

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val prefs by lazy { getSharedPreferences("sony_monitor_ui", Context.MODE_PRIVATE) }
    private val lutDir: File by lazy { File(filesDir, "luts").apply { mkdirs() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showConnectScreen()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun appendLog(msg: String) {
        runOnUiThread {
            logBuilder.append(msg).append('\n')
            logTextView?.text = logBuilder.toString()
            logScroll?.post { logScroll?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun makeSmallButton(text: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            textSize = 12f
            setPadding(dp(8), 0, dp(8), 0)
            minimumHeight = 0
            minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(36)
            ).apply { marginEnd = dp(4) }
            setOnClickListener { onClick() }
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
        previewImage = null
        histogramView = null
        lutListContainer = null
        logScroll = null
        logTextView = null
        rawPreview = null
        displayedPreview = null

        val root = ScrollView(this)
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        root.addView(ll)

        ll.addView(TextView(this).apply {
            text = "连接索尼 A7CR 监视器"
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
            text = "提示：手机连相机 Wi-Fi 后关闭 VPN 和移动数据；连上后上方是取景框，下面左 LUT 列表、右直方图。"
            textSize = 13f
            setPadding(0, dp(16), 0, dp(16))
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
        rawPreview = null
        displayedPreview = null

        showMonitorScreen()
        Toast.makeText(this, "正在连接相机...", Toast.LENGTH_SHORT).show()

        job = scope.launch {
            val t = SonyTransport(applicationContext)
            transport = t
            t.onLog = { msg -> appendLog(msg) }

            val ok = withContext(Dispatchers.IO) { t.connectAndDiagnose(host, port) }
            if (!ok) {
                appendLog("诊断结束：连接未完成，请点“日志”查看或复制发我。")
                runOnUiThread {
                    logScroll?.visibility = View.VISIBLE
                }
                return@launch
            }

            appendLog("开始接收实时取景...")
            t.liveViewFrames()
                .buffer(1, BufferOverflow.DROP_OLDEST)
                .collect { frame ->
                    val pair = withContext(Dispatchers.Default) {
                        val raw = decodeScaled(frame, 720)
                        if (raw == null) null else {
                            val disp = applyLut(raw, currentLut)
                            Pair(raw, disp)
                        }
                    }
                    if (pair != null) {
                        rawPreview = pair.first
                        displayedPreview = pair.second
                        previewImage?.setImageBitmap(pair.second)
                        histogramView?.updateBitmap(pair.second)
                    }
                }
        }
    }

    private fun showMonitorScreen() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        // ===== 1. 取景框（占上方大区域） =====
        val previewContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
        }
        previewContainer.addView(iv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 取景框顶部半透明工具条
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        topBar.addView(makeSmallButton("拍照存LUT") { capturePhoto() })
        topBar.addView(makeSmallButton("日志") { toggleLog() })
        topBar.addView(makeSmallButton("复制日志") { copyLog() })
        topBar.addView(makeSmallButton("返回") { showConnectScreen() })
        previewContainer.addView(topBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP
        })

        // 日志浮层（默认收起）
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.argb(190, 0, 0, 0))
            visibility = View.GONE
        }
        val tv = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            setTextIsSelectable(true)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            text = logBuilder.toString()
        }
        scroll.addView(tv)
        previewContainer.addView(scroll, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(180)
        ).apply {
            gravity = Gravity.BOTTOM
            bottomMargin = dp(4)
        })

        // ===== 底部：2 左 LUT 列表 + 3 右直方图 =====
        val bottomPanels = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.rgb(18, 18, 18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(190)
            )
        }

        // 左：LUT 列表
        val lutPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        val lutHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lutHeader.addView(TextView(this).apply {
            text = "LUT 列表"
            textSize = 13f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        lutHeader.addView(makeSmallButton("导入") { pickLut() })
        lutPanel.addView(lutHeader)

        val lutScroll = ScrollView(this)
        val lutList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        lutScroll.addView(lutList)
        lutPanel.addView(lutScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))

        // 右：直方图
        val histPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(6), dp(4))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        histPanel.addView(TextView(this).apply {
            text = "直方图"
            textSize = 13f
            setTextColor(Color.WHITE)
        })
        val hv = HistogramView(this)
        histPanel.addView(hv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))

        bottomPanels.addView(lutPanel)
        bottomPanels.addView(histPanel)

        root.addView(previewContainer)
        root.addView(bottomPanels)

        previewImage = iv
        histogramView = hv
        lutListContainer = lutList
        logScroll = scroll
        logTextView = tv
        setContentView(root)

        refreshLutList()
        val savedName = prefs.getString("selected_lut", "原图") ?: "原图"
        selectLutByName(savedName)
    }

    private fun toggleLog() {
        val s = logScroll ?: return
        if (s.visibility == View.VISIBLE) {
            s.visibility = View.GONE
        } else {
            s.visibility = View.VISIBLE
            logTextView?.text = logBuilder.toString()
            s.post { s.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun copyLog() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("SonyMonitorLog", logBuilder.toString()))
        Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show()
    }

    private fun listLutFiles(): List<File> {
        val files = lutDir.listFiles { f -> f.isFile && f.name.endsWith(".cube", ignoreCase = true) } ?: emptyArray()
        return files.sortedBy { it.name.lowercase() }
    }

    private fun refreshLutList() {
        val container = lutListContainer ?: return
        container.removeAllViews()

        val names = ArrayList<String>()
        names.add("原图")
        for (f in listLutFiles()) {
            names.add(f.nameWithoutExtension)
        }

        for (name in names) {
            val selected = name == currentLutName
            val item = TextView(this).apply {
                text = name
                textSize = 12f
                setPadding(dp(6), dp(6), dp(6), dp(6))
                setTextColor(if (selected) Color.BLACK else Color.WHITE)
                setBackgroundColor(if (selected) Color.rgb(255, 165, 0) else Color.rgb(35, 35, 35))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(3) }
                setOnClickListener { selectLutByName(name) }
            }
            container.addView(item)
        }
    }

    private fun selectLutByName(name: String) {
        currentLutName = name
        prefs.edit().putString("selected_lut", name).apply()
        refreshLutList()

        scope.launch {
            val lut = if (name == "原图") null else withContext(Dispatchers.Default) {
                lutCache[name] ?: run {
                    val f = File(lutDir, "$name.cube")
                    val parsed = if (f.exists()) parseCubeLut(f.readText()) else null
                    if (parsed != null) lutCache[name] = parsed
                    parsed
                }
            }
            if (currentLutName != name) return@launch
            currentLut = lut

            val raw = rawPreview
            if (raw != null) {
                val disp = withContext(Dispatchers.Default) { applyLut(raw, lut) }
                displayedPreview = disp
                previewImage?.setImageBitmap(disp)
                histogramView?.updateBitmap(disp)
            }
            appendLog("已选择 LUT: $name")
        }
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
                if (text == null) {
                    Toast.makeText(this, "读取 LUT 失败：空文件", Toast.LENGTH_LONG).show()
                    return
                }
                val parsed = parseCubeLut(text)
                if (parsed == null) {
                    Toast.makeText(this, "不是有效的 .cube LUT", Toast.LENGTH_LONG).show()
                    return
                }

                var base = (uri.lastPathSegment ?: "lut_${System.currentTimeMillis()}")
                    .substringAfterLast('/')
                    .substringAfterLast(':')
                if (base.endsWith(".cube", ignoreCase = true)) {
                    base = base.substring(0, base.length - 5)
                }
                base = base.replace(Regex("[^a-zA-Z0-9_\\-\\u4e00-\\u9fa5]"), "_")
                if (base.isBlank()) base = "lut_${System.currentTimeMillis()}"

                var candidate = base
                var index = 2
                while (File(lutDir, "$candidate.cube").exists()) {
                    candidate = "${base}_$index"
                    index++
                }

                File(lutDir, "$candidate.cube").writeText(text)
                lutCache[candidate] = parsed
                Toast.makeText(this, "LUT 已保存：$candidate", Toast.LENGTH_SHORT).show()
                selectLutByName(candidate)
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
            appendLog("开始拍照...")
            val jpeg = t.captureAndDownload()

            val saved = withContext(Dispatchers.Default) {
                var finalBmp: Bitmap? = null
                if (jpeg != null) {
                    val raw = decodeScaled(jpeg, 2400)
                    if (raw != null) {
                        finalBmp = applyLut(raw, currentLut)
                    }
                }
                if (finalBmp == null) {
                    val fallback = rawPreview ?: displayedPreview
                    if (fallback != null) {
                        appendLog("未取到相机原图，使用当前取景帧套 LUT 保存")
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
                appendLog("照片已保存到相册 Pictures/SonyMonitor")
                Toast.makeText(this@MainActivity, "已保存套好 LUT 的照片到相册", Toast.LENGTH_LONG).show()
            } else {
                appendLog("保存失败：没有取到照片")
                Toast.makeText(this@MainActivity, "保存失败：没有取到照片", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun decodeScaled(bytes: ByteArray, maxWidth: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while ((bounds.outWidth / sample) > maxWidth * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        if (bmp.width <= maxWidth) return bmp

        val h = (bmp.height * maxWidth / bmp.width).coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bmp, maxWidth, h, true)
        if (scaled !== bmp) bmp.recycle()
        return scaled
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

class HistogramView(context: Context) : View(context) {

    private val rBins = IntArray(256)
    private val gBins = IntArray(256)
    private val bBins = IntArray(256)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(60, 60, 60)
        strokeWidth = 1f
    }

    fun updateBitmap(bmp: Bitmap?) {
        rBins.fill(0)
        gBins.fill(0)
        bBins.fill(0)

        if (bmp != null) {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)

            val step = if (pixels.size > 80000) 3 else 1
            var i = 0
            while (i < pixels.size) {
                val c = pixels[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                rBins[r]++
                gBins[g]++
                bBins[b]++
                i += step
            }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(10, 10, 10))

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        for (i in 1..3) {
            val x = w * i / 4f
            canvas.drawLine(x, 0f, x, h, gridPaint)
        }
        canvas.drawLine(0f, h / 2f, w, h / 2f, gridPaint)

        val maxVal = maxOf(
            rBins.maxOrNull() ?: 0,
            gBins.maxOrNull() ?: 0,
            bBins.maxOrNull() ?: 0,
            1
        ).toFloat()

        drawChannel(canvas, rBins, maxVal, w, h, Color.argb(190, 255, 60, 60))
        drawChannel(canvas, gBins, maxVal, w, h, Color.argb(190, 60, 220, 90))
        drawChannel(canvas, bBins, maxVal, w, h, Color.argb(190, 60, 140, 255))
    }

    private fun drawChannel(canvas: Canvas, bins: IntArray, maxVal: Float, w: Float, h: Float, color: Int) {
        val path = Path()
        path.moveTo(0f, h)
        for (i in 0..255) {
            val x = w * i / 255f
            val v = bins[i] / maxVal
            val y = h - (Math.sqrt(v.toDouble()).toFloat() * h)
            path.lineTo(x, y)
        }
        path.lineTo(w, h)
        path.close()
        fillPaint.color = color
        fillPaint.style = Paint.Style.FILL
        canvas.drawPath(path, fillPaint)
    }
}

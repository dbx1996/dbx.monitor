package com.example.sonymonitor

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.media.ExifInterface
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class MainActivity : Activity() {

    private var transport: SonyTransport? = null
    private var job: Job? = null
private var renderJob: Job? = null

    private var previewImage: ImageView? = null
    private var histogramView: HistogramView? = null
    private var logTextConnect: TextView? = null
    private var logScrollConnect: ScrollView? = null
    private var lutInfoText: TextView? = null
    private var lutListContainer: LinearLayout? = null

    private var importStatusText: TextView? = null
    private var importProgress: ProgressBar? = null
    private var exposureText: TextView? = null

    private val logBuilder = StringBuilder()
    private val logLock = Any()

    @Volatile
    private var rawUnrotated: Bitmap? = null

    @Volatile
    private var currentLut: CubeLut? = null

    @Volatile
    private var currentLutName: String = "原图"

    @Volatile
    private var previewRotation: Int = 90

    @Volatile
    private var isMonitorActive: Boolean = false

    @Volatile
    private var latestExposure: ExposureInfo = ExposureInfo()

    private val lutCache = ConcurrentHashMap<String, CubeLut>()
private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val photoImportMutex = Mutex()

    private val prefs by lazy { getSharedPreferences("sony_monitor_ui", Context.MODE_PRIVATE) }
    private val lutDir: File by lazy { File(filesDir, "luts").apply { mkdirs() } }
    private val logFile: File by lazy { File(filesDir, "dbx_monitor.log") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        loadLogFromFile()
        showConnectScreen()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun isLandscape(): Boolean {
        return resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    private fun loadLogFromFile() {
try {
            if (logFile.exists()) {
                val text = logFile.readText()
                synchronized(logLock) {
                    logBuilder.setLength(0)
                    logBuilder.append(text.takeLast(20000))
                }
            }
        } catch (_: Throwable) {}
    }

    private fun appendLog(msg: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "$time $msg"
        synchronized(logLock) {
            logBuilder.append(line).append('\n')
            if (logBuilder.length > 25000) {
                logBuilder.delete(0, logBuilder.length - 20000)
            }
            try {
                logFile.appendText(line + "\n")
            } catch (_: Throwable) {}
        }
        runOnUiThread {
            logTextConnect?.text = synchronized(logLock) { logBuilder.toString() }
            logScrollConnect?.post { logScrollConnect?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun setImportStatus(text: String, importing: Boolean) {
runOnUiThread {
            importStatusText?.text = text
            importProgress?.visibility = if (importing) View.VISIBLE else View.GONE
        }
    }

    private fun formatExposure(info: ExposureInfo): String {
        val shutter = info.shutter.ifBlank { "--" }
        val aperture = info.aperture.ifBlank { "--" }
        val iso = info.iso.ifBlank { "--" }
        return "$shutter  $aperture\n$iso"
    }

    private fun updateExposureUI(info: ExposureInfo) {
        latestExposure = mergeExposure(latestExposure, info)
        runOnUiThread {
            exposureText?.text = formatExposure(latestExposure)
        }
    }

    private fun mergeExposure(old: ExposureInfo, new: ExposureInfo): ExposureInfo {
        return ExposureInfo(
            shutter = if (new.shutter != "--") new.shutter else old.shutter,
            aperture = if (new.aperture != "--") new.aperture else old.aperture,
            iso = if (new.iso != "--") new.iso else old.iso
        )
    }

    private fun copyLogToClipboard() {
val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = synchronized(logLock) { logBuilder.toString() }
        cm.setPrimaryClip(ClipData.newPlainText("DBXMonitorLog", text))
        Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show()
    }

    private fun listLutFiles(): List<File> {
        val files = lutDir.listFiles { f -> f.isFile && f.name.endsWith(".cube", ignoreCase = true) }
            ?: emptyArray()
        return files.sortedBy { it.name.lowercase() }
    }

    private fun refreshLutInfo() {
        lutInfoText?.text = "已导入 LUT：${listLutFiles().size} 个"
    }

    private fun showConnectScreen() {
        isMonitorActive = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (resources.configuration.orientation != Configuration.ORIENTATION_PORTRAIT) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }

        job?.cancel()
        renderJob?.cancel()
val old = transport
        transport = null
        if (old != null) {
            scope.launch { old.disconnect() }
        }

        previewImage = null
        histogramView = null
        lutListContainer = null
        importStatusText = null
        importProgress = null
        exposureText = null
        rawUnrotated = null

        val root = ScrollView(this)
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(40), dp(24), dp(24))
        }
        root.addView(ll)

        ll.addView(TextView(this).apply {
            text = "DBX监视器"
            textSize = 22f
        })

        val lastIp = prefs.getString("last_ip", "192.168.122.1") ?: "192.168.122.1"
        val lastPort = prefs.getInt("last_port", 15740)

        val etIp = EditText(this).apply {
            hint = "相机 IP"
            setText(lastIp)
        }
        ll.addView(etIp)

        val etPort = EditText(this).apply {
            hint = "端口"
setText(lastPort.toString())
        }
        ll.addView(etPort)

        ll.addView(TextView(this).apply {
            text = "自动导入JPG原图：相机插SD卡；网络→电脑遥控功能→静像保存目的地 设为“存储卡”或“电脑+存储卡”；拍摄格式含JPG/RAW+JPG。进入监看后，右侧会显示快门/光圈/ISO。"
            textSize = 12f
            setPadding(0, dp(10), 0, dp(10))
        })

        ll.addView(Button(this).apply {
            text = "去连相机WiFi"
            setOnClickListener { openWifiPanel() }
        })

        ll.addView(Button(this).apply {
            text = "导入 LUT (.cube)"
            setOnClickListener { pickLut() }
        })

        val lutInfo = TextView(this).apply {
            textSize = 12f
            setPadding(0, dp(4), 0, dp(4))
        }
        lutInfoText = lutInfo
        ll.addView(lutInfo)
        refreshLutInfo()

        ll.addView(Button(this).apply {
            text = "连接相机"
            setOnClickListener {
                val host = etIp.text.toString().trim()
                val port = etPort.text.toString().trim().toIntOrNull() ?: 15740
prefs.edit().putString("last_ip", host).putInt("last_port", port).apply()

                if (Build.VERSION.SDK_INT <= 28 &&
                    checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
                    Toast.makeText(this@MainActivity, "请授权存储权限后再点连接相机", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                startDiagnose(host, port)
            }
        })

        ll.addView(Button(this).apply {
            text = "复制日志"
            setOnClickListener { copyLogToClipboard() }
        })

        ll.addView(TextView(this).apply {
            text = "日志"
            textSize = 13f
            setPadding(0, dp(8), 0, dp(4))
        })

        val logScroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(20, 20, 20))
layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(220)
            )
        }
        val logText = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            setTextIsSelectable(true)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            text = synchronized(logLock) { logBuilder.toString() }
        }
        logScroll.addView(logText)
        ll.addView(logScroll)

        logTextConnect = logText
        logScrollConnect = logScroll
        setContentView(root)
    }

    private fun openWifiPanel() {
        try {
            val intent = if (Build.VERSION.SDK_INT >= 29) {
                Intent(Settings.Panel.ACTION_WIFI)
            } else {
                Intent(Settings.ACTION_WIFI_SETTINGS)
            }
            startActivity(intent)
        } catch (_: Throwable) {
            try { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) } catch (_: Throwable) {}
}
    }

    private fun startDiagnose(host: String, port: Int) {
        job?.cancel()
        renderJob?.cancel()
        rawUnrotated = null
        // 保留上一次有效曝光，连接过程中不要立刻清空显示。

        showMonitorScreen()
        setImportStatus("正在连接...", true)
        Toast.makeText(this, "正在连接相机...", Toast.LENGTH_SHORT).show()

        job = scope.launch {
            val t = SonyTransport(applicationContext)
            transport = t
            t.onLog = { msg -> appendLog(msg) }
            t.onPhotoDownloaded = { jpeg -> importPhotoSilently(jpeg) }
            t.onExposureChanged = { info -> updateExposureUI(info) }
            t.onStorageUnavailable = {
                runOnUiThread {
                    setImportStatus("改由事件导入中...", false)
                }
            }

            val ok = withContext(Dispatchers.IO) { t.connectAndDiagnose(host, port) }
            if (!ok) {
                withContext(Dispatchers.Main) {
                    appendLog("连接失败")
                    Toast.makeText(this@MainActivity, "连接失败", Toast.LENGTH_SHORT).show()
showConnectScreen()
                }
                return@launch
            }

            setImportStatus("等待相机拍照...", false)
            appendLog("开始接收实时取景...")
            t.liveViewFrames()
                .buffer(1, BufferOverflow.DROP_OLDEST)
                .collect { frame ->
                    val raw = withContext(Dispatchers.Default) { decodeScaled(frame, 720) }
                    if (raw != null) {
                        rawUnrotated = raw
                        renderCurrentPreviewInternal(raw)
                    }
                }
        }
    }

    private fun showMonitorScreen() {
        isMonitorActive = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        previewRotation = if (isLandscape()) 0 else 90
        buildMonitorView()
        applySavedLutOnStart()
    }

    private fun makeDarkButton(text: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, dp(4), 0)
            minimumWidth = 0
            minimumHeight = 0
            setBackgroundColor(Color.rgb(65, 65, 65))
            setOnClickListener { onClick() }
        }
    }

    private fun buildMonitorView() {
        val landscape = isLandscape()
        val bottomHeight = if (landscape) 0 else dp(132)

        val root = LinearLayout(this).apply {
            orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        val previewContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = if (landscape) {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
        }

        val iv = ImageView(this).apply {
scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            setOnClickListener {
                if (isLandscape()) {
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                } else {
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                }
            }
        }
        previewContainer.addView(iv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 左侧 LUT 列表
        val lutPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(16, 16, 16))
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = if (landscape) {
                LinearLayout.LayoutParams(dp(96), ViewGroup.LayoutParams.MATCH_PARENT)
            } else {
                LinearLayout.LayoutParams(0, bottomHeight, 1f)
}
        }
        val lutScroll = ScrollView(this)
        val lutList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        lutScroll.addView(lutList)
        lutPanel.addView(lutScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 右侧控制区：进度/状态 + 快门光圈ISO + 返回 + 直方图
        val rightPanelWidth = if (landscape) dp(112) else dp(132)
        val rightPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(16, 16, 16))
            setPadding(dp(4), dp(4), dp(4), dp(4))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        rightPanel.layoutParams = if (landscape) {
            LinearLayout.LayoutParams(rightPanelWidth, ViewGroup.LayoutParams.MATCH_PARENT)
        } else {
            LinearLayout.LayoutParams(rightPanelWidth, bottomHeight)
        }

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
visibility = View.GONE
        }
        rightPanel.addView(progress, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val status = TextView(this).apply {
            text = "空闲"
            textSize = 9f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 2
        }
        rightPanel.addView(status, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(2) })

        // 快门 光圈 ISO 显示
        val expView = TextView(this).apply {
            text = formatExposure(latestExposure)
            textSize = 9f
            setTextColor(Color.rgb(255, 210, 80))
            gravity = Gravity.CENTER
            maxLines = 2
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        rightPanel.addView(expView, LinearLayout.LayoutParams(
ViewGroup.LayoutParams.MATCH_PARENT,
            dp(30)
        ).apply { bottomMargin = dp(2) })

        val btnBack = makeDarkButton("返回") { showConnectScreen() }
        rightPanel.addView(btnBack, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(30)
        ).apply { bottomMargin = dp(3) })

        val hv = HistogramView(this).apply {
            setBackgroundColor(Color.rgb(10, 10, 10))
        }
        val histH = if (landscape) dp(68) else dp(36)
        rightPanel.addView(hv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            histH
        ))

        if (landscape) {
            root.addView(lutPanel)
            root.addView(previewContainer)
            root.addView(rightPanel)
        } else {
            root.addView(previewContainer)
            val bottomRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
ViewGroup.LayoutParams.MATCH_PARENT,
                    bottomHeight
                )
            }
            lutPanel.layoutParams = LinearLayout.LayoutParams(0, bottomHeight, 1f)
            bottomRow.addView(lutPanel)
            bottomRow.addView(rightPanel)
            root.addView(bottomRow)
        }

        previewImage = iv
        histogramView = hv
        lutListContainer = lutList
        importStatusText = status
        importProgress = progress
        exposureText = expView
        logTextConnect = null
        logScrollConnect = null
        lutInfoText = null
        setContentView(root)

        refreshMonitorLutList()
        expView.text = formatExposure(latestExposure)
    }

    private fun refreshMonitorLutList() {
        val container = lutListContainer ?: return
        container.removeAllViews()

        val names = ArrayList<String>()
        names.add("原图")
        for (f in listLutFiles()) names.add(f.nameWithoutExtension)

        for (name in names) {
val selected = name == currentLutName
            val item = TextView(this).apply {
                text = name
                textSize = 11f
                maxLines = 1
                setPadding(dp(4), dp(5), dp(4), dp(5))
                setTextColor(Color.WHITE)
                setBackgroundColor(
                    if (selected) Color.rgb(92, 92, 92) else Color.rgb(45, 45, 45)
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(2) }
                setOnClickListener { selectLutByName(name) }
            }
            container.addView(item)
        }
    }

    private fun applySavedLutOnStart() {
        val saved = prefs.getString("selected_lut", "原图") ?: "原图"
        if (saved == "原图") {
            currentLutName = "原图"
            currentLut = null
            refreshMonitorLutList()
return
        }
        val f = File(lutDir, "$saved.cube")
        if (!f.exists()) {
            currentLutName = "原图"
            currentLut = null
            refreshMonitorLutList()
            return
        }
        currentLutName = saved
        refreshMonitorLutList()
        scope.launch {
            val lut = withContext(Dispatchers.Default) {
                lutCache[saved] ?: parseCubeLut(f.readText()).also {
                    if (it != null) lutCache[saved] = it
                }
            }
            if (currentLutName == saved) {
                currentLut = lut
                rawUnrotated?.let { renderCurrentPreviewInternal(it) }
            }
        }
    }

    private fun selectLutByName(name: String) {
        currentLutName = name
        prefs.edit().putString("selected_lut", name).apply()
        refreshMonitorLutList()

        if (name == "原图") {
            currentLut = null
            rawUnrotated?.let { renderCurrentPreviewInternal(it) }
return
        }

        scope.launch {
            val lut = withContext(Dispatchers.Default) {
                lutCache[name] ?: run {
                    val f = File(lutDir, "$name.cube")
                    val parsed = if (f.exists()) parseCubeLut(f.readText()) else null
                    if (parsed != null) lutCache[name] = parsed
                    parsed
                }
            }
            if (currentLutName == name) {
                currentLut = lut
                rawUnrotated?.let { renderCurrentPreviewInternal(it) }
            }
        }
    }

    @Volatile
    private var pendingRaw: Bitmap? = null

    @Volatile
    private var renderRunning = false

    private fun renderCurrentPreviewInternal(raw: Bitmap) {
        pendingRaw = raw
        if (renderRunning) return
        renderRunning = true
        renderJob = scope.launch(Dispatchers.Default) {
            try {
                while (true) {
                    val r = pendingRaw ?: break
pendingRaw = null
                    val degrees = previewRotation
                    val lut = currentLut
                    val work = preparePreviewBitmap(r, degrees)
                    if (lut != null) {
                        // 预览走最近邻，保证帧率；保存照片才用三线性插值
                        applyLutInPlace(work, lut, 1f, trilinear = false)
                    }
                    withContext(Dispatchers.Main) {
                        previewImage?.setImageBitmap(work)
                        histogramView?.updateBitmap(work)
                    }
                }
            } finally {
                renderRunning = false
                val rest = pendingRaw
                if (rest != null) renderCurrentPreviewInternal(rest)
            }
        }
    }

    private fun preparePreviewBitmap(raw: Bitmap, degrees: Int): Bitmap {
        var work: Bitmap = if (degrees % 360 == 0) {
            raw.copy(Bitmap.Config.ARGB_8888, true) ?: raw
        } else {
            rotateBitmap(raw, degrees)
}
        if (!work.isMutable) {
            val copy = work.copy(Bitmap.Config.ARGB_8888, true)
            if (copy != null) work = copy
        }
        return work
    }

    private fun rotateBitmap(src: Bitmap, degrees: Int): Bitmap {
        if (degrees % 360 == 0) return src
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    private fun importPhotoSilently(jpegBytes: ByteArray) {
        setImportStatus("正在导入 ${jpegBytes.size / 1024}KB...", true)
        appendLog("开始静默导入照片：${jpegBytes.size}B")

        scope.launch(Dispatchers.Default) {
            photoImportMutex.withLock {
                try {
                    val lut = currentLut
                    if (lut == null) {
                        val ok = saveJpegBytesToGallery(jpegBytes)
                        if (ok) {
                            appendLog("已保存相机原始JPG到相册")
                            setImportStatus("导入成功(原图)", false)
} else {
                            appendLog("保存相机原始JPG失败")
                            setImportStatus("导入失败: 保存相册失败", false)
                        }
                        return@withLock
                    }

                    var bmp: Bitmap? = try {
                        decodeWithOrientation(jpegBytes, null)
                    } catch (e: Throwable) {
                        appendLog("原图解码异常: ${e.message}")
                        null
                    }

                    if (bmp == null) {
                        bmp = try {
                            decodeWithOrientation(jpegBytes, 6000)
                        } catch (_: Throwable) {
                            null
                        }
                    }

                    if (bmp != null) {
                        var work = bmp
                        if (!work.isMutable) {
                            val copy = work.copy(Bitmap.Config.ARGB_8888, true)
                            if (copy != null) work = copy
}
                        val t0 = System.currentTimeMillis()
                        appendLog("开始套LUT：${work.width}x${work.height}, 网格=${lut.size}")
                        applyLutInPlace(work, lut, 1f, trilinear = true)
                        appendLog("套LUT完成，耗时 ${System.currentTimeMillis() - t0}ms")
                        val ok = saveBitmapToGallery(work, "DBXLUT_${System.currentTimeMillis()}.jpg")
                        if (ok) {
                            appendLog("套LUT并保存成功：${work.width}x${work.height}")
                            setImportStatus("导入成功+LUT", false)
                        } else {
                            appendLog("套LUT后保存相册失败")
                            setImportStatus("导入失败: 保存相册失败", false)
                        }
                    } else {
                        appendLog("自动导入失败：图片解码失败")
                        setImportStatus("导入失败: 解码失败", false)
                    }
                } catch (e: Throwable) {
                    appendLog("自动导入异常：${e.javaClass.simpleName}: ${e.message}")
setImportStatus("导入失败: ${e.message}", false)
                }
            }
        }
    }

    private fun saveJpegBytesToGallery(bytes: ByteArray): Boolean {
        val name = "DBX_${System.currentTimeMillis()}.jpg"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/DBXMonitor")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
contentResolver.update(uri, done, null, null)
                    true
                } else false
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "DBXMonitor"
                ).apply { mkdirs() }
                val f = File(dir, name)
                f.writeBytes(bytes)
                MediaScannerConnection.scanFile(this, arrayOf(f.absolutePath), arrayOf("image/jpeg"), null)
                true
            }
        } catch (e: Throwable) {
            appendLog("保存原图失败：${e.message}")
            false
        }
    }

    private fun saveBitmapToGallery(bmp: Bitmap, name: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/DBXMonitor")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                    }
                    val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                    contentResolver.update(uri, done, null, null)
                    true
                } else false
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "DBXMonitor"
                ).apply { mkdirs() }
                val f = File(dir, name)
                f.outputStream().use { out ->
bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                MediaScannerConnection.scanFile(this, arrayOf(f.absolutePath), arrayOf("image/jpeg"), null)
                true
            }
        } catch (e: Throwable) {
            appendLog("保存套LUT照片失败：${e.message}")
            false
        }
    }

    private fun decodeScaled(bytes: ByteArray, maxWidth: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while ((bounds.outWidth / sample) > maxWidth) sample *= 2

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
if (bmp.width <= maxWidth) return bmp
        val h = (bmp.height * maxWidth / bmp.width).coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bmp, maxWidth, h, true)
        if (scaled !== bmp) bmp.recycle()
        return scaled
    }

    private fun decodeWithOrientation(bytes: ByteArray, maxWidth: Int?): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        if (maxWidth != null) {
            while ((bounds.outWidth / sample) > maxWidth) sample *= 2
        }

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null

        var orientation = ExifInterface.ORIENTATION_NORMAL
try {
            val exif = ExifInterface(ByteArrayInputStream(bytes))
            orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Throwable) {}

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
}
        }

        if (!matrix.isIdentity) {
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
            if (rotated !== bmp) bmp.recycle()
            bmp = rotated
        }

        if (maxWidth != null && bmp.width > maxWidth) {
            val h = (bmp.height * maxWidth / bmp.width).coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(bmp, maxWidth, h, true)
            if (scaled !== bmp) bmp.recycle()
            bmp = scaled
        }

        return bmp
    }

    private fun applyLutInPlace(
        bmp: Bitmap,
        lut: CubeLut,
        strength: Float = 1f,
        trilinear: Boolean = true,
        aborted: () -> Boolean = { false }
    ) {
        val w = bmp.width
        val h = bmp.height
        val row = IntArray(w)
        val size = lut.size
        val sizeSq = size * size
        val step = size * 3
        val stepSq = sizeSq * 3

        // LUT 数据一次性转成 0..255 整数，循环内全部用整数运算
        val data = lut.data
val lut255 = IntArray(data.size)
        for (i in data.indices) {
            val v = (data[i] * 255f + 0.5f).toInt()
            lut255[i] = if (v < 0) 0 else if (v > 255) 255 else v
        }

        // 输入 0..255 预先查表得到网格索引与插值权重，避免逐像素做除法
        val span = (lut.domainMax - lut.domainMin).let { if (it > 1e-4f) it else 1f }
        val minV = lut.domainMin
        val last = (size - 1).toFloat()
        val idx0 = IntArray(256)
        val idx1 = IntArray(256)
        val wgt = IntArray(256)
        for (v in 0..255) {
            val f = ((v / 255f - minV) / span * last).coerceIn(0f, last)
            var i0 = f.toInt()
            if (i0 > size - 2) i0 = size - 2
            idx0[v] = i0
            idx1[v] = i0 + 1
            wgt[v] = ((f - i0) * 256f).toInt().coerceIn(0, 256)
        }

        val ms = (strength.coerceIn(0f, 1f) * 256f).toInt().coerceIn(0, 256)
        val full = ms == 256
        val data255 = lut255

        // 三线性：沿 R 内插 -> 沿 G -> 沿 B（.cube 标准：R 变化最快）
fun tri(o: Int, tr: Int, tg: Int, tb: Int): Int {
            val c000 = data255[o]
            val c100 = data255[o + 3]
            val c010 = data255[o + step]
            val c110 = data255[o + step + 3]
            val c001 = data255[o + stepSq]
            val c101 = data255[o + stepSq + 3]
            val c011 = data255[o + stepSq + step]
            val c111 = data255[o + stepSq + step + 3]
            val x00 = (c000 * (256 - tr) + c100 * tr + 128) shr 8
            val x10 = (c010 * (256 - tr) + c110 * tr + 128) shr 8
            val x01 = (c001 * (256 - tr) + c101 * tr + 128) shr 8
            val x11 = (c011 * (256 - tr) + c111 * tr + 128) shr 8
            val y0 = (x00 * (256 - tg) + x10 * tg + 128) shr 8
            val y1 = (x01 * (256 - tg) + x11 * tg + 128) shr 8
            return (y0 * (256 - tb) + y1 * tb + 128) shr 8
        }

        for (y in 0 until h) {
            if ((y and 31) == 0 && aborted()) return
            bmp.getPixels(row, 0, w, 0, y, w, 1)
for (x in 0 until w) {
                val c = row[x]
                val rv = (c shr 16) and 0xFF
                val gv = (c shr 8) and 0xFF
                val bv = c and 0xFF

                val r0 = idx0[rv]
                val g0 = idx0[gv]
                val b0 = idx0[bv]
                val base = (b0 * sizeSq + g0 * size + r0) * 3

                val pr: Int
                val pg: Int
                val pb: Int
                if (trilinear) {
                    val tr = wgt[rv]
                    val tg = wgt[gv]
                    val tb = wgt[bv]
                    pr = tri(base, tr, tg, tb)
                    pg = tri(base + 1, tr, tg, tb)
                    pb = tri(base + 2, tr, tg, tb)
                } else {
                    pr = data255[base]
                    pg = data255[base + 1]
                    pb = data255[base + 2]
                }

                val outR: Int
                val outG: Int
                val outB: Int
                if (full) {
outR = pr
                    outG = pg
                    outB = pb
                } else {
                    outR = (rv * (256 - ms) + pr * ms) shr 8
                    outG = (gv * (256 - ms) + pg * ms) shr 8
                    outB = (bv * (256 - ms) + pb * ms) shr 8
                }

                row[x] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
    }

    private fun parseCubeLut(text: String): CubeLut? {
        var size = -1
        var oneDSize = -1
        var domainMin = 0f
        var domainMax = 1f
        var buf = FloatArray(4096)
        var n = 0
        var dataLines = 0

        fun push(v: Float) {
            if (n >= buf.size) buf = buf.copyOf(buf.size * 2)
            buf[n++] = v
        }

        for (rawLine in text.lineSequence()) {
            val l = rawLine.trim()
            if (l.isEmpty() || l.startsWith("#")) continue
            if (l.startsWith("LUT_3D_SIZE")) {
size = l.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: -1
                continue
            }
            if (l.startsWith("LUT_1D_SIZE")) {
                oneDSize = l.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: -1
                continue
            }
            if (l.startsWith("DOMAIN_MIN")) {
                domainMin = l.split(Regex("\\s+")).getOrNull(1)?.toFloatOrNull() ?: 0f
                continue
            }
            if (l.startsWith("DOMAIN_MAX")) {
                domainMax = l.split(Regex("\\s+")).getOrNull(1)?.toFloatOrNull() ?: 1f
                continue
            }
            if (l.startsWith("TITLE") || l.startsWith("LUT_")) continue

            val parts = l.split(Regex("\\s+"))
            if (parts.size < 3) continue
            val r = parts[0].toFloatOrNull() ?: continue
            val g = parts[1].toFloatOrNull() ?: continue
            val b = parts[2].toFloatOrNull() ?: continue
            push(r); push(g); push(b)
dataLines++
        }

        val cellCount = size * size * size
        if (size <= 1 || n < cellCount * 3) {
            appendLog(
                "LUT解析失败: 3D_SIZE=$size, 1D_SIZE=$oneDSize, " +
                    "数据行=$dataLines, 需要=${if (size > 1) cellCount else -1} 行"
            )
            return null
        }
        if (domainMax <= domainMin) {
            domainMin = 0f
            domainMax = 1f
        }
        val data = FloatArray(cellCount * 3)
        System.arraycopy(buf, 0, data, 0, data.size)
        appendLog(
            "LUT解析成功: 网格=${size}³, 域=${domainMin}~${domainMax}, " +
                "实际数据行=$dataLines"
        )
        return CubeLut(size, data, domainMin, domainMax)
    }

    private fun pickLut() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQ_LUT)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == REQ_LUT && resultCode == RESULT_OK && data?.data != null) {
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
                refreshLutInfo()
                refreshMonitorLutList()
                Toast.makeText(this, "LUT 已保存：$candidate", Toast.LENGTH_SHORT).show()
            } catch (e: Throwable) {
                Toast.makeText(this, "读取 LUT 失败: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isMonitorActive) {
            previewRotation = if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) 0 else 90
buildMonitorView()
            rawUnrotated?.let { renderCurrentPreviewInternal(it) }
        }
    }

    override fun onDestroy() {
        job?.cancel()
        renderJob?.cancel()
        transport?.closeNow()
        transport = null
        scope.cancel()
        super.onDestroy()
    }

    data class CubeLut(
    val size: Int,
    val data: FloatArray,
    val domainMin: Float = 0f,
    val domainMax: Float = 1f
)

    companion object {
        private const val REQ_LUT = 1001
        private const val REQ_STORAGE = 2003
    }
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
            val row = IntArray(w)
            val stepY = (h / 120).coerceAtLeast(1)
            val stepX = (w / 160).coerceAtLeast(1)

            var y = 0
            while (y < h) {
                bmp.getPixels(row, 0, w, 0, y, w, 1)
                var x = 0
                while (x < w) {
                    val c = row[x]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    rBins[r]++
                    gBins[g]++
                    bBins[b]++
                    x += stepX
                }
                y += stepY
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
       

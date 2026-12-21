package com.example.sonymonitor

import android.Manifest
import android.app.Activity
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
import java.util.concurrent.ConcurrentHashMap

class MainActivity : Activity() {

    private var transport: SonyTransport? = null
    private var job: Job? = null
    private var renderJob: Job? = null

    private var previewImage: ImageView? = null
    private var histogramView: HistogramView? = null
    private var logTextConnect: TextView? = null
    private var lutInfoText: TextView? = null
    private var lutListContainer: LinearLayout? = null

    private val logBuilder = StringBuilder()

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

    private val lutCache = ConcurrentHashMap<String, CubeLut>()
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val photoImportMutex = Mutex()

    private val prefs by lazy { getSharedPreferences("sony_monitor_ui", Context.MODE_PRIVATE) }
    private val lutDir: File by lazy { File(filesDir, "luts").apply { mkdirs() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        showConnectScreen()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun isLandscape(): Boolean {
        return resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    private fun appendLog(msg: String) {
        runOnUiThread {
            logBuilder.append(msg).append('\n')
            logTextConnect?.text = logBuilder.toString()
        }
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
        rawUnrotated = null

        val root = ScrollView(this)
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(44), dp(28), dp(28))
        }
        root.addView(ll)

        ll.addView(TextView(this).apply {
            text = "索尼 A7CR 监视器"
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
            text = "1. 点下面“去连相机WiFi”，在系统Wi-Fi里连接相机热点并输入相机屏幕密码；\n2. 返回后点“连接相机”；\n3. 自动导入JPG原图需要相机插SD卡，并且相机菜单：网络 → 电脑遥控功能 → 静像保存目的地 设为“存储卡”或“电脑+存储卡”；拍摄格式选 JPEG 或 RAW+JPG。\n4. 进入监看后，点一下取景画面可在横屏/竖屏之间切换，按钮/直方图会跟着屏幕方向转。"
            textSize = 12f
            setPadding(0, dp(12), 0, dp(12))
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
            setPadding(0, dp(6), 0, dp(6))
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

        val status = TextView(this).apply {
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(0, dp(8), 0, 0)
            text = logBuilder.toString()
        }
        logTextConnect = status
        ll.addView(status)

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
        logBuilder.setLength(0)
        rawUnrotated = null

        showMonitorScreen()
        Toast.makeText(this, "正在连接相机...", Toast.LENGTH_SHORT).show()

        job = scope.launch {
            val t = SonyTransport(applicationContext)
            transport = t
            t.onLog = { msg -> appendLog(msg) }
            t.onPhotoDownloaded = { jpeg -> importPhotoSilently(jpeg) }
            t.onStorageUnavailable = {
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        "相机未返回照片列表(0x2013)。请插SD卡，并在相机菜单把“静像保存目的地”设为“存储卡”或“电脑+存储卡”，格式含JPG，然后重开电脑遥控重连。",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }

            val ok = withContext(Dispatchers.IO) { t.connectAndDiagnose(host, port) }
            if (!ok) {
                withContext(Dispatchers.Main) {
                    showConnectScreen()
                    appendLog("连接失败：请确认相机电脑遥控/Wi-Fi，或重启相机再试")
                    Toast.makeText(this@MainActivity, "连接失败", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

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

    private fun buildMonitorView() {
        val landscape = isLandscape()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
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
        root.addView(iv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 左侧 LUT 列表（第一项“原图”）
        val leftWidth = if (landscape) dp(124) else dp(94)
        val leftPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(155, 0, 0, 0))
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        val lutScroll = ScrollView(this)
        val lutList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        lutScroll.addView(lutList)
        leftPanel.addView(lutScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        root.addView(leftPanel, FrameLayout.LayoutParams(
            leftWidth,
            ViewGroup.LayoutParams.MATCH_PARENT
        ).apply {
            gravity = Gravity.START
        })

        // 右侧窄条：返回，后续功能也放这里
        val rightBarWidth = if (landscape) dp(56) else dp(50)
        val rightBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            setPadding(dp(4), dp(10), dp(4), dp(10))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        rightBar.addView(makeRightButton("返回") { showConnectScreen() })

        root.addView(rightBar, FrameLayout.LayoutParams(
            rightBarWidth,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        })

        // 右下角直方图（点一下可隐藏/显示），会随横竖屏一起转正
        val histW = if (landscape) dp(104) else dp(86)
        val histH = if (landscape) dp(64) else dp(54)
        val hv = HistogramView(this).apply {
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            setOnClickListener {
                visibility = if (visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        root.addView(hv, FrameLayout.LayoutParams(histW, histH).apply {
            gravity = Gravity.END or Gravity.BOTTOM
            setMargins(dp(4), dp(4), rightBarWidth + dp(8), dp(8))
        })

        previewImage = iv
        histogramView = hv
        lutListContainer = lutList
        logTextConnect = null
        lutInfoText = null
        setContentView(root)

        refreshMonitorLutList()
    }

    private fun makeRightButton(text: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 0)
            minimumWidth = 0
            minimumHeight = 0
            setBackgroundColor(Color.argb(165, 70, 70, 70))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { bottomMargin = dp(6) }
            setOnClickListener { onClick() }
        }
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
                maxLines = 2
                setPadding(dp(4), dp(6), dp(4), dp(6))
                setTextColor(if (selected) Color.BLACK else Color.WHITE)
                setBackgroundColor(if (selected) Color.rgb(255, 165, 0) else Color.argb(130, 40, 40, 40))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(3) }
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

    private fun renderCurrentPreviewInternal(raw: Bitmap) {
        renderJob?.cancel()
        val degrees = previewRotation
        val lut = currentLut
        renderJob = scope.launch {
            val result = withContext(Dispatchers.Default) {
                val work = preparePreviewBitmap(raw, degrees)
                if (lut != null) applyLutInPlace(work, lut)
                work
            }
            if (!isActive) return@launch
            previewImage?.setImageBitmap(result)
            histogramView?.updateBitmap(result)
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
        scope.launch(Dispatchers.Default) {
            photoImportMutex.withLock {
                try {
                    val lut = currentLut
                    if (lut == null) {
                        saveJpegBytesToGallery(jpegBytes)
                        appendLog("自动导入原图 JPG：${jpegBytes.size / 1024} KB")
                        return@withLock
                    }

                    var bmp: Bitmap? = try {
                        decodeWithOrientation(jpegBytes, null)
                    } catch (_: Throwable) {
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
                        applyLutInPlace(work, lut)
                        saveBitmapToGallery(work, "SonyLUT_${System.currentTimeMillis()}.jpg")
                        appendLog("自动导入并套LUT：${work.width}x${work.height}")
                    } else {
                        appendLog("自动导入失败：图片解码失败")
                    }
                } catch (e: Throwable) {
                    appendLog("自动导入异常：${e.message}")
                }
            }
        }
    }

    private fun saveJpegBytesToGallery(bytes: ByteArray) {
        val name = "Sony_${System.currentTimeMillis()}.jpg"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/SonyMonitor")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                    contentResolver.update(uri, done, null, null)
                }
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "SonyMonitor"
                ).apply { mkdirs() }
                val f = File(dir, name)
                f.writeBytes(bytes)
                MediaScannerConnection.scanFile(this, arrayOf(f.absolutePath), arrayOf("image/jpeg"), null)
            }
        } catch (e: Throwable) {
            appendLog("保存原图失败：${e.message}")
        }
    }

    private fun saveBitmapToGallery(bmp: Bitmap, name: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/SonyMonitor")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                    }
                    val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                    contentResolver.update(uri, done, null, null)
                }
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "SonyMonitor"
                ).apply { mkdirs() }
                val f = File(dir, name)
                f.outputStream().use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                MediaScannerConnection.scanFile(this, arrayOf(f.absolutePath), arrayOf("image/jpeg"), null)
            }
        } catch (e: Throwable) {
            appendLog("保存套LUT照片失败：${e.message}")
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

    private fun applyLutInPlace(bmp: Bitmap, lut: CubeLut) {
        val w = bmp.width
        val h = bmp.height
        val row = IntArray(w)
        val size = lut.size
        val data = lut.data

        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val c = row[x]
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

                row[x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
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

    data class CubeLut(val size: Int, val data: FloatArray)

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

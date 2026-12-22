package com.example.sonymonitor

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Locale
import kotlin.math.roundToInt

private fun readExact(input: InputStream, buf: ByteArray) {
    var off = 0
    while (off < buf.size) {
        val n = input.read(buf, off, buf.size - off)
        if (n < 0) throw EOFException("EOF")
        off += n
    }
}

private fun parseUint32Array(data: ByteArray?): List<Int> {
    if (data == null || data.size < 4) return emptyList()
    val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    if (buf.remaining() >= 4) {
        val count = buf.getInt()
        if (count in 1..5000 && buf.remaining() >= count * 4) {
            val list = ArrayList<Int>(count)
            repeat(count) { list.add(buf.getInt()) }
            return list
        }
    }
    val raw = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val list = ArrayList<Int>()
    while (raw.remaining() >= 4) list.add(raw.getInt())
    return list
}

private fun extractJpeg(data: ByteArray): ByteArray? {
    var start = -1
    for (i in 0 until data.size - 1) {
        if (data[i] == 0xFF.toByte() && data[i + 1] == 0xD8.toByte()) {
            start = i
            break
        }
    }
    if (start < 0) return null

    var end = -1
    for (i in data.size - 2 downTo start + 2) {
        if (data[i] == 0xFF.toByte() && data[i + 1] == 0xD9.toByte()) {
            end = i + 2
            break
        }
    }
    if (end <= start) return null
    return data.copyOfRange(start, end)
}

private fun parseObjectName(data: ByteArray?): String? {
    if (data == null || data.size <= 53) return null
    return try {
        val len = data[52].toInt() and 0xFF
        val byteLen = len * 2
        if (byteLen > 0 && 53 + byteLen <= data.size) {
            String(data, 53, byteLen, Charsets.UTF_16LE)
        } else null
    } catch (_: Throwable) {
        null
    }
}

private fun isJpegObjectInfo(data: ByteArray?): Boolean? {
    if (data == null || data.size < 6) return null
    val format = (data[4].toInt() and 0xFF) or ((data[5].toInt() and 0xFF) shl 8)
    if (format == 0x3801) return true

    val name = parseObjectName(data)?.uppercase()
    if (name != null) {
        if (name.endsWith(".JPG") || name.endsWith(".JPEG")) return true
        if (name.endsWith(".ARW") || name.endsWith(".RAW") ||
            name.endsWith(".DNG") || name.endsWith(".TIFF")
        ) return false
    }

    return when (format) {
        0x3800, 0x3001, 0xB101, 0xB102 -> false
        else -> null
    }
}

private fun parseObjectSize(data: ByteArray?): Int {
    if (data == null || data.size < 12) return -1
    val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    bb.position(8)
    val size = bb.getInt()
    return if (size < 0) -1 else size
}

private fun hexHead(data: ByteArray?, n: Int = 16): String {
    if (data == null || data.isEmpty()) return "-"
    val c = minOf(data.size, n)
    val sb = StringBuilder()
    for (i in 0 until c) {
        sb.append(String.format(Locale.US, "%02X", data[i].toInt() and 0xFF))
        if (i < c - 1) sb.append(' ')
    }
    return sb.toString()
}

private fun hex32(v: Int): String = String.format(Locale.US, "0x%08X", v)

data class ExposureInfo(
    val shutter: String = "--",
    val aperture: String = "--",
    val iso: String = "--"
)

data class PtpResp(
    val code: Int,
    val params: IntArray,
    val data: ByteArray?
)

class SonyTransport(private val context: Context? = null) {

    var onLog: ((String) -> Unit)? = null
    var onPhotoDownloaded: ((ByteArray) -> Unit)? = null
    var onStorageUnavailable: (() -> Unit)? = null
    var onExposureChanged: ((ExposureInfo) -> Unit)? = null

    private var cmdSocket: Socket? = null
    private var evtSocket: Socket? = null
    private var connectionNumber = 0
    private var transactionId = 0
    private val ioMutex = Mutex()
    private val photoLock = Mutex()

    @Volatile
    private var running = false

    @Volatile
    private var pauseLiveView = false

    private var lastHost = ""
    private var lastPort = 15740
    private var pendingFirstFrame: ByteArray? = null

    private var autoScope: CoroutineScope? = null
    private var photoTriggerJob: Job? = null

    @Volatile
    private var lastPhotoTriggerTime = 0L

    @Volatile
    private var lastExposure: ExposureInfo? = null

    private var eventCountLogged = 0

    private val liveViewHandle = 0xFFFFC002.toInt()
    private val virtualPhotoHandle = 0xFFFFC001.toInt()

    private fun log(msg: String) {
        onLog?.invoke(msg)
    }

    private fun closeSockets() {
        try { cmdSocket?.close() } catch (_: Throwable) {}
        try { evtSocket?.close() } catch (_: Throwable) {}
        cmdSocket = null
        evtSocket = null
    }

    fun closeNow() {
        running = false
        pauseLiveView = false
        try { photoTriggerJob?.cancel() } catch (_: Throwable) {}
        photoTriggerJob = null
        try { autoScope?.cancel() } catch (_: Throwable) {}
        autoScope = null
        closeSockets()
    }

    private fun readFrame(input: InputStream): ByteArray {
        val lenBuf = ByteArray(4)
        readExact(input, lenBuf)
        val len = ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).getInt()
        if (len < 8 || len > 40 * 1024 * 1024) throw IOException("非法包长 $len")
        val body = ByteArray(len - 4)
        readExact(input, body)
        return body
    }

    suspend fun connectAndDiagnose(host: String, port: Int): Boolean = withContext(Dispatchers.IO) {
        lastHost = host
        lastPort = port
        running = false
        pauseLiveView = false
        pendingFirstFrame = null
        eventCountLogged = 0
        lastPhotoTriggerTime = 0L
        lastExposure = null
        try { photoTriggerJob?.cancel() } catch (_: Throwable) {}
        photoTriggerJob = null
        try { autoScope?.cancel() } catch (_: Throwable) {}
        autoScope = null
        closeSockets()

        log("=== 开始连接 $host:$port ===")

        if (!openInitSocket()) {
            log("!! 握手失败。请把相机电脑遥控关闭再开，或重启相机。")
            return@withContext false
        }

        openEventChannel()

        // 已能连上的初始化顺序保持原样
        val open = sendCommand(0x1002, intArrayOf(1), 0)
        log("OpenSession code=0x${open.code.toString(16)}")
        if (open.code != 0x2001) {
            log("!! OpenSession 失败")
            return@withContext false
        }

        val info = sendCommand(0x1001, intArrayOf(), 2)
        log("GetDeviceInfo code=0x${info.code.toString(16)}, size=${info.data?.size ?: 0}")

        val s1 = sendCommand(0x9201, intArrayOf(1, 0, 0), 0)
        log("SDIO 阶段1 code=0x${s1.code.toString(16)}")

        val s2 = sendCommand(0x9201, intArrayOf(2, 0, 0), 0)
        log("SDIO 阶段2 code=0x${s2.code.toString(16)}")

        val ext = sendCommand(0x9202, intArrayOf(0xC8), 2)
        log("GetExtDeviceInfo[0xC8] code=0x${ext.code.toString(16)}, size=${ext.data?.size ?: 0}")

        val s3 = sendCommand(0x9201, intArrayOf(3, 0, 0), 0)
        log("SDIO 阶段3 code=0x${s3.code.toString(16)}")

        val prop = sendCommand(0x9209, intArrayOf(), 2)
        log("GetAllDevicePropData code=0x${prop.code.toString(16)}, size=${prop.data?.size ?: 0}")

        log("试取首帧 GetObject(0xFFFFC002)...")
        val testFrame = sendCommand(0x1009, intArrayOf(liveViewHandle), 2)
        val firstJpeg = if (testFrame.code == 0x2001 && testFrame.data != null) {
            extractJpeg(testFrame.data)
        } else null

        if (firstJpeg != null) {
            pendingFirstFrame = firstJpeg
            log("  首帧 code=0x${testFrame.code.toString(16)}, 数据=${testFrame.data!!.size}, JPEG=${firstJpeg.size}")
        } else {
            log("  首帧 code=0x${testFrame.code.toString(16)}, 数据=${testFrame.data?.size ?: 0}")
        }

        // 读取一次初始曝光参数
        parseAndEmitExposure(prop.data, logOnce = true)

        log("PC Remote 模式：等待 0xC234 完成事件后下载 0xFFFFC001")

        running = true
        startBackgroundJobs()
        log("=== 连接完成，开始实时取景 ===")
        return@withContext true
    }

    private suspend fun openInitSocket(): Boolean = withContext(Dispatchers.IO) {
        val nameBytes = "SonyMonitor".toByteArray(Charsets.UTF_16LE)
        for (attempt in 1..8) {
            var s: Socket? = null
            try {
                s = Socket()
                s.soTimeout = 4000
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(lastHost, lastPort), 4000)

                val guid = ByteArray(16)
                SecureRandom().nextBytes(guid)
                val reqLen = 4 + 4 + 16 + nameBytes.size + 2 + 4
                val b = ByteBuffer.allocate(reqLen).order(ByteOrder.LITTLE_ENDIAN)
                b.putInt(reqLen)
                b.putInt(1)
                b.put(guid)
                b.put(nameBytes)
                b.putShort(0)
                b.putInt(0x00010000)
                s.getOutputStream().write(b.array())
                s.getOutputStream().flush()

                val ackBody = readFrame(s.getInputStream())
                val ab = ByteBuffer.wrap(ackBody).order(ByteOrder.LITTLE_ENDIAN)
                val ackType = ab.getInt()
                if (ackType == 2) {
                    connectionNumber = if (ab.remaining() >= 4) ab.getInt() else 0
                    cmdSocket = s
                    log("Init_Ack 成功 conn=$connectionNumber")
                    return@withContext true
                } else {
                    log("Init_Ack 类型=$ackType，等待重试...")
                    try { s.close() } catch (_: Throwable) {}
                    delay(2000)
                }
            } catch (e: Throwable) {
                log("握手异常: ${e.message}")
                try { s?.close() } catch (_: Throwable) {}
                delay(1500)
            }
        }
        false
    }

    private suspend fun openEventChannel(): Boolean = withContext(Dispatchers.IO) {
        var es: Socket? = null
        try {
            es = Socket()
            es.soTimeout = 4000
            es.tcpNoDelay = true
            es.connect(InetSocketAddress(lastHost, lastPort), 4000)

            val eb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            eb.putInt(12)
            eb.putInt(3)
            eb.putInt(connectionNumber)
            es.getOutputStream().write(eb.array())
            es.getOutputStream().flush()

            val body = readFrame(es.getInputStream())
            val t = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt()
            if (t == 4) {
                evtSocket = es
                log("Event_Ack 成功")
                return@withContext true
            }
        } catch (_: Throwable) {}
        try { es?.close() } catch (_: Throwable) {}
        false
    }

    private suspend fun sendCommand(
        opcode: Int,
        params: IntArray,
        dataPhaseInfo: Int,
        timeoutMs: Int = 4000
    ): PtpResp {
        return ioMutex.withLock {
            val s = cmdSocket ?: return@withLock PtpResp(-1, intArrayOf(), null)
            val tid = ++transactionId
            try {
                s.soTimeout = timeoutMs
                val len = 4 + 4 + 4 + 2 + 4 + params.size * 4
                val b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
                b.putInt(len)
                b.putInt(6)
                b.putInt(dataPhaseInfo)
                b.putShort(opcode.toShort())
                b.putInt(tid)
                for (p in params) b.putInt(p)
                s.getOutputStream().write(b.array())
                s.getOutputStream().flush()

                val input = s.getInputStream()
                val dataStream = ByteArrayOutputStream()
                var finalResp: PtpResp? = null

                while (finalResp == null) {
                    val body = readFrame(input)
                    val bb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                    val type = bb.getInt()
                    when (type) {
                        9 -> {
                            if (bb.remaining() >= 12) {
                                bb.getInt()
                                bb.getLong()
                            }
                        }
                        10, 11, 12 -> {
                            val offset = if (body.size >= 8) 8 else body.size
                            if (body.size > offset) {
                                dataStream.write(body, offset, body.size - offset)
                            }
                        }
                        7 -> {
                            if (bb.remaining() < 6) {
                                finalResp = PtpResp(-1, intArrayOf(), null)
                            } else {
                                val code = bb.getShort().toInt() and 0xFFFF
                                if (bb.remaining() >= 4) bb.getInt()
                                val pList = ArrayList<Int>()
                                while (bb.remaining() >= 4) pList.add(bb.getInt())
                                val data = if (dataStream.size() > 0) dataStream.toByteArray() else null
                                finalResp = PtpResp(code, pList.toIntArray(), data)
                            }
                        }
                        else -> {}
                    }
                }
                finalResp ?: PtpResp(-1, intArrayOf(), null)
            } catch (e: Throwable) {
                PtpResp(-1, intArrayOf(), null)
            }
        }
    }

    fun liveViewFrames(): Flow<ByteArray> = flow {
        val first = pendingFirstFrame
        if (first != null) {
            pendingFirstFrame = null
            emit(first)
        }

        var busy = 0
        while (running) {
            if (pauseLiveView) {
                delay(60)
                continue
            }

            val r = sendCommand(0x1009, intArrayOf(liveViewHandle), 2, timeoutMs = 3000)
            if (r.code == 0x2001 && r.data != null) {
                val jpeg = extractJpeg(r.data)
                if (jpeg != null) {
                    busy = 0
                    emit(jpeg)
                    delay(80)
                    continue
                }
            }
            busy++
            if (busy == 1 && r.code != 0x200f) {
                log("取帧状态 code=0x${r.code.toString(16)}")
            }
            delay(180)
        }
    }.flowOn(Dispatchers.IO)

    private fun startBackgroundJobs() {
        try { autoScope?.cancel() } catch (_: Throwable) {}
        val sc = CoroutineScope(Dispatchers.IO + SupervisorJob())
        autoScope = sc
        sc.launch { eventLoop() }
        sc.launch { exposurePollLoop() }
    }

    private suspend fun exposurePollLoop() {
        while (running) {
            try {
                if (!pauseLiveView) {
                    val r = sendCommand(0x9209, intArrayOf(), 2, timeoutMs = 2000)
                    if (r.code == 0x2001 && r.data != null) {
                        parseAndEmitExposure(r.data, logOnce = false)
                    }
                }
            } catch (_: Throwable) {}
            delay(1000)
        }
    }

    private suspend fun parseAndEmitExposure(data: ByteArray?, logOnce: Boolean) {
        val parsed = parseExposure(data)
        val merged = mergeExposure(lastExposure, parsed)
        if (merged.shutter == "--" && merged.aperture == "--" && merged.iso == "--") {
            if (logOnce) log("曝光属性暂未解析到（可能属性码不同）")
            return
        }
        if (merged != lastExposure) {
            lastExposure = merged
            if (logOnce) {
                log("初始曝光: ${merged.shutter} ${merged.aperture} ${merged.iso}")
            }
            withContext(Dispatchers.Main) {
                onExposureChanged?.invoke(merged)
            }
        }
    }

    private fun mergeExposure(old: ExposureInfo?, new: ExposureInfo): ExposureInfo {
        return ExposureInfo(
            shutter = if (new.shutter != "--") new.shutter else old?.shutter ?: "--",
            aperture = if (new.aperture != "--") new.aperture else old?.aperture ?: "--",
            iso = if (new.iso != "--") new.iso else old?.iso ?: "--"
        )
    }

    private fun parseExposure(data: ByteArray?): ExposureInfo {
        var shutter = "--"
        var aperture = "--"
        var iso = "--"
        if (data == null || data.size < 4) return ExposureInfo(shutter, aperture, iso)

        try {
            val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            val count = bb.getInt()
            if (count <= 0 || count > 1000) return ExposureInfo(shutter, aperture, iso)

            var parsed = 0
            var skipped = 0
            while (parsed < count && bb.remaining() >= 4) {
                val code = bb.getShort().toInt() and 0xFFFF
                val size = bb.getShort().toInt() and 0xFFFF
                if (size < 0 || size > bb.remaining()) {
                    skipped++
                    break
                }
                val valBytes = ByteArray(size)
                bb.get(valBytes)
                parsed++

                val typed = readPtpTypedValue(valBytes)
                when (code) {
                    0x5007 -> {
                        val v = typed?.toInt() ?: pickUnsignedInt(valBytes)
                        if (v != null && v in 1..65535) aperture = formatAperture(v)
                    }
                    0x500D -> {
                        val v = typed ?: pickUnsignedLong(valBytes)
                        if (v != null && v > 0) shutter = formatShutter(v)
                    }
                    0x500F -> {
                        val v = typed?.toInt() ?: pickUnsignedInt(valBytes)
                        if (v != null && v in 32..204800) iso = formatIso(v)
                    }
                    0xD20D -> {
                        val v = typed ?: pickUnsignedLong(valBytes)
                        if (v != null && v > 0) shutter = formatSonyShutter(v)
                    }
                    0xD229 -> {
                        val v = typed ?: pickUnsignedLong(valBytes)
                        if (v != null && v > 0) shutter = formatSonyShutter(v)
                    }
                    0xD21E, 0xD226 -> {
                        val v = typed ?: pickUnsignedLong(valBytes)
                        if (v != null) iso = formatSonyIso(v)
                    }
                    0xD20A -> {
                        val v = typed ?: pickUnsignedLong(valBytes)
                        if (shutter == "--" && v != null && v > 0) shutter = formatShutter(v)
                    }
                    0xD21B -> {
                        val v = typed?.toInt() ?: pickUnsignedInt(valBytes)
                        if (iso == "--" && v != null && v in 32..204800) iso = formatIso(v)
                    }
                }
            }
            if (parsed == 0 && skipped == 0) {
                log("曝光属性包无法解析：size=${data.size}, head=${hexHead(data, 32)}")
            }
        } catch (e: Throwable) {
            log("曝光属性解析异常: ${e.javaClass.simpleName}: ${e.message}")
        }

        return ExposureInfo(shutter, aperture, iso)
    }

    private fun readPtpTypedValue(bytes: ByteArray): Long? {
        if (bytes.size < 2) return null
        val type = (bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8)
        val payload = bytes.copyOfRange(2, bytes.size)
        return when (type) {
            0x0001, 0x0002 -> readUnsignedLE(payload, 1)
            0x0003, 0x0004 -> readUnsignedLE(payload, 2)
            0x0005, 0x0006 -> readUnsignedLE(payload, 4)
            0x0007, 0x0008 -> readUnsignedLE(payload, 8)
            else -> null
        }
    }

    private fun readUnsignedLE(bytes: ByteArray, width: Int): Long? {
        if (bytes.size < width) return null
        var value = 0L
        for (i in 0 until width) {
            value = value or ((bytes[i].toLong() and 0xFF) shl (8 * i))
        }
        return value
    }

    private fun pickUnsignedInt(bytes: ByteArray): Int? {
        return pickUnsignedLong(bytes)?.takeIf { it in 0..0xFFFFFFFFL }?.toInt()
    }

    private fun pickUnsignedLong(bytes: ByteArray): Long? {
        if (bytes.isEmpty()) return null
        val candidates = ArrayList<Long>()
        if (bytes.size >= 4) {
            candidates.add(
                (bytes[0].toLong() and 0xFF) or
                    ((bytes[1].toLong() and 0xFF) shl 8) or
                    ((bytes[2].toLong() and 0xFF) shl 16) or
                    ((bytes[3].toLong() and 0xFF) shl 24)
            )
        }
        if (bytes.size >= 2) {
            candidates.add((bytes[0].toLong() and 0xFF) or ((bytes[1].toLong() and 0xFF) shl 8))
        }
        if (bytes.size >= 8) {
            candidates.add(ByteBuffer.wrap(bytes, 0, minOf(8, bytes.size)).order(ByteOrder.LITTLE_ENDIAN).long)
        }
        return candidates.firstOrNull { it >= 0 }
    }

    private fun formatIso(v: Int): String = "ISO $v"

    private fun formatSonyIso(v: Long): String {
        return when {
            v == 0x00FFFFFFL || v == 0x01000000L -> "ISO Auto"
            v in 32..204800 -> "ISO $v"
            else -> "ISO --"
        }
    }

    private fun formatAperture(v: Int): String {
        // 索尼 F-Number 常见为实际值 ×100，例如 350 = f/3.5；兼容少量 ×10 数据。
        val f = if (v in 1..100) v / 10.0 else v / 100.0
        return if (f == f.toInt().toDouble()) {
            "f/${f.toInt()}"
        } else {
            String.format(Locale.US, "f/%.1f", f)
        }
    }

    private fun formatShutter(v: Long): String {
        if (v <= 0) return "--"
        return if (v >= 10000) {
            val s = v / 10000.0
            if (s == s.toInt().toDouble()) "${s.toInt()}\"" else String.format(Locale.US, "%.1f\"", s)
        } else {
            val denom = (10000.0 / v).roundToInt().coerceAtLeast(1)
            "1/$denom"
        }
    }

    private fun formatSonyShutter(v: Long): String {
        if (v <= 0) return "--"

        // 索尼 PTP 快门枚举/线性值：约 655360 = 1 秒。
        // 65566 对应约 1/30 秒；大值如 19660810 对应约 30 秒。
        val seconds = v.toDouble() / 655360.0
        return when {
            seconds >= 1.0 -> {
                if (seconds == seconds.toLong().toDouble()) {
                    "${seconds.toLong()}\""
                } else {
                    String.format(Locale.US, "%.1f\"", seconds)
                }
            }
            seconds >= 0.001 -> {
                val denom = (1.0 / seconds).roundToInt().coerceAtLeast(1)
                "1/$denom"
            }
            else -> String.format(Locale.US, "%.1fms", seconds * 1000.0)
        }
    }

    private suspend fun eventLoop() {
        val es = evtSocket ?: return
        try { es.soTimeout = 0 } catch (_: Throwable) {}
        while (running) {
            try {
                val body = readFrame(es.getInputStream())
                val bb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                val type = bb.getInt()
                if (type == 8 && bb.remaining() >= 6) {
                    val eventCode = bb.getShort().toInt() and 0xFFFF
                    val eventTid = if (bb.remaining() >= 4) bb.getInt() else 0
                    val params = ArrayList<Int>()
                    while (bb.remaining() >= 4) params.add(bb.getInt())

                    if (eventCode != 0xC203 && eventCountLogged < 100) {
                        eventCountLogged++
                        log("事件: code=0x${eventCode.toString(16)} tid=$eventTid params=${params.joinToString(",")}")
                    }

                    when (eventCode) {
                        0xC201 -> {
                            if (params.isNotEmpty()) {
                                val h = params[0]
                                if (h != liveViewHandle) {
                                    log("收到拍照预事件 0xC201 handle=${hex32(h)}，等待完成事件再下载")
                                    schedulePhotoDownload(h, delayMs = 700)
                                }
                            }
                        }
                        0xC234 -> {
                            log("收到拍摄完成事件 0xC234，准备下载 0xFFFFC001")
                            schedulePhotoDownload(virtualPhotoHandle, delayMs = 250)
                        }
                        0xC223, 0xC206 -> {
                            // 曝光相关状态变化时，稍后刷新一次
                            val sc = autoScope
                            if (sc != null && !pauseLiveView) {
                                sc.launch {
                                    delay(150)
                                    val r = sendCommand(0x9209, intArrayOf(), 2, timeoutMs = 2000)
                                    if (r.code == 0x2001 && r.data != null) {
                                        parseAndEmitExposure(r.data, logOnce = false)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                if (!running) break
                delay(200)
            }
        }
    }

    private fun schedulePhotoDownload(handle: Int, delayMs: Long) {
        val now = System.currentTimeMillis()
        if (now - lastPhotoTriggerTime < 500) {
            return
        }
        lastPhotoTriggerTime = now

        try { photoTriggerJob?.cancel() } catch (_: Throwable) {}
        val sc = autoScope ?: return
        photoTriggerJob = sc.launch {
            delay(delayMs)
            downloadVirtualPhotoWithRetry(handle)
        }
    }

    private suspend fun downloadVirtualPhotoWithRetry(handle: Int) {
        photoLock.withLock {
            pauseLiveView = true
            try {
                log("开始下载照片 handle=${hex32(handle)}")

                var successJpeg: ByteArray? = null
                var lastCode = -1

                for (attempt in 1..10) {
                    if (!running) break

                    val info = sendCommand(0x1008, intArrayOf(handle), 2, timeoutMs = 3000)
                    lastCode = info.code
                    val name = parseObjectName(info.data)
                    val isJpeg = if (info.code == 0x2001) isJpegObjectInfo(info.data) else null
                    val size = if (info.code == 0x2001) parseObjectSize(info.data) else -1

                    if (attempt == 1 || info.code == 0x2001) {
                        log("第${attempt}次 GetObjectInfo(0x1008) code=0x${info.code.toString(16)} name=${name ?: "?"} jpeg=$isJpeg size=$size")
                    }

                    if (info.code == 0x2001 && isJpeg == false) {
                        log("对象不是JPG（可能是RAW），按规则跳过")
                        return@withLock
                    }

                    val obj = sendCommand(0x1009, intArrayOf(handle), 2, timeoutMs = 30000)
                    lastCode = obj.code
                    if (obj.code == 0x2001 && obj.data != null) {
                        val j = extractJpeg(obj.data)
                        log("GetObject(0x1009) 成功 raw=${obj.data.size} JPEG=${j?.size ?: 0}")
                        if (j != null && j.size > 10000) {
                            successJpeg = j
                            break
                        }
                    } else {
                        log("第${attempt}次 GetObject(0x1009) code=0x${obj.code.toString(16)} data=${obj.data?.size ?: 0}")
                    }

                    val partial = downloadByPartial(handle, size)
                    if (partial != null) {
                        successJpeg = partial
                        break
                    }

                    delay(350)
                }

                if (successJpeg != null) {
                    log("下载成功 handle=${hex32(handle)} JPEG=${successJpeg.size}B")
                    onPhotoDownloaded?.invoke(successJpeg)
                } else {
                    log("下载失败 handle=${hex32(handle)} 最后错误码=0x${lastCode.toString(16)}")
                }
            } catch (e: Throwable) {
                log("下载异常: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                pauseLiveView = false
            }
        }
    }

    private suspend fun downloadByPartial(handle: Int, knownSize: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        var offset = 0
        val chunk = 2 * 1024 * 1024
        val maxTotal = if (knownSize in 1..120_000_000) knownSize else 80 * 1024 * 1024

        while (out.size() < maxTotal) {
            val toRead = minOf(chunk, maxTotal - out.size())
            val resp = sendCommand(
                0x101B,
                intArrayOf(handle, offset, toRead),
                2,
                timeoutMs = 30000
            )
            if (resp.code != 0x2001 || resp.data == null || resp.data.isEmpty()) {
                if (out.size() == 0) {
                    log("0x101B 失败 offset=$offset code=0x${resp.code.toString(16)}")
                }
                break
            }
            out.write(resp.data)
            offset += resp.data.size
            log("0x101B 已读 ${out.size()}B")
            if (resp.data.size < toRead) break
        }

        val all = out.toByteArray()
        if (all.isEmpty()) return null
        return extractJpeg(all)
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        running = false
        pauseLiveView = false
        try { photoTriggerJob?.cancel() } catch (_: Throwable) {}
        photoTriggerJob = null
        try { autoScope?.cancel() } catch (_: Throwable) {}
        autoScope = null
        try {
            if (cmdSocket != null) sendCommand(0x1003, intArrayOf(), 0, timeoutMs = 1000)
        } catch (_: Throwable) {}
        closeSockets()
    }
}

package com.example.sonymonitor

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Collections

private fun readExact(input: InputStream, buf: ByteArray) {
    var off = 0
    while (off < buf.size) {
        val n = input.read(buf, off, buf.size - off)
        if (n < 0) throw EOFException("EOF")
        off += n
    }
}

private fun parseHandles(data: ByteArray?): List<Int> {
    if (data == null || data.size < 4) return emptyList()
    val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val list = ArrayList<Int>()
    while (buf.remaining() >= 4) list.add(buf.getInt())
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

// true = JPG；false = 明确不是 JPG（如 RAW）；null = 未知，可下载后看文件头再判断
private fun isJpegObjectInfo(data: ByteArray?): Boolean? {
    if (data == null || data.size < 6) return null
    val format = (data[4].toInt() and 0xFF) or ((data[5].toInt() and 0xFF) shl 8)
    if (format == 0x3801) return true

    if (data.size > 53) {
        val len = data[52].toInt() and 0xFF
        val byteLen = len * 2
        if (byteLen > 0 && 53 + byteLen <= data.size) {
            val name = String(data, 53, byteLen, Charsets.UTF_16LE).uppercase()
            if (name.endsWith(".JPG") || name.endsWith(".JPEG")) return true
            if (name.endsWith(".ARW") || name.endsWith(".RAW") ||
                name.endsWith(".DNG") || name.endsWith(".TIFF")
            ) return false
        }
    }

    return when (format) {
        0x3800, 0x3001, 0xB101, 0xB102 -> false
        else -> null
    }
}

data class PtpResp(
    val code: Int,
    val params: IntArray,
    val data: ByteArray?
)

class SonyTransport(private val context: Context? = null) {

    var onLog: ((String) -> Unit)? = null
    var onPhotoDownloaded: ((ByteArray) -> Unit)? = null
    var onStorageUnavailable: (() -> Unit)? = null

    private var cmdSocket: Socket? = null
    private var evtSocket: Socket? = null
    private var connectionNumber = 0
    private var transactionId = 0
    private val ioMutex = Mutex()
    private val photoLock = Mutex()

    @Volatile
    private var running = false

    private var lastHost = ""
    private var lastPort = 15740
    private var pendingFirstFrame: ByteArray? = null

    private var autoScope: CoroutineScope? = null
    private val seenHandles = Collections.synchronizedSet(HashSet<Int>())

    @Volatile
    private var baselineHandle = -1

    @Volatile
    private var storeUnavailableNotified = false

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
        try { autoScope?.cancel() } catch (_: Throwable) {}
        autoScope = null
        closeSockets()
    }

    private fun readFrame(input: InputStream): ByteArray {
        val lenBuf = ByteArray(4)
        readExact(input, lenBuf)
        val len = ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).getInt()
        if (len < 8 || len > 20 * 1024 * 1024) throw IOException("非法包长 $len")
        val body = ByteArray(len - 4)
        readExact(input, body)
        return body
    }

    suspend fun connectAndDiagnose(host: String, port: Int): Boolean = withContext(Dispatchers.IO) {
        lastHost = host
        lastPort = port
        running = false
        pendingFirstFrame = null
        baselineHandle = -1
        storeUnavailableNotified = false
        seenHandles.clear()
        try { autoScope?.cancel() } catch (_: Throwable) {}
        autoScope = null
        closeSockets()

        log("=== 开始连接 $host:$port ===")

        if (!openInitSocket()) {
            log("!! 握手失败。请把相机电脑遥控关闭再开，或重启相机。")
            return@withContext false
        }

        openEventChannel()

        // 以下初始化顺序保持不变，这是已经验证能连上 A7CR 的流程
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
        val testFrame = sendCommand(0x1009, intArrayOf(0xFFFFC002.toInt()), 2)
        val firstJpeg = if (testFrame.code == 0x2001 && testFrame.data != null) {
            extractJpeg(testFrame.data)
        } else null

        if (firstJpeg != null) {
            pendingFirstFrame = firstJpeg
            log("  首帧 code=0x${testFrame.code.toString(16)}, 数据=${testFrame.data!!.size}, JPEG=${firstJpeg.size}")
        } else {
            log("  首帧 code=0x${testFrame.code.toString(16)}, 数据=${testFrame.data?.size ?: 0}")
        }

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
                        else -> {
                            // 忽略其他包，继续读到 Command Response
                        }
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
            val r = sendCommand(0x1009, intArrayOf(0xFFFFC002.toInt()), 2, timeoutMs = 3000)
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
        sc.launch { pollObjectsLoop() }
    }

    // 事件通道：监听 ObjectAdded (0x4002)
    private suspend fun eventLoop() {
        val es = evtSocket ?: return
        try { es.soTimeout = 1500 } catch (_: Throwable) {}
        while (running) {
            try {
                val body = readFrame(es.getInputStream())
                val bb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                val type = bb.getInt()
                if (type == 8 && bb.remaining() >= 10) {
                    if (bb.remaining() >= 4) bb.getInt() // connection number
                    val eventCode = bb.getShort().toInt() and 0xFFFF
                    if (bb.remaining() >= 4) bb.getInt() // transaction id
                    val params = ArrayList<Int>()
                    while (bb.remaining() >= 4) params.add(bb.getInt())
                    if (eventCode == 0x4002 && params.isNotEmpty()) {
                        val h = params[0]
                        if (h > baselineHandle) baselineHandle = h
                        val sc = autoScope
                        if (sc != null) {
                            sc.launch { handleNewObject(h) }
                        }
                    }
                }
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: Throwable) {
                if (!running) break
                delay(300)
            }
        }
    }

    // 兜底轮询对象句柄
    private suspend fun pollObjectsLoop() {
        while (running) {
            val r = sendCommand(0x1007, intArrayOf(0xFFFFFFFF.toInt(), 0, 0), 2, timeoutMs = 3000)
            if (r.code == 0x2013) {
                if (!storeUnavailableNotified) {
                    storeUnavailableNotified = true
                    log("GetObjectHandles=0x2013 (StoreNotAvailable)：相机未暴露存储卡照片列表")
                    withContext(Dispatchers.Main) {
                        onStorageUnavailable?.invoke()
                    }
                }
            } else if (r.code == 0x2001 && r.data != null) {
                val handles = parseHandles(r.data)
                val maxH = handles.maxOrNull() ?: 0
                if (baselineHandle == -1) {
                    baselineHandle = maxH
                    for (h in handles) seenHandles.add(h)
                } else {
                    val newOnes = handles
                        .filter { it > baselineHandle && !seenHandles.contains(it) }
                        .sorted()
                    if (handles.isNotEmpty()) {
                        val m = handles.maxOrNull() ?: baselineHandle
                        if (m > baselineHandle) baselineHandle = m
                    }
                    val sc = autoScope
                    for (h in newOnes) {
                        seenHandles.add(h)
                        if (sc != null) sc.launch { handleNewObject(h) }
                    }
                }
            }
            delay(1200)
        }
    }

    private suspend fun handleNewObject(handle: Int) {
        if (handle <= 0 || handle == 0xFFFFC002.toInt()) return
        if (!seenHandles.add(handle)) return

        photoLock.withLock {
            try {
                val info = sendCommand(0x1008, intArrayOf(handle), 2, timeoutMs = 5000)
                val jpegKnown = if (info.code == 0x2001) isJpegObjectInfo(info.data) else null
                if (jpegKnown == false) {
                    log("跳过非JPG对象 handle=$handle")
                    return@withLock
                }

                var jpegBytes: ByteArray? = null
                for (attempt in 1..3) {
                    val obj = sendCommand(0x1009, intArrayOf(handle), 2, timeoutMs = 30000)
                    if (obj.code == 0x2001 && obj.data != null) {
                        val j = extractJpeg(obj.data)
                        if (j != null && j.size > 20000) {
                            jpegBytes = j
                            break
                        } else {
                            log("跳过非JPG或过小对象 handle=$handle size=${j?.size ?: 0}")
                            return@withLock
                        }
                    }
                    delay(700)
                }

                if (jpegBytes != null) {
                    log("自动导入JPG原图 handle=$handle size=${jpegBytes.size}")
                    onPhotoDownloaded?.invoke(jpegBytes)
                } else {
                    log("下载原图失败 handle=$handle")
                }
            } catch (e: Throwable) {
                log("自动导入异常 handle=$handle: ${e.message}")
            }
        }
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        running = false
        try { autoScope?.cancel() } catch (_: Throwable) {}
        autoScope = null
        try {
            if (cmdSocket != null) sendCommand(0x1003, intArrayOf(), 0, timeoutMs = 1000)
        } catch (_: Throwable) {}
        closeSockets()
    }
}

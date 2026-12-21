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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Locale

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

    @Volatile
    private var pauseLiveView = false

    private var lastHost = ""
    private var lastPort = 15740
    private var pendingFirstFrame: ByteArray? = null

    private var autoScope: CoroutineScope? = null

    @Volatile
    private var lastVirtualTriggerTime = 0L

    private var eventCountLogged = 0

    private val virtualPhotoHandle = 0xFFFFC001.toInt()
    private val liveViewHandle = 0xFFFFC002.toInt()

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
        lastVirtualTriggerTime = 0L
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

        log("PC Remote 模式：不轮询存储列表，改为监听 0xC201 虚拟句柄 0xFFFFC001 自动导入")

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
    }

    // 标准 PTP/IP Event 包 = type(4) + eventCode(2) + transactionId(4) + params(4*n)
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

                    // 过滤高频心跳 0xC203，避免刷日志
                    if (eventCode != 0xC203 && eventCountLogged < 80) {
                        eventCountLogged++
                        log("事件: code=0x${eventCode.toString(16)} tid=$eventTid params=${params.joinToString(",")}")
                    }

                    // 关键：0xC201 是新照片虚拟句柄 0xFFFFC001（-16383）
                    if (eventCode == 0xC201 && params.isNotEmpty()) {
                        val h = params[0]
                        if (h != liveViewHandle) {
                            val now = System.currentTimeMillis()
                            if (now - lastVirtualTriggerTime > 700) {
                                lastVirtualTriggerTime = now
                                log("收到拍照事件 0xC201 handle=0x${h.toUInt().toString(16)}，准备下载")
                                val sc = autoScope
                                if (sc != null) sc.launch { downloadVirtualPhoto(h) }
                            }
                        }
                    } else if (eventCode == 0xC234) {
                        // 后备：如果 0xC201 没触发或漏了，0xC234 也尝试拉一次虚拟句柄
                        val now = System.currentTimeMillis()
                        if (now - lastVirtualTriggerTime > 1500) {
                            lastVirtualTriggerTime = now
                            log("收到完成事件 0xC234，尝试下载虚拟句柄 0xFFFFC001")
                            val sc = autoScope
                            if (sc != null) sc.launch { delay(300); downloadVirtualPhoto(virtualPhotoHandle) }
                        }
                    }
                }
            } catch (e: Throwable) {
                if (!running) break
                delay(200)
            }
        }
    }

    private suspend fun downloadVirtualPhoto(handle: Int) {
        photoLock.withLock {
            pauseLiveView = true
            try {
                log("开始下载照片 handle=0x${handle.toUInt().toString(16)}")

                // 1. 优先 GetObject(0x1009)
                var jpeg: ByteArray? = null
                for (attempt in 1..3) {
                    val obj = sendCommand(0x1009, intArrayOf(handle), 2, timeoutMs = 60000)
                    log("GetObject(0x1009) 第${attempt}次 code=0x${obj.code.toString(16)} size=${obj.data?.size ?: 0}")
                    if (obj.code == 0x2001 && obj.data != null) {
                        jpeg = extractJpeg(obj.data)
                        if (jpeg != null && jpeg.size > 5000) break
                        log("  数据无JPEG头 头=${hexHead(obj.data)}")
                    }
                    delay(400)
                }

                // 2. 如果 GetObject 失败，试 GetPartialObject(0x101B) 分块
                if (jpeg == null) {
                    log("GetObject 未拿到JPG，尝试 0x101B 分块下载")
                    jpeg = downloadByPartial(handle)
                }

                if (jpeg != null) {
                    log("下载成功 handle=0x${handle.toUInt().toString(16)} JPEG=${jpeg.size}B")
                    onPhotoDownloaded?.invoke(jpeg)
                } else {
                    log("下载失败 handle=0x${handle.toUInt().toString(16)}")
                }
            } catch (e: Throwable) {
                log("下载异常: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                pauseLiveView = false
            }
        }
    }

    private suspend fun downloadByPartial(handle: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        var offset = 0
        val chunk = 2 * 1024 * 1024 // 2MB 分块
        var totalRead = 0
        val maxTotal = 80 * 1024 * 1024

        while (totalRead < maxTotal) {
            val resp = sendCommand(
                0x101B,
                intArrayOf(handle, offset, chunk),
                2,
                timeoutMs = 30000
            )
            if (resp.code != 0x2001 || resp.data == null || resp.data.isEmpty()) {
                log("0x101B 分块结束/失败 offset=$offset code=0x${resp.code.toString(16)} size=${resp.data?.size ?: 0}")
                break
            }
            out.write(resp.data)
            offset += resp.data.size
            totalRead += resp.data.size
            log("0x101B 已读 ${totalRead}B")
            if (resp.data.size < chunk) break
        }

        val all = out.toByteArray()
        if (all.isEmpty()) return null
        return extractJpeg(all)
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        running = false
        pauseLiveView = false
        try { autoScope?.cancel() } catch (_: Throwable) {}
        autoScope = null
        try {
            if (cmdSocket != null) sendCommand(0x1003, intArrayOf(), 0, timeoutMs = 1000)
        } catch (_: Throwable) {}
        closeSockets()
    }
}

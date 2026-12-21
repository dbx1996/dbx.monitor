package com.example.sonymonitor

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

private fun readExact(input: InputStream, buf: ByteArray) {
    var off = 0
    while (off < buf.size) {
        val n = input.read(buf, off, buf.size - off)
        if (n < 0) throw EOFException("EOF")
        off += n
    }
}

data class PtpResp(
    val code: Int,
    val params: IntArray,
    val data: ByteArray?
)

class SonyTransport(private val context: Context? = null) {

    var onLog: ((String) -> Unit)? = null

    private var cmdSocket: Socket? = null
    private var evtSocket: Socket? = null
    private var connectionNumber = 0
    private var transactionId = 0
    private val ioMutex = Mutex()

    @Volatile
    private var running = false
    private var lastHost = ""
    private var lastPort = 15740

    private fun log(msg: String) {
        onLog?.invoke(msg)
    }

    private fun closeSockets() {
        try { cmdSocket?.close() } catch (_: Throwable) {}
        try { evtSocket?.close() } catch (_: Throwable) {}
        cmdSocket = null
        evtSocket = null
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
        closeSockets()

        log("=== 开始连接 $host:$port ===")

        // 1. 握手
        if (!openInitSocket()) {
            log("!! 握手失败。请关闭相机电脑遥控再重新打开，或重启相机。")
            return@withContext false
        }

        // 2. 事件通道
        openEventChannel()

        // 3. OpenSession
        val open = sendCommand(0x1002, intArrayOf(1), 0)
        log("OpenSession code=0x${open.code.toString(16)}")
        if (open.code != 0x2001) {
            log("!! OpenSession 失败")
            return@withContext false
        }

        // 4. 获取设备信息
        val info = sendCommand(0x1001, intArrayOf(), 2)
        log("GetDeviceInfo code=0x${info.code.toString(16)}, size=${info.data?.size ?: 0}")

        // 5. SDIO 三阶段认证（必须按顺序）
        log("SDIO 阶段1...")
        val s1 = sendCommand(0x9201, intArrayOf(1, 0, 0), 0)
        log("  code=0x${s1.code.toString(16)}")

        log("SDIO 阶段2...")
        val s2 = sendCommand(0x9201, intArrayOf(2, 0, 0), 0)
        log("  code=0x${s2.code.toString(16)}")

        log("GetExtDeviceInfo (0xC8)...")
        val ext = sendCommand(0x9202, intArrayOf(0xC8), 2)
        log("  code=0x${ext.code.toString(16)}, size=${ext.data?.size ?: 0}")

        log("SDIO 阶段3...")
        val s3 = sendCommand(0x9201, intArrayOf(3, 0, 0), 0)
        log("  code=0x${s3.code.toString(16)}")

        // 6. 读取全部属性（包含实时取景状态 0xD221）
        log("GetAllDevicePropData...")
        val prop = sendCommand(0x9209, intArrayOf(), 2)
        log("  code=0x${prop.code.toString(16)}, size=${prop.data?.size ?: 0}")

        // 7. 等待实时取景就绪（轮询 0xD221）
        log("等待实时取景状态 (0xD221)...")
        var liveReady = false
        for (i in 1..20) {
            val r = sendCommand(0x9204, intArrayOf(0xD221), 2)
            if (r.code == 0x2001 && r.data != null && r.data.isNotEmpty()) {
                val status = r.data[0].toInt() and 0xFF
                log("  0xD221 = $status")
                if (status == 1) {
                    liveReady = true
                    break
                }
            } else {
                log("  读取0xD221 code=0x${r.code.toString(16)}")
            }
            delay(300)
        }

        if (!liveReady) {
            log("实时取景状态未就绪，仍继续尝试获取画面")
        }

        // 8. 尝试获取一帧测试
        log("尝试获取首帧 (GetObject 0xFFFFC002)...")
        val frameTest = sendCommand(0x1009, intArrayOf(0xFFFFC002.toInt()), 2)
        log("  首帧 code=0x${frameTest.code.toString(16)}, size=${frameTest.data?.size ?: 0}")

        running = true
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
                b.putInt(reqLen); b.putInt(1); b.put(guid)
                b.put(nameBytes); b.putShort(0); b.putInt(0x00010000)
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
                    log("Init_Ack 类型=$ackType，重试...")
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
            eb.putInt(12); eb.putInt(3); eb.putInt(connectionNumber)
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
        dataOut: ByteArray? = null
    ): PtpResp = ioMutex.withLock {
        val s = cmdSocket ?: return@withLock PtpResp(-1, intArrayOf(), null)
        val tid = ++transactionId
        try {
            s.soTimeout = 4000
            val len = 4 + 4 + 4 + 2 + 4 + params.size * 4
            val b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(len); b.putInt(6); b.putInt(dataPhaseInfo)
            b.putShort(opcode.toShort()); b.putInt(tid)
            for (p in params) b.putInt(p)
            s.getOutputStream().write(b.array())
            s.getOutputStream().flush()

            // 如果有数据要发送（例如 SetControlDeviceA）
            if (dataOut != null && dataOut.isNotEmpty()) {
                val dataLen = 4 + 4 + 4 + dataOut.size
                val db = ByteBuffer.allocate(dataLen).order(ByteOrder.LITTLE_ENDIAN)
                db.putInt(dataLen); db.putInt(10); db.putInt(tid); db.put(dataOut)
                s.getOutputStream().write(db.array())
                s.getOutputStream().flush()
                // 发送结束包
                val endLen = 4 + 4 + 4
                val eb = ByteBuffer.allocate(endLen).order(ByteOrder.LITTLE_ENDIAN)
                eb.putInt(endLen); eb.putInt(12); eb.putInt(tid)
                s.getOutputStream().write(eb.array())
                s.getOutputStream().flush()
            }

            val input = s.getInputStream()
            var data: ByteArray? = null
            while (true) {
                val body = readFrame(input)
                val bb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                val type = bb.getInt()
                when (type) {
                    9 -> { if (bb.remaining() >= 12) { bb.getInt(); bb.getLong() } }
                    10, 11, 12 -> {
                        val offset = if (body.size >= 8) 8 else body.size
                        if (body.size > offset) {
                            val chunk = body.copyOfRange(offset, body.size)
                            data = if (data == null) chunk else data + chunk
                        }
                    }
                    7 -> {
                        if (bb.remaining() < 6) return@withLock PtpResp(-1, intArrayOf(), data)
                        val code = bb.getShort().toInt() and 0xFFFF
                        if (bb.remaining() >= 4) bb.getInt()
                        val pList = ArrayList<Int>()
                        while (bb.remaining() >= 4) pList.add(bb.getInt())
                        return@withLock PtpResp(code, pList.toIntArray(), data)
                    }
                }
            }
        } catch (e: Throwable) {
            PtpResp(-1, intArrayOf(), null)
        }
    }

    fun liveViewFrames(): Flow<ByteArray> = flow {
        while (running) {
            try {
                // 1. 先确认实时取景状态
                val statusResp = sendCommand(0x9204, intArrayOf(0xD221), 2)
                if (statusResp.code == 0x2001 && statusResp.data != null && statusResp.data.isNotEmpty()) {
                    val status = statusResp.data[0].toInt() and 0xFF
                    if (status == 1) {
                        // 2. 获取帧：GetObject(0x1009) 句柄 0xFFFFC002
                        val frameResp = sendCommand(0x1009, intArrayOf(0xFFFFC002.toInt()), 2)
                        if (frameResp.code == 0x2001 && frameResp.data != null) {
                            val jpeg = extractJpeg(frameResp.data)
                            if (jpeg != null) {
                                emit(jpeg)
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}
            delay(200)
        }
    }.flowOn(Dispatchers.IO)

    suspend fun captureAndDownload(): ByteArray? = withContext(Dispatchers.IO) {
        try {
            // 1. 使用 SetControlDeviceB (0x9207) 模拟快门按下/释放
            log("发送快门按下 (0x9207, 0xD2C2=2)...")
            val press = sendCommand(0x9207, intArrayOf(0xD2C2, 2), 0)
            log("  快门按下 code=0x${press.code.toString(16)}")
            delay(100)

            log("发送快门释放 (0x9207, 0xD2C2=1)...")
            val release = sendCommand(0x9207, intArrayOf(0xD2C2, 1), 0)
            log("  快门释放 code=0x${release.code.toString(16)}")

            // 2. 等待拍摄完成
            delay(2000)

            // 3. 获取最新照片：尝试用 GetObject(0x101B) 或 GetObject(0x1009)
            // 先获取对象句柄（如果可用）
            val handlesResp = sendCommand(0x1007, intArrayOf(0xFFFFFFFF.toInt(), 0, 0), 2)
            log("GetObjectHandles code=0x${handlesResp.code.toString(16)}")

            var jpeg: ByteArray? = null

            if (handlesResp.code == 0x2001 && handlesResp.data != null) {
                val handles = parseHandles(handlesResp.data)
                log("  句柄数量: ${handles.size}")
                if (handles.isNotEmpty()) {
                    val latest = handles.last()
                    // 尝试索尼自定义 GetObject (0x101B)
                    val obj = sendCommand(0x101B, intArrayOf(latest), 2)
                    log("GetObject(0x101B) code=0x${obj.code.toString(16)}, size=${obj.data?.size ?: 0}")
                    if (obj.code == 0x2001 && obj.data != null) {
                        jpeg = extractJpeg(obj.data)
                    }
                }
            }

            // 如果上面没取到，尝试直接从实时取景帧保存（降级方案）
            if (jpeg == null) {
                log("未获取到完整照片，尝试使用当前实时取景帧")
            }

            jpeg
        } catch (e: Throwable) {
            log("拍照异常: ${e.message}")
            null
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
        var end = -1
        for (i in 0 until data.size - 1) {
            if (data[i] == 0xFF.toByte() && data[i + 1] == 0xD8.toByte()) {
                start = i; break
            }
        }
        if (start < 0) return null
        for (i in start + 2 until data.size - 1) {
            if (data[i] == 0xFF.toByte() && data[i + 1] == 0xD9.toByte()) {
                end = i + 2; break
            }
        }
        return if (end < 0) null else data.copyOfRange(start, end)
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        running = false
        try { sendCommand(0x1003, intArrayOf(), 0) } catch (_: Throwable) {}
        closeSockets()
    }
}

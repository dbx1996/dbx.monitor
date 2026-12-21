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
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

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
    private var tid = 0
    private val ioMutex = Mutex()

    @Volatile
    private var running = false

    private fun log(msg: String) {
        onLog?.invoke(msg)
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException("相机断开了连接")
            off += n
        }
    }

    private fun readPacket(input: InputStream): ByteArray {
        val lenBuf = ByteArray(4)
        readFully(input, lenBuf)
        val len = ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).getInt()
        if (len < 8) throw IOException("非法包长 $len")
        val body = ByteArray(len - 4)
        readFully(input, body)
        return body
    }

    suspend fun connect(host: String, port: Int) = withContext(Dispatchers.IO) {
        log("TCP 连接 $host:$port ...")
        val cs = Socket()
        cs.soTimeout = 8000
        cs.tcpNoDelay = true
        cs.connect(InetSocketAddress(host, port), 5000)
        cmdSocket = cs

        log("发送标准 PTP/IP Init_Command...")
        val guid = ByteArray(16)
        SecureRandom().nextBytes(guid)
        val nameBytes = "SonyMonitor".toByteArray(Charsets.UTF_16LE)

        // 标准格式：len(4) + type(4) + guid(16) + nameUtf16 + 0x0000 + version(4)
        // 注意：没有 1 字节长度前缀
        val reqLen = 4 + 4 + 16 + nameBytes.size + 2 + 4
        val b = ByteBuffer.allocate(reqLen).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(reqLen)
        b.putInt(1)
        b.put(guid)
        b.put(nameBytes)
        b.putShort(0)
        b.putInt(0x00010000)

        cs.getOutputStream().write(b.array())
        cs.getOutputStream().flush()

        val ackRaw = readPacket(cs.getInputStream())
        val ack = ByteBuffer.wrap(ackRaw).order(ByteOrder.LITTLE_ENDIAN)
        val ackType = ack.getInt()
        if (ackType != 2) throw IOException("Init_Ack 类型错误: $ackType")
        connectionNumber = ack.getInt()
        log("Init_Ack 成功 conn=$connectionNumber")

        log("建立事件通道...")
        val es = Socket()
        es.soTimeout = 8000
        es.tcpNoDelay = true
        es.connect(InetSocketAddress(host, port), 5000)

        val eb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        eb.putInt(12)
        eb.putInt(3)
        eb.putInt(connectionNumber)
        es.getOutputStream().write(eb.array())
        es.getOutputStream().flush()

        val evtAckRaw = readPacket(es.getInputStream())
        val evtAck = ByteBuffer.wrap(evtAckRaw).order(ByteOrder.LITTLE_ENDIAN).getInt()
        if (evtAck != 4) throw IOException("Event_Ack 类型错误: $evtAck")
        evtSocket = es
        log("事件通道已建立")

        val open = sendCommand(0x1002, intArrayOf(1), 0)
        log("OpenSession code=0x${open.code.toString(16)}")
        if (open.code != 0x2001) throw IOException("OpenSession 失败: 0x${open.code.toString(16)}")

        val info = sendCommand(0x1001, IntArray(0), 2)
        log("GetDeviceInfo code=0x${info.code.toString(16)}, data=${info.data?.size ?: 0}")

        val sdio1 = sendCommand(0x9201, intArrayOf(1), 0)
        log("SDIO_Connect code=0x${sdio1.code.toString(16)}")

        val ext = sendCommand(0x9202, IntArray(0), 2)
        log("GetExtDeviceInfo code=0x${ext.code.toString(16)}, data=${ext.data?.size ?: 0}")

        val lvStart = sendCommand(0x9205, intArrayOf(0x00000008, 0), 0)
        log("StartLiveView(0x9205) code=0x${lvStart.code.toString(16)}")

        running = true
        log("进入取流阶段")
    }

    private suspend fun sendCommand(
        opcode: Int,
        params: IntArray,
        dataPhaseInfo: Int
    ): PtpResp = ioMutex.withLock {
        val s = cmdSocket ?: throw IOException("未连接")
        val t = ++tid

        val len = 4 + 4 + 4 + 2 + 4 + params.size * 4
        val b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(len)
        b.putInt(6)
        b.putInt(dataPhaseInfo)
        b.putShort(opcode.toShort())
        b.putInt(t)
        for (p in params) b.putInt(p)

        s.getOutputStream().write(b.array())
        s.getOutputStream().flush()

        val input = s.getInputStream()
        var pkt = readPacket(input)
        var rb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
        var type = rb.getInt()

        var data: ByteArray? = null

        // 关键修正：Data-In 时，相机先发 Type 9 (Start Data)，再发 A/B，最后才发 Type 7
        if (type == 9) {
            rb.getInt() // transactionId
            rb.getLong() // totalLength
            val out = ByteArrayOutputStream()
            while (true) {
                val dpkt = readPacket(input)
                val db = ByteBuffer.wrap(dpkt).order(ByteOrder.LITTLE_ENDIAN)
                val dtype = db.getInt()
                db.getInt() // transactionId
                if (dtype == 0x0A) {
                    out.write(dpkt, 8, dpkt.size - 8)
                } else if (dtype == 0x0B) {
                    out.write(dpkt, 8, dpkt.size - 8)
                    break
                } else {
                    throw IOException("数据阶段未知包类型: $dtype")
                }
            }
            data = out.toByteArray()

            // 数据收完后再读最终 Command Response (Type 7)
            pkt = readPacket(input)
            rb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
            type = rb.getInt()
        }

        if (type != 7) {
            throw IOException("期望 Command Response(7)，得到 $type")
        }

        val respDpi = rb.getInt()
        rb.getShort() // opcode
        rb.getInt()   // transactionId
        val code = rb.getShort().toInt() and 0xFFFF

        val list = ArrayList<Int>()
        while (rb.remaining() >= 4) {
            list.add(rb.getInt())
        }

        // 如果响应里声明还有数据但上面没读到，补读（兜底）
        if (respDpi == 2 && data == null) {
            val first = readPacket(input)
            val fb = ByteBuffer.wrap(first).order(ByteOrder.LITTLE_ENDIAN)
            if (fb.getInt() == 9) {
                fb.getInt()
                fb.getLong()
                val out = ByteArrayOutputStream()
                while (true) {
                    val dpkt = readPacket(input)
                    val db = ByteBuffer.wrap(dpkt).order(ByteOrder.LITTLE_ENDIAN)
                    val dtype = db.getInt()
                    db.getInt()
                    if (dtype == 0x0A) {
                        out.write(dpkt, 8, dpkt.size - 8)
                    } else if (dtype == 0x0B) {
                        out.write(dpkt, 8, dpkt.size - 8)
                        break
                    }
                }
                data = out.toByteArray()
            }
        }

        PtpResp(code, list.toIntArray(), data)
    }

    fun liveViewFrames(): Flow<ByteArray> = flow {
        var loggedOnce = false
        while (running) {
            try {
                // 0x9207: 获取实时取景帧（Data-In）
                val r = sendCommand(0x9207, IntArray(0), 2)
                if (!loggedOnce) {
                    log("LiveView 0x9207 code=0x${r.code.toString(16)}, data=${r.data?.size ?: 0}")
                    loggedOnce = true
                }
                if (r.code == 0x2001 && r.data != null) {
                    val jpeg = extractJpeg(r.data)
                    if (jpeg != null) emit(jpeg)
                } else {
                    delay(100)
                }
            } catch (e: Exception) {
                log("取流异常: ${e.message}")
                delay(300)
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun extractJpeg(data: ByteArray): ByteArray? {
        var start = -1
        var end = -1
        for (i in 0 until data.size - 1) {
            if (data[i] == 0xFF.toByte() && data[i + 1] == 0xD8.toByte()) {
                start = i
                break
            }
        }
        if (start < 0) return null
        for (i in start + 2 until data.size - 1) {
            if (data[i] == 0xFF.toByte() && data[i + 1] == 0xD9.toByte()) {
                end = i + 2
                break
            }
        }
        return if (end < 0) null else data.copyOfRange(start, end)
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        running = false
        try { cmdSocket?.close() } catch (_: Exception) {}
        try { evtSocket?.close() } catch (_: Exception) {}
        cmdSocket = null
        evtSocket = null
    }
}

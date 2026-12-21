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
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

data class PtpResp(
    val code: Int,
    val params: IntArray,
    val data: ByteArray?
)

data class HandshakeVariant(
    val id: Int,
    val name: String,
    val utf16: Boolean,
    val lengthIncludeNull: Boolean,
    val extraNullBytes: Int,
    val version: Int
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
        try {
            readFully(input, lenBuf)
        } catch (e: SocketTimeoutException) {
            throw IOException("等待相机回复超时")
        }
        val len = ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).getInt()
        if (len < 8) throw IOException("非法包长 $len")
        val body = ByteArray(len - 4)
        try {
            readFully(input, body)
        } catch (e: SocketTimeoutException) {
            throw IOException("读取相机数据超时")
        }
        return body
    }

    private val variants = listOf(
        HandshakeVariant(1, "UTF16-含结束符-null2-v1.0", true, true, 2, 0x00010000),
        HandshakeVariant(2, "UTF16-含结束符-null2-v1.1", true, true, 2, 0x00010001),
        HandshakeVariant(3, "UTF16-不含结束符-null2-v1.0", true, false, 2, 0x00010000),
        HandshakeVariant(4, "UTF16-不含结束符-null2-v1.1", true, false, 2, 0x00010001),
        HandshakeVariant(5, "UTF16-含结束符-null0-v1.0", true, true, 0, 0x00010000),
        HandshakeVariant(6, "UTF16-含结束符-null0-v1.1", true, true, 0, 0x00010001),
        HandshakeVariant(7, "UTF16-不含结束符-null0-v1.0", true, false, 0, 0x00010000),
        HandshakeVariant(8, "UTF16-不含结束符-null0-v1.1", true, false, 0, 0x00010001),
        HandshakeVariant(9, "ASCII-含结束符-null1-v1.0", false, true, 1, 0x00010000),
        HandshakeVariant(10, "ASCII-含结束符-null1-v1.1", false, true, 1, 0x00010001),
        HandshakeVariant(11, "ASCII-不含结束符-null1-v1.0", false, false, 1, 0x00010000),
        HandshakeVariant(12, "ASCII-不含结束符-null1-v1.1", false, false, 1, 0x00010001),
        HandshakeVariant(13, "ASCII-含结束符-null0-v1.0", false, true, 0, 0x00010000),
        HandshakeVariant(14, "ASCII-含结束符-null0-v1.1", false, true, 0, 0x00010001),
        HandshakeVariant(15, "ASCII-不含结束符-null0-v1.0", false, false, 0, 0x00010000),
        HandshakeVariant(16, "ASCII-不含结束符-null0-v1.1", false, false, 0, 0x00010001)
    )

    private fun buildInitCommand(guid: ByteArray, name: String, v: HandshakeVariant): ByteArray {
        val encoded = if (v.utf16) name.toByteArray(Charsets.UTF_16LE) else name.toByteArray(Charsets.US_ASCII)
        val charCount = if (v.utf16) name.length else encoded.size
        val lengthByte = if (v.lengthIncludeNull) charCount + 1 else charCount
        val totalLen = 4 + 4 + 16 + 1 + encoded.size + v.extraNullBytes + 4
        val b = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(totalLen)
        b.putInt(1)
        b.put(guid)
        b.put(lengthByte.toByte())
        b.put(encoded)
        repeat(v.extraNullBytes) { b.put(0.toByte()) }
        b.putInt(v.version)
        return b.array()
    }

    private fun tryHandshake(host: String, port: Int, v: HandshakeVariant): Socket? {
        var raw: Socket? = null
        return try {
            val s = Socket()
            raw = s
            s.soTimeout = 3500
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 3500)

            val guid = ByteArray(16)
            SecureRandom().nextBytes(guid)
            val req = buildInitCommand(guid, "SonyMonitor", v)
            s.getOutputStream().write(req)
            s.getOutputStream().flush()

            val ackRaw = readPacket(s.getInputStream())
            val ack = ByteBuffer.wrap(ackRaw).order(ByteOrder.LITTLE_ENDIAN)
               val ackType = ack.getInt()
            if (ackType != 2) {
                log("  #${v.id} 返回类型错误: $ackType")
                try { s.close() } catch (_: Exception) {}
                null
            } else {
                connectionNumber = ack.getInt()
                log("  #${v.id} 成功! conn=$connectionNumber")
                s
            }
        } catch (e: Exception) {
            log("  #${v.id} 失败: ${e.message}")
            try { raw?.close() } catch (_: Exception) {}
            null
        }
    }

    suspend fun connect(host: String, port: Int) = withContext(Dispatchers.IO) {
        val prefs = context?.getSharedPreferences("sony_monitor", Context.MODE_PRIVATE)
        val savedId = prefs?.getInt("preferred_handshake_id", -1) ?: -1
        if (savedId != -1) log("上次成功握手: #$savedId，优先尝试")

        val ordered = variants.sortedBy { if (it.id == savedId) 0 else 1 }
        var okSocket: Socket? = null
        var okVariant: HandshakeVariant? = null

        for (v in ordered) {
            log("尝试握手 #${v.id} ${v.name}")
            val s = tryHandshake(host, port, v)
            if (s != null) {
                okSocket = s
                okVariant = v
                break
            }
            delay(800)
        }

        if (okSocket == null || okVariant == null) {
            throw IOException("所有握手均被相机断开，请重启相机重新进入 PC Remote 再试")
        }

        cmdSocket = okSocket
        prefs?.edit()?.putInt("preferred_handshake_id", okVariant.id)?.apply()

        log("建立事件通道...")
        val es = Socket()
        es.soTimeout = 5000
        es.tcpNoDelay = true
        es.connect(InetSocketAddress(host, port), 5000)
        val eb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        eb.putInt(12)
        eb.putInt(3)
        eb.putInt(connectionNumber)
        es.getOutputStream().write(eb.array())
        es.getOutputStream().flush()
        val evtAck = ByteBuffer.wrap(readPacket(es.getInputStream())).order(ByteOrder.LITTLE_ENDIAN).getInt()
        if (evtAck != 4) throw IOException("Event_Ack 类型错误: $evtAck")
        evtSocket = es
        log("事件通道已建立")

        val open = sendCommand(0x1002, intArrayOf(1), 0)
        log("OpenSession resp=0x${open.code.toString(16)}")
        if (open.code != 0x2001) throw IOException("OpenSession 失败: 0x${open.code.toString(16)}")

        val s1 = sendCommand(0x9201, intArrayOf(1, 0, 0), 0)
        log("SDIO 阶段1 resp=0x${s1.code.toString(16)}")
        val s2 = sendCommand(0x9201, intArrayOf(2, 0, 0), 0)
        log("SDIO 阶段2 resp=0x${s2.code.toString(16)}")
        val ext = sendCommand(0x9202, IntArray(0), 0)
        log("GetExtDeviceInfo resp=0x${ext.code.toString(16)}")
        val s3 = sendCommand(0x9201, intArrayOf(3, 0, 0), 0)
        log("SDIO 阶段3 resp=0x${s3.code.toString(16)}")
        val prop = sendCommand(0x9209, IntArray(0), 2)
        log("GetAllDevicePropData resp=0x${prop.code.toString(16)}")
        val lv = sendCommand(0x9205, intArrayOf(0x00000008, 0), 0)
        log("StartLiveView resp=0x${lv.code.toString(16)}")

        running = true
        log("认证完成，开始取流")
    }

    private suspend fun sendCommand(opcode: Int, params: IntArray, dataPhaseInfo: Int): PtpResp = ioMutex.withLock {
        val s = cmdSocket ?: throw IOException("未连接")
        val tid = ++transactionId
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

        val body = readPacket(s.getInputStream())
        val rb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        val type = rb.getInt()
        if (type != 7) throw IOException("期望 Command Response，得到 $type")
        val dpi = rb.getInt()
        rb.getShort()
        rb.getInt()
        val code = rb.getShort().toInt() and 0xFFFF
        val p = ArrayList<Int>()
        while (rb.remaining() >= 4) p.add(rb.getInt())
        val data = if (dpi == 2) readDataPhase(s.getInputStream()) else null
        PtpResp(code, p.toIntArray(), data)
    }

    private fun readDataPhase(input: InputStream): ByteArray {
        val sb = ByteBuffer.wrap(readPacket(input)).order(ByteOrder.LITTLE_ENDIAN)
        if (sb.getInt() != 9) throw IOException("期望 Start Data")
        sb.getInt()
        sb.getLong()
        val out = ByteArrayOutputStream()
        while (true) {
            val body = readPacket(input)
            val bb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
            val t = bb.getInt()
            bb.getInt()
            if (t == 0xA) {
                out.write(body, 8, body.size - 8)
            } else if (t == 0xB) {
                out.write(body, 8, body.size - 8)
                break
            } else {
        throw IOException("未知数据包 $t")
            }
        }
        return out.toByteArray()
    }

    fun liveViewFrames(): Flow<ByteArray> = flow {
        while (running) {
            val r = sendCommand(0x9207, IntArray(0), 2)
            if (r.code == 0x2001 && r.data != null) {
                val jpeg = extractJpeg(r.data)
                if (jpeg != null) emit(jpeg)
            } else {
                delay(100)
            }
        }
    }.flowOn(Dispatchers.IO)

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
        for (i in start + 2 until data.size - 1) {
            if (data[i] == 0xFF.toByte() && data[i + 1] == 0xD9.toByte()) {
                end = i + 2
                break
            }
        }
        if (end < 0) return null
        return data.copyOfRange(start, end)
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        running = false
        try {
            if (cmdSocket != null) sendCommand(0x9205, intArrayOf(0x00000009, 0), 0)
        } catch (_: Exception) {}
        try { cmdSocket?.close() } catch (_: Exception) {}
        try { evtSocket?.close() } catch (_: Exception) {}
        cmdSocket = null
        evtSocket = null
    }
}

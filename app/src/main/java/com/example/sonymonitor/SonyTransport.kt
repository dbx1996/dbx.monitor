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

private val LE = ByteOrder.LITTLE_ENDIAN

private fun InputStream.readFully(buf: ByteArray) {
    var off = 0
    while (off < buf.size) {
        val n = read(buf, off, buf.size - off)
        if (n < 0) throw EOFException("相机断开了连接")
        off += n
    }
}

data class PtpResp(
    val opcode: Int,
    val tid: Int,
    val code: Int,
    val params: IntArray,
    val data: ByteArray?,
)

data class HandshakeVariant(
    val id: Int,
    val name: String,
    val encoding: String,    // "UTF16LE" 或 "ASCII"
    val lengthMode: String,  // "CHAR" / "BYTE" / "CHAR_WITH_NULL" / "BYTE_WITH_NULL"
    val nullBytes: Int,      // 0 / 1 / 2
    val version: Int         // 0x00010000 / 0x00010001
)

data class HandshakeOk(
    val socket: Socket,
    val connectionNumber: Int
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

    val isRunning: Boolean get() = running

    private fun log(msg: String) {
        onLog?.invoke(msg)
    }

    private val variants = listOf(
        HandshakeVariant(1, "UTF16-char-null2-v1.0", "UTF16LE", "CHAR", 2, 0x00010000),
        HandshakeVariant(2, "UTF16-char-null2-v1.1", "UTF16LE", "CHAR", 2, 0x00010001),
        HandshakeVariant(3, "UTF16-char-null0-v1.0", "UTF16LE", "CHAR", 0, 0x00010000),
        HandshakeVariant(4, "UTF16-char-null0-v1.1", "UTF16LE", "CHAR", 0, 0x00010001),
        HandshakeVariant(5, "UTF16-byte-null2-v1.0", "UTF16LE", "BYTE", 2, 0x00010000),
        HandshakeVariant(6, "UTF16-byte-null2-v1.1", "UTF16LE", "BYTE", 2, 0x00010001),
        HandshakeVariant(7, "UTF16-byte-null0-v1.0", "UTF16LE", "BYTE", 0, 0x00010000),
        HandshakeVariant(8, "UTF16-byte-null0-v1.1", "UTF16LE", "BYTE", 0, 0x00010001),
        HandshakeVariant(9, "UTF16-char+null-null2-v1.0", "UTF16LE", "CHAR_WITH_NULL", 2, 0x00010000),
        HandshakeVariant(10, "UTF16-char+null-null2-v1.1", "UTF16LE", "CHAR_WITH_NULL", 2, 0x00010001),
        HandshakeVariant(11, "UTF16-byte+null-null2-v1.0", "UTF16LE", "BYTE_WITH_NULL", 2, 0x00010000),
        HandshakeVariant(12, "UTF16-byte+null-null2-v1.1", "UTF16LE", "BYTE_WITH_NULL", 2, 0x00010001),
        HandshakeVariant(13, "ASCII-char-null1-v1.0", "ASCII", "CHAR", 1, 0x00010000),
        HandshakeVariant(14, "ASCII-char-null1-v1.1", "ASCII", "CHAR", 1, 0x00010001),
        HandshakeVariant(15, "ASCII-char-null0-v1.0", "ASCII", "CHAR", 0, 0x00010000),
        HandshakeVariant(16, "ASCII-char-null0-v1.1", "ASCII", "CHAR", 0, 0x00010001),
        HandshakeVariant(17, "ASCII-char+null-null1-v1.0", "ASCII", "CHAR_WITH_NULL", 1, 0x00010000),
        HandshakeVariant(18, "ASCII-char+null-null1-v1.1", "ASCII", "CHAR_WITH_NULL", 1, 0x00010001),
    )

    suspend fun connect(host: String, port: Int) = withContext(Dispatchers.IO) {
        val prefs = context?.getSharedPreferences("sony_monitor", Context.MODE_PRIVATE)
        val savedId = prefs?.getInt("preferred_handshake_id", -1) ?: -1
        if (savedId != -1) log("上次成功握手编号: #$savedId，优先尝试")

        val ordered = variants.sortedBy { if (it.id == savedId) 0 else 1 }

        var ok: HandshakeOk? = null
        var successVariant: HandshakeVariant? = null

        for (v in ordered) {
            log("尝试握手 #${v.id} ${v.name}")
            val res = tryHandshake(host, port, v)
            if (res != null) {
                ok = res
                successVariant = v
                break
            }
            delay(300)
        }

        if (ok == null || successVariant == null) {
            throw IOException("所有 18 种握手都被相机断开。请重启相机进入 PC Remote 后再试。")
        }

        cmdSocket = ok.socket
        connectionNumber = ok.connectionNumber
        transactionId = 0
        prefs?.edit()?.putInt("preferred_handshake_id", successVariant.id)?.apply()
        log("握手成功 #${successVariant.id} ${successVariant.name} conn=$connectionNumber")

        log("建立事件通道...")
        val es = Socket().apply {
            soTimeout = 5000
            connect(InetSocketAddress(host, port), 5000)
            tcpNoDelay = true
        }
        val eb = ByteBuffer.allocate(12).order(LE)
        eb.putInt(12)
        eb.putInt(3)
        eb.putInt(connectionNumber)
        es.getOutputStream().write(eb.array())
        es.getOutputStream().flush()
        val evtAck = ByteBuffer.wrap(readPacket(es.getInputStream())).order(LE).int
        if (evtAck != 4) throw IOException("Event_Ack 类型不对: $evtAck")
        evtSocket = es
        log("事件通道已建立")

        val open = sendCommand(0x1002, intArrayOf(1))
        log("OpenSession resp=0x${open.code.toString(16)}")
        if (open.code != 0x2001) throw IOException("OpenSession 失败: 0x${open.code.toString(16)}")

        val sdio = sendCommand(0x9201, intArrayOf(1))
        log("SDIO_Connect resp=0x${sdio.code.toString(16)}")

        val info = sendCommand(0x1001, dataPhaseInfo = 2)
        log("GetDeviceInfo resp=0x${info.code.toString(16)}, 数据=${info.data?.size ?: 0}")

        val lvStart = sendCommand(0x9205, intArrayOf(0x00000008, 0))
        log("StartLiveView resp=0x${lvStart.code.toString(16)}")

        running = true
        log("PTP/IP 就绪，开始取流")
    }

    private fun tryHandshake(host: String, port: Int, v: HandshakeVariant): HandshakeOk? {
        var cs: Socket? = null
        return try {
            cs = Socket().apply {
                soTimeout = 3000
                connect(InetSocketAddress(host, port), 3000)
                tcpNoDelay = true
            }
            val guid = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val req = buildInitCommand(guid, "SonyMonitor", v)
            cs.getOutputStream().write(req)
            cs.getOutputStream().flush()

            val ackRaw = readPacket(cs.getInputStream())
            val ack = ByteBuffer.wrap(ackRaw).order(LE)
            val ackType = ack.int
            if (ackType != 2) {
                log("  #${v.id} 返回类型错误: $ackType")
                cs.close()
                null
            } else {
                val conn = ack.int
                HandshakeOk(cs, conn)
            }
        } catch (e: Exception) {
            log("  #${v.id} 失败: ${e.message}")
            try { cs?.close() } catch (_: Exception) {}
            null
        }
    }

    private fun buildInitCommand(
        guid: ByteArray,
        deviceName: String,
        v: HandshakeVariant
    ): ByteArray {
        val encoded = when (v.encoding) {
            "ASCII" -> deviceName.toByteArray(Charsets.US_ASCII)
            else -> deviceName.toByteArray(Charsets.UTF_16LE)
        }
        val charCount = deviceName.length
        val byteCount = encoded.size
        val lenByte: Int = when (v.lengthMode) {
            "BYTE" -> byteCount
            "CHAR_WITH_NULL" -> charCount + 1
            "BYTE_WITH_NULL" -> byteCount + 1
            else -> charCount
        }
        val totalLen = 4 + 4 + 16 + 1 + encoded.size + v.nullBytes + 4
        val b = ByteBuffer.allocate(totalLen).order(LE)
        b.putInt(totalLen)
        b.putInt(1)
        b.put(guid)
        b.put(lenByte.toByte())
        b.put(encoded)
        repeat(v.nullBytes) { b.put(0.toByte()) }
        b.putInt(v.version)
        return b.array()
    }

    private fun readPacket(input: InputStream): ByteArray {
        val lenBuf = ByteArray(4)
        try {
            input.readFully(lenBuf)
        } catch (e: SocketTimeoutException) {
            throw IOException("等待相机回复超时（3秒）")
        }
        val len = ByteBuffer.wrap(lenBuf).order(LE).int
        if (len < 8) throw IOException("非法包长 $len")
        val body = ByteArray(len - 4)
        try {
            input.readFully(body)
        } catch (e: SocketTimeoutException) {
            throw IOException("读取相机数据超时")
        }
        return body
    }

    private suspend fun sendCommand(
        opcode: Int,
        params: IntArray = intArrayOf(),
        dataPhaseInfo: Int = 0
    ): PtpResp = ioMutex.withLock {
        val s = cmdSocket ?: throw IOException("未连接")
        val tid = ++transactionId
        val len = 4 + 4 + 4 + 2 + 4 + params.size * 4
        val b = ByteBuffer.allocate(len).order(LE)
        b.putInt(len)
        b.putInt(6)
        b.putInt(dataPhaseInfo)
        b.putShort(opcode.toShort())
        b.putInt(tid)
        params.forEach { b.putInt(it) }
        s.getOutputStream().write(b.array())
        s.getOutputStream().flush()

        val body = readPacket(s.getInputStream())
        val rb = ByteBuffer.wrap(body).order(LE)
        val type = rb.int
        if (type != 7) throw IOException("期望 Command Response，得到 $type")
        val dpi = rb.int
        val rOpcode = rb.short.toInt() and 0xFFFF
        val rTid = rb.int
        val code = rb.short.toInt() and 0xFFFF
        val p = ArrayList<Int>()
        while (rb.remaining() >= 4) p.add(rb.int)
        val data = if (dpi == 2) readDataPhase(s.getInputStream()) else null
        PtpResp(rOpcode, rTid, code, p.toIntArray(), data)
    }

    private fun readDataPhase(input: InputStream): ByteArray {
        val sb = ByteBuffer.wrap(readPacket(input)).order(LE)
        if (sb.int != 9) throw IOException("期望 Start Data")
        sb.int
        sb.long
        val out = ByteArrayOutputStream()
        while (true) {
            val body = readPacket(input)
            val bb = ByteBuffer.wrap(body).order(LE)
            val t = bb.int
            bb.int
            when (t) {
                0xA -> out.write(body, 8, body.size - 8)
                0xB -> {
                    out.write(body, 8, body.size - 8)
                    break
                }
                else -> throw IOException("未知数据包 $t")
            }
        }
        return out.toByteArray()
    }

    fun liveViewFrames(): Flow<ByteArray> = flow {
        while (running) {
            val r = sendCommand(0x9207, dataPhaseInfo = 2)
            if (r.code == 0x2001 && r.data != null) {
                extractJpeg(r.data)?.let { emit(it) }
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
            if (cmdSocket != null) sendCommand(0x9205, intArrayOf(0x00000009, 0))
        } catch (_: Exception) {}
        try { cmdSocket?.close() } catch (_: Exception) {}
        try { evtSocket?.close() } catch (_: Exception) {}
        cmdSocket = null
        evtSocket = null
    }
}

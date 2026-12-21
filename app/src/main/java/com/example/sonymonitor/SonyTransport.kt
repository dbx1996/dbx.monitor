package com.example.sonymonitor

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

class SonyTransport {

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

    suspend fun connect(host: String, port: Int) = withContext(Dispatchers.IO) {
        log("TCP 连接 $host:$port ...")
        val cs = Socket().apply {
            soTimeout = 5000 // 关键：读数据最多等 5 秒
            connect(InetSocketAddress(host, port), 5000)
            tcpNoDelay = true
        }
        cmdSocket = cs
        log("TCP 已连接，发送 Init_Command...")

        val guid = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val name = "SonyMonitor"
        val nameUtf16 = name.toByteArray(Charsets.UTF_16LE)

        // 标准 PTP/IP Init_Command_Request：
        // len(4) + type(4) + guid(16) + nameLen(1) + nameUtf16 + null(2) + version(4)
        val reqLen = 4 + 4 + 16 + 1 + nameUtf16.size + 2 + 4
        val b = ByteBuffer.allocate(reqLen).order(LE)
        b.putInt(reqLen)
        b.putInt(1)
        b.put(guid)
        b.put(name.length.toByte())
        b.put(nameUtf16)
        b.putShort(0)
        b.putInt(0x00010000)

        cs.getOutputStream().write(b.array())
        cs.getOutputStream().flush()

        val ackRaw = readPacket(cs.getInputStream())
        val ack = ByteBuffer.wrap(ackRaw).order(LE)
        val ackType = ack.int
        if (ackType != 2) throw IOException("Init_Ack 类型不对: $ackType")
        connectionNumber = ack.int
        log("Init_Ack 成功 conn=$connectionNumber")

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
        val evtAckRaw = readPacket(es.getInputStream())
        val evtAck = ByteBuffer.wrap(evtAckRaw).order(LE).int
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

    private fun readPacket(input: InputStream): ByteArray {
        val lenBuf = ByteArray(4)
        try {
            input.readFully(lenBuf)
        } catch (e: SocketTimeoutException) {
            throw IOException("等待相机回复超时（5秒），相机没回 PTP/IP 数据")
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

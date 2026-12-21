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

data class PtpResp(val code: Int, val params: IntArray, val data: ByteArray?)

class SonyTransport(private val context: Context? = null) {
    var onLog: ((String) -> Unit)? = null
    private var cmdSocket: Socket? = null
    private var evtSocket: Socket? = null
    private var connectionNumber = 0
    private var tid = 0
    private val mutex = Mutex()
    @Volatile private var running = false

    private fun log(m: String) { onLog?.invoke(m) }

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
        log("连接 $host:$port ...")
        val cs = Socket().apply { soTimeout = 5000; tcpNoDelay = true; connect(InetSocketAddress(host, port), 5000) }
        cmdSocket = cs
        val guid = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val nameUtf16 = "SonyMonitor".toByteArray(Charsets.UTF_16LE)
        val reqLen = 4 + 4 + 16 + 1 + nameUtf16.size + 2 + 4
        val b = ByteBuffer.allocate(reqLen).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(reqLen); b.putInt(1); b.put(guid); b.put("SonyMonitor".length.toByte())
        b.put(nameUtf16); b.putShort(0); b.putInt(0x00010001)
        cs.getOutputStream().write(b.array()); cs.getOutputStream().flush()

        val ack = ByteBuffer.wrap(readPacket(cs.getInputStream())).order(ByteOrder.LITTLE_ENDIAN)
        if (ack.getInt() != 2) throw IOException("Init_Ack 错误")
        connectionNumber = ack.getInt()
        log("Init_Ack 成功 conn=$connectionNumber")

        val es = Socket().apply { soTimeout = 5000; tcpNoDelay = true; connect(InetSocketAddress(host, port), 5000) }
        val eb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        eb.putInt(12); eb.putInt(3); eb.putInt(connectionNumber)
        es.getOutputStream().write(eb.array()); es.getOutputStream().flush()
        if (ByteBuffer.wrap(readPacket(es.getInputStream())).order(ByteOrder.LITTLE_ENDIAN).getInt() != 4) throw IOException("Event_Ack 错误")
        evtSocket = es
        log("事件通道建立")

        val open = sendCommand(0x1002, intArrayOf(1), 0)
        log("OpenSession=0x${open.code.toString(16)}")
        if (open.code != 0x2001) throw IOException("OpenSession 失败")

        val s1 = sendCommand(0x9201, intArrayOf(1, 0, 0), 0)
        val s2 = sendCommand(0x9201, intArrayOf(2, 0, 0), 0)
        val ext = sendCommand(0x9202, IntArray(0), 0)
        val s3 = sendCommand(0x9201, intArrayOf(3, 0, 0), 0)
        val prop = sendCommand(0x9209, IntArray(0), 2)
        val lv = sendCommand(0x9205, intArrayOf(0x00000008, 0), 0)
        log("SDIO s1=0x${s1.code.toString(16)}, s2=0x${s2.code.toString(16)}, s3=0x${s3.code.toString(16)}, StartLiveView=0x${lv.code.toString(16)}")
        running = true
    }

    private suspend fun sendCommand(opcode: Int, params: IntArray, dpi: Int): PtpResp = mutex.withLock {
        val s = cmdSocket ?: throw IOException("未连接")
        val t = ++tid
        val len = 4 + 4 + 4 + 2 + 4 + params.size * 4
        val b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(len); b.putInt(6); b.putInt(dpi); b.putShort(opcode.toShort()); b.putInt(t)
        for (p in params) b.putInt(p)
        s.getOutputStream().write(b.array()); s.getOutputStream().flush()

        val body = readPacket(s.getInputStream())
        val rb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        if (rb.getInt() != 7) throw IOException("期望 Command Response")
        val respDpi = rb.getInt(); rb.getShort(); rb.getInt()
        val code = rb.getShort().toInt() and 0xFFFF
        val p = ArrayList<Int>()
        while (rb.remaining() >= 4) p.add(rb.getInt())
        val data = if (respDpi == 2) readData(s.getInputStream()) else null
        PtpResp(code, p.toIntArray(), data)
    }

    private fun readData(input: InputStream): ByteArray {
        val sb = ByteBuffer.wrap(readPacket(input)).order(ByteOrder.LITTLE_ENDIAN)
        if (sb.getInt() != 9) throw IOException("期望 Start Data")
        sb.getInt(); sb.getLong()
        val out = ByteArrayOutputStream()
        while (true) {
            val body = readPacket(input)
            val bb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
            val ty = bb.getInt(); bb.getInt()
            if (ty == 0xA) out.write(body, 8, body.size - 8)
            else if (ty == 0xB) { out.write(body, 8, body.size - 8); break }
            else throw IOException("未知数据包 $ty")
        }
        return out.toByteArray()
    }

    fun liveViewFrames(): Flow<ByteArray> = flow {
        while (running) {
            val r = sendCommand(0x9207, IntArray(0), 2)
            if (r.code == 0x2001 && r.data != null) extractJpeg(r.data)?.let { emit(it) }
            else delay(100)
        }
    }.flowOn(Dispatchers.IO)

    private fun extractJpeg(data: ByteArray): ByteArray? {
        var start = -1; var end = -1
        for (i in 0 until data.size - 1) if (data[i] == 0xFF.toByte() && data[i + 1] == 0xD8.toByte()) { start = i; break }
        if (start < 0) return null
        for (i in start + 2 until data.size - 1) if (data[i] == 0xFF.toByte() && data[i + 1] == 0xD9.toByte()) { end = i + 2; break }
        return if (end < 0) null else data.copyOfRange(start, end)
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        running = false
        try { cmdSocket?.close() } catch (_: Exception) {}
        try { evtSocket?.close() } catch (_: Exception) {}
        cmdSocket = null; evtSocket = null
    }
}

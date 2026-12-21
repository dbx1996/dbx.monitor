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

    suspend fun connect(host: String, port: Int) = withContext(Dispatchers.IO) {
        log("连接 $host:$port ...")
        val cs = Socket().apply {
            soTimeout = 5000
            connect(InetSocketAddress(host, port), 5000)
            tcpNoDelay = true
        }
        cmdSocket = cs

        val guid = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val name = "SonyMonitor"
        val nameUtf16 = name.toByteArray(Charsets.UTF_16LE)
        val reqLen = 4 + 4 + 16 + 1 + nameUtf16.size + 2 + 4
        val b = ByteBuffer.allocate(reqLen).order(LE)
        b.putInt(reqLen)
        b.putInt(1)
        b.put(guid)
        b.put(name.length.toByte())
        b.put(nameUtf16)
        b.putShort(0)
        b.putInt(0x00010001)
        cs.getOutputStream().write(b.array())
        cs.getOutputStream().flush()

        val ack = ByteBuffer.wrap(readPacket(cs.getInputStream())).order(LE)
        if (ack.int != 2) throw IOException("Init_Ack 类型错误")
        connectionNumber = ack.int
        log("Init_Ack 成功 conn=$connectionNumber")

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
        if (ByteBuffer.wrap(readPacket(es.getInputStream())).order(LE).int != 4) {
            throw IOException("Event_Ack 类型错误")
        }
        evtSocket = es
        log("事件通道已建立")

        val open = sendCommand(0x1002, intArrayOf(1))
        log("OpenSession resp=0x${open.code.toString(16)}")
        if (open.code != 0x2001) throw IOException("OpenSession 失败: 0x${open.code.toString(16)}")

        val s1 = sendCommand(0x9201, intArrayOf(1, 0, 0))
        log("SDIO_Connect 阶段1 resp=0x${s1.code.toString(16)}")
        if (s1.code != 0x2001) throw IOException("SDIO 阶段1 失败")

        val s2 = sendCommand(0x9201, intArrayOf(2, 0, 0))
        log("SDIO_Connect 阶段2 resp=0x${s2.code.toString(16)}")
        if (s2.code != 0x2001) throw IOException("SDIO 阶段2 失败")

        val extInfo = sendCommand(0x9202)
        log("GetExtDeviceInfo resp=0x${extInfo.code.toString(16)}")

        val s3 = sendCommand(0x9201, intArrayOf(3, 0, 0))
        log("SDIO_Connect 阶段3 resp=0x${s3.code.toString(16)}")
        if (s3.code != 0x2001) throw IOException("SDIO 阶段3 失败")

        val propData = sendCommand(0x9209, dataPhaseInfo = 2)
        log("GetAllDevicePropData resp=0x${propData.code.toString(16)}")

        val lvStart = sendCommand(0x9205, intArrayOf(0x00000008, 0))
        log("StartLiveView resp=0x${lvStart.code.toString(16)}")

        running = true
        log("PTP/IP 认证就绪，进入取流")
    }

    private fun readPacket(input: InputStream): ByteArray {
        val lenBuf = ByteArray(4)
        try {
            input.readFully(lenBuf)
        } catch (e: SocketTimeoutException) {
            throw IOException("等待相机回复超时")
        }
        val len = ByteBuffer.wrap(lenBuf).order(LE).int
        if (len < 8) throw IOException("非法包长 $len")
        val body = ByteArray(len - 4)
        try {
            input.readFully(body)
        } catch (e: SocketTimeoutException) {
            throw IOException("读取数据超时")
        }
        return body
    }

    private suspend fun sendCommand(
        opcode: Int,
        params: IntArray = intArray

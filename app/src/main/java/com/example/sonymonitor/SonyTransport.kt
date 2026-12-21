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
    private var transactionId = 0
    private val ioMutex = Mutex()

    @Volatile
    private var running = false

    private fun log(msg: String) {
        onLog?.invoke(msg)
    }

    private fun err(e: Throwable): String {
        return "${e.javaClass.simpleName}: ${e.message ?: e.toString()}"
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
        try {
            log("TCP 连接 $host:$port ...")
            val cs = Socket()
            cs.soTimeout = 8000
            cs.tcpNoDelay = true
            cs.connect(InetSocketAddress(host, port), 5000)
            cmdSocket = cs

            log("发送 PTP/IP Init_Command...")
            val guid = ByteArray(16)
            SecureRandom().nextBytes(guid)
            val nameBytes = "SonyMonitor".toByteArray(Charsets.UTF_16LE)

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

            val info = sendCommand(0x1001, intArrayOf(), 2)
            log("GetDeviceInfo code=0x${info.code.toString(16)}, size=${info.data?.size ?: 0}")

            val sdio = sendCommand(0x9201, intArrayOf(1), 0)
            log("SDIO_Connect code=0x${sdio.code.toString(16)}")

            val ext = sendCommand(0x9202, intArrayOf(), 2)
            log("GetExtDeviceInfo code=0x${ext.code.toString(16)}, size=${ext.data?.size ?: 0}")

            val ctrl = sendCommand(0x9205, intArrayOf(0x00000008, 0), 0)
            log("SetControl(0x9205) code=0x${ctrl.code.toString(16)}")

            val prop = sendCommand(0x9209, intArrayOf(), 2)
            log("GetAllDevicePropData code=0x${prop.code.toString(16)}, size=${prop.data?.size ?: 0}")

            running = true
            log("初始化完成，开始实时取景")
        } catch (e: Throwable) {
            throw IOException("连接失败 -> ${err(e)}")
        }
       }
    }

    private suspend fun sendCommand(
        opcode: Int,
        params: IntArray,
        dataPhaseInfo: Int
    ): PtpResp = ioMutex.withLock {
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

        val input = s.getInputStream()
        var pkt = readPacket(input)
        var rb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
        var type = rb.getInt()

        var data: ByteArray? = null

        if (type == 9) {
            if (rb.remaining() >= 12) {
                rb.getInt()
                rb.getLong()
            }
            val out = ByteArrayOutputStream()
            while (true) {
                val dpkt = readPacket(input)
                val db = ByteBuffer.wrap(dpkt).order(ByteOrder.LITTLE_ENDIAN)
                val dtype = db.getInt()
                if (db.remaining() >= 4) db.getInt()
                if (dtype == 0x0A) {
                    if (dpkt.size > 8) out.write(dpkt, 8, dpkt.size - 8)
                } else if (dtype == 0x0B) {
                    if (dpkt.size > 8) out.write(dpkt, 8, dpkt.size - 8)
                    break
                } else {
                    throw IOException("未知数据包类型: $dtype")
                }
            }
            data = out.toByteArray()
            pkt = readPacket(input)
            rb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
            type = rb.getInt()
        }

        if (type != 7) {
            throw IOException("期望 Command Response(7)，得到 $type")
        }

        val rDpi = rb.getInt()
        val code = rb.getShort().toInt() and 0xFFFF
        val rTid = rb.getInt()

        val list = ArrayList<Int>()
        while (rb.remaining() >= 4) {
            list.add(rb.getInt())
        }

        if (data == null && rDpi == 2) {
            val next = readPacket(input)
            val nb = ByteBuffer.wrap(next).order(ByteOrder.LITTLE_ENDIAN)
            if (nb.getInt() == 9) {
                if (nb.remaining() >= 12) {
                    nb.getInt()
                    nb.getLong()
                }
                val out = ByteArrayOutputStream()
                while (true) {
                    val dpkt = readPacket(input)
                    val db = ByteBuffer.wrap(dpkt).order(ByteOrder.LITTLE_ENDIAN)
                    val dtype = db.getInt()
                    if (db.remaining() >= 4) db.getInt()
                    if (dtype == 0x0A) {
                        if (dpkt.size > 8) out.write(dpkt, 8, dpkt.size - 8)
                    } else if (dtype == 0x0B) {
                        if (dpkt.size > 8) out.write(dpkt, 8, dpkt.size - 8)
                        break
                    } else {
                        break
                    }
                }
                data = out.toByteArray()
            }
        }

        PtpResp(code, list.toIntArray(), data)
    }

    fun liveViewFrames(): Flow<ByteArray> = flow {
        var mode = 0
        var failCount = 0
        while (running) {
            try {
                val r = when (mode) {
                    0 -> sendCommand(0x9207, intArrayOf(), 2)
                    1 -> sendCommand(0x1015, intArrayOf(0xD221), 2)
                    else -> sendCommand(0x1015, intArrayOf(0xC002), 2)
                }

                if (r.code == 0x2001 && r.data != null) {
                    val jpeg = extractJpeg(r.data)
                    if (jpeg != null) {
                        failCount = 0
                        emit(jpeg)
                    } else {
                        failCount++
                    }
                } else {
                    failCount++
                }

                if (failCount >= 5) {
                    failCount = 0
                    mode = (mode + 1) % 3
                    log("切换取景探测模式 -> $mode")
                }
            } catch (e: Throwable) {
                log("取景异常: ${err(e)}")
                failCount++
                if (failCount >= 5) {
                    failCount = 0
                    mode = (mode + 1) % 3
                }
                delay(150)
            }
            delay(40)
        }
    }.flowOn(Dispatchers.IO)

    suspend fun captureAndDownload(): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val shot = sendCommand(0x100E, intArrayOf(0, 0), 0)
            log("InitiateCapture code=0x${shot.code.toString(16)}")
            delay(1500)

            var jpeg: ByteArray? = null

            for (attempt in 1..3) {
                val handlesResp = sendCommand(
                    0x1007,
                    intArrayOf(0xFFFFFFFF.toInt(), 0, 0),
                    2
                )
                log("GetObjectHandles code=0x${handlesResp.code.toString(16)}, size=${handlesResp.data?.size ?: 0}")

                val handles = parseHandles(handlesResp.data)
                if (handles.isNotEmpty()) {
                    val latest = handles.last()
                    val obj = sendCommand(0x1009, intArrayOf(latest), 2)
                    log("GetObject(0x1009) code=0x${obj.code.toString(16)}, size=${obj.data?.size ?: 0}")
                    if (obj.code == 0x2001 && obj.data != null) {
                        val j = extractJpeg(obj.data)
                        if (j != null) {
                            jpeg = j
                            break
                        }
                    }
                }
                delay(800)
            }

            jpeg
        } catch (e: Throwable) {
            log("拍照下载异常: ${err(e)}")
            null
        }
    }

    private fun parseHandles(data: ByteArray?): List<Int> {
        if (data == null || data.size < 4) return emptyList()
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val list = ArrayList<Int>()
        while (buf.remaining() >= 4) {
            list.add(buf.getInt())
        }
        return list
    }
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
        try {
            if (cmdSocket != null) sendCommand(0x1003, intArrayOf(), 0)
        } catch (_: Throwable) {}
        try { cmdSocket?.close() } catch (_: Throwable) {}
        try { evtSocket?.close() } catch (_: Throwable) {}
        cmdSocket = null
        evtSocket = null
    }
}

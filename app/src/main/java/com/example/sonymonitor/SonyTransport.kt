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
    private var pendingFirstFrame: ByteArray? = null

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
        pendingFirstFrame = null
        closeSockets()

        log("=== 开始连接 $host:$port ===")

        if (!openInitSocket()) {
            log("!! 握手失败。请把相机电脑遥控关闭再开，或重启相机。")
            return@withContext false
        }

        openEventChannel()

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
        dataOut: ByteArray? = null
    ): PtpResp {
        return ioMutex.withLock {
            val s = cmdSocket ?: return@withLock PtpResp(-1, intArrayOf(), null)
            val tid = ++transactionId
            try {
                s.soTimeout = 4000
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

                if (dataOut != null) {
                    val out = ByteArrayOutputStream()
                    val startLen = 4 + 4 + 4 + 8
                    val sb = ByteBuffer.allocate(startLen).order(ByteOrder.LITTLE_ENDIAN)
                    sb.putInt(startLen)
                    sb.putInt(9)
                    sb.putInt(tid)
                    sb.putLong(dataOut.size.toLong())
                    out.write(sb.array())

                    val dataLen = 4 + 4 + 4 + dataOut.size
                    val db = ByteBuffer.allocate(dataLen).order(ByteOrder.LITTLE_ENDIAN)
                    db.putInt(dataLen)
                    db.putInt(10)
                    db.putInt(tid)
                    db.put(dataOut)
                    out.write(db.array())

                    val endLen = 4 + 4 + 4
                    val eb = ByteBuffer.allocate(endLen).order(ByteOrder.LITTLE_ENDIAN)
                    eb.putInt(endLen)
                    eb.putInt(12)
                    eb.putInt(tid)
                    out.write(eb.array())

                    s.getOutputStream().write(out.toByteArray())
                    s.getOutputStream().flush()
                }

                val input = s.getInputStream()
                var data: ByteArray? = null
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
                                val chunk = body.copyOfRange(offset, body.size)
                                data = if (data == null) chunk else data + chunk
                            }
                        }
                        7 -> {
                            if (bb.remaining() < 6) {
                                finalResp = PtpResp(-1, intArrayOf(), data)
                            } else {
                                val code = bb.getShort().toInt() and 0xFFFF
                                if (bb.remaining() >= 4) bb.getInt()
                                val pList = ArrayList<Int>()
                                while (bb.remaining() >= 4) pList.add(bb.getInt())
                                finalResp = PtpResp(code, pList.toIntArray(), data)
                            }
                        }
                        else -> {
                            // 忽略其他类型，继续读直到 Command Response(7)
                        }
                    }
                }

                finalResp ?: PtpResp(-1, intArrayOf(), data)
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

        var busyCount = 0
        var loggedBusy = false

        while (running) {
            val frameResp = sendCommand(0x1009, intArrayOf(0xFFFFC002.toInt()), 2)

            if (frameResp.code == 0x2001 && frameResp.data != null) {
                val jpeg = extractJpeg(frameResp.data)
                if (jpeg != null) {
                    busyCount = 0
                    loggedBusy = false
                    emit(jpeg)
                    delay(120)
                    continue
                }
            }

            if (frameResp.code == 0x200f) {
                busyCount++
                if (!loggedBusy) {
                    log("取景等待新帧(0x200f)，后台自动重试...")
                    loggedBusy = true
                }
            } else {
                busyCount++
                if (!loggedBusy) {
                    log("取帧状态 code=0x${frameResp.code.toString(16)}，后台重试...")
                    loggedBusy = true
                }
            }

            if (busyCount >= 30) {
                busyCount = 0
                sendCommand(0x9209, intArrayOf(), 2) // 保活，不会影响画面
            }
            delay(200)
        }
    }.flowOn(Dispatchers.IO)

    suspend fun captureAndDownload(): ByteArray? = withContext(Dispatchers.IO) {
        try {
            log("发送快门...")
            val press = sendCommand(0x9207, intArrayOf(0xD2C2, 2), 0)
            log("  快门按下 code=0x${press.code.toString(16)}")
            delay(120)

            val release = sendCommand(0x9207, intArrayOf(0xD2C2, 1), 0)
            log("  快门释放 code=0x${release.code.toString(16)}")

            if (press.code != 0x2001 && release.code != 0x2001) {
                val cap = sendCommand(0x100E, intArrayOf(0, 0), 0)
                log("  InitiateCapture(0x100E) code=0x${cap.code.toString(16)}")
            }

            delay(2000)

            var jpeg: ByteArray? = null
            for (attempt in 1..3) {
                val handlesResp = sendCommand(0x1007, intArrayOf(0xFFFFFFFF.toInt(), 0, 0), 2)
                log("GetObjectHandles code=0x${handlesResp.code.toString(16)}")

                if (handlesResp.code == 0x2001 && handlesResp.data != null) {
                    val handles = parseHandles(handlesResp.data)
                    log("  句柄数量: ${handles.size}")
                    if (handles.isNotEmpty()) {
                        val latest = handles.last()
                        val obj = sendCommand(0x1009, intArrayOf(latest), 2)
                        log("GetObject code=0x${obj.code.toString(16)}, size=${obj.data?.size ?: 0}")
                        if (obj.code == 0x2001 && obj.data != null) {
                            val j = extractJpeg(obj.data)
                            if (j != null) {
                                jpeg = j
                                break
                            }
                        }
                    }
                }
                delay(800)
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
        pendingFirstFrame = null
        try { sendCommand(0x1003, intArrayOf(), 0) } catch (_: Throwable) {}
        closeSockets()
    }
}

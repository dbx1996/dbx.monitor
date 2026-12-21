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
import java.util.Locale

private fun readExact(input: InputStream, buf: ByteArray) {
    var off = 0
    while (off < buf.size) {
        val n = input.read(buf, off, buf.size - off)
        if (n < 0) throw EOFException("EOF")
        off += n
    }
}

private data class ProbeOutcome(
    val ok: Boolean,
    val code: Int = -1,
    val params: IntArray = IntArray(0),
    val data: ByteArray? = null,
    val typeChain: String = "",
    val error: String? = null,
    val needsReconnect: Boolean = false
)

private data class ProbeStep(
    val label: String,
    val opcode: Int,
    val params: IntArray,
    val dpi: Int,
    val timeoutMs: Int = 2500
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

    private fun closeSocketsQuietly() {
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

    private fun hexHead(data: ByteArray?, maxBytes: Int = 16): String {
        if (data == null || data.isEmpty()) return "-"
        val n = minOf(data.size, maxBytes)
        val sb = StringBuilder()
        for (i in 0 until n) {
            sb.append(String.format(Locale.US, "%02X", data[i].toInt() and 0xFF))
            if (i < n - 1) sb.append(' ')
        }
        if (data.size > maxBytes) sb.append("...")
        return sb.toString()
    }

    private fun logOutcome(r: ProbeOutcome) {
        if (r.ok) {
            val pStr = if (r.params.isEmpty()) "" else " 参数=[${r.params.joinToString(",")}]"
            log("  返回: 码=0x${r.code.toString(16)} 数据=${r.data?.size ?: 0}B 包链=[${r.typeChain}]$pStr 头=${hexHead(r.data)}")
        } else {
            log("  失败: ${r.error ?: "未知"} 包链=[${r.typeChain}]")
        }
    }

    private suspend fun openInitSocket(): Boolean = withContext(Dispatchers.IO) {
        closeSocketsQuietly()
        val nameBytes = "SonyMonitor".toByteArray(Charsets.UTF_16LE)

        for (attempt in 1..8) {
            var s: Socket? = null
            try {
                log("握手尝试 $attempt/8 ...")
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
                    log("Init_Ack 成功 Type=2 conn=$connectionNumber")
                    return@withContext true
                } else if (ackType == 5) {
                    log("Init_Ack Type=5（相机忙/旧会话未释放），等2秒重试")
                    try { s.close() } catch (_: Throwable) {}
                    delay(2000)
                } else {
                    log("Init_Ack 未知类型=$ackType，等1.5秒重试")
                    try { s.close() } catch (_: Throwable) {}
                    delay(1500)
                }
            } catch (e: Throwable) {
                log("握手异常: ${e.javaClass.simpleName}: ${e.message ?: e.toString()}")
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
                log("Event_Ack 成功 Type=4")
                return@withContext true
            } else {
                log("Event_Ack 类型异常=$t")
                try { es.close() } catch (_: Throwable) {}
                false
            }
        } catch (e: Throwable) {
            log("事件通道失败: ${e.javaClass.simpleName}: ${e.message ?: e.toString()}")
            try { es?.close() } catch (_: Throwable) {}
            false
        }
    }

    private suspend fun probe(
        label: String,
        opcode: Int,
        params: IntArray,
        dpi: Int,
        timeoutMs: Int = 2500
    ): ProbeOutcome = ioMutex.withLock {
        val s = cmdSocket ?: return@withLock ProbeOutcome(
            ok = false,
            error = "cmdSocket 未连接",
            needsReconnect = true
        )

        val tid = ++transactionId
        val types = ArrayList<Int>()
        var dataOut: ByteArray? = null

        try {
            s.soTimeout = timeoutMs
            val len = 4 + 4 + 4 + 2 + 4 + params.size * 4
            val b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(len)
            b.putInt(6)
            b.putInt(dpi)
            b.putShort(opcode.toShort())
            b.putInt(tid)
            for (p in params) b.putInt(p)

            s.getOutputStream().write(b.array())
            s.getOutputStream().flush()

            val input = s.getInputStream()
            val start = System.currentTimeMillis()
            var count = 0

            while (count < 50) {
                count++
                if (System.currentTimeMillis() - start > timeoutMs + 1500) {
                    return@withLock ProbeOutcome(
                        ok = false,
                        typeChain = types.joinToString(","),
                        error = "整体超时",
                        needsReconnect = true
                    )
                }

                val body = readFrame(input)
                if (body.size < 4) throw IOException("包体过短 ${body.size}")
                val bb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                val type = bb.getInt()
                types.add(type)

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
                            dataOut = if (dataOut == null) chunk else dataOut + chunk
                        }
                    }
                    7 -> {
                        if (bb.remaining() < 6) throw IOException("CmdResponse 过短")
                        val code = bb.getShort().toInt() and 0xFFFF
                        if (bb.remaining() >= 4) bb.getInt()
                        val pList = ArrayList<Int>()
                        while (bb.remaining() >= 4) pList.add(bb.getInt())
                        return@withLock ProbeOutcome(
                            ok = true,
                            code = code,
                            params = pList.toIntArray(),
                            data = dataOut,
                            typeChain = types.joinToString(",")
                        )
                    }
                    8 -> {
                        // Event 包，继续读下一个
                    }
                    5 -> {
                        return@withLock ProbeOutcome(
                            ok = false,
                            typeChain = types.joinToString(","),
                            error = "Init_Fail/Type5",
                            needsReconnect = true
                        )
                    }
                    else -> {
                        if (types.size > 20) {
                            return@withLock ProbeOutcome(
                                ok = false,
                                typeChain = types.joinToString(","),
                                error = "未知包类型过多: $type",
                                needsReconnect = true
                            )
                        }
                    }
                }
            }

            ProbeOutcome(
                ok = false,
                typeChain = types.joinToString(","),
                error = "包数量超限",
                needsReconnect = true
            )
        } catch (e: SocketTimeoutException) {
            ProbeOutcome(
                ok = false,
                typeChain = types.joinToString(","),
                error = "读超时(${timeoutMs}ms)",
                needsReconnect = true
            )
        } catch (e: Throwable) {
            ProbeOutcome(
                ok = false,
                typeChain = types.joinToString(","),
                error = "${e.javaClass.simpleName}: ${e.message ?: e.toString()}",
                needsReconnect = true
            )
        }
    }

    private suspend fun resetSession() {
        try {
            if (cmdSocket != null) {
                probe("CloseSession", 0x1003, IntArray(0), 0, 1200)
            }
        } catch (_: Throwable) {}
        closeSocketsQuietly()
        delay(1500)
    }

    suspend fun connectAndDiagnose(host: String, port: Int): Boolean = withContext(Dispatchers.IO) {
        lastHost = host
        lastPort = port
        running = false

        log("=== 全量诊断开始 $host:$port ===")

        if (!openInitSocket()) {
            log("!! 命令通道握手失败，终止诊断")
            log("提示：若一直 Type=5，请把相机“电脑遥控”关闭再开，或重启相机")
            return@withContext false
        }

        if (!openEventChannel()) {
            log("警告：事件通道未建立，继续探测命令通道")
        }

        val open = probe("OpenSession", 0x1002, intArrayOf(1), 0, 3000)
        logOutcome(open)
        if (!open.ok || open.code != 0x2001) {
            log("!! OpenSession 失败，终止诊断")
            return@withContext false
        }

        val steps = listOf(
            ProbeStep("GetDeviceInfo", 0x1001, intArrayOf(), 2),
            ProbeStep("GetStorageIDs", 0x1004, intArrayOf(), 2),
            ProbeStep("SDIO_Connect[1]", 0x9201, intArrayOf(1), 0),
            ProbeStep("SDIO_Connect[1,0,0]", 0x9201, intArrayOf(1, 0, 0), 0),
            ProbeStep("SDIO_Connect[2,0,0]", 0x9201, intArrayOf(2, 0, 0), 0),
            ProbeStep("GetExtDeviceInfo[]", 0x9202, intArrayOf(), 2),
            ProbeStep("GetExtDeviceInfo[0xC8]", 0x9202, intArrayOf(0xC8), 2),
            ProbeStep("SDIO_Connect[3,0,0]", 0x9201, intArrayOf(3, 0, 0), 0),
            ProbeStep("GetAllDevicePropData", 0x9209, intArrayOf(), 2),
            ProbeStep("SetControl[0x08,0]", 0x9205, intArrayOf(0x08, 0), 0),
            ProbeStep("SetControl[0x08,1]", 0x9205, intArrayOf(0x08, 1), 0),
            ProbeStep("GetProp 0xD221", 0x1015, intArrayOf(0xD221), 2),
            ProbeStep("GetProp 0xC002", 0x1015, intArrayOf(0xC002), 2),
            ProbeStep("GetProp 0xD21B", 0x1015, intArrayOf(0xD21B), 2),
            ProbeStep("GetProp 0xD236", 0x1015, intArrayOf(0xD236), 2),
            ProbeStep("GetLiveView 0x9207", 0x9207, intArrayOf(), 2, 4000),
            ProbeStep("GetObjectHandles", 0x1007, intArrayOf(-1, 0, 0), 2)
        )

        var index = 1
        for (step in steps) {
            log("--- [${index}/${steps.size}] ${step.label} ---")
            val r = probe(step.label, step.opcode, step.params, step.dpi, step.timeoutMs)
            logOutcome(r)
            index++

            if (!r.ok) {
                log("  异常：${r.error ?: "未知"}，尝试 CloseSession + 重建会话...")
                resetSession()

                if (!openInitSocket()) {
                    log("  !! 重建命令通道失败，停止后续探测")
                    break
                }

                openEventChannel()

                val reOpen = probe("OpenSession(重建)", 0x1002, intArrayOf(1), 0, 3000)
                logOutcome(reOpen)

                if (!reOpen.ok || reOpen.code != 0x2001) {
                    log("  !! 重建会话失败，停止后续探测")
                    break
                }
            }

            delay(150)
        }

        log("=== 全量诊断结束 ===")
        running = true
        return@withContext true
    }

    fun liveViewFrames(): Flow<ByteArray> = flow {
        var mode = 0
        var fail = 0
        var logged = false

        while (running) {
            val r = when (mode) {
                0 -> probe("取景", 0x9207, intArrayOf(), 2, 2500)
                1 -> probe("取景", 0x1015, intArrayOf(0xD221), 2, 2500)
                else -> probe("取景", 0x1015, intArrayOf(0xC002), 2, 2500)
            }

            if (r.ok && r.code == 0x2001 && r.data != null) {
                val jpeg = extractJpeg(r.data)
                if (jpeg != null) {
                    fail = 0
                    emit(jpeg)
                } else {
                    fail++
                    if (!logged) {
                        log("取景模式$mode 数据无JPEG头 size=${r.data.size} 头=${hexHead(r.data)}")
                        logged = true
                    }
                }
            } else {
                fail++
                if (!logged) {
                    val msg = if (r.ok) "码=0x${r.code.toString(16)}" else (r.error ?: "未知")
                    log("取景模式$mode 失败: $msg")
                    logged = true
                }
            }

            if (fail >= 4) {
                fail = 0
                mode = (mode + 1) % 3
                logged = false
                log("切换取景探测模式 -> $mode")
            }

            delay(50)
        }
    }.flowOn(Dispatchers.IO)

    suspend fun captureAndDownload(): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val shot = probe("InitiateCapture", 0x100E, intArrayOf(0, 0), 0, 3000)
            logOutcome(shot)
            delay(1500)

            var jpeg: ByteArray? = null

            for (attempt in 1..3) {
                val handlesResp = probe("GetObjectHandles", 0x1007, intArrayOf(-1, 0, 0), 2, 3000)
                logOutcome(handlesResp)

                val handles = parseHandles(handlesResp.data)
                if (handles.isNotEmpty()) {
                    val latest = handles.last()
                    val obj = probe("GetObject", 0x1009, intArrayOf(latest), 2, 8000)
                    logOutcome(obj)

                    if (obj.ok && obj.code == 0x2001 && obj.data != null) {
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
            log("拍照下载异常: ${e.javaClass.simpleName}: ${e.message ?: e.toString()}")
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
            if (cmdSocket != null) {
                probe("CloseSession", 0x1003, IntArray(0), 0, 1000)
            }
        } catch (_: Throwable) {}
        closeSocketsQuietly()
    }
}

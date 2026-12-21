package com.example.sonymonitor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SonyTransport {

    private var apiBase = ""
    @Volatile private var running = false
    private var liveViewSocket: Socket? = null

    suspend fun connect(host: String, port: Int) = withContext(Dispatchers.IO) {
        apiBase = "http://$host:$port/sony/camera"

        // 1. 检查相机是否在线
        val probe = postJson("""{"method":"getVersions","params":[],"id":1,"version":"1.0"}""")
        if (!probe.contains("result")) {
            throw IOException("相机无响应，请确认已开启遥控功能")
        }

        // 2. 启动遥控模式
        postJson("""{"method":"startRecMode","params":[],"id":2,"version":"1.0"}""")
        delay(600)

        // 3. 开启实时取景，拿到流地址
        val lv = postJson("""{"method":"startLiveview","params":[],"id":3,"version":"1.0"}""")
        val match = Regex("\"liveviewURL\"\\s*:\\s*\"([^\"]+)\"").find(lv)
        val liveViewUrl = match?.groupValues?.get(1)
            ?: throw IOException("相机未返回 liveviewURL，可能不支持实时取景: $lv")

        // 4. 连接实时取景 TCP 流
        val uri = URL(liveViewUrl)
        val sock = Socket().apply {
            connect(InetSocketAddress(uri.host, uri.port), 5000)
            tcpNoDelay = true
        }
        liveViewSocket = sock
        running = true
    }

    fun liveViewFrames(): Flow<ByteArray> = flow {
        val sock = liveViewSocket ?: throw IOException("未连接")
        val input = DataInputStream(BufferedInputStream(sock.getInputStream()))

        while (running) {
            val jpeg = readPacket(input)
            if (jpeg != null) {
                emit(jpeg)
            } else {
                delay(30)
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun readPacket(input: DataInputStream): ByteArray? {
        // Common Header 8 字节
        val common = ByteArray(8)
        input.readFully(common)

        // Payload Header 128 字节
        val header = ByteArray(128)
        input.readFully(header)

        val buf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val magic = buf.int
        if (magic != 0x24356879.toInt()) {
            return null
        }

        // JPEG 大小：3 字节大端
        val b1 = buf.get().toInt() and 0xFF
        val b2 = buf.get().toInt() and 0xFF
        val b3 = buf.get().toInt() and 0xFF
        val jpegSize = (b1 shl 16) or (b2 shl 8) or b3

        // Padding 大小：1 字节
        val paddingSize = buf.get().toInt() and 0xFF

        if (jpegSize <= 0 || jpegSize > 10 * 1024 * 1024) {
            throw IOException("JPEG 大小异常: $jpegSize")
        }

        val jpeg = ByteArray(jpegSize)
        input.readFully(jpeg)

        if (paddingSize > 0) {
            val skipBuf = ByteArray(paddingSize)
            input.readFully(skipBuf)
        }

        return jpeg
    }

    private fun postJson(body: String): String {
        val conn = (URL(apiBase).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(body.toByteArray()) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val resp = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        if (code !in 200..299) {
            throw IOException("HTTP $code: $resp")
        }
        return resp
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        running = false
        try {
            if (apiBase.isNotEmpty()) {
                postJson("""{"method":"stopLiveview","params":[],"id":99,"version":"1.0"}""")
            }
        } catch (_: Exception) {}
        try { liveViewSocket?.close() } catch (_: Exception) {}
        liveViewSocket = null
    }
}

package net.ankio.ledger.backup

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** 设备内回环的极简 HTTP 服务，供云备份测试使用；只处理单个连接、不支持 keep-alive。 */
internal data class FakeCloudResponse(
    val code: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
    /** 二进制响应（如 ZIP 下载）；非空时优先于 body。 */
    val bytes: ByteArray? = null,
)

internal class FakeCloudServer(
    private val handler: (String, String, Map<String, String>, ByteArray) -> FakeCloudResponse,
) : Closeable {
    private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort
    @Volatile private var running = true
    private val worker = thread(isDaemon = true, start = true) {
        while (running) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            runCatching { serve(client) }
        }
    }

    private fun serve(client: Socket) = client.use {
        val input = it.getInputStream().buffered()
        fun line(): String? {
            val text = StringBuilder()
            while (true) {
                val value = input.read()
                if (value < 0) return null
                if (value == '\n'.code) return text.toString().trimEnd('\r')
                text.append(value.toChar())
            }
        }
        val requestLine = line() ?: return@use
        val parts = requestLine.split(' ')
        if (parts.size < 2) return@use
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = line() ?: return@use
            if (header.isEmpty()) break
            val index = header.indexOf(':')
            if (index > 0) headers[header.substring(0, index).trim().lowercase()] = header.substring(index + 1).trim()
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val count = input.read(body, read, length - read)
            if (count < 0) break
            read += count
        }
        val response = handler(parts[0], parts[1], headers, body.copyOf(read))
        val text = response.bytes ?: response.body.toByteArray(Charsets.UTF_8)
        val output = it.getOutputStream()
        output.write("HTTP/1.1 ${response.code} ${reason(response.code)}\r\n".toByteArray())
        output.write("Content-Length: ${text.size}\r\n".toByteArray())
        response.headers.forEach { (key, value) -> output.write("$key: $value\r\n".toByteArray()) }
        output.write("Connection: close\r\n\r\n".toByteArray())
        output.write(text)
        output.flush()
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"
        204 -> "No Content"
        207 -> "Multi-Status"
        405 -> "Method Not Allowed"
        else -> "Status"
    }

    override fun close() {
        running = false
        runCatching { socket.close() }
        worker.join(1000)
    }
}

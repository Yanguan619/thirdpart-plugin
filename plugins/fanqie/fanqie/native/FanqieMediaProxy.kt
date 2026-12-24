package com.dsh.vbz.plugin.fanqie.native

import com.dsh.vbz.plugin.fanqie.protocol.FanqieCrypto
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale

/**
 * 进程内 127.0.0.1 回环媒体服务：只把已解密的音视频字节以 HTTP Range 提供给 Media3。
 *
 * 不写磁盘、不监听外网地址；每次发布新媒体会关闭上一个监听，内存中只保留当前一份。
 * 协议头与内容均由内存生成，不暴露给其他应用（随机 token 路径）。
 */
object FanqieMediaProxy {
    private data class Session(
        val server: ServerSocket,
        val token: String,
        val bytes: ByteArray,
        val contentType: String
    )

    @Volatile
    private var current: Session? = null

    @Synchronized
    fun publish(bytes: ByteArray, contentType: String): String {
        stopLocked()
        val token = FanqieCrypto.bytesToHex(FanqieCrypto.randomBytes(16))
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val session = Session(server, token, bytes, contentType)
        current = session
        Thread({ acceptLoop(session) }, "fanqie-media-proxy").apply {
            isDaemon = true
            start()
        }
        return "http://127.0.0.1:${server.localPort}/media/$token"
    }

    @Synchronized
    fun stop() {
        stopLocked()
    }

    private fun stopLocked() {
        val old = current ?: return
        current = null
        runCatching { old.server.close() }
    }

    private fun acceptLoop(session: Session) {
        while (!session.server.isClosed) {
            val socket = try {
                session.server.accept()
            } catch (_: Exception) {
                return
            }
            Thread({ handle(session, socket) }, "fanqie-media-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(session: Session, socket: Socket) {
        try {
            socket.soTimeout = 5_000
            val input = socket.getInputStream()
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val requestLine = lines.firstOrNull()?.split(" ") ?: return
            if (requestLine.size < 3) return
            val method = requestLine[0].uppercase(Locale.ROOT)
            val path = requestLine[1].substringBefore('?')
            if (path != "/media/${session.token}") {
                writeEmpty(socket, "404 Not Found")
                return
            }
            if (method != "GET" && method != "HEAD") {
                writeEmpty(socket, "405 Method Not Allowed")
                return
            }
            val rangeHeader = lines.drop(1)
                .firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()
            val total = session.bytes.size
            var start = 0
            var end = total - 1
            var partial = false
            if (rangeHeader != null) {
                val parsed = parseRange(rangeHeader, total)
                if (parsed == null) {
                    writeEmpty(socket, "416 Range Not Satisfiable", "Content-Range: bytes */$total\r\n")
                    return
                }
                start = parsed.first
                end = parsed.second
                partial = true
            }
            val length = if (total == 0) 0 else end - start + 1
            val out = socket.getOutputStream()
            val headers = buildString {
                append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                append("Content-Type: ${session.contentType}\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Length: $length\r\n")
                if (partial) append("Content-Range: bytes $start-$end/$total\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(headers.toByteArray(Charsets.US_ASCII))
            if (method == "GET" && length > 0) {
                out.write(session.bytes, start, length)
            }
            out.flush()
        } catch (_: SocketTimeoutException) {
            // 客户端提前断开或未发完请求，直接结束连接。
        } catch (_: Exception) {
            // 回环连接异常不影响播放器重试。
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readHead(input: InputStream): String? {
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < buf.size) {
            val b = input.read()
            if (b < 0) break
            buf[total++] = b.toByte()
            if (total >= 4 && buf[total - 4] == '\r'.code.toByte() && buf[total - 3] == '\n'.code.toByte() &&
                buf[total - 2] == '\r'.code.toByte() && buf[total - 1] == '\n'.code.toByte()
            ) {
                return String(buf, 0, total, Charsets.US_ASCII)
            }
        }
        return null
    }

    private fun parseRange(value: String, total: Int): Pair<Int, Int>? {
        if (total <= 0) return null
        val raw = value.removePrefix("bytes=").trim()
        if (raw.isEmpty() || raw.contains(',')) return null
        val dash = raw.indexOf('-')
        if (dash < 0) return null
        val startText = raw.substring(0, dash).trim()
        val endText = raw.substring(dash + 1).trim()
        return if (startText.isEmpty()) {
            val suffix = endText.toLongOrNull() ?: return null
            if (suffix <= 0) return null
            val start = maxOf(0L, total.toLong() - suffix).toInt()
            start to total - 1
        } else {
            val startLong = startText.toLongOrNull() ?: return null
            if (startLong < 0 || startLong >= total) return null
            val endLong = if (endText.isEmpty()) total - 1L else (endText.toLongOrNull() ?: return null)
            if (endLong < startLong) return null
            startLong.toInt() to minOf(endLong, total - 1L).toInt()
        }
    }

    private fun writeEmpty(socket: Socket, status: String, extraHeaders: String = "") {
        val out = socket.getOutputStream()
        out.write("HTTP/1.1 $status\r\n${extraHeaders}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
        out.flush()
    }
}

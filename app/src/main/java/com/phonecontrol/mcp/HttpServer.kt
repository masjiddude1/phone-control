package com.phonecontrol.mcp

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.Executors

/**
 * A deliberately tiny HTTP/1.1 server: one request per connection, supports
 * Content-Length and chunked request bodies. Good enough to sit behind a tunnel.
 */
class HttpServer(
    private val port: Int,
    private val handler: (Request) -> Response,
) {
    data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)
    data class Response(val status: Int, val contentType: String, val body: ByteArray, val extraHeaders: Map<String, String> = emptyMap()) {
        companion object {
            fun text(status: Int, s: String) = Response(status, "text/plain; charset=utf-8", s.toByteArray())
            fun json(status: Int, s: String) = Response(status, "application/json", s.toByteArray())
            fun empty(status: Int) = Response(status, "text/plain", ByteArray(0))
        }
    }

    @Volatile private var socket: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(4)

    fun start() {
        // Bind to localhost only: the tunnel (cloudflared / ngrok) runs on the phone
        // and forwards to 127.0.0.1, so nothing else on your Wi-Fi can reach it.
        val ss = ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))
        ss.reuseAddress = true
        socket = ss
        Thread({
            while (!ss.isClosed) {
                try {
                    val client = ss.accept()
                    pool.execute { serve(client) }
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                }
            }
        }, "http-accept").start()
    }

    fun stop() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    private fun serve(client: Socket) {
        client.use { s ->
            try {
                s.soTimeout = 60_000
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                val body = when {
                    headers["transfer-encoding"]?.contains("chunked", true) == true -> readChunked(input)
                    headers["content-length"] != null -> readFixed(input, headers["content-length"]!!.toInt())
                    else -> ByteArray(0)
                }
                if (body.size > 2_000_000) {
                    write(s, Response.text(413, "too large")); return
                }
                val path = parts[1].substringBefore('?')
                val resp = try {
                    handler(Request(parts[0].uppercase(), path, headers, body))
                } catch (e: Exception) {
                    Response.text(500, "error: ${e.message}")
                }
                write(s, resp)
            } catch (_: Exception) {
            }
        }
    }

    private fun write(s: Socket, r: Response) {
        val out = s.getOutputStream()
        val reason = when (r.status) {
            200 -> "OK"; 202 -> "Accepted"; 204 -> "No Content"; 400 -> "Bad Request"
            403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 413 -> "Payload Too Large"
            else -> "Status"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ${r.status} $reason\r\n")
        sb.append("Content-Type: ${r.contentType}\r\n")
        sb.append("Content-Length: ${r.body.size}\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in r.extraHeaders) sb.append("$k: $v\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray())
        out.write(r.body)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c == -1) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (c == '\n'.code) break
            if (c != '\r'.code) buf.write(c)
            if (buf.size() > 16_384) return null
        }
        return buf.toString("UTF-8")
    }

    private fun readFixed(input: InputStream, len: Int): ByteArray {
        val out = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(out, read, len - read)
            if (n < 0) break
            read += n
        }
        return out
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input) ?: break
            val size = sizeLine.substringBefore(';').trim().toInt(16)
            if (size == 0) { readLine(input); break }
            out.write(readFixed(input, size))
            readLine(input)
            if (out.size() > 2_000_000) break
        }
        return out.toByteArray()
    }
}

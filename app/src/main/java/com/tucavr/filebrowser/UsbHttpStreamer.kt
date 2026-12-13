package com.tucavr.filebrowser

import android.util.Log
import me.jahnen.libaums.core.fs.UsbFile
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Lightweight loopback HTTP/1.1 Range server that streams [UsbFile] bytes directly to the
 * native Rust/FFmpeg player over `http://127.0.0.1:<port>/usb/<token>/<filename>`.
 * Supports `HEAD`, `GET`, `Accept-Ranges: bytes`, and `206 Partial Content` for instant seeking.
 */
object UsbHttpStreamer {
    private const val TAG = "UsbHttpStreamer"
    private const val CHUNK_SIZE_BYTES = 256 * 1024

    private data class RegisteredFile(
        val file: UsbFile,
        val readLock: Any,
    )

    private val files = ConcurrentHashMap<String, RegisteredFile>()
    private val serverLock = Any()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null

    fun registerAndGetUrl(
        usbFile: UsbFile,
        readLock: Any,
    ): String {
        val port = ensureServerStarted()
        val token = UUID.randomUUID().toString().replace("-", "")
        files[token] = RegisteredFile(usbFile, readLock)
        val safeName =
            runCatching { URLEncoder.encode(usbFile.name, "UTF-8").replace("+", "%20") }
                .getOrDefault("media.bin")
        return "http://127.0.0.1:$port/usb/$token/$safeName"
    }

    fun clearAll() {
        files.clear()
    }

    private fun ensureServerStarted(): Int {
        synchronized(serverLock) {
            val existing = serverSocket
            if (existing != null && !existing.isClosed) {
                return existing.localPort
            }
            val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            val pool = Executors.newCachedThreadPool()
            workerPool = pool
            val thread =
                Thread {
                    while (!socket.isClosed) {
                        try {
                            val client = socket.accept()
                            pool.execute {
                                try {
                                    handleClient(client)
                                } catch (e: Exception) {
                                    // Normal when FFmpeg closes a range request early after probing/seeking.
                                    Log.d(TAG, "USB HTTP client closed: ${e.javaClass.simpleName}: ${e.message}")
                                }
                            }
                        } catch (_: Exception) {
                            if (socket.isClosed) break
                        }
                    }
                }.apply {
                    name = "UsbHttpStreamer-Accept"
                    isDaemon = true
                    start()
                }
            acceptThread = thread
            Log.i(TAG, "Started USB loopback HTTP streamer on 127.0.0.1:${socket.localPort}")
            return socket.localPort
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 15_000
            val reader = BufferedReader(InputStreamReader(client.getInputStream()))
            val out = client.getOutputStream()

            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1]

            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(":").trim()
                }
            }

            val segments = path.trimStart('/').split("/")
            val token = if (segments.size >= 2 && segments[0] == "usb") segments[1] else null
            val reg = token?.let { files[it] }
            if (reg == null) {
                writeSimpleStatus(out, "404 Not Found")
                return
            }

            val totalLength = reg.file.length
            var start = 0L
            var end = (totalLength - 1L).coerceAtLeast(0L)
            var isPartial = false

            if (rangeHeader != null && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
                val rangeSpec = rangeHeader.substringAfter("=").substringBefore(",").trim()
                val dashIdx = rangeSpec.indexOf('-')
                if (dashIdx >= 0) {
                    val startStr = rangeSpec.substring(0, dashIdx).trim()
                    val endStr = rangeSpec.substring(dashIdx + 1).trim()
                    if (startStr.isNotEmpty()) {
                        start = startStr.toLongOrNull() ?: 0L
                        end = if (endStr.isNotEmpty()) endStr.toLongOrNull() ?: (totalLength - 1L) else (totalLength - 1L)
                    } else if (endStr.isNotEmpty()) {
                        val suffix = endStr.toLongOrNull() ?: 0L
                        start = (totalLength - suffix).coerceAtLeast(0L)
                        end = (totalLength - 1L).coerceAtLeast(0L)
                    }
                    isPartial = true
                }
            }

            if (totalLength > 0 && (start < 0 || start >= totalLength)) {
                val headers =
                    buildString {
                        append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                        append("Content-Range: bytes */$totalLength\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                out.write(headers.toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }

            if (totalLength > 0 && end >= totalLength) {
                end = totalLength - 1L
            }

            val contentLength = if (totalLength == 0L) 0L else (end - start + 1L)
            val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
            val headerBytes =
                buildString {
                    append("$statusLine\r\n")
                    append("Content-Type: application/octet-stream\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Length: $contentLength\r\n")
                    if (isPartial) {
                        append("Content-Range: bytes $start-$end/$totalLength\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }.toByteArray(Charsets.US_ASCII)

            out.write(headerBytes)
            out.flush()

            if (method == "HEAD" || contentLength <= 0L) return

            val array = ByteArray(CHUNK_SIZE_BYTES)
            var pos = start
            var remaining = contentLength
            while (remaining > 0L) {
                val toRead = minOf(remaining, CHUNK_SIZE_BYTES.toLong()).toInt()
                val buf = ByteBuffer.wrap(array, 0, toRead)
                synchronized(reg.readLock) {
                    reg.file.read(pos, buf)
                }
                val bytesRead = buf.position()
                if (bytesRead <= 0) break
                out.write(array, 0, bytesRead)
                pos += bytesRead
                remaining -= bytesRead
            }
            out.flush()
        }
    }

    private fun writeSimpleStatus(
        out: OutputStream,
        status: String,
    ) {
        val resp = "HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(resp.toByteArray(Charsets.US_ASCII))
        out.flush()
    }
}

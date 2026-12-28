package com.tucavr.filebrowser

import android.os.SystemClock
import android.util.Log
import me.jahnen.libaums.core.fs.UsbFile
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight loopback HTTP/1.1 Range server that streams [UsbFile] bytes directly to the
 * native Rust/FFmpeg player over `http://127.0.0.1:<port>/usb/<token>/<filename>`.
 * Supports `HEAD`, `GET`, `Accept-Ranges: bytes`, `206 Partial Content`, pooled read-ahead
 * buffering, and transient USB read retries for smooth 8K SSD playback.
 */
object UsbHttpStreamer {
    private const val TAG = "UsbHttpStreamer"
    private const val CHUNK_SIZE_BYTES = 128 * 1024
    private const val READAHEAD_SLOTS = 3
    private const val MAX_READ_RETRIES = 3
    private const val SLOW_READ_WARN_MS = 1000L

    private data class RegisteredFile(
        val file: UsbFile,
        val readLock: Any,
    )

    private class StreamChunk(
        val data: ByteArray,
        val length: Int,
        val error: Throwable? = null,
    ) {
        companion object {
            val EOF = StreamChunk(ByteArray(0), 0)
        }
    }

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
            runCatching {
                client.tcpNoDelay = true
                client.sendBufferSize = CHUNK_SIZE_BYTES
            }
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

            if (contentLength <= CHUNK_SIZE_BYTES.toLong()) {
                streamDirect(reg, start, contentLength, out)
            } else {
                streamWithReadahead(reg, start, contentLength, out)
            }
            out.flush()
        }
    }

    private fun streamDirect(
        reg: RegisteredFile,
        start: Long,
        contentLength: Long,
        out: OutputStream,
    ) {
        val cancelled = AtomicBoolean(false)
        val array = ByteArray(contentLength.toInt())
        val bytesRead = readChunkWithRetry(reg, start, array, array.size, cancelled)
        if (bytesRead > 0) {
            out.write(array, 0, bytesRead)
        }
    }

    private fun streamWithReadahead(
        reg: RegisteredFile,
        start: Long,
        contentLength: Long,
        out: OutputStream,
    ) {
        val pool = workerPool
        if (pool == null || pool.isShutdown) {
            val cancelled = AtomicBoolean(false)
            val array = ByteArray(CHUNK_SIZE_BYTES)
            var pos = start
            var remaining = contentLength
            while (remaining > 0L) {
                val toRead = minOf(remaining, CHUNK_SIZE_BYTES.toLong()).toInt()
                val bytesRead = readChunkWithRetry(reg, pos, array, toRead, cancelled)
                if (bytesRead <= 0) break
                out.write(array, 0, bytesRead)
                pos += bytesRead
                remaining -= bytesRead
            }
            return
        }

        val cancelled = AtomicBoolean(false)
        val freeBuffers = ArrayBlockingQueue<ByteArray>(READAHEAD_SLOTS + 1)
        repeat(READAHEAD_SLOTS + 1) {
            freeBuffers.offer(ByteArray(CHUNK_SIZE_BYTES))
        }
        val readyQueue = ArrayBlockingQueue<StreamChunk>(READAHEAD_SLOTS + 1)

        pool.execute {
            var pos = start
            var remaining = contentLength
            try {
                while (remaining > 0L && !cancelled.get()) {
                    val buf = freeBuffers.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    if (cancelled.get()) break
                    val toRead = minOf(remaining, CHUNK_SIZE_BYTES.toLong()).toInt()
                    val bytesRead = readChunkWithRetry(reg, pos, buf, toRead, cancelled)
                    if (bytesRead <= 0) {
                        readyQueue.offer(StreamChunk.EOF, 500, TimeUnit.MILLISECONDS)
                        return@execute
                    }
                    pos += bytesRead
                    remaining -= bytesRead
                    val chunk = StreamChunk(buf, bytesRead)
                    while (!cancelled.get()) {
                        if (readyQueue.offer(chunk, 200, TimeUnit.MILLISECONDS)) break
                    }
                }
                if (!cancelled.get()) {
                    readyQueue.offer(StreamChunk.EOF, 500, TimeUnit.MILLISECONDS)
                }
            } catch (t: Throwable) {
                if (!cancelled.get()) {
                    readyQueue.offer(StreamChunk(ByteArray(0), 0, t), 500, TimeUnit.MILLISECONDS)
                }
            }
        }

        try {
            while (true) {
                val chunk = readyQueue.take()
                if (chunk.error != null) throw chunk.error
                if (chunk === StreamChunk.EOF || chunk.length <= 0) break
                try {
                    out.write(chunk.data, 0, chunk.length)
                } finally {
                    freeBuffers.offer(chunk.data)
                }
            }
        } finally {
            cancelled.set(true)
            readyQueue.clear()
            freeBuffers.offer(ByteArray(0))
        }
    }

    private fun readChunkWithRetry(
        reg: RegisteredFile,
        pos: Long,
        array: ByteArray,
        toRead: Int,
        cancelled: AtomicBoolean,
    ): Int {
        var lastError: IOException? = null
        for (attempt in 1..MAX_READ_RETRIES) {
            if (cancelled.get()) return 0
            val t0 = SystemClock.elapsedRealtime()
            try {
                val buf = ByteBuffer.wrap(array, 0, toRead)
                synchronized(reg.readLock) {
                    reg.file.read(pos, buf)
                }
                val elapsed = SystemClock.elapsedRealtime() - t0
                if (elapsed >= SLOW_READ_WARN_MS) {
                    UsbOtgManager.debugLog(
                        "USB slow read: file='${reg.file.name}' pos=$pos bytes=${buf.position()} took=${elapsed}ms",
                    )
                }
                return buf.position()
            } catch (e: IOException) {
                lastError = e
                val elapsed = SystemClock.elapsedRealtime() - t0
                Log.w(TAG, "USB read attempt $attempt/$MAX_READ_RETRIES failed at pos=$pos (${elapsed}ms): ${e.message}")
                if (attempt == 1 || attempt == MAX_READ_RETRIES) {
                    UsbOtgManager.debugLog(
                        "USB read FAIL attempt=$attempt/$MAX_READ_RETRIES file='${reg.file.name}' pos=$pos took=${elapsed}ms err=${e.message}",
                    )
                }
                if (cancelled.get() || attempt >= MAX_READ_RETRIES) break
                runCatching { Thread.sleep(150L * attempt) }
            }
        }
        throw lastError ?: IOException("USB read failed at pos=$pos")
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

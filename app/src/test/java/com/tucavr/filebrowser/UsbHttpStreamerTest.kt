package com.tucavr.filebrowser

import me.jahnen.libaums.core.fs.AbstractUsbFile
import me.jahnen.libaums.core.fs.UsbFile
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer

class UsbHttpStreamerTest {
    private class InMemoryUsbFile(
        override var name: String,
        private val data: ByteArray,
    ) : AbstractUsbFile() {
        override val isDirectory: Boolean = false
        override val isRoot: Boolean = false
        override val parent: UsbFile? = null
        override var length: Long = data.size.toLong()

        override fun createdAt(): Long = 0L

        override fun lastModified(): Long = 0L

        override fun lastAccessed(): Long = 0L

        override fun list(): Array<String> = emptyArray()

        override fun listFiles(): Array<UsbFile> = emptyArray()

        override fun read(
            offset: Long,
            destination: ByteBuffer,
        ) {
            val start = offset.toInt()
            val count = minOf(destination.remaining(), data.size - start)
            if (count > 0) {
                destination.put(data, start, count)
            }
        }

        override fun write(
            offset: Long,
            source: ByteBuffer,
        ) = Unit

        override fun flush() = Unit

        override fun close() = Unit

        override fun createDirectory(name: String): UsbFile = throw UnsupportedOperationException()

        override fun createFile(name: String): UsbFile = throw UnsupportedOperationException()

        override fun moveTo(destination: UsbFile) = throw UnsupportedOperationException()

        override fun delete() = throw UnsupportedOperationException()
    }

    @After
    fun tearDown() {
        UsbHttpStreamer.clearAll()
    }

    @Test
    fun `streams full file and 206 partial byte ranges accurately over loopback HTTP`() {
        val payload = ByteArray(1024) { idx -> (idx * 31 + 7).toByte() }
        val fakeFile = InMemoryUsbFile("test_vr180.mp4", payload)
        val urlStr = UsbHttpStreamer.registerAndGetUrl(fakeFile, Any())

        // 1. HEAD request returns 200 with Content-Length and Accept-Ranges
        val headConn = (URL(urlStr).openConnection() as HttpURLConnection).apply { requestMethod = "HEAD" }
        assertEquals(200, headConn.responseCode)
        assertEquals("bytes", headConn.getHeaderField("Accept-Ranges"))
        assertEquals(1024L, headConn.contentLengthLong)
        headConn.disconnect()

        // 2. Full GET returns all 1024 bytes identically
        val fullConn = (URL(urlStr).openConnection() as HttpURLConnection).apply { requestMethod = "GET" }
        assertEquals(200, fullConn.responseCode)
        val fullBytes = fullConn.inputStream.readBytes()
        assertArrayEquals(payload, fullBytes)
        fullConn.disconnect()

        // 3. Range GET (bytes=100-249) returns 206 Partial Content with exact slice
        val rangeConn =
            (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=100-249")
            }
        assertEquals(206, rangeConn.responseCode)
        assertEquals("bytes 100-249/1024", rangeConn.getHeaderField("Content-Range"))
        val rangeBytes = rangeConn.inputStream.readBytes()
        assertArrayEquals(payload.copyOfRange(100, 250), rangeBytes)
        rangeConn.disconnect()

        // 4. Out-of-bounds range returns 416
        val oobConn =
            (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=5000-6000")
            }
        assertEquals(416, oobConn.responseCode)
        oobConn.disconnect()
    }
}

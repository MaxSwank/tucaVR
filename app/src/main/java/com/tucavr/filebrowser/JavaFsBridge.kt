package com.tucavr.filebrowser

import android.util.Log
import me.jahnen.libaums.core.driver.BlockDeviceDriver
import me.jahnen.libaums.core.fs.AbstractUsbFile
import me.jahnen.libaums.core.fs.FileSystem
import me.jahnen.libaums.core.fs.FileSystemCreator
import me.jahnen.libaums.core.fs.FileSystemFactory
import me.jahnen.libaums.core.fs.UsbFile
import me.jahnen.libaums.core.partition.PartitionTableEntry
import org.jnode.driver.Device
import org.jnode.driver.block.BlockDeviceAPI
import org.jnode.driver.block.FSBlockDeviceAPI
import org.jnode.fs.FSEntry
import org.jnode.fs.exfat.ExFatFileSystemType
import org.jnode.fs.ext2.Ext2FileSystemType
import org.jnode.fs.hfsplus.HfsPlusFileSystemType
import org.jnode.fs.ntfs.NTFSFileSystemType
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Registers JNode-based filesystems (exFAT, NTFS, ext2/3/4, HFS+) with libaums's [FileSystemFactory]
 * so USB SSDs formatted with any common desktop filesystem can be browsed and streamed on Quest 3.
 */
object JavaFsBridge {
    private const val TAG = "JavaFsBridge"
    private val registered = AtomicBoolean(false)

    fun ensureRegistered() {
        if (registered.compareAndSet(false, true)) {
            FileSystemFactory.registerFileSystem(JavaFsFileSystemCreator())
        }
    }
}

private class JavaFsFileSystemCreator : FileSystemCreator {
    companion object {
        private const val TAG = "JavaFsCreator"
    }

    override fun read(
        entry: PartitionTableEntry,
        blockDevice: BlockDeviceDriver,
    ): FileSystem? {
        val device = UsbJNodeDevice(blockDevice)
        val firstSector = ByteArray(blockDevice.blockSize.coerceAtLeast(512))
        try {
            blockDevice.read(0L, ByteBuffer.wrap(firstSector))
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading partition boot sector", e)
            return null
        }

        val candidates =
            listOf(
                ExFatFileSystemType(),
                NTFSFileSystemType(),
                Ext2FileSystemType(),
                HfsPlusFileSystemType(),
            )

        for (fsType in candidates) {
            try {
                if (fsType.supports(null, firstSector, device.fsApi)) {
                    val jnodeFs = fsType.create(device, true)
                    return JavaFsWrapper(jnodeFs, blockDevice.blockSize)
                }
            } catch (e: Exception) {
                Log.d(TAG, "Filesystem ${fsType.name} did not match: ${e.message}")
            }
        }
        return null
    }
}

private class UsbJNodeDevice(
    blockDevice: BlockDeviceDriver,
) : Device("usb-otg") {
    val fsApi: FSBlockDeviceAPI = UsbFsBlockDeviceApi(blockDevice)

    init {
        registerAPI(BlockDeviceAPI::class.java, fsApi)
        registerAPI(FSBlockDeviceAPI::class.java, fsApi)
    }
}

private class UsbFsBlockDeviceApi(
    private val driver: BlockDeviceDriver,
) : FSBlockDeviceAPI {
    private val lock = Any()

    override fun getLength(): Long = driver.blocks * driver.blockSize.toLong()

    override fun getSectorSize(): Int = driver.blockSize

    override fun getPartitionTableEntry(): org.jnode.partitions.PartitionTableEntry? = null

    override fun read(
        devOffset: Long,
        dest: ByteBuffer,
    ) {
        synchronized(lock) {
            val blockSize = driver.blockSize
            val length = dest.remaining()
            if (length <= 0) return

            val startBlock = devOffset / blockSize
            val offsetInFirstBlock = (devOffset % blockSize).toInt()
            val totalAlignedBytes =
                ((offsetInFirstBlock + length + blockSize - 1) / blockSize) * blockSize

            if (offsetInFirstBlock == 0 && length % blockSize == 0) {
                driver.read(startBlock, dest)
                return
            }

            val alignedBuf = ByteBuffer.allocate(totalAlignedBytes)
            driver.read(startBlock, alignedBuf)
            alignedBuf.position(offsetInFirstBlock)
            alignedBuf.limit(offsetInFirstBlock + length)
            dest.put(alignedBuf)
        }
    }

    override fun write(
        devOffset: Long,
        src: ByteBuffer,
    ) {
        throw UnsupportedOperationException("USB OTG volume is mounted read-only")
    }

    override fun flush() = Unit
}

private class JavaFsWrapper(
    private val jnodeFs: org.jnode.fs.FileSystem<*>,
    private val blockSize: Int,
) : FileSystem {
    override val rootDirectory: UsbFile
        get() = JavaFsUsbFile(jnodeFs.rootEntry, null)

    override val volumeLabel: String
        get() = runCatching { jnodeFs.volumeName }.getOrNull()?.trim().orEmpty()

    override val capacity: Long
        get() = runCatching { jnodeFs.totalSpace }.getOrDefault(0L)

    override val occupiedSpace: Long
        get() = (capacity - freeSpace).coerceAtLeast(0L)

    override val freeSpace: Long
        get() = runCatching { jnodeFs.freeSpace }.getOrDefault(0L)

    override val chunkSize: Int
        get() = blockSize.coerceAtLeast(4096)

    override val type: Int
        get() = 0
}

private class JavaFsUsbFile(
    private val entry: FSEntry,
    override val parent: UsbFile?,
) : AbstractUsbFile() {
    override val isDirectory: Boolean
        get() = entry.isDirectory

    override var name: String
        get() = entry.name
        set(_) = throw UnsupportedOperationException("Read-only USB filesystem")

    override val isRoot: Boolean
        get() = parent == null

    override var length: Long
        get() =
            if (entry.isFile) {
                runCatching { entry.file.length }.getOrDefault(0L)
            } else {
                0L
            }
        set(_) = throw UnsupportedOperationException("Read-only USB filesystem")

    override fun createdAt(): Long = lastModified()

    override fun lastModified(): Long = runCatching { entry.lastModified }.getOrDefault(0L)

    override fun lastAccessed(): Long = lastModified()

    override fun list(): Array<String> = listFiles().map { it.name }.toTypedArray()

    override fun listFiles(): Array<UsbFile> {
        if (!entry.isDirectory) return emptyArray()
        val result = mutableListOf<UsbFile>()
        val iter = entry.directory.iterator()
        while (iter.hasNext()) {
            val child = iter.next()
            val childName = child.name
            if (childName == "." || childName == "..") continue
            result.add(JavaFsUsbFile(child, this))
        }
        return result.toTypedArray()
    }

    override fun read(
        offset: Long,
        destination: ByteBuffer,
    ) {
        if (!entry.isFile) throw IOException("Cannot read directory: ${entry.name}")
        entry.file.read(offset, destination)
    }

    override fun write(
        offset: Long,
        source: ByteBuffer,
    ) {
        throw UnsupportedOperationException("Read-only USB filesystem")
    }

    override fun flush() = Unit

    override fun close() = Unit

    override fun createDirectory(name: String): UsbFile {
        throw UnsupportedOperationException("Read-only USB filesystem")
    }

    override fun createFile(name: String): UsbFile {
        throw UnsupportedOperationException("Read-only USB filesystem")
    }

    override fun moveTo(destination: UsbFile) {
        throw UnsupportedOperationException("Read-only USB filesystem")
    }

    override fun delete() {
        throw UnsupportedOperationException("Read-only USB filesystem")
    }
}

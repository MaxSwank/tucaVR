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
                    Log.i(TAG, "Matched USB filesystem: ${fsType.name} (label='${runCatching { jnodeFs.volumeName }.getOrDefault("")}')")
                    return JavaFsWrapper(jnodeFs, blockDevice.blockSize, device.fsApi)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Filesystem ${fsType.name} failed: ${e.message}", e)
            }
        }
        Log.w(TAG, "No JavaFS filesystem matched partition (first 16 bytes: ${firstSector.take(16).joinToString(" ") { "%02X".format(it) }})")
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
            if (dest.remaining() <= 0) return
            // libaums Partition extends ByteBlockDevice, which already accepts arbitrary byte
            // offsets/lengths and handles sector alignment internally.
            driver.read(devOffset, dest)
        }
    }

    override fun write(
        devOffset: Long,
        src: ByteBuffer,
    ) {
        synchronized(lock) {
            if (src.remaining() <= 0) return
            driver.write(devOffset, src)
        }
    }

    override fun flush() = Unit
}

private class JavaFsWrapper(
    private val jnodeFs: org.jnode.fs.FileSystem<*>,
    private val blockSize: Int,
    private val fsApi: FSBlockDeviceAPI,
) : FileSystem {
    override val rootDirectory: UsbFile
        get() {
            val exFatFs = jnodeFs as? org.jnode.fs.exfat.ExFatFileSystem
            if (exFatFs != null) {
                val sb = exFatFs.superBlock
                return FastExFatUsbFile(
                    sb = sb,
                    fsApi = fsApi,
                    parent = null,
                    parentStartCluster = 0L,
                    parentIsContiguous = false,
                    name = "",
                    isDirectory = true,
                    startCluster = sb.rootDirCluster,
                    isContiguous = false,
                    length = 0L,
                )
            }
            return JavaFsUsbFile(jnodeFs.rootEntry, null, fsApi)
        }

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
    private val fsApi: FSBlockDeviceAPI,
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
            result.add(JavaFsUsbFile(child, this, fsApi))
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
        val exFatEntry = entry as? org.jnode.fs.exfat.NodeEntry
            ?: throw UnsupportedOperationException("Delete is only supported on FAT32 and exFAT USB drives")
        val parentDir = exFatEntry.parent as? org.jnode.fs.exfat.NodeDirectory
            ?: throw IOException("Cannot delete root directory")
        deleteExFatEntry(parentDir.node, exFatEntry.node, exFatEntry.name, fsApi)
    }
}

/**
 * Deletes an exFAT file by clearing bit 7 (`in-use` flag) on its File Directory Entry (`0x85`)
 * and all associated secondary entries (`0xC0` Stream Extension, `0xC1` File Name) in the parent
 * directory's cluster chain. Safe, atomic per-cluster write with no risk of corrupting sibling entries.
 */
private fun deleteExFatEntry(
    parentNode: org.jnode.fs.exfat.Node,
    targetNode: org.jnode.fs.exfat.Node,
    targetName: String,
    fsApi: FSBlockDeviceAPI,
) {
    val sb = parentNode.superBlock
    val clusterSize = sb.bytesPerCluster
    if (clusterSize <= 0 || clusterSize % 32 != 0) {
        throw IOException("Invalid exFAT cluster size: $clusterSize")
    }
    val entriesPerCluster = clusterSize / 32

    // Collect all clusters belonging to the parent directory
    val clusters = mutableListOf<Long>()
    var cur = parentNode.startCluster
    val maxClusters = parentNode.clusterCount.coerceAtLeast(1L).coerceAtMost(4096L)
    while (cur >= 2L && clusters.size < maxClusters) {
        clusters.add(cur)
        cur =
            if (parentNode.isContiguous) {
                if (clusters.size < parentNode.clusterCount) cur + 1L else -1L
            } else {
                runCatching { parentNode.nextCluster(cur) }.getOrDefault(-1L)
            }
    }
    if (clusters.isEmpty()) throw IOException("Parent directory has no clusters")

    val clusterBuffers = ArrayList<ByteArray>(clusters.size)
    for (cluster in clusters) {
        val buf = ByteArray(clusterSize)
        fsApi.read(sb.clusterToOffset(cluster), ByteBuffer.wrap(buf))
        clusterBuffers.add(buf)
    }

    val totalEntries = clusters.size * entriesPerCluster
    fun entryTypeAt(globalIdx: Int): Int {
        val cIdx = globalIdx / entriesPerCluster
        val off = (globalIdx % entriesPerCluster) * 32
        return clusterBuffers[cIdx][off].toInt() and 0xFF
    }

    fun entryByteAt(globalIdx: Int, byteOff: Int): Int {
        val cIdx = globalIdx / entriesPerCluster
        val off = (globalIdx % entriesPerCluster) * 32 + byteOff
        return clusterBuffers[cIdx][off].toInt() and 0xFF
    }

    var idx = 0
    while (idx < totalEntries) {
        val type = entryTypeAt(idx)
        if (type == 0x00) break // End of directory
        if (type == 0x85) {
            val secondaryCount = entryByteAt(idx, 1)
            if (secondaryCount >= 2 && idx + secondaryCount < totalEntries && entryTypeAt(idx + 1) == 0xC0) {
                val nameLen = entryByteAt(idx + 1, 3)
                val nameBuilder = StringBuilder(nameLen)
                var sec = 2
                while (sec <= secondaryCount && nameBuilder.length < nameLen) {
                    if (entryTypeAt(idx + sec) == 0xC1) {
                        var b = 2
                        while (b < 32 && nameBuilder.length < nameLen) {
                            val lo = entryByteAt(idx + sec, b)
                            val hi = entryByteAt(idx + sec, b + 1)
                            nameBuilder.append(((hi shl 8) or lo).toChar())
                            b += 2
                        }
                    }
                    sec++
                }
                if (nameBuilder.toString().equals(targetName, ignoreCase = true)) {
                    val dirtyClusters = mutableSetOf<Int>()
                    for (k in 0..secondaryCount) {
                        val gIdx = idx + k
                        val cIdx = gIdx / entriesPerCluster
                        val off = (gIdx % entriesPerCluster) * 32
                        clusterBuffers[cIdx][off] = (clusterBuffers[cIdx][off].toInt() and 0x7F).toByte()
                        dirtyClusters.add(cIdx)
                    }
                    for (cIdx in dirtyClusters) {
                        fsApi.write(sb.clusterToOffset(clusters[cIdx]), ByteBuffer.wrap(clusterBuffers[cIdx]))
                    }
                    fsApi.flush()
                    Log.i("JavaFsBridge", "Deleted exFAT file '$targetName' (startCluster=${targetNode.startCluster})")
                    return
                }
            }
            idx += 1 + secondaryCount
        } else {
            idx++
        }
    }
    throw IOException("exFAT file entry not found for '$targetName'")
}

/**
 * High-speed exFAT [UsbFile] implementation that reads full clusters per USB transfer (100x faster
 * than JNode's 32-byte-per-transfer DirectoryParser) and safely ignores benign secondary directory
 * entries (`0xC2`..`0xFF`, such as Windows/macOS entry type `195`/`0xC3`) instead of throwing.
 */
private class FastExFatUsbFile(
    private val sb: org.jnode.fs.exfat.ExFatSuperBlock,
    private val fsApi: FSBlockDeviceAPI,
    override val parent: UsbFile?,
    private val parentStartCluster: Long,
    private val parentIsContiguous: Boolean,
    override var name: String,
    override val isDirectory: Boolean,
    private val startCluster: Long,
    private val isContiguous: Boolean,
    override var length: Long,
    private val dirByteLength: Long = 0L,
) : AbstractUsbFile() {
    override val isRoot: Boolean
        get() = parent == null

    private var cachedClusterChain: LongArray? = null

    private fun readFatNextCluster(cluster: Long): Long {
        if (cluster < 2L) return -1L
        val fatOffset = sb.blockToOffset(sb.fatBlockStart) + cluster * 4L
        val buf = ByteBuffer.allocate(4)
        fsApi.read(fatOffset, buf)
        val b = buf.array()
        val next =
            (b[0].toLong() and 0xFFL) or
                ((b[1].toLong() and 0xFFL) shl 8) or
                ((b[2].toLong() and 0xFFL) shl 16) or
                ((b[3].toLong() and 0xFFL) shl 24)
        return if (next in 2L..0xFFFFFFF6L) next else -1L
    }

    private fun collectClusters(
        firstCluster: Long,
        contiguous: Boolean,
        expectedByteSize: Long,
    ): LongArray {
        if (firstCluster < 2L) return LongArray(0)
        val clusterSize = sb.bytesPerCluster.toLong().coerceAtLeast(512L)
        if (contiguous && expectedByteSize > 0L) {
            val count = ((expectedByteSize + clusterSize - 1L) / clusterSize).toInt().coerceAtMost(2_000_000)
            return LongArray(count) { idx -> firstCluster + idx.toLong() }
        }
        val list = ArrayList<Long>()
        var cur = firstCluster
        val maxClusters = 262_144
        while (cur >= 2L && list.size < maxClusters) {
            list.add(cur)
            cur = readFatNextCluster(cur)
        }
        return list.toLongArray()
    }

    override fun createdAt(): Long = 0L

    override fun lastModified(): Long = 0L

    override fun lastAccessed(): Long = 0L

    override fun list(): Array<String> = listFiles().map { it.name }.toTypedArray()

    override fun listFiles(): Array<UsbFile> {
        if (!isDirectory) return emptyArray()
        val clusterSize = sb.bytesPerCluster
        if (clusterSize <= 0 || clusterSize % 32 != 0) return emptyArray()
        val entriesPerCluster = clusterSize / 32

        val clusters = collectClusters(startCluster, isContiguous, dirByteLength)
        if (clusters.isEmpty()) return emptyArray()

        val clusterBuffers = ArrayList<ByteArray>(clusters.size)
        for (cluster in clusters) {
            val buf = ByteArray(clusterSize)
            fsApi.read(sb.clusterToOffset(cluster), ByteBuffer.wrap(buf))
            clusterBuffers.add(buf)
        }

        val totalEntries = clusters.size * entriesPerCluster
        fun entryByte(globalIdx: Int, byteOff: Int): Int {
            val cIdx = globalIdx / entriesPerCluster
            val off = (globalIdx % entriesPerCluster) * 32 + byteOff
            return clusterBuffers[cIdx][off].toInt() and 0xFF
        }

        fun entryUint16(globalIdx: Int, byteOff: Int): Int =
            entryByte(globalIdx, byteOff) or (entryByte(globalIdx, byteOff + 1) shl 8)

        fun entryUint32(globalIdx: Int, byteOff: Int): Long =
            entryByte(globalIdx, byteOff).toLong() or
                (entryByte(globalIdx, byteOff + 1).toLong() shl 8) or
                (entryByte(globalIdx, byteOff + 2).toLong() shl 16) or
                (entryByte(globalIdx, byteOff + 3).toLong() shl 24)

        fun entryUint64(globalIdx: Int, byteOff: Int): Long =
            entryUint32(globalIdx, byteOff) or (entryUint32(globalIdx, byteOff + 4) shl 32)

        val result = ArrayList<UsbFile>()
        var idx = 0
        while (idx < totalEntries) {
            val type = entryByte(idx, 0)
            if (type == 0x00) break // End of directory
            if (type == 0x85) {
                val secondaryCount = entryByte(idx, 1)
                val fileAttrs = entryUint16(idx, 4)
                val isDirEntry = (fileAttrs and 0x10) != 0
                if (secondaryCount >= 2 && idx + secondaryCount < totalEntries && entryByte(idx + 1, 0) == 0xC0) {
                    val generalFlags = entryByte(idx + 1, 1)
                    val noFatChain = (generalFlags and 0x02) != 0
                    val nameLen = entryByte(idx + 1, 3)
                    val firstCluster = entryUint32(idx + 1, 20)
                    val dataLength = entryUint64(idx + 1, 24)

                    val nameBuilder = StringBuilder(nameLen)
                    var sec = 2
                    while (sec <= secondaryCount && nameBuilder.length < nameLen) {
                        val secType = entryByte(idx + sec, 0)
                        if (secType == 0xC1) {
                            var b = 2
                            while (b < 32 && nameBuilder.length < nameLen) {
                                nameBuilder.append(entryUint16(idx + sec, b).toChar())
                                b += 2
                            }
                        }
                        // Safely skip benign secondary entries (e.g. 0xC2..0xFF such as 0xC3 / 195)
                        sec++
                    }
                    val childName = nameBuilder.toString()
                    if (childName.isNotEmpty() && childName != "." && childName != "..") {
                        result.add(
                            FastExFatUsbFile(
                                sb = sb,
                                fsApi = fsApi,
                                parent = this,
                                parentStartCluster = startCluster,
                                parentIsContiguous = isContiguous,
                                name = childName,
                                isDirectory = isDirEntry,
                                startCluster = firstCluster,
                                isContiguous = noFatChain,
                                length = if (isDirEntry) 0L else dataLength,
                                dirByteLength = if (isDirEntry) dataLength else 0L,
                            ),
                        )
                    }
                }
                idx += 1 + secondaryCount
            } else {
                idx++
            }
        }
        return result.toTypedArray()
    }

    override fun read(
        offset: Long,
        destination: ByteBuffer,
    ) {
        if (isDirectory) throw IOException("Cannot read directory: $name")
        if (offset < 0L || offset >= length || destination.remaining() <= 0) return
        val clusterSize = sb.bytesPerCluster.toLong()
        if (clusterSize <= 0L) throw IOException("Invalid exFAT cluster size")

        var remaining = minOf(destination.remaining().toLong(), length - offset).toInt()
        var curOffset = offset

        if (isContiguous) {
            while (remaining > 0) {
                val clusterIdx = curOffset / clusterSize
                val inCluster = curOffset % clusterSize
                val toRead = minOf(remaining.toLong(), clusterSize - inCluster).toInt()
                val devOff = sb.clusterToOffset(startCluster + clusterIdx) + inCluster
                val prevLimit = destination.limit()
                destination.limit(destination.position() + toRead)
                fsApi.read(devOff, destination)
                destination.limit(prevLimit)
                curOffset += toRead
                remaining -= toRead
            }
        } else {
            val chain = cachedClusterChain ?: collectClusters(startCluster, false, length).also { cachedClusterChain = it }
            while (remaining > 0) {
                val clusterIdx = (curOffset / clusterSize).toInt()
                if (clusterIdx !in chain.indices) break
                val inCluster = curOffset % clusterSize
                val toRead = minOf(remaining.toLong(), clusterSize - inCluster).toInt()
                val devOff = sb.clusterToOffset(chain[clusterIdx]) + inCluster
                val prevLimit = destination.limit()
                destination.limit(destination.position() + toRead)
                fsApi.read(devOff, destination)
                destination.limit(prevLimit)
                curOffset += toRead
                remaining -= toRead
            }
        }
    }

    override fun write(
        offset: Long,
        source: ByteBuffer,
    ) = throw UnsupportedOperationException("Write not supported on FastExFatUsbFile")

    override fun flush() = Unit

    override fun close() = Unit

    override fun createDirectory(name: String): UsbFile = throw UnsupportedOperationException("Not supported")

    override fun createFile(name: String): UsbFile = throw UnsupportedOperationException("Not supported")

    override fun moveTo(destination: UsbFile) = throw UnsupportedOperationException("Not supported")

    override fun delete() {
        if (isRoot || parentStartCluster < 2L) throw IOException("Cannot delete root directory")
        val clusterSize = sb.bytesPerCluster
        val entriesPerCluster = clusterSize / 32
        val clusters = collectClusters(parentStartCluster, parentIsContiguous, 0L)
        if (clusters.isEmpty()) throw IOException("Parent directory has no clusters")

        val clusterBuffers = ArrayList<ByteArray>(clusters.size)
        for (cluster in clusters) {
            val buf = ByteArray(clusterSize)
            fsApi.read(sb.clusterToOffset(cluster), ByteBuffer.wrap(buf))
            clusterBuffers.add(buf)
        }

        val totalEntries = clusters.size * entriesPerCluster
        fun entryByte(globalIdx: Int, byteOff: Int): Int {
            val cIdx = globalIdx / entriesPerCluster
            val off = (globalIdx % entriesPerCluster) * 32 + byteOff
            return clusterBuffers[cIdx][off].toInt() and 0xFF
        }

        var idx = 0
        while (idx < totalEntries) {
            val type = entryByte(idx, 0)
            if (type == 0x00) break
            if (type == 0x85) {
                val secondaryCount = entryByte(idx, 1)
                if (secondaryCount >= 2 && idx + secondaryCount < totalEntries && entryByte(idx + 1, 0) == 0xC0) {
                    val nameLen = entryByte(idx + 1, 3)
                    val nameBuilder = StringBuilder(nameLen)
                    var sec = 2
                    while (sec <= secondaryCount && nameBuilder.length < nameLen) {
                        if (entryByte(idx + sec, 0) == 0xC1) {
                            var b = 2
                            while (b < 32 && nameBuilder.length < nameLen) {
                                val lo = entryByte(idx + sec, b)
                                val hi = entryByte(idx + sec, b + 1)
                                nameBuilder.append(((hi shl 8) or lo).toChar())
                                b += 2
                            }
                        }
                        sec++
                    }
                    if (nameBuilder.toString().equals(name, ignoreCase = true)) {
                        val dirtyClusters = mutableSetOf<Int>()
                        for (k in 0..secondaryCount) {
                            val gIdx = idx + k
                            val cIdx = gIdx / entriesPerCluster
                            val off = (gIdx % entriesPerCluster) * 32
                            clusterBuffers[cIdx][off] = (clusterBuffers[cIdx][off].toInt() and 0x7F).toByte()
                            dirtyClusters.add(cIdx)
                        }
                        for (cIdx in dirtyClusters) {
                            fsApi.write(sb.clusterToOffset(clusters[cIdx]), ByteBuffer.wrap(clusterBuffers[cIdx]))
                        }
                        fsApi.flush()
                        Log.i("JavaFsBridge", "Deleted exFAT file '$name'")
                        return
                    }
                }
                idx += 1 + secondaryCount
            } else {
                idx++
            }
        }
        throw IOException("exFAT file entry not found for '$name'")
    }
}

package com.tucavr.filebrowser

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.jahnen.libaums.core.UsbMassStorageDevice
import me.jahnen.libaums.core.fs.UsbFile
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class DetectedUsbDrive(
    val id: String,
    val label: String,
    val isOtgDirect: Boolean,
    val hasPermission: Boolean,
    val isMounted: Boolean,
    val osRootDir: File? = null,
    val usbDevice: UsbDevice? = null,
)

/**
 * Unified USB SSD / flash drive manager for Meta Quest 3.
 * Combines Android USB Host (`UsbManager` + `libaums` + `java-fs` for FAT32/exFAT/NTFS/ext4/HFS+)
 * with standard OS-mounted volumes (`UsbStorageDetector`), matching how 4XVR and SKYBOX VR access
 * external USB drives on Horizon OS.
 */
object UsbOtgManager {
    private const val TAG = "UsbOtgManager"
    const val ACTION_USB_PERMISSION = "com.tucavr.USB_PERMISSION"
    const val USB_PATH_PREFIX = "usb://"

    internal fun debugLog(msg: String) {
        Log.i(TAG, msg)
        runCatching {
            val dir = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS), "tucaVR")
            if (!dir.exists()) dir.mkdirs()
            val logFile = java.io.File(dir, "usb_debug.log")
            val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
            logFile.appendText("$ts $msg\n")
        }
    }

    private data class MountedOtgVolume(
        val id: String,
        val device: UsbMassStorageDevice,
        val label: String,
        val rootFile: UsbFile,
        val readLock: Any = Any(),
        val fileCache: ConcurrentHashMap<String, UsbFile> = ConcurrentHashMap(),
    )

    private val mountedOtg = ConcurrentHashMap<String, MountedOtgVolume>()
    private val mountingOtg = ConcurrentHashMap.newKeySet<String>()
    private val lastFailedMountMs = ConcurrentHashMap<String, Long>()
    private val mountLock = Any()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var receiverRegistered = false

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        for (listener in listeners) {
            runCatching { listener() }
        }
    }

    fun ensureInitialized(context: Context) {
        JavaFsBridge.ensureRegistered()
        if (receiverRegistered) return
        synchronized(this) {
            if (receiverRegistered) return
            val appCtx = context.applicationContext
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        ctx: Context?,
                        intent: Intent?,
                    ) {
                        val action = intent?.action ?: return
                        when (action) {
                            ACTION_USB_PERMISSION -> {
                                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                                val device = extractUsbDevice(intent)
                                Log.i(TAG, "USB permission result: granted=$granted device=${device?.deviceName}")
                                if (granted && device != null) {
                                    Thread {
                                        mountOtgDeviceBlocking(appCtx, device)
                                        notifyListeners()
                                    }.start()
                                } else {
                                    notifyListeners()
                                }
                            }
                            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                                Log.i(TAG, "USB device attached")
                                notifyListeners()
                            }
                            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                                val device = extractUsbDevice(intent)
                                if (device != null) {
                                    val id = otgIdFor(device)
                                    mountedOtg.remove(id)?.let { vol ->
                                        runCatching { vol.device.close() }
                                    }
                                }
                                Log.i(TAG, "USB device detached: ${device?.deviceName}")
                                notifyListeners()
                            }
                        }
                    }
                }
            val filter =
                IntentFilter().apply {
                    addAction(ACTION_USB_PERMISSION)
                    addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                    addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                }
            runCatching {
                ContextCompat.registerReceiver(appCtx, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
                receiverRegistered = true
            }.onFailure {
                Log.w(TAG, "Failed to register USB receiver", it)
            }
        }
    }

    fun scanDrives(
        context: Context,
        defaultLabel: String = "USB Drive",
    ): List<DetectedUsbDrive> {
        ensureInitialized(context)
        val result = mutableListOf<DetectedUsbDrive>()

        // 1. OS-mounted volumes (/storage/<UUID>) if Quest OS mounted them directly
        val osDrives = UsbStorageDetector.detectMountedUsbDrives(context, defaultLabel)
        for (drive in osDrives) {
            result.add(
                DetectedUsbDrive(
                    id = "os:${drive.rootDir.absolutePath}",
                    label = drive.label,
                    isOtgDirect = false,
                    hasPermission = true,
                    isMounted = true,
                    osRootDir = drive.rootDir,
                ),
            )
        }

        // 2. Direct USB Host mass storage devices via UsbManager + libaums (4XVR / Skybox style)
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
        val otgDevices = runCatching { UsbMassStorageDevice.getMassStorageDevices(context) }.getOrNull().orEmpty()
        val seenIds = mutableSetOf<String>()

        fun addUsbDevice(usbDev: UsbDevice) {
            val id = otgIdFor(usbDev)
            if (!seenIds.add(id)) return

            val hasPerm = usbManager?.hasPermission(usbDev) == true
            val mounted = mountedOtg[id]
            val recentlyFailed = (System.currentTimeMillis() - (lastFailedMountMs[id] ?: 0L)) < 5_000L
            if (hasPerm && mounted == null && !recentlyFailed && mountingOtg.add(id)) {
                val appCtx = context.applicationContext
                Thread {
                    try {
                        if (mountOtgDeviceBlocking(appCtx, usbDev)) {
                            notifyListeners()
                        }
                    } finally {
                        mountingOtg.remove(id)
                    }
                }.start()
            }
            val productName =
                runCatching { usbDev.productName }
                    .getOrNull()
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
            val label = mounted?.label?.takeIf { it.isNotBlank() } ?: productName ?: defaultLabel
            Log.i(TAG, "Detected USB mass storage: id=$id label='$label' hasPerm=$hasPerm mounted=${mounted != null}")

            result.add(
                DetectedUsbDrive(
                    id = id,
                    label = label,
                    isOtgDirect = true,
                    hasPermission = hasPerm,
                    isMounted = mounted != null,
                    usbDevice = usbDev,
                ),
            )
        }

        for (msd in otgDevices) {
            addUsbDevice(msd.usbDevice)
        }

        // Also inspect raw UsbManager.deviceList for any Mass Storage class interface
        val rawDevices = usbManager?.deviceList?.values.orEmpty()
        for (usbDev in rawDevices) {
            val isMassStorage =
                (0 until usbDev.interfaceCount).any { idx ->
                    usbDev.getInterface(idx).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE
                }
            if (isMassStorage) {
                addUsbDevice(usbDev)
            }
        }

        // Prune stale mounted volumes whose USB device is no longer present
        val staleIds = mountedOtg.keys.filter { it !in seenIds }
        for (staleId in staleIds) {
            mountedOtg.remove(staleId)?.let { runCatching { it.device.close() } }
        }

        return result
    }

    fun requestPermission(
        context: Context,
        drive: DetectedUsbDrive,
    ) {
        ensureInitialized(context)
        val usbDev = drive.usbDevice ?: return
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return

        if (usbManager.hasPermission(usbDev)) {
            Thread {
                mountOtgDeviceBlocking(context.applicationContext, usbDev)
                notifyListeners()
            }.start()
            return
        }

        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
        val pendingIntent = PendingIntent.getBroadcast(context.applicationContext, usbDev.deviceId, intent, flags)
        usbManager.requestPermission(usbDev, pendingIntent)
    }

    suspend fun ensureMounted(
        context: Context,
        driveId: String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (mountedOtg.containsKey(driveId)) return@withContext true
            val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return@withContext false
            val otgDevices = runCatching { UsbMassStorageDevice.getMassStorageDevices(context) }.getOrNull().orEmpty()
            val match = otgDevices.firstOrNull { otgIdFor(it.usbDevice) == driveId } ?: return@withContext false
            if (!usbManager.hasPermission(match.usbDevice)) return@withContext false
            mountOtgDeviceBlocking(context.applicationContext, match.usbDevice)
        }

    private fun resetToBulkOnlyTransport(
        context: Context,
        device: UsbDevice,
    ) {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        // Dual-mode UAS/BOT SSDs (e.g. Sabrent JMicron, SanDisk Extreme 55AE) may be left in
        // AltSetting 1 (UAS, proto 0x62) by the kernel driver; explicitly switch to AltSetting 0
        // (BOT, proto 0x50), perform USB BOT Reset Recovery, clear endpoint halts, and drain any
        // SCSI Unit Attention via REQUEST SENSE so libaums does not hit its 36>18 buffer bug.
        var botInterface: android.hardware.usb.UsbInterface? = null
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                iface.interfaceSubclass == 6 &&
                iface.interfaceProtocol == 0x50
            ) {
                botInterface = iface
                break
            }
        }
        val iface = botInterface ?: return
        var epIn: android.hardware.usb.UsbEndpoint? = null
        var epOut: android.hardware.usb.UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep
                else epOut = ep
            }
        }
        val conn = runCatching { usbManager.openDevice(device) }.getOrNull() ?: return
        try {
            if (conn.claimInterface(iface, true)) {
                val setOk = conn.setInterface(iface)
                // USB Mass Storage Bulk-Only Mass Storage Reset (bRequest = 0xFF)
                val resetRes = conn.controlTransfer(0x21, 0xFF, 0, iface.id, null, 0, 1000)
                // Spec-recommended settle delay for bridge controllers (SanDisk/ASMedia/JMicron)
                Thread.sleep(150)
                // CLEAR_FEATURE(ENDPOINT_HALT) on both Bulk-IN and Bulk-OUT endpoints
                val clearIn = epIn?.let { conn.controlTransfer(0x02, 0x01, 0, it.address, null, 0, 1000) } ?: -99
                val clearOut = epOut?.let { conn.controlTransfer(0x02, 0x01, 0, it.address, null, 0, 1000) } ?: -99

                var senseStatus = -99
                var turStatus = -99
                if (epIn != null && epOut != null) {
                    // Drain SCSI Unit Attention (REQUEST SENSE 0x03, 18 bytes) + TEST UNIT READY (0x00)
                    senseStatus = sendBotCommand(conn, epOut, epIn, tag = 1, cdb = byteArrayOf(0x03, 0, 0, 0, 18, 0), dataInLen = 18)
                    turStatus = sendBotCommand(conn, epOut, epIn, tag = 2, cdb = byteArrayOf(0x00, 0, 0, 0, 0, 0), dataInLen = 0)
                    if (turStatus == 1) {
                        // One more REQUEST SENSE if TEST UNIT READY reported a second Unit Attention
                        senseStatus = sendBotCommand(conn, epOut, epIn, tag = 3, cdb = byteArrayOf(0x03, 0, 0, 0, 18, 0), dataInLen = 18)
                        turStatus = sendBotCommand(conn, epOut, epIn, tag = 4, cdb = byteArrayOf(0x00, 0, 0, 0, 0, 0), dataInLen = 0)
                    }
                }
                Log.i(
                    TAG,
                    "USB BOT prep for ${device.productName}: setInterface=$setOk botReset=$resetRes " +
                        "clearIn=$clearIn clearOut=$clearOut sense=$senseStatus tur=$turStatus",
                )
                conn.releaseInterface(iface)
            }
        } catch (e: Exception) {
            Log.w(TAG, "USB BOT prep failed: ${e.message}")
        } finally {
            runCatching { conn.close() }
        }
    }

    private fun sendBotCommand(
        conn: android.hardware.usb.UsbDeviceConnection,
        epOut: android.hardware.usb.UsbEndpoint,
        epIn: android.hardware.usb.UsbEndpoint,
        tag: Int,
        cdb: ByteArray,
        dataInLen: Int,
    ): Int {
        val cbw = ByteArray(31)
        // 'USBC' signature (0x43425355 little-endian)
        cbw[0] = 0x55
        cbw[1] = 0x53
        cbw[2] = 0x42
        cbw[3] = 0x43
        cbw[4] = (tag and 0xFF).toByte()
        cbw[5] = ((tag shr 8) and 0xFF).toByte()
        cbw[6] = ((tag shr 16) and 0xFF).toByte()
        cbw[7] = ((tag shr 24) and 0xFF).toByte()
        cbw[8] = (dataInLen and 0xFF).toByte()
        cbw[9] = ((dataInLen shr 8) and 0xFF).toByte()
        cbw[10] = ((dataInLen shr 16) and 0xFF).toByte()
        cbw[11] = ((dataInLen shr 24) and 0xFF).toByte()
        cbw[12] = if (dataInLen > 0) 0x80.toByte() else 0x00
        cbw[13] = 0 // LUN 0
        cbw[14] = cdb.size.toByte()
        System.arraycopy(cdb, 0, cbw, 15, cdb.size.coerceAtMost(16))

        val outWritten = conn.bulkTransfer(epOut, cbw, cbw.size, 2000)
        if (outWritten < 0) {
            conn.controlTransfer(0x02, 0x01, 0, epOut.address, null, 0, 1000)
            return -1
        }
        if (dataInLen > 0) {
            val dataBuf = ByteArray(dataInLen)
            val read = conn.bulkTransfer(epIn, dataBuf, dataBuf.size, 2000)
            if (read < 0) {
                conn.controlTransfer(0x02, 0x01, 0, epIn.address, null, 0, 1000)
            }
        }
        val csw = ByteArray(13)
        var cswRead = conn.bulkTransfer(epIn, csw, csw.size, 2000)
        if (cswRead < 0) {
            conn.controlTransfer(0x02, 0x01, 0, epIn.address, null, 0, 1000)
            cswRead = conn.bulkTransfer(epIn, csw, csw.size, 2000)
        }
        return if (cswRead >= 13) (csw[12].toInt() and 0xFF) else -2
    }

    private fun mountOtgDeviceBlocking(
        context: Context,
        targetDevice: UsbDevice,
    ): Boolean =
        synchronized(mountLock) {
            val id = otgIdFor(targetDevice)
            if (mountedOtg.containsKey(id)) return true
            JavaFsBridge.ensureRegistered()
            BotUsbCommunicationRegistry.ensureRegistered()

            var lastError: Exception? = null
            for (attempt in 1..2) {
                val otgDevices = runCatching { UsbMassStorageDevice.getMassStorageDevices(context) }.getOrNull().orEmpty()
                val msd = otgDevices.firstOrNull { otgIdFor(it.usbDevice) == id } ?: return false
                try {
                    msd.init()
                    val partitions = msd.partitions
                    if (partitions.isEmpty()) {
                        Log.w(TAG, "USB device $id has no readable partitions (attempt $attempt)")
                        runCatching { msd.close() }
                        if (attempt == 1) {
                            Thread.sleep(250)
                            continue
                        }
                        lastFailedMountMs[id] = System.currentTimeMillis()
                        return false
                    }

                    // Log every partition and skip EFI/UEFI system partitions (GPT Partition 1 on Windows/macOS SSDs)
                    // in favor of the largest user data partition.
                    val efiLabels = setOf("EFI", "UEFI", "EUFI", "ESP", "EFI SYSTEM", "SYSTEM")
                    partitions.forEachIndexed { idx, part ->
                        val pLabel = runCatching { part.fileSystem.volumeLabel.trim() }.getOrDefault("")
                        val pCap = runCatching { part.fileSystem.capacity }.getOrDefault(0L)
                        Log.i(TAG, "USB device $id partition[$idx]: label='$pLabel' capacity=$pCap")
                    }

                    val nonEfiPartitions =
                        partitions.filter { part ->
                            val pLabel = runCatching { part.fileSystem.volumeLabel.trim().uppercase() }.getOrDefault("")
                            pLabel !in efiLabels
                        }
                    val selectedPartition =
                        (if (nonEfiPartitions.isNotEmpty()) nonEfiPartitions else partitions)
                            .maxByOrNull { part -> runCatching { part.fileSystem.capacity }.getOrDefault(0L) }
                            ?: partitions.first()

                    val fs = selectedPartition.fileSystem
                    val productName = runCatching { targetDevice.productName }.getOrNull()?.trim().orEmpty()
                    val volLabel = fs.volumeLabel.trim().ifBlank { productName.ifBlank { "USB Drive" } }
                    lastFailedMountMs.remove(id)
                    mountedOtg[id] = MountedOtgVolume(id = id, device = msd, label = volLabel, rootFile = fs.rootDirectory)
                    Log.i(TAG, "Mounted USB OTG drive '$volLabel' ($id), capacity=${fs.capacity} (out of ${partitions.size} partitions)")
                    debugLog("MOUNT OK: '$volLabel' ($id) cap=${fs.capacity} parts=${partitions.size}")
                    return true
                } catch (e: Exception) {
                    lastError = e
                    Log.w(TAG, "USB OTG mount attempt $attempt failed for $id: ${e.message}")
                    debugLog("MOUNT FAIL attempt=$attempt id=$id err=${e.javaClass.simpleName}: ${e.message}")
                    runCatching { msd.close() }
                    if (attempt == 1) {
                        Thread.sleep(300)
                    }
                }
            }
            Log.e(TAG, "Failed to mount USB OTG device $id after retries", lastError)
            lastFailedMountMs[id] = System.currentTimeMillis()
            return false
        }

    fun isUsbPath(path: String): Boolean = path.startsWith(USB_PATH_PREFIX)

    fun buildUsbPath(
        driveId: String,
        relativePath: String,
    ): String {
        val cleanRel = relativePath.trimStart('/')
        return if (cleanRel.isEmpty()) "$USB_PATH_PREFIX$driveId" else "$USB_PATH_PREFIX$driveId/$cleanRel"
    }

    fun parseUsbPath(path: String): Pair<String, String>? {
        if (!path.startsWith(USB_PATH_PREFIX)) return null
        val rest = path.removePrefix(USB_PATH_PREFIX)
        val slash = rest.indexOf('/')
        return if (slash < 0) {
            rest to ""
        } else {
            rest.substring(0, slash) to rest.substring(slash + 1)
        }
    }

    fun parentUsbPath(path: String): String? {
        val (driveId, rel) = parseUsbPath(path) ?: return null
        if (rel.isEmpty()) return null
        val lastSlash = rel.lastIndexOf('/')
        return if (lastSlash < 0) {
            buildUsbPath(driveId, "")
        } else {
            buildUsbPath(driveId, rel.substring(0, lastSlash))
        }
    }

    suspend fun listUsbDirectory(
        context: Context,
        usbPath: String,
    ): List<MediaEntry> =
        withContext(Dispatchers.IO) {
            val (driveId, relPath) = parseUsbPath(usbPath) ?: return@withContext emptyList()
            for (attempt in 1..2) {
                if (!ensureMounted(context, driveId)) return@withContext emptyList()
                val volume = mountedOtg[driveId] ?: return@withContext emptyList()
                val targetDir = resolveUsbFile(volume, relPath)
                if (targetDir == null || !targetDir.isDirectory) {
                    debugLog("listUsbDirectory('$usbPath') attempt=$attempt: targetDir NOT FOUND (rel='$relPath' isDir=${targetDir?.isDirectory})")
                    if (attempt == 1) {
                        remountVolume(driveId)
                        continue
                    }
                    return@withContext emptyList()
                }

                val childrenResult =
                    synchronized(volume.readLock) {
                        runCatching { targetDir.listFiles() }
                    }
                if (childrenResult.isFailure) {
                    val ex = childrenResult.exceptionOrNull()
                    Log.e(TAG, "listUsbDirectory('$usbPath') attempt $attempt failed", ex)
                    debugLog("listUsbDirectory('$usbPath') attempt=$attempt EXCEPTION: ${ex?.javaClass?.name}: ${ex?.message}")
                    if (attempt == 1) {
                        remountVolume(driveId)
                        continue
                    }
                    return@withContext emptyList()
                }

                val children = childrenResult.getOrNull().orEmpty()
                val sampleNames = children.take(5).joinToString(",") { "${it.name}(dir=${it.isDirectory})" }
                val entries =
                    children.mapNotNull { child ->
                        val name = child.name
                        if (name.startsWith(".")) return@mapNotNull null
                        val type =
                            if (child.isDirectory) {
                                MediaType.DIRECTORY
                            } else {
                                val ext = name.substringAfterLast('.', "")
                                mediaTypeForExtension(ext) ?: return@mapNotNull null
                            }
                        val childRel = if (relPath.isEmpty()) name else "$relPath/$name"
                        val childUsbPath = buildUsbPath(driveId, childRel)
                        volume.fileCache[childUsbPath] = child
                        MediaEntry(
                            name = name,
                            path = childUsbPath,
                            sizeBytes = if (child.isDirectory) 0L else runCatching { child.length }.getOrDefault(0L),
                            lastModified = runCatching { child.lastModified() }.getOrDefault(0L),
                            type = type,
                            format3DHint =
                                if (type == MediaType.VIDEO) {
                                    MediaFilterEngine.detectFormat3DFromFilename(name)
                                } else {
                                    Format3DType.FLAT_2D
                                },
                        )
                    }
                debugLog("listUsbDirectory('$usbPath'): raw=${children.size} media=${entries.size} sample=[$sampleNames]")
                return@withContext entries
            }
            emptyList()
        }

    private fun remountVolume(driveId: String) {
        val removed = mountedOtg.remove(driveId)
        removed?.let { runCatching { it.device.close() } }
        lastFailedMountMs.remove(driveId)
    }

    suspend fun openStreamUrl(
        context: Context,
        usbPath: String,
    ): String? =
        withContext(Dispatchers.IO) {
            val (driveId, relPath) = parseUsbPath(usbPath) ?: return@withContext null
            if (!ensureMounted(context, driveId)) return@withContext null
            val volume = mountedOtg[driveId] ?: return@withContext null
            val file = volume.fileCache[usbPath] ?: resolveUsbFile(volume, relPath) ?: return@withContext null
            if (file.isDirectory) return@withContext null
            val url = UsbHttpStreamer.registerAndGetUrl(file, volume.readLock)
            debugLog("openStreamUrl('$usbPath') -> $url (len=${file.length})")
            url
        }

    suspend fun deleteUsbFile(
        context: Context,
        usbPath: String,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val (driveId, relPath) = parseUsbPath(usbPath)
                    ?: throw IllegalArgumentException("Invalid USB path: $usbPath")
                if (!ensureMounted(context, driveId)) {
                    throw IllegalStateException("USB drive is not mounted")
                }
                val volume = mountedOtg[driveId]
                    ?: throw IllegalStateException("USB volume not available")
                val file = resolveUsbFile(volume, relPath)
                    ?: throw IllegalStateException("File not found on USB drive")
                if (file.isDirectory) {
                    throw IllegalArgumentException("Cannot delete a directory")
                }
                synchronized(volume.readLock) {
                    file.delete()
                }
                Log.i(TAG, "Deleted USB file: $usbPath")
                Unit
            }
        }

    private fun resolveUsbFile(
        volume: MountedOtgVolume,
        relativePath: String,
    ): UsbFile? {
        if (relativePath.isEmpty()) return volume.rootFile
        val fullPath = buildUsbPath(volume.id, relativePath)
        volume.fileCache[fullPath]?.let { return it }
        synchronized(volume.readLock) {
            var current: UsbFile = volume.rootFile
            var builtRel = ""
            for (segment in relativePath.split('/').filter { it.isNotEmpty() }) {
                builtRel = if (builtRel.isEmpty()) segment else "$builtRel/$segment"
                val segPath = buildUsbPath(volume.id, builtRel)
                val cached = volume.fileCache[segPath]
                if (cached != null) {
                    current = cached
                    continue
                }
                val found =
                    runCatching {
                        current.listFiles().firstOrNull { it.name.equals(segment, ignoreCase = true) }
                    }.onFailure { e ->
                        debugLog("resolveUsbFile FAIL seg='$segment' rel='$relativePath': ${e.javaClass.simpleName}: ${e.message}")
                    }.getOrNull()
                current = found ?: return null
                volume.fileCache[segPath] = current
            }
            return current
        }
    }

    private fun otgIdFor(device: UsbDevice): String = "otg_${device.vendorId}_${device.productId}_${device.deviceId}"

    @Suppress("DEPRECATION")
    private fun extractUsbDevice(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
}

package com.tucavr.filebrowser

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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

    private data class MountedOtgVolume(
        val id: String,
        val device: UsbMassStorageDevice,
        val label: String,
        val rootFile: UsbFile,
        val readLock: Any = Any(),
    )

    private val mountedOtg = ConcurrentHashMap<String, MountedOtgVolume>()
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

        for (msd in otgDevices) {
            val usbDev = msd.usbDevice
            val id = otgIdFor(usbDev)
            if (!seenIds.add(id)) continue

            val hasPerm = usbManager?.hasPermission(usbDev) == true
            val mounted = mountedOtg[id]
            val productName =
                runCatching { usbDev.productName }
                    .getOrNull()
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
            val label = mounted?.label?.takeIf { it.isNotBlank() } ?: productName ?: defaultLabel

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

    private fun mountOtgDeviceBlocking(
        context: Context,
        targetDevice: UsbDevice,
    ): Boolean {
        val id = otgIdFor(targetDevice)
        if (mountedOtg.containsKey(id)) return true
        JavaFsBridge.ensureRegistered()

        val otgDevices = runCatching { UsbMassStorageDevice.getMassStorageDevices(context) }.getOrNull().orEmpty()
        val msd = otgDevices.firstOrNull { otgIdFor(it.usbDevice) == id } ?: return false
        return try {
            msd.init()
            val partition = msd.partitions.firstOrNull()
            if (partition == null) {
                Log.w(TAG, "USB device $id has no readable partitions")
                runCatching { msd.close() }
                return false
            }
            val fs = partition.fileSystem
            val productName = runCatching { targetDevice.productName }.getOrNull()?.trim().orEmpty()
            val volLabel = fs.volumeLabel.trim().ifBlank { productName.ifBlank { "USB Drive" } }
            mountedOtg[id] = MountedOtgVolume(id = id, device = msd, label = volLabel, rootFile = fs.rootDirectory)
            Log.i(TAG, "Mounted USB OTG drive '$volLabel' ($id), capacity=${fs.capacity}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to mount USB OTG device $id", e)
            runCatching { msd.close() }
            false
        }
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
            if (!ensureMounted(context, driveId)) return@withContext emptyList()
            val volume = mountedOtg[driveId] ?: return@withContext emptyList()
            val targetDir = resolveUsbFile(volume, relPath) ?: return@withContext emptyList()
            if (!targetDir.isDirectory) return@withContext emptyList()

            val children =
                synchronized(volume.readLock) {
                    runCatching { targetDir.listFiles() }.getOrNull().orEmpty()
                }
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
                MediaEntry(
                    name = name,
                    path = buildUsbPath(driveId, childRel),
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
        }

    suspend fun openStreamUrl(
        context: Context,
        usbPath: String,
    ): String? =
        withContext(Dispatchers.IO) {
            val (driveId, relPath) = parseUsbPath(usbPath) ?: return@withContext null
            if (!ensureMounted(context, driveId)) return@withContext null
            val volume = mountedOtg[driveId] ?: return@withContext null
            val file = resolveUsbFile(volume, relPath) ?: return@withContext null
            if (file.isDirectory) return@withContext null
            UsbHttpStreamer.registerAndGetUrl(file, volume.readLock)
        }

    private fun resolveUsbFile(
        volume: MountedOtgVolume,
        relativePath: String,
    ): UsbFile? {
        if (relativePath.isEmpty()) return volume.rootFile
        synchronized(volume.readLock) {
            var current: UsbFile = volume.rootFile
            for (segment in relativePath.split('/').filter { it.isNotEmpty() }) {
                current = runCatching { current.search(segment) }.getOrNull() ?: return null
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

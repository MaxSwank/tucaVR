package com.tucavr.filebrowser

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import java.io.File

data class UsbStorageVolume(
    val label: String,
    val rootDir: File,
)

/**
 * Detects mounted removable USB storage volumes (USB SSDs, flash drives) on Meta Quest / Android.
 * Uses [StorageManager.getStorageVolumes] as the primary source and supplements it with a
 * filesystem mount scan under `/storage` in case a volume is mounted without the removable flag.
 */
object UsbStorageDetector {
    private val IGNORED_STORAGE_NAMES = setOf("emulated", "self", "knox-emulated")

    fun detectMountedUsbDrives(
        context: Context,
        defaultLabel: String = "USB Drive",
    ): List<UsbStorageVolume> {
        val primaryDir = Environment.getExternalStorageDirectory()
        val primaryCanonical = canonicalOrAbsolute(primaryDir)
        val discovered = linkedMapOf<String, UsbStorageVolume>()

        // 1. Primary detection via Android StorageManager
        val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
        val volumes = storageManager?.storageVolumes.orEmpty()
        for (volume in volumes) {
            if (!volume.isRemovable || volume.isPrimary) continue
            if (volume.state != Environment.MEDIA_MOUNTED) continue
            val dir = resolveVolumeDirectory(volume) ?: continue
            if (!isReadableMount(dir)) continue
            val key = canonicalOrAbsolute(dir)
            if (key == primaryCanonical) continue
            val rawLabel =
                runCatching { volume.getDescription(context) }.getOrNull()?.trim().orEmpty()
            val label = rawLabel.ifBlank { dir.name.ifBlank { defaultLabel } }
            discovered.putIfAbsent(key, UsbStorageVolume(label = label, rootDir = dir))
        }

        // 2. Fallback scan of /storage/<UUID> for USB SSDs mounted outside StorageManager flags
        val storageRoot = File("/storage")
        val fallbackDirs =
            storageRoot
                .listFiles()
                ?.filter { child -> isExternalStorageCandidate(child, primaryCanonical) }
                .orEmpty()

        for (dir in fallbackDirs) {
            val key = canonicalOrAbsolute(dir)
            if (!discovered.containsKey(key)) {
                val label = dir.name.ifBlank { defaultLabel }
                discovered[key] = UsbStorageVolume(label = label, rootDir = dir)
            }
        }

        return discovered.values.sortedBy { it.label.lowercase() }
    }

    internal fun isExternalStorageCandidate(
        dir: File,
        primaryCanonicalPath: String,
    ): Boolean {
        if (!isReadableMount(dir)) return false
        if (dir.name.lowercase() in IGNORED_STORAGE_NAMES) return false
        if (canonicalOrAbsolute(dir) == primaryCanonicalPath) return false
        return true
    }

    private fun isReadableMount(dir: File): Boolean =
        dir.exists() && dir.isDirectory && dir.canRead() && dir.listFiles() != null

    private fun resolveVolumeDirectory(volume: StorageVolume): File? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            volume.directory?.let { return it }
        }
        return runCatching {
            val getPath = StorageVolume::class.java.getMethod("getPath")
            (getPath.invoke(volume) as? String)?.takeIf { it.isNotBlank() }?.let(::File)
        }.getOrNull()
    }

    private fun canonicalOrAbsolute(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
}

package com.tucavr.history

import android.content.Context
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Named color grading preset that can be saved from the Color & Picture modal and applied to any
 * video. Stored in `/sdcard/Documents/tucaVR/color_presets.json` so presets survive APK reinstalls.
 */
data class ColorPreset(
    val name: String,
    val brightness: Float,
    val contrast: Float,
    val saturation: Float,
    val shadows: Float,
    val tintHue: Float,
    val tintStrength: Float,
)

class ColorPresetStore(
    private val file: File,
) {
    constructor(context: Context) : this(resolvePersistentFile(context))

    @Synchronized
    fun list(): List<ColorPreset> {
        if (!file.exists()) return emptyList()
        return try {
            val raw = file.readText()
            if (raw.isBlank()) return emptyList()
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "").trim()
                    if (name.isEmpty()) continue
                    add(
                        ColorPreset(
                            name = name,
                            brightness = obj.optDouble("brightness", 0.0).toFloat(),
                            contrast = obj.optDouble("contrast", 1.0).toFloat(),
                            saturation = obj.optDouble("saturation", 1.0).toFloat(),
                            shadows = obj.optDouble("shadows", 0.0).toFloat(),
                            tintHue = obj.optDouble("tintHue", 0.0).toFloat(),
                            tintStrength = obj.optDouble("tintStrength", 0.0).toFloat(),
                        ),
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Saves [preset] (overwriting any existing preset with the same name, case-insensitively) and
     * returns the updated list.
     */
    @Synchronized
    fun save(preset: ColorPreset): List<ColorPreset> {
        val trimmedName = preset.name.trim()
        if (trimmedName.isEmpty()) return list()
        val normalized = preset.copy(name = trimmedName)
        val updated =
            list()
                .filterNot { it.name.equals(trimmedName, ignoreCase = true) }
                .toMutableList()
                .apply { add(0, normalized) }
        writeAll(updated)
        return updated
    }

    /**
     * Deletes the preset matching [name] (case-insensitive) and returns the updated list.
     */
    @Synchronized
    fun delete(name: String): List<ColorPreset> {
        val updated = list().filterNot { it.name.equals(name.trim(), ignoreCase = true) }
        writeAll(updated)
        return updated
    }

    private fun writeAll(presets: List<ColorPreset>) {
        try {
            file.parentFile?.mkdirs()
            val arr = JSONArray()
            for (p in presets) {
                arr.put(
                    JSONObject()
                        .put("name", p.name)
                        .put("brightness", p.brightness.toDouble())
                        .put("contrast", p.contrast.toDouble())
                        .put("saturation", p.saturation.toDouble())
                        .put("shadows", p.shadows.toDouble())
                        .put("tintHue", p.tintHue.toDouble())
                        .put("tintStrength", p.tintStrength.toDouble()),
                )
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(arr.toString(2))
            if (!tmp.renameTo(file)) {
                file.writeText(arr.toString(2))
                tmp.delete()
            }
        } catch (_: Exception) {
            // Non-fatal: ignore storage write error so playback is never disrupted.
        }
    }

    companion object {
        private const val FILE_NAME = "color_presets.json"

        private fun resolvePersistentFile(context: Context): File {
            val sharedDir =
                try {
                    val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                    File(docs, "tucaVR").apply { mkdirs() }
                } catch (_: Throwable) {
                    null
                }
            if (sharedDir != null && sharedDir.exists() && sharedDir.canWrite()) {
                return File(sharedDir, FILE_NAME)
            }
            return File(context.filesDir, FILE_NAME)
        }
    }
}

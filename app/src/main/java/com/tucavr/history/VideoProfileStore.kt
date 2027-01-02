package com.tucavr.history

import android.content.Context
import android.os.Environment
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

data class VideoProfile(
    val videoKey: String,
    val title: String,
    val lastPlayedMs: Long,
    val durationMs: Long,
    val screenFormat: Int? = null,
    val playbackSpeed: Float = 1.0f,
    val brightness: Float = 0.0f,
    val contrast: Float = 1.0f,
    val saturation: Float = 1.0f,
    val shadows: Float = 0.0f,
    val colorTintHue: Float = 0.0f,
    val colorTintStrength: Float = 0.0f,
    val hasCustomColor: Boolean = false,
    val passthroughEnabled: Boolean? = null,
    val passthroughMaskMode: Int? = null,
    val chromaKeyColor: Int? = null,
    val chromaKeySimilarity: Float? = null,
    val chromaKeySmoothness: Float? = null,
    val chromaKeyMinSaturation: Float? = null,
    val chromaKeyLumaWeight: Float? = null,
    val chromaKeyDespill: Float? = null,
    val updatedAtMs: Long,
)

/**
 * Per-video JSON profile store (`<filesDir>/video_profiles/<sha256>.json`).
 * Persists each video's `lastPlayedMs` ("last played" timestamp), `screenFormat`, `playbackSpeed`,
 * and metadata so opening or skipping to any video (Local, USB SSD, SMB, FTP, SFTP, NFS, WebDAV,
 * HTTP) immediately resumes where it left off with its saved screen format and speed.
 */
class VideoProfileStore(
    private val profilesDir: File,
    private val legacyDir: File? = null,
    private val writeExecutor: ExecutorService? = null,
) {
    private val cache = ConcurrentHashMap<String, VideoProfile>()

    constructor(context: Context) : this(
        profilesDir = resolvePersistentProfilesDir(context),
        legacyDir = File(context.filesDir, "video_profiles"),
        writeExecutor =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "VideoProfileStore-IO").apply { isDaemon = true }
            },
    )

    init {
        val migrateTask = {
            migrateLegacyProfilesIfNeeded()
            migratePathKeyedProfilesToFilenameKeys()
        }
        if (writeExecutor != null) {
            writeExecutor.execute(migrateTask)
        } else {
            migrateTask()
        }
    }

    companion object {
        private val USB_OTG_EPHEMERAL_ID_REGEX = Regex("^usb://otg_(\\d+)_(\\d+)_\\d+/(.*)$")

        /**
         * Normalizes any video key (SMB, USB, Local path, HTTP URL, or bare title) to a canonical
         * case-insensitive filename key (`file:<filename>`) so the same video always shares one
         * profile even if SMB IP/hostname changes, a file is moved, or it is opened from USB vs SMB.
         */
        fun normalizeKey(videoKey: String): String {
            val trimmed = videoKey.trim()
            if (trimmed.isEmpty()) return trimmed
            if (trimmed.startsWith("file:")) return trimmed.lowercase(Locale.ROOT)

            val withoutQuery = trimmed.substringBefore('?').substringBefore('#')
            val unified = withoutQuery.replace('\\', '/').trimEnd('/')
            val rawSegment = unified.substringAfterLast('/')
            val decoded =
                if (rawSegment.contains('%')) {
                    try {
                        // Preserve literal '+' characters when percent-decoding URL segments.
                        URLDecoder.decode(rawSegment.replace("+", "%2B"), "UTF-8")
                    } catch (_: Exception) {
                        rawSegment
                    }
                } else {
                    rawSegment
                }.trim()
            if (decoded.isEmpty()) return trimmed
            return "file:${decoded.lowercase(Locale.ROOT)}"
        }

        private fun legacyUsbNormalizedKey(videoKey: String): String {
            val match = USB_OTG_EPHEMERAL_ID_REGEX.matchEntire(videoKey) ?: return videoKey
            val (vid, pid, relPath) = match.destructured
            return "usb://otg_${vid}_${pid}/$relPath"
        }

        private fun resolvePersistentProfilesDir(context: Context): File {
            val legacy = File(context.filesDir, "video_profiles")
            val shared =
                runCatching {
                    val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                    File(File(docs, "tucaVR"), "video_profiles")
                }.getOrNull()
            if (shared != null) {
                val ready =
                    runCatching {
                        if (!shared.exists()) shared.mkdirs()
                        if (shared.exists() && shared.isDirectory) {
                            val probe = File(shared, ".write_test")
                            probe.writeText("ok")
                            probe.delete()
                            true
                        } else {
                            false
                        }
                    }.getOrDefault(false)
                if (ready) return shared
            }
            return legacy
        }
    }

    internal fun migrateLegacyProfilesIfNeeded() {
        val src = legacyDir ?: return
        if (src.canonicalPath == profilesDir.canonicalPath) return
        if (!src.exists() || !src.isDirectory) return
        runCatching {
            if (!profilesDir.exists()) profilesDir.mkdirs()
            val files = src.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
            for (legacyFile in files) {
                val dest = File(profilesDir, legacyFile.name)
                if (!dest.exists() || legacyFile.lastModified() > dest.lastModified()) {
                    legacyFile.copyTo(dest, overwrite = true)
                }
            }
        }
    }

    /**
     * Scans existing profile JSON files hashed under legacy full-path keys (e.g. `smb://...`,
     * `usb://otg_...`) and migrates them to their canonical filename-based key (`file:<filename>`)
     * so previously saved settings are never lost when SMB IPs, USB IDs, or folders change.
     */
    internal fun migratePathKeyedProfilesToFilenameKeys() {
        if (!profilesDir.exists() || !profilesDir.isDirectory) return
        val files = profilesDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
        for (file in files) {
            runCatching {
                val json = JSONObject(file.readText(Charsets.UTF_8))
                val rawKey = json.optString("videoKey", "").trim()
                val rawTitle = json.optString("title", "").trim()
                val sourceForKey =
                    when {
                        rawKey.isNotEmpty() -> rawKey
                        rawTitle.isNotEmpty() -> rawTitle
                        else -> return@runCatching
                    }
                val canonicalKey = normalizeKey(sourceForKey)
                if (canonicalKey.isBlank()) return@runCatching
                val target = profileFileFor(canonicalKey)
                if (target.name == file.name) return@runCatching

                val legacyUpdated = json.optLong("updatedAtMs", file.lastModified())
                if (target.exists() && target.isFile) {
                    val existingUpdated =
                        runCatching {
                            JSONObject(target.readText(Charsets.UTF_8)).optLong("updatedAtMs", target.lastModified())
                        }.getOrDefault(0L)
                    if (existingUpdated >= legacyUpdated) {
                        return@runCatching
                    }
                }
                json.put("videoKey", canonicalKey)
                val tmp = File(profilesDir, "${target.name}.tmp")
                tmp.writeText(json.toString(2), Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(json.toString(2), Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    fun profileFileFor(videoKey: String): File {
        val canonicalKey = normalizeKey(videoKey)
        val digest = MessageDigest.getInstance("SHA-256").digest(canonicalKey.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return File(profilesDir, "$hex.json")
    }

    private fun rawProfileFileFor(rawKey: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(rawKey.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return File(profilesDir, "$hex.json")
    }

    fun load(videoKey: String): VideoProfile? {
        if (videoKey.isBlank()) return null
        val canonicalKey = normalizeKey(videoKey)
        cache[canonicalKey]?.let { return it }
        val canonicalFile = profileFileFor(canonicalKey)
        val legacyUsbKey = legacyUsbNormalizedKey(videoKey)
        var migratedFromLegacy = false
        val file =
            when {
                canonicalFile.exists() && canonicalFile.isFile -> canonicalFile
                legacyUsbKey != canonicalKey && rawProfileFileFor(legacyUsbKey).let { it.exists() && it.isFile } -> {
                    migratedFromLegacy = true
                    rawProfileFileFor(legacyUsbKey)
                }
                videoKey != canonicalKey && rawProfileFileFor(videoKey).let { it.exists() && it.isFile } -> {
                    migratedFromLegacy = true
                    rawProfileFileFor(videoKey)
                }
                else -> return null
            }
        return runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val rawFormat =
                if (json.has("screenFormat") && !json.isNull("screenFormat")) {
                    json.optInt("screenFormat", -1).takeIf { it >= 0 }
                } else {
                    null
                }
            val rawSpeed = json.optDouble("playbackSpeed", 1.0).toFloat()
            val safeSpeed = if (rawSpeed.isFinite() && rawSpeed in 0.25f..4.0f) rawSpeed else 1.0f
            val rawBrightness = json.optDouble("brightness", 0.0).toFloat()
            val safeBrightness = if (rawBrightness.isFinite()) rawBrightness.coerceIn(-0.5f, 0.5f) else 0.0f
            val rawContrast = json.optDouble("contrast", 1.0).toFloat()
            val safeContrast = if (rawContrast.isFinite()) rawContrast.coerceIn(0.5f, 1.5f) else 1.0f
            val rawSaturation = json.optDouble("saturation", 1.0).toFloat()
            val safeSaturation = if (rawSaturation.isFinite()) rawSaturation.coerceIn(0.0f, 2.0f) else 1.0f
            val rawShadows = json.optDouble("shadows", 0.0).toFloat()
            val safeShadows = if (rawShadows.isFinite()) rawShadows.coerceIn(-0.5f, 0.5f) else 0.0f
            val rawHue = json.optDouble("colorTintHue", 0.0).toFloat()
            val safeHue = if (rawHue.isFinite()) ((rawHue % 360f) + 360f) % 360f else 0.0f
            val rawStrength = json.optDouble("colorTintStrength", 0.0).toFloat()
            val safeStrength = if (rawStrength.isFinite()) rawStrength.coerceIn(0.0f, 1.0f) else 0.0f
            val inferredCustomColor =
                kotlin.math.abs(safeBrightness) > 0.001f ||
                    kotlin.math.abs(safeContrast - 1.0f) > 0.001f ||
                    kotlin.math.abs(safeSaturation - 1.0f) > 0.001f ||
                    kotlin.math.abs(safeShadows) > 0.001f ||
                    safeStrength > 0.001f
            val hasCustomColor =
                if (json.has("hasCustomColor") && !json.isNull("hasCustomColor")) {
                    json.optBoolean("hasCustomColor", inferredCustomColor)
                } else {
                    inferredCustomColor
                }
            val rawPassthroughEnabled =
                if (json.has("passthroughEnabled") && !json.isNull("passthroughEnabled")) {
                    json.optBoolean("passthroughEnabled")
                } else {
                    null
                }
            val rawMaskMode =
                if (json.has("passthroughMaskMode") && !json.isNull("passthroughMaskMode")) {
                    json.optInt("passthroughMaskMode", -1).takeIf { it in 0..2 }
                } else {
                    null
                }
            val rawChromaColor =
                if (json.has("chromaKeyColor") && !json.isNull("chromaKeyColor")) {
                    json.optInt("chromaKeyColor", -1).takeIf { it >= 0 }?.and(0x00FFFFFF)
                } else {
                    null
                }
            val rawChromaSim =
                if (json.has("chromaKeySimilarity") && !json.isNull("chromaKeySimilarity")) {
                    json.optDouble("chromaKeySimilarity", -1.0).toFloat().takeIf { it.isFinite() && it in 0.01f..1.0f }
                } else {
                    null
                }
            val rawChromaSmooth =
                if (json.has("chromaKeySmoothness") && !json.isNull("chromaKeySmoothness")) {
                    json.optDouble("chromaKeySmoothness", -1.0).toFloat().takeIf { it.isFinite() && it in 0.001f..0.5f }
                } else {
                    null
                }
            val rawChromaMinSat =
                if (json.has("chromaKeyMinSaturation") && !json.isNull("chromaKeyMinSaturation")) {
                    json.optDouble("chromaKeyMinSaturation", -1.0).toFloat().takeIf { it.isFinite() && it in 0.0f..1.0f }
                } else {
                    null
                }
            val rawChromaLuma =
                if (json.has("chromaKeyLumaWeight") && !json.isNull("chromaKeyLumaWeight")) {
                    json.optDouble("chromaKeyLumaWeight", -1.0).toFloat().takeIf { it.isFinite() && it in 0.0f..1.0f }
                } else {
                    null
                }
            val rawChromaDespill =
                if (json.has("chromaKeyDespill") && !json.isNull("chromaKeyDespill")) {
                    json.optDouble("chromaKeyDespill", -1.0).toFloat().takeIf { it.isFinite() && it in 0.0f..1.0f }
                } else {
                    null
                }
            val profile =
                VideoProfile(
                    videoKey = canonicalKey,
                    title = json.optString("title", ""),
                    lastPlayedMs = json.optLong("lastPlayedMs", 0L).coerceAtLeast(0L),
                    durationMs = json.optLong("durationMs", 0L).coerceAtLeast(0L),
                    screenFormat = rawFormat,
                    playbackSpeed = safeSpeed,
                    brightness = safeBrightness,
                    contrast = safeContrast,
                    saturation = safeSaturation,
                    shadows = safeShadows,
                    colorTintHue = safeHue,
                    colorTintStrength = safeStrength,
                    hasCustomColor = hasCustomColor,
                    passthroughEnabled = rawPassthroughEnabled,
                    passthroughMaskMode = rawMaskMode,
                    chromaKeyColor = rawChromaColor,
                    chromaKeySimilarity = rawChromaSim,
                    chromaKeySmoothness = rawChromaSmooth,
                    chromaKeyMinSaturation = rawChromaMinSat,
                    chromaKeyLumaWeight = rawChromaLuma,
                    chromaKeyDespill = rawChromaDespill,
                    updatedAtMs = json.optLong("updatedAtMs", 0L).coerceAtLeast(0L),
                )
            cache[canonicalKey] = profile
            if (migratedFromLegacy) {
                writeProfileToDisk(profile)
            }
            profile
        }.getOrNull()
    }

    fun save(
        videoKey: String,
        title: String,
        lastPlayedMs: Long,
        durationMs: Long,
        screenFormat: Int? = load(videoKey)?.screenFormat,
        playbackSpeed: Float = load(videoKey)?.playbackSpeed ?: 1.0f,
        brightness: Float = load(videoKey)?.brightness ?: 0.0f,
        contrast: Float = load(videoKey)?.contrast ?: 1.0f,
        saturation: Float = load(videoKey)?.saturation ?: 1.0f,
        shadows: Float = load(videoKey)?.shadows ?: 0.0f,
        colorTintHue: Float = load(videoKey)?.colorTintHue ?: 0.0f,
        colorTintStrength: Float = load(videoKey)?.colorTintStrength ?: 0.0f,
        hasCustomColor: Boolean = load(videoKey)?.hasCustomColor ?: false,
        passthroughEnabled: Boolean? = load(videoKey)?.passthroughEnabled,
        passthroughMaskMode: Int? = load(videoKey)?.passthroughMaskMode,
        chromaKeyColor: Int? = load(videoKey)?.chromaKeyColor,
        chromaKeySimilarity: Float? = load(videoKey)?.chromaKeySimilarity,
        chromaKeySmoothness: Float? = load(videoKey)?.chromaKeySmoothness,
        chromaKeyMinSaturation: Float? = load(videoKey)?.chromaKeyMinSaturation,
        chromaKeyLumaWeight: Float? = load(videoKey)?.chromaKeyLumaWeight,
        chromaKeyDespill: Float? = load(videoKey)?.chromaKeyDespill,
        updatedAtMs: Long = System.currentTimeMillis(),
    ): VideoProfile {
        val canonicalKey = normalizeKey(videoKey)
        val clampedPos = lastPlayedMs.coerceAtLeast(0L)
        val clampedDur = durationMs.coerceAtLeast(0L)
        val safeFormat = screenFormat?.takeIf { it >= 0 }
        val safeSpeed = if (playbackSpeed.isFinite() && playbackSpeed in 0.25f..4.0f) playbackSpeed else 1.0f
        val safeBrightness = if (brightness.isFinite()) brightness.coerceIn(-0.5f, 0.5f) else 0.0f
        val safeContrast = if (contrast.isFinite()) contrast.coerceIn(0.5f, 1.5f) else 1.0f
        val safeSaturation = if (saturation.isFinite()) saturation.coerceIn(0.0f, 2.0f) else 1.0f
        val safeShadows = if (shadows.isFinite()) shadows.coerceIn(-0.5f, 0.5f) else 0.0f
        val safeHue = if (colorTintHue.isFinite()) ((colorTintHue % 360f) + 360f) % 360f else 0.0f
        val safeStrength = if (colorTintStrength.isFinite()) colorTintStrength.coerceIn(0.0f, 1.0f) else 0.0f
        val safeMaskMode = passthroughMaskMode?.takeIf { it in 0..2 }
        val safeChromaColor = chromaKeyColor?.and(0x00FFFFFF)
        val safeChromaSim = chromaKeySimilarity?.takeIf { it.isFinite() }?.coerceIn(0.01f, 1.0f)
        val safeChromaSmooth = chromaKeySmoothness?.takeIf { it.isFinite() }?.coerceIn(0.001f, 0.5f)
        val safeChromaMinSat = chromaKeyMinSaturation?.takeIf { it.isFinite() }?.coerceIn(0.0f, 1.0f)
        val safeChromaLuma = chromaKeyLumaWeight?.takeIf { it.isFinite() }?.coerceIn(0.0f, 1.0f)
        val safeChromaDespill = chromaKeyDespill?.takeIf { it.isFinite() }?.coerceIn(0.0f, 1.0f)
        val profile =
            VideoProfile(
                videoKey = canonicalKey,
                title = title,
                lastPlayedMs = clampedPos,
                durationMs = clampedDur,
                screenFormat = safeFormat,
                playbackSpeed = safeSpeed,
                brightness = safeBrightness,
                contrast = safeContrast,
                saturation = safeSaturation,
                shadows = safeShadows,
                colorTintHue = safeHue,
                colorTintStrength = safeStrength,
                hasCustomColor = hasCustomColor,
                passthroughEnabled = passthroughEnabled,
                passthroughMaskMode = safeMaskMode,
                chromaKeyColor = safeChromaColor,
                chromaKeySimilarity = safeChromaSim,
                chromaKeySmoothness = safeChromaSmooth,
                chromaKeyMinSaturation = safeChromaMinSat,
                chromaKeyLumaWeight = safeChromaLuma,
                chromaKeyDespill = safeChromaDespill,
                updatedAtMs = updatedAtMs,
            )
        cache[canonicalKey] = profile
        writeProfileToDisk(profile)
        return profile
    }

    fun updateScreenFormat(
        videoKey: String,
        title: String,
        screenFormat: Int?,
    ): VideoProfile {
        val existing = load(videoKey)
        return save(
            videoKey = videoKey,
            title = title.ifBlank { existing?.title.orEmpty() },
            lastPlayedMs = existing?.lastPlayedMs ?: 0L,
            durationMs = existing?.durationMs ?: 0L,
            screenFormat = screenFormat,
            playbackSpeed = existing?.playbackSpeed ?: 1.0f,
            brightness = existing?.brightness ?: 0.0f,
            contrast = existing?.contrast ?: 1.0f,
            saturation = existing?.saturation ?: 1.0f,
            shadows = existing?.shadows ?: 0.0f,
            colorTintHue = existing?.colorTintHue ?: 0.0f,
            colorTintStrength = existing?.colorTintStrength ?: 0.0f,
        )
    }

    fun updatePlaybackSpeed(
        videoKey: String,
        title: String,
        playbackSpeed: Float,
    ): VideoProfile {
        val existing = load(videoKey)
        return save(
            videoKey = videoKey,
            title = title.ifBlank { existing?.title.orEmpty() },
            lastPlayedMs = existing?.lastPlayedMs ?: 0L,
            durationMs = existing?.durationMs ?: 0L,
            screenFormat = existing?.screenFormat,
            playbackSpeed = playbackSpeed,
            brightness = existing?.brightness ?: 0.0f,
            contrast = existing?.contrast ?: 1.0f,
            saturation = existing?.saturation ?: 1.0f,
            shadows = existing?.shadows ?: 0.0f,
            colorTintHue = existing?.colorTintHue ?: 0.0f,
            colorTintStrength = existing?.colorTintStrength ?: 0.0f,
        )
    }

    fun updateColorAdjustments(
        videoKey: String,
        title: String,
        brightness: Float,
        contrast: Float,
        saturation: Float,
        shadows: Float,
        colorTintHue: Float,
        colorTintStrength: Float,
    ): VideoProfile {
        val existing = load(videoKey)
        return save(
            videoKey = videoKey,
            title = title.ifBlank { existing?.title.orEmpty() },
            lastPlayedMs = existing?.lastPlayedMs ?: 0L,
            durationMs = existing?.durationMs ?: 0L,
            screenFormat = existing?.screenFormat,
            playbackSpeed = existing?.playbackSpeed ?: 1.0f,
            brightness = brightness,
            contrast = contrast,
            saturation = saturation,
            shadows = shadows,
            colorTintHue = colorTintHue,
            colorTintStrength = colorTintStrength,
            hasCustomColor = true,
        )
    }

    fun updatePassthroughMaskMode(
        videoKey: String,
        title: String,
        passthroughMaskMode: Int?,
        passthroughEnabled: Boolean? = load(videoKey)?.passthroughEnabled,
        chromaKeyColor: Int? = load(videoKey)?.chromaKeyColor,
        chromaKeySimilarity: Float? = load(videoKey)?.chromaKeySimilarity,
        chromaKeySmoothness: Float? = load(videoKey)?.chromaKeySmoothness,
        chromaKeyMinSaturation: Float? = load(videoKey)?.chromaKeyMinSaturation,
        chromaKeyLumaWeight: Float? = load(videoKey)?.chromaKeyLumaWeight,
        chromaKeyDespill: Float? = load(videoKey)?.chromaKeyDespill,
    ): VideoProfile {
        val existing = load(videoKey)
        return save(
            videoKey = videoKey,
            title = title.ifBlank { existing?.title.orEmpty() },
            lastPlayedMs = existing?.lastPlayedMs ?: 0L,
            durationMs = existing?.durationMs ?: 0L,
            screenFormat = existing?.screenFormat,
            playbackSpeed = existing?.playbackSpeed ?: 1.0f,
            brightness = existing?.brightness ?: 0.0f,
            contrast = existing?.contrast ?: 1.0f,
            saturation = existing?.saturation ?: 1.0f,
            shadows = existing?.shadows ?: 0.0f,
            colorTintHue = existing?.colorTintHue ?: 0.0f,
            colorTintStrength = existing?.colorTintStrength ?: 0.0f,
            hasCustomColor = existing?.hasCustomColor ?: false,
            passthroughEnabled = passthroughEnabled,
            passthroughMaskMode = passthroughMaskMode,
            chromaKeyColor = chromaKeyColor,
            chromaKeySimilarity = chromaKeySimilarity,
            chromaKeySmoothness = chromaKeySmoothness,
            chromaKeyMinSaturation = chromaKeyMinSaturation,
            chromaKeyLumaWeight = chromaKeyLumaWeight,
            chromaKeyDespill = chromaKeyDespill,
        )
    }

    private fun writeProfileToDisk(profile: VideoProfile) {
        val writeTask = { writeProfileToDiskSync(profile) }
        val exec = writeExecutor
        if (exec != null && !exec.isShutdown) {
            exec.execute(writeTask)
        } else {
            writeTask()
        }
    }

    private fun writeProfileToDiskSync(profile: VideoProfile) {
        runCatching {
            if (!profilesDir.exists()) {
                profilesDir.mkdirs()
            }
            val json =
                JSONObject().apply {
                    put("videoKey", profile.videoKey)
                    put("title", profile.title)
                    put("lastPlayedMs", profile.lastPlayedMs)
                    put("durationMs", profile.durationMs)
                    if (profile.screenFormat != null) {
                        put("screenFormat", profile.screenFormat)
                    } else {
                        put("screenFormat", JSONObject.NULL)
                    }
                    put("playbackSpeed", profile.playbackSpeed.toDouble())
                    put("brightness", profile.brightness.toDouble())
                    put("contrast", profile.contrast.toDouble())
                    put("saturation", profile.saturation.toDouble())
                    put("shadows", profile.shadows.toDouble())
                    put("colorTintHue", profile.colorTintHue.toDouble())
                    put("colorTintStrength", profile.colorTintStrength.toDouble())
                    put("hasCustomColor", profile.hasCustomColor)
                    if (profile.passthroughEnabled != null) {
                        put("passthroughEnabled", profile.passthroughEnabled)
                    } else {
                        put("passthroughEnabled", JSONObject.NULL)
                    }
                    if (profile.passthroughMaskMode != null) {
                        put("passthroughMaskMode", profile.passthroughMaskMode)
                    } else {
                        put("passthroughMaskMode", JSONObject.NULL)
                    }
                    if (profile.chromaKeyColor != null) {
                        put("chromaKeyColor", profile.chromaKeyColor)
                    } else {
                        put("chromaKeyColor", JSONObject.NULL)
                    }
                    if (profile.chromaKeySimilarity != null) {
                        put("chromaKeySimilarity", profile.chromaKeySimilarity.toDouble())
                    } else {
                        put("chromaKeySimilarity", JSONObject.NULL)
                    }
                    if (profile.chromaKeySmoothness != null) {
                        put("chromaKeySmoothness", profile.chromaKeySmoothness.toDouble())
                    } else {
                        put("chromaKeySmoothness", JSONObject.NULL)
                    }
                    if (profile.chromaKeyMinSaturation != null) {
                        put("chromaKeyMinSaturation", profile.chromaKeyMinSaturation.toDouble())
                    } else {
                        put("chromaKeyMinSaturation", JSONObject.NULL)
                    }
                    if (profile.chromaKeyLumaWeight != null) {
                        put("chromaKeyLumaWeight", profile.chromaKeyLumaWeight.toDouble())
                    } else {
                        put("chromaKeyLumaWeight", JSONObject.NULL)
                    }
                    if (profile.chromaKeyDespill != null) {
                        put("chromaKeyDespill", profile.chromaKeyDespill.toDouble())
                    } else {
                        put("chromaKeyDespill", JSONObject.NULL)
                    }
                    put("updatedAtMs", profile.updatedAtMs)
                }
            val target = profileFileFor(profile.videoKey)
            val tmp = File(profilesDir, "${target.name}.tmp")
            tmp.writeText(json.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(json.toString(2), Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { err ->
            runCatching {
                android.util.Log.e("VideoProfileStore", "Failed writing profile to $profilesDir: ${err.message}", err)
            }
            val fallbackDir = legacyDir
            if (fallbackDir != null && fallbackDir.canonicalPath != profilesDir.canonicalPath) {
                runCatching {
                    if (!fallbackDir.exists()) fallbackDir.mkdirs()
                    val target = File(fallbackDir, profileFileFor(profile.videoKey).name)
                    target.writeText(
                        JSONObject().apply {
                            put("videoKey", profile.videoKey)
                            put("title", profile.title)
                            put("lastPlayedMs", profile.lastPlayedMs)
                            put("durationMs", profile.durationMs)
                            if (profile.screenFormat != null) put("screenFormat", profile.screenFormat) else put("screenFormat", JSONObject.NULL)
                            put("playbackSpeed", profile.playbackSpeed.toDouble())
                            put("brightness", profile.brightness.toDouble())
                            put("contrast", profile.contrast.toDouble())
                            put("saturation", profile.saturation.toDouble())
                            put("shadows", profile.shadows.toDouble())
                            put("colorTintHue", profile.colorTintHue.toDouble())
                            put("colorTintStrength", profile.colorTintStrength.toDouble())
                            if (profile.passthroughMaskMode != null) put("passthroughMaskMode", profile.passthroughMaskMode) else put("passthroughMaskMode", JSONObject.NULL)
                            put("updatedAtMs", profile.updatedAtMs)
                        }.toString(2),
                        Charsets.UTF_8,
                    )
                }
            }
        }
    }

    /**
     * Returns the saved `lastPlayedMs` for [videoKey], or `null` if no resumable position exists
     * (e.g. never played or finished within the last 2 seconds).
     */
    fun resolveResumeMs(videoKey: String): Long? {
        val profile = load(videoKey) ?: return null
        if (profile.lastPlayedMs <= 0L) return null
        if (profile.durationMs > 5_000L && profile.lastPlayedMs >= profile.durationMs - 2_000L) {
            return null
        }
        return profile.lastPlayedMs
    }
}

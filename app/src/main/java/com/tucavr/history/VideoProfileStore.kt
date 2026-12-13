package com.tucavr.history

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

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
) {
    private val cache = ConcurrentHashMap<String, VideoProfile>()

    constructor(context: Context) : this(File(context.filesDir, "video_profiles"))

    fun profileFileFor(videoKey: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(videoKey.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return File(profilesDir, "$hex.json")
    }

    fun load(videoKey: String): VideoProfile? {
        if (videoKey.isBlank()) return null
        cache[videoKey]?.let { return it }
        val file = profileFileFor(videoKey)
        if (!file.exists() || !file.isFile) return null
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
            val profile =
                VideoProfile(
                    videoKey = json.optString("videoKey", videoKey),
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
                    updatedAtMs = json.optLong("updatedAtMs", 0L).coerceAtLeast(0L),
                )
            cache[videoKey] = profile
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
        updatedAtMs: Long = System.currentTimeMillis(),
    ): VideoProfile {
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
        val profile =
            VideoProfile(
                videoKey = videoKey,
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
                updatedAtMs = updatedAtMs,
            )
        cache[videoKey] = profile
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
        )
    }

    private fun writeProfileToDisk(profile: VideoProfile) {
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
                    put("updatedAtMs", profile.updatedAtMs)
                }
            val target = profileFileFor(profile.videoKey)
            val tmp = File(profilesDir, "${target.name}.tmp")
            tmp.writeText(json.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(json.toString(2), Charsets.UTF_8)
                tmp.delete()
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

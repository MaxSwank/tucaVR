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
            val profile =
                VideoProfile(
                    videoKey = json.optString("videoKey", videoKey),
                    title = json.optString("title", ""),
                    lastPlayedMs = json.optLong("lastPlayedMs", 0L).coerceAtLeast(0L),
                    durationMs = json.optLong("durationMs", 0L).coerceAtLeast(0L),
                    screenFormat = rawFormat,
                    playbackSpeed = safeSpeed,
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
        updatedAtMs: Long = System.currentTimeMillis(),
    ): VideoProfile {
        val clampedPos = lastPlayedMs.coerceAtLeast(0L)
        val clampedDur = durationMs.coerceAtLeast(0L)
        val safeFormat = screenFormat?.takeIf { it >= 0 }
        val safeSpeed = if (playbackSpeed.isFinite() && playbackSpeed in 0.25f..4.0f) playbackSpeed else 1.0f
        val profile =
            VideoProfile(
                videoKey = videoKey,
                title = title,
                lastPlayedMs = clampedPos,
                durationMs = clampedDur,
                screenFormat = safeFormat,
                playbackSpeed = safeSpeed,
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

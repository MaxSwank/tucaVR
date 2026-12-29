package com.tucavr.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoProfileStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `persists per-video json profile and resumes from lastPlayedMs across reloads`() {
        val dir = tempFolder.newFolder("video_profiles")
        val store1 = VideoProfileStore(dir)
        val key = "smb://192.168.50.10:445/Movies/vr180_clip.mp4"

        store1.save(
            videoKey = key,
            title = "vr180_clip.mp4",
            lastPlayedMs = 145_000L,
            durationMs = 600_000L,
            updatedAtMs = 1_700_000_000_000L,
        )

        val jsonFile = store1.profileFileFor(key)
        assertTrue(jsonFile.exists())
        val rawJson = jsonFile.readText()
        assertTrue(rawJson.contains("\"lastPlayedMs\""))
        assertTrue(rawJson.contains("145000"))

        // Fresh store instance (empty in-memory cache) reads directly from JSON file
        val store2 = VideoProfileStore(dir)
        val loaded = store2.load(key)
        assertNotNull(loaded)
        assertEquals(145_000L, loaded!!.lastPlayedMs)
        assertEquals(600_000L, loaded.durationMs)
        assertEquals("vr180_clip.mp4", loaded.title)
        assertEquals(145_000L, store2.resolveResumeMs(key))
    }

    @Test
    fun `restarts from zero when video reached the end`() {
        val dir = tempFolder.newFolder("video_profiles_end")
        val store = VideoProfileStore(dir)
        val key = "usb://otg_1_2_3/Movies/clip.mp4"

        store.save(videoKey = key, title = "clip.mp4", lastPlayedMs = 599_000L, durationMs = 600_000L)
        assertNull(store.resolveResumeMs(key))
    }

    @Test
    fun `persists screenFormat and playbackSpeed alongside lastPlayedMs`() {
        val dir = tempFolder.newFolder("video_profiles_settings")
        val store1 = VideoProfileStore(dir)
        val key = "smb://192.168.50.10:445/Movies/vr180_sbs.mp4"

        store1.save(videoKey = key, title = "vr180_sbs.mp4", lastPlayedMs = 30_000L, durationMs = 300_000L)
        store1.updateScreenFormat(key, "vr180_sbs.mp4", 6)
        store1.updatePlaybackSpeed(key, "vr180_sbs.mp4", 1.5f)
        // Subsequent progress save must preserve screenFormat and playbackSpeed
        store1.save(videoKey = key, title = "vr180_sbs.mp4", lastPlayedMs = 45_000L, durationMs = 300_000L)

        val store2 = VideoProfileStore(dir)
        val loaded = store2.load(key)
        assertNotNull(loaded)
        assertEquals(45_000L, loaded!!.lastPlayedMs)
        assertEquals(6, loaded.screenFormat)
        assertEquals(1.5f, loaded.playbackSpeed, 1e-4f)
    }

    @Test
    fun `persists color adjustments across reloads and progress saves`() {
        val dir = tempFolder.newFolder("video_profiles_color")
        val store1 = VideoProfileStore(dir)
        val key = "usb://otg_1_2_3/Movies/hdr_clip.mp4"

        store1.save(videoKey = key, title = "hdr_clip.mp4", lastPlayedMs = 15_000L, durationMs = 200_000L)
        store1.updateColorAdjustments(
            videoKey = key,
            title = "hdr_clip.mp4",
            brightness = 0.15f,
            contrast = 1.25f,
            saturation = 1.40f,
            shadows = 0.22f,
            colorTintHue = 210f,
            colorTintStrength = 0.35f,
        )
        // Progress save preserves color settings
        store1.save(videoKey = key, title = "hdr_clip.mp4", lastPlayedMs = 60_000L, durationMs = 200_000L)

        val store2 = VideoProfileStore(dir)
        val loaded = store2.load(key)
        assertNotNull(loaded)
        assertEquals(60_000L, loaded!!.lastPlayedMs)
        assertEquals(0.15f, loaded.brightness, 1e-4f)
        assertEquals(1.25f, loaded.contrast, 1e-4f)
        assertEquals(1.40f, loaded.saturation, 1e-4f)
        assertEquals(0.22f, loaded.shadows, 1e-4f)
        assertEquals(210f, loaded.colorTintHue, 1e-3f)
        assertEquals(0.35f, loaded.colorTintStrength, 1e-4f)
    }

    @Test
    fun `usb otg profiles survive ephemeral deviceId changes and legacy directory migration`() {
        val legacyDir = tempFolder.newFolder("legacy_profiles")
        val sharedDir = tempFolder.newFolder("shared_profiles")

        val oldStore = VideoProfileStore(legacyDir)
        oldStore.save(
            videoKey = "usb://otg_5421_42371_1002/Movies/vr_clip.mp4",
            title = "vr_clip.mp4",
            lastPlayedMs = 95_000L,
            durationMs = 400_000L,
            screenFormat = 9,
        )

        val migratedStore = VideoProfileStore(profilesDir = sharedDir, legacyDir = legacyDir)
        migratedStore.migrateLegacyProfilesIfNeeded()

        // Same USB drive reconnected with a brand new Android deviceId (1002 -> 1009)
        val loaded = migratedStore.load("usb://otg_5421_42371_1009/Movies/vr_clip.mp4")
        assertNotNull(loaded)
        assertEquals(95_000L, loaded!!.lastPlayedMs)
        assertEquals(9, loaded.screenFormat)
    }

    @Test
    fun `matches profiles by filename across SMB IP changes USB and local folders`() {
        val dir = tempFolder.newFolder("filename_profiles")
        val store1 = VideoProfileStore(dir)

        store1.save(
            videoKey = "smb://192.168.50.10:445/D/FolderA/My_Movie.MP4",
            title = "My_Movie.MP4",
            lastPlayedMs = 120_000L,
            durationMs = 500_000L,
            screenFormat = 9,
            playbackSpeed = 1.25f,
            brightness = 0.12f,
        )

        val store2 = VideoProfileStore(dir)
        val keysToMatch =
            listOf(
                "smb://192.168.50.99:445/D/FolderB/my_movie.mp4",
                "smb://MSI-2025:445/K/My_Movie.MP4",
                "usb://otg_1234_5678_99/VR1/My_Movie.mp4",
                "/sdcard/Movies/My_Movie.mp4",
                "My_Movie.mp4",
            )
        for (k in keysToMatch) {
            val loaded = store2.load(k)
            assertNotNull("Expected profile match for $k", loaded)
            assertEquals(120_000L, loaded!!.lastPlayedMs)
            assertEquals(9, loaded.screenFormat)
            assertEquals(1.25f, loaded.playbackSpeed, 1e-4f)
            assertEquals(0.12f, loaded.brightness, 1e-4f)
        }
    }

    @Test
    fun `migrates legacy full-path json files to filename keys on startup and preserves plus signs`() {
        val dir = java.nio.file.Files.createTempDirectory("video_profiles_bulk_migrate").toFile()
        val legacyKey = "smb://192.168.1.10:445/VR/OldFolder/Scene+1_8K.mp4"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(legacyKey.toByteArray(Charsets.UTF_8))
        val legacyHash = digest.joinToString("") { "%02x".format(it) }
        val legacyFile = java.io.File(dir, "$legacyHash.json")
        legacyFile.writeText(
            """
            {
              "videoKey": "$legacyKey",
              "title": "Scene+1_8K.mp4",
              "lastPlayedMs": 45000,
              "durationMs": 300000,
              "screenFormat": 7,
              "playbackSpeed": 0.75,
              "brightness": 0.15,
              "contrast": 1.1,
              "saturation": 1.2,
              "shadows": -0.05,
              "colorTintHue": 120.0,
              "colorTintStrength": 0.2,
              "passthroughMaskMode": 1,
              "updatedAtMs": 1700000000000
            }
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val store = VideoProfileStore(dir)
        // Open from a completely different USB path with URL encoding
        val loaded = store.load("http://127.0.0.1:41234/usb/abc/Scene%2B1_8K.mp4")
        assertNotNull("Expected bulk-migrated profile to load under new path", loaded)
        assertEquals(45_000L, loaded!!.lastPlayedMs)
        assertEquals(7, loaded.screenFormat)
        assertEquals(0.75f, loaded.playbackSpeed, 1e-4f)
        assertEquals(0.15f, loaded.brightness, 1e-4f)
        assertEquals(1, loaded.passthroughMaskMode)
    }
}

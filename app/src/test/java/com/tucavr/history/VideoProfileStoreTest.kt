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
}

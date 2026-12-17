package com.tucavr.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ColorPresetStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `save list overwrite and delete persist cleanly`() {
        val file = File(tempFolder.root, "color_presets.json")
        val store = ColorPresetStore(file)

        assertTrue(store.list().isEmpty())

        val warm = ColorPreset("Warm Cinema", 0.08f, 1.12f, 1.05f, 0.10f, 35f, 0.45f)
        val crisp = ColorPreset("Crisp", -0.05f, 1.25f, 1.20f, -0.05f, 200f, 0.20f)
        store.save(warm)
        store.save(crisp)

        // Reload from disk with a fresh instance.
        val reloaded = ColorPresetStore(file).list()
        assertEquals(2, reloaded.size)
        assertEquals("Crisp", reloaded[0].name)
        assertEquals("Warm Cinema", reloaded[1].name)
        assertEquals(1.12f, reloaded[1].contrast, 0.0001f)
        assertEquals(35f, reloaded[1].tintHue, 0.0001f)

        // Overwrite existing name case-insensitively.
        val warmUpdated = warm.copy(name = "warm cinema", brightness = 0.20f)
        val afterOverwrite = store.save(warmUpdated)
        assertEquals(2, afterOverwrite.size)
        assertEquals("warm cinema", afterOverwrite[0].name)
        assertEquals(0.20f, afterOverwrite[0].brightness, 0.0001f)

        // Delete preset.
        val afterDelete = store.delete("Crisp")
        assertEquals(1, afterDelete.size)
        assertEquals("warm cinema", afterDelete[0].name)
    }
}

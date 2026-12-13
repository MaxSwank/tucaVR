package com.tucavr.filebrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UsbStorageDetectorTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `ignores emulated, self, and primary storage directories`() {
        val emulated = tempFolder.newFolder("emulated")
        val selfDir = tempFolder.newFolder("self")
        val primary = tempFolder.newFolder("primary")
        val usbDrive = tempFolder.newFolder("ABCD-1234")

        val primaryCanonical = primary.canonicalPath

        assertFalse(UsbStorageDetector.isExternalStorageCandidate(emulated, primaryCanonical))
        assertFalse(UsbStorageDetector.isExternalStorageCandidate(selfDir, primaryCanonical))
        assertFalse(UsbStorageDetector.isExternalStorageCandidate(primary, primaryCanonical))
        assertTrue(UsbStorageDetector.isExternalStorageCandidate(usbDrive, primaryCanonical))
    }

    @Test
    fun `rejects non-directory files`() {
        val primary = tempFolder.newFolder("primary")
        val regularFile = File(tempFolder.root, "not_a_dir").apply { writeText("test") }

        assertFalse(UsbStorageDetector.isExternalStorageCandidate(regularFile, primary.canonicalPath))
    }

    @Test
    fun `directory navigator resetRoot switches root and clears back stack`() {
        val internalRoot = tempFolder.newFolder("internal")
        val subFolder = File(internalRoot, "Movies").apply { mkdirs() }
        val usbRoot = tempFolder.newFolder("usb_ssd")

        val nav = DirectoryNavigator(internalRoot)
        nav.enter(subFolder)
        assertTrue(nav.canGoBack())
        assertEquals(subFolder, nav.currentPath)

        nav.resetRoot(usbRoot)
        assertFalse(nav.canGoBack())
        assertEquals(usbRoot, nav.rootPath)
        assertEquals(usbRoot, nav.currentPath)
    }

    @Test
    fun `usb otg path helpers build, parse, and walk up cleanly`() {
        val rootPath = UsbOtgManager.buildUsbPath("otg_1_2_3", "")
        assertEquals("usb://otg_1_2_3", rootPath)
        assertTrue(UsbOtgManager.isUsbPath(rootPath))
        assertEquals("otg_1_2_3" to "", UsbOtgManager.parseUsbPath(rootPath))
        assertEquals(null, UsbOtgManager.parentUsbPath(rootPath))

        val nested = UsbOtgManager.buildUsbPath("otg_1_2_3", "Movies/VR180")
        assertEquals("usb://otg_1_2_3/Movies/VR180", nested)
        assertEquals("otg_1_2_3" to "Movies/VR180", UsbOtgManager.parseUsbPath(nested))
        assertEquals("usb://otg_1_2_3/Movies", UsbOtgManager.parentUsbPath(nested))
        assertEquals("usb://otg_1_2_3", UsbOtgManager.parentUsbPath("usb://otg_1_2_3/Movies"))
    }
}

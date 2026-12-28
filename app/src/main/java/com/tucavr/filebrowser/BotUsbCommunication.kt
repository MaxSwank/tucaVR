package com.tucavr.filebrowser

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import me.jahnen.libaums.core.usb.UsbCommunication
import me.jahnen.libaums.core.usb.UsbCommunicationCreator
import me.jahnen.libaums.core.usb.UsbCommunicationFactory
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Custom [UsbCommunication] for `libaums` that keeps the USB interface claimed while
 * switching dual-mode UAS/BOT SSDs (e.g. SanDisk Extreme 55AE, Sabrent, Samsung T7) from
 * AltSetting 1 (UAS, protocol 0x62) to AltSetting 0 (BOT, protocol 0x50) via `setInterface()`.
 *
 * Closing a separate pre-init `UsbDeviceConnection` causes the Linux kernel `uas` driver to
 * immediately re-bind and flip the SSD back to AltSetting 1 before `libaums` opens it.
 * Performing `setInterface()`, BOT reset, `CLEAR_FEATURE(ENDPOINT_HALT)`, and SCSI Unit
 * Attention drain on the SAME connection that `libaums` uses prevents the kernel from ever
 * reclaiming the device.
 */
object BotUsbCommunicationRegistry {
    private const val TAG = "BotUsbComm"
    private val registered = AtomicBoolean(false)

    fun ensureRegistered() {
        if (!registered.compareAndSet(false, true)) return
        UsbCommunicationFactory.underlyingUsbCommunication =
            UsbCommunicationFactory.UnderlyingUsbCommunication.OTHER
        UsbCommunicationFactory.registerCommunication(
            object : UsbCommunicationCreator {
                override fun create(
                    usbManager: UsbManager,
                    usbDevice: UsbDevice,
                    usbInterface: UsbInterface,
                    outEndpoint: UsbEndpoint,
                    inEndpoint: UsbEndpoint,
                ): UsbCommunication {
                    return BotUsbCommunication(
                        usbManager = usbManager,
                        usbDevice = usbDevice,
                        usbInterface = usbInterface,
                        outEndpoint = outEndpoint,
                        inEndpoint = inEndpoint,
                    )
                }
            },
        )
        Log.i(TAG, "Registered BotUsbCommunication with libaums UsbCommunicationFactory")
    }
}

private class BotUsbCommunication(
    usbManager: UsbManager,
    private val usbDevice: UsbDevice,
    override val usbInterface: UsbInterface,
    override val outEndpoint: UsbEndpoint,
    override val inEndpoint: UsbEndpoint,
) : UsbCommunication {
    companion object {
        private const val TAG = "BotUsbComm"
        private const val REQ_BOT_RESET = 0xFF
        private const val REQ_GET_MAX_LUN = 0xFE
        private const val REQ_CLEAR_FEATURE = 0x01
        private const val FEATURE_ENDPOINT_HALT = 0
    }

    private val connection: UsbDeviceConnection =
        usbManager.openDevice(usbDevice)
            ?: throw IOException("Failed to open USB device ${usbDevice.deviceName}")

    init {
        val claimed = connection.claimInterface(usbInterface, true)
        if (!claimed) {
            runCatching { connection.close() }
            throw IOException("Failed to claim USB mass storage interface ${usbInterface.id}")
        }
        val setOk = connection.setInterface(usbInterface)
        val resetRes = connection.controlTransfer(0x21, REQ_BOT_RESET, 0, usbInterface.id, null, 0, 1000)
        runCatching { Thread.sleep(150) }
        val clearIn = clearHaltRaw(inEndpoint)
        val clearOut = clearHaltRaw(outEndpoint)
        val sense1 = requestSenseLogged(tag = 1)
        var tur = sendBotCommand(tag = 2, cdb = byteArrayOf(0x00, 0, 0, 0, 0, 0), dataInLen = 0)
        if (tur == 1) {
            val sense2 = requestSenseLogged(tag = 3)
            // If drive reports NOT READY (senseKey=2), issue START STOP UNIT (start=1) to wake it up.
            if (sense2.first == 2) {
                sendBotCommand(tag = 4, cdb = byteArrayOf(0x1B, 0, 0, 0, 1, 0), dataInLen = 0)
                runCatching { Thread.sleep(200) }
            }
            tur = sendBotCommand(tag = 5, cdb = byteArrayOf(0x00, 0, 0, 0, 0, 0), dataInLen = 0)
            if (tur == 1) {
                requestSenseLogged(tag = 6)
            }
        }
        Log.i(
            TAG,
            "Opened BOT session for ${usbDevice.productName}: setInterface=$setOk botReset=$resetRes " +
                "clearIn=$clearIn clearOut=$clearOut senseKey=${sense1.first} asc=${sense1.second} tur=$tur",
        )
    }

    private var lastCbwOpcode: Int = -1
    private var lastCbwTag: Int = 0

    private fun requestSenseLogged(tag: Int): Triple<Int, Int, Int> {
        val senseBuf = ByteArray(18)
        val status = sendBotCommand(tag = tag, cdb = byteArrayOf(0x03, 0, 0, 0, 18, 0), dataInLen = 18, outData = senseBuf)
        val senseKey = senseBuf[2].toInt() and 0x0F
        val asc = senseBuf[12].toInt() and 0xFF
        val ascq = senseBuf[13].toInt() and 0xFF
        Log.i(TAG, "REQUEST SENSE (tag=$tag status=$status): key=0x${senseKey.toString(16)} asc=0x${asc.toString(16)} ascq=0x${ascq.toString(16)}")
        return Triple(senseKey, asc, ascq)
    }

    private fun clearHaltRaw(endpoint: UsbEndpoint): Int =
        connection.controlTransfer(0x02, REQ_CLEAR_FEATURE, FEATURE_ENDPOINT_HALT, endpoint.address, null, 0, 1000)

    private fun sendBotCommand(
        tag: Int,
        cdb: ByteArray,
        dataInLen: Int,
        outData: ByteArray? = null,
    ): Int {
        val cbw = ByteArray(31)
        cbw[0] = 0x55 // 'U'
        cbw[1] = 0x53 // 'S'
        cbw[2] = 0x42 // 'B'
        cbw[3] = 0x43 // 'C'
        cbw[4] = (tag and 0xFF).toByte()
        cbw[5] = ((tag shr 8) and 0xFF).toByte()
        cbw[6] = ((tag shr 16) and 0xFF).toByte()
        cbw[7] = ((tag shr 24) and 0xFF).toByte()
        cbw[8] = (dataInLen and 0xFF).toByte()
        cbw[9] = ((dataInLen shr 8) and 0xFF).toByte()
        cbw[10] = ((dataInLen shr 16) and 0xFF).toByte()
        cbw[11] = ((dataInLen shr 24) and 0xFF).toByte()
        cbw[12] = if (dataInLen > 0) 0x80.toByte() else 0x00
        cbw[13] = 0 // LUN 0
        cbw[14] = cdb.size.toByte()
        System.arraycopy(cdb, 0, cbw, 15, cdb.size.coerceAtMost(16))

        if (connection.bulkTransfer(outEndpoint, cbw, cbw.size, 2000) < 0) {
            clearHaltRaw(outEndpoint)
            return -1
        }
        if (dataInLen > 0) {
            val dataBuf = outData ?: ByteArray(dataInLen)
            if (connection.bulkTransfer(inEndpoint, dataBuf, dataInLen, 2000) < 0) {
                clearHaltRaw(inEndpoint)
            }
        }
        val csw = ByteArray(13)
        var cswRead = connection.bulkTransfer(inEndpoint, csw, csw.size, 2000)
        if (cswRead < 0) {
            clearHaltRaw(inEndpoint)
            cswRead = connection.bulkTransfer(inEndpoint, csw, csw.size, 2000)
        }
        return if (cswRead >= 13) (csw[12].toInt() and 0xFF) else -2
    }

    override fun bulkOutTransfer(src: ByteBuffer): Int {
        val len = src.remaining()
        if (len <= 0) return 0
        val startPos = src.position()
        // Track CBW opcode ('USBC' header, 31 bytes) so we can safely handle libaums's buggy
        // REQUEST SENSE path if TEST UNIT READY returns CHECK CONDITION (e.g. SanDisk Extreme 55AE).
        if (len == 31 &&
            src.get(startPos) == 0x55.toByte() &&
            src.get(startPos + 1) == 0x53.toByte() &&
            src.get(startPos + 2) == 0x42.toByte() &&
            src.get(startPos + 3) == 0x43.toByte()
        ) {
            lastCbwOpcode = src.get(startPos + 15).toInt() and 0xFF
            lastCbwTag =
                (src.get(startPos + 4).toInt() and 0xFF) or
                ((src.get(startPos + 5).toInt() and 0xFF) shl 8) or
                ((src.get(startPos + 6).toInt() and 0xFF) shl 16) or
                ((src.get(startPos + 7).toInt() and 0xFF) shl 24)
        }
        val written =
            if (src.hasArray()) {
                connection.bulkTransfer(
                    outEndpoint,
                    src.array(),
                    src.arrayOffset() + startPos,
                    len,
                    UsbCommunication.TRANSFER_TIMEOUT,
                )
            } else {
                val tmp = ByteArray(len)
                src.get(tmp)
                src.position(startPos)
                connection.bulkTransfer(outEndpoint, tmp, len, UsbCommunication.TRANSFER_TIMEOUT)
            }
        if (written < 0) {
            UsbOtgManager.debugLog("BotUsb bulkOut FAIL len=$len res=$written opcode=0x${lastCbwOpcode.toString(16)}")
            throw IOException("Could not write to USB device, result == $written")
        }
        src.position(startPos + written)
        return written
    }

    override fun bulkInTransfer(dest: ByteBuffer): Int {
        val len = dest.remaining()
        if (len <= 0) return 0
        val startPos = dest.position()
        val read =
            if (dest.hasArray()) {
                connection.bulkTransfer(
                    inEndpoint,
                    dest.array(),
                    dest.arrayOffset() + startPos,
                    len,
                    UsbCommunication.TRANSFER_TIMEOUT,
                )
            } else {
                val tmp = ByteArray(len)
                val r = connection.bulkTransfer(inEndpoint, tmp, len, UsbCommunication.TRANSFER_TIMEOUT)
                if (r > 0) {
                    dest.put(tmp, 0, r)
                    return r
                }
                r
            }
        if (read < 0) {
            UsbOtgManager.debugLog("BotUsb bulkIn FAIL len=$len res=$read opcode=0x${lastCbwOpcode.toString(16)}")
            throw IOException("Could not read from USB device, result == $read")
        }
        // If libaums received CHECK CONDITION (status == 1) on a 13-byte CSW, drain REQUEST SENSE
        // ourselves here so libaums never enters its buggy ScsiBlockDevice.requestSense() (36 > 18).
        if (read == 13 &&
            dest.hasArray() &&
            dest.get(startPos) == 0x55.toByte() &&
            dest.get(startPos + 1) == 0x53.toByte() &&
            dest.get(startPos + 2) == 0x42.toByte() &&
            dest.get(startPos + 3) == 0x53.toByte() &&
            dest.get(startPos + 12) == 0x01.toByte()
        ) {
            val sense = requestSenseLogged(tag = lastCbwTag + 1000)
            if (lastCbwOpcode == 0x00) {
                Log.w(
                    TAG,
                    "TEST UNIT READY returned CHECK CONDITION (key=0x${sense.first.toString(16)} " +
                        "asc=0x${sense.second.toString(16)}); cleared sense and continuing mount",
                )
                dest.put(startPos + 12, 0x00.toByte())
            }
        }
        dest.position(startPos + read)
        return read
    }

    override fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray,
        length: Int,
    ): Int {
        val res = connection.controlTransfer(requestType, request, value, index, buffer, length, UsbCommunication.TRANSFER_TIMEOUT)
        // Dual-LUN SSDs like SanDisk Extreme 55AE expose LUN 0 = storage and LUN 1 = virtual SES
        // security enclosure (not a block device). Clamp GET_MAX_LUN to 0 so libaums mounts LUN 0 cleanly.
        if (requestType == 0xA1 && request == REQ_GET_MAX_LUN && res >= 1 && buffer.isNotEmpty() && buffer[0].toInt() > 0) {
            Log.i(TAG, "Clamping GET_MAX_LUN from ${buffer[0].toInt()} to 0 for ${usbDevice.productName}")
            buffer[0] = 0
        }
        return res
    }

    override fun resetDevice() {
        val setOk = connection.setInterface(usbInterface)
        val resetRes = connection.controlTransfer(0x21, REQ_BOT_RESET, 0, usbInterface.id, null, 0, 1000)
        runCatching { Thread.sleep(150) }
        val clearIn = clearHaltRaw(inEndpoint)
        val clearOut = clearHaltRaw(outEndpoint)
        // Drain SCSI Unit Attention after BOT reset so dual-mode SSDs (e.g. SanDisk Extreme 55AE)
        // don't immediately return CHECK CONDITION on the next command and wedge the session.
        val sense = requestSenseLogged(tag = 9001)
        val tur = sendBotCommand(tag = 9002, cdb = byteArrayOf(0x00, 0, 0, 0, 0, 0), dataInLen = 0)
        if (tur == 1) {
            requestSenseLogged(tag = 9003)
        }
        UsbOtgManager.debugLog(
            "BotUsb resetDevice: setIf=$setOk reset=$resetRes clearIn=$clearIn clearOut=$clearOut " +
                "senseKey=0x${sense.first.toString(16)} asc=0x${sense.second.toString(16)} tur=$tur",
        )
    }

    override fun clearFeatureHalt(endpoint: UsbEndpoint) {
        clearHaltRaw(endpoint)
    }

    override fun close() {
        runCatching { connection.releaseInterface(usbInterface) }
        runCatching { connection.close() }
    }
}

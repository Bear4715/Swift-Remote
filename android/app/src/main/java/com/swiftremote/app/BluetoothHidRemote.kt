package com.swiftremote.app

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import java.util.concurrent.Executor

/** Optional Bluetooth Classic HID keyboard mode. The TV must pair with this phone from its Bluetooth settings. */
internal class BluetoothHidRemote(
    private val context: Context,
    private val onStatus: (String) -> Unit
) {
    private var adapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
    private var hid: BluetoothHidDevice? = null
    private var connectedDevice: BluetoothDevice? = null
    private var registered = false

    private val descriptor = byteArrayOf(
        0x05,0x01, 0x09,0x06, 0xA1.toByte(),0x01,
        0x85.toByte(),0x01, 0x05,0x07, 0x19,0xE0.toByte(), 0x29,0xE7.toByte(),
        0x15,0x00, 0x25,0x01, 0x75,0x01, 0x95.toByte(),0x08, 0x81.toByte(),0x02,
        0x95.toByte(),0x01, 0x75,0x08, 0x81.toByte(),0x01,
        0x95.toByte(),0x05, 0x75,0x01, 0x05,0x08, 0x19,0x01, 0x29,0x05, 0x91.toByte(),0x02,
        0x95.toByte(),0x01, 0x75,0x03, 0x91.toByte(),0x01,
        0x95.toByte(),0x06, 0x75,0x08, 0x15,0x00, 0x25,0x65, 0x05,0x07,
        0x19,0x00, 0x29,0x65, 0x81.toByte(),0x00, 0xC0.toByte(),
        // Consumer controls: report ID 2, volume up/down/mute.
        0x05,0x0C, 0x09,0x01, 0xA1.toByte(),0x01, 0x85.toByte(),0x02,
        0x15,0x00, 0x25,0x01, 0x75,0x01, 0x95.toByte(),0x03,
        0x09,0xE9.toByte(), 0x09,0xEA.toByte(), 0x09,0xE2.toByte(), 0x81.toByte(),0x02,
        0x75,0x05, 0x95.toByte(),0x01, 0x81.toByte(),0x01, 0xC0.toByte()
    )

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registeredNow: Boolean) {
            registered = registeredNow
            onStatus(if (registeredNow) "Bluetooth HID ready. Pair this phone from the TV's Bluetooth settings." else "Bluetooth HID registration stopped")
            if (registeredNow) {
                val connected = hid?.connectedDevices?.firstOrNull()
                connectedDevice = connected
                if (connected != null) onStatus("Bluetooth connected to ${connected.name ?: "TV"}")
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> { connectedDevice = device; onStatus("Bluetooth connected to ${device.name ?: "TV"}") }
                BluetoothProfile.STATE_DISCONNECTED -> { if (connectedDevice == device) connectedDevice = null; onStatus("Bluetooth disconnected") }
                BluetoothProfile.STATE_CONNECTING -> onStatus("Bluetooth connecting…")
            }
        }
    }

    fun start(): Boolean {
        if (Build.VERSION.SDK_INT < 28) { onStatus("Bluetooth HID requires Android 9 or newer"); return false }
        val bt = adapter ?: run { onStatus("This phone has no Bluetooth adapter"); return false }
        if (hid != null) { onStatus("Bluetooth HID is already initialized"); return true }
        if (!bt.isEnabled) { onStatus("Turn on Bluetooth, then try again"); return false }
        return try {
            val ok = bt.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile != BluetoothProfile.HID_DEVICE) return
                    hid = proxy as BluetoothHidDevice
                    val settings = BluetoothHidDeviceAppSdpSettings(
                        "SwiftRemote", "Android TV remote", "SwiftRemote", BluetoothHidDevice.SUBCLASS1_KEYBOARD, descriptor
                    )
                    val executor: Executor = context.mainExecutor
                    val result = hid?.registerApp(settings, null, null, executor, callback) ?: false
                    if (!result) onStatus("The phone did not allow Bluetooth HID registration. Use Wi-Fi remote instead.")
                }
                override fun onServiceDisconnected(profile: Int) { hid = null; registered = false; connectedDevice = null; onStatus("Bluetooth HID service disconnected") }
            }, BluetoothProfile.HID_DEVICE)
            if (!ok) onStatus("Bluetooth HID profile is unavailable on this phone")
            ok
        } catch (e: SecurityException) {
            onStatus("Grant Nearby devices permission to use Bluetooth")
            false
        } catch (e: Throwable) {
            onStatus("Bluetooth HID unavailable: ${e.message ?: "unsupported"}")
            false
        }
    }

    fun sendKey(androidKeyCode: Int): Boolean {
        val device = connectedDevice ?: run { onStatus("Pair SwiftRemote from the TV's Bluetooth settings first"); return false }
        val profile = hid ?: return false
        val usage = when (androidKeyCode) {
            19 -> 0x52 // up
            20 -> 0x51 // down
            21 -> 0x50 // left
            22 -> 0x4F // right
            23, 66 -> 0x28 // enter
            4 -> 0x29 // escape/back
            3 -> 0x4A // home key
            82 -> 0x65 // application/menu key
            else -> 0
        }
        val consumer = when (androidKeyCode) {
            24 -> 0x01 // volume up bit
            25 -> 0x02 // volume down bit
            164 -> 0x04 // mute bit
            else -> 0
        }
        return try {
            if (usage != 0) {
                val report = byteArrayOf(0, 0, usage.toByte(), 0, 0, 0, 0, 0)
                val down = profile.sendReport(device, 1, report)
                profile.sendReport(device, 1, ByteArray(8))
                down
            } else if (consumer != 0) {
                val down = profile.sendReport(device, 2, byteArrayOf(consumer.toByte()))
                profile.sendReport(device, 2, byteArrayOf(0))
                down
            } else false
        } catch (_: SecurityException) { false }
    }

    fun close() {
        runCatching { if (registered) hid?.unregisterApp() }
        runCatching { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) }
        hid = null; connectedDevice = null; registered = false
    }
}

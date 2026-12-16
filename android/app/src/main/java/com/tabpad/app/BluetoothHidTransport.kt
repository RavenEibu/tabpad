package com.tabpad.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.util.concurrent.Executors

/**
 * Native Bluetooth HID Precision Touchpad + Consumer Control transport (Android 9+ / API 28+).
 * Zero host software needed: Linux (hid-multitouch/libinput), Windows (PTP), and macOS recognize it as hardware.
 */
@SuppressLint("MissingPermission")
class BluetoothHidTransport(
    private val context: Context,
    private val prefs: TabPadPrefs,
    private val onConnectionChanged: (Boolean, String?) -> Unit
) : TouchpadTransport {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tabpad-bt-hid").apply { priority = Thread.MAX_PRIORITY }
    }

    private val btAdapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    @Volatile private var hidDevice: BluetoothHidDevice? = null
    @Volatile private var connectedHost: BluetoothDevice? = null
    @Volatile private var isRegistered = false
    @Volatile private var started = false

    private var inputMode: Byte = 0x03 // Precision Touchpad
    private var selectiveMode: Byte = 0x03 // Surface + Button enabled

    // Pre-allocated report buffers (zero allocations on hot path)
    private val touchReport = ByteArray(HidDescriptor.TOUCHPAD_REPORT_SIZE)
    private val mediaDownReport = ByteArray(1)
    private val mediaUpReport = byteArrayOf(0)

    // Previous active pointers to emit explicit Tip Switch = 0 on lift
    private val prevIds = IntArray(HidDescriptor.MAX_CONTACTS)
    private val prevXs = IntArray(HidDescriptor.MAX_CONTACTS)
    private val prevYs = IntArray(HidDescriptor.MAX_CONTACTS)
    private var prevCount = 0

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            isRegistered = registered
            if (registered) {
                val target = pluggedDevice ?: findPreferredHost()
                if (target != null) {
                    try {
                        hidDevice?.connect(target)
                    } catch (_: Exception) {
                    }
                }
            } else {
                connectedHost = null
                onConnectionChanged(false, null)
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedHost = device
                    if (device != null) {
                        prefs.lastBtAddress = device.address
                    }
                    onConnectionChanged(true, safeName(device))
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (connectedHost?.address == device?.address) {
                        connectedHost = null
                        prevCount = 0
                        onConnectionChanged(false, null)
                    }
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            val hid = hidDevice ?: return
            if (device == null) return
            val reportId = id.toInt() and 0xFF
            when (reportId) {
                HidDescriptor.REPORT_ID_CAPS ->
                    hid.replyReport(device, type, id, byteArrayOf(HidDescriptor.MAX_CONTACTS.toByte()))
                HidDescriptor.REPORT_ID_INPUT_MODE ->
                    hid.replyReport(device, type, id, byteArrayOf(inputMode))
                HidDescriptor.REPORT_ID_SELECTIVE ->
                    hid.replyReport(device, type, id, byteArrayOf(selectiveMode))
                HidDescriptor.REPORT_ID_THQA ->
                    hid.replyReport(device, type, id, HidDescriptor.THQA_CERT_BLOB)
                else ->
                    hid.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID)
            }
        }

        override fun onSetReport(device: BluetoothDevice?, type: Byte, id: Byte, data: ByteArray?) {
            val hid = hidDevice ?: return
            if (device == null) return
            val reportId = id.toInt() and 0xFF
            if (data != null && data.isNotEmpty()) {
                when (reportId) {
                    HidDescriptor.REPORT_ID_INPUT_MODE -> inputMode = data[0]
                    HidDescriptor.REPORT_ID_SELECTIVE -> selectiveMode = data[0]
                }
            }
            hid.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
        }
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            val hid = proxy as BluetoothHidDevice
            hidDevice = hid
            if (started) {
                registerHidApp(hid)
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            hidDevice = null
            connectedHost = null
            isRegistered = false
            onConnectionChanged(false, null)
        }
    }

    private fun registerHidApp(hid: BluetoothHidDevice) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "TabPad Trackpad",
            "Multitouch Precision Trackpad",
            "TabPad",
            BluetoothHidDevice.SUBCLASS1_MOUSE,
            HidDescriptor.REPORT_MAP
        )
        val qos = BluetoothHidDeviceAppQosSettings(
            BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
            800, 9, 0, 4000, 4000
        )
        try {
            hid.registerApp(sdp, null, qos, executor, hidCallback)
        } catch (_: Exception) {
        }
    }

    private fun safeName(device: BluetoothDevice?): String {
        if (device == null) return "PC"
        return try {
            device.name?.takeIf { it.isNotBlank() } ?: device.address
        } catch (_: Exception) {
            "PC"
        }
    }

    private fun findPreferredHost(): BluetoothDevice? {
        val adapter = btAdapter ?: return null
        val saved = prefs.lastBtAddress
        val bonded = try {
            adapter.bondedDevices
        } catch (_: Exception) {
            null
        } ?: return null

        if (!saved.isNullOrBlank()) {
            bonded.firstOrNull { it.address == saved }?.let { return it }
        }
        return null
    }

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && btAdapter != null

    fun isBluetoothEnabled(): Boolean = btAdapter?.isEnabled == true

    fun bondedDevices(): List<Pair<String, String>> {
        val adapter = btAdapter ?: return emptyList()
        return try {
            adapter.bondedDevices.map { safeName(it) to it.address }.sortedBy { it.first.lowercase() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun connectToAddress(address: String) {
        prefs.lastBtAddress = address
        val adapter = btAdapter ?: return
        val hid = hidDevice ?: return
        try {
            val dev = adapter.getRemoteDevice(address)
            connectedHost?.let { old ->
                if (old.address != address) {
                    try { hid.disconnect(old) } catch (_: Exception) {}
                }
            }
            hid.connect(dev)
        } catch (_: Exception) {
        }
    }

    override fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (started) return
        started = true
        val adapter = btAdapter ?: return
        if (!adapter.isEnabled) {
            onConnectionChanged(false, null)
            return
        }
        val hid = hidDevice
        if (hid != null) {
            if (!isRegistered) {
                registerHidApp(hid)
            } else {
                findPreferredHost()?.let {
                    try { hid.connect(it) } catch (_: Exception) {}
                }
            }
        } else {
            try {
                adapter.getProfileProxy(context, profileListener, BluetoothProfile.HID_DEVICE)
            } catch (_: Exception) {
            }
        }
    }

    override fun reconnect() {
        val hid = hidDevice ?: run {
            started = false
            start()
            return
        }
        val target = connectedHost ?: findPreferredHost()
        if (target != null) {
            try {
                hid.disconnect(target)
                hid.connect(target)
            } catch (_: Exception) {
            }
        }
    }

    override fun stop() {
        started = false
        val hid = hidDevice
        val host = connectedHost
        if (hid != null && host != null) {
            try { hid.disconnect(host) } catch (_: Exception) {}
        }
        if (hid != null && isRegistered) {
            try { hid.unregisterApp() } catch (_: Exception) {}
        }
        connectedHost = null
        isRegistered = false
        prevCount = 0
        onConnectionChanged(false, null)
    }

    fun shutdown() {
        stop()
        val adapter = btAdapter
        val hid = hidDevice
        if (adapter != null && hid != null) {
            try { adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) } catch (_: Exception) {}
        }
        hidDevice = null
    }

    override fun statusLabel(): String {
        val host = connectedHost
        return if (host != null) {
            "BT · ${safeName(host)}"
        } else if (!isBluetoothEnabled()) {
            "BT · Bluetooth apagado"
        } else {
            "BT · Esperando PC..."
        }
    }

    @Synchronized
    override fun sendTouchFrame(
        count: Int,
        ids: IntArray,
        xs: IntArray,
        ys: IntArray,
        isMoveOnly: Boolean
    ) {
        val hid = hidDevice ?: return
        val host = connectedHost ?: return

        val clamped = count.coerceAtMost(HidDescriptor.MAX_CONTACTS)
        touchReport.fill(0)

        var slot = 0

        // 1. Write currently active contacts (Tip Switch = 1, Confidence = 1)
        for (i in 0 until clamped) {
            val base = slot * 5
            val cid = ids[i] and 0x3F
            val x = xs[i].coerceIn(0, 4095)
            val y = ys[i].coerceIn(0, 2559)
            touchReport[base] = (0x03 or (cid shl 2)).toByte()
            touchReport[base + 1] = (x and 0xFF).toByte()
            touchReport[base + 2] = ((x ushr 8) and 0xFF).toByte()
            touchReport[base + 3] = (y and 0xFF).toByte()
            touchReport[base + 4] = ((y ushr 8) and 0xFF).toByte()
            slot++
        }

        // 2. Append any lifted contacts from previous frame with Tip Switch = 0, Confidence = 1
        for (p in 0 until prevCount) {
            if (slot >= HidDescriptor.MAX_CONTACTS) break
            val pid = prevIds[p]
            var stillDown = false
            for (i in 0 until clamped) {
                if (ids[i] == pid) {
                    stillDown = true
                    break
                }
            }
            if (!stillDown) {
                val base = slot * 5
                val cid = pid and 0x3F
                val x = prevXs[p]
                val y = prevYs[p]
                touchReport[base] = (0x02 or (cid shl 2)).toByte() // tip=0, conf=1
                touchReport[base + 1] = (x and 0xFF).toByte()
                touchReport[base + 2] = ((x ushr 8) and 0xFF).toByte()
                touchReport[base + 3] = (y and 0xFF).toByte()
                touchReport[base + 4] = ((y ushr 8) and 0xFF).toByte()
                slot++
            }
        }

        // Scan time in 100us units (10 ticks per ms)
        val scanTime = ((SystemClock.uptimeMillis() * 10L) and 0xFFFFL).toInt()
        touchReport[25] = (scanTime and 0xFF).toByte()
        touchReport[26] = ((scanTime ushr 8) and 0xFF).toByte()
        touchReport[27] = slot.toByte() // Contact Count
        touchReport[28] = 0             // Physical button

        // Save current active contacts for next lift diff
        prevCount = clamped
        for (i in 0 until clamped) {
            prevIds[i] = ids[i]
            prevXs[i] = xs[i].coerceIn(0, 4095)
            prevYs[i] = ys[i].coerceIn(0, 2559)
        }

        if (slot > 0) {
            try {
                hid.sendReport(host, HidDescriptor.REPORT_ID_TOUCHPAD, touchReport)
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    override fun sendMediaAction(action: Int) {
        val hid = hidDevice ?: return
        val host = connectedHost ?: return
        val mask: Byte = when (action) {
            1 -> 0x01 // Volume Increment
            2 -> 0x02 // Volume Decrement
            3 -> 0x04 // Mute
            else -> return
        }
        mediaDownReport[0] = mask
        try {
            hid.sendReport(host, HidDescriptor.REPORT_ID_MEDIA, mediaDownReport)
            hid.sendReport(host, HidDescriptor.REPORT_ID_MEDIA, mediaUpReport)
        } catch (_: Exception) {
        }
    }
}

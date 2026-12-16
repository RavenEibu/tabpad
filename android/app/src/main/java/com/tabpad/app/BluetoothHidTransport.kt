package com.tabpad.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors

@SuppressLint("MissingPermission")
class BluetoothHidTransport(
    private val context: Context,
    private val prefs: TabPadPrefs,
    private val onConnectionChanged: (Boolean, String?) -> Unit
) : TouchpadTransport {

    companion object {
        private const val TAG = "TabPadBT"
    }

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tabpad-bt-hid").apply { priority = Thread.MAX_PRIORITY }
    }

    private val btAdapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    @Volatile private var hidDevice: BluetoothHidDevice? = null
    @Volatile private var connectedHost: BluetoothDevice? = null
    @Volatile private var connectingName: String? = null
    @Volatile private var isRegistered = false
    @Volatile private var registerError: String? = null
    @Volatile private var started = false

    private var inputMode: Byte = 0x03 // Precision Touchpad
    private var selectiveMode: Byte = 0x03 // Surface + Button enabled

    private val touchReport = ByteArray(HidDescriptor.TOUCHPAD_REPORT_SIZE)
    private val mediaDownReport = ByteArray(1)
    private val mediaUpReport = byteArrayOf(0)

    private val prevIds = IntArray(HidDescriptor.MAX_CONTACTS)
    private val prevXs = IntArray(HidDescriptor.MAX_CONTACTS)
    private val prevYs = IntArray(HidDescriptor.MAX_CONTACTS)
    private var prevCount = 0

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            Log.i(TAG, "onAppStatusChanged registered=$registered plugged=${pluggedDevice?.address}")
            isRegistered = registered
            if (registered) {
                registerError = null
                val target = pluggedDevice ?: findPreferredHost()
                if (target != null) {
                    connectingName = safeName(target)
                    onConnectionChanged(false, null)
                    try {
                        val ok = hidDevice?.connect(target) ?: false
                        Log.i(TAG, "connect(${target.address}) -> $ok")
                    } catch (e: Exception) {
                        Log.e(TAG, "connect failed", e)
                    }
                } else {
                    connectingName = null
                    onConnectionChanged(false, null)
                }
            } else {
                connectedHost = null
                connectingName = null
                onConnectionChanged(false, null)
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            Log.i(TAG, "onConnectionStateChanged dev=${device?.address} state=$state")
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedHost = device
                    connectingName = null
                    if (device != null) {
                        prefs.lastBtAddress = device.address
                    }
                    onConnectionChanged(true, safeName(device))
                }
                BluetoothProfile.STATE_CONNECTING -> {
                    connectingName = safeName(device)
                    onConnectionChanged(false, null)
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (connectedHost?.address == device?.address) {
                        connectedHost = null
                        prevCount = 0
                    }
                    connectingName = null
                    onConnectionChanged(false, null)
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            val hid = hidDevice ?: return
            if (device == null) return
            val reportId = id.toInt() and 0xFF
            Log.d(TAG, "onGetReport type=$type id=$reportId buf=$bufferSize")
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
            Log.d(TAG, "onSetReport type=$type id=$reportId len=${data?.size ?: 0}")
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
            Log.i(TAG, "HID_DEVICE proxy connected, started=$started")
            val hid = proxy as BluetoothHidDevice
            hidDevice = hid
            if (started) {
                registerHidApp(hid)
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            Log.w(TAG, "HID_DEVICE proxy disconnected")
            hidDevice = null
            connectedHost = null
            connectingName = null
            isRegistered = false
            onConnectionChanged(false, null)
        }
    }

    private fun registerHidApp(hid: BluetoothHidDevice) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val desc = HidDescriptor.REPORT_MAP
        Log.i(TAG, "registerHidApp descriptorLen=${desc.size}")
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "TabPad Trackpad",
            "Multitouch Precision Trackpad",
            "TabPad",
            BluetoothHidDevice.SUBCLASS1_MOUSE,
            desc
        )
        try {
            val ok = hid.registerApp(sdp, null, null, executor, hidCallback)
            Log.i(TAG, "hid.registerApp returned $ok")
            if (!ok) {
                registerError = "registerApp rechazado"
                onConnectionChanged(false, null)
            }
        } catch (e: Exception) {
            Log.e(TAG, "hid.registerApp threw", e)
            registerError = e.javaClass.simpleName
            onConnectionChanged(false, null)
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
        val hid = hidDevice ?: run {
            start()
            return
        }
        if (!isRegistered) {
            registerHidApp(hid)
            return
        }
        try {
            val dev = adapter.getRemoteDevice(address)
            connectingName = safeName(dev)
            onConnectionChanged(false, null)
            connectedHost?.let { old ->
                if (old.address != address) {
                    try { hid.disconnect(old) } catch (_: Exception) {}
                }
            }
            val ok = hid.connect(dev)
            Log.i(TAG, "connectToAddress($address) -> $ok")
        } catch (e: Exception) {
            Log.e(TAG, "connectToAddress failed", e)
        }
    }

    override fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val adapter = btAdapter ?: return
        if (!adapter.isEnabled) {
            onConnectionChanged(false, null)
            return
        }
        started = true
        val hid = hidDevice
        if (hid != null) {
            if (!isRegistered) {
                registerHidApp(hid)
            } else if (connectedHost == null) {
                findPreferredHost()?.let {
                    connectingName = safeName(it)
                    try { hid.connect(it) } catch (_: Exception) {}
                }
            }
        } else {
            try {
                val ok = adapter.getProfileProxy(context, profileListener, BluetoothProfile.HID_DEVICE)
                Log.i(TAG, "getProfileProxy(HID_DEVICE) -> $ok")
            } catch (e: Exception) {
                Log.e(TAG, "getProfileProxy failed", e)
            }
        }
    }

    override fun reconnect() {
        val hid = hidDevice ?: run {
            started = false
            start()
            return
        }
        if (!isRegistered) {
            registerHidApp(hid)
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
        connectingName = null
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

    override fun rttMs(): Float = -1f

    override fun statusLabel(): String {
        val host = connectedHost
        val err = registerError
        val conn = connectingName
        return when {
            host != null -> "BT · ${safeName(host)}"
            !isBluetoothEnabled() -> "BT · Bluetooth apagado"
            err != null -> "BT · Error ($err)"
            conn != null -> "BT · Conectando a $conn..."
            isRegistered -> "BT · Listo · Elegí PC en ···"
            else -> "BT · Iniciando HID..."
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
                touchReport[base] = (0x02 or (cid shl 2)).toByte()
                touchReport[base + 1] = (x and 0xFF).toByte()
                touchReport[base + 2] = ((x ushr 8) and 0xFF).toByte()
                touchReport[base + 3] = (y and 0xFF).toByte()
                touchReport[base + 4] = ((y ushr 8) and 0xFF).toByte()
                slot++
            }
        }

        val scanTime = ((SystemClock.uptimeMillis() * 10L) and 0xFFFFL).toInt()
        touchReport[25] = (scanTime and 0xFF).toByte()
        touchReport[26] = ((scanTime ushr 8) and 0xFF).toByte()
        touchReport[27] = slot.toByte()
        touchReport[28] = 0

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
            1 -> 0x01
            2 -> 0x02
            3 -> 0x04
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

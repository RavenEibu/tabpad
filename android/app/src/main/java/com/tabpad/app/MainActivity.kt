package com.tabpad.app

import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.sidesheet.SideSheetDialog
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: TabPadPrefs
    private lateinit var haptics: HapticEngine
    private lateinit var touchpadView: TouchpadView
    private val sendQueue = LinkedBlockingQueue<ByteArray>(128)
    @Volatile
    private var running = false
    @Volatile
    private var forceReconnect = false
    private var activeSocket: Socket? = null
    private var workerThread: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = TabPadPrefs(this)
        haptics = HapticEngine(this, prefs)
        applyKeepScreenOn()

        touchpadView = TouchpadView(
            context = this,
            prefs = prefs,
            haptics = haptics,
            onFrame = { frame ->
                if (!sendQueue.offer(frame)) {
                    sendQueue.poll()
                    sendQueue.offer(frame)
                }
            },
            onMenuClick = { showSideSheetMenu() }
        )
        setContentView(touchpadView)
        hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        startNetworkLoop()
    }

    override fun onPause() {
        stopNetworkLoop()
        super.onPause()
    }

    private fun applyKeepScreenOn() {
        if (prefs.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun showSideSheetMenu() {
        val sheet = SideSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.side_sheet_menu, null)
        sheet.setContentView(view)

        val statusDot = view.findViewById<View>(R.id.statusDot)
        val tvStatus = view.findViewById<TextView>(R.id.tvConnectionStatus)
        val btnClose = view.findViewById<MaterialButton>(R.id.btnCloseSheet)
        val btnReconnect = view.findViewById<MaterialButton>(R.id.btnReconnect)

        val tvNoVib = view.findViewById<TextView>(R.id.tvNoVibratorNote)
        val switchHaptics = view.findViewById<MaterialSwitch>(R.id.switchHaptics)
        val toggleStrength = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleHapticStrength)
        val switchHapticTouch = view.findViewById<MaterialSwitch>(R.id.switchHapticTouch)
        val switchHapticMultitouch = view.findViewById<MaterialSwitch>(R.id.switchHapticMultitouch)

        val switchStrictOled = view.findViewById<MaterialSwitch>(R.id.switchStrictOled)
        val switchTouchFeedback = view.findViewById<MaterialSwitch>(R.id.switchTouchFeedback)
        val switchKeepScreenOn = view.findViewById<MaterialSwitch>(R.id.switchKeepScreenOn)

        val connected = touchpadView.isConnected
        statusDot.setBackgroundColor(if (connected) Color.parseColor("#22C55E") else Color.parseColor("#F59E0B"))
        tvStatus.text = if (connected) "USB · Conectado" else "Esperando PC..."

        if (!haptics.hasVibrator) {
            tvNoVib.visibility = View.VISIBLE
        }

        fun updateHapticSubControls(enabled: Boolean) {
            toggleStrength.isEnabled = enabled
            for (i in 0 until toggleStrength.childCount) {
                toggleStrength.getChildAt(i).isEnabled = enabled
            }
            switchHapticTouch.isEnabled = enabled
            switchHapticMultitouch.isEnabled = enabled
        }

        switchHaptics.isChecked = prefs.hapticsEnabled
        val initialStrengthId = when (prefs.hapticStrength) {
            0 -> R.id.btnHapticLow
            2 -> R.id.btnHapticHigh
            else -> R.id.btnHapticMedium
        }
        toggleStrength.check(initialStrengthId)
        switchHapticTouch.isChecked = prefs.hapticOnTouch
        switchHapticMultitouch.isChecked = prefs.hapticOnMultitouch
        updateHapticSubControls(prefs.hapticsEnabled)

        switchStrictOled.isChecked = prefs.strictOledMode
        switchTouchFeedback.isChecked = prefs.showTouchFeedback
        switchKeepScreenOn.isChecked = prefs.keepScreenOn

        btnClose.setOnClickListener { sheet.dismiss() }
        btnReconnect.setOnClickListener {
            forceReconnect = true
            try { activeSocket?.close() } catch (_: Exception) {}
            touchpadView.flashHud()
            sheet.dismiss()
        }

        switchHaptics.setOnCheckedChangeListener { _, isChecked ->
            prefs.hapticsEnabled = isChecked
            updateHapticSubControls(isChecked)
            if (isChecked) haptics.preview(view)
        }

        toggleStrength.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.hapticStrength = when (checkedId) {
                R.id.btnHapticLow -> 0
                R.id.btnHapticHigh -> 2
                else -> 1
            }
            if (prefs.hapticsEnabled) haptics.preview(view)
        }

        switchHapticTouch.setOnCheckedChangeListener { _, isChecked ->
            prefs.hapticOnTouch = isChecked
            if (isChecked && prefs.hapticsEnabled) haptics.preview(view)
        }

        switchHapticMultitouch.setOnCheckedChangeListener { _, isChecked ->
            prefs.hapticOnMultitouch = isChecked
            if (isChecked && prefs.hapticsEnabled) haptics.preview(view)
        }

        switchStrictOled.setOnCheckedChangeListener { _, isChecked ->
            prefs.strictOledMode = isChecked
            touchpadView.refreshAppearance()
        }

        switchTouchFeedback.setOnCheckedChangeListener { _, isChecked ->
            prefs.showTouchFeedback = isChecked
            touchpadView.refreshAppearance()
        }

        switchKeepScreenOn.setOnCheckedChangeListener { _, isChecked ->
            prefs.keepScreenOn = isChecked
            applyKeepScreenOn()
        }

        sheet.setOnDismissListener {
            hideSystemBars()
            touchpadView.flashHud()
        }
        sheet.show()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, touchpadView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun startNetworkLoop() {
        if (running) return
        running = true
        workerThread = Thread({
            while (running) {
                var socket: Socket? = null
                try {
                    socket = Socket()
                    socket.tcpNoDelay = true
                    socket.connect(InetSocketAddress("127.0.0.1", 6969), 1500)
                    activeSocket = socket
                    val out: OutputStream = socket.getOutputStream()
                    touchpadView.isConnected = true
                    sendQueue.clear()

                    while (running && !socket.isClosed && !forceReconnect) {
                        val frame = sendQueue.take()
                        out.write(frame)
                        out.flush()
                    }
                    forceReconnect = false
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    touchpadView.isConnected = false
                    try {
                        Thread.sleep(600)
                    } catch (_: InterruptedException) {
                        break
                    }
                } finally {
                    activeSocket = null
                    touchpadView.isConnected = false
                    try {
                        socket?.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }, "tabpad-usb-sender").apply { start() }
    }

    private fun stopNetworkLoop() {
        running = false
        try { activeSocket?.close() } catch (_: Exception) {}
        workerThread?.interrupt()
        workerThread = null
        touchpadView.isConnected = false
    }
}

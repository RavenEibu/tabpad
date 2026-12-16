package com.tabpad.app

import android.os.Bundle
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue

class MainActivity : AppCompatActivity() {

    private lateinit var touchpadView: TouchpadView
    private val sendQueue = LinkedBlockingQueue<ByteArray>(128)
    @Volatile
    private var running = false
    @Volatile
    private var forceReconnect = false
    private var activeSocket: Socket? = null
    private var workerThread: Thread? = null
    private var keepScreenOn = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        touchpadView = TouchpadView(
            context = this,
            onFrame = { frame ->
                if (!sendQueue.offer(frame)) {
                    sendQueue.poll()
                    sendQueue.offer(frame)
                }
            },
            onMenuClick = { showMenu() }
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

    private fun showMenu() {
        val status = if (touchpadView.isConnected) "USB · Conectado" else "Esperando PC..."
        val items = arrayOf(
            "Estado: $status",
            "Feedback táctil: ${if (touchpadView.showTouchFeedback) "Activado" else "Desactivado"}",
            "Modo OLED estricto (oculta ···): ${if (touchpadView.strictOledMode) "Sí" else "No"}",
            "Mantener pantalla encendida: ${if (keepScreenOn) "Sí" else "No"}",
            "Reconectar USB"
        )
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("TabPad")
            .setItems(items) { _, which ->
                when (which) {
                    1 -> touchpadView.showTouchFeedback = !touchpadView.showTouchFeedback
                    2 -> touchpadView.strictOledMode = !touchpadView.strictOledMode
                    3 -> {
                        keepScreenOn = !keepScreenOn
                        if (keepScreenOn) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        }
                    }
                    4 -> {
                        forceReconnect = true
                        try { activeSocket?.close() } catch (_: Exception) {}
                        touchpadView.flashHud()
                    }
                }
                hideSystemBars()
            }
            .setOnDismissListener { hideSystemBars() }
            .show()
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

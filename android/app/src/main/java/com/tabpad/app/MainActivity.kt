package com.tabpad.app

import android.os.Bundle
import android.view.WindowManager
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
    private var workerThread: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        touchpadView = TouchpadView(this) { frame ->
            if (!sendQueue.offer(frame)) {
                sendQueue.poll()
                sendQueue.offer(frame)
            }
        }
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
                    val out: OutputStream = socket.getOutputStream()
                    touchpadView.isConnected = true
                    sendQueue.clear()

                    while (running && !socket.isClosed) {
                        val frame = sendQueue.take()
                        out.write(frame)
                        out.flush()
                    }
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
        workerThread?.interrupt()
        workerThread = null
        touchpadView.isConnected = false
    }
}

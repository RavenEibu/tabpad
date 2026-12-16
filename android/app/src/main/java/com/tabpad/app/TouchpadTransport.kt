package com.tabpad.app

/**
 * Common transport interface implemented by both USB (FrameTransport)
 * and Bluetooth HID Precision Touchpad (BluetoothHidTransport).
 */
interface TouchpadTransport {
    fun sendTouchFrame(
        count: Int,
        ids: IntArray,
        xs: IntArray,
        ys: IntArray,
        isMoveOnly: Boolean
    )

    fun sendMediaAction(action: Int)
    fun start()
    fun reconnect()
    fun stop()
    fun statusLabel(): String
    fun rttMs(): Float
}

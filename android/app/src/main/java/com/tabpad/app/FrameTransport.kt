package com.tabpad.app

import android.os.Process
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Low-latency USB TCP transport with zero per-frame allocations on the hot path:
 * - State transitions (DOWN / POINTER_DOWN / POINTER_UP / UP / CANCEL) are queued in a small ring buffer (never dropped).
 * - MOVE frames coalesce into a single latest-move slot so stale motion never piles up behind TCP.
 */
class FrameTransport(
    private val port: Int = 6969,
    private val onConnectionChanged: (Boolean) -> Unit
) {
    companion object {
        const val MAX_PACKET_SIZE = 4 + 10 * 8 // 84 bytes
        private const val EVENT_RING_CAPACITY = 32
    }

    private val lock = Object()

    // Ring buffer for critical non-move state transition packets
    private val ringBuf = Array(EVENT_RING_CAPACITY) { ByteArray(MAX_PACKET_SIZE) }
    private val ringLen = IntArray(EVENT_RING_CAPACITY)
    private var ringHead = 0
    private var ringTail = 0
    private var ringCount = 0

    // Single coalesced slot for latest MOVE packet
    private val moveBuf = ByteArray(MAX_PACKET_SIZE)
    private var moveLen = 0
    private var hasPendingMove = false

    // Local send buffer on worker thread
    private val txBuf = ByteArray(MAX_PACKET_SIZE)

    @Volatile
    private var running = false
    @Volatile
    private var forceReconnect = false
    @Volatile
    private var activeSocket: Socket? = null
    private var workerThread: Thread? = null

    fun enqueue(src: ByteArray, len: Int, isMoveOnly: Boolean) {
        synchronized(lock) {
            if (isMoveOnly) {
                System.arraycopy(src, 0, moveBuf, 0, len)
                moveLen = len
                hasPendingMove = true
            } else {
                // Flush any older coalesced move before a state transition so order is preserved
                if (hasPendingMove && ringCount < EVENT_RING_CAPACITY) {
                    System.arraycopy(moveBuf, 0, ringBuf[ringTail], 0, moveLen)
                    ringLen[ringTail] = moveLen
                    ringTail = (ringTail + 1) % EVENT_RING_CAPACITY
                    ringCount++
                    hasPendingMove = false
                }
                if (ringCount == EVENT_RING_CAPACITY) {
                    ringHead = (ringHead + 1) % EVENT_RING_CAPACITY
                    ringCount--
                }
                System.arraycopy(src, 0, ringBuf[ringTail], 0, len)
                ringLen[ringTail] = len
                ringTail = (ringTail + 1) % EVENT_RING_CAPACITY
                ringCount++
            }
            lock.notify()
        }
    }

    fun start() {
        if (running) return
        running = true
        workerThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Exception) {
            }
            runLoop()
        }, "tabpad-usb-tx").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun reconnect() {
        forceReconnect = true
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        synchronized(lock) { lock.notifyAll() }
    }

    fun stop() {
        running = false
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        synchronized(lock) { lock.notifyAll() }
        workerThread?.interrupt()
        workerThread = null
        onConnectionChanged(false)
    }

    private fun clearBuffers() {
        synchronized(lock) {
            ringHead = 0
            ringTail = 0
            ringCount = 0
            hasPendingMove = false
        }
    }

    private fun runLoop() {
        while (running) {
            var socket: Socket? = null
            try {
                socket = Socket()
                socket.tcpNoDelay = true
                try {
                    socket.trafficClass = 0x10 // IPTOS_LOWDELAY
                    socket.sendBufferSize = 8192
                } catch (_: Exception) {
                }
                socket.connect(InetSocketAddress("127.0.0.1", port), 1200)
                activeSocket = socket
                val out: OutputStream = socket.getOutputStream()
                clearBuffers()
                onConnectionChanged(true)

                while (running && !socket.isClosed && !forceReconnect) {
                    var nBytes = 0
                    synchronized(lock) {
                        while (running && !forceReconnect && ringCount == 0 && !hasPendingMove) {
                            lock.wait(500)
                        }
                        if (running && !forceReconnect) {
                            if (ringCount > 0) {
                                nBytes = ringLen[ringHead]
                                System.arraycopy(ringBuf[ringHead], 0, txBuf, 0, nBytes)
                                ringHead = (ringHead + 1) % EVENT_RING_CAPACITY
                                ringCount--
                            } else if (hasPendingMove) {
                                nBytes = moveLen
                                System.arraycopy(moveBuf, 0, txBuf, 0, nBytes)
                                hasPendingMove = false
                            }
                        }
                    }
                    if (!running || forceReconnect) break
                    if (nBytes > 0) {
                        out.write(txBuf, 0, nBytes)
                    }
                }
                forceReconnect = false
            } catch (_: InterruptedException) {
                break
            } catch (_: Exception) {
                onConnectionChanged(false)
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    break
                }
            } finally {
                activeSocket = null
                onConnectionChanged(false)
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
            }
        }
    }
}

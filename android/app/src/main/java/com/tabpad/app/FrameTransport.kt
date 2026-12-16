package com.tabpad.app

import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

class FrameTransport(
    private val port: Int = 6969,
    private val onConnectionChanged: (Boolean) -> Unit,
    private val onOpenRgbSync: (mode: Int, r: Int, g: Int, b: Int) -> Unit
) : TouchpadTransport {
    companion object {
        const val MAX_PACKET_SIZE = 4 + 10 * 8 // 84 bytes
        private const val EVENT_RING_CAPACITY = 32
        private const val PING_INTERVAL_MS = 800L
        private const val PONG_TIMEOUT_MS = 2200
        private const val MAGIC: Byte = 0x54
        private const val RGB_SYNC_MAGIC: Int = 0x55
        private const val VERSION: Byte = 1
        private const val MEDIA_COUNT: Byte = 0xFE.toByte()
        private const val PING_COUNT: Byte = 0xFF.toByte()

        const val ORGB_OFF = 0
        const val ORGB_STATIC = 1
        const val ORGB_BREATHING = 2
        const val ORGB_RAINBOW = 3
        const val ORGB_UNAVAIL = 0xFF
    }

    private val lock = Object()

    private val ringBuf = Array(EVENT_RING_CAPACITY) { ByteArray(MAX_PACKET_SIZE) }
    private val ringLen = IntArray(EVENT_RING_CAPACITY)
    private var ringHead = 0
    private var ringTail = 0
    private var ringCount = 0

    private val moveBuf = ByteArray(MAX_PACKET_SIZE)
    private var moveLen = 0
    private var hasPendingMove = false

    private val encodeBuf = ByteArray(MAX_PACKET_SIZE)
    private val mediaBuf = byteArrayOf(MAGIC, VERSION, MEDIA_COUNT, 0)
    private val txBuf = ByteArray(MAX_PACKET_SIZE)
    private val pingPacket = byteArrayOf(MAGIC, VERSION, PING_COUNT, 0)

    @Volatile private var running = false
    @Volatile private var connected = false
    @Volatile private var forceReconnect = false
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var lastPingSentNs: Long = 0L
    @Volatile private var measuredRttMs: Float = -1f
    private var workerThread: Thread? = null

    override fun sendTouchFrame(
        count: Int,
        ids: IntArray,
        xs: IntArray,
        ys: IntArray,
        isMoveOnly: Boolean
    ) {
        val c = count.coerceIn(0, 10)
        encodeBuf[0] = MAGIC
        encodeBuf[1] = VERSION
        encodeBuf[2] = c.toByte()
        encodeBuf[3] = 0
        var offset = 4
        for (i in 0 until c) {
            val pid = ids[i]
            val ix = xs[i]
            val iy = ys[i]
            encodeBuf[offset] = (pid and 0xFF).toByte()
            encodeBuf[offset + 1] = ((pid ushr 8) and 0xFF).toByte()
            encodeBuf[offset + 2] = ((pid ushr 16) and 0xFF).toByte()
            encodeBuf[offset + 3] = ((pid ushr 24) and 0xFF).toByte()
            encodeBuf[offset + 4] = (ix and 0xFF).toByte()
            encodeBuf[offset + 5] = ((ix ushr 8) and 0xFF).toByte()
            encodeBuf[offset + 6] = (iy and 0xFF).toByte()
            encodeBuf[offset + 7] = ((iy ushr 8) and 0xFF).toByte()
            offset += 8
        }
        enqueue(encodeBuf, offset, isMoveOnly)
    }

    override fun sendMediaAction(action: Int) {
        mediaBuf[3] = action.toByte()
        enqueue(mediaBuf, 4, isMoveOnly = false)
    }

    override fun rttMs(): Float = measuredRttMs

    override fun statusLabel(): String = if (connected) {
        if (measuredRttMs >= 0f) "USB · Conectado (${String.format("%.1f", measuredRttMs)} ms)" else "USB · Conectado"
    } else "USB · Esperando PC..."

    private fun enqueue(src: ByteArray, len: Int, isMoveOnly: Boolean) {
        synchronized(lock) {
            if (isMoveOnly) {
                System.arraycopy(src, 0, moveBuf, 0, len)
                moveLen = len
                hasPendingMove = true
            } else {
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

    override fun start() {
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

    override fun reconnect() {
        forceReconnect = true
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        synchronized(lock) { lock.notifyAll() }
    }

    override fun stop() {
        running = false
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        synchronized(lock) { lock.notifyAll() }
        workerThread?.interrupt()
        workerThread = null
        connected = false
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

    private fun readExact(inp: InputStream, buf: ByteArray, len: Int): Boolean {
        var got = 0
        while (got < len) {
            val n = inp.read(buf, got, len - got)
            if (n < 0) return false
            got += n
        }
        return true
    }

    private fun runLoop() {
        while (running) {
            var socket: Socket? = null
            var rxThread: Thread? = null
            try {
                socket = Socket()
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.soTimeout = PONG_TIMEOUT_MS
                try {
                    socket.trafficClass = 0x10
                    socket.sendBufferSize = 8192
                } catch (_: Exception) {
                }
                socket.connect(InetSocketAddress("127.0.0.1", port), 1000)
                activeSocket = socket

                val out: OutputStream = socket.getOutputStream()
                val inp: InputStream = socket.getInputStream()

                lastPingSentNs = SystemClock.elapsedRealtimeNanos()
                out.write(pingPacket)
                out.flush()
                val firstPong = inp.read()
                if (firstPong != (MAGIC.toInt() and 0xFF)) {
                    throw java.io.IOException("Server handshake failed")
                }
                measuredRttMs = (SystemClock.elapsedRealtimeNanos() - lastPingSentNs) / 1_000_000f
                Log.i("TabPadUSB", "USB handshake RTT=${String.format("%.2f", measuredRttMs)} ms")

                clearBuffers()
                connected = true
                onConnectionChanged(true)

                val sockRef = socket
                rxThread = Thread({
                    val rgbPayload = ByteArray(5)
                    try {
                        while (running && !sockRef.isClosed && !forceReconnect) {
                            val b = inp.read()
                            if (b < 0) break
                            if (b == (MAGIC.toInt() and 0xFF)) {
                                val t0 = lastPingSentNs
                                if (t0 > 0L) {
                                    val rtt = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f
                                    measuredRttMs = rtt
                                    Log.i("TabPadUSB", "USB RTT=${String.format("%.2f", rtt)} ms (one-way~${String.format("%.2f", rtt / 2f)} ms)")
                                }
                            } else if (b == RGB_SYNC_MAGIC) {
                                if (!readExact(inp, rgbPayload, 5)) break
                                val mode = rgbPayload[1].toInt() and 0xFF
                                val r = rgbPayload[2].toInt() and 0xFF
                                val g = rgbPayload[3].toInt() and 0xFF
                                val bl = rgbPayload[4].toInt() and 0xFF
                                onOpenRgbSync(mode, r, g, bl)
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { sockRef.close() } catch (_: Exception) {}
                        synchronized(lock) { lock.notifyAll() }
                    }
                }, "tabpad-usb-rx").apply {
                    isDaemon = true
                    start()
                }

                var lastPingMs = SystemClock.uptimeMillis()

                while (running && !socket.isClosed && !forceReconnect) {
                    var nBytes = 0
                    synchronized(lock) {
                        if (running && !forceReconnect && !socket.isClosed && ringCount == 0 && !hasPendingMove) {
                            val now = SystemClock.uptimeMillis()
                            val waitMs = (PING_INTERVAL_MS - (now - lastPingMs)).coerceIn(50L, PING_INTERVAL_MS)
                            lock.wait(waitMs)
                        }
                        if (running && !forceReconnect && !socket.isClosed) {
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
                    if (!running || forceReconnect || socket.isClosed) break

                    if (nBytes > 0) {
                        out.write(txBuf, 0, nBytes)
                    }

                    val now = SystemClock.uptimeMillis()
                    if (now - lastPingMs >= PING_INTERVAL_MS) {
                        lastPingSentNs = SystemClock.elapsedRealtimeNanos()
                out.write(pingPacket)
                        lastPingMs = now
                    }
                }
                forceReconnect = false
            } catch (_: InterruptedException) {
                break
            } catch (_: Exception) {
                connected = false
                measuredRttMs = -1f
                onConnectionChanged(false)
                try {
                    Thread.sleep(450)
                } catch (_: InterruptedException) {
                    break
                }
            } finally {
                activeSocket = null
                connected = false
                measuredRttMs = -1f
                onConnectionChanged(false)
                try { socket?.close() } catch (_: Exception) {}
                rxThread?.interrupt()
            }
        }
    }
}

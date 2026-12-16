package com.tabpad.app

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * Ultra-low-latency Wi-Fi UDP transport (~1.5-3 ms wireless RTT):
 * - Acquires WIFI_MODE_FULL_LOW_LATENCY lock to eliminate Android Wi-Fi power-save spikes.
 * - Auto-discovers tabpad-server on LAN via UDP broadcast on port 6970 (zero IP setup).
 * - Zero-allocation hot path, zero TCP head-of-line blocking, live RTT + OpenRGB sync.
 */
class WifiUdpTransport(
    private val context: Context,
    private val prefs: TabPadPrefs,
    private val port: Int = 6970,
    private val onConnectionChanged: (Boolean) -> Unit,
    private val onOpenRgbSync: (mode: Int, r: Int, g: Int, b: Int) -> Unit
) : TouchpadTransport {

    companion object {
        private const val TAG = "TabPadWiFi"
        private const val MAX_PACKET_SIZE = 4 + 10 * 8
        private const val EVENT_RING_CAPACITY = 32
        private const val PING_INTERVAL_MS = 600L
        private const val PONG_DEAD_MS = 2200L
        private const val MAGIC: Byte = 0x54
        private const val RGB_SYNC_MAGIC: Int = 0x55
        private const val DISCOVER_REPLY_MAGIC: Int = 0x56
        private const val VERSION: Byte = 1
        private const val DISCOVER_COUNT: Byte = 0xFD.toByte()
        private const val MEDIA_COUNT: Byte = 0xFE.toByte()
        private const val PING_COUNT: Byte = 0xFF.toByte()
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
    private val discoverPacket = byteArrayOf(MAGIC, VERSION, DISCOVER_COUNT, 0)

    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile private var running = false
    @Volatile private var forceRediscover = false
    @Volatile private var connected = false
    @Volatile private var targetAddr: InetAddress? = null
    @Volatile private var hostName: String? = null
    @Volatile private var lastPingSentNs: Long = 0L
    @Volatile private var lastPongMs: Long = 0L
    @Volatile private var measuredRttMs: Float = -1f
    @Volatile private var activeSocket: DatagramSocket? = null
    private var txThread: Thread? = null
    private var rxThread: Thread? = null

    fun setManualHost(host: String) {
        prefs.lastWifiHost = host.trim()
        forceRediscover = true
        synchronized(lock) { lock.notifyAll() }
    }

    override fun rttMs(): Float = measuredRttMs

    override fun statusLabel(): String {
        val h = hostName ?: prefs.lastWifiHost
        return when {
            connected && h != null -> {
                if (measuredRttMs >= 0f) "Wi-Fi · $h (${String.format("%.1f", measuredRttMs)} ms)"
                else "Wi-Fi · $h"
            }
            else -> "Wi-Fi · Buscando PC..."
        }
    }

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

    private fun acquireLowLatencyWifiLock() {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "TabPad:LowLatency").apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.i(TAG, "Acquired Wi-Fi low-latency lock (mode=$mode)")
        } catch (e: Exception) {
            Log.w(TAG, "WifiLock failed: ${e.message}")
        }
    }

    private fun releaseWifiLock() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    override fun start() {
        if (running) return
        running = true
        acquireLowLatencyWifiLock()
        txThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Exception) {
            }
            runLoop()
        }, "tabpad-wifi-udp-tx").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    override fun reconnect() {
        forceRediscover = true
        synchronized(lock) { lock.notifyAll() }
    }

    override fun stop() {
        running = false
        try { activeSocket?.close() } catch (_: Exception) {}
        synchronized(lock) { lock.notifyAll() }
        txThread?.interrupt()
        rxThread?.interrupt()
        txThread = null
        rxThread = null
        releaseWifiLock()
        connected = false
        measuredRttMs = -1f
        onConnectionChanged(false)
    }

    private fun sendDiscoveryBroadcasts(sock: DatagramSocket) {
        val sentAddrs = HashSet<String>()
        // 1. Try saved host IP first
        val saved = prefs.lastWifiHost
        if (!saved.isNullOrBlank()) {
            try {
                val a = InetAddress.getByName(saved)
                sock.send(DatagramPacket(discoverPacket, discoverPacket.size, a, port))
                sentAddrs.add(a.hostAddress ?: saved)
            } catch (_: Exception) {
            }
        }
        // 2. Subnet broadcasts from active IPv4 interfaces
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ia in iface.interfaceAddresses) {
                    val bcast = ia.broadcast ?: continue
                    if (bcast is Inet4Address) {
                        val key = bcast.hostAddress ?: continue
                        if (sentAddrs.add(key)) {
                            try {
                                sock.send(DatagramPacket(discoverPacket, discoverPacket.size, bcast, port))
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        // 3. Global broadcast fallback
        if (sentAddrs.add("255.255.255.255")) {
            try {
                val bcast = InetAddress.getByName("255.255.255.255")
                sock.send(DatagramPacket(discoverPacket, discoverPacket.size, bcast, port))
            } catch (_: Exception) {
            }
        }
    }

    private fun runLoop() {
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket()
            sock.broadcast = true
            sock.soTimeout = 500
            try {
                sock.trafficClass = 0x10 // IPTOS_LOWDELAY
                sock.sendBufferSize = 16384
            } catch (_: Exception) {
            }
            activeSocket = sock

            val sRef = sock
            rxThread = Thread({
                val rbuf = ByteArray(128)
                val dp = DatagramPacket(rbuf, rbuf.size)
                while (running && !sRef.isClosed) {
                    try {
                        dp.length = rbuf.size
                        sRef.receive(dp)
                        val len = dp.length
                        if (len <= 0) continue
                        val b0 = rbuf[0].toInt() and 0xFF
                        when (b0) {
                            (MAGIC.toInt() and 0xFF) -> {
                                val nowNs = SystemClock.elapsedRealtimeNanos()
                                val t0 = lastPingSentNs
                                lastPongMs = SystemClock.uptimeMillis()
                                if (t0 > 0L) {
                                    val rtt = (nowNs - t0) / 1_000_000f
                                    measuredRttMs = rtt
                                    Log.i(TAG, "Wi-Fi UDP RTT=${String.format("%.2f", rtt)} ms (one-way~${String.format("%.2f", rtt / 2f)} ms)")
                                }
                                if (!connected) {
                                    connected = true
                                    onConnectionChanged(true)
                                }
                            }
                            DISCOVER_REPLY_MAGIC -> {
                                if (len >= 3) {
                                    val hlen = (rbuf[2].toInt() and 0xFF).coerceAtMost(len - 3)
                                    val h = String(rbuf, 3, hlen, Charsets.UTF_8)
                                    targetAddr = dp.address
                                    hostName = h.ifBlank { dp.address.hostAddress }
                                    prefs.lastWifiHost = dp.address.hostAddress
                                    lastPongMs = SystemClock.uptimeMillis()
                                    Log.i(TAG, "Discovered TabPad server: $hostName @ ${dp.address.hostAddress}:$port")
                                    if (!connected) {
                                        connected = true
                                        onConnectionChanged(true)
                                    }
                                    synchronized(lock) { lock.notifyAll() }
                                }
                            }
                            RGB_SYNC_MAGIC -> {
                                if (len >= 6) {
                                    val mode = rbuf[2].toInt() and 0xFF
                                    val r = rbuf[3].toInt() and 0xFF
                                    val g = rbuf[4].toInt() and 0xFF
                                    val bl = rbuf[5].toInt() and 0xFF
                                    onOpenRgbSync(mode, r, g, bl)
                                }
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        // check liveness in TX loop
                    } catch (_: Exception) {
                        if (!running || sRef.isClosed) break
                    }
                }
            }, "tabpad-wifi-udp-rx").apply {
                isDaemon = true
                start()
            }

            val txDp = DatagramPacket(txBuf, 0)
            val pingDp = DatagramPacket(pingPacket, pingPacket.size)
            var lastDiscoverMs = 0L
            var lastPingMs = 0L

            while (running && !sock.isClosed) {
                val now = SystemClock.uptimeMillis()

                if (forceRediscover) {
                    forceRediscover = false
                    targetAddr = null
                    connected = false
                    measuredRttMs = -1f
                    onConnectionChanged(false)
                }

                // Check timeout -> disconnect & rediscover
                if (connected && lastPongMs > 0L && now - lastPongMs > PONG_DEAD_MS) {
                    connected = false
                    targetAddr = null
                    measuredRttMs = -1f
                    onConnectionChanged(false)
                }

                val addr = targetAddr
                if (addr == null) {
                    if (now - lastDiscoverMs >= 900L) {
                        sendDiscoveryBroadcasts(sock)
                        lastDiscoverMs = now
                    }
                    synchronized(lock) {
                        if (running && targetAddr == null && !forceRediscover) {
                            lock.wait(250)
                        }
                    }
                    continue
                }

                var nBytes = 0
                synchronized(lock) {
                    if (running && !forceRediscover && ringCount == 0 && !hasPendingMove) {
                        val waitMs = (PING_INTERVAL_MS - (SystemClock.uptimeMillis() - lastPingMs)).coerceIn(40L, PING_INTERVAL_MS)
                        lock.wait(waitMs)
                    }
                    if (running && !forceRediscover) {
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
                if (!running || forceRediscover) continue

                if (nBytes > 0) {
                    txDp.address = addr
                    txDp.port = port
                    txDp.length = nBytes
                    sock.send(txDp)
                }

                val now2 = SystemClock.uptimeMillis()
                if (now2 - lastPingMs >= PING_INTERVAL_MS) {
                    pingDp.address = addr
                    pingDp.port = port
                    lastPingSentNs = SystemClock.elapsedRealtimeNanos()
                    sock.send(pingDp)
                    lastPingMs = now2
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            Log.e(TAG, "UDP loop error", e)
        } finally {
            activeSocket = null
            connected = false
            measuredRttMs = -1f
            onConnectionChanged(false)
            try { sock?.close() } catch (_: Exception) {}
        }
    }
}

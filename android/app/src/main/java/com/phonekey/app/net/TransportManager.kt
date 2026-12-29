package com.phonekey.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.phonekey.app.prefs.AppPrefs
import com.phonekey.app.protocol.Protocol
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class ConnectionTransport {
    NONE,
    USB,
    WIFI
}

data class ConnectionSnapshot(
    val connected: Boolean,
    val transport: ConnectionTransport,
    val hostName: String,
    val errorMessage: String? = null,
    val isPinError: Boolean = false
)

/**
 * Manages USB-priority (`127.0.0.1:55133`) and LAN Wi-Fi (cached IP + UDP `55134`
 * auto-discovery + manual IP) connections for `PHONE_KEY_V1` with:
 * - Immediate `TCP_NODELAY` for ultra-low keyboard latency.
 * - Non-blocking [OutboundQueue] so UI threads never stall on TCP writes.
 * - Dedicated reader/watchdog thread (3.5 s dead-peer detection) + single writer thread (1 s PING).
 * - Live Wi-Fi <-> USB failover when `switch_to_usb` arrives or USB cable attaches.
 * - Inbound `LOCK_STATE` sync and `release_all` stuck-key safety on disconnect.
 */
class TransportManager(
    private val context: Context,
    private val prefs: AppPrefs,
    private val onLockStateChanged: (Protocol.LockState) -> Unit,
    private val onStateChanged: (ConnectionSnapshot) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val upgradingToUsb = AtomicBoolean(false)
    private val nextConnId = AtomicLong(1L)
    private val activeConnRef = AtomicReference<ActiveConnection?>(null)
    private val outboundQueue = OutboundQueue()

    @Volatile
    private var lastKnownWifiHost: String? = prefs.lastKnownPcIp.ifBlank { null }
    @Volatile
    private var lastKnownWifiPort: Int = prefs.lastKnownPcPort
    @Volatile
    private var coordinatorThread: Thread? = null
    @Volatile
    private var disconnectLatch = CountDownLatch(1)
    private var discoveryMissCount = 0

    val deviceName: String by lazy { resolveFriendlyDeviceName(context) }

    private inner class ActiveConnection(
        val id: Long,
        val socket: Socket,
        val input: DataInputStream,
        val output: OutputStream,
        val transport: ConnectionTransport,
        val hostName: String
    ) {
        val closed = AtomicBoolean(false)
        val lastRxMs = AtomicLong(SystemClock.elapsedRealtime())
        val pendingPongPayload = AtomicReference<ByteArray?>(null)

        @Volatile
        var writerThread: Thread? = null

        fun closeQuietly() {
            if (closed.compareAndSet(false, true)) {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
                outboundQueue.wake()
            }
        }

        fun joinWriterBriefly(timeoutMs: Long) {
            val t = writerThread
            if (t != null && t !== Thread.currentThread()) {
                try {
                    t.join(timeoutMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        discoveryMissCount = 0
        if (lastKnownWifiHost.isNullOrBlank()) {
            lastKnownWifiHost = prefs.lastKnownPcIp.ifBlank { null }
            lastKnownWifiPort = prefs.lastKnownPcPort
        }
        disconnectLatch = CountDownLatch(1)
        val thread = Thread({ runCoordinatorLoop() }, "phone-key-transport")
        coordinatorThread = thread
        thread.start()
    }

    fun stop() {
        if (!running.get()) return
        val existingConn = activeConnRef.get()
        if (existingConn != null) {
            // Best-effort flush of release_all while writer thread is still active.
            enqueueFrame(Protocol.FRAME_CONTROL, Protocol.buildControlPayload(Protocol.CMD_RELEASE_ALL))
            outboundQueue.wake()
            try {
                Thread.sleep(35L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        if (!running.compareAndSet(true, false)) return
        activeConnRef.getAndSet(null)?.closeQuietly()
        outboundQueue.clear()
        disconnectLatch.countDown()
        coordinatorThread?.interrupt()
        coordinatorThread = null
        onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, ""))
    }

    fun reconnectNow() {
        if (!running.get()) {
            start()
            return
        }
        discoveryMissCount = 0
        val current = activeConnRef.get()
        if (current != null) {
            enqueueFrame(Protocol.FRAME_CONTROL, Protocol.buildControlPayload(Protocol.CMD_RELEASE_ALL))
            outboundQueue.wake()
            try {
                Thread.sleep(30L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (activeConnRef.compareAndSet(current, null)) {
                current.closeQuietly()
            }
        }
        outboundQueue.clear()
        disconnectLatch.countDown()
        coordinatorThread?.interrupt()
    }

    fun isConnected(): Boolean = activeConnRef.get() != null

    fun sendKeyEvent(action: String, key: String, modifiers: List<String> = emptyList()) {
        if (!running.get() || activeConnRef.get() == null) return
        val payload = Protocol.buildKeyEventPayload(action, key, modifiers)
        enqueueFrame(Protocol.FRAME_KEY_EVENT, payload)
    }

    fun sendTextInput(text: String, enter: Boolean = false, shiftEnter: Boolean = false) {
        if (!running.get() || activeConnRef.get() == null) return
        val payload = Protocol.buildTextInputPayload(text, enter, shiftEnter)
        enqueueFrame(Protocol.FRAME_TEXT_INPUT, payload)
    }

    fun sendMacro(id: String) {
        if (!running.get() || activeConnRef.get() == null) return
        val payload = Protocol.buildMacroPayload(id)
        enqueueFrame(Protocol.FRAME_MACRO, payload)
    }

    fun sendReleaseAll() {
        if (!running.get() || activeConnRef.get() == null) return
        val payload = Protocol.buildControlPayload(Protocol.CMD_RELEASE_ALL)
        enqueueFrame(Protocol.FRAME_CONTROL, payload)
    }

    private fun enqueueFrame(type: Byte, payload: ByteArray) {
        outboundQueue.enqueue(type, payload)
    }

    fun triggerUsbUpgradeProbe() {
        if (!running.get()) return
        val current = activeConnRef.get()
        if (current != null && current.transport == ConnectionTransport.USB) {
            return
        }
        if (!upgradingToUsb.compareAndSet(false, true)) {
            return
        }
        Thread({
            try {
                repeat(4) { attempt ->
                    if (!running.get()) return@Thread
                    val active = activeConnRef.get()
                    if (active != null && active.transport == ConnectionTransport.USB) {
                        return@Thread
                    }
                    when (val res = attemptConnect("127.0.0.1", Protocol.DEFAULT_TCP_PORT, ConnectionTransport.USB, USB_CONNECT_TIMEOUT_MS)) {
                        is ConnectAttempt.Success -> {
                            promoteConnection(res.connection, res.initialLockState)
                            return@Thread
                        }
                        is ConnectAttempt.AuthRejected -> {
                            onStateChanged(
                                ConnectionSnapshot(
                                    connected = false,
                                    transport = ConnectionTransport.NONE,
                                    hostName = res.hostName,
                                    errorMessage = "Invalid PIN",
                                    isPinError = true
                                )
                            )
                            return@Thread
                        }
                        is ConnectAttempt.VersionMismatch -> {
                            onStateChanged(
                                ConnectionSnapshot(
                                    connected = false,
                                    transport = ConnectionTransport.NONE,
                                    hostName = res.hostName,
                                    errorMessage = "Update required"
                                )
                            )
                            return@Thread
                        }
                        ConnectAttempt.Failed -> {
                            if (attempt < 3) {
                                try {
                                    Thread.sleep(600)
                                } catch (_: InterruptedException) {
                                    return@Thread
                                }
                            }
                        }
                    }
                }
            } finally {
                upgradingToUsb.set(false)
            }
        }, "phone-key-usb-upgrade").start()
    }

    private fun runCoordinatorLoop() {
        while (running.get()) {
            if (activeConnRef.get() != null) {
                try {
                    disconnectLatch.await(500, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    if (!running.get()) break
                }
                continue
            }

            onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, ""))

            // 1. Always try USB (`127.0.0.1:55133`) first with a short 300 ms timeout.
            when (val usb = attemptConnect("127.0.0.1", Protocol.DEFAULT_TCP_PORT, ConnectionTransport.USB, USB_CONNECT_TIMEOUT_MS)) {
                is ConnectAttempt.Success -> {
                    discoveryMissCount = 0
                    promoteConnection(usb.connection, usb.initialLockState)
                    continue
                }
                is ConnectAttempt.AuthRejected -> {
                    onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, usb.hostName, "Invalid PIN", isPinError = true))
                    sleepInterruptible(AUTH_RETRY_DELAY_MS)
                    continue
                }
                is ConnectAttempt.VersionMismatch -> {
                    onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, usb.hostName, "Protocol mismatch"))
                    sleepInterruptible(AUTH_RETRY_DELAY_MS)
                    continue
                }
                ConnectAttempt.Failed -> {}
            }
            if (!running.get()) break

            // 2. Manual host IP (if configured) bypasses UDP discovery.
            val manualIp = prefs.manualHostIp.trim()
            if (manualIp.isNotEmpty()) {
                when (val manual = attemptConnect(manualIp, Protocol.DEFAULT_TCP_PORT, ConnectionTransport.WIFI, WIFI_CONNECT_TIMEOUT_MS)) {
                    is ConnectAttempt.Success -> {
                        lastKnownWifiHost = manualIp
                        lastKnownWifiPort = Protocol.DEFAULT_TCP_PORT
                        prefs.lastKnownPcIp = manualIp
                        prefs.lastKnownPcPort = Protocol.DEFAULT_TCP_PORT
                        discoveryMissCount = 0
                        promoteConnection(manual.connection, manual.initialLockState)
                        continue
                    }
                    is ConnectAttempt.AuthRejected -> {
                        onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, manual.hostName, "Invalid PIN", isPinError = true))
                        sleepInterruptible(AUTH_RETRY_DELAY_MS)
                        continue
                    }
                    is ConnectAttempt.VersionMismatch -> {
                        onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, manual.hostName, "Protocol mismatch"))
                        sleepInterruptible(AUTH_RETRY_DELAY_MS)
                        continue
                    }
                    ConnectAttempt.Failed -> {
                        sleepInterruptible(DISCOVERY_INTERVAL_MS)
                        continue
                    }
                }
            }

            // 3. Fast reconnect via persisted last-known PC LAN IP.
            val cachedHost = lastKnownWifiHost
            if (!cachedHost.isNullOrBlank()) {
                when (val cached = attemptConnect(cachedHost, lastKnownWifiPort, ConnectionTransport.WIFI, FAST_WIFI_TIMEOUT_MS)) {
                    is ConnectAttempt.Success -> {
                        discoveryMissCount = 0
                        promoteConnection(cached.connection, cached.initialLockState)
                        continue
                    }
                    is ConnectAttempt.AuthRejected -> {
                        onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, cached.hostName, "Invalid PIN", isPinError = true))
                        sleepInterruptible(AUTH_RETRY_DELAY_MS)
                        continue
                    }
                    is ConnectAttempt.VersionMismatch -> {
                        onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, cached.hostName, "Protocol mismatch"))
                        sleepInterruptible(AUTH_RETRY_DELAY_MS)
                        continue
                    }
                    ConnectAttempt.Failed -> {
                        lastKnownWifiHost = null
                    }
                }
            }
            if (!running.get()) break

            // 4. UDP LAN broadcast discovery (`55134`) with battery-friendly backoff.
            val offer = discoverPcOverUdp()
            if (!running.get()) break
            if (offer != null) {
                when (val wifi = attemptConnect(offer.hostAddress, offer.tcpPort, ConnectionTransport.WIFI, WIFI_CONNECT_TIMEOUT_MS)) {
                    is ConnectAttempt.Success -> {
                        lastKnownWifiHost = offer.hostAddress
                        lastKnownWifiPort = offer.tcpPort
                        prefs.lastKnownPcIp = offer.hostAddress
                        prefs.lastKnownPcPort = offer.tcpPort
                        discoveryMissCount = 0
                        promoteConnection(wifi.connection, wifi.initialLockState)
                        continue
                    }
                    is ConnectAttempt.AuthRejected -> {
                        onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, wifi.hostName, "Invalid PIN", isPinError = true))
                        sleepInterruptible(AUTH_RETRY_DELAY_MS)
                        continue
                    }
                    is ConnectAttempt.VersionMismatch -> {
                        onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, wifi.hostName, "Protocol mismatch"))
                        sleepInterruptible(AUTH_RETRY_DELAY_MS)
                        continue
                    }
                    ConnectAttempt.Failed -> {
                        sleepInterruptible(500L)
                    }
                }
            } else {
                discoveryMissCount++
                val backoffMs = when {
                    discoveryMissCount <= 6 -> 0L
                    discoveryMissCount <= 14 -> 1_500L
                    else -> 3_500L
                }
                if (backoffMs > 0L) {
                    sleepInterruptible(backoffMs)
                }
            }
        }
    }

    private sealed class ConnectAttempt {
        data class Success(
            val connection: ActiveConnection,
            val initialLockState: Protocol.LockState
        ) : ConnectAttempt()

        data class AuthRejected(val hostName: String) : ConnectAttempt()
        data class VersionMismatch(val hostName: String) : ConnectAttempt()
        data object Failed : ConnectAttempt()
    }

    private fun attemptConnect(
        host: String,
        port: Int,
        transport: ConnectionTransport,
        connectTimeoutMs: Int
    ): ConnectAttempt {
        val socket = Socket()
        return try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.tcpNoDelay = true
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS

            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val transportLabel = if (transport == ConnectionTransport.USB) {
                Protocol.TRANSPORT_USB
            } else {
                Protocol.TRANSPORT_WIFI
            }
            val helloBytes = Protocol.buildHelloPayload(deviceName, transportLabel, prefs.pin)
            Protocol.writeFrame(output, Protocol.FRAME_HELLO, helloBytes)

            val ackFrame = Protocol.readFrame(input)
            if (ackFrame.type != Protocol.FRAME_HELLO_ACK) {
                socket.close()
                return ConnectAttempt.Failed
            }
            val ack = Protocol.parseHelloAck(ackFrame.payload)
            if (ack == null) {
                socket.close()
                return ConnectAttempt.Failed
            }
            if (!ack.ok) {
                socket.close()
                return when (ack.error) {
                    Protocol.ERROR_INVALID_PIN -> ConnectAttempt.AuthRejected(ack.hostName)
                    Protocol.ERROR_UNSUPPORTED_VERSION -> ConnectAttempt.VersionMismatch(ack.hostName)
                    else -> ConnectAttempt.Failed
                }
            }

            socket.soTimeout = READ_POLL_TIMEOUT_MS
            val conn = ActiveConnection(
                id = nextConnId.getAndIncrement(),
                socket = socket,
                input = input,
                output = output,
                transport = transport,
                hostName = ack.hostName
            )
            ConnectAttempt.Success(conn, ack.lockState)
        } catch (_: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            ConnectAttempt.Failed
        }
    }

    private fun promoteConnection(newConn: ActiveConnection, initialLockState: Protocol.LockState) {
        disconnectLatch = CountDownLatch(1)
        val previous = activeConnRef.getAndSet(newConn)
        if (previous != null) {
            previous.closeQuietly()
            previous.joinWriterBriefly(150L)
        }

        // Drop any stale queued keystrokes from before reconnect so phantom keys never fire.
        outboundQueue.clear()

        Log.i(TAG, "Connected #${newConn.id} via ${newConn.transport} to ${newConn.hostName}")
        onLockStateChanged(initialLockState)
        onStateChanged(ConnectionSnapshot(true, newConn.transport, newConn.hostName))

        startReaderWatchdog(newConn)
        startWriterLoop(newConn)
    }

    private fun startReaderWatchdog(conn: ActiveConnection) {
        Thread({
            while (running.get() && !conn.closed.get() && activeConnRef.get()?.id == conn.id) {
                val now = SystemClock.elapsedRealtime()
                if (now - conn.lastRxMs.get() >= DEAD_PEER_TIMEOUT_MS) {
                    Log.w(TAG, "Connection #${conn.id} timed out (${DEAD_PEER_TIMEOUT_MS}ms without data)")
                    handleConnectionLost(conn)
                    break
                }

                try {
                    val frame = Protocol.readFrame(conn.input)
                    conn.lastRxMs.set(SystemClock.elapsedRealtime())
                    when (frame.type) {
                        Protocol.FRAME_PING -> {
                            if (frame.payload.size == 8) {
                                conn.pendingPongPayload.set(frame.payload)
                                outboundQueue.wake()
                            }
                        }
                        Protocol.FRAME_PONG -> {
                            // lastRxMs refreshed above.
                        }
                        Protocol.FRAME_CONTROL -> {
                            val cmd = Protocol.parseControlCmd(frame.payload)
                            if (cmd == Protocol.CMD_SWITCH_TO_USB && conn.transport == ConnectionTransport.WIFI) {
                                Log.i(TAG, "PC requested switch_to_usb; probing USB reverse tunnel")
                                triggerUsbUpgradeProbe()
                            }
                        }
                        Protocol.FRAME_LOCK_STATE -> {
                            Protocol.parseLockState(frame.payload)?.let { lockState ->
                                onLockStateChanged(lockState)
                            }
                        }
                        else -> {
                            // Unknown frame type <= 65536 bytes: already read and discarded cleanly.
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    // Normal 250ms poll timeout to keep dead-peer watchdog accurate.
                } catch (e: IOException) {
                    if (!conn.closed.get()) {
                        Log.d(TAG, "Connection #${conn.id} closed: ${e.message}")
                        handleConnectionLost(conn)
                    }
                    break
                }
            }
            conn.closeQuietly()
        }, "phone-key-reader-${conn.id}").start()
    }

    private fun startWriterLoop(conn: ActiveConnection) {
        val thread = Thread({
            var lastPingSentMs = SystemClock.elapsedRealtime()
            while (running.get() && !conn.closed.get() && activeConnRef.get()?.id == conn.id) {
                try {
                    val pongPayload = conn.pendingPongPayload.getAndSet(null)
                    if (pongPayload != null) {
                        Protocol.writeFrame(conn.output, Protocol.FRAME_PONG, pongPayload)
                    }

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastPingSentMs >= PING_INTERVAL_MS) {
                        Protocol.writeFrame(
                            conn.output,
                            Protocol.FRAME_PING,
                            Protocol.encodeTimestampBe(System.currentTimeMillis())
                        )
                        lastPingSentMs = now
                    }

                    val frame = try {
                        outboundQueue.takeNext(WRITER_POLL_MS)
                    } catch (_: InterruptedException) {
                        break
                    } ?: continue

                    if (conn.closed.get() || activeConnRef.get()?.id != conn.id) {
                        break
                    }

                    Protocol.writeFrame(conn.output, frame.type, frame.payload)
                } catch (e: IOException) {
                    if (!conn.closed.get()) {
                        Log.d(TAG, "Connection #${conn.id} write failed: ${e.message}")
                        handleConnectionLost(conn)
                    }
                    break
                }
            }
            conn.closeQuietly()
        }, "phone-key-writer-${conn.id}")
        conn.writerThread = thread
        thread.start()
    }

    private fun handleConnectionLost(conn: ActiveConnection) {
        conn.closeQuietly()
        if (activeConnRef.compareAndSet(conn, null)) {
            Log.i(TAG, "Active connection #${conn.id} (${conn.transport}) lost; reconnecting")
            outboundQueue.clear()
            if (running.get()) {
                onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, ""))
            }
            disconnectLatch.countDown()
        }
    }

    private fun discoverPcOverUdp(): Protocol.DiscoveryOffer? {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = try {
            wifiManager?.createMulticastLock("phone-key-udp-discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }

        val payload = Protocol.buildDiscoverPacket()
        val targets = collectBroadcastAddresses()
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = DISCOVERY_INTERVAL_MS.toInt()
            }
            for (addr in targets) {
                try {
                    socket.send(DatagramPacket(payload, payload.size, addr, Protocol.DEFAULT_UDP_PORT))
                } catch (e: Exception) {
                    Log.d(TAG, "UDP broadcast to ${addr.hostAddress} failed: ${e.message}")
                }
            }

            val buf = ByteArray(2048)
            val deadline = SystemClock.elapsedRealtime() + DISCOVERY_INTERVAL_MS
            while (running.get() && SystemClock.elapsedRealtime() < deadline) {
                val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L).toInt()
                socket.soTimeout = remaining
                val response = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(response)
                    val senderIp = response.address?.hostAddress ?: continue
                    val offer = Protocol.parseDiscoveryOffer(senderIp, response.data, response.length)
                    if (offer != null) {
                        Log.i(TAG, "Discovered PC '${offer.hostName}' at $senderIp:${offer.tcpPort}")
                        return offer
                    }
                } catch (_: SocketTimeoutException) {
                    break
                }
            }
            null
        } catch (e: Exception) {
            Log.d(TAG, "UDP discovery error: ${e.message}")
            null
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            try {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }

        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val activeNetwork = cm?.activeNetwork
            val caps = activeNetwork?.let { cm.getNetworkCapabilities(it) }
            if (activeNetwork != null && caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                val props = cm.getLinkProperties(activeNetwork)
                props?.linkAddresses?.forEach { linkAddr ->
                    val inet = linkAddr.address
                    val prefix = linkAddr.prefixLength
                    if (inet is Inet4Address && prefix in 1..30) {
                        val ipInt = byteArrayToInt(inet.address)
                        val mask = (-1) shl (32 - prefix)
                        val bcastInt = ipInt or mask.inv()
                        result.add(InetAddress.getByAddress(intToByteArray(bcastInt)))
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Failed to compute Wi-Fi subnet broadcast: ${e.message}")
        }

        return result.toList()
    }

    private fun sleepInterruptible(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val TAG = "PhoneKeyTransport"
        private const val USB_CONNECT_TIMEOUT_MS = 300
        private const val FAST_WIFI_TIMEOUT_MS = 700
        private const val WIFI_CONNECT_TIMEOUT_MS = 2_000
        private const val HANDSHAKE_TIMEOUT_MS = 3_500
        private const val READ_POLL_TIMEOUT_MS = 250
        private const val WRITER_POLL_MS = 100L
        private const val PING_INTERVAL_MS = 1_000L
        private const val DEAD_PEER_TIMEOUT_MS = 3_500L
        private const val DISCOVERY_INTERVAL_MS = 1_500L
        private const val AUTH_RETRY_DELAY_MS = 3_000L

        fun resolveFriendlyDeviceName(context: Context): String {
            val globalName = try {
                Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            } catch (_: Exception) {
                null
            }
            if (!globalName.isNullOrBlank()) {
                return globalName.trim()
            }
            val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
            val model = Build.MODEL?.trim().orEmpty()
            return when {
                model.startsWith(manufacturer, ignoreCase = true) && model.isNotEmpty() -> model
                manufacturer.isNotEmpty() && model.isNotEmpty() -> "$manufacturer $model"
                model.isNotEmpty() -> model
                else -> "Android Phone"
            }
        }

        private fun byteArrayToInt(bytes: ByteArray): Int {
            return ((bytes[0].toInt() and 0xFF) shl 24) or
                ((bytes[1].toInt() and 0xFF) shl 16) or
                ((bytes[2].toInt() and 0xFF) shl 8) or
                (bytes[3].toInt() and 0xFF)
        }

        private fun intToByteArray(value: Int): ByteArray {
            return byteArrayOf(
                ((value ushr 24) and 0xFF).toByte(),
                ((value ushr 16) and 0xFF).toByte(),
                ((value ushr 8) and 0xFF).toByte(),
                (value and 0xFF).toByte()
            )
        }
    }
}

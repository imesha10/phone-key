package com.phonekey.app.net

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.phonekey.app.prefs.AppPrefs
import com.phonekey.app.protocol.Hex
import com.phonekey.app.protocol.Protocol
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class ConnectionTransport {
    NONE,
    USB,
    WIFI
}

/** Things that need the user, as opposed to a PC that is simply not reachable right now. */
enum class ConnectionProblem {
    NOT_PAIRED,
    UPDATE_REQUIRED
}

data class ConnectionSnapshot(
    val connected: Boolean,
    val transport: ConnectionTransport = ConnectionTransport.NONE,
    val hostName: String = "",
    val problem: ConnectionProblem? = null
)

/**
 * Keeps one encrypted connection to a paired PC alive, preferring USB (`127.0.0.1:55133` through
 * `adb reverse`) over Wi-Fi (manual IP, last known IP, then UDP discovery).
 *
 * Built to let the phone sleep: every thread blocks until there is something to do.
 * - The coordinator searches with growing pauses and otherwise waits for the connection to end.
 * - The writer sleeps until input arrives or the next PING is due: every second while the user is
 *   typing or holding a key, every five seconds otherwise.
 * - The reader blocks until the PC sends something.
 *
 * Callbacks arrive on background threads, in order, and never after [stop] has returned.
 */
class TransportManager(
    private val context: Context,
    private val prefs: AppPrefs,
    private val onLockStateChanged: (Protocol.LockState) -> Unit,
    private val onStateChanged: (ConnectionSnapshot) -> Unit,
    /** True while the user is typing over this connection, false after a pause. */
    private val onInputActiveChanged: (Boolean) -> Unit
) {
    /** One start-to-stop period. Threads of an earlier run notice that theirs is over. */
    private class Run {
        @Volatile
        var alive = true
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // Written only while holding the lock.
    private var run: Run? = null
    private var retryRequested = false
    private var lastPublished: ConnectionSnapshot? = null

    @Volatile
    private var connection: Connection? = null

    private val upgradingToUsb = AtomicBoolean(false)
    private val discovery = LanDiscovery(context)
    private val deviceName: String by lazy { resolveFriendlyDeviceName(context) }

    fun start() {
        lock.withLock {
            if (run != null) return
            val started = Run()
            run = started
            retryRequested = false
            lastPublished = null
            Thread({ coordinate(started) }, "phone-key-transport").start()
        }
    }

    fun stop() {
        val old = lock.withLock {
            run?.alive = false
            run = null
            changed.signalAll()
            connection.also { connection = null }
        }
        old?.finish()
    }

    /** Drops the current connection, if any, and searches again right away. */
    fun reconnectNow() {
        val old = lock.withLock {
            if (run == null) {
                start()
                return
            }
            retryRequested = true
            changed.signalAll()
            connection.also { connection = null }
        }
        old?.finish()
    }

    /** Skips the current pause between searches. Does nothing while connected. */
    fun searchNow() {
        lock.withLock {
            if (run == null || connection != null) return
            retryRequested = true
            changed.signalAll()
        }
    }

    fun sendKeyEvent(action: String, key: String, modifiers: List<String> = emptyList()) {
        val conn = connection ?: return
        when (action) {
            Protocol.ACTION_DOWN -> conn.heldKeys.add(key)
            Protocol.ACTION_UP -> conn.heldKeys.remove(key)
        }
        conn.sendInput(Protocol.FRAME_KEY_EVENT, Protocol.buildKeyEventPayload(action, key, modifiers))
    }

    fun sendTextInput(text: String, enter: Boolean = false, shiftEnter: Boolean = false) {
        connection?.sendInput(
            Protocol.FRAME_TEXT_INPUT,
            Protocol.buildTextInputPayload(text, enter, shiftEnter)
        )
    }

    fun sendMacro(id: String) {
        connection?.sendInput(Protocol.FRAME_MACRO, Protocol.buildMacroPayload(id))
    }

    fun sendReleaseAll() {
        connection?.sendReleaseAll()
    }

    /** Called when a cable was plugged in or the PC says that the USB bridge is ready. */
    fun switchToUsb() {
        val owner = lock.withLock { run } ?: return
        val current = connection
        if (current == null) {
            searchNow()
            return
        }
        if (current.transport == ConnectionTransport.USB) return
        if (!upgradingToUsb.compareAndSet(false, true)) return
        Thread({
            try {
                for (attempt in 1..USB_UPGRADE_ATTEMPTS) {
                    if (!owner.alive || connection?.transport != ConnectionTransport.WIFI) break
                    if (Search(owner, prefs.pairedPcs).tryUsb()) break
                    if (attempt < USB_UPGRADE_ATTEMPTS) Thread.sleep(USB_UPGRADE_PAUSE_MS)
                }
            } finally {
                upgradingToUsb.set(false)
            }
        }, "phone-key-usb-upgrade").start()
    }

    // ---------------------------------------------------------------------------------------------
    // Searching
    // ---------------------------------------------------------------------------------------------

    private fun coordinate(run: Run) {
        var misses = 0
        while (run.alive) {
            val userAskedToRetry = lock.withLock { retryRequested.also { retryRequested = false } }
            if (userAskedToRetry) misses = 0

            val pcs = prefs.pairedPcs
            if (pcs.isEmpty()) {
                publish(run, ConnectionSnapshot(connected = false, problem = ConnectionProblem.NOT_PAIRED))
                pause(run, null)
                continue
            }
            if (misses == 0) publish(run, ConnectionSnapshot(connected = false))

            val search = Search(run, pcs)
            if (search.findPc()) {
                val since = SystemClock.elapsedRealtime()
                awaitDisconnect(run)
                // Connections that keep breaking (or two phones fighting over one PC) must not turn
                // into a tight reconnect loop.
                val stable = SystemClock.elapsedRealtime() - since >= STABLE_CONNECTION_MS
                misses = if (stable) 0 else misses + 1
            } else {
                publish(run, ConnectionSnapshot(connected = false, problem = search.problem))
                misses++
            }
            pause(run, SEARCH_PAUSES_MS[misses.coerceAtMost(SEARCH_PAUSES_MS.lastIndex)])
        }
    }

    private fun awaitDisconnect(run: Run) = lock.withLock {
        while (run.alive && connection != null) changed.await()
    }

    /** Waits for [ms], or without limit if null, unless there is a reason to continue earlier. */
    private fun pause(run: Run, ms: Long?) = lock.withLock {
        var nanos = TimeUnit.MILLISECONDS.toNanos(ms ?: 0L)
        while (run.alive && !retryRequested) {
            if (ms == null) {
                changed.await()
            } else {
                if (nanos <= 0L) break
                nanos = changed.awaitNanos(nanos)
            }
        }
    }

    /** One pass over every place where a paired PC may be found. */
    private inner class Search(private val run: Run, private val pcs: List<PairedPc>) {
        private val trusted = pcs.mapTo(HashSet()) { it.fingerprint }

        var problem: ConnectionProblem? = null
            private set

        fun findPc(): Boolean {
            if (tryUsb()) return true

            // A manual address replaces automatic discovery.
            val manual = prefs.manualHostIp
            if (manual.isNotEmpty()) {
                return connect(manual, Protocol.DEFAULT_TCP_PORT, ConnectionTransport.WIFI, WIFI_CONNECT_TIMEOUT_MS)
            }
            for (pc in pcs.filter { it.lastIp.isNotEmpty() }.take(MAX_CACHED_ADDRESSES)) {
                if (connect(pc.lastIp, pc.lastPort, ConnectionTransport.WIFI, CACHED_CONNECT_TIMEOUT_MS)) return true
            }
            val wanted = pcs.mapTo(HashSet()) { it.pcId }
            return discovery.search(DISCOVERY_MS, { run.alive }) { offer ->
                offer.pcId in wanted &&
                    connect(offer.hostAddress, offer.tcpPort, ConnectionTransport.WIFI, WIFI_CONNECT_TIMEOUT_MS)
            }
        }

        fun tryUsb(): Boolean =
            connect(LOOPBACK, Protocol.DEFAULT_TCP_PORT, ConnectionTransport.USB, USB_CONNECT_TIMEOUT_MS)

        private fun connect(host: String, port: Int, transport: ConnectionTransport, timeoutMs: Int): Boolean {
            if (!run.alive) return false
            val channel = try {
                SecureChannel.open(host, port, timeoutMs, HANDSHAKE_TIMEOUT_MS, trusted)
            } catch (_: UntrustedPcException) {
                // Somebody else's PC on a recycled Wi-Fi address is no reason to bother the user.
                if (transport == ConnectionTransport.USB || host == prefs.manualHostIp) {
                    problem = ConnectionProblem.NOT_PAIRED
                }
                return false
            } catch (_: Exception) {
                return false
            }

            var keep = false
            try {
                val fingerprint = Hex.encode(channel.fingerprint)
                val pc = pcs.first { it.fingerprint == fingerprint }
                val ack = sayHello(channel, pc, transport) ?: return false
                if (!ack.ok) {
                    problem = when (ack.error) {
                        Protocol.ERROR_NOT_PAIRED -> ConnectionProblem.NOT_PAIRED
                        Protocol.ERROR_UNSUPPORTED_VERSION -> ConnectionProblem.UPDATE_REQUIRED
                        else -> problem
                    }
                    return false
                }
                channel.setReadTimeout(SILENCE_TIMEOUT_MS)
                keep = promote(Connection(run, channel, transport, ack.hostName), ack.lockState)
                if (keep) {
                    prefs.updatePairedPc(
                        if (transport == ConnectionTransport.WIFI) {
                            pc.copy(hostName = ack.hostName, lastIp = host, lastPort = port)
                        } else {
                            pc.copy(hostName = ack.hostName)
                        }
                    )
                }
                return keep
            } catch (_: Exception) {
                return keep
            } finally {
                if (!keep) channel.dispose()
            }
        }
    }

    private fun sayHello(
        channel: SecureChannel,
        pc: PairedPc,
        transport: ConnectionTransport
    ): Protocol.HelloAck? {
        val label = if (transport == ConnectionTransport.USB) Protocol.TRANSPORT_USB else Protocol.TRANSPORT_WIFI
        channel.send(
            Protocol.FRAME_HELLO,
            Protocol.buildHelloPayload(deviceName, label, pc.deviceId, pc.token)
        )
        val reply = channel.receive()
        return if (reply.type == Protocol.FRAME_HELLO_ACK) Protocol.parseHelloAck(reply.payload) else null
    }

    // ---------------------------------------------------------------------------------------------
    // Connected
    // ---------------------------------------------------------------------------------------------

    /** Makes [next] the active connection, replacing Wi-Fi when USB became available. */
    private fun promote(next: Connection, lockState: Protocol.LockState): Boolean {
        val previous = lock.withLock {
            if (!next.run.alive) return false
            Log.i(TAG, "Connected via ${next.transport}")
            val replaced = connection
            connection = next
            changed.signalAll()
            onLockStateChanged(lockState)
            publish(next.run, ConnectionSnapshot(true, next.transport, next.hostName))
            replaced
        }
        previous?.abort()
        next.startThreads()
        return true
    }

    private fun publish(run: Run, snapshot: ConnectionSnapshot) = lock.withLock {
        if (run.alive && snapshot != lastPublished) {
            lastPublished = snapshot
            onStateChanged(snapshot)
        }
    }

    private fun connectionLost(conn: Connection, reason: String?) = lock.withLock {
        if (connection === conn) {
            Log.i(TAG, "Connection via ${conn.transport} lost: $reason")
            connection = null
            changed.signalAll()
            publish(conn.run, ConnectionSnapshot(connected = false))
        }
    }

    private inner class Connection(
        val run: Run,
        private val channel: SecureChannel,
        val transport: ConnectionTransport,
        val hostName: String
    ) {
        val heldKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val outbound = OutboundQueue()
        private val closed = AtomicBoolean(false)

        @Volatile
        private var lastInputMs = NEVER

        @Volatile
        private var lastReceivedMs = SystemClock.elapsedRealtime()

        fun startThreads() {
            Thread(::readLoop, "phone-key-reader").start()
            Thread(::writeLoop, "phone-key-writer").start()
        }

        fun sendInput(type: Byte, payload: ByteArray) {
            lastInputMs = SystemClock.elapsedRealtime()
            outbound.enqueue(type, payload)
        }

        fun sendReleaseAll() {
            heldKeys.clear()
            outbound.enqueue(
                Protocol.FRAME_CONTROL,
                Protocol.buildControlPayload(Protocol.CMD_RELEASE_ALL)
            )
        }

        /** Releases held keys, sends what is still queued and closes, without blocking the caller. */
        fun finish() {
            sendReleaseAll()
            outbound.finish()
        }

        fun abort() {
            if (closed.compareAndSet(false, true)) {
                channel.abort()
                outbound.finish()
            }
        }

        private fun readLoop() {
            var reason: String? = null
            try {
                while (!closed.get()) {
                    val frame = channel.receive()
                    lastReceivedMs = SystemClock.elapsedRealtime()
                    handle(frame)
                }
            } catch (e: IOException) {
                reason = e.message
            }
            abort()
            connectionLost(this, reason)
            channel.dispose()
        }

        private fun handle(frame: Protocol.Frame) {
            when (frame.type) {
                Protocol.FRAME_PING -> outbound.enqueue(Protocol.FRAME_PONG, frame.payload)
                Protocol.FRAME_CONTROL -> {
                    if (Protocol.parseControlCmd(frame.payload) == Protocol.CMD_SWITCH_TO_USB) switchToUsb()
                }
                Protocol.FRAME_LOCK_STATE -> {
                    val state = Protocol.parseLockState(frame.payload) ?: return
                    lock.withLock { if (connection === this) onLockStateChanged(state) }
                }
                // PONG only proves that the PC is alive; unknown types are ignored.
            }
        }

        private fun writeLoop() {
            var reason: String? = null
            var active = false
            var lastPingMs = SystemClock.elapsedRealtime()
            var unansweredSinceMs = NEVER
            try {
                while (!closed.get()) {
                    val now = SystemClock.elapsedRealtime()

                    val nowActive = heldKeys.isNotEmpty() ||
                        (lastInputMs != NEVER && now - lastInputMs < ACTIVE_WINDOW_MS)
                    if (nowActive != active) {
                        active = nowActive
                        lock.withLock { if (connection === this) onInputActiveChanged(nowActive) }
                    }

                    if (lastReceivedMs >= unansweredSinceMs) unansweredSinceMs = NEVER
                    if (unansweredSinceMs != NEVER && now - unansweredSinceMs >= PONG_TIMEOUT_MS) {
                        reason = "PC stopped answering"
                        break
                    }
                    val pingInterval = if (active) ACTIVE_PING_MS else IDLE_PING_MS
                    if (now - lastPingMs >= pingInterval) {
                        if (unansweredSinceMs == NEVER) unansweredSinceMs = now
                        lastPingMs = now
                        channel.send(
                            Protocol.FRAME_PING,
                            Protocol.encodeTimestampBe(System.currentTimeMillis())
                        )
                    }

                    val finishing = outbound.isFinished
                    val frame = outbound.takeNext(lastPingMs + pingInterval - now)
                    if (frame != null) {
                        channel.send(frame.type, frame.payload)
                    } else if (finishing) {
                        break
                    }
                }
            } catch (e: IOException) {
                reason = e.message
            }
            abort()
            connectionLost(this, reason)
        }
    }

    companion object {
        private const val TAG = "PhoneKeyTransport"
        private const val LOOPBACK = "127.0.0.1"
        private const val NEVER = Long.MAX_VALUE

        private const val USB_CONNECT_TIMEOUT_MS = 300
        private const val CACHED_CONNECT_TIMEOUT_MS = 700
        private const val WIFI_CONNECT_TIMEOUT_MS = 2_000
        private const val HANDSHAKE_TIMEOUT_MS = 3_500
        private const val MAX_CACHED_ADDRESSES = 3
        private const val DISCOVERY_MS = 1_500L
        private const val USB_UPGRADE_ATTEMPTS = 4
        private const val USB_UPGRADE_PAUSE_MS = 600L

        /** Pause before the next search, by number of failures in a row. */
        private val SEARCH_PAUSES_MS = longArrayOf(0, 1_000, 2_000, 5_000, 10_000, 15_000)
        private const val STABLE_CONNECTION_MS = 30_000L

        /** How long after the last input the connection counts as in use. */
        private const val ACTIVE_WINDOW_MS = 10_000L
        private const val ACTIVE_PING_MS = 1_000L
        private const val IDLE_PING_MS = 5_000L
        private const val PONG_TIMEOUT_MS = 3_500L

        /** Backstop for the reader if the writer is stuck; the PC answers a PING at least every 5 s. */
        private const val SILENCE_TIMEOUT_MS = 12_000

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
    }
}

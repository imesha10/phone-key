package com.phonekey.app.net

import android.content.Context
import com.phonekey.app.prefs.AppPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Runs at most one [PairingSession] and keeps its state across activity restarts. Main thread only. */
object PairingManager {
    private val _state = MutableStateFlow<PairingState>(PairingState.Idle)
    val state: StateFlow<PairingState> = _state.asStateFlow()

    private val lock = Any()
    private var session: PairingSession? = null

    fun start(context: Context) {
        reset()
        val app = context.applicationContext
        val prefs = AppPrefs(app)
        lateinit var created: PairingSession
        created = PairingSession(
            deviceName = TransportManager.resolveFriendlyDeviceName(app),
            manualHost = prefs.manualHostIp,
            discovery = LanDiscovery(app),
            onState = { next ->
                // A cancelled session may still be winding down; it must not disturb the next one.
                synchronized(lock) { if (session === created) _state.value = next }
            },
            onPaired = prefs::savePairedPc
        )
        synchronized(lock) {
            session = created
            _state.value = PairingState.Searching
        }
        Thread(created, "phone-key-pairing").start()
    }

    fun confirm() {
        synchronized(lock) { session }?.confirm()
    }

    /** Cancels a running attempt, or dismisses the result of a finished one. */
    fun reset() {
        val old = synchronized(lock) {
            _state.value = PairingState.Idle
            session.also { session = null }
        }
        old?.cancel()
    }
}

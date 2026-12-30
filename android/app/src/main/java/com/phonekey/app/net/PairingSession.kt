package com.phonekey.app.net

import android.util.Log
import com.phonekey.app.protocol.Hex
import com.phonekey.app.protocol.PairingCode
import com.phonekey.app.protocol.Protocol
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Why pairing did not work, from least to most specific. The most specific one is shown. */
enum class PairingFailure {
    NO_PC_FOUND,
    PC_NOT_ANSWERING,
    VERSION_MISMATCH,
    WINDOW_CLOSED,
    DECLINED_ON_PC,
    FAILED
}

sealed interface PairingState {
    data object Idle : PairingState
    data object Searching : PairingState

    /** Both screens show [code]; the user decides whether they match. */
    data class Compare(
        val hostName: String,
        val code: String,
        val confirmedHere: Boolean = false
    ) : PairingState

    data class Success(val hostName: String) : PairingState
    data class Failed(val reason: PairingFailure) : PairingState
}

/**
 * One pairing attempt, run on a thread of its own.
 *
 * Once a PC has answered with its nonce the attempt is final: it never retries by itself, because
 * each retry would give someone in the middle another chance to guess the 6-digit code.
 */
class PairingSession(
    private val deviceName: String,
    private val manualHost: String,
    private val discovery: LanDiscovery,
    private val onState: (PairingState) -> Unit,
    private val onPaired: (PairedPc) -> Unit
) : Runnable {
    private val confirmed = CountDownLatch(1)

    @Volatile
    private var cancelled = false

    @Volatile
    private var channel: SecureChannel? = null

    /** Set while the user compares codes. Guarded by `this`, so a late tap cannot hide the result. */
    private var comparing: PairingState.Compare? = null

    /** The user says that both screens show the same code. */
    @Synchronized
    fun confirm() {
        val current = comparing ?: return
        onState(current.copy(confirmedHere = true))
        confirmed.countDown()
    }

    fun cancel() {
        cancelled = true
        channel?.abort()
        confirmed.countDown()
    }

    override fun run() {
        onState(PairingState.Searching)
        val result = try {
            pair()
        } catch (e: Exception) {
            Log.w(TAG, "Pairing failed: ${e.message}")
            PairingState.Failed(PairingFailure.FAILED)
        }
        if (!cancelled) onState(result)
    }

    private fun pair(): PairingState {
        var failure = PairingFailure.NO_PC_FOUND
        var result: PairingState? = null

        // Returns true once an attempt got far enough that no other PC may be tried.
        fun attempt(host: String, port: Int): Boolean {
            when (val outcome = pairWith(host, port)) {
                is Outcome.Final -> result = outcome.state
                is Outcome.TryNext -> failure = maxOf(failure, outcome.reason)
            }
            return result != null
        }

        if (manualHost.isNotEmpty() && attempt(manualHost, Protocol.DEFAULT_TCP_PORT)) return result!!
        if (attempt(LOOPBACK, Protocol.DEFAULT_TCP_PORT)) return result!!
        repeat(DISCOVERY_ROUNDS) {
            val finished = discovery.search(DISCOVERY_ROUND_MS, { !cancelled }) { offer ->
                when {
                    offer.version < Protocol.PROTOCOL_VERSION -> {
                        failure = maxOf(failure, PairingFailure.VERSION_MISMATCH)
                        false
                    }
                    offer.pairing -> attempt(offer.hostAddress, offer.tcpPort)
                    else -> {
                        failure = maxOf(failure, PairingFailure.WINDOW_CLOSED)
                        false
                    }
                }
            }
            if (finished) return result!!
        }
        return PairingState.Failed(failure)
    }

    private sealed interface Outcome {
        data class Final(val state: PairingState) : Outcome
        data class TryNext(val reason: PairingFailure) : Outcome
    }

    private fun failed(reason: PairingFailure) = Outcome.Final(PairingState.Failed(reason))

    private fun pairWith(host: String, port: Int): Outcome {
        if (cancelled) return failed(PairingFailure.FAILED)
        val ch = try {
            SecureChannel.open(host, port, CONNECT_TIMEOUT_MS, REPLY_TIMEOUT_MS, trusted = null)
        } catch (_: NotSecureException) {
            return Outcome.TryNext(PairingFailure.PC_NOT_ANSWERING)
        } catch (_: Exception) {
            return Outcome.TryNext(PairingFailure.NO_PC_FOUND)
        }
        channel = ch
        try {
            if (cancelled) return failed(PairingFailure.FAILED)
            return exchange(ch, host, port)
        } finally {
            synchronized(this) { comparing = null }
            channel = null
            ch.dispose()
        }
    }

    private fun exchange(ch: SecureChannel, host: String, port: Int): Outcome {
        val phoneNonce = ByteArray(PairingCode.NONCE_LEN).also(SecureRandom()::nextBytes)
        val challenge = try {
            ch.send(
                Protocol.FRAME_PAIR_START,
                Protocol.buildPairStartPayload(deviceName, PairingCode.commitment(phoneNonce))
            )
            Protocol.parsePairChallenge(expect(ch, Protocol.FRAME_PAIR_CHALLENGE))
        } catch (_: IOException) {
            null
        } ?: return Outcome.TryNext(PairingFailure.PC_NOT_ANSWERING)

        if (!challenge.ok) {
            return Outcome.TryNext(
                when (challenge.error) {
                    Protocol.ERROR_PAIRING_CLOSED -> PairingFailure.WINDOW_CLOSED
                    Protocol.ERROR_UNSUPPORTED_VERSION -> PairingFailure.VERSION_MISMATCH
                    else -> PairingFailure.PC_NOT_ANSWERING
                }
            )
        }
        val pcNonce = challenge.nonce
        if (pcNonce == null || pcNonce.size != PairingCode.NONCE_LEN) return failed(PairingFailure.FAILED)

        ch.send(Protocol.FRAME_PAIR_REVEAL, Protocol.buildPairRevealPayload(phoneNonce))
        val compare = PairingState.Compare(
            hostName = challenge.hostName,
            code = PairingCode.compute(ch.fingerprint, phoneNonce, pcNonce)
        )
        synchronized(this) {
            comparing = compare
            onState(compare)
        }

        ch.setReadTimeout(CONFIRM_TIMEOUT_MS)
        val result = Protocol.parsePairResult(expect(ch, Protocol.FRAME_PAIR_RESULT))
        if (result == null || !result.ok || result.deviceId.isEmpty() || result.token.isEmpty()) {
            val declined = result?.error == Protocol.ERROR_PAIRING_DECLINED
            return failed(if (declined) PairingFailure.DECLINED_ON_PC else PairingFailure.FAILED)
        }

        // The PC keeps this phone only after the user confirmed here as well.
        val confirmedInTime = confirmed.await(CONFIRM_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        if (!confirmedInTime || cancelled) return failed(PairingFailure.FAILED)
        ch.setReadTimeout(REPLY_TIMEOUT_MS)
        ch.send(Protocol.FRAME_PAIR_DONE, Protocol.buildPairDonePayload(ok = true))
        if (!Protocol.parsePairDone(expect(ch, Protocol.FRAME_PAIR_DONE))) return failed(PairingFailure.FAILED)

        onPaired(
            PairedPc(
                fingerprint = Hex.encode(ch.fingerprint),
                deviceId = result.deviceId,
                token = result.token,
                hostName = challenge.hostName,
                lastIp = if (host == LOOPBACK) "" else host,
                lastPort = port
            )
        )
        return Outcome.Final(PairingState.Success(challenge.hostName))
    }

    private fun expect(ch: SecureChannel, frameType: Byte): ByteArray {
        val frame = ch.receive()
        if (frame.type != frameType) throw IOException("Unexpected frame ${frame.type}")
        return frame.payload
    }

    companion object {
        private const val TAG = "PhoneKeyPairing"
        private const val LOOPBACK = "127.0.0.1"
        private const val CONNECT_TIMEOUT_MS = 2_000
        private const val REPLY_TIMEOUT_MS = 5_000
        private const val CONFIRM_TIMEOUT_MS = 120_000
        private const val DISCOVERY_ROUNDS = 3
        private const val DISCOVERY_ROUND_MS = 1_500L
    }
}

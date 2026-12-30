package com.phonekey.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.util.Log
import com.phonekey.app.protocol.Protocol
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException

/** Finds PCs on the local network by UDP broadcast. Answers are hints, never proof of identity. */
class LanDiscovery(private val context: Context) {

    /**
     * Broadcasts once and passes every PC that answers within [durationMs] to [onOffer], until it
     * returns true. Time spent inside [onOffer] is not counted, so a bogus answer cannot use up the
     * time and hide the real PC. Returns whether [onOffer] returned true.
     */
    fun search(
        durationMs: Long,
        keepGoing: () -> Boolean,
        onOffer: (Protocol.DiscoveryOffer) -> Boolean
    ): Boolean {
        val multicastLock = acquireMulticastLock()
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                val request = Protocol.buildDiscoverPacket()
                for (address in broadcastAddresses()) {
                    try {
                        socket.send(DatagramPacket(request, request.size, address, Protocol.DEFAULT_UDP_PORT))
                    } catch (e: Exception) {
                        Log.d(TAG, "UDP broadcast to ${address.hostAddress} failed: ${e.message}")
                    }
                }

                val seen = HashSet<Pair<String, Int>>()
                val buf = ByteArray(2048)
                var deadline = SystemClock.elapsedRealtime() + durationMs
                while (keepGoing() && seen.size < MAX_OFFERS) {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) break
                    socket.soTimeout = remaining.toInt()
                    val reply = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(reply)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    val sender = reply.address?.hostAddress ?: continue
                    val offer = Protocol.parseDiscoveryOffer(sender, reply.data, reply.length) ?: continue
                    if (!seen.add(offer.hostAddress to offer.tcpPort)) continue

                    val started = SystemClock.elapsedRealtime()
                    if (onOffer(offer)) return true
                    deadline += SystemClock.elapsedRealtime() - started
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "UDP discovery error: ${e.message}")
        } finally {
            try {
                multicastLock?.release()
            } catch (_: Exception) {
            }
        }
        return false
    }

    private fun acquireMulticastLock(): WifiManager.MulticastLock? {
        return try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifi?.createMulticastLock("phone-key-udp-discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun broadcastAddresses(): List<InetAddress> {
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

    companion object {
        private const val TAG = "PhoneKeyDiscovery"
        private const val MAX_OFFERS = 16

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

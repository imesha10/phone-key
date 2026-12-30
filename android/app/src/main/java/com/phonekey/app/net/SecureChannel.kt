package com.phonekey.app.net

import android.annotation.SuppressLint
import com.phonekey.app.protocol.Hex
import com.phonekey.app.protocol.PairingCode
import com.phonekey.app.protocol.Protocol
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** The other end is reachable but is not one of the PCs this phone is paired with. */
class UntrustedPcException : IOException("Unknown PC certificate")

/** The other end is reachable but does not speak the encrypted protocol. */
class NotSecureException(cause: Exception) : IOException("No encrypted connection", cause)

/**
 * TLS 1.3 connection to a PC that is identified by its certificate fingerprint instead of a public
 * certificate authority. There is no unencrypted fallback.
 */
class SecureChannel private constructor(
    private val raw: Socket,
    private val tls: SSLSocket,
    val fingerprint: ByteArray
) {
    private val input = DataInputStream(BufferedInputStream(tls.inputStream))
    private val output: OutputStream = tls.outputStream

    fun send(frameType: Byte, payload: ByteArray) = Protocol.writeFrame(output, frameType, payload)

    fun receive(): Protocol.Frame = Protocol.readFrame(input)

    /** A read that sees no data for this long fails; the connection must not be used afterwards. */
    fun setReadTimeout(timeoutMs: Int) {
        tls.soTimeout = timeoutMs
    }

    /**
     * Cuts the connection from any thread, including the main thread, and unblocks pending reads
     * and writes. Nothing is sent, so this never waits for the network.
     */
    fun abort() {
        quietly { raw.shutdownInput() }
        quietly { raw.shutdownOutput() }
        quietly { raw.close() }
    }

    /** Frees everything. Not for the main thread. */
    fun dispose() {
        abort()
        quietly { tls.close() }
    }

    companion object {
        /**
         * Connects and completes the handshake.
         *
         * [trusted] holds the accepted certificate fingerprints. `null` accepts any certificate and
         * is only for pairing, where the user verifies [fingerprint] by comparing codes.
         *
         * @throws UntrustedPcException if the certificate is not in [trusted].
         * @throws NotSecureException if the peer accepted the connection but the handshake failed.
         */
        @Throws(IOException::class)
        fun open(
            host: String,
            port: Int,
            connectTimeoutMs: Int,
            readTimeoutMs: Int,
            trusted: Set<String>?
        ): SecureChannel {
            val raw = Socket()
            try {
                raw.connect(InetSocketAddress(host, port), connectTimeoutMs)
                raw.tcpNoDelay = true
                return handshake(raw, host, port, readTimeoutMs, trusted)
            } catch (e: Exception) {
                quietly { raw.close() }
                throw e
            }
        }

        private fun handshake(
            raw: Socket,
            host: String,
            port: Int,
            readTimeoutMs: Int,
            trusted: Set<String>?
        ): SecureChannel {
            val trustManager = FingerprintTrustManager(trusted)
            // A context of its own per connection, so no TLS session is ever resumed.
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf(trustManager), null)
            val tls = context.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            try {
                tls.enabledProtocols = arrayOf("TLSv1.3")
                tls.soTimeout = readTimeoutMs
                tls.startHandshake()
            } catch (e: Exception) {
                throw if (trustManager.rejected) UntrustedPcException() else NotSecureException(e)
            }
            // Checked again on the finished connection rather than relying on the callback alone.
            val seen = PairingCode.fingerprint(tls.session.peerCertificates[0].encoded)
            if (trusted != null && Hex.encode(seen) !in trusted) throw UntrustedPcException()
            return SecureChannel(raw, tls, seen)
        }

        private inline fun quietly(block: () -> Unit) {
            try {
                block()
            } catch (_: Exception) {
            }
        }
    }

    /** Pins certificates. TLS itself makes sure the peer owns the matching private key. */
    @SuppressLint("CustomX509TrustManager")
    private class FingerprintTrustManager(private val trusted: Set<String>?) : X509TrustManager {
        @Volatile
        var rejected = false
            private set

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("No certificate")
            if (trusted != null && Hex.encode(PairingCode.fingerprint(leaf.encoded)) !in trusted) {
                rejected = true
                throw CertificateException("Certificate does not belong to a paired PC")
            }
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("Client role only")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}

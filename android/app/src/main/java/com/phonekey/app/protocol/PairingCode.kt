package com.phonekey.app.protocol

import java.nio.ByteBuffer
import java.security.MessageDigest

object Hex {
    private const val DIGITS = "0123456789abcdef"

    fun encode(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            append(DIGITS[(b.toInt() shr 4) and 0x0F])
            append(DIGITS[b.toInt() and 0x0F])
        }
    }

    fun decode(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        return ByteArray(text.length / 2) { i ->
            val hi = Character.digit(text[i * 2], 16)
            val lo = Character.digit(text[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            (hi * 16 + lo).toByte()
        }
    }
}

/**
 * The 6-digit comparison code shown on phone and PC while pairing (see `PROTOCOL.md`).
 *
 * The code covers the certificate each side actually saw. The phone commits to its nonce before
 * it learns the PC's, so nobody in the middle can pick values that make two codes match.
 */
object PairingCode {
    const val NONCE_LEN = 32
    private val COMMIT_LABEL = "PHONE_KEY_V2 commit".toByteArray(Charsets.US_ASCII)
    private val CODE_LABEL = "PHONE_KEY_V2 code".toByteArray(Charsets.US_ASCII)

    fun fingerprint(certificateDer: ByteArray): ByteArray = sha256(certificateDer)

    fun commitment(phoneNonce: ByteArray): ByteArray = sha256(COMMIT_LABEL, phoneNonce)

    fun compute(fingerprint: ByteArray, phoneNonce: ByteArray, pcNonce: ByteArray): String {
        val digest = sha256(CODE_LABEL, fingerprint, phoneNonce, pcNonce)
        val number = java.lang.Long.remainderUnsigned(ByteBuffer.wrap(digest).long, 1_000_000L)
        return number.toString().padStart(6, '0')
    }

    private fun sha256(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEach(digest::update)
        return digest.digest()
    }
}

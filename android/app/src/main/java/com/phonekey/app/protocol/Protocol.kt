package com.phonekey.app.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Exact wire implementation of the Phone Key protocol, version 2, defined in root `PROTOCOL.md`.
 * All TCP frames travel inside TLS 1.3, see `net/SecureChannel.kt`.
 */
object Protocol {
    /** Unchanged since version 1 so old and new apps still find each other and can ask for an update. */
    const val DISCOVERY_MAGIC = "PHONE_KEY_V1"
    const val DEFAULT_TCP_PORT = 55133
    const val DEFAULT_UDP_PORT = 55134

    const val PROTOCOL_VERSION = 2
    const val MAX_PAYLOAD_LEN = 65_536

    const val FRAME_HELLO: Byte = 0x01
    const val FRAME_HELLO_ACK: Byte = 0x02
    const val FRAME_PING: Byte = 0x04
    const val FRAME_PONG: Byte = 0x05
    const val FRAME_CONTROL: Byte = 0x06
    const val FRAME_KEY_EVENT: Byte = 0x10
    const val FRAME_TEXT_INPUT: Byte = 0x11
    const val FRAME_MACRO: Byte = 0x12
    const val FRAME_LOCK_STATE: Byte = 0x13
    const val FRAME_PAIR_START: Byte = 0x20
    const val FRAME_PAIR_CHALLENGE: Byte = 0x21
    const val FRAME_PAIR_REVEAL: Byte = 0x22
    const val FRAME_PAIR_RESULT: Byte = 0x23
    const val FRAME_PAIR_DONE: Byte = 0x24

    const val TRANSPORT_USB = "usb"
    const val TRANSPORT_WIFI = "wifi"

    const val CMD_SWITCH_TO_USB = "switch_to_usb"
    const val CMD_RELEASE_ALL = "release_all"

    const val ACTION_DOWN = "down"
    const val ACTION_UP = "up"
    const val ACTION_TAP = "tap"

    const val ERROR_UNSUPPORTED_VERSION = "unsupported_version"
    const val ERROR_NOT_PAIRED = "not_paired"
    const val ERROR_PAIRING_CLOSED = "pairing_closed"
    const val ERROR_PAIRING_DECLINED = "pairing_declined"

    object Keys {
        // Letters
        const val A = "a"
        const val B = "b"
        const val C = "c"
        const val D = "d"
        const val E = "e"
        const val F = "f"
        const val G = "g"
        const val H = "h"
        const val I = "i"
        const val J = "j"
        const val K = "k"
        const val L = "l"
        const val M = "m"
        const val N = "n"
        const val O = "o"
        const val P = "p"
        const val Q = "q"
        const val R = "r"
        const val S = "s"
        const val T = "t"
        const val U = "u"
        const val V = "v"
        const val W = "w"
        const val X = "x"
        const val Y = "y"
        const val Z = "z"

        // Digits
        const val DIGIT_0 = "0"
        const val DIGIT_1 = "1"
        const val DIGIT_2 = "2"
        const val DIGIT_3 = "3"
        const val DIGIT_4 = "4"
        const val DIGIT_5 = "5"
        const val DIGIT_6 = "6"
        const val DIGIT_7 = "7"
        const val DIGIT_8 = "8"
        const val DIGIT_9 = "9"

        // Punctuation & Symbols (US-104)
        const val GRAVE = "grave"
        const val MINUS = "minus"
        const val EQUAL = "equal"
        const val LBRACKET = "lbracket"
        const val RBRACKET = "rbracket"
        const val BACKSLASH = "backslash"
        const val SEMICOLON = "semicolon"
        const val APOSTROPHE = "apostrophe"
        const val COMMA = "comma"
        const val PERIOD = "period"
        const val SLASH = "slash"

        // Whitespace, Editing & Control
        const val ENTER = "enter"
        const val TAB = "tab"
        const val BACKSPACE = "backspace"
        const val SPACE = "space"
        const val ESCAPE = "escape"
        const val DELETE = "delete"
        const val INSERT = "insert"

        // Navigation & Arrows
        const val LEFT = "left"
        const val RIGHT = "right"
        const val UP = "up"
        const val DOWN = "down"
        const val HOME = "home"
        const val END = "end"
        const val PAGE_UP = "page_up"
        const val PAGE_DOWN = "page_down"

        // System & Lock Keys
        const val PRINT_SCREEN = "print_screen"
        const val PAUSE = "pause"
        const val MENU = "menu"
        const val CAPS_LOCK = "caps_lock"
        const val NUM_LOCK = "num_lock"
        const val SCROLL_LOCK = "scroll_lock"

        // Function Keys
        const val F1 = "f1"
        const val F2 = "f2"
        const val F3 = "f3"
        const val F4 = "f4"
        const val F5 = "f5"
        const val F6 = "f6"
        const val F7 = "f7"
        const val F8 = "f8"
        const val F9 = "f9"
        const val F10 = "f10"
        const val F11 = "f11"
        const val F12 = "f12"

        // Modifiers
        const val LCTRL = "lctrl"
        const val RCTRL = "rctrl"
        const val LSHIFT = "lshift"
        const val RSHIFT = "rshift"
        const val LALT = "lalt"
        const val RALT = "ralt"
        const val LWIN = "lwin"
        const val RWIN = "rwin"
        const val CTRL = "ctrl"
        const val SHIFT = "shift"
        const val ALT = "alt"
        const val WIN = "win"

        // Media & Volume
        const val MEDIA_PLAY_PAUSE = "media_play_pause"
        const val MEDIA_NEXT = "media_next"
        const val MEDIA_PREV = "media_prev"
        const val MEDIA_STOP = "media_stop"
        const val VOLUME_UP = "volume_up"
        const val VOLUME_DOWN = "volume_down"
        const val VOLUME_MUTE = "volume_mute"

        val ALL_CANONICAL_KEYS: Set<String> = setOf(
            A, B, C, D, E, F, G, H, I, J, K, L, M, N, O, P, Q, R, S, T, U, V, W, X, Y, Z,
            DIGIT_0, DIGIT_1, DIGIT_2, DIGIT_3, DIGIT_4, DIGIT_5, DIGIT_6, DIGIT_7, DIGIT_8, DIGIT_9,
            GRAVE, MINUS, EQUAL, LBRACKET, RBRACKET, BACKSLASH, SEMICOLON, APOSTROPHE, COMMA, PERIOD, SLASH,
            ENTER, TAB, BACKSPACE, SPACE, ESCAPE, DELETE, INSERT,
            LEFT, RIGHT, UP, DOWN, HOME, END, PAGE_UP, PAGE_DOWN,
            PRINT_SCREEN, PAUSE, MENU, CAPS_LOCK, NUM_LOCK, SCROLL_LOCK,
            F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, F12,
            LCTRL, RCTRL, LSHIFT, RSHIFT, LALT, RALT, LWIN, RWIN, CTRL, SHIFT, ALT, WIN,
            MEDIA_PLAY_PAUSE, MEDIA_NEXT, MEDIA_PREV, MEDIA_STOP, VOLUME_UP, VOLUME_DOWN, VOLUME_MUTE
        )
    }

    object Macros {
        const val NEOVIM_SAVE = "neovim_save"
        const val NEOVIM_SAVE_QUIT = "neovim_save_quit"
        const val WORD_BACKSPACE = "word_backspace"
        const val WORD_DELETE = "word_delete"
        const val WORD_LEFT = "word_left"
        const val WORD_RIGHT = "word_right"
        const val UNDO = "undo"
        const val REDO = "redo"
        const val SELECT_ALL = "select_all"
        const val COPY = "copy"
        const val CUT = "cut"
        const val PASTE = "paste"

        val ALL_MACROS: Set<String> = setOf(
            NEOVIM_SAVE, NEOVIM_SAVE_QUIT,
            WORD_BACKSPACE, WORD_DELETE, WORD_LEFT, WORD_RIGHT,
            UNDO, REDO, SELECT_ALL, COPY, CUT, PASTE
        )
    }

    data class Frame(
        val type: Byte,
        val payload: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Frame) return false
            return type == other.type && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            return 31 * type.toInt() + payload.contentHashCode()
        }
    }

    data class DiscoveryOffer(
        val hostAddress: String,
        val tcpPort: Int,
        val hostName: String,
        /** 0 for PCs that still run version 1, which cannot encrypt. */
        val version: Int,
        /** Start of the PC's certificate fingerprint. Only a hint: the certificate itself is checked. */
        val pcId: String,
        /** True while the PC is waiting for a new phone. */
        val pairing: Boolean
    )

    data class LockState(
        val capsLock: Boolean = false,
        val numLock: Boolean = false,
        val scrollLock: Boolean = false
    )

    data class HelloAck(
        val ok: Boolean,
        val hostName: String,
        val error: String?,
        val lockState: LockState = LockState()
    )

    fun buildDiscoverPacket(): ByteArray {
        val json = JSONObject()
            .put("magic", DISCOVERY_MAGIC)
            .put("type", "discover")
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    fun parseDiscoveryOffer(hostAddress: String, bytes: ByteArray, length: Int): DiscoveryOffer? {
        return try {
            val text = String(bytes, 0, length, Charsets.UTF_8)
            val json = JSONObject(text)
            if (json.optString("magic") != DISCOVERY_MAGIC) return null
            if (json.optString("type") != "offer") return null
            val tcpPort = json.optInt("tcp_port", DEFAULT_TCP_PORT)
            if (tcpPort !in 1..65535) return null
            val hostName = json.optString("host_name").ifBlank { hostAddress }
            DiscoveryOffer(
                hostAddress = hostAddress,
                tcpPort = tcpPort,
                hostName = hostName,
                version = json.optInt("version", 0),
                pcId = json.optString("pc_id"),
                pairing = json.optBoolean("pairing", false)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun buildHelloPayload(
        deviceName: String,
        transport: String,
        deviceId: String,
        token: String
    ): ByteArray {
        val json = JSONObject()
            .put("version", PROTOCOL_VERSION)
            .put("device_name", deviceName)
            .put("transport", transport)
            .put("device_id", deviceId)
            .put("token", token)
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    data class PairChallenge(
        val ok: Boolean,
        val error: String?,
        val hostName: String,
        val nonce: ByteArray?
    )

    data class PairResult(
        val ok: Boolean,
        val error: String?,
        val deviceId: String,
        val token: String
    )

    fun buildPairStartPayload(deviceName: String, commitment: ByteArray): ByteArray {
        return JSONObject()
            .put("version", PROTOCOL_VERSION)
            .put("device_name", deviceName)
            .put("commit", Hex.encode(commitment))
            .toString().toByteArray(Charsets.UTF_8)
    }

    fun parsePairChallenge(payload: ByteArray): PairChallenge? {
        return try {
            val json = JSONObject(String(payload, Charsets.UTF_8))
            PairChallenge(
                ok = json.optBoolean("ok", false),
                error = if (json.isNull("error")) null else json.optString("error"),
                hostName = json.optString("host_name").ifBlank { "Windows PC" },
                nonce = Hex.decode(json.optString("nonce"))
            )
        } catch (_: Exception) {
            null
        }
    }

    fun buildPairRevealPayload(nonce: ByteArray): ByteArray {
        return JSONObject().put("nonce", Hex.encode(nonce)).toString().toByteArray(Charsets.UTF_8)
    }

    fun parsePairResult(payload: ByteArray): PairResult? {
        return try {
            val json = JSONObject(String(payload, Charsets.UTF_8))
            PairResult(
                ok = json.optBoolean("ok", false),
                error = if (json.isNull("error")) null else json.optString("error"),
                deviceId = json.optString("device_id"),
                token = json.optString("token")
            )
        } catch (_: Exception) {
            null
        }
    }

    fun buildPairDonePayload(ok: Boolean): ByteArray {
        return JSONObject().put("ok", ok).toString().toByteArray(Charsets.UTF_8)
    }

    fun parsePairDone(payload: ByteArray): Boolean {
        return try {
            JSONObject(String(payload, Charsets.UTF_8)).optBoolean("ok", false)
        } catch (_: Exception) {
            false
        }
    }

    fun parseHelloAck(payload: ByteArray): HelloAck? {
        return try {
            val json = JSONObject(String(payload, Charsets.UTF_8))
            val ok = json.optBoolean("ok", false)
            val hostName = json.optString("host_name", "Windows PC")
            val error = if (json.isNull("error")) null else json.optString("error").ifBlank { null }
            val lockState = LockState(
                capsLock = json.optBoolean("caps_lock", false),
                numLock = json.optBoolean("num_lock", false),
                scrollLock = json.optBoolean("scroll_lock", false)
            )
            HelloAck(ok, hostName, error, lockState)
        } catch (_: Exception) {
            null
        }
    }

    fun buildControlPayload(cmd: String): ByteArray {
        return JSONObject().put("cmd", cmd).toString().toByteArray(Charsets.UTF_8)
    }

    fun parseControlCmd(payload: ByteArray): String? {
        return try {
            JSONObject(String(payload, Charsets.UTF_8)).optString("cmd").ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    fun buildKeyEventPayload(
        action: String,
        key: String,
        modifiers: List<String> = emptyList()
    ): ByteArray {
        val json = JSONObject()
            .put("action", action)
            .put("key", key)
        if (action == ACTION_TAP && modifiers.isNotEmpty()) {
            val mods = JSONArray()
            modifiers.forEach { mods.put(it) }
            json.put("modifiers", mods)
        }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    fun buildTextInputPayload(
        text: String,
        enter: Boolean = false,
        shiftEnter: Boolean = false
    ): ByteArray {
        val json = JSONObject()
            .put("text", text)
            .put("enter", enter)
            .put("shift_enter", shiftEnter)
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    fun buildMacroPayload(id: String): ByteArray {
        return JSONObject().put("id", id).toString().toByteArray(Charsets.UTF_8)
    }

    fun parseLockState(payload: ByteArray): LockState? {
        return try {
            val json = JSONObject(String(payload, Charsets.UTF_8))
            LockState(
                capsLock = json.optBoolean("caps_lock", false),
                numLock = json.optBoolean("num_lock", false),
                scrollLock = json.optBoolean("scroll_lock", false)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun encodeTimestampBe(timestampMs: Long): ByteArray {
        return ByteBuffer.allocate(8)
            .order(ByteOrder.BIG_ENDIAN)
            .putLong(timestampMs)
            .array()
    }

    fun decodeTimestampBe(payload: ByteArray): Long? {
        if (payload.size != 8) return null
        return ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).long
    }

    @Throws(IOException::class)
    fun writeFrame(
        out: OutputStream,
        frameType: Byte,
        payload: ByteArray,
        offset: Int = 0,
        length: Int = payload.size
    ) {
        if (length < 0 || length > MAX_PAYLOAD_LEN) {
            throw IOException("Outgoing frame payload length $length exceeds max $MAX_PAYLOAD_LEN")
        }
        // Header and payload go out in one write: one TLS record, one packet, one radio wake-up.
        val frame = ByteArray(5 + length)
        frame[0] = frameType
        frame[1] = ((length ushr 24) and 0xFF).toByte()
        frame[2] = ((length ushr 16) and 0xFF).toByte()
        frame[3] = ((length ushr 8) and 0xFF).toByte()
        frame[4] = (length and 0xFF).toByte()
        payload.copyInto(frame, 5, offset, offset + length)
        out.write(frame)
        out.flush()
    }

    @Throws(IOException::class)
    fun readFrame(input: InputStream): Frame {
        val dataIn = if (input is DataInputStream) input else DataInputStream(input)
        val type = try {
            dataIn.readByte()
        } catch (e: EOFException) {
            throw e
        }
        val len = dataIn.readInt()
        if (len < 0 || len > MAX_PAYLOAD_LEN) {
            throw IOException("Incoming frame payload length $len exceeds max $MAX_PAYLOAD_LEN")
        }
        val payload = ByteArray(len)
        if (len > 0) {
            dataIn.readFully(payload)
        }
        return Frame(type, payload)
    }
}

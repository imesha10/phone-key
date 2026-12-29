package com.phonekey.app

import com.phonekey.app.net.OutboundQueue
import com.phonekey.app.protocol.Protocol
import com.phonekey.app.ui.WindowsKeyboardView
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class ProtocolTest {

    @Test
    fun frameRoundTripPreservesBigEndianHeaderAndPayload() {
        val out = ByteArrayOutputStream()
        val payload = Protocol.buildControlPayload(Protocol.CMD_RELEASE_ALL)
        Protocol.writeFrame(out, Protocol.FRAME_CONTROL, payload)

        val encoded = out.toByteArray()
        assertEquals(Protocol.FRAME_CONTROL, encoded[0])
        val encodedLen = ((encoded[1].toInt() and 0xFF) shl 24) or
            ((encoded[2].toInt() and 0xFF) shl 16) or
            ((encoded[3].toInt() and 0xFF) shl 8) or
            (encoded[4].toInt() and 0xFF)
        assertEquals(payload.size, encodedLen)

        val decoded = Protocol.readFrame(ByteArrayInputStream(encoded))
        assertEquals(Protocol.FRAME_CONTROL, decoded.type)
        assertArrayEquals(payload, decoded.payload)
        assertEquals(Protocol.CMD_RELEASE_ALL, Protocol.parseControlCmd(decoded.payload))
    }

    @Test(expected = IOException::class)
    fun rejectsOversizedIncomingFrame() {
        val oversized = Protocol.MAX_PAYLOAD_LEN + 1
        val header = byteArrayOf(
            Protocol.FRAME_TEXT_INPUT,
            ((oversized ushr 24) and 0xFF).toByte(),
            ((oversized ushr 16) and 0xFF).toByte(),
            ((oversized ushr 8) and 0xFF).toByte(),
            (oversized and 0xFF).toByte()
        )
        Protocol.readFrame(ByteArrayInputStream(header))
    }

    @Test
    fun constantsMatchPhoneKeyV1Spec() {
        assertEquals("PHONE_KEY_V1", Protocol.DISCOVERY_MAGIC)
        assertEquals(55133, Protocol.DEFAULT_TCP_PORT)
        assertEquals(55134, Protocol.DEFAULT_UDP_PORT)
        assertEquals(65536, Protocol.MAX_PAYLOAD_LEN)
        assertEquals(0x01.toByte(), Protocol.FRAME_HELLO)
        assertEquals(0x02.toByte(), Protocol.FRAME_HELLO_ACK)
        assertEquals(0x04.toByte(), Protocol.FRAME_PING)
        assertEquals(0x05.toByte(), Protocol.FRAME_PONG)
        assertEquals(0x06.toByte(), Protocol.FRAME_CONTROL)
        assertEquals(0x10.toByte(), Protocol.FRAME_KEY_EVENT)
        assertEquals(0x11.toByte(), Protocol.FRAME_TEXT_INPUT)
        assertEquals(0x12.toByte(), Protocol.FRAME_MACRO)
        assertEquals(0x13.toByte(), Protocol.FRAME_LOCK_STATE)
    }

    @Test
    fun discoveryAndHandshakePayloadsMatchSpec() {
        val discover = JSONObject(String(Protocol.buildDiscoverPacket(), Charsets.UTF_8))
        assertEquals("PHONE_KEY_V1", discover.getString("magic"))
        assertEquals("discover", discover.getString("type"))

        val offerJson = """{"magic":"PHONE_KEY_V1","type":"offer","tcp_port":55133,"host_name":"WORKSTATION","auth_required":true}"""
        val offer = Protocol.parseDiscoveryOffer("192.168.1.50", offerJson.toByteArray(), offerJson.length)
        assertNotNull(offer)
        assertEquals("192.168.1.50", offer!!.hostAddress)
        assertEquals(55133, offer.tcpPort)
        assertEquals("WORKSTATION", offer.hostName)
        assertTrue(offer.authRequired)

        // Wrong magic (e.g. Phone Mic) must be ignored
        val wrongMagic = """{"magic":"HANDY_PHONE_MIC_V1","type":"offer","tcp_port":55123,"host_name":"PC","auth_required":false}"""
        assertNull(Protocol.parseDiscoveryOffer("192.168.1.50", wrongMagic.toByteArray(), wrongMagic.length))

        val hello = JSONObject(String(Protocol.buildHelloPayload("Galaxy S23", "usb", "1234"), Charsets.UTF_8))
        assertEquals(1, hello.getInt("version"))
        assertEquals("Galaxy S23", hello.getString("device_name"))
        assertEquals("usb", hello.getString("transport"))
        assertEquals("1234", hello.getString("pin"))

        val ackOk = Protocol.parseHelloAck(
            """{"ok":true,"host_name":"WORKSTATION","error":null,"caps_lock":true,"num_lock":true,"scroll_lock":false}"""
                .toByteArray(Charsets.UTF_8)
        )
        assertNotNull(ackOk)
        assertTrue(ackOk!!.ok)
        assertEquals("WORKSTATION", ackOk.hostName)
        assertNull(ackOk.error)
        assertTrue(ackOk.lockState.capsLock)
        assertTrue(ackOk.lockState.numLock)
        assertFalse(ackOk.lockState.scrollLock)

        val ackReject = Protocol.parseHelloAck(
            """{"ok":false,"host_name":"WORKSTATION","error":"invalid_pin","caps_lock":false,"num_lock":false,"scroll_lock":false}"""
                .toByteArray(Charsets.UTF_8)
        )
        assertNotNull(ackReject)
        assertFalse(ackReject!!.ok)
        assertEquals("invalid_pin", ackReject.error)
    }

    @Test
    fun keyEventTextInputMacroAndLockStateFramesMatchSpec() {
        val tapWithMods = JSONObject(
            String(Protocol.buildKeyEventPayload(Protocol.ACTION_TAP, Protocol.Keys.P, listOf("ctrl", "shift")), Charsets.UTF_8)
        )
        assertEquals("tap", tapWithMods.getString("action"))
        assertEquals("p", tapWithMods.getString("key"))
        val modsArr = tapWithMods.getJSONArray("modifiers")
        assertEquals(2, modsArr.length())
        assertEquals("ctrl", modsArr.getString(0))
        assertEquals("shift", modsArr.getString(1))

        val downEvent = JSONObject(
            String(Protocol.buildKeyEventPayload(Protocol.ACTION_DOWN, Protocol.Keys.ALT, listOf("ctrl")), Charsets.UTF_8)
        )
        assertEquals("down", downEvent.getString("action"))
        assertEquals("alt", downEvent.getString("key"))
        assertFalse("down events must omit modifiers", downEvent.has("modifiers"))

        val textPayload = JSONObject(
            String(Protocol.buildTextInputPayload("Hello, world! 👋", enter = true, shiftEnter = false), Charsets.UTF_8)
        )
        assertEquals("Hello, world! 👋", textPayload.getString("text"))
        assertTrue(textPayload.getBoolean("enter"))
        assertFalse(textPayload.getBoolean("shift_enter"))

        val macroPayload = JSONObject(
            String(Protocol.buildMacroPayload(Protocol.Macros.NEOVIM_SAVE), Charsets.UTF_8)
        )
        assertEquals("neovim_save", macroPayload.getString("id"))

        val lockState = Protocol.parseLockState(
            """{"caps_lock":true,"num_lock":false,"scroll_lock":true}""".toByteArray(Charsets.UTF_8)
        )
        assertNotNull(lockState)
        assertTrue(lockState!!.capsLock)
        assertFalse(lockState.numLock)
        assertTrue(lockState.scrollLock)

        val ts = 1735471259123L
        val encodedTs = Protocol.encodeTimestampBe(ts)
        assertEquals(8, encodedTs.size)
        assertEquals(ts, Protocol.decodeTimestampBe(encodedTs))
    }

    @Test
    fun everyKeyboardAndFunctionStripKeyMatchesCanonicalProtocolRegistry() {
        val keyboardSpecs = WindowsKeyboardView.allSpecs()
        assertTrue("Expected full Windows keyboard layout", keyboardSpecs.size >= 50)
        for (spec in keyboardSpecs) {
            if (spec.canonicalKey != null) {
                assertTrue(
                    "Unknown keyboard canonical key '${spec.canonicalKey}'",
                    spec.canonicalKey in Protocol.Keys.ALL_CANONICAL_KEYS
                )
            }
            if (spec.macroId != null) {
                assertTrue(
                    "Unknown keyboard macro '${spec.macroId}'",
                    spec.macroId in Protocol.Macros.ALL_MACROS
                )
            }
        }

        val fnSpecs = MainActivity.allFunctionStripSpecs()
        assertEquals(28, fnSpecs.size)
        for (spec in fnSpecs) {
            if (spec.canonicalKey != null) {
                assertTrue(
                    "Unknown function strip canonical key '${spec.canonicalKey}'",
                    spec.canonicalKey in Protocol.Keys.ALL_CANONICAL_KEYS
                )
            }
            if (spec.macroId != null) {
                assertTrue(
                    "Unknown function strip macro '${spec.macroId}'",
                    spec.macroId in Protocol.Macros.ALL_MACROS
                )
            }
        }
    }

    @Test
    fun outboundQueueMaintainsFifoOrderAndPreservesControlOnOverflow() {
        val queue = OutboundQueue(maxCapacity = 3)
        queue.enqueue(Protocol.FRAME_CONTROL, byteArrayOf(1))
        queue.enqueue(Protocol.FRAME_KEY_EVENT, byteArrayOf(2))
        queue.enqueue(Protocol.FRAME_KEY_EVENT, byteArrayOf(3))
        // Overflow: should drop oldest non-control (byte 2), keeping control (byte 1)
        queue.enqueue(Protocol.FRAME_TEXT_INPUT, byteArrayOf(4))

        assertEquals(3, queue.size())
        assertEquals(Protocol.FRAME_CONTROL, queue.takeNext(0L)!!.type)
        assertEquals(3.toByte(), queue.takeNext(0L)!!.payload[0])
        assertEquals(4.toByte(), queue.takeNext(0L)!!.payload[0])
        assertNull(queue.takeNext(0L))
    }
}

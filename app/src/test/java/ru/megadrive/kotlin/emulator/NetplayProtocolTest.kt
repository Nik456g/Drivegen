package ru.megadrive.kotlin.emulator

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class NetplayProtocolTest {
    @Test fun inputPacketRoundTripsWithHashAndBothButtonBytes() {
        val hash = ByteArray(32) { it.toByte() }
        val message = NetplayMessage(
            type = NetplayMessageType.INPUT,
            sessionId = 123456L,
            frameNumber = 987L,
            playerSlot = 2,
            buttons = 0xA5,
            payload = hash
        )
        val decoded = NetplayProtocol.decode(NetplayProtocol.encode(message))
        assertEquals(message.type, decoded.type)
        assertEquals(message.sessionId, decoded.sessionId)
        assertEquals(message.frameNumber, decoded.frameNumber)
        assertEquals(message.playerSlot, decoded.playerSlot)
        assertEquals(message.buttons, decoded.buttons)
        assertArrayEquals(hash, decoded.payload)
    }

    @Test fun wrongMagicIsRejected() {
        val packet = NetplayProtocol.encode(NetplayMessage(NetplayMessageType.HELLO)).also {
            it[0] = (it[0].toInt() xor 0x7F).toByte()
        }
        assertTrue(runCatching { NetplayProtocol.decode(packet) }.exceptionOrNull() is IOException)
    }

    @Test fun trailingBytesAreRejected() {
        val packet = NetplayProtocol.encode(NetplayMessage(NetplayMessageType.HELLO)) + byteArrayOf(0)
        assertTrue(runCatching { NetplayProtocol.decode(packet) }.exceptionOrNull() is IOException)
    }

    @Test fun oversizedPayloadIsRejectedBeforeEncoding() {
        val error = runCatching {
            NetplayProtocol.encode(NetplayMessage(NetplayMessageType.INPUT, payload = ByteArray(129)))
        }.exceptionOrNull()
        assertNotNull(error)
    }
    @Test fun welcomeAcknowledgementRoundTrips() {
        val hash = ByteArray(32) { (it xor 0x5A).toByte() }
        val message = NetplayMessage(
            type = NetplayMessageType.WELCOME_ACK,
            sessionId = 0x1020304050607080L,
            playerSlot = 2,
            payload = hash
        )
        val decoded = NetplayProtocol.decode(NetplayProtocol.encode(message))
        assertEquals(NetplayMessageType.WELCOME_ACK, decoded.type)
        assertEquals(message.sessionId, decoded.sessionId)
        assertEquals(2, decoded.playerSlot)
        assertArrayEquals(hash, decoded.payload)
    }

}

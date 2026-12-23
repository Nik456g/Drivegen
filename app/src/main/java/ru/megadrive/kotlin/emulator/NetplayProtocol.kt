package ru.megadrive.kotlin.emulator

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** Сообщения сетевого протокола для двух устройств в одной локальной сети. */
enum class NetplayMessageType(val code: Int) {
    HELLO(1), WELCOME(2), REJECT(3), INPUT(4), DISCONNECT(5), INPUT_ACK(6), WELCOME_ACK(7);

    companion object {
        fun fromCode(code: Int): NetplayMessageType =
            entries.firstOrNull { it.code == code }
                ?: throw IOException("Неизвестный тип сетевого пакета: $code")
    }
}

data class NetplayMessage(
    val type: NetplayMessageType,
    val sessionId: Long = 0L,
    val frameNumber: Long = 0L,
    val playerSlot: Int = 0,
    val buttons: Int = 0,
    val payload: ByteArray = ByteArray(0)
)

/** Компактный бинарный протокол с ограничением размера входящего пакета. */
object NetplayProtocol {
    private const val MAGIC = 0x4D444E50 // MDNP
    private const val VERSION = 4
    const val MAX_PACKET_SIZE = 512
    private const val MAX_PAYLOAD_SIZE = 128

    fun encode(message: NetplayMessage): ByteArray {
        require(message.playerSlot in 0..2)
        require(message.frameNumber >= 0L)
        require(message.buttons in 0..0xFF)
        require(message.payload.size <= MAX_PAYLOAD_SIZE)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeShort(VERSION)
            out.writeByte(message.type.code)
            out.writeLong(message.sessionId)
            out.writeLong(message.frameNumber)
            out.writeByte(message.playerSlot)
            out.writeInt(message.buttons and 0xFF)
            out.writeShort(message.payload.size)
            out.write(message.payload)
        }
        return bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): NetplayMessage {
        if (bytes.size !in 30..MAX_PACKET_SIZE) {
            throw IOException("Некорректный размер сетевого пакета: ${bytes.size}")
        }
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC) throw IOException("Неверная сигнатура сетевого протокола")
            val version = input.readUnsignedShort()
            if (version != VERSION) throw IOException("Неподдерживаемая версия сетевого протокола: $version")
            val type = NetplayMessageType.fromCode(input.readUnsignedByte())
            val sessionId = input.readLong()
            val frame = input.readLong()
            val slot = input.readUnsignedByte()
            val buttons = input.readInt()
            val payloadSize = input.readUnsignedShort()
            if (frame < 0L || slot !in 0..2 || buttons !in 0..0xFF || payloadSize > MAX_PAYLOAD_SIZE) {
                throw IOException("Некорректные поля сетевого пакета")
            }
            if (payloadSize != input.available()) throw IOException("Длина полезной нагрузки не совпадает с заголовком")
            val payload = ByteArray(payloadSize).also(input::readFully)
            return NetplayMessage(type, sessionId, frame, slot, buttons, payload)
        }
    }
}

data class NetplayInputFrame(
    val frameNumber: Long,
    val player1Buttons: Int,
    val player2Buttons: Int
)

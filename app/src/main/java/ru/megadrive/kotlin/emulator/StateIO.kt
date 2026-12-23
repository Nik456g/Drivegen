package ru.megadrive.kotlin.emulator

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** Общий проверяемый контейнер небольших бинарных состояний компонентов. */
internal object StateIO {
    fun encode(magic: Int, version: Int = 1, body: (DataOutputStream) -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(magic)
            out.writeInt(version)
            body(out)
        }
        return bytes.toByteArray()
    }

    fun <T> decode(
        bytes: ByteArray,
        magic: Int,
        version: Int = 1,
        body: (DataInputStream) -> T
    ): T {
        require(bytes.isNotEmpty()) { "Пустой блок состояния" }
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            require(input.readInt() == magic) { "Неверная сигнатура блока состояния" }
            val actualVersion = input.readInt()
            require(actualVersion == version) { "Неподдерживаемая версия блока: $actualVersion" }
            val result = body(input)
            require(input.available() == 0) { "В блоке состояния обнаружены лишние данные" }
            return result
        }
    }
    fun <T> decodeCompatible(
        magic: Int,
        bytes: ByteArray,
        minimumVersion: Int,
        maximumVersion: Int,
        body: (DataInputStream, Int) -> T
    ): T {
        require(bytes.isNotEmpty()) { "Пустой блок состояния" }
        require(minimumVersion > 0 && maximumVersion >= minimumVersion)
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            require(input.readInt() == magic) { "Неверная сигнатура блока состояния" }
            val actualVersion = input.readInt()
            require(actualVersion in minimumVersion..maximumVersion) {
                "Неподдерживаемая версия блока: $actualVersion"
            }
            val result = body(input, actualVersion)
            require(input.available() == 0) { "В блоке состояния обнаружены лишние данные" }
            return result
        }
    }

}

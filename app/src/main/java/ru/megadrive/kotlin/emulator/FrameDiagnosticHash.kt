package ru.megadrive.kotlin.emulator

import java.security.MessageDigest

/** SHA-256 диагностического снимка; предназначен для поиска расхождений, а не для проверки ROM. */
object FrameDiagnosticHash {
    fun calculate(machine: MegaDriveMachine, frameNumber: Long): String =
        calculateBytes(machine, frameNumber).joinToString("") { "%02x".format(it) }

    /** Хеширует состояние компонентов машины и номер кадра. */
    fun calculateBytes(machine: MegaDriveMachine, frameNumber: Long): ByteArray =
        calculateBytes(machine, frameNumber, schedulerState = null)

    /**
     * Хеширует также внутренние счётчики планировщика. Для сетевой игры
     * используйте эту перегрузку: одинаковое состояние регистров CPU при
     * разных дробных остатках времени ещё не означает одинаковую временную шкалу.
     */
    fun calculateBytes(
        machine: MegaDriveMachine,
        frameNumber: Long,
        schedulerState: ByteArray?
    ): ByteArray {
        require(frameNumber >= 0L)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(
            byteArrayOf(
                (frameNumber ushr 56).toByte(), (frameNumber ushr 48).toByte(),
                (frameNumber ushr 40).toByte(), (frameNumber ushr 32).toByte(),
                (frameNumber ushr 24).toByte(), (frameNumber ushr 16).toByte(),
                (frameNumber ushr 8).toByte(), frameNumber.toByte()
            )
        )
        machine.saveStateSections().toSortedMap().forEach { (name, bytes) ->
            digest.update(name.toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(bytes)
        }
        if (schedulerState != null) {
            digest.update("scheduler".toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(schedulerState)
        }
        return digest.digest()
    }
}

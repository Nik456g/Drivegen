package ru.megadrive.kotlin.emulator

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.io.IOException

class SaveStateManagerTest {
    private fun rom(seed: Int = 0): ByteArray {
        val data = ByteArray(0x2000)
        data[0] = 0x00; data[1] = 0xFF.toByte(); data[2] = 0x00; data[3] = 0x00
        data[4] = 0x00; data[5] = 0x00; data[6] = 0x01; data[7] = 0x00
        data[0x100] = seed.toByte()
        return data
    }

    private fun machine(image: ByteArray): MegaDriveMachine = MegaDriveMachine().also {
        it.loadCartridge("manager-test.bin", image)
    }

    @Test fun wrongRomIsRejected() {
        val dir = Files.createTempDirectory("md-rom-check").toFile()
        try {
            val original = rom(1)
            val m = machine(original)
            val scheduler = MachineScheduler(m)
            val manager = SaveStateManager(dir)
            manager.saveMachine(1, m, scheduler)
            val error = runCatching { manager.load(1, rom(2)) }.exceptionOrNull()
            assertNotNull(error)
            assertTrue(error is IOException)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun damagedSectionCrcIsRejected() {
        val dir = Files.createTempDirectory("md-crc-check").toFile()
        try {
            val image = rom()
            val manager = SaveStateManager(dir)
            manager.save(2, image, 0, mapOf("test_state" to byteArrayOf(10, 20, 30, 40)))
            val file = File(dir, "slot_2.mdks")
            val bytes = file.readBytes()
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0x55).toByte()
            file.writeBytes(bytes)
            val error = runCatching { manager.load(2, image) }.exceptionOrNull()
            assertNotNull(error)
            assertTrue(error is IOException)
        } finally {
            dir.deleteRecursively()
        }
    }
}

package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Cpu68000StackBankTest {
    private fun word(rom: ByteArray, address: Int, value: Int) {
        rom[address] = (value ushr 8).toByte()
        rom[address + 1] = value.toByte()
    }

    private fun long(rom: ByteArray, address: Int, value: Int) {
        word(rom, address, value ushr 16)
        word(rom, address + 2, value)
    }

    private fun cpu(program: IntArray): Cpu68000 {
        val rom = ByteArray(0x4000)
        long(rom, 0x00, 0x00FF0000)
        long(rom, 0x04, 0x00000100)
        long(rom, 8 * 4, 0x00000300) // privilege violation vector
        long(rom, 25 * 4, 0x00000300) // level-1 autovector
        program.forEachIndexed { index, opcode -> word(rom, 0x100 + index * 2, opcode) }
        word(rom, 0x300, 0x4E73) // RTE
        return Cpu68000(MemoryBus(rom)).also { it.reset() }
    }

    @Test
    fun opcode4E67MovesActiveA7IntoUserStackPointer() {
        val processor = cpu(intArrayOf(0x4E67))
        val expected = processor.a[7]
        assertEquals(4, processor.step())
        assertEquals(expected, processor.usp)
        assertEquals(expected, processor.ssp)
        assertEquals(0x102, processor.pc)
    }

    @Test
    fun bothMoveUspDirectionsWorkWithoutChangingFlags() {
        val processor = cpu(intArrayOf(0x4E63, 0x4E6B)) // MOVE A3,USP; MOVE USP,A3
        processor.a[3] = 0x00123456
        val oldSr = 0x2700
        processor.step()
        assertEquals(0x00123456, processor.usp)
        processor.a[3] = 0
        processor.step()
        assertEquals(0x00123456, processor.a[3])
        assertEquals(oldSr, processor.sr) // SR is not modified by either instruction.
    }

    @Test
    fun interruptSwitchesToSupervisorStackAndRteRestoresUserStack() {
        val processor = cpu(intArrayOf(
            0x4E63,       // MOVE A3,USP
            0x027C, 0xD8FF // ANDI #$D8FF,SR -> user mode, interrupt mask 0
        ))
        processor.a[3] = 0x00123456
        processor.step()
        processor.step()
        assertEquals(0, processor.sr and 0x2000)
        assertEquals(0x00123456, processor.a[7])

        val oldUserPc = processor.pc
        assertTrue(processor.acceptInterrupt(1) > 0)
        assertTrue(processor.sr and 0x2000 != 0)
        assertEquals(0x00FEFFFA, processor.a[7])
        assertEquals(0x00123456, processor.usp)
        assertEquals(0x00000300, processor.pc)

        processor.step() // RTE in the vector handler
        assertEquals(0, processor.sr and 0x2000)
        assertEquals(0x00123456, processor.a[7])
        assertEquals(oldUserPc, processor.pc)
    }

    @Test
    fun moveUspIsPrivilegedAndEntersPrivilegeViolationExceptionInUserMode() {
        val processor = cpu(intArrayOf(
            0x4E63,             // MOVE A3,USP while in supervisor mode.
            0x027C, 0xD8FF,     // ANDI #$D8FF,SR switches into user mode.
            0x4E67              // MOVE A7,USP must raise privilege violation in user mode.
        ))
        processor.a[3] = 0x00123456
        processor.step()
        processor.step()
        assertEquals(0, processor.sr and 0x2000)
        val userStack = processor.a[7]
        assertEquals(34, processor.step())
        assertTrue(processor.sr and 0x2000 != 0)
        assertEquals(0x00000300, processor.pc)
        // The exception frame was stacked on SSP; USP remains the user stack.
        assertEquals(userStack, processor.usp)
        assertEquals(0x00FEFFFA, processor.a[7])
        processor.step() // RTE returns to the instruction which caused the exception.
        assertEquals(0, processor.sr and 0x2000)
        assertEquals(0x106, processor.pc)
    }

    @Test
    fun saveStateRetainsInactiveStackBank() {
        val processor = cpu(intArrayOf(0x4E63))
        processor.a[3] = 0x00123456
        processor.step()
        val saved = processor.saveState()
        val restored = cpu(intArrayOf(0x4E71))
        restored.loadState(saved)
        assertEquals(0x00123456, restored.usp)
        assertEquals(0x00FF0000, restored.ssp)
    }
}

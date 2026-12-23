package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Z80ResetLineTest {
    @Test
    fun assertingA11200ResetsZ80ProgramCounterAndReleaseRestartsAtZero() {
        val rom = ByteArray(0x1000)
        putLong(rom, 0, 0x00FF0000)
        putLong(rom, 4, 0x00000200)
        putWord(rom, 0x200, 0x60FE) // BRA.S -2

        val machine = MegaDriveMachine().also { it.loadCartridge("z80-reset-edge.bin", rom) }
        // JP 1234h; advancing once leaves the sound CPU away from reset PC.
        machine.z80Bus.writeByte(0, 0xC3)
        machine.z80Bus.writeByte(1, 0x34)
        machine.z80Bus.writeByte(2, 0x12)
        machine.z80Cpu.step()
        assertEquals(0x1234, machine.z80Cpu.pc)

        machine.bus.writeByte(0xA11200, 0x00) // RESET asserted, active low.
        machine.synchronizeZ80ResetLine()
        assertEquals(0, machine.z80Cpu.pc)
        assertFalse(machine.bus.canRunZ80())

        machine.bus.writeByte(0xA11200, 0x01) // RESET released.
        machine.synchronizeZ80ResetLine()
        assertTrue(machine.bus.canRunZ80())
        assertEquals("CPU must restart from address 0000", 0, machine.z80Cpu.pc)
    }

    private fun putWord(data: ByteArray, address: Int, value: Int) {
        data[address] = (value ushr 8).toByte()
        data[address + 1] = value.toByte()
    }

    private fun putLong(data: ByteArray, address: Int, value: Int) {
        putWord(data, address, value ushr 16)
        putWord(data, address + 2, value)
    }
}

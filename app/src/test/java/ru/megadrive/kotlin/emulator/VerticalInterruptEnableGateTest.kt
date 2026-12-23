package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Test

class VerticalInterruptEnableGateTest {
    @Test fun disabledVIntDoesNotEnter68000InterruptHandler() {
        val machine = machineWithInterruptHandler()
        machine.video.registers[1] = machine.video.registers[1] and 0xDF
        val scheduler = MachineScheduler(machine, VideoStandard.NTSC, 44_100)

        scheduler.runFrame()

        assertEquals("V-INT disabled in VDP R1 must not execute its handler", 0, machine.cpu.d[0])
    }

    @Test fun enabledVIntEnters68000InterruptHandler() {
        val machine = machineWithInterruptHandler()
        machine.video.registers[1] = machine.video.registers[1] or 0x20
        val scheduler = MachineScheduler(machine, VideoStandard.NTSC, 44_100)

        scheduler.runFrame()

        assertEquals(1, machine.cpu.d[0])
    }

    private fun machineWithInterruptHandler(): MegaDriveMachine {
        val rom = ByteArray(0x1000)
        putLong(rom, 0, 0x00FF0000)
        putLong(rom, 4, 0x200)
        putLong(rom, 30 * 4, 0x300)
        putWord(rom, 0x200, 0x46FC) // MOVE #$2000,SR: supervisor, all interrupts enabled
        putWord(rom, 0x202, 0x2000)
        putWord(rom, 0x204, 0x60FE)
        putWord(rom, 0x300, 0x7001) // MOVEQ #1,D0: marks that the IRQ handler ran
        putWord(rom, 0x302, 0x60FE) // stay in the handler for the rest of the frame
        return MegaDriveMachine().also { it.loadCartridge("vint-enable-test.bin", rom) }
    }

    private fun putWord(bytes: ByteArray, at: Int, value: Int) {
        bytes[at] = (value ushr 8).toByte(); bytes[at + 1] = value.toByte()
    }
    private fun putLong(bytes: ByteArray, at: Int, value: Int) {
        putWord(bytes, at, value ushr 16); putWord(bytes, at + 2, value)
    }
}

package ru.megadrive.kotlin.emulator

import org.junit.Assert.*
import org.junit.Test

class Z80CpuTest {
    private fun createMachine(): MegaDriveMachine {
        val rom = ByteArray(0x400)
        rom[0] = 0x00; rom[1] = 0xFF.toByte(); rom[2] = 0x10; rom[3] = 0x00
        rom[4] = 0x00; rom[5] = 0x00; rom[6] = 0x01; rom[7] = 0x00
        val machine = MegaDriveMachine()
        machine.loadCartridge("z80-test.bin", rom)
        return machine
    }

    @Test fun loadStoreAndRestoreState() {
        val machine = createMachine()
        val z80 = machine.z80Cpu
        val program = intArrayOf(0x3E, 0x42, 0x32, 0xFF, 0x1F, 0x3A, 0xFF, 0x1F, 0x00)
        program.forEachIndexed { index, opcode -> machine.z80Bus.writeByte(index, opcode) }
        assertEquals(7, z80.step())
        val saved = z80.saveState()
        z80.step(); z80.step()
        val after = z80.saveState()
        assertEquals(0x42, z80.a)
        z80.loadState(saved)
        assertArrayEquals(saved, z80.saveState())
        z80.step(); z80.step()
        assertArrayEquals(after, z80.saveState())
    }


    @Test fun pushPopAfRestoresBothAccumulatorAndFlags() {
        val machine = createMachine()
        val z80 = machine.z80Cpu
        val program = intArrayOf(0x3E, 0x85, 0xA7, 0xF5, 0x3E, 0x00, 0xF1)
        program.forEachIndexed { index, opcode -> machine.z80Bus.writeByte(index, opcode) }
        repeat(6) { z80.step() }
        assertEquals(0x85, z80.a)
        assertEquals(0x90, z80.f)
    }

    @Test fun unsupportedStateVersionIsRejectedWithoutMutation() {
        val z80 = createMachine().z80Cpu
        val state = z80.saveState()
        val changed = state.copyOf().also { it[7] = 2 }
        assertTrue(runCatching { z80.loadState(changed) }.isFailure)
        assertArrayEquals(state, z80.saveState())
    }
    @Test fun recentInstructionTraceIsIncludedInDiagnostics() {
        val machine = createMachine()
        val z80 = machine.z80Cpu
        intArrayOf(0x3E, 0x42, 0xA7).forEachIndexed { index, opcode -> machine.z80Bus.writeByte(index, opcode) }
        z80.step()
        z80.step()
        val report = z80.debugState()
        assertTrue(report.contains("Последние инструкции Z80:"))
        assertTrue(report.contains("0000:3E"))
        assertTrue(report.contains("0002:A7"))
    }

}

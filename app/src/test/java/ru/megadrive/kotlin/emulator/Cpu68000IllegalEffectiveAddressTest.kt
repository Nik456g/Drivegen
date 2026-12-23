package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Cpu68000IllegalEffectiveAddressTest {
    private fun putWord(bytes: ByteArray, address: Int, value: Int) {
        bytes[address] = (value ushr 8).toByte()
        bytes[address + 1] = value.toByte()
    }

    private fun putLong(bytes: ByteArray, address: Int, value: Int) {
        putWord(bytes, address, value ushr 16)
        putWord(bytes, address + 2, value)
    }

    @Test
    fun opcodeB348RaisesIllegalInstructionExceptionInsteadOfStoppingEmulator() {
        val rom = ByteArray(0x1000)
        putLong(rom, 0, 0x00FF0000)
        putLong(rom, 4, 0x100)
        putLong(rom, 4 * 4, 0x300) // vector 4: illegal instruction
        putWord(rom, 0x100, 0xB348) // EOR.W D1,A0 — invalid An-direct destination
        putWord(rom, 0x300, 0x4E73) // RTE

        val machine = MegaDriveMachine()
        machine.loadCartridge("zero-tolerance-opcode-test.bin", rom)
        val cpu = machine.cpu
        cpu.a[0] = 0x00FF0100
        cpu.d[1] = 0x00001234

        assertEquals(34, cpu.step())
        assertEquals(0x300, cpu.pc)
        assertFalse(cpu.halted)

        // The MC68000 group-1/2 exception frame stores the next PC.
        assertEquals(0x102, machine.bus.read32(cpu.a[7] + 2))
        cpu.step() // RTE resumes after the illegal instruction.
        assertEquals(0x102, cpu.pc)
    }

    @Test
    fun reportedZeroToleranceAddressIsDecodedAsIllegalEorAndVectorsCorrectly() {
        val rom = ByteArray(0x20000)
        putLong(rom, 0, 0x00FF0000)
        putLong(rom, 4, 0x01F8AC)
        putLong(rom, 4 * 4, 0x00000300)
        putWord(rom, 0x01F8AC, 0xB348) // EOR.W D1,A0
        putWord(rom, 0x0300, 0x4E73) // Test handler: RTE
        val machine = MegaDriveMachine()
        machine.loadCartridge("opcode-address-regression.bin", rom)

        machine.cpu.step()

        assertEquals(4, machine.cpu.lastExceptionVector)
        assertEquals(0x01F8AC, machine.cpu.lastExceptionInstructionAddress)
        assertEquals(0x00000300, machine.cpu.pc)
        assertTrue(machine.cpu.lastError!!.contains("EOR.W D1,A0"))
        assertFalse(machine.cpu.halted)
    }

    @Test
    fun eorWordToAddressRegisterIndirectRemainsSupported() {
        val rom = ByteArray(0x1000)
        putLong(rom, 0, 0x00FF0000)
        putLong(rom, 4, 0x100)
        putLong(rom, 4 * 4, 0x300)
        putWord(rom, 0x100, 0xB350) // EOR.W D1,(A0)
        val machine = MegaDriveMachine()
        machine.loadCartridge("eor-memory-test.bin", rom)
        val cpu = machine.cpu
        cpu.a[0] = 0x00FF0100
        cpu.d[1] = 0x0000000F
        machine.bus.write16(cpu.a[0], 0x00F0)

        cpu.step()

        assertEquals(0x00FF, machine.bus.read16(0x00FF0100))
        assertEquals(0x102, cpu.pc)
        assertFalse(cpu.halted)
    }
    @Test
    fun onlyLegalAddressRegisterSourceFormsAreAcceptedForEaToDnOperations() {
        // On MC68000 An is permitted for ADD/SUB/CMP word and long forms,
        // but not byte forms and not OR/AND forms.
        val legal = intArrayOf(
            0x9048, // SUB.W A0,D0
            0xB048, // CMP.W A0,D0
            0xD048, // ADD.W A0,D0
            0x9088, // SUB.L A0,D0
            0xB088, // CMP.L A0,D0
            0xD088  // ADD.L A0,D0
        )
        for (opcode in legal) {
            val rom = ByteArray(0x1000)
            putLong(rom, 0, 0x00FF0000)
            putLong(rom, 4, 0x100)
            putLong(rom, 4 * 4, 0x300)
            putWord(rom, 0x100, opcode)
            val machine = MegaDriveMachine()
            machine.loadCartridge("legal-an-source-${opcode.toString(16)}.bin", rom)
            machine.cpu.a[0] = 0x12345678
            machine.cpu.d[0] = 0x00001000
            machine.cpu.step()
            assertEquals(0x102, machine.cpu.pc)
            assertEquals(null, machine.cpu.lastExceptionVector)
            assertFalse(machine.cpu.halted)
        }

        val illegal = intArrayOf(
            0x8008, // OR.B A0,D0
            0x8048, // OR.W A0,D0
            0xC008, // AND.B A0,D0
            0xC048, // AND.W A0,D0
            0x9008, // SUB.B A0,D0
            0xB008, // CMP.B A0,D0
            0xD008  // ADD.B A0,D0
        )
        for (opcode in illegal) {
            val rom = ByteArray(0x1000)
            putLong(rom, 0, 0x00FF0000)
            putLong(rom, 4, 0x100)
            putLong(rom, 4 * 4, 0x300)
            putWord(rom, 0x100, opcode)
            putWord(rom, 0x300, 0x4E73)
            val machine = MegaDriveMachine()
            machine.loadCartridge("illegal-an-source-${opcode.toString(16)}.bin", rom)
            assertEquals(34, machine.cpu.step())
            assertEquals(0x300, machine.cpu.pc)
            assertEquals(4, machine.cpu.lastExceptionVector)
            assertFalse(machine.cpu.halted)
        }
    }

    @Test
    fun illegalEaDiagnosticSurvivesCpuSaveStateRoundTrip() {
        val rom = ByteArray(0x1000)
        putLong(rom, 0, 0x00FF0000)
        putLong(rom, 4, 0x100)
        putLong(rom, 4 * 4, 0x300)
        putWord(rom, 0x100, 0xB348)
        val machine = MegaDriveMachine()
        machine.loadCartridge("illegal-state-test.bin", rom)
        machine.cpu.step()
        val saved = machine.cpu.saveState()

        val restoredMachine = MegaDriveMachine()
        restoredMachine.loadCartridge("illegal-state-test.bin", rom)
        restoredMachine.cpu.loadState(saved)
        assertEquals(4, restoredMachine.cpu.lastExceptionVector)
        assertEquals(0x100, restoredMachine.cpu.lastExceptionInstructionAddress)
        assertEquals(0x102, restoredMachine.cpu.lastExceptionReturnPc)
        assertTrue(restoredMachine.cpu.debugState().contains("вектор 4"))
    }

}

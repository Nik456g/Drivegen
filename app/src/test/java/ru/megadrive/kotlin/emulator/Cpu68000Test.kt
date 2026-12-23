package ru.megadrive.kotlin.emulator

import org.junit.Assert.*
import org.junit.Test

class Cpu68000Test {
    private fun createCpu(program: IntArray): Cpu68000 {
        val rom = ByteArray(0x1000)
        putLong(rom, 0, 0x00FF1000)
        putLong(rom, 4, 0x100)
        program.forEachIndexed { index, opcode -> putWord(rom, 0x100 + index * 2, opcode) }
        val machine = MegaDriveMachine()
        machine.loadCartridge("cpu-test.bin", rom)
        return machine.cpu
    }

    @Test fun moveqAndNopAdvanceProgramCounter() {
        val cpu = createCpu(intArrayOf(0x7012, 0x4E71))
        assertEquals(4, cpu.step())
        assertEquals(0x12, cpu.d[0])
        assertEquals(0x102, cpu.pc)
        assertEquals(4, cpu.step())
        assertEquals(0x104, cpu.pc)
    }

    @Test fun addqAndSubqUpdateDataRegister() {
        val cpu = createCpu(intArrayOf(0x7012, 0x5280, 0x5540))
        cpu.step() // D0=0x12
        cpu.step() // ADDQ.L #1,D0
        assertEquals(0x13, cpu.d[0])
        cpu.step() // SUBQ.W #2,D0
        assertEquals(0x11, cpu.d[0])
    }

    @Test fun branchAndLinkUnlinkWork() {
        val cpu = createCpu(intArrayOf(0x6002, 0x4E71, 0x4E50, 0xFFFC, 0x4E58, 0x4E71))
        cpu.step() // BRA +2
        assertEquals(0x104, cpu.pc)
        val originalStack = cpu.a[7]
        cpu.step() // LINK A0,#-4
        assertEquals(originalStack - 8, cpu.a[7])
        cpu.step() // UNLK A0
        assertEquals(originalStack, cpu.a[7])
    }

    @Test fun wordDisplacementBranchUsesPcAfterOpcodeAsItsBase() {
        // MOVEQ #0,D0 sets Z; BEQ.W +2 must land on 0x106, not 0x108.
        val cpu = createCpu(intArrayOf(
            0x7000,       // 0100: MOVEQ #0,D0
            0x6700, 0x0002, // 0102: BEQ.W 0106
            0x4E71,       // 0106: NOP (branch target)
            0x7202        // 0108: MOVEQ #2,D1 (must not execute)
        ))
        cpu.step()
        assertEquals(0x102, cpu.pc)
        cpu.step()
        assertEquals(0x106, cpu.pc)
        cpu.step()
        assertEquals(0x108, cpu.pc)
        assertEquals(0, cpu.d[1])
    }

    @Test fun dbccWordDisplacementUsesPcAfterOpcodeAsItsBase() {
        val cpu = createCpu(intArrayOf(
            0x7001,          // MOVEQ #1,D0
            0x51C8, 0xFFFE,  // DBF D0, back to 0102
            0x4E71           // NOP after loop
        ))
        cpu.step()
        assertEquals(0x102, cpu.pc)
        cpu.step()
        assertEquals(0, cpu.d[0] and 0xFFFF)
        assertEquals(0x102, cpu.pc)
        cpu.step()
        assertEquals(0xFFFF, cpu.d[0] and 0xFFFF)
        assertEquals(0x106, cpu.pc)
    }


    @Test fun movepWordReadsAlternateBytesAndPreservesUpperDataRegister() {
        val rom = ByteArray(0x1000)
        putLong(rom, 0, 0x00FF1000)
        putLong(rom, 4, 0x100)
        putWord(rom, 0x100, 0x0708) // MOVEP.W (16,A0),D3
        putWord(rom, 0x102, 0x0010)
        rom[0x210] = 0xAA.toByte()
        rom[0x212] = 0xBB.toByte()
        val machine = MegaDriveMachine()
        machine.loadCartridge("movep-test.bin", rom)
        val cpu = machine.cpu
        cpu.a[0] = 0x200
        cpu.d[3] = 0x12345678
        cpu.step()
        assertEquals(0x1234AABB, cpu.d[3])
        assertEquals(0x104, cpu.pc)
    }

    @Test fun asrWordMemoryUsesSignedRightShiftAndUpdatesExtendAndCarry() {
        val rom = ByteArray(0x1000)
        putLong(rom, 0, 0x00FF1000)
        putLong(rom, 4, 0x100)
        putWord(rom, 0x100, 0xE0E8) // ASR.W d16(A0)
        putWord(rom, 0x102, 0x0004)
        val machine = MegaDriveMachine()
        machine.loadCartridge("memory-shift-test.bin", rom)
        val cpu = machine.cpu
        cpu.a[0] = 0xFFE000
        machine.bus.write16(0xFFE004, 0x8001)

        cpu.step()

        assertEquals(0xC000, machine.bus.read16(0xFFE004))
        assertEquals(0x104, cpu.pc)
        assertEquals(0x19, cpu.sr and 0x1F) // X, N and C set; Z and V clear.
    }

    @Test fun absoluteShortTstReportsTheActualSignExtendedReadAddress() {
        val rom = ByteArray(0x1000)
        putLong(rom, 0, 0x00FF1000)
        putLong(rom, 4, 0x100)
        putWord(rom, 0x100, 0x4A38) // TST.B (xxx).W
        putWord(rom, 0x102, 0xFFF0) // Sign-extends to $FFFF_FFF0, 24-bit bus $FFFFF0.
        val machine = MegaDriveMachine()
        machine.loadCartridge("absolute-short-read-test.bin", rom)
        machine.bus.write8(0xFFFFF0, 0x7F)

        machine.cpu.step()

        val debug = machine.cpu.debugState()
        assertTrue(debug.contains("PC=000100 opcode=4A38 EA=FFFFF0 size=1 value=0000007F"))
        assertEquals(0x104, machine.cpu.pc)
    }

    @Test fun reservedOpcodeIsRejectedAndRecentInstructionTraceIsKept() {
        val cpu = createCpu(intArrayOf(0x4E71, 0x00C0))
        assertEquals(4, cpu.step())
        val error = runCatching { cpu.step() }.exceptionOrNull()
        assertTrue(error is UnsupportedInstructionException)
        assertEquals(0x00C0, (error as UnsupportedInstructionException).opcode)
        val state = cpu.debugState()
        assertTrue(state.contains("000100: 4E71"))
        assertTrue(state.contains("000102: 00C0"))
    }


    @Test fun sccWritesToAbsoluteWordEffectiveAddress() {
        val rom = ByteArray(0x1000)
        putLong(rom, 0, 0x00FF1000)
        putLong(rom, 4, 0x100)
        putWord(rom, 0x100, 0x50F8) // ST (xxx).W
        putWord(rom, 0x102, 0xFFF0.toInt()) // $FFFFF0 work RAM
        val machine = MegaDriveMachine()
        machine.loadCartridge("scc-test.bin", rom)
        assertEquals(12, machine.cpu.step())
        assertEquals(0xFF, machine.bus.read8(0xFFFFF0))
        assertEquals(0x104, machine.cpu.pc)
    }

    @Test fun stateRoundTripAndCorruptBlockRejection() {
        val cpu = createCpu(intArrayOf(0x70FF, 0x4E71))
        cpu.step()
        val saved = cpu.saveState()
        cpu.step()
        cpu.loadState(saved)
        assertArrayEquals(saved, cpu.saveState())
        val corrupted = saved.copyOf().also { it[0] = (it[0].toInt() xor 0x20).toByte() }
        assertTrue(runCatching { cpu.loadState(corrupted) }.isFailure)
        assertArrayEquals(saved, cpu.saveState())
    }

    private fun putWord(data: ByteArray, address: Int, value: Int) {
        data[address] = (value ushr 8).toByte(); data[address + 1] = value.toByte()
    }
    private fun putLong(data: ByteArray, address: Int, value: Int) {
        putWord(data, address, value ushr 16); putWord(data, address + 2, value)
    }
}

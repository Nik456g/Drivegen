package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Cpu68000ExtendedArithmeticTest {
    @Test fun cmpmWordComparesTwoPostincrementMemoryOperandsAndPreservesExtend() {
        val machine = machine(intArrayOf(0xB149)) // CMPM.W (A1)+,(A0)+
        val cpu = machine.cpu
        cpu.a[1] = 0x00FF0000
        cpu.a[0] = 0x00FF0010
        machine.bus.write16(cpu.a[1], 5)
        machine.bus.write16(cpu.a[0], 3)
        cpu.step()
        assertEquals(0x00FF0002, cpu.a[1])
        assertEquals(0x00FF0012, cpu.a[0])
        assertTrue((cpu.sr and 0x01) != 0) // borrow
        assertTrue((cpu.sr and 0x08) != 0) // negative
        assertEquals(0, cpu.sr and 0x10) // X is not changed by CMPM
    }

    @Test fun addxByteIncludesExtendAndSetsSignedOverflow() {
        val machine = machine(intArrayOf(0x46FC, 0x2010, 0xD100)) // set X, then ADDX.B D0,D0
        val cpu = machine.cpu
        cpu.d[0] = 0x7F
        cpu.step()
        cpu.step()
        assertEquals(0xFF, cpu.d[0] and 0xFF)
        assertTrue((cpu.sr and 0x08) != 0)
        assertTrue((cpu.sr and 0x02) != 0)
        assertFalse((cpu.sr and 0x01) != 0)
        assertFalse((cpu.sr and 0x10) != 0)
    }

    @Test fun subxByteBorrowsThroughExtendAndKeepsUpperRegisterBits() {
        val machine = machine(intArrayOf(0x46FC, 0x2010, 0x9300)) // set X, then SUBX.B D0,D1
        val cpu = machine.cpu
        cpu.d[0] = 1
        cpu.d[1] = 0x12345600
        cpu.step()
        cpu.step()
        assertEquals(0x123456FE, cpu.d[1])
        assertTrue((cpu.sr and 0x11) == 0x11) // X and C borrow
        assertTrue((cpu.sr and 0x08) != 0)
    }

    @Test fun addxWordPredecrementMemoryWritesDestinationAndUpdatesPointers() {
        val machine = machine(intArrayOf(0xD149)) // ADDX.W -(A1),-(A0)
        val cpu = machine.cpu
        cpu.a[1] = 0x00FF0004
        cpu.a[0] = 0x00FF0014
        machine.bus.write16(0x00FF0002, 4)
        machine.bus.write16(0x00FF0012, 6)
        cpu.step()
        assertEquals(0x00FF0002, cpu.a[1])
        assertEquals(0x00FF0012, cpu.a[0])
        assertEquals(10, machine.bus.read16(0x00FF0012))
    }

    private fun machine(program: IntArray): MegaDriveMachine {
        val rom = ByteArray(0x2000)
        putLong(rom, 0, 0x00FF1000)
        putLong(rom, 4, 0x100)
        program.forEachIndexed { index, opcode -> putWord(rom, 0x100 + index * 2, opcode) }
        return MegaDriveMachine().also { it.loadCartridge("68000-extended-test.bin", rom) }
    }

    private fun putWord(bytes: ByteArray, at: Int, value: Int) {
        bytes[at] = (value ushr 8).toByte(); bytes[at + 1] = value.toByte()
    }
    private fun putLong(bytes: ByteArray, at: Int, value: Int) {
        putWord(bytes, at, value ushr 16); putWord(bytes, at + 2, value)
    }
    @Test
    fun cmpaLongAddressRegisterDirectIsNotMisdecodedAsCmpm() {
        // Sonic 3 executes B5C9 = CMPA.L A1,A2. CMPM shares a broad opcode mask,
        // but size code 11 is reserved for CMPA.L and must reach the ALU decoder.
        val rom = ByteArray(0x1000)
        putLong(rom, 0, 0x00FF1000)
        putLong(rom, 4, 0x100)
        putWord(rom, 0x100, 0xB5C9)
        val machine = MegaDriveMachine()
        machine.loadCartridge("sonic3-cmpa-regression.bin", rom)
        val cpu = machine.cpu
        cpu.a[1] = 0x12345678
        cpu.a[2] = 0x12345678

        val cycles = cpu.step()

        assertTrue("CMPA must execute instead of raising unsupported-opcode", cycles > 0)
        assertEquals(0x102, cpu.pc)
        assertEquals(0x12345678, cpu.a[1])
        assertEquals(0x12345678, cpu.a[2])
        assertEquals("equal address registers set Z", 0x04, cpu.sr and 0x0F)
    }

    @Test
    fun cmpaLongSetsNegativeForUnsignedHighBitDifference() {
        val rom = ByteArray(0x1000)
        putLong(rom, 0, 0x00FF1000)
        putLong(rom, 4, 0x100)
        putWord(rom, 0x100, 0xB5C9) // CMPA.L A1,A2
        val machine = MegaDriveMachine()
        machine.loadCartridge("cmpa-flags-test.bin", rom)
        val cpu = machine.cpu
        cpu.a[1] = 0x80000000.toInt()
        cpu.a[2] = 0x00000001

        cpu.step()

        assertTrue("N must reflect the 32-bit subtraction result", (cpu.sr and 0x08) != 0)
        assertEquals(0x00, cpu.sr and 0x04)
        assertEquals(0x00000001, cpu.a[2])
    }

    @Test
    fun cmpmByteEncodingStillUsesPostIncrementMemoryCompare() {
        val machine = machine(intArrayOf(0xB109)) // CMPM.B (A1)+,(A0)+
        val cpu = machine.cpu
        cpu.a[0] = 0x00FF0010
        cpu.a[1] = 0x00FF0000
        machine.bus.write8(0x00FF0000, 0x02)
        machine.bus.write8(0x00FF0010, 0x03)

        cpu.step()

        assertEquals(0x00FF0011, cpu.a[0])
        assertEquals(0x00FF0001, cpu.a[1])
        assertEquals(0x102, cpu.pc)
    }

}

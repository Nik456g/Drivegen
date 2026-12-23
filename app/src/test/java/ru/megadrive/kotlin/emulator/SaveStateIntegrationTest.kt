package ru.megadrive.kotlin.emulator

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class SaveStateIntegrationTest {
    private fun createRom(): ByteArray {
        val rom = ByteArray(0x10000)
        putLong(rom, 0x00, 0x00FF0000)
        putLong(rom, 0x04, 0x00000100)
        for (address in 0x100 until rom.size - 1 step 2) putWord(rom, address, 0x4E71)
        putWord(rom, 0x100, 0x7012) // MOVEQ #$12,D0
        putWord(rom, 0x102, 0x7234) // MOVEQ #$34,D1
        return rom
    }

    private fun newMachine(): MegaDriveMachine = MegaDriveMachine().also {
        it.loadCartridge("save-state-test.bin", createRom())
    }

    @Test fun mainCpuSaveRestoreRepeatsSameInstruction() {
        val machine = newMachine()
        val cpu = machine.cpu
        assertEquals(4, cpu.step())
        val saved = cpu.saveState()
        assertEquals(4, cpu.step())
        val afterSecond = cpu.saveState()
        cpu.loadState(saved)
        assertArrayEquals(saved, cpu.saveState())
        assertEquals(4, cpu.step())
        assertArrayEquals(afterSecond, cpu.saveState())
    }

    @Test fun z80SaveRestorePreservesRegistersAndExecution() {
        val machine = newMachine()
        val z = machine.z80Cpu
        val bus = machine.z80Bus
        // LD A,42h ; LD (1FFFh),A ; LD A,(1FFFh)
        val program = intArrayOf(0x3E, 0x42, 0x32, 0xFF, 0x1F, 0x3A, 0xFF, 0x1F, 0x00)
        program.forEachIndexed { index, value -> bus.writeByte(index, value) }
        z.step()
        val saved = z.saveState()
        z.step(); z.step()
        val after = z.saveState()
        z.loadState(saved)
        assertArrayEquals(saved, z.saveState())
        z.step(); z.step()
        assertArrayEquals(after, z.saveState())
        assertEquals(0x42, z.a)
    }

    @Test fun ramAndVdpStateAreRestored() {
        val machine = newMachine()
        machine.bus.writeByte(0xE00010, 0x5A)
        machine.z80Bus.writeByte(0x0010, 0xA5)
        machine.video.vram[0x1234] = 0x67
        machine.video.cram[3] = 0x345
        machine.video.vsram[2] = 0x123
        val state = machine.saveStateSections()

        machine.bus.writeByte(0xE00010, 0x11)
        machine.z80Bus.writeByte(0x0010, 0x22)
        machine.video.vram[0x1234] = 0x00
        machine.video.cram[3] = 0
        machine.video.vsram[2] = 0

        machine.loadStateSections(state)
        assertEquals(0x5A, machine.bus.readByte(0xE00010))
        assertEquals(0xA5, machine.z80Bus.readByte(0x0010))
        assertEquals(0x67.toByte(), machine.video.vram[0x1234])
        assertEquals(0x345.toShort(), machine.video.cram[3])
        assertEquals(0x123.toShort(), machine.video.vsram[2])
    }

    @Test fun invalidComponentBlockDoesNotPartiallyRestoreMachine() {
        val machine = newMachine()
        machine.bus.writeByte(0xE00010, 0x31)
        val before = machine.saveStateSections()
        val bad = before.toMutableMap()
        bad["z80_cpu"] = byteArrayOf(1, 2, 3)
        machine.bus.writeByte(0xE00010, 0x77)

        assertTrue(runCatching { machine.loadStateSections(bad) }.isFailure)
        assertEquals(0x77, machine.bus.readByte(0xE00010))
        // Transaction rollback restores the state that existed immediately before load.
        assertNotNull(machine.cpu.debugState())
    }

    @Test fun saveManagerPersistsWholeMachineAndScheduler() {
        val machine = newMachine()
        val scheduler = MachineScheduler(machine)
        scheduler.runFrame()
        machine.bus.writeByte(0xE00010, 0x5C)
        val directory = Files.createTempDirectory("md-save-test").toFile()
        try {
            val manager = SaveStateManager(directory)
            manager.saveMachine(0, machine, scheduler)
            machine.bus.writeByte(0xE00010, 0x00)
            scheduler.runFrame()
            manager.loadMachine(0, machine, scheduler)
            assertEquals(0x5C, machine.bus.readByte(0xE00010))
            assertEquals(1L, scheduler.frameNumber)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun putWord(data: ByteArray, address: Int, value: Int) {
        data[address] = (value ushr 8).toByte(); data[address + 1] = value.toByte()
    }
    private fun putLong(data: ByteArray, address: Int, value: Int) {
        putWord(data, address, value ushr 16); putWord(data, address + 2, value)
    }
}

package ru.megadrive.kotlin.emulator

import org.junit.Assert.*
import org.junit.Test

class MachineSchedulerTest {
    private fun machine(): MegaDriveMachine {
        val rom = ByteArray(0x10000)
        putLong(rom, 0, 0x00FF0000)
        putLong(rom, 4, 0x100)
        for (address in 0x100 until rom.size - 1 step 2) putWord(rom, address, 0x4E71)
        return MegaDriveMachine().also { it.loadCartridge("scheduler-test.bin", rom) }
    }

    @Test fun schedulerProducesFrameAndStereoPcm() {
        val scheduler = MachineScheduler(machine())
        val result = scheduler.runFrame()
        assertEquals(1L, result.frameNumber)
        assertEquals(320 * 224, result.pixels.size)
        assertTrue(result.pcm.isNotEmpty())
        assertEquals(0, result.pcm.size % 2)
    }

    @Test fun schedulerEmitsTheClockDerivedPcmSampleCountWithoutLineRounding() {
        val scheduler = MachineScheduler(machine(), VideoStandard.NTSC, 44100)
        val first = scheduler.runFrame()
        val second = scheduler.runFrame()
        // NTSC frame length is 896040 master clocks. The first two frames
        // contain 735 and 736 stereo frames respectively at 44.1 kHz.
        assertEquals(735 * 2, first.pcm.size)
        assertEquals(736 * 2, second.pcm.size)
    }


    @Test fun legalStopInstructionWaitsForInterruptInsteadOfFreezingTheGame() {
        val rom = ByteArray(0x1000)
        putLong(rom, 0, 0x00FF0000)
        putLong(rom, 4, 0x200)
        // VDP vertical interrupt vector (level 6, autovector 30).
        putLong(rom, 30 * 4, 0x300)
        // STOP #$2000 unmasks interrupts while remaining in supervisor mode.
        putWord(rom, 0x200, 0x4E72)
        putWord(rom, 0x202, 0x2000)
        // After interrupt return, remain in a harmless branch loop.
        putWord(rom, 0x204, 0x60FE)
        putWord(rom, 0x300, 0x4E73) // RTE

        val machine = MegaDriveMachine().also {
            it.loadCartridge("stop-interrupt-test.bin", rom)
        }
        machine.video.registers[1] = machine.video.registers[1] or 0x20 // V-INT enabled
        val scheduler = MachineScheduler(machine, VideoStandard.NTSC, 44_100)

        val result = scheduler.runFrame()

        assertNull("STOP is a normal CPU state, not an emulation error", result.error)
        assertFalse("V-INT must wake the stopped 68000", machine.cpu.stopped)
        assertTrue("The game must keep advancing after RTE", scheduler.frameNumber > 0L)
    }

    @Test fun schedulerStateRestoresFrameCounter() {
        val scheduler = MachineScheduler(machine())
        scheduler.runFrame()
        val state = scheduler.saveState()
        scheduler.runFrame()
        scheduler.loadState(state)
        assertEquals(1L, scheduler.frameNumber)
    }

    @Test fun schedulerStateCanResumeOnNativeAudioRateDifferentFromSavedRate() {
        val saved = MachineScheduler(machine(), VideoStandard.NTSC, 44_100)
        saved.runFrame()
        val state = saved.saveState()
        val resumed = MachineScheduler(machine(), VideoStandard.NTSC, 48_000)

        resumed.loadState(state)

        assertEquals(1L, resumed.frameNumber)
        assertEquals(48_000, resumed.getAudioSampleRate())
        assertEquals(801 * 2, resumed.runFrame().pcm.size)
    }

    @Test fun ntscFrameRateIsAbout599() {
        val scheduler = MachineScheduler(machine(), VideoStandard.NTSC)
        assertTrue(scheduler.getFrameRate() in 59.8..60.0)
    }

    private fun putWord(data: ByteArray, address: Int, value: Int) {
        data[address] = (value ushr 8).toByte(); data[address + 1] = value.toByte()
    }
    private fun putLong(data: ByteArray, address: Int, value: Int) {
        putWord(data, address, value ushr 16); putWord(data, address + 2, value)
    }
}

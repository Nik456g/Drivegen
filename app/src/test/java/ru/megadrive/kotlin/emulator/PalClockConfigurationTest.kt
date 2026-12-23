package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Test

class PalClockConfigurationTest {
    private fun testRom(): ByteArray = ByteArray(0x400) { 0 } .also { rom ->
        fun putLong(at: Int, value: Int) {
            rom[at] = (value ushr 24).toByte()
            rom[at + 1] = (value ushr 16).toByte()
            rom[at + 2] = (value ushr 8).toByte()
            rom[at + 3] = value.toByte()
        }
        putLong(0, 0x00FF0000)
        putLong(4, 0x00000100)
    }

    @Test
    fun ntscSoundChipsUseTheirDividedMasterClockDomains() {
        val machine = MegaDriveMachine().also { it.loadCartridge("clock-test.bin", testRom()) }
        MachineScheduler(machine, VideoStandard.NTSC, 44100)
        assertEquals(VideoStandard.NTSC.masterClock / 7.0, machine.sound.ym2612.inputClockHz, 0.001)
        assertEquals(VideoStandard.NTSC.masterClock / 15.0, machine.sound.psg.inputClockHz, 0.001)
    }

    @Test
    fun palSoundChipsFollowPalMasterClockInsteadOfKeepingNtscRates() {
        val machine = MegaDriveMachine().also { it.loadCartridge("clock-test.bin", testRom()) }
        MachineScheduler(machine, VideoStandard.PAL, 44100)
        assertEquals(VideoStandard.PAL.masterClock / 7.0, machine.sound.ym2612.inputClockHz, 0.001)
        assertEquals(VideoStandard.PAL.masterClock / 15.0, machine.sound.psg.inputClockHz, 0.001)
        assertEquals(VideoStandard.PAL.masterClock / 7.0, machine.sound.ym2612.inputClockHz, 0.001)
        assertEquals(false, machine.sound.ym2612.inputClockHz == 7_670_454.0)
    }
}

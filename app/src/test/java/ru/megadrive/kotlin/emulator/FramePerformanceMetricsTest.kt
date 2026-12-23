package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertTrue
import org.junit.Test

class FramePerformanceMetricsTest {
    @Test
    fun schedulerReportsNonNegativeFrameStageTimingsAndPcm() {
        val rom = ByteArray(0x2000)
        rom[0] = 0x00
        rom[1] = 0xFF.toByte()
        rom[2] = 0x00
        rom[3] = 0x00
        rom[4] = 0x00
        rom[5] = 0x00
        rom[6] = 0x01
        rom[7] = 0x00
        // ROM entry point contains a harmless infinite BRA to itself.
        rom[0x100] = 0x60
        rom[0x101] = 0xFE.toByte()
        val machine = MegaDriveMachine().also { it.loadCartridge("metrics.bin", rom) }
        val result = MachineScheduler(machine).runFrame()
        assertTrue(result.elapsedNanos > 0L)
        assertTrue(result.cpuNanos >= 0L)
        assertTrue(result.audioNanos >= 0L)
        assertTrue(result.videoNanos >= 0L)
        assertTrue(result.pcm.isNotEmpty())
        assertTrue(result.pixels.size == machine.video.width * machine.video.height)
    }
}

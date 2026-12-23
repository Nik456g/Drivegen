package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoCounterTest {
    @Test
    fun horizontalCounterUsesH32ActiveAndRetraceRanges() {
        val vdp = VideoProcessor()
        vdp.registers[0x0C] = 0x00
        vdp.updateHorizontalPosition(0)
        assertEquals(0, vdp.readPort(0x08) and 0xFF)
        vdp.updateHorizontalPosition(1_710)
        assertEquals(0x55, vdp.readPort(0x08) and 0xFF)
        vdp.updateHorizontalPosition(3_419)
        assertEquals(0xFF, vdp.readPort(0x08) and 0xFF)
    }

    @Test
    fun horizontalCounterUsesH40ActiveAndRetraceRanges() {
        val vdp = VideoProcessor()
        vdp.registers[0x0C] = 0x01
        vdp.updateHorizontalPosition(0)
        assertEquals(0, vdp.readPort(0x08) and 0xFF)
        vdp.updateHorizontalPosition(1_710)
        assertEquals(0x69, vdp.readPort(0x08) and 0xFF)
        vdp.updateHorizontalPosition(3_419)
        assertEquals(0xFF, vdp.readPort(0x08) and 0xFF)
    }

    @Test
    fun verticalCounterMatchesCurrentScanline() {
        val vdp = VideoProcessor()
        vdp.advanceScanline(0x70, 262, 224)
        assertEquals(0x70, (vdp.readPort(0x08) ushr 8) and 0xFF)
    }
    @Test
    fun statusRegisterReportsHBlankAtBothSidesOfLineWrapInH32() {
        val vdp = VideoProcessor()
        vdp.registers[0x0C] = 0x00
        vdp.updateHorizontalPosition(0)
        assertEquals(1, (vdp.readPort(0x04) ushr 2) and 1)
        vdp.updateHorizontalPosition(100) // H counter 5: HBlank has cleared
        assertEquals(0, (vdp.readPort(0x04) ushr 2) and 1)
        vdp.updateHorizontalPosition(2_960) // H counter enters 0xE9 retrace range
        assertEquals(1, (vdp.readPort(0x04) ushr 2) and 1)
    }

    @Test
    fun statusRegisterReportsHBlankAtBothSidesOfLineWrapInH40() {
        val vdp = VideoProcessor()
        vdp.registers[0x0C] = 0x01
        vdp.updateHorizontalPosition(0)
        assertEquals(1, (vdp.readPort(0x04) ushr 2) and 1)
        vdp.updateHorizontalPosition(98) // H counter 6: HBlank has cleared
        assertEquals(0, (vdp.readPort(0x04) ushr 2) and 1)
        vdp.updateHorizontalPosition(2_968) // H counter enters 0xE4 retrace range
        assertEquals(1, (vdp.readPort(0x04) ushr 2) and 1)
    }

    @Test
    fun vCounterUsesNtscV28CounterWrap() {
        val vdp = VideoProcessor()
        vdp.registers[1] = 0x00 // V28
        vdp.advanceScanline(235, 262, 224)
        assertEquals(0xE5, (vdp.readPort(0x08) ushr 8) and 0xFF)
    }

    @Test
    fun vCounterUsesPalV28CounterWrapAndPalStatusFlag() {
        val vdp = VideoProcessor()
        vdp.registers[1] = 0x00 // V28
        vdp.advanceScanline(259, 313, 224)
        assertEquals(0xCA, (vdp.readPort(0x08) ushr 8) and 0xFF)
        assertEquals(1, vdp.readPort(0x04) and 1)
    }

    @Test
    fun vCounterUsesPalV30CounterWrap() {
        val vdp = VideoProcessor()
        vdp.registers[1] = 0x08 // V30
        vdp.advanceScanline(267, 313, 240)
        assertEquals(0xD2, (vdp.readPort(0x08) ushr 8) and 0xFF)
    }

}

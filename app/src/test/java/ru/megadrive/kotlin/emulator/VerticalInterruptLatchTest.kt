package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VerticalInterruptLatchTest {
    @Test
    fun verticalInterruptRemainsPendingUntilCpuAcknowledgesIt() {
        val vdp = VideoProcessor()
        vdp.registers[1] = 0x20 // V interrupt enabled
        vdp.advanceScanline(224, 262, 224)

        assertTrue(vdp.consumeVBlankEvent()) // edge consumed by the Z80 pulse logic
        assertTrue(vdp.isVerticalInterruptPending()) // 68000 level request remains latched

        vdp.advanceScanline(225, 262, 224)
        assertTrue(vdp.isVerticalInterruptPending())
        vdp.acknowledgeVerticalInterrupt()
        assertFalse(vdp.isVerticalInterruptPending())
    }

    @Test
    fun pendingVerticalInterruptSurvivesSaveStateRoundTrip() {
        val original = VideoProcessor()
        original.registers[1] = 0x20
        original.advanceScanline(224, 262, 224)
        original.consumeVBlankEvent()
        val state = original.saveState()

        val restored = VideoProcessor()
        restored.loadState(state)
        assertTrue(restored.isVerticalInterruptPending())
        restored.acknowledgeVerticalInterrupt()
        assertFalse(restored.isVerticalInterruptPending())
    }
}

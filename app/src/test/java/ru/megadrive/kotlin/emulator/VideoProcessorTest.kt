package ru.megadrive.kotlin.emulator

import org.junit.Assert.*
import org.junit.Test

class VideoProcessorTest {
    @Test fun frameHasExpectedDimensions() {
        val video = VideoProcessor(320, 224)
        assertEquals(320 * 224, video.renderFrame().size)
    }

    @Test fun vblankEventIsRaisedAndConsumedOnce() {
        val video = VideoProcessor()
        video.advanceScanline(224, 262, 224)
        assertTrue(video.inVBlank)
        assertTrue(video.consumeVBlankEvent())
        assertFalse(video.consumeVBlankEvent())
    }

    @Test fun vdpMemoryAndRegistersSurviveStateRoundTrip() {
        val video = VideoProcessor()
        video.vram[0x1234] = 0x56
        video.cram[7] = 0x0EEE.toShort()
        video.vsram[3] = 0x0123.toShort()
        video.registers[1] = 0x40
        video.advanceScanline(224, 262, 224)
        val saved = video.saveState()
        video.reset()
        video.loadState(saved)
        assertEquals(0x56.toByte(), video.vram[0x1234])
        assertEquals(0x0EEE.toShort(), video.cram[7])
        assertEquals(0x0123.toShort(), video.vsram[3])
        assertEquals(0x40, video.registers[1])
        assertTrue(video.inVBlank)
        assertArrayEquals(saved, video.saveState())
    }

    @Test fun invalidStateDoesNotMutateVdp() {
        val video = VideoProcessor()
        video.vram[10] = 0x31
        val before = video.saveState()
        assertTrue(runCatching { video.loadState(byteArrayOf(1, 2, 3)) }.isFailure)
        assertArrayEquals(before, video.saveState())
    }
}

package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Test

class MemoryBusDmaTest {
    @Test
    fun memoryToVramDmaReadsThrough68000AddressBus() {
        val rom = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val video = VideoProcessor()
        MemoryBus(rom, video)

        // Enable DMA, length=1 word, source address=0.
        video.writePort(0x04, 0x8150) // R1: display and DMA enable
        video.writePort(0x04, 0x9301) // R19: DMA length low = 1 word
        video.writePort(0x04, 0x9400) // R20: DMA length high = 0
        video.writePort(0x04, 0x8F02) // R15: auto increment = 2 bytes
        video.writePort(0x04, 0x9500) // R21: source address bits 0..7
        video.writePort(0x04, 0x9600) // R22: source address bits 8..15
        video.writePort(0x04, 0x9700) // R23: source address bits 16..22

        // VRAM write + DMA bit, destination address zero.
        video.writePort(0x04, 0x4000)
        video.writePort(0x04, 0x0080)

        assertEquals(0x12.toByte(), video.vram[0])
        assertEquals(0x34.toByte(), video.vram[1])
    }
}

package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoSpriteMaskTest {
    @Test
    fun spriteAtXZeroMasksFollowingSpritesOnItsScanlines() {
        val video = VideoProcessor(320, 224)
        video.registers[1] = 0x40 // display enabled
        video.registers[5] = 0x20 // SAT at 0x4000
        video.cram[0] = 0x0000
        video.cram[1] = 0x000E.toShort()

        // Tile 1 is opaque red.
        for (i in 0 until 32) video.vram[32 + i] = 0x11.toByte()

        // Sprite 0: X=0 mask, Y=128 -> first visible line, link to sprite 1.
        putWord(video.vram, 0x4000, 128)
        putWord(video.vram, 0x4002, 1)
        putWord(video.vram, 0x4004, 1)
        putWord(video.vram, 0x4006, 0)

        // Sprite 1: normally visible at screen (0,0), but hidden by sprite 0 mask.
        putWord(video.vram, 0x4008, 128)
        putWord(video.vram, 0x400A, 0)
        putWord(video.vram, 0x400C, 1)
        putWord(video.vram, 0x400E, 128)

        val frame = video.renderFrame()

        assertEquals(0xFF000000.toInt(), frame[0])
    }

    private fun putWord(bytes: ByteArray, address: Int, value: Int) {
        bytes[address] = (value ushr 8).toByte()
        bytes[address + 1] = value.toByte()
    }
}

package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoTileFormatTest {
    @Test
    fun decodesTwoPackedFourBitPixelsPerByte() {
        val video = VideoProcessor()
        video.registers[1] = 0x40 // display enabled
        video.registers[2] = 0x08 // Plane A map at 0x2000
        video.registers[4] = 0x00 // Plane B map at 0x0000
        video.vram[0x2000] = 0x00
        video.vram[0x2001] = 0x01 // pattern 1
        video.vram[0x20] = 0x12 // pixel 0 = 1, pixel 1 = 2
        video.vram[0x21] = 0x30
        video.cram[1] = 0x000E.toShort() // red
        video.cram[2] = 0x00E0.toShort() // green
        val frame = video.renderFrame()
        // Reset register 12 selects H32: 256 active pixels centered in 320.
        assertEquals(0xFFFF0000.toInt(), frame[32])
        assertEquals(0xFF00FF00.toInt(), frame[33])
        assertEquals(0xFF000000.toInt(), frame[0])
    }

    @Test
    fun h40UsesFull320PixelActiveWidth() {
        val video = VideoProcessor()
        video.registers[1] = 0x40
        video.registers[0x0C] = 0x81
        video.registers[2] = 0x08
        for (tileX in 0 until 40) {
            video.vram[0x2000 + tileX * 2] = 0x00
            video.vram[0x2001 + tileX * 2] = 0x01
        }
        for (i in 0..3) video.vram[0x20 + i] = 0x11
        video.cram[1] = 0x000E.toShort()

        val frame = video.renderFrame()
        assertEquals(0xFFFF0000.toInt(), frame[0])
        assertEquals(0xFFFF0000.toInt(), frame[319])
    }

    @Test
    fun secondControlWordCarriesHighVramAddressBits() {
        val video = VideoProcessor()
        // VRAM write to $C000 is encoded as control words $4000, $0003.
        video.writePort(0x04, 0x4000)
        video.writePort(0x04, 0x0003)
        video.writePort(0x00, 0x1234)
        assertEquals(0x12.toByte(), video.vram[0xC000])
        assertEquals(0x34.toByte(), video.vram[0xC001])
    }
    @Test
    fun h40WindowUsesSixtyFourEntriesPerTilemapRow() {
        val video = VideoProcessor()
        video.registers[1] = 0x40 // display enabled
        video.registers[0x0C] = 0x81 // H40
        video.registers[3] = 0x02 // Window table at 0x0800
        video.registers[0x12] = 0x80 // Window extends from the top edge
        // Row 1, column 0 is at 0x0800 + 64 * 2, not + 40 * 2.
        video.vram[0x0880] = 0x00
        video.vram[0x0881] = 0x01 // pattern 1
        for (i in 0 until 32) video.vram[0x20 + i] = 0x11
        video.cram[1] = 0x000E.toShort()

        val frame = video.renderFrame()
        assertEquals(0xFFFF0000.toInt(), frame[8 * 320])
    }

    @Test
    fun lowPriorityWindowPixelsCoverLowPrioritySprites() {
        val video = VideoProcessor()
        video.registers[1] = 0x40 // display enabled
        video.registers[0x0C] = 0x81 // H40
        video.registers[3] = 0x02 // Window table at 0x0800
        video.registers[5] = 0x40 // Sprite table at 0x8000
        video.registers[0x12] = 0x80 // Window from the top edge

        // Window pixel: tile 1, palette 0, low priority, colour 1 (red).
        video.vram[0x0800] = 0x00
        video.vram[0x0801] = 0x01
        for (i in 0 until 32) video.vram[0x20 + i] = 0x11

        // One low-priority sprite at (0, 0), tile 2, colour 2 (green).
        video.vram[0x8000] = 0x00; video.vram[0x8001] = 0x80.toByte() // Y = 128 -> screen Y 0
        video.vram[0x8002] = 0x00; video.vram[0x8003] = 0x00 // 1x1, end of list
        video.vram[0x8004] = 0x00; video.vram[0x8005] = 0x02 // low priority, tile 2
        video.vram[0x8006] = 0x00; video.vram[0x8007] = 0x80.toByte() // X = 128 -> screen X 0
        for (i in 0 until 32) video.vram[0x40 + i] = 0x22
        video.cram[1] = 0x000E.toShort() // red
        video.cram[2] = 0x00E0.toShort() // green

        val frame = video.renderFrame()
        assertEquals(0xFFFF0000.toInt(), frame[0])
    }

}

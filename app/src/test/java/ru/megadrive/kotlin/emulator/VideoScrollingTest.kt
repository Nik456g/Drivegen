package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoScrollingTest {
    @Test
    fun positiveHorizontalScrollMovesPlaneRight() {
        val video = preparedVideo()
        setHorizontalScroll(video, 8)

        val frame = video.renderFrame()

        // При сдвиге плоскости вправо на 8 пикселей левый край экрана
        // показывает последние 8 пикселей зацикленной карты (тайл 31).
        assertEquals(BLUE, frame[32])
    }

    @Test
    fun negativeHorizontalScrollMovesPlaneLeft() {
        val video = preparedVideo()
        setHorizontalScroll(video, -8)

        val frame = video.renderFrame()

        // Отрицательное значение сдвигает плоскость влево: x=0
        // показывает исходную координату x=8 (тайл 1).
        assertEquals(GREEN, frame[32])
    }

    @Test
    fun positiveVerticalScrollMovesPlaneUp() {
        val video = preparedVideo()
        video.vsram[0] = 8

        val frame = video.renderFrame()

        // При положительной вертикальной прокрутке плоскость поднимается,
        // поэтому верхняя строка экрана берётся из второй строки тайлов.
        assertEquals(GREEN, frame[32])
    }

    @Test
    fun columnVerticalScrollUsesInterleavedPlaneEntriesEvery16Pixels() {
        val video = preparedVideo()
        video.registers[0x0B] = 0x04 // V-scroll by 16-pixel columns
        video.vsram[0] = 0           // A, column 0
        video.vsram[1] = 0           // B, column 0
        video.vsram[2] = 8           // A, column 1
        video.vsram[3] = 0           // B, column 1

        val frame = video.renderFrame()

        assertEquals(RED, frame[32])
        assertEquals(GREEN, frame[48])
    }

    private fun preparedVideo(): VideoProcessor {
        val video = VideoProcessor(320, 224)
        video.registers[1] = 0x40 // Display enabled
        video.registers[2] = 0x30 // Plane A map at VRAM 0xC000
        video.registers[4] = 0x07 // Plane B map at VRAM 0xE000
        video.registers[0x0D] = 0x3F // H-scroll table at VRAM 0xFC00
        video.registers[0x10] = 0x00 // Plane size 32x32 cells
        video.registers[7] = 0x00 // Backdrop palette 0, color 0

        video.cram[0] = 0x0000
        video.cram[1] = 0x000E.toShort() // Red
        video.cram[2] = 0x00E0.toShort() // Green
        video.cram[3] = 0x0E00.toShort() // Blue

        // Tile 1 is red, tile 2 is green, tile 3 is blue.
        fillTile(video, 1, 1)
        fillTile(video, 2, 2)
        fillTile(video, 3, 3)

        // The first row contains tile 1 except the second cell (tile 2)
        // and the last cell (tile 3). The next map row is entirely tile 2.
        for (tileY in 0 until 32) {
            for (tileX in 0 until 32) {
                val tile = when {
                    tileY == 1 -> 2
                    tileX == 1 -> 2
                    tileX == 31 -> 3
                    else -> 1
                }
                val entry = 0xC000 + (tileY * 32 + tileX) * 2
                video.vram[entry] = (tile ushr 8).toByte()
                video.vram[entry + 1] = tile.toByte()
            }
        }
        return video
    }

    private fun setHorizontalScroll(video: VideoProcessor, value: Int) {
        val raw = value and 0x03FF
        video.vram[0xFC00] = (raw ushr 8).toByte()
        video.vram[0xFC01] = raw.toByte()
    }

    private fun fillTile(video: VideoProcessor, tileIndex: Int, color: Int) {
        val packed = ((color shl 4) or color).toByte()
        val start = tileIndex * 32
        for (i in 0 until 32) video.vram[start + i] = packed
    }

    private companion object {
        const val RED = -65536       // 0xFFFF0000
        const val GREEN = -16711936  // 0xFF00FF00
        const val BLUE = -16776961   // 0xFF0000FF
    }
}

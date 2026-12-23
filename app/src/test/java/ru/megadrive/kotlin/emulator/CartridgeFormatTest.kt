package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class CartridgeFormatTest {
    @Test
    fun smdBlocksAreDeinterleaved() {
        val raw = makeRom()
        val smd = ByteArray(0x200 + raw.size)
        smd[0] = 1
        smd[1] = 3
        smd[8] = 0xAA.toByte()
        smd[9] = 0xBB.toByte()
        for (i in 0 until 0x2000) {
            smd[0x200 + i] = raw[i * 2 + 1]
            smd[0x200 + 0x2000 + i] = raw[i * 2]
        }

        val cartridge = Cartridge.parse("Sonic3.smd", smd)
        assertArrayEquals(raw, cartridge.rom)
    }

    @Test
    fun headerlessWholeFileInterleaveIsDetected() {
        val raw = makeRom()
        val half = raw.size / 2
        val encoded = ByteArray(raw.size)
        for (i in 0 until half) {
            encoded[i] = raw[i * 2 + 1]
            encoded[half + i] = raw[i * 2]
        }

        assertArrayEquals(raw, Cartridge.parse("Sonic3.md", encoded).rom)
    }

    @Test
    fun wordSwappedRomIsConvertedToBigEndian() {
        val raw = makeRom()
        val encoded = ByteArray(raw.size) { index -> raw[index xor 1] }

        assertArrayEquals(raw, Cartridge.parse("Sonic3.bin", encoded).rom)
    }

    @Test
    fun standardCopierHeaderIsRemoved() {
        val raw = makeRom()
        val encoded = ByteArray(raw.size + 0x200)
        raw.copyInto(encoded, 0x200)

        assertArrayEquals(raw, Cartridge.parse("Sonic3.bin", encoded).rom)
    }

    @Test
    fun wordSwappedCopierHeaderIsRemovedBeforeByteOrderCorrection() {
        val raw = makeRom()
        val copier = ByteArray(raw.size + 0x200)
        raw.copyInto(copier, 0x200)
        val encoded = ByteArray(copier.size) { index -> copier[index xor 1] }

        assertArrayEquals(raw, Cartridge.parse("Sonic3.bin", encoded).rom)
    }

    private fun makeRom(): ByteArray {
        val rom = ByteArray(0x4000) { index -> (index * 17 + 3).toByte() }
        put32(rom, 0, 0x00FF0000)
        put32(rom, 4, 0x00000200)
        "SEGA MEGA DRIVE".toByteArray().copyInto(rom, 0x100)
        return rom
    }

    private fun put32(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value ushr 24).toByte()
        bytes[offset + 1] = (value ushr 16).toByte()
        bytes[offset + 2] = (value ushr 8).toByte()
        bytes[offset + 3] = value.toByte()
    }
}

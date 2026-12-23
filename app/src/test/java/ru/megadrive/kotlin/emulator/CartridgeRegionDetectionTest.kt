package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CartridgeRegionDetectionTest {
    @Test
    fun europeanRegionSelectsPal() {
        val cartridge = Cartridge.parse("Dune Europe.md", makeRom(region = "E", title = "DUNE II THE BATTLE"))
        assertEquals("E", cartridge.regionCode)
        assertEquals(VideoStandard.PAL, cartridge.preferredVideoStandard)
        assertTrue(cartridge.isDuneTheBattleForArrakis)
    }

    @Test
    fun usaRegionSelectsNtsc() {
        val cartridge = Cartridge.parse("Dune USA.md", makeRom(region = "U", title = "DUNE THE BATTLE"))
        assertEquals(VideoStandard.NTSC, cartridge.preferredVideoStandard)
        assertTrue(cartridge.isDuneTheBattleForArrakis)
    }

    @Test
    fun europePrefixSelectsPalEvenWhenTextContainsUsaLetter() {
        val cartridge = Cartridge.parse("Dune Europe.md", makeRom(region = "EUR", title = "DUNE II"))
        assertEquals(VideoStandard.PAL, cartridge.preferredVideoStandard)
    }

    @Test
    fun multiRegionJuePrefersNtscBecauseJapanOrUsaAreListed() {
        val cartridge = Cartridge.parse("Sonic.gen", makeRom(region = "JUE", title = "SONIC"))
        assertEquals(VideoStandard.NTSC, cartridge.preferredVideoStandard)
        assertFalse(cartridge.isDuneTheBattleForArrakis)
    }

    @Test
    fun unknownRegionFallsBackToNtsc() {
        val cartridge = Cartridge.parse("Unknown.bin", makeRom(region = "X", title = "TEST"))
        assertEquals(VideoStandard.NTSC, cartridge.preferredVideoStandard)
    }

    private fun makeRom(region: String, title: String): ByteArray = ByteArray(0x400) { 0 }.also { rom ->
        putLong(rom, 0, 0x00FF0000)
        putLong(rom, 4, 0x00000100)
        "SEGA MEGA DRIVE".toByteArray().copyInto(rom, 0x100)
        title.toByteArray().copyInto(rom, 0x150)
        region.toByteArray().copyInto(rom, 0x1F0)
    }

    private fun putLong(bytes: ByteArray, at: Int, value: Int) {
        bytes[at] = (value ushr 24).toByte()
        bytes[at + 1] = (value ushr 16).toByte()
        bytes[at + 2] = (value ushr 8).toByte()
        bytes[at + 3] = value.toByte()
    }
}

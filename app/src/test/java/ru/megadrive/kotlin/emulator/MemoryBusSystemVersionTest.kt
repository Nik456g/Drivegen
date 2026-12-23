package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Test

class MemoryBusSystemVersionTest {
    @Test fun usaRomExposesOverseasNtscVersionRegister() {
        val bus = MemoryBus(makeRom("U"))
        assertEquals(0xA0, bus.readByte(0xA10001))
    }

    @Test fun europeanRomExposesPalVersionRegister() {
        val bus = MemoryBus(makeRom("E"))
        assertEquals(0xE0, bus.readByte(0xA10001))
    }

    @Test fun japaneseRomExposesDomesticNtscVersionRegister() {
        val bus = MemoryBus(makeRom("J"))
        assertEquals(0x20, bus.readByte(0xA10001))
    }

    @Test fun systemVersionRegisterIsReadOnly() {
        val bus = MemoryBus(makeRom("U"))
        bus.writeByte(0xA10001, 0x00)
        assertEquals(0xA0, bus.readByte(0xA10001))
    }

    private fun makeRom(region: String): ByteArray = ByteArray(0x400).also {
        region.toByteArray().copyInto(it, 0x1F0)
    }
}

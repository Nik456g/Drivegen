package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryBusControlTest {
    @Test
    fun busRequestStopsZ80AndMakesBusAvailableTo68000() {
        val bus = MemoryBus(ByteArray(0x1000))

        // BUSREQ=1 is requested by writing $0100; the status bit reads zero
        // once the 68000 owns the Z80 bus.
        bus.write16(0xA11100, 0x0100)
        assertEquals(0, bus.read8(0xA11100))
        assertFalse(bus.canRunZ80())

        // BUSREQ=0 returns the bus to the Z80; status bit becomes one.
        bus.write16(0xA11100, 0x0000)
        assertEquals(1, bus.read8(0xA11100))
        assertTrue(bus.canRunZ80())
    }

    @Test
    fun resetRegisterUsesOneToReleaseAndZeroToAssert() {
        val bus = MemoryBus(ByteArray(0x1000))
        bus.write16(0xA11200, 0x0000)
        assertFalse(bus.canRunZ80())
        bus.write16(0xA11200, 0x0100)
        assertTrue(bus.canRunZ80())
    }
}

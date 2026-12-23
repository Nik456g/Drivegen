package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertTrue
import org.junit.Test

/** Ensures the Sonic 3 sound-command trace observes, but never changes, shared Z80 RAM. */
class Sonic3SoundMailboxTraceTest {
    @Test
    fun observesMainCpuSoundCommandsAndZ80QueueTraffic() {
        val mainBus = MemoryBus(ByteArray(0x40000))
        val sound = MegaDriveSoundSystem()
        val z80Bus = Z80MemoryBus(mainBus, VideoProcessor(), sound)

        // 68000 takes the Z80 bus before writing the documented SMPS mailbox.
        mainBus.write16(0xA11100, 0x0100)
        mainBus.writeByte(0xA01C0A, 0x12) // music request
        mainBus.writeByte(0xA01C0B, 0x33) // Ring SFX ID in the Sonic 3 driver map
        mainBus.writeByte(0xA01C0C, 0x00)
        mainBus.write16(0xA11100, 0x0000)

        // The Z80 sees the very same shared bytes and rotates its queue.
        check(z80Bus.readByte(0x1C0A) == 0x12)
        check(z80Bus.readByte(0x1C0B) == 0x33)
        z80Bus.writeByte(0x1C05, 0x33)
        z80Bus.readByte(0x1C05)
        repeat(9) { z80Bus.writeByte(0x6000, 1) }
        z80Bus.readByte(0x8000)

        // SFX tracks begin at zTracksEnd = 1C40 + 9 * 30h = 1DF0h.
        // This deliberately uses the documented first SFX track so the diagnostic
        // snapshot cannot silently read the overlapping 1-Up save area instead.
        mainBus.writeZ80Ram(0x1DF0, 0x80)
        mainBus.writeZ80Ram(0x1DF1, 0x04)
        mainBus.writeZ80Ram(0x1DF3, 0x34)
        mainBus.writeZ80Ram(0x1DF4, 0x12)

        val mainReport = mainBus.diagnostics()
        val z80Report = z80Bus.diagnostics()
        assertTrue(mainReport.contains("music[\$1C0A]=0x12 writes=1"))
        assertTrue(mainReport.contains("SFX0[\$1C0B]=0x33 writes=1"))
        assertTrue(mainReport.contains("1C0B=33"))
        assertTrue(z80Report.contains("1C0A R=1(last=12)"))
        assertTrue(z80Report.contains("1C0B R=1(last=33)"))
        assertTrue(z80Report.contains("1C05 R=1(last=33) W=1(last=33)"))
        assertTrue(z80Report.contains("SFX0=33:1"))
        assertTrue(z80Report.contains("Q0=33:1"))
        assertTrue(z80Report.contains("R1C0B=33"))
        assertTrue(z80Report.contains("W1C05=33"))
        assertTrue(z80Report.contains("SMPS SFX tracks:"))
        assertTrue(z80Report.contains("S0 ctl=80 voice=04 ptr=1234"))
        assertTrue(z80Report.contains("Z80 bank ROM: image=262144 bytes"))
        assertTrue(z80Report.contains("last=\$8000 bank=\$1FF→\$FF8000"))
    }

    @Test
    fun countsMailboxWritesRejectedWithoutZ80BusOwnership() {
        val mainBus = MemoryBus(ByteArray(0x40000))
        mainBus.writeByte(0xA01C0B, 0x33)
        assertTrue(mainBus.diagnostics().contains("denied mailbox writes=1"))
    }
}

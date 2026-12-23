package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertTrue
import org.junit.Test

/** Проверяет, что VDP V-INT будит Z80-драйвер и тот начинает формировать звук. */
class Z80VBlankAudioTest {
    @Test
    fun verticalInterruptWakesZ80AndProducesPcm() {
        val rom = ByteArray(0x400)
        putLong(rom, 0x0000, 0x00FF0000)
        putLong(rom, 0x0004, 0x00000200)
        // 68000: BRA.S -2 — безопасный цикл ожидания.
        rom[0x200] = 0x60
        rom[0x201] = 0xFE.toByte()

        val machine = MegaDriveMachine()
        machine.loadCartridge("z80-vblank-audio-test.bin", rom)
        // Intentionally leave 68000 V-INT disabled. The Z80 has a separate
        // VBlank interrupt input and must still update the sound driver.
        // Z80: IM 1; EI; HALT; JP HALT.
        val mainProgram = intArrayOf(0xED, 0x56, 0xFB, 0x76, 0xC3, 0x03, 0x00)
        mainProgram.forEachIndexed { index, value -> machine.z80Bus.writeByte(index, value) }

        // IRQ handler: program PSG tone 0, set its volume to maximum, EI, RET.
        val handler = intArrayOf(
            0x3E, 0x84,             // LD A,84h: tone 0, low period nibble
            0x32, 0x11, 0x7F,       // LD (7F11h),A
            0x3E, 0x02,             // LD A,02h: high period bits
            0x32, 0x11, 0x7F,       // LD (7F11h),A
            0x3E, 0x90,             // LD A,90h: channel 0, maximum volume
            0x32, 0x11, 0x7F,       // LD (7F11h),A
            0xFB,                   // EI
            0xC9                    // RET
        )
        handler.forEachIndexed { index, value -> machine.z80Bus.writeByte(0x0038 + index, value) }

        val scheduler = MachineScheduler(machine, VideoStandard.NTSC, 44_100)
        scheduler.runFrame() // VBlank occurs and the Z80 interrupt handler programs PSG.
        val audibleFrame = scheduler.runFrame()

        assertTrue(
            "Z80 должен получать VBlank IRQ независимо от бита 68000 V-INT и формировать PCM",
            audibleFrame.pcm.any { it.toInt() != 0 }
        )
    }

    private fun putLong(data: ByteArray, address: Int, value: Int) {
        data[address] = (value ushr 24).toByte()
        data[address + 1] = (value ushr 16).toByte()
        data[address + 2] = (value ushr 8).toByte()
        data[address + 3] = value.toByte()
    }
}

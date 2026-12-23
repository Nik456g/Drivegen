package ru.megadrive.kotlin.emulator

import org.junit.Assert.fail
import org.junit.Test

/** Guards against a sound-driver opcode unexpectedly hard-stopping the Z80. */
class Z80OpcodeCoverageTest {
    @Test
    fun allPrimaryAndPrefixOpcodeSlotsHaveDefinedExecutionBehavior() {
        val mainRom = ByteArray(0x10000)
        val video = VideoProcessor()
        val sound = MegaDriveSoundSystem()
        val mainBus = MemoryBus(mainRom, video, ControllerPorts(), sound)
        val z80Bus = Z80MemoryBus(mainBus, video, sound)
        val cpu = Z80Cpu(z80Bus)

        fun run(bytes: IntArray, label: String) {
            z80Bus.reset()
            for (index in 0 until 8) z80Bus.writeByte(index, 0)
            bytes.forEachIndexed { index, value -> z80Bus.writeByte(index, value) }
            cpu.reset()
            try {
                cpu.step()
            } catch (error: UnsupportedZ80InstructionException) {
                fail("$label unexpectedly halted the sound CPU: ${error.message}")
            }
        }

        for (opcode in 0..0xFF) {
            run(intArrayOf(opcode, 0, 0, 0), "base opcode %02X".format(opcode))
            run(intArrayOf(0xCB, opcode, 0, 0), "CB opcode %02X".format(opcode))
            run(intArrayOf(0xED, opcode, 0, 0), "ED opcode %02X".format(opcode))
            run(intArrayOf(0xDD, opcode, 0, 0), "DD opcode %02X".format(opcode))
            run(intArrayOf(0xFD, opcode, 0, 0), "FD opcode %02X".format(opcode))
            run(intArrayOf(0xDD, 0xCB, 0, opcode), "DDCB opcode %02X".format(opcode))
            run(intArrayOf(0xFD, 0xCB, 0, opcode), "FDCB opcode %02X".format(opcode))
        }
    }
}

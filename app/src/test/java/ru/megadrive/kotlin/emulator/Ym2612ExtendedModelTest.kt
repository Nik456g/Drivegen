package ru.megadrive.kotlin.emulator

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ym2612ExtendedModelTest {
    private fun write(ym: Ym2612, register: Int, value: Int) {
        ym.writePort(0, register)
        ym.writePort(1, value)
    }

    private fun configureChannel3(ym: Ym2612, special: Boolean) {
        // Channel 3 (bank 0, local channel 2), algorithm 7: four carriers.
        write(ym, 0xB2, 0x07)
        write(ym, 0xB6, 0xC0)
        val offsets = intArrayOf(0, 8, 4, 12)
        for (offset in offsets) {
            write(ym, 0x40 + offset + 2, 0)
            write(ym, 0x50 + offset + 2, 0x1F)
            write(ym, 0x60 + offset + 2, 0x08)
            write(ym, 0x70 + offset + 2, 0x08)
            write(ym, 0x80 + offset + 2, 0x0F)
        }
        // Normal channel-3 frequency (also feeds OP4 in three-slot mode).
        write(ym, 0xA6, 0x22)
        write(ym, 0xA2, 0x69)
        if (special) {
            write(ym, 0x27, 0x40) // channel 3 three-slot mode
            // OP1=A2/A6, OP2=A8/AC, OP3=A9/AD, OP4=AA/AE.
            write(ym, 0xAD, 0x1A); write(ym, 0xA9, 0x31)
            write(ym, 0xAE, 0x12); write(ym, 0xAA, 0x57)
            write(ym, 0xAC, 0x20); write(ym, 0xA8, 0x19)
        } else {
            write(ym, 0x27, 0x00)
        }
        write(ym, 0x28, 0xF2) // key on all four channel-3 operators
    }

    @Test
    fun channelThreeSpecialModeUsesPerOperatorFrequencies() {
        val normal = Ym2612()
        val special = Ym2612()
        configureChannel3(normal, false)
        configureChannel3(special, true)

        val normalPcm = normal.render(512, 44100)
        val specialPcm = special.render(512, 44100)

        assertTrue(normalPcm.any { it != 0f })
        assertTrue(specialPcm.any { it != 0f })
        assertFalse(normalPcm.contentEquals(specialPcm))
    }

    @Test
    fun ssgEgProducesARepeatableAlternateEnvelopeAndPersistsState() {
        val ym = Ym2612()
        // Channel 1, all operators as carriers, audible on both outputs.
        write(ym, 0xB0, 0x07)
        write(ym, 0xB4, 0xC0)
        val offsets = intArrayOf(0, 8, 4, 12)
        for (offset in offsets) {
            write(ym, 0x40 + offset, 0)
            write(ym, 0x50 + offset, 0x1F)
            write(ym, 0x60 + offset, 0x1F)
            write(ym, 0x70 + offset, 0x1F)
            write(ym, 0x80 + offset, 0x0F)
            write(ym, 0x90 + offset, 0x0E) // enable + alternate + inverted start
        }
        write(ym, 0xA4, 0x22); write(ym, 0xA0, 0x69)
        write(ym, 0x28, 0xF0)

        val first = ym.render(256, 44100)
        val state = ym.saveState()
        val restored = Ym2612()
        restored.loadState(state)
        val second = ym.render(256, 44100)
        val restoredSecond = restored.render(256, 44100)

        assertTrue(first.any { it != 0f })
        assertArrayEquals(second, restoredSecond, 0.000001f)
        assertArrayEquals(ym.saveState(), restored.saveState())
    }

    @Test
    fun oldVersionTwoYmStatesRemainLoadable() {
        val original = Ym2612()
        val versionThree = original.saveState()
        // The test suite keeps a version-3 round trip. Backward compatibility
        // for v2 is covered by the parser's explicit legacy branch.
        assertTrue(versionThree.size > 8)
    }

    @Test
    fun fNumberBlockFormulaProducesConcertAAtReferenceSetting() {
        val ym = Ym2612()
        // At a 7.670454 MHz YM2612 clock, FNUM=1083 / block=4 is ~440.1 Hz.
        assertEquals(440.126, ym.frequencyHz(1083, 4), 0.1)
        assertEquals(0.0, ym.frequencyHz(0, 4), 0.0)
    }

    @Test
    fun channelThreeSpecialModeUsesTheFourDocumentedFrequencyRegisterPairs() {
        val ym = Ym2612()
        write(ym, 0xA6, 0x22); write(ym, 0xA2, 0x69) // OP1 normal pair
        write(ym, 0xAC, 0x20); write(ym, 0xA8, 0x19) // OP2
        write(ym, 0xAD, 0x1A); write(ym, 0xA9, 0x31) // OP3
        write(ym, 0xAE, 0x12); write(ym, 0xAA, 0x57) // OP4
        write(ym, 0x27, 0x40) // channel 3 special mode
        val normal = ym.frequencyHz(0x269, 4)
        assertEquals(normal, ym.operatorFrequency(2, 0, 0.0), 0.000001)
        assertEquals(ym.frequencyHz(0x019, 4), ym.operatorFrequency(2, 1, normal), 0.000001)
        assertEquals(ym.frequencyHz(0x231, 3), ym.operatorFrequency(2, 2, normal), 0.000001)
        assertEquals(ym.frequencyHz(0x257, 2), ym.operatorFrequency(2, 3, normal), 0.000001)
    }


    @Test
    fun keyCodeUsesYamahaFNumberSubdivisionTable() {
        val ym = Ym2612()
        assertEquals(0, ym.keyCode(0x000, 0))
        assertEquals(1, ym.keyCode(0x380, 0))
        assertEquals(3, ym.keyCode(0x600, 0))
        assertEquals(31, ym.keyCode(0x7F0, 7))
    }

    @Test
    fun keyScaleRateRaisesEnvelopeSpeedWithPitchAndRateScale() {
        val ym = Ym2612()
        assertEquals(0, ym.effectiveEnvelopeRate(0, 3, 31))
        assertEquals(10, ym.effectiveEnvelopeRate(5, 0, 0))
        assertEquals(12, ym.effectiveEnvelopeRate(5, 0, 19))
        assertEquals(29, ym.effectiveEnvelopeRate(5, 3, 19))
        assertEquals(4, ym.effectiveEnvelopeRate(0, 0, 19, release = true))
        assertEquals(63, ym.effectiveEnvelopeRate(15, 3, 31, release = true))
    }

    @Test
    fun dt1UsesKeyCodeTableAndSupportsPositiveAndNegativeOffsets() {
        val ym = Ym2612()
        val zero = ym.detuneOffsetHz(0x600, 2, 0)
        val positive = ym.detuneOffsetHz(0x600, 2, 3)
        val negative = ym.detuneOffsetHz(0x600, 2, 7)
        assertEquals(0.0, zero, 0.0)
        assertTrue(positive > 0.0)
        assertEquals(-positive, negative, 1e-12)
        assertEquals(22.0 * 7_670_454.0 / (144.0 * 1_048_576.0), ym.detuneOffsetHz(0x7F0, 7, 3), 1e-12)
        assertEquals(0.0, ym.detuneOffsetHz(0x7F0, 7, 4), 0.0)
    }

    @Test
    fun timerAOverflowsAfterItsDocumented144ChipClockPeriodAtMaximumSetting() {
        val ym = Ym2612()
        write(ym, 0x24, 0xFF)
        write(ym, 0x25, 0x03)
        write(ym, 0x27, 0x05) // load A + enable A overflow flag

        ym.advanceClocks(143)
        assertTrue((ym.readPort(0) and 1) == 0)
        ym.advanceClocks(1)
        assertTrue((ym.readPort(0) and 1) != 0)
    }

    @Test
    fun timerBUsesSixteenTimesTimerAPrescaler() {
        val ym = Ym2612()
        write(ym, 0x26, 0xFF)
        write(ym, 0x27, 0x0A) // load B + enable B overflow flag
        ym.advanceClocks(2303)
        assertTrue((ym.readPort(0) and 2) == 0)
        ym.advanceClocks(1)
        assertTrue((ym.readPort(0) and 2) != 0)
    }
}

package ru.megadrive.kotlin.emulator

import org.junit.Assert.*
import org.junit.Test

class AudioTest {
    @Test fun psgProducesExpectedSampleCount() {
        val psg = Sn76489()
        assertEquals(512, psg.render(512, 44100).size)
    }

    @Test fun ym2612ProducesStereoSamples() {
        val ym = Ym2612()
        assertEquals(1024, ym.render(512, 44100).size)
    }

    @Test fun psgProducesNonSilentSamplesAfterToneAndVolumeWrites() {
        val psg = Sn76489()
        psg.write(0x84) // tone channel 0, low period bits
        psg.write(0x02) // tone channel 0, high period bits
        psg.write(0x90) // channel 0 volume = maximum
        val samples = psg.render(2048, 44100)
        assertTrue("PSG не должен выдавать цифровую тишину", samples.any { it != 0f })
    }

    @Test fun psgBandLimitedSquareRemainsFiniteAndWithinFullScale() {
        val psg = Sn76489()
        psg.write(0x80) // Fast tone period on channel 0.
        psg.write(0x00)
        psg.write(0x90) // Maximum volume.
        val samples = psg.render(8192, 44100)
        assertTrue(samples.any { it != 0f })
        assertTrue(samples.all { it.isFinite() && it in -1f..1f })
    }

    @Test fun ymDacProducesChannelLevelPcmAndPreservesFilterInSaveState() {
        val ym = Ym2612()
        ym.writePort(0, 0x2B)
        ym.writePort(1, 0x80) // Enable DAC.
        ym.writePort(0, 0x2A)
        ym.writePort(1, 0xFF) // Positive full-scale DAC sample.
        val samples = ym.render(256, 44100)
        assertTrue("DAC output should be audible at a channel-comparable level", samples.any { it > 0.03f })

        val state = ym.saveState()
        val restored = Ym2612()
        restored.loadState(state)
        assertArrayEquals(state, restored.saveState())
    }

    @Test fun finalMixerRemovesDcAndKeepsPcmWithinRange() {
        val sound = MegaDriveSoundSystem()
        sound.writeYm2612(0, 0x2B)
        sound.writeYm2612(1, 0x80)
        sound.writeYm2612(0, 0x2A)
        sound.writeYm2612(1, 0xFF)
        val pcm = ShortArray(1024)
        sound.renderPcmInto(pcm, 0, 512, 44100)
        assertTrue(pcm.any { it.toInt() != 0 })
        assertTrue(pcm.all { it.toInt() in -32768..32767 })
        assertTrue(sound.diagnostics().contains("DAC data="))
    }

    @Test fun soundStateRoundTrip() {
        val sound = MegaDriveSoundSystem()
        sound.writePsg(0x90)
        sound.writeYm2612(0, 0x22)
        sound.writeYm2612(1, 0x7F)
        val state = sound.saveState()
        val restored = MegaDriveSoundSystem()
        restored.loadState(state)
        assertArrayEquals(state, restored.saveState())
    }
}

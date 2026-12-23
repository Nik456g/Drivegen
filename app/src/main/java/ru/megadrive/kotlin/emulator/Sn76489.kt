package ru.megadrive.kotlin.emulator

import kotlin.math.pow

/**
 * Программная модель SN76489 PSG.
 *
 * Реализованы:
 * - три прямоугольных генератора;
 * - отдельные регистры громкости;
 * - генератор шума;
 * - периодический и белый шум;
 * - вариант LFSR, используемый Sega Mega Drive: 16 бит, taps 0 и 3;
 * - генерация PCM.
 *
 * Счётчики и смешивание пока моделируются приближённо; точная
 * синхронизация с master clock консоли ещё не реализована.
 */
class Sn76489(
    private var clockRate: Double = 3_579_545.0
) {

    private val tone = IntArray(3) {
        0x400
    }

    private val volume = IntArray(4) {
        15
    }

    private var noiseControl = 0

    private var selectedRegister = 0

    private val phase = DoubleArray(3)

    private var noisePhase = 0.0

    // Genesis/SMS3-style PSG: 16-bit LFSR, seed and feedback bit 15.
    private var noiseLfsr = 0x8000

    private var noiseOutput = noiseLfsr and 1

    init {
        require(clockRate.isFinite() && clockRate > 0.0) {
            "Частота PSG должна быть положительной"
        }
    }

    fun setClockRate(rateHz: Double) {
        require(rateHz.isFinite() && rateHz > 0.0) { "Частота PSG должна быть положительной" }
        clockRate = rateHz
    }

    internal val inputClockHz: Double get() = clockRate

    private val attenuation = DoubleArray(16) {
        if (it == 15) {
            0.0
        } else {
            10.0.pow(-it * 2.0 / 20.0)
        }
    }

    fun reset() {

        tone.fill(0x400)
        volume.fill(15)

        noiseControl = 0

        selectedRegister = 0

        phase.fill(0.0)

        noisePhase = 0.0

        noiseLfsr = 0x8000

        noiseOutput = noiseLfsr and 1
    }

    /**
     * Запись байта в PSG.
     *
     * Формат latch:
     * 1 c c t d d d d
     *
     * c c — номер канала.
     * t   — тип регистра.
     */
    fun write(value: Int) {

        val data = value and 0xFF

        if ((data and 0x80) != 0) {

            val channel =
                (data ushr 5) and 3

            val isVolume =
                (data and 0x10) != 0

            selectedRegister =
                channel * 2 +
                if (isVolume) 1 else 0

            updateRegister(
                selectedRegister,
                data and 0x0F,
                true
            )

        } else {

            val part = data and 0x3F

            updateRegister(
                selectedRegister,
                part,
                false
            )
        }
    }

    private fun updateRegister(
        register: Int,
        value: Int,
        latch: Boolean
    ) {

        when (register) {

            0, 2, 4 -> {

                val channel = register / 2

                tone[channel] = if (latch) {

                    (tone[channel] and 0x3F0) or
                    (value and 0x0F)

                } else {

                    (tone[channel] and 0x00F) or
                    ((value and 0x3F) shl 4)
                }

                tone[channel] =
                    tone[channel] and 0x3FF
            }

            1, 3, 5 -> {

                val channel = register / 2

                volume[channel] =
                    value and 0x0F
            }

            6 -> {

                noiseControl =
                    value and 0x07

                // Сброс генератора шума при новой настройке.
                noiseLfsr = 0x8000
                noiseOutput = noiseLfsr and 1
                noisePhase = 0.0
            }

            7 -> {

                volume[3] =
                    value and 0x0F
            }
        }
    }

    private fun polyBlep(phase: Double, step: Double): Double {
        if (step <= 0.0) return 0.0
        return when {
            phase < step -> {
                val t = phase / step
                t + t - t * t - 1.0
            }
            phase > 1.0 - step -> {
                val t = (phase - 1.0) / step
                t * t + t + t + 1.0
            }
            else -> 0.0
        }
    }

    /**
     * Формирование одного PCM-блока.
     *
     * Результат нормализован в диапазоне -1..1.
     */
    @Synchronized
    fun render(frames: Int, sampleRate: Int): FloatArray {
        val output = FloatArray(frames)
        renderInto(output, 0, frames, sampleRate)
        return output
    }

    fun renderInto(output: FloatArray, outputOffset: Int, frames: Int, sampleRate: Int) {
        require(frames >= 0 && sampleRate > 0 && outputOffset >= 0)
        require(outputOffset + frames <= output.size)

        for (i in 0 until frames) {

            var mixed = 0.0

            // Три тональных канала.
            for (channel in 0..2) {

                val divider =
                    tone[channel].let {
                        if (it == 0) 0x400 else it
                    }

                val frequency =
                    clockRate / (32.0 * divider)

                val step = (frequency / sampleRate).coerceAtMost(0.5)
                phase[channel] += step
                if (phase[channel] >= 1.0) phase[channel] -= 1.0

                // Band-limited square wave: soften both discontinuities with
                // a polynomial BLEP. This avoids strong high-frequency alias
                // tones while retaining the PSG's rectangular waveform.
                var wave = if (phase[channel] < 0.5) 1.0 else -1.0
                wave += polyBlep(phase[channel], step)
                val fallingPhase = (phase[channel] + 0.5) % 1.0
                wave -= polyBlep(fallingPhase, step)

                mixed += wave *
                    attenuation[volume[channel]]
            }

            // Генератор шума.
            val noiseFrequency =
                when (noiseControl and 3) {

                    0 -> clockRate / 512.0
                    1 -> clockRate / 1024.0
                    2 -> clockRate / 2048.0

                    // Режим зависит от третьего
                    // тонального канала.
                    else -> {
                        val divider =
                            tone[2].let {
                                if (it == 0) 0x400 else it
                            }

                        clockRate / (32.0 * divider)
                    }
                }

            noisePhase +=
                noiseFrequency / sampleRate

            while (noisePhase >= 1.0) {

                noisePhase -= 1.0

                val whiteNoise =
                    (noiseControl and 4) != 0

                // Mega Drive uses a 16-bit shift register. In white-noise
                // mode the XOR taps are bit 0 and bit 3 (mask 0x0009);
                // periodic mode feeds back bit 0. The new bit enters bit 15.
                val feedback = if (whiteNoise) {
                    ((noiseLfsr ushr 0) xor (noiseLfsr ushr 3)) and 1
                } else {
                    noiseLfsr and 1
                }

                noiseLfsr =
                    ((noiseLfsr ushr 1) or (feedback shl 15)) and 0xFFFF

                noiseOutput =
                    noiseLfsr and 1
            }

            val noiseWave = if (noiseOutput != 0) {
                1.0
            } else {
                -1.0
            }

            mixed += noiseWave *
                attenuation[volume[3]]

            output[outputOffset + i] = (mixed / 4.0)
                .toFloat()
                .coerceIn(-1f, 1f)
        }

    }


    @Synchronized
    fun saveState(): ByteArray = StateIO.encode(0x50534731, version = 2) { out ->
        tone.forEach(out::writeInt)
        volume.forEach(out::writeInt)
        out.writeInt(noiseControl)
        out.writeInt(selectedRegister)
        phase.forEach(out::writeDouble)
        out.writeDouble(noisePhase)
        out.writeInt(noiseLfsr)
        out.writeInt(noiseOutput)
    }

    @Synchronized
    fun loadState(state: ByteArray) {
        val parsed = StateIO.decode(state, 0x50534731, version = 2) { input ->
            val t = IntArray(3) { input.readInt() }
            val v = IntArray(4) { input.readInt() }
            val control = input.readInt()
            val selected = input.readInt()
            val phases = DoubleArray(3) { input.readDouble() }
            val nPhase = input.readDouble()
            val lfsr = input.readInt()
            val nOutput = input.readInt()
            require(t.all { it in 0..0x400 })
            require(v.all { it in 0..15 })
            require(control in 0..7 && selected in 0..7)
            require(phases.all { it.isFinite() && it >= 0.0 })
            require(nPhase.isFinite() && nPhase >= 0.0)
            require(lfsr in 1..0xFFFF && nOutput in 0..1)
            PsgState(t, v, control, selected, phases, nPhase, lfsr, nOutput)
        }
        parsed.tone.copyInto(tone)
        parsed.volume.copyInto(volume)
        noiseControl = parsed.control
        selectedRegister = parsed.selected
        parsed.phases.copyInto(phase)
        noisePhase = parsed.noisePhase
        noiseLfsr = parsed.lfsr
        noiseOutput = parsed.noiseOutput
    }

    private data class PsgState(
        val tone: IntArray,
        val volume: IntArray,
        val control: Int,
        val selected: Int,
        val phases: DoubleArray,
        val noisePhase: Double,
        val lfsr: Int,
        val noiseOutput: Int
    )

}

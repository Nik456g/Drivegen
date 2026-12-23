package ru.megadrive.kotlin.emulator

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import java.nio.ByteBuffer

/**
 * YM2612 — шестиканальный FM-синтезатор.
 *
 * Данная реализация содержит собственную модель:
 * - 6 каналов;
 * - 4 оператора на канал;
 * - 8 алгоритмов;
 * - частоты F-Number/Block;
 * - Total Level;
 * - Key On/Off;
 * - базовые ADSR-подобные огибающие;
 * - стереопанорамирование;
 * - DAC channel 6.
 *
 * Это не аппаратно точная реализация YM2612:
 * отсутствуют точные EG-таблицы, DT1/DT2,
 * полноценный LFO, timers, CSM и характерный DAC.
 */
class Ym2612(
    private var clockRate: Double = 7_670_454.0
) {

    private val registers =
        Array(2) { IntArray(256) }

    private val addressLatch =
        IntArray(2)

    private val channels =
        Array(6) { Channel() }

    private var dacEnabled = false

    private var dacData = 128
    // A real YM2612 DAC is held between writes and has non-zero analogue
    // output impedance. A one-pole reconstruction filter removes the most
    // unpleasant edge energy without resampling the emulated CPU writes.
    private var dacFilterState = 0.0
    private var dacFilterRate = 0
    private var dacFilterAlpha = 1.0

    // LFO speed settings commonly associated with the YM2612 clock.
    // This sine approximation is not a cycle-accurate LFO waveform.
    private val lfoRatesHz = doubleArrayOf(3.98, 5.56, 6.02, 6.37, 6.88, 9.63, 48.1, 72.2)
    private var lfoPhase = 0.0

    // Timer A/B state, measured in YM2612 input-clock ticks.
    private var timerStatusFlags = 0
    private var timerAClocksRemaining = 0L
    private var timerBClocksRemaining = 0L

    private val twoPi = 2.0 * PI

    private enum class EnvelopeStage {
        OFF,
        ATTACK,
        DECAY,
        SUSTAIN,
        RELEASE
    }

    private class Operator {

        var phase = 0.0

        var envelope = 0.0

        var stage = EnvelopeStage.OFF

        var keyOn = false

        var feedback1 = 0.0

        var feedback2 = 0.0

        // SSG-EG state is per operator; these flags preserve alternate/hold
        // direction across sample blocks and save states.
        var ssgInverted = false
        var ssgHolding = false

        fun reset() {
            phase = 0.0
            envelope = 0.0
            stage = EnvelopeStage.OFF
            keyOn = false
            feedback1 = 0.0
            feedback2 = 0.0
            ssgInverted = false
            ssgHolding = false
        }
    }

    private class Channel {

        val operators =
            Array(4) { Operator() }

        var fNumber = 0

        var block = 0

        var algorithm = 0

        var feedback = 0

        var pan = 0xC0
    }

    private val operatorRegisterOffsets =
        intArrayOf(0, 8, 4, 12)

    // Lookup tables keep transcendental functions out of the per-sample,
    // per-operator hot path. Linear interpolation makes the sine table smooth.
    private val sineTableSize = 2048
    private val sineTableMask = sineTableSize - 1
    private val sineTable = DoubleArray(sineTableSize) { index ->
        sin(index * twoPi / sineTableSize)
    }
    private val totalLevelGain = DoubleArray(128) { level ->
        10.0.pow(-(level * 0.75) / 20.0)
    }
    private val sustainAmplitudeTable = DoubleArray(16) { level ->
        if (level == 15) 0.02 else 10.0.pow(-(level * 3.0) / 20.0)
    }
    private val rateSquares = DoubleArray(64) { rate -> (rate + 1.0) * (rate + 1.0) }
    private val blockFrequencyScale = DoubleArray(8) { block -> (1 shl block).toDouble() }
    // F-number upper nibble -> the two-bit note region used by Yamaha's
    // 5-bit key code. This is not simply FNUM[10:9].
    private val fNumberToKeyCode = intArrayOf(0, 0, 0, 0, 0, 0, 0, 1, 2, 3, 3, 3, 3, 3, 3, 3)
    // DT1 magnitude table indexed by key code and magnitude (0..3).
    // The sign bit is DT1 bit 2; the low two bits select the column.
    private val detuneMagnitude = arrayOf(
        intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
        intArrayOf(0, 0, 0, 0, 1, 1, 1, 1, 1, 1, 1, 1, 2, 2, 2, 2, 2, 3, 3, 3, 4, 4, 4, 5, 5, 6, 6, 7, 8, 8, 8, 8),
        intArrayOf(0, 0, 1, 1, 2, 2, 2, 2, 2, 3, 3, 3, 4, 4, 4, 5, 5, 6, 6, 7, 8, 8, 9, 10, 11, 12, 13, 14, 16, 16, 16, 16),
        intArrayOf(0, 0, 1, 2, 2, 3, 3, 3, 4, 4, 4, 5, 5, 6, 6, 7, 8, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 20, 22, 22, 22, 22)
    )
    private val pmsCents = doubleArrayOf(0.0, 3.4, 6.7, 10.0, 14.0, 20.0, 40.0, 80.0)
    private val amMaximumDb = doubleArrayOf(0.0, 1.4, 5.9, 11.8)
    private val vibratoTable = Array(8) { pms ->
        DoubleArray(1025) { index ->
            val lfo = index / 512.0 - 1.0
            2.0.pow((lfo * pmsCents[pms]) / 1200.0)
        }
    }
    private val amplitudeModulationTable = Array(4) { ams ->
        DoubleArray(1025) { index ->
            val amount = index / 1024.0
            10.0.pow(-(amount * amMaximumDb[ams]) / 20.0)
        }
    }
    private var envelopeSampleRate = 0
    // Passive diagnostics: contribution of each FM channel in the latest PCM block.
    private val lastChannelRms = DoubleArray(6)
    private val lastChannelPeak = DoubleArray(6)
    private val attackRates = DoubleArray(64)
    private val decayRates = DoubleArray(64)
    private val sustainRates = DoubleArray(64)
    private val releaseRates = DoubleArray(64)

    init {
        reset()
    }

    fun setClockRate(rateHz: Double) {
        require(rateHz.isFinite() && rateHz > 0.0) { "Частота YM2612 должна быть положительной" }
        clockRate = rateHz
    }

    internal val inputClockHz: Double get() = clockRate
    val isDacEnabledForDiagnostics: Boolean get() = dacEnabled
    val dacDataForDiagnostics: Int get() = dacData


    /** Snapshot of one channel's FM registers, operator key/envelope state and latest PCM contribution. */
    fun channelDiagnostics(channelIndex: Int): String {
        require(channelIndex in 0..5)
        val bank = channelIndex / 3
        val local = channelIndex % 3
        val channel = channels[channelIndex]
        return buildString {
            append("FM${channelIndex + 1} bank=$bank local=$local fnum=%03X block=%X alg=%X fb=%X pan=%02X rms=%.5f peak=%.5f ".format(
                channel.fNumber, channel.block, channel.algorithm, channel.feedback, channel.pan,
                lastChannelRms[channelIndex], lastChannelPeak[channelIndex]))
            append("ops=")
            for (opIndex in 0..3) {
                if (opIndex > 0) append(' ')
                val op = channel.operators[opIndex]
                val offset = operatorRegisterOffsets[opIndex]
                val mul = registers[bank][0x30 + offset + local]
                val tl = registers[bank][0x40 + offset + local]
                val ar = registers[bank][0x50 + offset + local]
                val d1r = registers[bank][0x60 + offset + local]
                val d2r = registers[bank][0x70 + offset + local]
                val slrr = registers[bank][0x80 + offset + local]
                val ssg = registers[bank][0x90 + offset + local]
                append("O$opIndex(k=${op.keyOn},${op.stage},e=%.3f,m=%02X,tl=%02X,ar=%02X,d1=%02X,d2=%02X,slrr=%02X,ssg=%02X)".format(
                    op.envelope, mul, tl, ar, d1r, d2r, slrr, ssg))
            }
        }
    }

    @Synchronized
    fun reset() {

        for (bank in registers) {
            bank.fill(0)
        }

        addressLatch.fill(0)

        channels.forEach { channel ->

            channel.operators.forEach {
                it.reset()
            }

            channel.fNumber = 0
            channel.block = 0
            channel.algorithm = 7
            channel.feedback = 0
            channel.pan = 0xC0
        }

        // Состояние стереовыхода по умолчанию.
        for (channel in 0..2) {
            registers[0][0xB4 + channel] = 0xC0
            registers[1][0xB4 + channel] = 0xC0
        }

        dacEnabled = false
        dacData = 128
        dacFilterState = 0.0
        dacFilterRate = 0
        dacFilterAlpha = 1.0
        lfoPhase = 0.0
        timerStatusFlags = 0
        timerAClocksRemaining = 0L
        timerBClocksRemaining = 0L
        lastChannelRms.fill(0.0)
        lastChannelPeak.fill(0.0)
    }

    /**
     * Порты:
     * 0 — адрес банка 0
     * 1 — данные банка 0
     * 2 — адрес банка 1
     * 3 — данные банка 1
     */
    fun readPort(port: Int): Int {

        return when (port and 3) {
            // Status ports expose Timer A/B overflow flags (bits 0 and 1).
            0, 2 -> timerStatusFlags and 0x03
            else -> 0xFF
        }
    }

    fun writePort(
        port: Int,
        value: Int
    ) {

        val p = port and 3
        val bank = if (p >= 2) 1 else 0

        if ((p and 1) == 0) {

            addressLatch[bank] =
                value and 0xFF

        } else {

            writeRegister(
                bank,
                addressLatch[bank],
                value and 0xFF
            )
        }
    }

    private fun writeRegister(
        bank: Int,
        register: Int,
        value: Int
    ) {

        val previousValue = registers[bank][register]
        registers[bank][register] = value

        when (register) {
            // LFO enable/frequency. Reset phase on enable-state transitions.
            0x22 -> {
                if (bank == 0 && ((previousValue xor value) and 0x08) != 0) {
                    lfoPhase = 0.0
                }
            }

            // Timer control: LOAD A/B, flag enables and flag resets.
            0x27 -> {
                if (bank == 0) {
                    if ((value and 0x10) != 0) timerStatusFlags = timerStatusFlags and 0x01.inv()
                    if ((value and 0x20) != 0) timerStatusFlags = timerStatusFlags and 0x02.inv()

                    val wasTimerAStarted = (previousValue and 0x01) != 0
                    val wasTimerBStarted = (previousValue and 0x02) != 0
                    if ((value and 0x01) != 0 && !wasTimerAStarted) {
                        timerAClocksRemaining = timerAPeriodClocks()
                    }
                    if ((value and 0x02) != 0 && !wasTimerBStarted) {
                        timerBClocksRemaining = timerBPeriodClocks()
                    }
                    if ((value and 0x01) == 0) timerAClocksRemaining = 0L
                    if ((value and 0x02) == 0) timerBClocksRemaining = 0L

                    // Reset bits are strobes and read back as zero.
                    registers[0][0x27] = value and 0xCF
                }
            }

            // DAC DATA
            0x2A -> {
                if (bank == 0) {
                    dacData = value
                }
            }

            // DAC ENABLE
            0x2B -> {
                if (bank == 0) {
                    dacEnabled =
                        (value and 0x80) != 0
                }
            }

            // KEY ON / OFF
            0x28 -> {

                if (bank == 0) {

                    val channelIndex =
                        value and 3

                    val bankIndex =
                        (value ushr 2) and 1

                    if (channelIndex in 0..2) {

                        val channel =
                            channels[
                                bankIndex * 3 +
                                channelIndex
                            ]

                        for (op in 0..3) {

                            val enabled =
                                (value and
                                    (1 shl (op + 4))) != 0

                            setOperatorKey(
                                channel.operators[op],
                                enabled,
                                bankIndex * 3 + channelIndex,
                                op
                            )
                        }
                    }
                }
            }

            // CHANNEL ALGORITHM / FEEDBACK
            in 0xB0..0xB2 -> {

                val channel =
                    channelFor(bank, register)

                if (channel != null) {

                    channel.algorithm =
                        value and 7

                    channel.feedback =
                        (value ushr 3) and 7
                }
            }

            // CHANNEL PAN
            in 0xB4..0xB6 -> {

                val channel =
                    channelFor(bank, register)

                if (channel != null) {
                    channel.pan = value
                }
            }

            // FREQUENCY LOW
            in 0xA0..0xA2 -> {

                updateFrequency(
                    bank,
                    register and 3
                )
            }

            // FREQUENCY HIGH
            in 0xA4..0xA6 -> {

                updateFrequency(
                    bank,
                    register and 3
                )
            }
        }
    }

    /** Advances YM2612 timers using input-clock ticks from the machine scheduler. */
    fun advanceClocks(clocks: Long) {
        require(clocks >= 0L)
        if (clocks == 0L) return
        val control = registers[0][0x27]

        if ((control and 0x01) != 0) {
            var remaining = clocks
            var counter = timerAClocksRemaining.takeIf { it > 0L } ?: timerAPeriodClocks()
            while (remaining >= counter) {
                remaining -= counter
                if ((control and 0x04) != 0) timerStatusFlags = timerStatusFlags or 0x01
                counter = timerAPeriodClocks()
            }
            timerAClocksRemaining = counter - remaining
        }

        if ((control and 0x02) != 0) {
            var remaining = clocks
            var counter = timerBClocksRemaining.takeIf { it > 0L } ?: timerBPeriodClocks()
            while (remaining >= counter) {
                remaining -= counter
                if ((control and 0x08) != 0) timerStatusFlags = timerStatusFlags or 0x02
                counter = timerBPeriodClocks()
            }
            timerBClocksRemaining = counter - remaining
        }
    }

    private fun timerAPeriodClocks(): Long {
        val value = ((registers[0][0x24] and 0xFF) shl 2) or
            (registers[0][0x25] and 0x03)
        // YM2612 Timer A ticks at the native operator sample rate: EXTCLK / 144.
        // The older /72 value models the faster YM2608 timing, not Mega Drive OPN2.
        return (1024 - value).toLong() * 144L
    }

    private fun timerBPeriodClocks(): Long {
        val value = registers[0][0x26] and 0xFF
        // Timer B has an additional divide-by-16: 144 * 16 input clocks.
        return (256 - value).toLong() * 2304L
    }

    private fun channelFor(
        bank: Int,
        register: Int
    ): Channel? {

        val local = register and 3

        if (local !in 0..2) {
            return null
        }

        return channels[
            bank * 3 + local
        ]
    }

    private fun updateFrequency(
        bank: Int,
        localChannel: Int
    ) {

        if (localChannel !in 0..2) return

        val channel =
            channels[bank * 3 + localChannel]

        val low =
            registers[bank][0xA0 + localChannel]

        val high =
            registers[bank][0xA4 + localChannel]

        channel.fNumber =
            low or ((high and 7) shl 8)

        channel.block =
            (high ushr 3) and 7
    }

    private fun setOperatorKey(
        operator: Operator,
        enabled: Boolean,
        channelIndex: Int,
        operatorIndex: Int
    ) {
        if (enabled && !operator.keyOn) {
            operator.keyOn = true
            operator.stage = EnvelopeStage.ATTACK
            operator.phase = 0.0
            // Inverted-first is a view of the envelope, not the alternate
            // phase flag. Keep the latter clear and apply bit 2 at output.
            operator.ssgInverted = false
            operator.ssgHolding = false
        } else if (!enabled && operator.keyOn) {
            operator.keyOn = false
            val ssg = operatorValue(channelIndex, operatorIndex, 0x90)
            val inverted = (ssg and 0x08) != 0 &&
                (operator.ssgInverted xor ((ssg and 0x04) != 0))
            // The release segment must continue smoothly from the audible
            // level, irrespective of SSG inversion/alternate state.
            if (inverted) operator.envelope = 1.0 - operator.envelope
            operator.ssgHolding = false
            operator.ssgInverted = false
            if (operator.stage != EnvelopeStage.OFF) {
                operator.stage = EnvelopeStage.RELEASE
            }
        }
    }

    // ==================================================
    // OPERATOR REGISTERS
    // ==================================================

    private fun operatorRegister(
        bank: Int,
        channel: Int,
        operator: Int,
        base: Int
    ): Int {

        val localChannel = channel % 3

        val reg =
            base +
            operatorRegisterOffsets[operator] +
            localChannel

        return registers[bank][reg]
    }

    private fun operatorValue(
        channelIndex: Int,
        operatorIndex: Int,
        base: Int
    ): Int {

        val bank = channelIndex / 3

        val local = channelIndex % 3

        return operatorRegister(
            bank,
            local,
            operatorIndex,
            base
        )
    }

    // ==================================================
    // OPERATOR ENVELOPE
    // ==================================================

    private fun prepareEnvelopeRates(sampleRate: Int) {
        if (envelopeSampleRate == sampleRate) return
        envelopeSampleRate = sampleRate
        val attackScale = 1.0 / (sampleRate * 0.008)
        val decayScale = 1.0 / (sampleRate * 2.0)
        val sustainScale = 1.0 / (sampleRate * 8.0)
        val releaseScale = 1.0 / (sampleRate * 3.0)
        for (rate in 0..63) {
            val squared = rateSquares[rate]
            attackRates[rate] = (squared * attackScale).coerceAtMost(0.25)
            decayRates[rate] = squared * decayScale
            sustainRates[rate] = squared * sustainScale
            releaseRates[rate] = squared * releaseScale
        }
    }

    /** Yamaha 5-bit key code derived from BLOCK and F-NUMBER. */
    internal fun keyCode(fNumber: Int, block: Int): Int {
        val fnum = fNumber.coerceIn(0, 0x7FF)
        val octave = block.coerceIn(0, 7)
        return (octave shl 2) or fNumberToKeyCode[(fnum ushr 7) and 0x0F]
    }

    /** Effective envelope rate, including KSR. A zero AR/DR/SR remains zero. */
    internal fun effectiveEnvelopeRate(
        rate: Int,
        rateScale: Int,
        keyCode: Int,
        release: Boolean = false
    ): Int {
        val base = if (release) (rate.coerceIn(0, 15) * 2 + 1) else rate.coerceIn(0, 31)
        if (!release && base == 0) return 0
        val ksr = keyCode.coerceIn(0, 31) shr (3 - rateScale.coerceIn(0, 3))
        return (base * 2 + ksr).coerceAtMost(63)
    }

    /** DT1 offset in Hz, using the key-code-dependent Yamaha detune table. */
    internal fun detuneOffsetHz(fNumber: Int, block: Int, dt1: Int): Double {
        val code = dt1 and 7
        val magnitude = detuneMagnitude[code and 3][keyCode(fNumber, block)]
        if (magnitude == 0) return 0.0
        val sign = if ((code and 4) != 0) -1.0 else 1.0
        // One DT table unit is one 20-bit phase-increment LSB per 144 YM clocks.
        return sign * magnitude * clockRate / (144.0 * 1_048_576.0)
    }

    // Pack F-number (11 bits) and block (3 bits) into one Int. The
    // operator hot path calls this millions of times per second; returning
    // Pair<Int, Int> allocated a large number of short-lived objects.
    private fun operatorFrequencyPacked(channelIndex: Int, operatorIndex: Int): Int {
        val channel = channels[channelIndex]
        if (channelIndex != 2 || ((registers[0][0x27] ushr 6) and 0x03) != 0x01) {
            return (channel.fNumber and 0x7FF) or ((channel.block and 7) shl 11)
        }
        val lowRegister = when (operatorIndex) {
            0 -> 0xA2
            1 -> 0xA8
            2 -> 0xA9
            else -> 0xAA
        }
        val highRegister = when (operatorIndex) {
            0 -> 0xA6
            1 -> 0xAC
            2 -> 0xAD
            else -> 0xAE
        }
        val low = registers[0][lowRegister] and 0xFF
        val high = registers[0][highRegister] and 0xFF
        val fNumber = low or ((high and 0x07) shl 8)
        val block = (high ushr 3) and 7
        return fNumber or (block shl 11)
    }

    private fun operatorFrequencyParameters(channelIndex: Int, operatorIndex: Int): Pair<Int, Int> {
        val packed = operatorFrequencyPacked(channelIndex, operatorIndex)
        return (packed and 0x7FF) to ((packed ushr 11) and 7)
    }

    private fun updateEnvelope(
        op: Operator,
        channelIndex: Int,
        operatorIndex: Int
    ) {
        if (op.ssgHolding) return

        val attackRegister = operatorValue(channelIndex, operatorIndex, 0x50)
        val attack = attackRegister and 31
        val decay = operatorValue(channelIndex, operatorIndex, 0x60) and 31
        val sustainRate = operatorValue(channelIndex, operatorIndex, 0x70) and 31
        val sustainRelease = operatorValue(channelIndex, operatorIndex, 0x80)
        val sustainLevel = (sustainRelease ushr 4) and 15
        val releaseRate = sustainRelease and 15
        val frequencyParameters = operatorFrequencyPacked(channelIndex, operatorIndex)
        val operatorFNumber = frequencyParameters and 0x7FF
        val operatorBlock = (frequencyParameters ushr 11) and 7
        val keyCode = keyCode(operatorFNumber, operatorBlock)
        val keyScale = (attackRegister ushr 6) and 3
        val attackIndex = effectiveEnvelopeRate(attack, keyScale, keyCode)
        val decayIndex = effectiveEnvelopeRate(decay, keyScale, keyCode)
        val sustainIndex = effectiveEnvelopeRate(sustainRate, keyScale, keyCode)
        val releaseIndex = effectiveEnvelopeRate(releaseRate, keyScale, keyCode, release = true)
        val ssg = operatorValue(channelIndex, operatorIndex, 0x90)
        val ssgEnabled = (ssg and 0x08) != 0
        if (!ssgEnabled) {
            op.ssgInverted = false
            op.ssgHolding = false
        }
        if (op.ssgHolding) return
        val sustainAmplitude = sustainAmplitudeTable[sustainLevel]
        val rateScale = if (ssgEnabled && op.stage != EnvelopeStage.ATTACK) 2.0 else 1.0

        when (op.stage) {
            EnvelopeStage.OFF -> op.envelope = 0.0
            EnvelopeStage.ATTACK -> {
                // The SSG envelope does not double the attack rate.
                if (attackIndex == 0) return
                op.envelope += (1.0 - op.envelope) * attackRates[attackIndex]
                if (op.envelope >= 0.999) {
                    op.envelope = 1.0
                    op.stage = EnvelopeStage.DECAY
                }
            }
            EnvelopeStage.DECAY -> {
                op.envelope -= decayRates[decayIndex] * rateScale
                if (op.envelope <= sustainAmplitude) {
                    op.envelope = sustainAmplitude
                    op.stage = EnvelopeStage.SUSTAIN
                }
            }
            EnvelopeStage.SUSTAIN -> {
                if (sustainIndex != 0) {
                    op.envelope = (op.envelope - sustainRates[sustainIndex] * rateScale).coerceAtLeast(0.0)
                }
                if (ssgEnabled && op.envelope <= 0.0001) {
                    val hold = (ssg and 0x01) != 0
                    val alternate = (ssg and 0x02) != 0
                    if (alternate) op.ssgInverted = !op.ssgInverted
                    if (hold) {
                        op.envelope = 0.0
                        op.ssgHolding = true
                    } else {
                        // Start the next segment at the top of the internal
                        // envelope. The effective output direction is selected
                        // by (alternate phase XOR inverted-first register bit).
                        op.envelope = 1.0
                        op.stage = EnvelopeStage.DECAY
                    }
                }
            }
            EnvelopeStage.RELEASE -> {
                op.envelope -= releaseRates[releaseIndex]
                if (op.envelope <= 0.0001) {
                    op.envelope = 0.0
                    op.stage = EnvelopeStage.OFF
                    op.ssgHolding = false
                }
            }
        }
    }

    /** OPN2 F-number/block conversion. Exposed internally for regression tests. */
    internal fun frequencyHz(fNumber: Int, block: Int): Double {
        if (fNumber <= 0) return 0.0
        val safeBlock = block.coerceIn(0, 7)
        // f = FNUM * M * 2^(B-21) / 144. The previous denominator
        // was 2^20 and therefore made every note exactly one octave sharp.
        return fNumber * blockFrequencyScale[safeBlock] * clockRate / (144.0 * 2_097_152.0)
    }

    /** Returns the selected operator frequency, including channel-3 three-slot mode. */
    internal fun operatorFrequency(channelIndex: Int, operatorIndex: Int, normalFrequency: Double): Double {
        if (channelIndex != 2 || ((registers[0][0x27] ushr 6) and 0x03) != 0x01) {
            return normalFrequency
        }
        val (fNumber, block) = operatorFrequencyParameters(channelIndex, operatorIndex)
        return frequencyHz(fNumber, block)
    }

    private fun fastSin(phase: Double): Double {
        // Most calls are already in [0, 2π), and modulation normally moves
        // the phase by less than one turn. Avoid floating-point remainder in
        // this per-operator hot path; retain a correct fallback for extremes.
        var wrapped = phase
        if (wrapped < 0.0) {
            wrapped += twoPi
            if (wrapped < 0.0) {
                wrapped %= twoPi
                if (wrapped < 0.0) wrapped += twoPi
            }
        } else if (wrapped >= twoPi) {
            wrapped -= twoPi
            if (wrapped >= twoPi) wrapped %= twoPi
        }
        val position = wrapped * (sineTableSize / twoPi)
        val baseIndex = position.toInt()
        val index = baseIndex and sineTableMask
        val fraction = position - baseIndex
        val first = sineTable[index]
        val second = sineTable[(index + 1) and sineTableMask]
        return first + (second - first) * fraction
    }

    // ==================================================
    // FM OPERATOR
    // ==================================================

    private fun operatorSample(
        channelIndex: Int,
        operatorIndex: Int,
        channelFrequency: Double,
        modulation: Double,
        sampleRate: Int,
        lfoValue: Double
    ): Double {

        val op =
            channels[channelIndex].operators[operatorIndex]

        updateEnvelope(op, channelIndex, operatorIndex)

        val ssgControl = operatorValue(channelIndex, operatorIndex, 0x90)
        val ssgEnabled = (ssgControl and 0x08) != 0
        val ssgInverted = ssgEnabled && op.stage != EnvelopeStage.RELEASE &&
            (op.ssgInverted xor ((ssgControl and 0x04) != 0))
        val effectiveEnvelope = if (ssgInverted) 1.0 - op.envelope else op.envelope
        if (effectiveEnvelope <= 0.0) return 0.0

        val multipleValue =
            operatorValue(channelIndex, operatorIndex, 0x30) and 15

        val multiplier = if (multipleValue == 0) {
            0.5
        } else {
            multipleValue.toDouble()
        }

        val channel = channels[channelIndex]
        val panModulation = channel.pan
        val pms = panModulation and 0x07
        val vibratoIndex = ((lfoValue + 1.0) * 512.0).toInt().coerceIn(0, 1024)
        val vibratoMultiplier = vibratoTable[pms][vibratoIndex]
        val frequencyParameters = operatorFrequencyPacked(channelIndex, operatorIndex)
        val operatorFNumber = frequencyParameters and 0x7FF
        val operatorBlock = (frequencyParameters ushr 11) and 7
        val detuneCode = (operatorValue(channelIndex, operatorIndex, 0x30) ushr 4) and 0x07
        val baseFrequency = if (channelIndex == 2 && ((registers[0][0x27] ushr 6) and 0x03) == 0x01) {
            frequencyHz(operatorFNumber, operatorBlock)
        } else channelFrequency
        val frequency = (baseFrequency + detuneOffsetHz(operatorFNumber, operatorBlock, detuneCode))
            .coerceAtLeast(0.0) * multiplier * vibratoMultiplier

        op.phase +=
            twoPi * frequency / sampleRate

        if (op.phase >= twoPi) {
            op.phase %= twoPi
        }

        val totalLevel =
            operatorValue(channelIndex, operatorIndex, 0x40) and 127

        var attenuation = totalLevelGain[totalLevel]

        // Register 60h+ bit 7 enables AM for this operator. AMS is
        // selected by channel register B4h-B6h. The modulation shape
        // and envelope-rate interaction remain approximate.
        val amEnabled = (operatorValue(channelIndex, operatorIndex, 0x60) and 0x80) != 0
        val ams = (panModulation ushr 4) and 0x03
        if (amEnabled && ams != 0) {
            val amIndex = ((lfoValue + 1.0) * 512.0).toInt().coerceIn(0, 1024)
            attenuation *= amplitudeModulationTable[ams][amIndex]
        }

        val wave = fastSin(op.phase + modulation * 4.0)

        return wave *
            effectiveEnvelope *
            attenuation
    }

    // ==================================================
    // FM ALGORITHMS
    // ==================================================

    private fun channelSample(
        channelIndex: Int,
        sampleRate: Int,
        lfoValue: Double
    ): Double {

        val channel =
            channels[channelIndex]

        val frequency = frequencyHz(channel.fNumber, channel.block)

        val feedbackScale =
            channel.feedback / 7.0

        val op0 = channel.operators[0]

        val feedback =
            (op0.feedback1 + op0.feedback2) *
            0.5 * feedbackScale * 3.0

        // First operator and feedback.
        val s0 = operatorSample(
            channelIndex,
            0,
            frequency,
            feedback,
            sampleRate,
            lfoValue
        )

        op0.feedback2 = op0.feedback1
        op0.feedback1 = s0

        fun op(index: Int, modulation: Double): Double {
            return operatorSample(
                channelIndex,
                index,
                frequency,
                modulation,
                sampleRate,
                lfoValue
            )
        }

        val algorithm = channel.algorithm

        return when (algorithm) {

            // OP1 -> OP2 -> OP3 -> OP4
            0 -> {
                val s1 = op(1, s0)
                val s2 = op(2, s1)
                op(3, s2)
            }

            // (OP1 + OP3) -> OP2 -> OP4
            1 -> {
                val s2 = op(2, 0.0)
                val s1 = op(1, s0 + s2)
                op(3, s1)
            }

            // OP1 -> OP4, OP3 -> OP2 -> OP4
            2 -> {
                val s2 = op(2, 0.0)
                val s1 = op(1, s2)
                op(3, s0 + s1)
            }

            // OP1 -> OP3 -> OP4, OP2 -> OP4
            3 -> {
                val s1 = op(1, 0.0)
                val s2 = op(2, s0)
                op(3, s1 + s2)
            }

            // OP1 -> OP2, OP3 -> OP4
            4 -> {
                val s1 = op(1, s0)
                val s2 = op(2, 0.0)
                val s3 = op(3, s2)
                s1 + s3
            }

            // OP1 -> OP2, OP3, OP4
            5 -> {
                val s1 = op(1, s0)
                val s2 = op(2, s0)
                val s3 = op(3, s0)
                s1 + s2 + s3
            }

            // OP1 -> OP2; OP2, OP3, OP4 are carriers.
            6 -> {
                val s1 = op(1, s0)
                val s2 = op(2, 0.0)
                val s3 = op(3, 0.0)
                s1 + s2 + s3
            }

            // Four independent carriers.
            else -> {
                val s1 = op(1, 0.0)
                val s2 = op(2, 0.0)
                val s3 = op(3, 0.0)
                s0 + s1 + s2 + s3
            }
        }
    }

    // ==================================================
    // PCM GENERATION
    // ==================================================

    /**
     * Output layout:
     * L, R, L, R...
     */
    @Synchronized
    fun render(frames: Int, sampleRate: Int): FloatArray {
        val output = FloatArray(frames * 2)
        renderInto(output, 0, frames, sampleRate)
        return output
    }

    fun renderInto(output: FloatArray, outputOffset: Int, frames: Int, sampleRate: Int) {
        require(frames >= 0 && sampleRate > 0 && outputOffset >= 0)
        require(outputOffset + frames * 2 <= output.size)
        prepareEnvelopeRates(sampleRate)
        if (dacFilterRate != sampleRate) {
            dacFilterRate = sampleRate
            val cutoffHz = 13_500.0
            dacFilterAlpha = 1.0 - kotlin.math.exp(-twoPi * cutoffHz / sampleRate)
        }

        lastChannelRms.fill(0.0)
        lastChannelPeak.fill(0.0)
        for (i in 0 until frames) {

            var left = 0.0
            var right = 0.0
            val lfoControl = registers[0][0x22]
            val lfoEnabled = (lfoControl and 0x08) != 0
            // The published LFO table is specified at the NTSC YM2612 clock;
            // scale it with the chip clock so PAL pitch/modulation stays in step.
            val lfoRate = lfoRatesHz[lfoControl and 0x07] * (clockRate / 7_670_454.0)
            val lfoValue = if (lfoEnabled) fastSin(lfoPhase * twoPi) else 0.0

            for (channelIndex in 0..5) {

                // DAC replaces channel 6 FM output.
                if (
                    channelIndex == 5 &&
                    dacEnabled
                ) {

                    val channel =
                        channels[channelIndex]

                    // Channel 6 DAC replaces a complete 4-operator FM
                    // channel. Scale it as a channel contribution before
                    // the six-channel headroom normalization, rather than
                    // treating it as one tiny operator (the old code made
                    // DAC effects about four times too quiet).
                    val dacRaw = ((dacData - 128) / 128.0) * 4.0
                    dacFilterState += (dacRaw - dacFilterState) * dacFilterAlpha
                    val dacSample = dacFilterState
                    lastChannelRms[5] += dacSample * dacSample
                    val dacAbs = kotlin.math.abs(dacSample)
                    if (dacAbs > lastChannelPeak[5]) lastChannelPeak[5] = dacAbs

                    if ((channel.pan and 0x80) != 0) {
                        left += dacSample
                    }

                    if ((channel.pan and 0x40) != 0) {
                        right += dacSample
                    }

                    continue
                }

                val sample = channelSample(
                    channelIndex,
                    sampleRate,
                    lfoValue
                )

                lastChannelRms[channelIndex] += sample * sample
                val sampleAbs = kotlin.math.abs(sample)
                if (sampleAbs > lastChannelPeak[channelIndex]) lastChannelPeak[channelIndex] = sampleAbs
                val pan =
                    channels[channelIndex].pan

                if ((pan and 0x80) != 0) {
                    left += sample
                }

                if ((pan and 0x40) != 0) {
                    right += sample
                }
            }

            // Six channels can contribute up to four independent carriers
            // each (24 full-scale operator outputs in the theoretical peak).
            // Dividing by 16 caused hard clipping on dense arrangements, heard
            // as harsh crackle. Keep enough headroom before the FM/PSG mixer.
            val outputIndex = outputOffset + i * 2
            output[outputIndex] = (left / 24.0).toFloat().coerceIn(-1f, 1f)
            output[outputIndex + 1] = (right / 24.0).toFloat().coerceIn(-1f, 1f)

            if (lfoEnabled) {
                lfoPhase = (lfoPhase + lfoRate / sampleRate) % 1.0
            }
        }
        if (frames > 0) {
            val inverseFrames = 1.0 / frames
            for (channelIndex in 0..5) {
                lastChannelRms[channelIndex] = kotlin.math.sqrt(lastChannelRms[channelIndex] * inverseFrames)
            }
        }

    }


    @Synchronized
    fun saveState(): ByteArray = StateIO.encode(0x594D3236, version = 4) { out ->
        for (bank in 0..1) registers[bank].forEach(out::writeInt)
        addressLatch.forEach(out::writeInt)
        out.writeBoolean(dacEnabled)
        out.writeInt(dacData)
        out.writeDouble(lfoPhase)
        out.writeInt(timerStatusFlags)
        out.writeLong(timerAClocksRemaining)
        out.writeLong(timerBClocksRemaining)
        for (channel in channels) {
            out.writeInt(channel.fNumber)
            out.writeInt(channel.block)
            out.writeInt(channel.algorithm)
            out.writeInt(channel.feedback)
            out.writeInt(channel.pan)
            for (operator in channel.operators) {
                out.writeDouble(operator.phase)
                out.writeDouble(operator.envelope)
                out.writeInt(operator.stage.ordinal)
                out.writeBoolean(operator.keyOn)
                out.writeDouble(operator.feedback1)
                out.writeDouble(operator.feedback2)
                out.writeBoolean(operator.ssgInverted)
                out.writeBoolean(operator.ssgHolding)
            }
        }
        out.writeDouble(dacFilterState)
    }

    @Synchronized
    fun loadState(state: ByteArray) {
        require(state.size >= 8) { "Повреждён блок состояния YM2612" }
        val version = ByteBuffer.wrap(state).getInt(4)
        val parsed = when (version) {
            2 -> StateIO.decode(state, 0x594D3236, version = 2) { input -> readYmState(input, version = 2) }
            3 -> StateIO.decode(state, 0x594D3236, version = 3) { input -> readYmState(input, version = 3) }
            4 -> StateIO.decode(state, 0x594D3236, version = 4) { input -> readYmState(input, version = 4) }
            else -> throw IllegalArgumentException("Неподдерживаемая версия состояния YM2612: $version")
        }
        for (bank in 0..1) parsed.registers[bank].copyInto(registers[bank])
        parsed.latches.copyInto(addressLatch)
        dacEnabled = parsed.dacEnabled
        dacData = parsed.dacData
        lfoPhase = parsed.lfoPhase
        timerStatusFlags = parsed.timerFlags
        timerAClocksRemaining = parsed.timerAClocks
        timerBClocksRemaining = parsed.timerBClocks
        dacFilterState = parsed.dacFilterState
        // Recomputed on the next render call for the current host sample rate.
        dacFilterRate = 0
        parsed.channels.forEachIndexed { index, source ->
            val target = channels[index]
            target.fNumber = source.fNumber
            target.block = source.block
            target.algorithm = source.algorithm
            target.feedback = source.feedback
            target.pan = source.pan
            source.operators.forEachIndexed { opIndex, value ->
                val operator = target.operators[opIndex]
                operator.phase = value.phase
                operator.envelope = value.envelope
                operator.stage = EnvelopeStage.values()[value.stage]
                operator.keyOn = value.keyOn
                operator.feedback1 = value.feedback1
                operator.feedback2 = value.feedback2
                operator.ssgInverted = value.ssgInverted
                operator.ssgHolding = value.ssgHolding
            }
        }
    }

    private fun readYmState(input: java.io.DataInputStream, version: Int): YmState {
        val regs = Array(2) { IntArray(256) { input.readInt() } }
        val latches = IntArray(2) { input.readInt() }
        val enabled = input.readBoolean()
        val data = input.readInt()
        val phase = input.readDouble()
        val timerFlags = input.readInt()
        val timerA = input.readLong()
        val timerB = input.readLong()
        require(phase.isFinite() && phase >= 0.0 && phase < 1.0)
        require(timerFlags in 0..3 && timerA >= 0L && timerB >= 0L)
        val channelStates = Array(6) {
            val fNumber = input.readInt()
            val block = input.readInt()
            val algorithm = input.readInt()
            val feedback = input.readInt()
            val pan = input.readInt()
            val operators = Array(4) {
                val operatorPhase = input.readDouble()
                val envelope = input.readDouble()
                val stage = input.readInt()
                val keyOn = input.readBoolean()
                val feedback1 = input.readDouble()
                val feedback2 = input.readDouble()
                val ssgInverted = if (version >= 3) input.readBoolean() else false
                val ssgHolding = if (version >= 3) input.readBoolean() else false
                require(operatorPhase.isFinite() && envelope.isFinite() && envelope in 0.0..1.0)
                require(stage in EnvelopeStage.values().indices)
                require(feedback1.isFinite() && feedback2.isFinite())
                OperatorState(operatorPhase, envelope, stage, keyOn, feedback1, feedback2, ssgInverted, ssgHolding)
            }
            require(fNumber in 0..0x7FF && block in 0..7 && algorithm in 0..7 && feedback in 0..7)
            require(pan in 0..255)
            ChannelState(fNumber, block, algorithm, feedback, pan, operators)
        }
        require(regs.all { bank -> bank.all { it in 0..255 } })
        require(latches.all { it in 0..255 } && data in 0..255)
        val dacFilter = if (version >= 4) input.readDouble() else ((data - 128) / 128.0) * 4.0
        require(dacFilter.isFinite() && dacFilter in -4.0..4.0)
        return YmState(regs, latches, enabled, data, phase, timerFlags, timerA, timerB, channelStates, dacFilter)
    }

    private data class OperatorState(
        val phase: Double, val envelope: Double, val stage: Int,
        val keyOn: Boolean, val feedback1: Double, val feedback2: Double,
        val ssgInverted: Boolean, val ssgHolding: Boolean
    )

    private data class ChannelState(
        val fNumber: Int, val block: Int, val algorithm: Int, val feedback: Int,
        val pan: Int, val operators: Array<OperatorState>
    )

    private data class YmState(
        val registers: Array<IntArray>, val latches: IntArray,
        val dacEnabled: Boolean, val dacData: Int, val lfoPhase: Double,
        val timerFlags: Int, val timerAClocks: Long, val timerBClocks: Long,
        val channels: Array<ChannelState>, val dacFilterState: Double
    )

}

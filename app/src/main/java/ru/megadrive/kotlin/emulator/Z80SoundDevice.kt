package ru.megadrive.kotlin.emulator

/**
 * Интерфейс звуковых устройств Mega Drive.
 *
 * Через него обращаются к звуковым регистрам
 * процессоры 68000 и Z80.
 */
interface Z80SoundDevice {

    fun readYm2612(port: Int): Int

    fun writeYm2612(port: Int, value: Int)

    fun writePsg(value: Int)

    fun reset()

    fun renderPcm(
        frames: Int,
        sampleRate: Int
    ): ShortArray
}

/**
 * Общая звуковая подсистема консоли. Все команды CPU, таймеры и PCM-рендеринг
 * вызываются последовательно из потока MachineScheduler; AudioTrack получает
 * уже готовые PCM-массивы и не обращается к состоянию микросхем напрямую.
 */
class MegaDriveSoundSystem : Z80SoundDevice {

    val ym2612 = Ym2612()

    val psg = Sn76489()
    // Reusable room for up to 1024 stereo frames. The scheduler currently
    // advances audio at each sample timestamp to preserve CPU register writes;
    // larger buffers also allow tests/tools to render blocks without allocation.
    private val fmScratch = FloatArray(2048)
    private val psgScratch = FloatArray(1024)

    // Diagnostic counters are deliberately primitive and allocation-free in
    // the per-write hot path. They help tell a stopped sound CPU from a silent
    // or incorrectly mixed chip.
    private var ymAddressWrites = 0L
    private var ymDataWrites = 0L
    private var dacDataWrites = 0L
    private var dacEnableWrites = 0L
    private var keyOnWrites = 0L
    private var psgWrites = 0L
    private val lastYmAddress = IntArray(2)
    private val lastYmData = IntArray(2)
    private var lastPsgData = 0
    // Fixed-size register history: no per-write strings or objects on the audio hot path.
    private val ymTrace = Array(32) { IntArray(3) }
    private var ymTraceWriteIndex = 0
    private var ymTraceCount = 0
    private val psgTrace = IntArray(16)
    private var psgTraceWriteIndex = 0
    private var psgTraceCount = 0
    private var renderedFrames = 0L
    private var limiterHits = 0L
    private var peakBeforeLimiter = 0.0

    // DC blocker state for the final stereo mix; kept between PCM blocks.
    private var dcInputLeft = 0.0
    private var dcInputRight = 0.0
    private var dcOutputLeft = 0.0
    private var dcOutputRight = 0.0
    private val dcBlockerCoefficient = 0.997

    override fun readYm2612(port: Int): Int {
        return ym2612.readPort(port)
    }

    override fun writeYm2612(
        port: Int,
        value: Int
    ) {
        val p = port and 3
        val bank = if (p >= 2) 1 else 0
        if ((p and 1) == 0) {
            ymAddressWrites++
            lastYmAddress[bank] = value and 0xFF
        } else {
            ymDataWrites++
            lastYmData[bank] = value and 0xFF
            if (bank == 0) {
                when (lastYmAddress[bank]) {
                    0x28 -> keyOnWrites++
                    0x2A -> dacDataWrites++
                    0x2B -> dacEnableWrites++
                }
            }
            val trace = ymTrace[ymTraceWriteIndex]
            trace[0] = bank
            trace[1] = lastYmAddress[bank]
            trace[2] = value and 0xFF
            ymTraceWriteIndex = (ymTraceWriteIndex + 1) % ymTrace.size
            if (ymTraceCount < ymTrace.size) ymTraceCount++
        }
        ym2612.writePort(p, value)
    }

    override fun writePsg(value: Int) {
        psgWrites++
        lastPsgData = value and 0xFF
        psgTrace[psgTraceWriteIndex] = value and 0xFF
        psgTraceWriteIndex = (psgTraceWriteIndex + 1) % psgTrace.size
        if (psgTraceCount < psgTrace.size) psgTraceCount++
        psg.write(value)
    }

    /** Human-readable counters and signal levels for crash reports/audio debugging. */
    fun diagnostics(): String = buildString {
        append("YM writes: addr=$ymAddressWrites data=$ymDataWrites; ")
        append("KEY_ON=$keyOnWrites DAC data=$dacDataWrites enableWrites=$dacEnableWrites enabled=${ym2612.isDacEnabledForDiagnostics} ")
        append("value=0x%02X; ".format(ym2612.dacDataForDiagnostics))
        append("last YM addr=${lastYmAddress.joinToString { "0x%02X".format(it) }} ")
        append("data=${lastYmData.joinToString { "0x%02X".format(it) }}; ")
        append("PSG writes=$psgWrites last=0x%02X; ".format(lastPsgData))
        append("frames=$renderedFrames peak=${"%.3f".format(peakBeforeLimiter)} ")
        append("limiterHits=$limiterHits; YM status=${ym2612.readPort(0)}")
        appendLine()
        append("Последние YM-регистры: ")
        append("YM FM5 channel: ")
        append(ym2612.channelDiagnostics(4))
        appendLine()
        for (offset in 0 until ymTraceCount) {
            val index = (ymTraceWriteIndex - ymTraceCount + offset + ymTrace.size) % ymTrace.size
            val event = ymTrace[index]
            if (offset > 0) append(" | ")
            append("B${event[0]}:${"%02X".format(event[1])}=${"%02X".format(event[2])}")
        }
        appendLine()
        append("Последние PSG-записи: ")
        for (offset in 0 until psgTraceCount) {
            val index = (psgTraceWriteIndex - psgTraceCount + offset + psgTrace.size) % psgTrace.size
            if (offset > 0) append(' ')
            append("%02X".format(psgTrace[index]))
        }
    }

    @Synchronized
    override fun reset() {
        ym2612.reset()
        psg.reset()
        ymAddressWrites = 0L; ymDataWrites = 0L; dacDataWrites = 0L
        dacEnableWrites = 0L; keyOnWrites = 0L; psgWrites = 0L
        lastYmAddress.fill(0)
        lastYmData.fill(0)
        lastPsgData = 0
        ymTrace.forEach { it.fill(0) }
        ymTraceWriteIndex = 0; ymTraceCount = 0
        psgTrace.fill(0); psgTraceWriteIndex = 0; psgTraceCount = 0
        renderedFrames = 0L
        limiterHits = 0L
        peakBeforeLimiter = 0.0
        dcInputLeft = 0.0; dcInputRight = 0.0
        dcOutputLeft = 0.0; dcOutputRight = 0.0
    }

    /** Настраивает делители микросхем от общего тактового генератора NTSC/PAL. */
    fun configureForMasterClock(masterClockHz: Long) {
        require(masterClockHz > 0L)
        ym2612.setClockRate(masterClockHz.toDouble() / 7.0)
        psg.setClockRate(masterClockHz.toDouble() / 15.0)
    }

    /** Продвигает внутренние таймеры YM2612 на заданное число тактов микросхемы. */
    fun advanceClocks(clocks: Long) {
        require(clocks >= 0) { "Количество тактов не может быть отрицательным" }
        ym2612.advanceClocks(clocks)
    }

    /**
     * Смешивание FM и PSG в стереофонический PCM.
     */
    override fun renderPcm(frames: Int, sampleRate: Int): ShortArray {
        require(frames > 0)
        val output = ShortArray(frames * 2)
        renderPcmInto(output, 0, frames, sampleRate)
        return output
    }

    fun renderPcmInto(output: ShortArray, outputOffset: Int, frames: Int, sampleRate: Int) {
        require(frames >= 0 && sampleRate > 0 && outputOffset >= 0)
        require(outputOffset + frames * 2 <= output.size)
        require(frames * 2 <= fmScratch.size && frames <= psgScratch.size) {
            "Слишком большой PCM-блок для потокового микшера: $frames кадров"
        }
        if (frames == 0) return
        ym2612.renderInto(fmScratch, 0, frames, sampleRate)
        psg.renderInto(psgScratch, 0, frames, sampleRate)
        for (i in 0 until frames) {
            val fmIndex = i * 2
            val mixedLeft = fmScratch[fmIndex] * 0.78 + psgScratch[i] * 0.22
            val mixedRight = fmScratch[fmIndex + 1] * 0.78 + psgScratch[i] * 0.22

            // Remove small DC offsets introduced by DAC holds, then use a
            // soft-knee limiter instead of abrupt full-scale clipping.
            val left = mixedLeft - dcInputLeft + dcBlockerCoefficient * dcOutputLeft
            val right = mixedRight - dcInputRight + dcBlockerCoefficient * dcOutputRight
            dcInputLeft = mixedLeft; dcInputRight = mixedRight
            dcOutputLeft = left; dcOutputRight = right

            val peak = maxOf(kotlin.math.abs(left), kotlin.math.abs(right))
            if (peak > peakBeforeLimiter) peakBeforeLimiter = peak
            if (peak > 0.98) limiterHits++
            renderedFrames++

            val outIndex = outputOffset + fmIndex
            output[outIndex] = toPcm16(softLimit(left))
            output[outIndex + 1] = toPcm16(softLimit(right))
        }
    }

    private fun softLimit(value: Double): Float {
        val magnitude = kotlin.math.abs(value)
        val limited = if (magnitude <= 0.92) magnitude else 0.92 + (magnitude - 0.92) * 0.35
        return (if (value < 0.0) -limited else limited).coerceIn(-0.98, 0.98).toFloat()
    }

    private fun toPcm16(value: Float): Short =
        (value.coerceIn(-1f, 1f) * 32767f).toInt().toShort()


    @Synchronized
    fun saveState(): ByteArray = StateIO.encode(0x534E4431, version = 2) { out ->
        val ym = ym2612.saveState()
        val psgState = psg.saveState()
        out.writeInt(ym.size); out.write(ym)
        out.writeInt(psgState.size); out.write(psgState)
        out.writeDouble(dcInputLeft); out.writeDouble(dcInputRight)
        out.writeDouble(dcOutputLeft); out.writeDouble(dcOutputRight)
    }

    @Synchronized
    fun loadState(state: ByteArray) {
        require(state.size >= 8) { "Повреждён блок состояния звуковой подсистемы" }
        val parsed = StateIO.decodeCompatible(0x534E4431, state, 1, 2) { input, version ->
            val ymSize = input.readInt()
            require(ymSize in 1..1_000_000)
            val ym = ByteArray(ymSize).also(input::readFully)
            val psgSize = input.readInt()
            require(psgSize in 1..100_000)
            val psg = ByteArray(psgSize).also(input::readFully)
            val filter = if (version >= 2) DoubleArray(4) { input.readDouble() } else DoubleArray(4)
            require(filter.all { it.isFinite() && it in -2.0..2.0 })
            Triple(ym, psg, filter)
        }
        // Validate both child states on disposable devices before mutating live state.
        Ym2612().loadState(parsed.first)
        Sn76489().loadState(parsed.second)
        ym2612.loadState(parsed.first)
        psg.loadState(parsed.second)
        dcInputLeft = parsed.third[0]
        dcInputRight = parsed.third[1]
        dcOutputLeft = parsed.third[2]
        dcOutputRight = parsed.third[3]
    }

}

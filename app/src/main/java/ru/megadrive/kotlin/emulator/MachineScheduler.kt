package ru.megadrive.kotlin.emulator

enum class VideoStandard(val masterClock: Long, val totalLines: Int) {
    NTSC(53_693_175L, 262),
    PAL(53_203_424L, 313);

    companion object {
        /**
         * Выбор стандарта по региональному полю заголовка Mega Drive.
         * Первый символ регионального поля определяет приоритетный стандарт:
         * J/U — NTSC, E/P — PAL. Поэтому JUE остаётся NTSC, EUR — PAL.
         */
        fun fromCartridgeRegion(regionCode: String): VideoStandard {
            val code = regionCode.trim().uppercase()
            return when (code.firstOrNull()) {
                'J', 'U' -> NTSC
                'E', 'P' -> PAL
                else -> when {
                    'J' in code || 'U' in code -> NTSC
                    'E' in code || 'P' in code -> PAL
                    else -> NTSC
                }
            }
        }
    }
}

data class FrameResult(
    val frameNumber: Long,
    val pixels: IntArray,
    val pcm: ShortArray,
    val mainCpuCycles: Long,
    val soundCpuCycles: Long,
    val error: String?,
    val elapsedNanos: Long = 0L,
    /** Detailed phase timings are zero unless MachineScheduler profiling is explicitly enabled. */
    val cpuNanos: Long = 0L,
    val audioNanos: Long = 0L,
    val videoNanos: Long = 0L,
    /** Non-fatal warning from the independent sound CPU; the main game keeps running. */
    val warning: String? = null
)

/** Общая шкала времени. Исполнение инструкций целиком означает, что синхронизация пока не cycle-exact. */
class MachineScheduler(
    private val machine: MegaDriveMachine,
    private val standard: VideoStandard = VideoStandard.NTSC,
    private val sampleRate: Int = 44100,
    /** Per-sample nanoTime profiling is expensive; enable only for diagnostics. */
    private val collectDetailedTimings: Boolean = false
) {
    companion object { const val MASTER_CLOCKS_PER_LINE = 3420L }

    private var mainCyclesElapsed = 0L
    private var z80CyclesElapsed = 0L
    private var audioRemainder = 0L
    private var soundClockRemainder = 0L
    var frameNumber = 0L
        private set
    /** Fatal errors of the main 68000 stop the emulated game. */
    private var lastError: String? = null
    /** Z80 is a separate sound CPU: its unsupported opcode must not freeze the 68000 game. */
    private var soundCpuError: String? = null
    private val frameMasterClocks = MASTER_CLOCKS_PER_LINE * standard.totalLines
    private val framePixelBuffer = IntArray(machine.video.width * machine.video.height)
    private val framePcmBuffer = ShortArray(
        ((((sampleRate.toLong() * frameMasterClocks) / standard.masterClock) + 8L).toInt()) * 2
    )

    init {
        require(sampleRate > 0)
        machine.sound.configureForMasterClock(standard.masterClock)
    }

    @Synchronized
    fun reset() {
        mainCyclesElapsed = 0; z80CyclesElapsed = 0; audioRemainder = 0
        soundClockRemainder = 0
        frameNumber = 0
        lastError = null
        soundCpuError = null
    }

    @Synchronized
    fun runFrame(): FrameResult {
        check(machine.cartridge != null) { "Сначала загрузите образ игры" }
        val frameStartedAt = System.nanoTime()
        var cpuNanos = 0L
        var audioNanos = 0L
        var videoNanos = 0L
        var pcmOffset = 0
        val startMasterClock = frameNumber * frameMasterClocks
        val activeLines = machine.video.height
        lastError = null

        // Sound timers and PCM share the master-clock timeline. Render each
        // PCM sample at its own timestamp so fast YM2612 DAC writes performed
        // by the Z80 are not collapsed into one value per complete scanline.
        var soundAdvancedMasterClocks = 0L
        fun advanceSoundTo(frameClock: Long) {
            val delta = frameClock - soundAdvancedMasterClocks
            if (delta <= 0L) return
            soundClockRemainder += delta
            val chipClocks = soundClockRemainder / 7L
            soundClockRemainder %= 7L
            if (chipClocks > 0L) machine.sound.advanceClocks(chipClocks)
            soundAdvancedMasterClocks = frameClock
        }

        fun runMainCpuUntil(targetClock: Long, lineStart: Long): Long {
            // Calling nanoTime for every 44.1 kHz sample caused tens of
            // thousands of timer reads per emulated frame. Keep it opt-in.
            val startedAt = if (collectDetailedTimings) System.nanoTime() else 0L
            while (mainCyclesElapsed * 7L < targetClock) {
                val beamClocks = mainCyclesElapsed * 7L - lineStart
                machine.video.updateHorizontalPosition(beamClocks)
                val cycles = executeMainCpu()
                mainCyclesElapsed += cycles.toLong().coerceAtLeast(1L)
                // Keep the sound CPU behind the current event deadline. A
                // 68000 instruction may cross the deadline by a few clocks;
                // allowing Z80 to run to that overshot timestamp would apply
                // future DAC/FM writes before the PCM sample at this deadline.
                advanceZ80(minOf(mainCyclesElapsed * 7L, targetClock))
                if (machine.cpu.haltedOnUnsupported || machine.cpu.stopped) {
                    mainCyclesElapsed = (targetClock + 6L) / 7L
                    break
                }
            }
            if (mainCyclesElapsed * 7L < targetClock) {
                mainCyclesElapsed = (targetClock + 6L) / 7L
            }
            advanceZ80(targetClock)
            return if (collectDetailedTimings) System.nanoTime() - startedAt else 0L
        }

        for (line in 0 until standard.totalLines) {
            val lineStart = startMasterClock + line * MASTER_CLOCKS_PER_LINE
            val lineTarget = lineStart + MASTER_CLOCKS_PER_LINE
            var audioCursor = lineStart
            var audioPhase = audioRemainder

            // Rational phase accumulator: sampleRate samples per masterClock
            // ticks. Ceil places each sample at the first integer master tick
            // at or after its ideal timestamp, avoiding long-term drift.
            while (true) {
                val clocksToSample =
                    (standard.masterClock - audioPhase + sampleRate - 1L) / sampleRate
                val sampleClock = audioCursor + clocksToSample
                if (sampleClock > lineTarget) break

                cpuNanos += runMainCpuUntil(sampleClock, lineStart)

                val audioStartedAt = if (collectDetailedTimings) System.nanoTime() else 0L
                advanceSoundTo(sampleClock - startMasterClock)
                if (pcmOffset + 2 <= framePcmBuffer.size) {
                    machine.sound.renderPcmInto(framePcmBuffer, pcmOffset, 1, sampleRate)
                    pcmOffset += 2
                }
                if (collectDetailedTimings) audioNanos += System.nanoTime() - audioStartedAt

                audioPhase += sampleRate.toLong() * clocksToSample - standard.masterClock
                audioCursor = sampleClock
            }

            // Finish the CPU interval to the scanline boundary. Any remaining
            // audio phase is carried to the next line without losing samples.
            cpuNanos += runMainCpuUntil(lineTarget, lineStart)
            audioPhase += sampleRate.toLong() * (lineTarget - audioCursor)
            audioRemainder = audioPhase
            advanceSoundTo(lineTarget - startMasterClock)

            val videoStartedAt = if (collectDetailedTimings) System.nanoTime() else 0L
            machine.video.advanceScanline(line, standard.totalLines, activeLines)

            // VDP outputs: H-INT -> level 4; V-INT -> level 6.
            val vblankEvent = machine.video.consumeVBlankEvent()
            // The VDP has a separate VBlank interrupt output for the Z80.
            // Register 1 bit 5 controls the 68000 V-INT request; using it as
            // a gate here incorrectly suppresses the sound driver's VBlank
            // updates in games that mask the 68000 interrupt.
            if (vblankEvent) machine.requestZ80Interrupt()
            val horizontalEvent = machine.video.consumeHorizontalInterrupt()
            // VINT remains pending while SR masks level 6. A one-shot edge was
            // losing the interrupt if game startup enabled it after VBlank began.
            val interruptLevel = when {
                machine.video.isVerticalInterruptPending() -> 6
                horizontalEvent && (machine.video.registers[0] and 0x10) != 0 -> 4
                else -> 0
            }
            if (interruptLevel != 0) {
                val interruptCycles = machine.cpu.acceptInterrupt(interruptLevel)
                if (interruptCycles > 0) {
                    if (interruptLevel == 6) machine.video.acknowledgeVerticalInterrupt()
                    mainCyclesElapsed += interruptCycles.toLong()
                    advanceZ80(mainCyclesElapsed * 7L)
                }
            }
            if (collectDetailedTimings) videoNanos += System.nanoTime() - videoStartedAt
        }

        val renderStartedAt = if (collectDetailedTimings) System.nanoTime() else 0L
        val pixels = machine.video.renderFrame(framePixelBuffer)
        if (collectDetailedTimings) videoNanos += System.nanoTime() - renderStartedAt
        val pcm = framePcmBuffer.copyOf(pcmOffset)
        frameNumber++
        val elapsed = System.nanoTime() - frameStartedAt
        return FrameResult(
            frameNumber, pixels, pcm, mainCyclesElapsed, z80CyclesElapsed, lastError,
            elapsedNanos = elapsed, cpuNanos = cpuNanos, audioNanos = audioNanos,
            videoNanos = videoNanos, warning = soundCpuError
        )
    }

    private fun executeMainCpu(): Int {
        if (machine.cpu.haltedOnUnsupported) {
            lastError = machine.cpu.lastError ?: "Процессор Motorola 68000 остановлен на неподдерживаемой команде"
            return 4
        }
        // STOP is a legal 68000 instruction. It suspends CPU execution until
        // an accepted interrupt; it is not an emulator fault and must not end
        // the frame or freeze the game after a transition/boss sequence.
        if (machine.cpu.stopped) return 4
        return try { machine.cpu.step() } catch (error: Exception) {
            lastError = error.message ?: "Ошибка процессора Motorola 68000"
            4
        }
    }

    private fun advanceZ80(masterClock: Long) {
        machine.synchronizeZ80ResetLine()
        val targetCycles = masterClock / 15L
        val required = targetCycles - z80CyclesElapsed
        if (required <= 0) return
        if (machine.z80Cpu.haltedOnUnsupported) {
            soundCpuError = machine.z80Cpu.lastError ?: "Процессор Z80 остановлен на неподдерживаемой команде"
            z80CyclesElapsed = targetCycles
            return
        }
        if (!machine.bus.canRunZ80()) { z80CyclesElapsed = targetCycles; return }
        val budget = required.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val executed = try { machine.z80Cpu.runCycles(budget) } catch (error: Exception) {
            soundCpuError = error.message ?: "Ошибка процессора Z80"
            0
        }
        if (executed > 0) z80CyclesElapsed += executed.toLong() else z80CyclesElapsed = targetCycles
    }

    fun getFrameRate(): Double = standard.masterClock.toDouble() / frameMasterClocks.toDouble()

    fun getVideoStandard(): VideoStandard = standard

    fun getAudioSampleRate(): Int = sampleRate

    @Synchronized
    fun saveState(): ByteArray = StateIO.encode(0x53434831, version = 2) { out ->
        out.writeLong(mainCyclesElapsed); out.writeLong(z80CyclesElapsed)
        out.writeLong(audioRemainder); out.writeLong(soundClockRemainder); out.writeLong(frameNumber)
        out.writeBoolean(lastError != null); if (lastError != null) out.writeUTF(lastError!!)
        out.writeInt(standard.ordinal); out.writeInt(sampleRate)
    }

    @Synchronized
    fun loadState(state: ByteArray) {
        val parsed = StateIO.decode(state, 0x53434831, version = 2) { input ->
            val main = input.readLong(); val z80 = input.readLong(); val audio = input.readLong(); val soundClock = input.readLong(); val frame = input.readLong()
            val error = if (input.readBoolean()) input.readUTF() else null
            val standardOrdinal = input.readInt(); val rate = input.readInt()
            require(main >= 0 && z80 >= 0 && audio in 0 until standard.masterClock && soundClock in 0..6 && frame >= 0)
            // audioRemainder is a fractional master-clock phase, not a count
            // of output samples. A save made at 44.1 kHz can therefore resume
            // on a 48 kHz Android sink without shifting CPU/chip timing.
            require(standardOrdinal == standard.ordinal) { "Состояние планировщика несовместимо с видеостандартом" }
            require(rate in 8_000..192_000) { "Некорректная частота аудио в сохранении" }
            SchedulerState(main, z80, audio, soundClock, frame, error)
        }
        mainCyclesElapsed = parsed.main; z80CyclesElapsed = parsed.z80
        audioRemainder = parsed.audio; soundClockRemainder = parsed.soundClock
        frameNumber = parsed.frame
        lastError = parsed.error
        soundCpuError = null
    }

    private data class SchedulerState(val main: Long, val z80: Long, val audio: Long, val soundClock: Long, val frame: Long, val error: String?)
}

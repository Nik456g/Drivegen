package ru.megadrive.kotlin.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Потоковый аудиовывод Mega Drive.
 *
 * PCM генерируется MachineScheduler,
 * а AudioTrack отвечает только за воспроизведение.
 */
class AndroidAudioOutput(
    private val sampleRate: Int = 44100,
    private val onError: ((String) -> Unit)? = null
) {

    private val running = AtomicBoolean(false)

    // A short bounded queue limits latency. Producers wait off the UI thread
    // rather than throwing away a complete PCM frame and creating a click.
    private val queue = ArrayBlockingQueue<ShortArray>(8)
    // Four 60 Hz PCM blocks provide about 67 ms of startup/jitter headroom.
    // The AudioTrack capacity is deliberately larger than this prebuffer.
    private val prebufferBlocks = 4
    private val trackBufferDurationMs = 120

    @Volatile
    private var track: AudioTrack? = null

    private var worker: Thread? = null
    @Volatile private var audioThreadPriorityApplied: Boolean = false
    @Volatile private var enqueuedBlocks: Long = 0L

    @Volatile private var writtenShorts: Long = 0L
    @Volatile private var droppedBuffers: Long = 0L
    @Volatile private var producerWaits: Long = 0L
    @Volatile private var producerWaitNanos: Long = 0L
    @Volatile private var lastUnderruns: Int = 0
    @Volatile private var lastError: String? = null
    @Volatile private var outputVolume: Float = 0.85f

    fun start() {

        if (running.get()) return

        val minimumBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        check(minimumBuffer > 0) {
            "Неподдерживаемый формат звукового вывода"
        }

        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(
                AudioFormat.CHANNEL_OUT_STEREO
            )
            .setEncoding(
                AudioFormat.ENCODING_PCM_16BIT
            )
            .build()

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(
                AudioAttributes.CONTENT_TYPE_MUSIC
            )
            .build()

        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            // Use the low-latency mixer path with enough hardware headroom to
            // survive short scheduling jitter on the emulation worker.
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(
                maxOf(minimumBuffer * 3, sampleRate * 4 * trackBufferDurationMs / 1000)
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        check(
            audioTrack.state == AudioTrack.STATE_INITIALIZED
        ) {
            audioTrack.release()
            "Не удалось запустить звуковой вывод"
        }

        track = audioTrack
        queue.clear()
        writtenShorts = 0L
        droppedBuffers = 0L
        producerWaits = 0L
        producerWaitNanos = 0L
        lastUnderruns = 0
        lastError = null
        audioThreadPriorityApplied = false
        enqueuedBlocks = 0L

        // AudioTrack defaults to unity gain, but set it explicitly so a stale
        // platform volume configuration cannot silently attenuate the emulator.
        audioTrack.setVolume(outputVolume)
        running.set(true)

        worker = Thread(
            { playbackLoop(audioTrack) },
            "MegaDrive-AudioOutput"
        ).apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
    }

    /**
     * Передача готового стереофонического PCM.
     *
     * Формат:
     * L, R, L, R...
     */
    fun enqueue(samples: ShortArray) {

        if (!running.get() || samples.isEmpty()) {
            return
        }

        // Never drop a whole frame silently: that is heard as a click or a
        // missing transient. This method is called from Dispatchers.Default,
        // never from the Compose/UI thread, so bounded back-pressure is safe.
        val startedAt = System.nanoTime()
        var waited = false
        try {
            while (running.get()) {
                if (queue.offer(samples, 10, TimeUnit.MILLISECONDS)) {
                    enqueuedBlocks++
                    if (waited) {
                        producerWaits++
                        producerWaitNanos += System.nanoTime() - startedAt
                    }
                    return
                }
                waited = true
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (waited) {
            producerWaits++
            producerWaitNanos += System.nanoTime() - startedAt
        }
    }

    private fun playbackLoop(audioTrack: AudioTrack) {
        try {
            // Java Thread.NORM_PRIORITY+2 does not map to Android's audio
            // scheduling class. Use the platform audio priority for this
            // dedicated blocking AudioTrack producer thread.
            audioThreadPriorityApplied = runCatching {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                true
            }.getOrDefault(false)
            // AudioTrack must not start on an empty hardware buffer. Prime it
            // with four emulated frames first; this creates a short reserve
            // for occasional scheduling jitter without excessive latency.
            val initial = ArrayList<ShortArray>(prebufferBlocks)
            while (running.get() && initial.size < prebufferBlocks) {
                val block = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                initial.add(block)
            }
            if (!running.get()) return
            initial.forEach { writeFully(audioTrack, it) }
            if (!running.get()) return
            audioTrack.play()

            while (running.get()) {
                val samples = queue.poll(20, TimeUnit.MILLISECONDS) ?: continue
                writeFully(audioTrack, samples)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            val message = error.message ?: error.javaClass.simpleName
            lastError = message
            running.set(false)
            runCatching { onError?.invoke(message) }
        }
    }

    private fun writeFully(audioTrack: AudioTrack, samples: ShortArray) {
        var offset = 0
        while (offset < samples.size && running.get()) {
            val written = audioTrack.write(
                samples,
                offset,
                samples.size - offset,
                AudioTrack.WRITE_BLOCKING
            )
            if (written < 0) throw IllegalStateException("Ошибка записи звуковых данных: $written")
            if (written == 0) break
            offset += written
            writtenShorts += written.toLong()
            if (android.os.Build.VERSION.SDK_INT >= 24) {
                lastUnderruns = runCatching { audioTrack.underrunCount }.getOrDefault(lastUnderruns)
            }
        }
    }

    fun stop() {
        // Очистка выполняется даже если рабочий поток уже остановился из-за ошибки.
        running.set(false)
        queue.clear()
        worker?.interrupt()

        try {
            track?.pause()
            track?.flush()
            track?.stop()
        } catch (_: Exception) {
        }

        try {
            worker?.join(500)
        } catch (_: InterruptedException) {
        }

        try {
            track?.release()
        } catch (_: Exception) {
        }

        worker = null
        track = null
    }

    fun setVolume(volume: Float) {
        outputVolume = volume.coerceIn(0f, 1f)
        runCatching { track?.setVolume(outputVolume) }
    }

    fun isRunning(): Boolean = running.get()

    /** Компактные счётчики для игрового экрана с включённым FPS. */
    fun compactDiagnostics(): String {
        refreshUnderrunCount()
        val queuedShorts = queue.sumOf { it.size.toLong() }
        val queuedMs = queuedShorts * 1000L / (sampleRate.toLong() * 2L)
        return "Audio: ${sampleRate} Hz · underrun $lastUnderruns · очередь ${queue.size}/8 (${queuedMs} мс) · prebuffer $prebufferBlocks · буфер ${trackBufferDurationMs} мс · audio-priority ${if (audioThreadPriorityApplied) "да" else "нет"} · ожиданий $producerWaits · пропусков $droppedBuffers"
    }

    private fun refreshUnderrunCount() {
        if (android.os.Build.VERSION.SDK_INT >= 24) {
            val current = track
            if (current != null) {
                lastUnderruns = runCatching { current.underrunCount }.getOrDefault(lastUnderruns)
            }
        }
    }

    /** Полная диагностика для копирования при поиске проблем со звуком. */
    fun diagnostics(): String {
        refreshUnderrunCount()
        val activeTrack = track
        val trackState = activeTrack?.let { current ->
            when (current.state) {
                AudioTrack.STATE_INITIALIZED -> "инициализирован"
                AudioTrack.STATE_UNINITIALIZED -> "не инициализирован"
                else -> "состояние ${current.state}"
            }
        } ?: "не создан"
        val playState = activeTrack?.let { current ->
            when (current.playState) {
                AudioTrack.PLAYSTATE_PLAYING -> "воспроизводит"
                AudioTrack.PLAYSTATE_PAUSED -> "пауза"
                AudioTrack.PLAYSTATE_STOPPED -> "остановлен"
                else -> "режим ${current.playState}"
            }
        } ?: "нет потока"
        val error = lastError?.let { ", ошибка: $it" } ?: ""
        val waitMs = producerWaitNanos / 1_000_000L
        val queuedShorts = queue.sumOf { it.size.toLong() }
        val queuedMs = queuedShorts * 1000L / (sampleRate.toLong() * 2L)
        return "AudioTrack: $trackState, $playState; частота $sampleRate Hz; записано $writtenShorts значений PCM, блоков поставлено $enqueuedBlocks, очередь ${queue.size}/8 (${queuedMs} мс), prebuffer $prebufferBlocks, буфер ${trackBufferDurationMs} мс, Android audio priority=$audioThreadPriorityApplied, пропущено буферов $droppedBuffers, underrun $lastUnderruns, ожиданий очереди $producerWaits (${waitMs} мс)$error"
    }
}

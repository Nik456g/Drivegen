package ru.megadrive.kotlin

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import android.content.Context
import java.io.File
import ru.megadrive.kotlin.emulator.SaveStateManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.megadrive.kotlin.emulator.FrameResult
import ru.megadrive.kotlin.emulator.MachineScheduler
import ru.megadrive.kotlin.emulator.MegaDriveMachine
import ru.megadrive.kotlin.emulator.NetplayFrameSynchronizer
import ru.megadrive.kotlin.emulator.UdpNetplayHost
import ru.megadrive.kotlin.emulator.UdpNetplayClient
import ru.megadrive.kotlin.emulator.UdpNetplayPeer
import ru.megadrive.kotlin.emulator.VideoStandard
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/** Навигационные разделы приложения. */
enum class AppScreen { LIBRARY, PLAYER, GAME_MENU, SAVES, DIAGNOSTICS, SETTINGS, AUDIO_SETTINGS, DISPLAY_SETTINGS, CONTROLS_SETTINGS, NETWORK_SETTINGS }

/**
 * Сеанс эмулятора хранится во ViewModel, а не в Activity/Composable.
 * Поэтому поворот экрана пересоздаёт интерфейс, но не процессоры, память,
 * VDP, звуковые микросхемы и временную шкалу MachineScheduler.
 */
class EmulatorSessionViewModel : ViewModel() {
    // Long-lived service scope: Wi-Fi negotiation must survive Activity/Compose recreation.
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var netplayJob: Job? = null
    private var activeHost: UdpNetplayHost? = null
    private var activePeer: UdpNetplayPeer? = null
    private var netplaySynchronizer: NetplayFrameSynchronizer? = null
    @Volatile private var cancelClientConnect = false

    /** Launches file/library tasks in a ViewModel-owned scope that survives Activity recreation. */
    fun launchSessionTask(block: suspend CoroutineScope.() -> Unit): Job = serviceScope.launch(block = block)

    var netplayStatus by mutableStateOf("Отключено")
        private set
    var netplayConnected by mutableStateOf(false)
        private set
    var netplayWaiting by mutableStateOf(false)
        private set
    var machine by mutableStateOf<MegaDriveMachine?>(null)
        private set
    var scheduler by mutableStateOf<MachineScheduler?>(null)
        private set
    var gameName by mutableStateOf("Игра не выбрана")
        private set
    var gameUri by mutableStateOf<String?>(null)
        private set

    var screen by mutableStateOf(AppScreen.LIBRARY)
        private set
    var screenBeforeSettings by mutableStateOf(AppScreen.LIBRARY)
        private set
    var isRunning by mutableStateOf(false)
        private set
    var isStopping by mutableStateOf(false)
        private set
    /** Changes whenever a playback coroutine must be recreated, including reset. */
    var playbackGeneration by mutableLongStateOf(0L)
        private set
    private var restartAfterPlaybackStops = false
    private var resumeAfterPlaybackStops = false
    private var resumeAfterDeviceUnlock = false
    private var lifecycleSaveJob: Job? = null
    var soundWarning by mutableStateOf<String?>(null)
        private set
    var soundWarningDialogVisible by mutableStateOf(false)
        private set
    var faultMessage by mutableStateOf<String?>(null)
        private set
    var faultReport by mutableStateOf("")
        private set
    var errorDialogVisible by mutableStateOf(false)
        private set
    var audioDiagnostics by mutableStateOf("Аудиовывод: ожидание запуска")
        private set
    var status by mutableStateOf("Добавьте игру в библиотеку.")

    var frameNumber by mutableLongStateOf(0L)
        private set
    var framesPerSecond by mutableIntStateOf(0)
        private set
    var frameTimeMs by mutableStateOf(0.0)
        private set
    var slowFrameCount by mutableLongStateOf(0L)
        private set
    var worstFrameTimeMs by mutableStateOf(0.0)
        private set
    var lastFramePixels: IntArray? = null
        private set
    var cpuDescription by mutableStateOf("")
        private set

    var buttons by mutableIntStateOf(0)
        private set

    fun installGame(loaded: MegaDriveMachine, name: String, uri: String, sampleRate: Int = 44100) {
        machine = loaded
        gameName = name
        gameUri = uri
        val standard = loaded.cartridge?.preferredVideoStandard ?: VideoStandard.NTSC
        scheduler = MachineScheduler(loaded, standard, sampleRate)
        frameNumber = 0L
        framesPerSecond = 0
        frameTimeMs = 0.0
        slowFrameCount = 0L
        worstFrameTimeMs = 0.0
        lastFramePixels = loaded.video.renderFrame()
        cpuDescription = loaded.cpu.debugState()
        buttons = 0
        soundWarning = null
        soundWarningDialogVisible = false
        faultMessage = null
        faultReport = ""
        errorDialogVisible = false
        audioDiagnostics = "Аудиовывод: ожидание запуска"
        status = loaded.cartridgeSummary()
        screen = AppScreen.PLAYER
        isStopping = false
        restartAfterPlaybackStops = false
        resumeAfterPlaybackStops = false
        playbackGeneration++
        isRunning = true
    }

    /** Opens the separate in-game menu after stopping the current frame/audio loop. */
    fun openGameMenu() {
        if (machine == null) { screen = AppScreen.LIBRARY; return }
        if (screen == AppScreen.PLAYER) pause()
        screen = AppScreen.GAME_MENU
    }

    fun openSaveStates() {
        if (screen == AppScreen.PLAYER) pause()
        screen = AppScreen.SAVES
    }

    fun openDiagnostics() {
        if (screen == AppScreen.PLAYER) pause()
        screen = AppScreen.DIAGNOSTICS
    }

    fun returnToGameMenu() {
        screen = if (machine != null) AppScreen.GAME_MENU else AppScreen.LIBRARY
    }

    fun returnToPlayer() {
        if (machine != null && scheduler != null) {
            screen = AppScreen.PLAYER
            resume()
        } else {
            screen = AppScreen.LIBRARY
        }
    }

    fun showSettings() {
        screenBeforeSettings = screen
        if (screen == AppScreen.PLAYER) pause()
        screen = AppScreen.SETTINGS
    }

    fun openAudioSettings() { screen = AppScreen.AUDIO_SETTINGS }
    fun openDisplaySettings() { screen = AppScreen.DISPLAY_SETTINGS }
    fun openControlsSettings() { screen = AppScreen.CONTROLS_SETTINGS }
    fun openNetworkSettings() { screen = AppScreen.NETWORK_SETTINGS }
    fun returnToSettingsHub() { screen = AppScreen.SETTINGS }

    fun closeSettings() {
        screen = screenBeforeSettings
        // Settings temporarily stop the emulation. Returning to the player
        // restores the same session automatically; START remains a game input.
        if (screen == AppScreen.PLAYER && machine != null && scheduler != null) {
            resume()
        } else {
            isRunning = false
        }
    }

    fun returnToLibrary() {
        pause()
        buttons = 0
        screen = AppScreen.LIBRARY
    }

    fun openPlayerAndResume() {
        if (machine != null && scheduler != null) {
            screen = AppScreen.PLAYER
            buttons = 0
            resume()
        }
    }

    fun resume() {
        if (machine == null || scheduler == null) return
        screen = AppScreen.PLAYER
        buttons = 0
        if (isStopping) {
            // Do not start a second frame loop while the previous one is
            // finishing a synchronous runFrame() call on Dispatchers.Default.
            resumeAfterPlaybackStops = true
            isRunning = false
            status = "Возобновление игры…"
            return
        }
        beginPlayback()
    }

    private fun beginPlayback() {
        isStopping = false
        restartAfterPlaybackStops = false
        resumeAfterPlaybackStops = false
        playbackGeneration++
        isRunning = true
        status = "Игра запущена"
    }

    /** Stop emulation when the display locks, then atomically snapshot the exact machine state. */
    fun pauseForDeviceSleep(context: Context) {
        val wasPlaying = isRunning || isStopping
        if (!wasPlaying || machine == null || scheduler == null) return
        resumeAfterDeviceUnlock = true
        pause()
        lifecycleSaveJob?.cancel()
        lifecycleSaveJob = serviceScope.launch {
            awaitPlaybackStop()
            val activeMachine = machine ?: return@launch
            val activeScheduler = scheduler ?: return@launch
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    SaveStateManager(File(context.filesDir, "mega_drive_auto_saves"))
                        .saveMachine(0, activeMachine, activeScheduler)
                }
            }
            status = result.fold(
                { "Пауза · автосохранение: кадр ${activeScheduler.frameNumber}" },
                { "Пауза · ошибка автосохранения: ${it.message ?: it.javaClass.simpleName}" }
            )
        }
    }

    /** Resume only if playback was active before the screen was locked. */
    fun resumeAfterDeviceWake() {
        if (!resumeAfterDeviceUnlock) return
        resumeAfterDeviceUnlock = false
        serviceScope.launch {
            lifecycleSaveJob?.join()
            if (machine != null && scheduler != null && screen == AppScreen.PLAYER &&
                !errorDialogVisible && !soundWarningDialogVisible) {
                resume()
            }
        }
    }

    fun pause() {
        if (isRunning) {
            isStopping = true
            playbackGeneration++
        }
        isRunning = false
        buttons = 0
        status = "Пауза"
    }

    /**
     * Called from the playback effect's finally block after runFrame/audio
     * have actually stopped. A pending reset is performed only at this point,
     * avoiding concurrent mutation of CPU/VDP state while a frame is running.
     */
    fun markPlaybackStopped() {
        isStopping = false
        when {
            restartAfterPlaybackStops -> performResetAndResume()
            resumeAfterPlaybackStops -> beginPlayback()
        }
    }

    /** Reset the current ROM and automatically continue without a Play tap. */
    fun restartGame() {
        if (machine == null || scheduler == null) return
        buttons = 0
        if (isRunning || isStopping) {
            restartAfterPlaybackStops = true
            isStopping = true
            isRunning = false
            playbackGeneration++
            status = "Перезапуск игры…"
        } else {
            performResetAndResume()
        }
    }

    private fun performResetAndResume() {
        val active = machine ?: return
        val activeScheduler = scheduler ?: return
        active.reset()
        activeScheduler.reset()
        frameNumber = 0L
        framesPerSecond = 0
        frameTimeMs = 0.0
        buttons = 0
        soundWarning = null
        soundWarningDialogVisible = false
        faultMessage = null
        faultReport = ""
        errorDialogVisible = false
        audioDiagnostics = "Аудиовывод: перезапуск"
        lastFramePixels = active.video.renderFrame()
        cpuDescription = active.cpu.debugState()
        restartAfterPlaybackStops = false
        resumeAfterPlaybackStops = false
        isStopping = false
        screen = AppScreen.PLAYER
        status = "Игра перезапущена"
        playbackGeneration++
        isRunning = true
    }

    /** Run one emulated frame, optionally exchanging both players' input over local Wi-Fi. */
    fun runFrame(localButtons: Int): FrameResult {
        val synchronizer = netplaySynchronizer
        if (synchronizer != null) return synchronizer.runFrame(localButtons)
        machine?.setControllerButtons(0, localButtons)
        return scheduler?.runFrame() ?: error("Планировщик эмулятора не создан")
    }

    /** Host mode: the first phone normally has its Wi-Fi hotspot enabled. */
    fun startNetplayHost() {
        val activeMachine = machine ?: run { netplayStatus = "Сначала открой игру"; return }
        val activeScheduler = scheduler ?: run { netplayStatus = "Планировщик игры не готов"; return }
        val rom = activeMachine.cartridge?.rom?.copyOf() ?: run { netplayStatus = "ROM не загружен"; return }
        cancelNetplayAttempt()
        disconnectPeerOnly()
        val resumeAfterConnect = isRunning || screen == AppScreen.PLAYER
        stopPlaybackForNetplay()
        val host = UdpNetplayHost()
        activeHost = host
        netplayWaiting = true
        netplayConnected = false
        netplayStatus = "Запуск комнаты на UDP-порту ${UdpNetplayHost.DEFAULT_PORT}…"
        netplayJob = serviceScope.launch {
            try {
                withContext(Dispatchers.IO) { host.bind() }
                netplayStatus = "Ожидание второго телефона на порту ${host.localPort}"
                val peer = withContext(Dispatchers.IO) { host.acceptClient(rom, timeoutMs = 60_000) }
                activeHost = null // the peer now owns this socket
                awaitPlaybackStop()
                attachNetplayPeer(activeMachine, activeScheduler, peer, "Ведущий · игрок 1")
            } catch (cancelled: CancellationException) {
                host.close()
                if (activeHost === host) activeHost = null
                throw cancelled
            } catch (error: Exception) {
                host.close()
                if (activeHost === host) activeHost = null
                netplayWaiting = false
                netplayStatus = "Не удалось создать комнату: ${error.message ?: error.javaClass.simpleName}"
                if (resumeAfterConnect && screen == AppScreen.PLAYER && machine != null) resumeAfterNetplayFailure()
            }
        }
    }

    /** Client mode: enter the hotspot phone's IPv4 address shown in its Wi-Fi dialog. */
    fun startNetplayClient(hostAddress: String) {
        val address = hostAddress.trim()
        if (address.isBlank()) { netplayStatus = "Введи IP-адрес ведущего телефона"; return }
        val activeMachine = machine ?: run { netplayStatus = "Сначала открой игру"; return }
        val activeScheduler = scheduler ?: run { netplayStatus = "Планировщик игры не готов"; return }
        val rom = activeMachine.cartridge?.rom?.copyOf() ?: run { netplayStatus = "ROM не загружен"; return }
        cancelNetplayAttempt()
        disconnectPeerOnly()
        val resumeAfterConnect = isRunning || screen == AppScreen.PLAYER
        stopPlaybackForNetplay()
        cancelClientConnect = false
        netplayWaiting = true
        netplayConnected = false
        netplayStatus = "Подключение к $address…"
        netplayJob = serviceScope.launch {
            try {
                val peer = withContext(Dispatchers.IO) {
                    UdpNetplayClient.connect(
                        hostAddress = address,
                        rom = rom,
                        timeoutMs = 60_000,
                        shouldContinue = { !cancelClientConnect }
                    )
                }
                awaitPlaybackStop()
                attachNetplayPeer(
                    activeMachine,
                    activeScheduler,
                    peer,
                    "Клиент · игрок 2"
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                netplayWaiting = false
                netplayStatus = "Не удалось подключиться: ${error.message ?: error.javaClass.simpleName}"
                if (resumeAfterConnect && screen == AppScreen.PLAYER && machine != null) resumeAfterNetplayFailure()
            }
        }
    }

    fun stopNetplay() {
        val wasConnected = activePeer != null
        val shouldResume = (isRunning || screen == AppScreen.PLAYER) && machine != null
        stopPlaybackForNetplay()
        cancelClientConnect = true
        cancelNetplayAttempt()
        activeHost?.close()
        activeHost = null
        activePeer?.close() // unblocks a frame waiting for remote input
        activePeer = null
        netplaySynchronizer = null
        netplayConnected = false
        netplayWaiting = false
        netplayStatus = if (wasConnected) "Сетевой сеанс завершён" else "Подключение отменено"
        serviceScope.launch {
            awaitPlaybackStop()
            if (shouldResume && screen == AppScreen.PLAYER) beginPlayback()
        }
    }

    fun localNetworkAddresses(): List<String> = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .flatMap { network -> Collections.list(network.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .map { it.hostAddress }
            .distinct()
            .sortedWith(compareBy<String>({ if (it.startsWith("192.168.") || it.startsWith("10.")) 0 else 1 }, { it }))
    }.getOrDefault(emptyList())

    private fun stopPlaybackForNetplay() {
        if (isRunning || isStopping) {
            isRunning = false
            isStopping = true
            buttons = 0
            playbackGeneration++
        }
    }

    private suspend fun awaitPlaybackStop() {
        while (isStopping) delay(8)
    }

    private fun attachNetplayPeer(
        activeMachine: MegaDriveMachine,
        activeScheduler: MachineScheduler,
        peer: UdpNetplayPeer,
        role: String
    ) {
        activeMachine.reset()
        activeScheduler.reset()
        activePeer = peer
        netplaySynchronizer = NetplayFrameSynchronizer(activeMachine, activeScheduler, peer)
        netplayWaiting = false
        netplayConnected = true
        netplayStatus = "Подключено: $role · ROM совпадает"
        screen = AppScreen.PLAYER
        beginPlayback()
    }

    private fun resumeAfterNetplayFailure() {
        if (machine != null && scheduler != null) {
            screen = AppScreen.PLAYER
            beginPlayback()
        }
    }

    private fun cancelNetplayAttempt() {
        netplayJob?.cancel()
        netplayJob = null
    }

    private fun disconnectPeerOnly() {
        activePeer?.close()
        activePeer = null
        netplaySynchronizer = null
        netplayConnected = false
    }

    fun setButton(mask: Int, pressed: Boolean) {
        buttons = if (pressed) buttons or mask else buttons and mask.inv()
    }

    fun publishAudioDiagnostics(value: String) {
        audioDiagnostics = value
    }

    fun fullDiagnosticsReport(): String = buildString {
        appendLine("Диагностика Drivegen")
        appendLine("Игра: $gameName")
        appendLine("Кадр: $frameNumber · FPS: $framesPerSecond · время кадра: ${"%.2f".format(frameTimeMs)} мс")
        appendLine("Медленные кадры (>25 мс): $slowFrameCount · максимум: ${"%.2f".format(worstFrameTimeMs)} мс")
        appendLine("Звуковая подсистема:")
        appendLine(machine?.sound?.diagnostics() ?: "нет данных")
        appendLine(machine?.bus?.diagnostics() ?: "Шина 68000: нет данных")
        appendLine(machine?.z80Bus?.diagnostics() ?: "Шина Z80: нет данных")
        appendLine("Состояние Z80:")
        appendLine(machine?.z80Cpu?.debugState() ?: "нет данных")
        appendLine("Аудиовывод: $audioDiagnostics")
        appendLine("Сеть: $netplayStatus")
    }

    fun publishFrame(result: FrameResult) {
        lastFramePixels = result.pixels // Scheduler reuses this buffer; no per-frame copy.
        val elapsedMs = result.elapsedNanos / 1_000_000.0
        if (elapsedMs > 25.0) slowFrameCount++
        if (elapsedMs > worstFrameTimeMs) worstFrameTimeMs = elapsedMs
        // The performance label does not need a Compose recomposition on every
        // emulated frame. Publish its displayed timing at 15 Hz instead of 60 Hz.
        if (result.frameNumber % 4L == 0L) frameTimeMs = elapsedMs
        if (result.frameNumber % 10L == 0L) {
            frameNumber = result.frameNumber
            cpuDescription = machine?.cpu?.debugState().orEmpty()
        }
        if (result.warning != null && result.warning != soundWarning) {
            soundWarning = result.warning
            soundWarningDialogVisible = true
        }
        if (result.error != null) {
            stopWithError("Эмуляция остановлена: ${result.error}")
        }
    }

    /** Stops playback while preserving the fault text for the dialog and report. */
    fun stopWithError(message: String) {
        val wasActive = isRunning
        isRunning = false
        buttons = 0
        if (wasActive || isStopping) {
            isStopping = true
            playbackGeneration++
        }
        faultMessage = message
        status = message
        faultReport = buildString {
            appendLine("Ошибка эмулятора Drivegen")
            appendLine("Игра: $gameName")
            appendLine("Кадр: $frameNumber")
            appendLine("Причина: $message")
            appendLine()
            appendLine("Motorola 68000:")
            appendLine(machine?.cpu?.debugState() ?: "нет данных")
            appendLine("Z80:")
            appendLine(machine?.z80Cpu?.debugState() ?: "нет данных")
            machine?.z80Cpu?.lastError?.let { appendLine("Ошибка Z80: $it") }
            appendLine("Звуковая подсистема:")
            appendLine(machine?.sound?.diagnostics() ?: "нет данных")
            appendLine(machine?.bus?.diagnostics() ?: "Шина 68000: нет данных")
            appendLine(machine?.z80Bus?.diagnostics() ?: "Шина Z80: нет данных")
            appendLine("Сеть: $netplayStatus")
            appendLine(audioDiagnostics)
            soundWarning?.let { appendLine("Предупреждение звукового CPU: $it") }
        }
        errorDialogVisible = true
    }

    fun dismissErrorDialog() { errorDialogVisible = false }

    fun dismissSoundWarningDialog() { soundWarningDialogVisible = false }

    fun publishFps(value: Int) {
        framesPerSecond = value.coerceAtLeast(0)
    }

    override fun onCleared() {
        // Activity recreation does not clear this ViewModel. This cleanup runs only
        // when the owner is really finished or its ViewModelStore is destroyed.
        isRunning = false
        buttons = 0
        cancelClientConnect = true
        activeHost?.close()
        activePeer?.close()
        activeHost = null
        activePeer = null
        netplaySynchronizer = null
        serviceScope.coroutineContext[Job]?.cancel()
        super.onCleared()
    }
}

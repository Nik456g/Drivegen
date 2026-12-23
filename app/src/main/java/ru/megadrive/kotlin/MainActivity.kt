package ru.megadrive.kotlin

import android.media.AudioManager
import android.media.AudioTrack
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import ru.megadrive.kotlin.audio.AndroidAudioOutput
import ru.megadrive.kotlin.emulator.ControllerPorts
import ru.megadrive.kotlin.emulator.MegaDriveMachine
import ru.megadrive.kotlin.emulator.SaveStateManager
import ru.megadrive.kotlin.library.GameLibraryDatabase
import ru.megadrive.kotlin.library.GameLibraryEntry
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong


class MainActivity : ComponentActivity() {
    private lateinit var session: EmulatorSessionViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = ViewModelProvider(this).get(EmulatorSessionViewModel::class.java)
        setContent { MegaDriveReleaseApp(session) }
    }

    override fun onPause() {
        if (::session.isInitialized) session.pauseForDeviceSleep(applicationContext)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::session.isInitialized) session.resumeAfterDeviceWake()
    }

    /** Экран получает частоту, соответствующую региону картриджа (NTSC/PAL). */
    @Suppress("DEPRECATION")
    fun requestGameRefreshRate(targetHz: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val activeDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else windowManager.defaultDisplay
        val supported = activeDisplay?.supportedModes.orEmpty()
        val matching = supported.minByOrNull { abs(it.refreshRate - targetHz) }
        val attributes = window.attributes
        if (matching != null && abs(matching.refreshRate - targetHz) <= 0.6f) {
            attributes.preferredDisplayModeId = matching.modeId
        }
        attributes.preferredRefreshRate = targetHz
        window.attributes = attributes
    }

    fun setKeepScreenOn(enabled: Boolean) {
        if (enabled) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** Landscape + immersive controls only while a game is on screen. */
    @Suppress("DEPRECATION")
    fun setGameplayDisplayMode(enabled: Boolean) {
        requestedOrientation = if (enabled) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                if (enabled) {
                    controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                } else {
                    controller.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                }
            }
        } else {
            window.decorView.systemUiVisibility = if (enabled) {
                (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
            } else {
                View.SYSTEM_UI_FLAG_VISIBLE
            }
        }
    }
}

@Composable
private fun MegaDriveReleaseApp(session: EmulatorSessionViewModel) {
    val context = LocalContext.current
    val activity = context as? MainActivity
    val appContext = context.applicationContext
    val libraryDatabase = remember(context) { GameLibraryDatabase(context.applicationContext) }
    val saveManager = remember(appContext) { SaveStateManager(File(appContext.filesDir, "mega_drive_saves")) }
    val settings = remember(appContext) { PlayerSettingsStore(appContext) }
    var libraryEntries by remember { mutableStateOf<List<GameLibraryEntry>>(emptyList()) }
    var settingsRevision by remember { mutableStateOf(0) }
    val videoSurfaceRef = remember { AtomicReference<EmulatorSurfaceView?>(null) }
    val latestButtons = rememberUpdatedState(session.buttons)
    val latestVolume = rememberUpdatedState(settings.audioVolume)
    // Low-latency AudioTrack performs best when its rate matches the active
    // Android music output sink; the same rate is passed into the chip scheduler.
    val audioSampleRate = remember(appContext) {
        AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC)
            .takeIf { it in 32_000..96_000 } ?: 48_000
    }

    LaunchedEffect(libraryDatabase) {
        libraryEntries = withContext(Dispatchers.IO) { libraryDatabase.getAll() }
    }

    fun refreshLibrary() {
        session.launchSessionTask { libraryEntries = withContext(Dispatchers.IO) { libraryDatabase.getAll() } }
    }

    fun loadGameDocument(
        uri: Uri,
        displayName: String,
        sizeBytes: Long,
        existingEntryId: Long? = null,
        persistentAccess: Boolean = true
    ) {
        session.status = "Открываем $displayName…"
        session.launchSessionTask {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("Не удалось прочитать выбранный файл")
                }
                val loaded = withContext(Dispatchers.Default) {
                    MegaDriveMachine().also { it.loadCartridge(displayName, bytes) }
                }
                withContext(Dispatchers.IO) {
                    if (existingEntryId == null) {
                        libraryDatabase.addOrUpdate(
                            displayName,
                            uri.toString(),
                            displayName.substringAfterLast('.', "").lowercase(),
                            sizeBytes
                        )
                    } else {
                        libraryDatabase.markPlayed(existingEntryId)
                    }
                }
                session.installGame(loaded, displayName, uri.toString(), audioSampleRate)
                val extension = displayName.substringAfterLast('.', "?").lowercase()
                val accessNote = if (persistentAccess) "" else
                    " Постоянный доступ к файлу не сохранён; при следующем запуске может понадобиться выбрать ROM повторно."
                session.status = loaded.cartridgeSummary() + "\nФормат: .$extension" + accessNote
                refreshLibrary()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                session.status = "Не удалось открыть $displayName: ${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    val romPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            val metadata = runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val n = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val s = cursor.getColumnIndex(OpenableColumns.SIZE)
                        (if (n >= 0) cursor.getString(n) else null) to
                            (if (s >= 0 && !cursor.isNull(s)) cursor.getLong(s) else 0L)
                    } else null
                }
            }.getOrNull()
            val name = metadata?.first?.takeIf { it.isNotBlank() }
                ?: uri.lastPathSegment?.substringAfterLast('/') ?: "game.bin"
            val extension = name.substringAfterLast('.', "").lowercase()
            if (extension !in SUPPORTED_ROM_EXTENSIONS) {
                session.status = "Формат .$extension не поддерживается. Выбери BIN, GEN, MD, SMD или MGD."
            } else {
                val alreadyGranted = context.contentResolver.persistedUriPermissions.any {
                    it.uri == uri && it.isReadPermission
                }
                val persistentAccess = alreadyGranted || runCatching {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    true
                }.getOrDefault(false)
                loadGameDocument(uri, name, metadata?.second ?: 0L, persistentAccess = persistentAccess)
            }
        }
    }

    fun openLibraryEntry(entry: GameLibraryEntry) {
        val extension = entry.extension.removePrefix(".").lowercase()
        if (extension !in SUPPORTED_ROM_EXTENSIONS) {
            session.status = "Формат ${entry.extension} больше не поддерживается."
            return
        }
        val uri = Uri.parse(entry.documentUri)
        val stillGranted = context.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission
        }
        loadGameDocument(uri, entry.displayName, entry.sizeBytes, entry.id, stillGranted)
    }

    fun deleteLibraryEntry(entry: GameLibraryEntry) {
        session.launchSessionTask {
            withContext(Dispatchers.IO) { libraryDatabase.remove(entry.id) }
            runCatching {
                appContext.contentResolver.releasePersistableUriPermission(
                    Uri.parse(entry.documentUri), Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            refreshLibrary()
        }
    }

    // The actual emulated machine and scheduler live in ViewModel. Recomposition
    // and Activity recreation caused by portrait/landscape changes do not reset them.
    DisposableEffect(session.screen, settings.keepScreenAwake, session.scheduler) {
        val isPlayer = session.screen == AppScreen.PLAYER
        activity?.setGameplayDisplayMode(isPlayer)
        activity?.setKeepScreenOn(isPlayer && settings.keepScreenAwake)
        if (isPlayer) {
            val rate = session.scheduler?.getFrameRate()?.toFloat() ?: 60f
            activity?.requestGameRefreshRate(rate)
        }
        onDispose {
            activity?.setKeepScreenOn(false)
        }
    }

    LaunchedEffect(session.isRunning, session.screen, session.scheduler, session.playbackGeneration) {
        val activeScheduler = session.scheduler
        val currentMachine = session.machine
        if (session.isRunning && session.screen == AppScreen.PLAYER && activeScheduler != null && currentMachine != null) {
            val output = AndroidAudioOutput(activeScheduler.getAudioSampleRate()) { message ->
                session.launchSessionTask {
                    val fault = "Ошибка звукового вывода: $message"
                    session.stopWithError(fault)
                }
            }
            try {
                output.setVolume(latestVolume.value)
                output.start()
                session.publishAudioDiagnostics(output.diagnostics())
                var fpsWindowStart = System.nanoTime()
                var framesInWindow = 0
                var nextDeadline = System.nanoTime()
                val frameDuration = (1_000_000_000.0 / activeScheduler.getFrameRate()).roundToLong().coerceAtLeast(1L)
                while (isActive && session.isRunning && session.screen == AppScreen.PLAYER) {
                    val beforeFrame = System.nanoTime()
                    val waitNanos = nextDeadline - beforeFrame
                    if (waitNanos > 0L) delay((waitNanos / 1_000_000L).coerceAtLeast(1L))

                    val result = withContext(Dispatchers.Default) {
                        // The frame loop is driven by the emulated video clock,
                        // not by Compose/VSync. This also routes input through
                        // the optional Wi-Fi lockstep synchronizer.
                        session.runFrame(latestButtons.value).also { frame ->
                            output.enqueue(frame.pcm)
                        }
                    }
                    videoSurfaceRef.get()?.submitFrame(result.pixels, currentMachine.video.width, currentMachine.video.height)
                    session.publishFrame(result)
                    if (result.error != null) {
                        break
                    }
                    framesInWindow++
                    val now = System.nanoTime()
                    if (now - fpsWindowStart >= 1_000_000_000L) {
                        session.publishFps(((framesInWindow * 1_000_000_000.0) / (now - fpsWindowStart)).roundToInt())
                        session.publishAudioDiagnostics(output.compactDiagnostics())
                        framesInWindow = 0
                        fpsWindowStart = now
                    }
                    nextDeadline += frameDuration
                    // Do not attempt a burst of catch-up frames after a long
                    // pause; resume from the current monotonic time instead.
                    if (now - nextDeadline > frameDuration) nextDeadline = now
                }
            } catch (cancelled: CancellationException) {
                // Orientation changes and effect disposal are normal lifecycle
                // cancellation, never emulation faults.
                throw cancelled
            } catch (error: Exception) {
                if (session.isRunning && session.screen == AppScreen.PLAYER) {
                    val message = "Ошибка эмуляции: ${error.message ?: error.javaClass.simpleName}"
                    session.stopWithError(message)
                }
            } finally {
                output.stop()
                if (!session.isRunning || session.screen != AppScreen.PLAYER) {
                    session.markPlaybackStopped()
                }
            }
        }
    }

    BackHandler(enabled = session.screen != AppScreen.LIBRARY) {
        when (session.screen) {
            AppScreen.PLAYER -> session.openGameMenu()
            AppScreen.GAME_MENU -> session.returnToPlayer()
            AppScreen.SAVES, AppScreen.DIAGNOSTICS -> session.returnToGameMenu()
            AppScreen.AUDIO_SETTINGS, AppScreen.DISPLAY_SETTINGS, AppScreen.CONTROLS_SETTINGS, AppScreen.NETWORK_SETTINGS -> session.returnToSettingsHub()
            AppScreen.SETTINGS -> session.closeSettings()
            AppScreen.LIBRARY -> Unit
        }
    }

    MaterialTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            when (session.screen) {
                AppScreen.LIBRARY -> LibraryScreen(
                    entries = libraryEntries,
                    lastGameName = session.gameName.takeIf { session.machine != null },
                    status = session.status,
                    onAddGame = { romPicker.launch(arrayOf("application/octet-stream", "application/x-genesis-rom", "*/*")) },
                    onOpen = ::openLibraryEntry,
                    onDelete = ::deleteLibraryEntry,
                    onContinue = { session.openPlayerAndResume() },
                    onSettings = { session.showSettings() }
                )
                AppScreen.PLAYER -> PlayerScreen(
                    session = session,
                    surfaceRef = videoSurfaceRef,
                    settings = settings,
                    onMenu = { session.openGameMenu() }
                )
                AppScreen.GAME_MENU -> GameMenuScreen(
                    session = session,
                    onContinue = { session.returnToPlayer() },
                    onSaves = { session.openSaveStates() },
                    onDiagnostics = { session.openDiagnostics() },
                    onSettings = { session.showSettings() },
                    onLibrary = { session.returnToLibrary() }
                )
                AppScreen.SAVES -> SaveStatesScreen(
                    session = session,
                    saveManager = saveManager,
                    onBack = { session.returnToGameMenu() }
                )
                AppScreen.DIAGNOSTICS -> DiagnosticsScreen(
                    session = session,
                    onBack = { session.returnToGameMenu() }
                )
                AppScreen.SETTINGS -> SettingsScreen(
                    onAudio = { session.openAudioSettings() },
                    onDisplay = { session.openDisplaySettings() },
                    onControls = { session.openControlsSettings() },
                    onNetwork = { session.openNetworkSettings() },
                    onBack = { session.closeSettings() }
                )
                AppScreen.AUDIO_SETTINGS -> AudioSettingsScreen(
                    settings = settings, revision = settingsRevision,
                    onChanged = { settingsRevision++ }, onBack = { session.returnToSettingsHub() }
                )
                AppScreen.DISPLAY_SETTINGS -> DisplaySettingsScreen(
                    settings = settings, revision = settingsRevision,
                    onChanged = { settingsRevision++ }, onBack = { session.returnToSettingsHub() }
                )
                AppScreen.CONTROLS_SETTINGS -> ControlsSettingsScreen(
                    settings = settings, revision = settingsRevision,
                    onChanged = { settingsRevision++ }, onBack = { session.returnToSettingsHub() }
                )
                AppScreen.NETWORK_SETTINGS -> NetworkSettingsScreen(
                    session = session, onBack = { session.returnToSettingsHub() }
                )
            }
        }
    }
}

@Composable
private fun LibraryScreen(
    entries: List<GameLibraryEntry>,
    lastGameName: String?,
    status: String,
    onAddGame: () -> Unit,
    onOpen: (GameLibraryEntry) -> Unit,
    onDelete: (GameLibraryEntry) -> Unit,
    onContinue: () -> Unit,
    onSettings: () -> Unit
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column {
                Text("MEGA DRIVE", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("Игровая библиотека", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = onSettings) { Text("Настройки") }
        }
        Button(onClick = onAddGame, modifier = Modifier.fillMaxWidth().height(54.dp)) {
            Text("＋  Добавить игру")
        }
        if (lastGameName != null) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Продолжить", style = MaterialTheme.typography.titleMedium)
                    Text(lastGameName, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                    Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) { Text("Открыть последнюю игру") }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Мои игры", style = MaterialTheme.typography.titleLarge)
            Text("${entries.size}", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (entries.isEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Библиотека пока пуста", style = MaterialTheme.typography.titleMedium)
                    Text("Добавь ROM-файлы с устройства. Эмулятор запомнит их в этой библиотеке.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            entries.forEach { entry ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(entry.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            ".${entry.extension.lowercase()}  ·  ${formatGameSize(entry.sizeBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onOpen(entry) }, modifier = Modifier.weight(1f)) { Text("Играть") }
                            OutlinedButton(onClick = { onDelete(entry) }) { Text("Убрать") }
                        }
                    }
                }
            }
        }
        if (status.startsWith("Не удалось") || status.startsWith("Формат")) {
            Text(status, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(12.dp))
        Text("Игры хранятся в библиотеке локально. Для ROM используется разрешение Android на доступ к исходному файлу.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun PlayerScreen(
    session: EmulatorSessionViewModel,
    surfaceRef: AtomicReference<EmulatorSurfaceView?>,
    settings: PlayerSettingsStore,
    onMenu: () -> Unit
) {
    val controlScale = settings.controlsScale
    val isLandscape = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >
        androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp

    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
        GameSurface(session, surfaceRef, Modifier.fillMaxSize(), settings.fitScreen)

        if (isLandscape) {
            // Keep controls in the side margins; the central 4:3 picture remains unobstructed.
            DPad(
                scale = (controlScale * 1.22f).coerceIn(0.95f, 1.45f),
                onButton = session::setButton,
                translucent = true,
                modifier = Modifier.align(Alignment.CenterStart).padding(start = 8.dp)
            )
            LandscapeActionPad(
                scale = (controlScale * 1.22f).coerceIn(0.95f, 1.45f),
                onButton = session::setButton,
                modifier = Modifier.align(Alignment.CenterEnd).padding(end = 8.dp)
            )
            PadKey(
                "START", ControllerPorts.BUTTON_START, session::setButton,
                scale = (controlScale * 1.12f).coerceIn(0.95f, 1.35f), wide = true, translucent = true,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp).offset(x = 38.dp)
            )
        } else {
            PlayerControls(
                scale = controlScale,
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(8.dp),
                onButton = session::setButton
            )
            PadKey(
                "START", ControllerPorts.BUTTON_START, session::setButton,
                scale = (controlScale * 1.08f).coerceIn(0.95f, 1.3f), wide = true,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 112.dp).offset(x = 34.dp)
            )
        }

        Surface(
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(0.94f).padding(top = 7.dp),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.76f),
            tonalElevation = 2.dp
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    session.gameName,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    style = MaterialTheme.typography.labelLarge
                )
                if (session.netplayConnected || session.netplayWaiting) {
                    TextButton(onClick = session::stopNetplay) {
                        Text(if (session.netplayWaiting) "Wi-Fi…" else "Wi-Fi")
                    }
                }
                TextButton(
                    onClick = { if (session.isRunning) session.pause() else session.resume() },
                    enabled = session.machine != null
                ) { Text(if (session.isRunning) "Ⅱ" else "▶") }
                TextButton(onClick = onMenu) { Text("МЕНЮ") }
            }
        }

        if (settings.showPerformance) {
            PerformanceBadge(
                session,
                Modifier.align(Alignment.BottomCenter)
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.68f), MaterialTheme.shapes.small)
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            )
        }
    }

    if (settings.notifyOnError && session.errorDialogVisible && session.faultMessage != null) {
        AlertDialog(
            onDismissRequest = session::dismissErrorDialog,
            title = { Text("Игра приостановлена") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(session.faultMessage.orEmpty(), color = MaterialTheme.colorScheme.error)
                    Text("Кадр: ${session.frameNumber}")
                    Text("Подробная диагностика доступна в меню игры.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { session.dismissErrorDialog(); session.openGameMenu() }) { Text("Диагностика") } },
            dismissButton = { TextButton(onClick = { session.dismissErrorDialog(); session.restartGame() }) { Text("Перезапустить") } }
        )
    }

    if (settings.notifyOnError && session.soundWarningDialogVisible && session.soundWarning != null) {
        AlertDialog(
            onDismissRequest = session::dismissSoundWarningDialog,
            title = { Text("Сбой звукового процессора") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Игра продолжает работать, но звуковой CPU Z80 сообщил о проблеме:")
                    Text(session.soundWarning.orEmpty(), color = MaterialTheme.colorScheme.error)
                    Text("Подробности доступны в диагностике.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { session.dismissSoundWarningDialog(); session.openGameMenu() }) { Text("Диагностика") } },
            dismissButton = { TextButton(onClick = { session.dismissSoundWarningDialog(); session.restartGame() }) { Text("Перезапустить") } }
        )
    }
}

@Composable
private fun GameMenuScreen(
    session: EmulatorSessionViewModel,
    onContinue: () -> Unit,
    onSaves: () -> Unit,
    onDiagnostics: () -> Unit,
    onSettings: () -> Unit,
    onLibrary: () -> Unit
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("МЕНЮ ИГРЫ", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(session.gameName, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Игра на паузе", fontWeight = FontWeight.SemiBold)
                Text("Кадр ${session.frameNumber} · ${session.status}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Button(onClick = onContinue, modifier = Modifier.fillMaxWidth().height(52.dp), enabled = session.machine != null) { Text("▶  Продолжить игру") }
        OutlinedButton(onClick = onSaves, modifier = Modifier.fillMaxWidth().height(50.dp)) { Text("Сохранения и загрузка") }
        OutlinedButton(onClick = onDiagnostics, modifier = Modifier.fillMaxWidth().height(50.dp)) { Text("Диагностика эмулятора") }
        OutlinedButton(onClick = onSettings, modifier = Modifier.fillMaxWidth().height(50.dp)) { Text("Настройки приложения") }
        OutlinedButton(onClick = session::restartGame, modifier = Modifier.fillMaxWidth().height(50.dp), enabled = session.machine != null && !session.isStopping) { Text("Сбросить игру") }
        OutlinedButton(onClick = onLibrary, modifier = Modifier.fillMaxWidth().height(50.dp)) { Text("‹  Вернуться в библиотеку") }
    }
}

@Composable
private fun SaveStatesScreen(
    session: EmulatorSessionViewModel,
    saveManager: SaveStateManager,
    onBack: () -> Unit
) {
    var selectedSlot by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf("Выбери слот сохранения") }
    var busy by remember { mutableStateOf(false) }
    val machine = session.machine
    val scheduler = session.scheduler
    val canAccessMachine = machine != null && scheduler != null && !session.isRunning && !session.isStopping && !busy
    BackHandler(enabled = busy) { /* Keep the machine paused until disk I/O is complete. */ }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack, enabled = !busy) { Text("‹ Назад") }
            Text("Сохранения", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        Text(session.gameName, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Выбери один из десяти слотов", style = MaterialTheme.typography.titleMedium)
        (0..9 step 2).forEach { first ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (first..(first + 1)).forEach { slot ->
                    val exists = saveManager.exists(slot)
                    OutlinedButton(
                        onClick = { selectedSlot = slot },
                        enabled = !busy,
                        modifier = Modifier.weight(1f).height(58.dp)
                    ) {
                        Text(
                            "Слот ${slot + 1}\n${if (exists) "Сохранён" else "Пустой"}${if (selectedSlot == slot) "  ✓" else ""}",
                            fontWeight = if (selectedSlot == slot) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Выбран слот ${selectedSlot + 1}", style = MaterialTheme.typography.titleMedium)
                Button(
                    onClick = {
                        val activeMachine = machine
                        val activeScheduler = scheduler
                        val slot = selectedSlot
                        if (activeMachine != null && activeScheduler != null) {
                            busy = true
                            session.launchSessionTask {
                                message = "Сохранение…"
                                try {
                                    withContext(Dispatchers.IO) { saveManager.saveMachine(slot, activeMachine, activeScheduler) }
                                    message = "Состояние сохранено в слот ${slot + 1}"
                                } catch (error: Exception) {
                                    message = "Ошибка сохранения: ${error.message}"
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    },
                    enabled = canAccessMachine,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Сохранить состояние") }
                OutlinedButton(
                    onClick = {
                        val activeMachine = machine
                        val activeScheduler = scheduler
                        val slot = selectedSlot
                        if (activeMachine != null && activeScheduler != null) {
                            busy = true
                            session.launchSessionTask {
                                message = "Загрузка…"
                                try {
                                    withContext(Dispatchers.IO) { saveManager.loadMachine(slot, activeMachine, activeScheduler) }
                                    session.publishFrame(
                                        ru.megadrive.kotlin.emulator.FrameResult(
                                            frameNumber = activeScheduler.frameNumber,
                                            pixels = activeMachine.video.renderFrame(),
                                            pcm = ShortArray(0),
                                            mainCpuCycles = activeMachine.cpu.totalCycles,
                                            soundCpuCycles = 0L,
                                            error = null
                                        )
                                    )
                                    message = "Слот ${slot + 1} загружен"
                                } catch (error: Exception) {
                                    message = "Ошибка загрузки: ${error.message}"
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    },
                    enabled = canAccessMachine && saveManager.exists(selectedSlot),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Загрузить состояние") }
                OutlinedButton(
                    onClick = {
                        val slot = selectedSlot
                        busy = true
                        session.launchSessionTask {
                            try {
                                val deleted = withContext(Dispatchers.IO) { saveManager.delete(slot) }
                                message = if (deleted) "Слот ${slot + 1} очищен" else "Не удалось удалить сохранение"
                            } catch (error: Exception) {
                                message = "Ошибка удаления: ${error.message}"
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy && saveManager.exists(selectedSlot),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Удалить сохранение") }
            }
        }
        Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (session.isStopping) Text("Останавливаем игровой цикл…", color = MaterialTheme.colorScheme.tertiary)
    }
}

@Composable
private fun DiagnosticsScreen(session: EmulatorSessionViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val machine = session.machine
    val report = remember(session.frameNumber, session.framesPerSecond, session.audioDiagnostics, session.netplayStatus, session.faultReport, session.status) {
        buildString {
            if (session.faultReport.isNotBlank()) append(session.faultReport) else {
                appendLine("Диагностика Drivegen")
                appendLine("Игра: ${session.gameName}")
                appendLine("Кадр: ${session.frameNumber} · FPS: ${session.framesPerSecond}")
                appendLine("Статус: ${session.status}")
                appendLine("Звук: ${session.audioDiagnostics}")
                appendLine("Сеть: ${session.netplayStatus}")
                appendLine()
                appendLine("Motorola 68000:")
                appendLine(machine?.cpu?.debugState() ?: "нет данных")
                appendLine()
                appendLine("Z80:")
                appendLine(machine?.z80Cpu?.debugState() ?: "нет данных")
                appendLine()
                appendLine("Звуковая подсистема:")
                appendLine(machine?.sound?.diagnostics() ?: "нет данных")
                appendLine()
                appendLine("VDP:")
                appendLine(machine?.video?.diagnostics() ?: "нет данных")
                appendLine()
                appendLine("Шина 68000:")
                appendLine(machine?.bus?.diagnostics() ?: "нет данных")
                appendLine()
                appendLine("Шина Z80:")
                appendLine(machine?.z80Bus?.diagnostics() ?: "нет данных")
            }
        }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Назад") }
            Text("Диагностика", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(session.gameName, fontWeight = FontWeight.SemiBold)
                Text("Кадр ${session.frameNumber} · ${session.framesPerSecond} FPS · ${if (session.isRunning) "Игра запущена" else "Пауза"}", style = MaterialTheme.typography.bodySmall)
                Text("AudioTrack: ${session.audioDiagnostics}", style = MaterialTheme.typography.bodySmall)
                if (session.faultMessage != null) Text(session.faultMessage.orEmpty(), color = MaterialTheme.colorScheme.error)
                if (session.soundWarning != null) Text(session.soundWarning.orEmpty(), color = MaterialTheme.colorScheme.error)
            }
        }
        OutlinedButton(
            onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Диагностика Drivegen", report))
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Скопировать полный отчёт") }
        Card(Modifier.fillMaxWidth()) {
            Text(report, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun GameSurface(
    session: EmulatorSessionViewModel,
    surfaceRef: AtomicReference<EmulatorSurfaceView?>,
    modifier: Modifier,
    fitScreen: Boolean
) {
    AndroidView(
        factory = { viewContext ->
            EmulatorSurfaceView(viewContext, fitScreen).also { view ->
                surfaceRef.set(view)
                session.lastFramePixels?.let { pixels ->
                    session.machine?.let { view.submitFrame(pixels, it.video.width, it.video.height) }
                }
            }
        },
        update = { view ->
            surfaceRef.set(view)
            view.setFitScreen(fitScreen)
            val rate = session.scheduler?.getFrameRate()?.toFloat() ?: 60f
            view.setTargetFrameRate(rate)
        },
        modifier = modifier.background(androidx.compose.ui.graphics.Color.Black)
    )
}

@Composable
private fun PlayerControls(
    scale: Float,
    modifier: Modifier = Modifier,
    onButton: (Int, Boolean) -> Unit
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
        tonalElevation = 5.dp
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            DPad(scale, onButton)
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy((5 * scale).dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy((7 * scale).dp)) {
                    PadKey("B", ControllerPorts.BUTTON_B, onButton, scale)
                    PadKey("C", ControllerPorts.BUTTON_C, onButton, scale)
                }
                Row(horizontalArrangement = Arrangement.spacedBy((7 * scale).dp)) {
                    PadKey("A", ControllerPorts.BUTTON_A, onButton, scale)
                }
            }
        }
    }
}

@Composable
private fun DPad(
    scale: Float,
    onButton: (Int, Boolean) -> Unit,
    translucent: Boolean = false,
    modifier: Modifier = Modifier
) {
    val blank = Modifier.size((60 * scale).dp)
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy((4 * scale).dp)) {
        PadKey("↑", ControllerPorts.BUTTON_UP, onButton, scale, translucent = translucent)
        Row(horizontalArrangement = Arrangement.spacedBy((4 * scale).dp), verticalAlignment = Alignment.CenterVertically) {
            PadKey("←", ControllerPorts.BUTTON_LEFT, onButton, scale, translucent = translucent)
            Box(blank)
            PadKey("→", ControllerPorts.BUTTON_RIGHT, onButton, scale, translucent = translucent)
        }
        PadKey("↓", ControllerPorts.BUTTON_DOWN, onButton, scale, translucent = translucent)
    }
}

@Composable
private fun LandscapeActionPad(
    scale: Float,
    onButton: (Int, Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy((5 * scale).dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy((5 * scale).dp)) {
            PadKey("B", ControllerPorts.BUTTON_B, onButton, scale, translucent = true)
            PadKey("C", ControllerPorts.BUTTON_C, onButton, scale, translucent = true)
        }
        Row(horizontalArrangement = Arrangement.spacedBy((5 * scale).dp)) {
            PadKey("A", ControllerPorts.BUTTON_A, onButton, scale, translucent = true)
        }
    }
}

@Composable
private fun PadKey(
    label: String,
    mask: Int,
    onButton: (Int, Boolean) -> Unit,
    scale: Float,
    wide: Boolean = false,
    translucent: Boolean = false,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .then(if (wide) Modifier.width((96 * scale).dp).height((56 * scale).dp) else Modifier.size((60 * scale).dp))
            .pointerInput(mask) {
                detectTapGestures(onPress = {
                    onButton(mask, true)
                    try {
                        tryAwaitRelease()
                    } finally {
                        onButton(mask, false)
                    }
                })
            },
        shape = if (wide) MaterialTheme.shapes.medium else CircleShape,
        tonalElevation = 4.dp,
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = if (translucent) 0.72f else 1f)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun PerformanceBadge(session: EmulatorSessionViewModel, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(
            "${session.framesPerSecond} кадр/с · ${"%.1f".format(session.frameTimeMs)} мс",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            session.audioDiagnostics,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

@Composable
private fun SettingsScreen(
    onAudio: () -> Unit,
    onDisplay: () -> Unit,
    onControls: () -> Unit,
    onNetwork: () -> Unit,
    onBack: () -> Unit
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Назад") }
            Text("Настройки", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        Text("Разделы настроек", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = onAudio, modifier = Modifier.fillMaxWidth().height(54.dp)) { Text("Звук и громкость") }
        OutlinedButton(onClick = onDisplay, modifier = Modifier.fillMaxWidth().height(54.dp)) { Text("Экран и производительность") }
        OutlinedButton(onClick = onControls, modifier = Modifier.fillMaxWidth().height(54.dp)) { Text("Экранное управление") }
        OutlinedButton(onClick = onNetwork, modifier = Modifier.fillMaxWidth().height(54.dp)) { Text("Локальная сеть и Wi-Fi") }

        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("Об авторе", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("Бурдин Никита Михайлович", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold)
                Text("Автор проекта Drivegen", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun AudioSettingsScreen(
    settings: PlayerSettingsStore, revision: Int, onChanged: () -> Unit, onBack: () -> Unit
) {
    val audioVolume = remember(settings, revision) { settings.audioVolume }
    Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Настройки") }
            Text("Звук", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Громкость: ${(audioVolume * 100).roundToInt()}%", style = MaterialTheme.typography.titleMedium)
                Slider(value = audioVolume, onValueChange = { settings.audioVolume = it; onChanged() }, valueRange = 0f..1f)
                Text("Изменяется только уровень вывода Android AudioTrack; модель звуковых микросхем не меняется.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun DisplaySettingsScreen(
    settings: PlayerSettingsStore, revision: Int, onChanged: () -> Unit, onBack: () -> Unit
) {
    val keepScreenAwake = remember(settings, revision) { settings.keepScreenAwake }
    val showPerformance = remember(settings, revision) { settings.showPerformance }
    val fitScreen = remember(settings, revision) { settings.fitScreen }
    val notifyOnError = remember(settings, revision) { settings.notifyOnError }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Настройки") }
            Text("Экран и производительность", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingSwitch("Не выключать экран во время игры", keepScreenAwake) { settings.keepScreenAwake = it; onChanged() }
                SettingSwitch("Показывать FPS и время кадра", showPerformance) { settings.showPerformance = it; onChanged() }
                SettingSwitch("Вписывать изображение целиком", fitScreen) { settings.fitScreen = it; onChanged() }
                SettingSwitch("Уведомлять об ошибке эмуляции", notifyOnError) { settings.notifyOnError = it; onChanged() }
            }
        }
        Text("Во время игры включается альбомная ориентация и полноэкранный режим. В меню приложения возвращается обычная ориентация.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ControlsSettingsScreen(
    settings: PlayerSettingsStore, revision: Int, onChanged: () -> Unit, onBack: () -> Unit
) {
    val controlsScale = remember(settings, revision) { settings.controlsScale }
    Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Настройки") }
            Text("Управление", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Размер экранных кнопок: ${"%.0f".format(controlsScale * 100)}%")
                Slider(value = controlsScale, onValueChange = { settings.controlsScale = it; onChanged() }, valueRange = 0.8f..1.3f)
                Text("Крестовина располагается слева, кнопки A/B/C и START — справа. На ландшафтном игровом экране элементы управления не перекрывают центральное изображение.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun NetworkSettingsScreen(session: EmulatorSessionViewModel, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Настройки") }
            Text("Локальная сеть", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        NetplaySettingsCard(session)
    }
}

@Composable
private fun NetplaySettingsCard(session: EmulatorSessionViewModel) {
    val context = LocalContext.current.applicationContext
    val discovery = remember(context) { NetplayDiscovery(context) }
    val peers by discovery.peers.collectAsState()
    val localAddresses = remember { session.localNetworkAddresses().toSet() }
    val otherDevices = peers.filterNot { it.hostAddress in localAddresses }

    DisposableEffect(discovery) {
        discovery.startDiscovery()
        onDispose { discovery.close() }
    }
    LaunchedEffect(session.netplayWaiting, session.netplayConnected, discovery) {
        if (session.netplayWaiting && !session.netplayConnected) discovery.registerHost()
        else discovery.unregisterHost()
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Игра по локальной Wi-Fi сети", style = MaterialTheme.typography.titleMedium)
            Text(
                "Подключи оба телефона к одной Wi-Fi сети или включи точку доступа на первом. На обоих устройствах должна быть одна и та же ROM-игра. Эмуляторы найдут друг друга автоматически.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(
                onClick = session::startNetplayHost,
                enabled = session.machine != null && !session.netplayWaiting && !session.netplayConnected,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Создать комнату · Игрок 1") }

            Text("Найденные устройства", style = MaterialTheme.typography.labelLarge)
            if (otherDevices.isEmpty()) {
                Text(
                    "Пока никого не найдено. На втором телефоне открой этот экран и нажми «Создать комнату» на ведущем устройстве.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                otherDevices.forEach { peer ->
                    OutlinedButton(
                        onClick = { session.startNetplayClient(peer.hostAddress) },
                        enabled = session.machine != null && !session.netplayWaiting && !session.netplayConnected,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(peer.name)
                            Text("Подключиться · ${peer.hostAddress}", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            if (session.netplayWaiting || session.netplayConnected) {
                OutlinedButton(onClick = session::stopNetplay, modifier = Modifier.fillMaxWidth()) {
                    Text(if (session.netplayWaiting) "Отменить подключение" else "Отключиться")
                }
            }
            Text(
                "Состояние: ${session.netplayStatus}",
                color = if (session.netplayConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "Подключение выполняется по локальной сети без интернета. Совпадение ROM проверяется автоматически.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private val SUPPORTED_ROM_EXTENSIONS = setOf("bin", "gen", "md", "smd", "mgd")

private fun formatGameSize(bytes: Long): String = when {
    bytes <= 0L -> "размер неизвестен"
    bytes < 1024L -> "$bytes байт"
    bytes < 1024L * 1024L -> "%.1f КиБ".format(bytes / 1024.0)
    else -> "%.2f МиБ".format(bytes / (1024.0 * 1024.0))
}

/** Отдельная SurfaceView сохраняет пиксельную графику и не заставляет Compose перерисовывать весь экран. */
private class EmulatorSurfaceView(context: Context, fitInitially: Boolean) : SurfaceView(context), SurfaceHolder.Callback {
    private val frameLock = java.lang.Object()
    private val paint = Paint().apply { isFilterBitmap = false; isDither = false }
    private var renderThread: Thread? = null
    @Volatile private var renderActive = false
    @Volatile private var fitScreen = fitInitially
    private var framePixels = IntArray(320 * 224)
    private var frameWidth = 320
    private var frameHeight = 224
    private var frameBitmap: Bitmap? = null
    private var framePending = false

    init {
        holder.addCallback(this)
        holder.setFormat(android.graphics.PixelFormat.OPAQUE)
    }

    fun setFitScreen(value: Boolean) { fitScreen = value }

    fun setTargetFrameRate(rate: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { holder.surface.setFrameRate(rate.coerceIn(40f, 61f), android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT) }
        }
    }

    fun submitFrame(pixels: IntArray, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return
        synchronized(frameLock) {
            if (width != frameWidth || height != frameHeight || frameBitmap == null) {
                frameWidth = width
                frameHeight = height
                framePixels = IntArray(width * height)
                frameBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            }
            pixels.copyInto(framePixels, 0, 0, width * height)
            framePending = true
            frameLock.notifyAll()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        synchronized(frameLock) {
            if (renderActive) return
            renderActive = true
            renderThread = Thread({ renderLoop() }, "MegaDrive-VideoSurface").apply {
                priority = Thread.NORM_PRIORITY
                start()
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        synchronized(frameLock) { framePending = true; frameLock.notifyAll() }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        val thread: Thread?
        synchronized(frameLock) {
            renderActive = false
            frameLock.notifyAll()
            thread = renderThread
            renderThread = null
        }
        try { thread?.join(700) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    private fun renderLoop() {
        while (renderActive) {
            val bitmap: Bitmap
            synchronized(frameLock) {
                while (renderActive && !framePending) {
                    try { frameLock.wait() } catch (_: InterruptedException) { if (!renderActive) return }
                }
                if (!renderActive) return
                val target = frameBitmap ?: Bitmap.createBitmap(frameWidth, frameHeight, Bitmap.Config.ARGB_8888).also { frameBitmap = it }
                target.setPixels(framePixels, 0, frameWidth, 0, 0, frameWidth, frameHeight)
                framePending = false
                bitmap = target
            }
            val canvas: Canvas = try { holder.lockCanvas() ?: continue } catch (_: IllegalStateException) { continue }
            try {
                canvas.drawColor(Color.BLACK)
                val vw = canvas.width.toFloat()
                val vh = canvas.height.toFloat()
                val sx = vw / frameWidth
                val sy = vh / frameHeight
                val scale = if (fitScreen) minOf(sx, sy) else maxOf(sx, sy)
                val dw = frameWidth * scale
                val dh = frameHeight * scale
                canvas.drawBitmap(bitmap, null, RectF((vw - dw) * .5f, (vh - dh) * .5f, (vw + dw) * .5f, (vh + dh) * .5f), paint)
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
        }
    }
}

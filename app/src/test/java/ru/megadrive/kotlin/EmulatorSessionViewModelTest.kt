package ru.megadrive.kotlin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.megadrive.kotlin.emulator.MegaDriveMachine

class EmulatorSessionViewModelTest {
    @Test
    fun applicationStartsInGameLibrary() {
        val session = EmulatorSessionViewModel()
        assertEquals(AppScreen.LIBRARY, session.screen)
        assertFalse(session.isRunning)
    }

    @Test
    fun settingsReturnToPreviousScreen() {
        val session = EmulatorSessionViewModel()
        session.showSettings()
        assertEquals(AppScreen.SETTINGS, session.screen)
        session.closeSettings()
        assertEquals(AppScreen.LIBRARY, session.screen)
        assertFalse(session.isRunning)
    }

    @Test
    fun pauseAlwaysReleasesButtons() {
        val session = EmulatorSessionViewModel()
        session.setButton(0x01, true)
        session.setButton(0x04, true)
        session.pause()
        assertEquals(0, session.buttons)
        assertFalse(session.isRunning)
    }

    @Test
    fun navigatingSettingsDoesNotRecreateMachineOrScheduler() {
        val image = ByteArray(0x400)
        put32(image, 0, 0x00FF0000)
        put32(image, 4, 0x00000200)
        image[0x200] = 0x4E.toByte()
        image[0x201] = 0x71
        "SEGA MEGA DRIVE".toByteArray().copyInto(image, 0x100)
        val machine = MegaDriveMachine().also { it.loadCartridge("rotation-test.gen", image) }
        val session = EmulatorSessionViewModel()

        session.installGame(machine, "rotation-test.gen", "content://test/rotation-test.gen")
        val schedulerBefore = session.scheduler
        val programCounterBefore = machine.cpu.pc

        session.showSettings()
        session.markPlaybackStopped() // playback effect has completed its finally block
        session.closeSettings()

        assertSame(machine, session.machine)
        assertSame(schedulerBefore, session.scheduler)
        assertEquals(programCounterBefore, session.machine!!.cpu.pc)
        assertEquals(AppScreen.PLAYER, session.screen)
        assertTrue("Закрытие настроек должно автоматически вернуть игру", session.isRunning)
        assertTrue(session.status.isNotBlank())
    }

    @Test
    fun resetDuringPlaybackWaitsForFrameLoopThenAutomaticallyStartsAgain() {
        val machine = testMachine()
        val session = EmulatorSessionViewModel()
        session.installGame(machine, "reset-test.bin", "content://test/reset-test.bin")
        machine.cpu.step()
        assertEquals(0x202, machine.cpu.pc)

        session.restartGame()
        assertFalse(session.isRunning)
        assertTrue(session.isStopping)
        assertEquals("Машина не сбрасывается до завершения текущего кадра", 0x202, machine.cpu.pc)

        session.markPlaybackStopped()

        assertTrue("Сброс должен автоматически запустить игру", session.isRunning)
        assertFalse(session.isStopping)
        assertEquals(0x200, machine.cpu.pc)
        assertEquals(0L, machine.cpu.totalCycles)
        assertEquals("Игра перезапущена", session.status)
    }

    @Test
    fun resetFromPausedStateAlsoStartsImmediately() {
        val machine = testMachine()
        val session = EmulatorSessionViewModel()
        session.installGame(machine, "reset-test.bin", "content://test/reset-test.bin")
        machine.cpu.step()
        session.pause()
        session.markPlaybackStopped()
        session.restartGame()

        assertTrue(session.isRunning)
        assertEquals(0x200, machine.cpu.pc)
    }


    @Test
    fun fatalErrorIsPreservedAndStopsPlaybackForNotification() {
        val session = EmulatorSessionViewModel()
        session.installGame(testMachine(), "fault-test.bin", "content://test/fault-test.bin")
        session.stopWithError("Ошибка эмуляции: код команды 0xFFFF по адресу 0x000220")

        assertFalse(session.isRunning)
        assertTrue(session.isStopping)
        assertEquals("Ошибка эмуляции: код команды 0xFFFF по адресу 0x000220", session.status)
        assertEquals(session.status, session.faultMessage)
        assertTrue(session.errorDialogVisible)
        assertTrue(session.faultReport.contains("0x000220"))

        session.dismissErrorDialog()
        assertFalse(session.errorDialogVisible)
        assertEquals("Ошибка должна остаться на экране после закрытия диалога", session.faultMessage, session.status)
    }

    @Test
    fun gameMenuPausesSessionAndReturnResumesSameMachine() {
        val machine = testMachine()
        val session = EmulatorSessionViewModel()
        session.installGame(machine, "menu-test.bin", "content://test/menu-test.bin")
        val scheduler = session.scheduler

        session.openGameMenu()
        assertEquals(AppScreen.GAME_MENU, session.screen)
        assertFalse(session.isRunning)
        assertTrue(session.isStopping)
        session.markPlaybackStopped()

        session.returnToPlayer()
        assertEquals(AppScreen.PLAYER, session.screen)
        assertSame(machine, session.machine)
        assertSame(scheduler, session.scheduler)
        assertTrue(session.isRunning)
    }

    @Test
    fun saveAndDiagnosticsScreensReturnToGameMenuWithoutResuming() {
        val machine = testMachine()
        val session = EmulatorSessionViewModel()
        session.installGame(machine, "subscreens-test.bin", "content://test/subscreens-test.bin")
        session.openGameMenu()
        session.markPlaybackStopped()

        session.openSaveStates()
        assertEquals(AppScreen.SAVES, session.screen)
        assertFalse(session.isRunning)
        session.returnToGameMenu()
        assertEquals(AppScreen.GAME_MENU, session.screen)

        session.openDiagnostics()
        assertEquals(AppScreen.DIAGNOSTICS, session.screen)
        assertFalse(session.isRunning)
        session.returnToGameMenu()
        assertEquals(AppScreen.GAME_MENU, session.screen)
        assertSame(machine, session.machine)
    }

    @Test
    fun settingsOpenedFromGameMenuReturnToMenuInsteadOfStartingGame() {
        val session = EmulatorSessionViewModel()
        session.installGame(testMachine(), "settings-menu-test.bin", "content://test/settings-menu-test.bin")
        session.openGameMenu()
        session.markPlaybackStopped()
        session.showSettings()
        assertEquals(AppScreen.SETTINGS, session.screen)
        session.closeSettings()
        assertEquals(AppScreen.GAME_MENU, session.screen)
        assertFalse(session.isRunning)
    }

    @Test
    fun settingsCategoriesReturnToSettingsHubThenToOriginalScreen() {
        val session = EmulatorSessionViewModel()
        session.showSettings()
        session.openAudioSettings()
        assertEquals(AppScreen.AUDIO_SETTINGS, session.screen)
        session.returnToSettingsHub()
        session.openDisplaySettings()
        assertEquals(AppScreen.DISPLAY_SETTINGS, session.screen)
        session.returnToSettingsHub()
        session.openControlsSettings()
        assertEquals(AppScreen.CONTROLS_SETTINGS, session.screen)
        session.returnToSettingsHub()
        session.openNetworkSettings()
        assertEquals(AppScreen.NETWORK_SETTINGS, session.screen)
        session.returnToSettingsHub()
        session.closeSettings()
        assertEquals(AppScreen.LIBRARY, session.screen)
    }

    private fun testMachine(): MegaDriveMachine {
        val image = ByteArray(0x400)
        put32(image, 0, 0x00FF0000)
        put32(image, 4, 0x00000200)
        image[0x200] = 0x4E.toByte()
        image[0x201] = 0x71
        "SEGA MEGA DRIVE".toByteArray().copyInto(image, 0x100)
        return MegaDriveMachine().also { it.loadCartridge("reset-test.bin", image) }
    }

    private fun put32(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value ushr 24).toByte()
        bytes[offset + 1] = (value ushr 16).toByte()
        bytes[offset + 2] = (value ushr 8).toByte()
        bytes[offset + 3] = value.toByte()
    }
}

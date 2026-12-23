package ru.megadrive.kotlin

import android.content.Context

/** Простые локальные настройки релизного интерфейса. */
class PlayerSettingsStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "mega_drive_player_settings", Context.MODE_PRIVATE
    )

    var audioVolume: Float
        get() = preferences.getFloat(KEY_AUDIO_VOLUME, 0.85f).coerceIn(0f, 1f)
        set(value) { preferences.edit().putFloat(KEY_AUDIO_VOLUME, value.coerceIn(0f, 1f)).apply() }

    var controlsScale: Float
        get() = preferences.getFloat(KEY_CONTROLS_SCALE, 1f).coerceIn(0.8f, 1.3f)
        set(value) { preferences.edit().putFloat(KEY_CONTROLS_SCALE, value.coerceIn(0.8f, 1.3f)).apply() }

    var showPerformance: Boolean
        get() = preferences.getBoolean(KEY_SHOW_PERFORMANCE, false)
        set(value) { preferences.edit().putBoolean(KEY_SHOW_PERFORMANCE, value).apply() }

    var keepScreenAwake: Boolean
        get() = preferences.getBoolean(KEY_KEEP_SCREEN_AWAKE, true)
        set(value) { preferences.edit().putBoolean(KEY_KEEP_SCREEN_AWAKE, value).apply() }

    var fitScreen: Boolean
        get() = preferences.getBoolean(KEY_FIT_SCREEN, true)
        set(value) { preferences.edit().putBoolean(KEY_FIT_SCREEN, value).apply() }

    var notifyOnError: Boolean
        get() = preferences.getBoolean(KEY_NOTIFY_ON_ERROR, true)
        set(value) { preferences.edit().putBoolean(KEY_NOTIFY_ON_ERROR, value).apply() }

    companion object {
        private const val KEY_AUDIO_VOLUME = "audio_volume"
        private const val KEY_CONTROLS_SCALE = "controls_scale"
        private const val KEY_SHOW_PERFORMANCE = "show_performance"
        private const val KEY_KEEP_SCREEN_AWAKE = "keep_screen_awake"
        private const val KEY_FIT_SCREEN = "fit_screen"
        private const val KEY_NOTIFY_ON_ERROR = "notify_on_error"
    }
}

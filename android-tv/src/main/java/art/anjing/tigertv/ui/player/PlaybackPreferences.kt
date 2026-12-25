package art.anjing.tigertv.ui.player

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import art.anjing.tigertv.core.productDefaults
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class PlaybackSettings(
    val autoNext: Boolean,
    val rememberSpeed: Boolean,
)

internal class PlaybackPreferences(context: Context) {
    private val store = context.applicationContext.getSharedPreferences("playback", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<PlaybackSettings> = _settings.asStateFlow()

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        _settings.value = readSettings()
    }

    init {
        store.registerOnSharedPreferenceChangeListener(listener)
    }

    private fun readSettings() = PlaybackSettings(
        autoNext = store.getBoolean("autoNext", productDefaults.autoNext),
        rememberSpeed = store.getBoolean("rememberSpeed", productDefaults.rememberSpeed),
    )

    var autoNext: Boolean
        get() = _settings.value.autoNext
        set(value) { store.edit { putBoolean("autoNext", value) } }

    var rememberSpeed: Boolean
        get() = _settings.value.rememberSpeed
        set(value) { store.edit { putBoolean("rememberSpeed", value) } }

    fun speed(workId: String): Float {
        if (!rememberSpeed) return 1f
        return store.getFloat("speed:$workId", 1f)
    }

    fun saveSpeed(workId: String, speed: Float) {
        if (rememberSpeed) store.edit { putFloat("speed:$workId", speed) }
    }

    companion object {
        @Volatile private var instance: PlaybackPreferences? = null
        fun of(context: Context): PlaybackPreferences = instance ?: synchronized(this) {
            instance ?: PlaybackPreferences(context).also { instance = it }
        }
    }
}

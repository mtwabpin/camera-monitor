package dev.mtwabpin.cameramonitor.session

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class Settings(
    val showNumbers: Boolean = true,
    val sound: Boolean = true,

    /** Off: photos are only taken out of the camera, so that it doesn't hang, and stay on its card. */
    val savePhotos: Boolean = true,

    /** Positive: the sound comes later in the recording. */
    val soundShiftMillis: Int = 0,
)

class SettingsStore(context: Context) {
    private val stored = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val mutable = Settings().let { default ->
        MutableStateFlow(Settings(
            showNumbers = stored.getBoolean("showNumbers", default.showNumbers),
            sound = stored.getBoolean("sound", default.sound),
            savePhotos = stored.getBoolean("savePhotos", default.savePhotos),
            soundShiftMillis = stored.getInt("soundShiftMillis", default.soundShiftMillis),
        ))
    }
    val settings: StateFlow<Settings> = mutable

    fun change(update: (Settings) -> Settings) {
        val new = update(mutable.value)
        mutable.value = new
        stored.edit {
            putBoolean("showNumbers", new.showNumbers)
            putBoolean("sound", new.sound)
            putBoolean("savePhotos", new.savePhotos)
            putInt("soundShiftMillis", new.soundShiftMillis)
        }
    }
}

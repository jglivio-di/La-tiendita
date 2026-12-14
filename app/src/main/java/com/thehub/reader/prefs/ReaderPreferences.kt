package com.thehub.reader.prefs

import android.content.Context
import com.thehub.reader.model.AutoPlaySpeed
import com.thehub.reader.model.ReaderSettings
import com.thehub.reader.model.ViewStyleMode

/**
 * Preferencias livianas del lector (SharedPreferences, sin dependencias nuevas):
 *  - ajustes de lectura (oscurecimiento, desenfoque, zoom de globos, velocidad auto-play, brillo, animaciones, separación Webtoon)
 *  - modo de vista (Guiado / Viñetas / Página / Webtoon)
 *  - onboarding gestual mostrado
 *  - última página y paso leído por cómic
 */
class ReaderPreferences(context: Context) {

    private val sp = context.applicationContext
        .getSharedPreferences("reader_prefs", Context.MODE_PRIVATE)

    var reduceMotion: Boolean
        get() = sp.getBoolean(KEY_REDUCE_MOTION, false)
        set(value) {
            sp.edit().putBoolean(KEY_REDUCE_MOTION, value).apply()
        }

    var hasSeenGestureHint: Boolean
        get() = sp.getBoolean(KEY_SEEN_GESTURE_HINT, false)
        set(value) {
            sp.edit().putBoolean(KEY_SEEN_GESTURE_HINT, value).apply()
        }

    var viewMode: ViewStyleMode
        get() = runCatching {
            ViewStyleMode.valueOf(sp.getString(KEY_VIEW_MODE, ViewStyleMode.GUIDED.name) ?: ViewStyleMode.GUIDED.name)
        }.getOrDefault(ViewStyleMode.GUIDED)
        set(value) {
            sp.edit().putString(KEY_VIEW_MODE, value.name).apply()
        }

    fun loadSettings(): ReaderSettings {
        val speedName = sp.getString(KEY_AUTO_SPEED, AutoPlaySpeed.NORMAL.name) ?: AutoPlaySpeed.NORMAL.name
        val speed = runCatching { AutoPlaySpeed.valueOf(speedName) }.getOrDefault(AutoPlaySpeed.NORMAL)
        return ReaderSettings(
            dimIntensity = sp.getFloat(KEY_DIM_INTENSITY, 0.45f).coerceIn(0.1f, 0.8f),
            blurRadiusDp = sp.getFloat(KEY_BLUR_RADIUS, 9f).coerceIn(0f, 18f),
            defaultAutoPlaySpeed = speed,
            bubbleMaxZoom = sp.getFloat(KEY_BUBBLE_MAX_ZOOM, 1.6f).coerceIn(1.3f, 2.6f),
            readerBrightness = sp.getFloat(KEY_READER_BRIGHTNESS, -1f),
            reduceMotion = reduceMotion,
            webtoonPageGapDp = sp.getFloat(KEY_WEBTOON_PAGE_GAP, 0f).coerceIn(0f, 24f),
            immersiveMode = sp.getBoolean(KEY_IMMERSIVE, true)
        )
    }

    fun saveSettings(settings: ReaderSettings) {
        sp.edit()
            .putFloat(KEY_DIM_INTENSITY, settings.dimIntensity.coerceIn(0.1f, 0.8f))
            .putFloat(KEY_BLUR_RADIUS, settings.blurRadiusDp.coerceIn(0f, 18f))
            .putString(KEY_AUTO_SPEED, settings.defaultAutoPlaySpeed.name)
            .putFloat(KEY_BUBBLE_MAX_ZOOM, settings.bubbleMaxZoom.coerceIn(1.3f, 2.6f))
            .putFloat(KEY_READER_BRIGHTNESS, settings.readerBrightness)
            .putBoolean(KEY_REDUCE_MOTION, settings.reduceMotion)
            .putFloat(KEY_WEBTOON_PAGE_GAP, settings.webtoonPageGapDp.coerceIn(0f, 24f))
            .putBoolean(KEY_IMMERSIVE, settings.immersiveMode)
            .apply()
    }

    fun lastPage(comicId: String, pageCount: Int): Int =
        sp.getInt(positionKey(comicId, pageCount), 0)
            .coerceIn(0, (pageCount - 1).coerceAtLeast(0))

    fun saveLastPage(comicId: String, pageCount: Int, page: Int) {
        sp.edit().putInt(positionKey(comicId, pageCount), page).apply()
    }

    fun lastStep(comicId: String, pageCount: Int): Int =
        sp.getInt(stepKey(comicId, pageCount), 0).coerceAtLeast(0)

    fun saveLastStep(comicId: String, pageCount: Int, step: Int) {
        sp.edit().putInt(stepKey(comicId, pageCount), step.coerceAtLeast(0)).apply()
    }

    fun savedDirection(comicId: String): com.thehub.reader.model.ReadingDirection? {
        val raw = sp.getString(directionKey(comicId), null) ?: return null
        return runCatching { com.thehub.reader.model.ReadingDirection.valueOf(raw) }.getOrNull()
    }

    fun saveDirection(comicId: String, direction: com.thehub.reader.model.ReadingDirection) {
        sp.edit().putString(directionKey(comicId), direction.name).apply()
    }

    private fun positionKey(comicId: String, pageCount: Int) = "pos_${comicId.hashCode()}_$pageCount"
    private fun stepKey(comicId: String, pageCount: Int) = "step_${comicId.hashCode()}_$pageCount"
    private fun directionKey(comicId: String) = "dir_${comicId.hashCode()}"

    private companion object {
        const val KEY_REDUCE_MOTION = "reduce_motion"
        const val KEY_SEEN_GESTURE_HINT = "seen_gesture_hint"
        const val KEY_VIEW_MODE = "view_mode"
        const val KEY_DIM_INTENSITY = "dim_intensity"
        const val KEY_BLUR_RADIUS = "blur_radius"
        const val KEY_AUTO_SPEED = "auto_speed"
        const val KEY_BUBBLE_MAX_ZOOM = "bubble_max_zoom"
        const val KEY_READER_BRIGHTNESS = "reader_brightness"
        const val KEY_WEBTOON_PAGE_GAP = "webtoon_page_gap"
        const val KEY_IMMERSIVE = "immersive_mode"
    }
}

package com.thehub.reader.prefs

import android.content.Context

/**
 * Preferencias livianas del lector (SharedPreferences, sin dependencias nuevas):
 *  - reduceMotion: sin animaciones de cámara ni "pop" (útil en pantallas NXTPAPER / e-ink).
 *  - última página leída por cómic.
 */
class ReaderPreferences(context: Context) {

    private val sp = context.applicationContext
        .getSharedPreferences("reader_prefs", Context.MODE_PRIVATE)

    var reduceMotion: Boolean
        get() = sp.getBoolean(KEY_REDUCE_MOTION, false)
        set(value) {
            sp.edit().putBoolean(KEY_REDUCE_MOTION, value).apply()
        }

    fun lastPage(comicId: String, pageCount: Int): Int =
        sp.getInt(positionKey(comicId, pageCount), 0)
            .coerceIn(0, (pageCount - 1).coerceAtLeast(0))

    fun saveLastPage(comicId: String, pageCount: Int, page: Int) {
        sp.edit().putInt(positionKey(comicId, pageCount), page).apply()
    }

    var splitSpreads: Boolean
        get() = sp.getBoolean(KEY_SPLIT_SPREADS, true)
        set(value) {
            sp.edit().putBoolean(KEY_SPLIT_SPREADS, value).apply()
        }

    /** Guarda página Y paso exacto dentro de la página. */
    fun savePosition(comicId: String, pageCount: Int, page: Int, step: Int) {
        sp.edit()
            .putInt(positionKey(comicId, pageCount), page)
            .putInt(stepKey(comicId, pageCount), step)
            .apply()
    }

    /** Paso guardado, solo si corresponde a [page] (si no, null). */
    fun lastStep(comicId: String, pageCount: Int, page: Int): Int? {
        val savedPage = sp.getInt(positionKey(comicId, pageCount), -1)
        val key = stepKey(comicId, pageCount)
        return if (savedPage == page && sp.contains(key)) sp.getInt(key, 0) else null
    }

    private fun stepKey(comicId: String, pageCount: Int) = "step_${comicId.hashCode()}_$pageCount"

    // La cantidad de páginas ayuda a no confundir dos archivos con la misma ruta/hash.
    private fun positionKey(comicId: String, pageCount: Int) = "pos_${comicId.hashCode()}_$pageCount"

    private companion object {
        const val KEY_REDUCE_MOTION = "reduce_motion"
        const val KEY_SPLIT_SPREADS = "split_spreads"
    }
}

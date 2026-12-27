package com.bee7.dayfloat

import android.content.Context
import android.content.SharedPreferences

/**
 * Small typed wrapper around SharedPreferences holding the overlay size,
 * the auto-tuck toggle and the last snapped corner.
 */
object Prefs {

    private const val PREFS_FILE = "dayfloat_prefs"
    private const val KEY_OVERLAY_SIZE = "overlay_size"
    private const val KEY_AUTO_TUCK = "auto_tuck"
    private const val KEY_CORNER = "corner"

    const val SIZE_SMALL = 0
    const val SIZE_MEDIUM = 1
    const val SIZE_LARGE = 2

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    fun getSize(context: Context): Int =
        prefs(context).getInt(KEY_OVERLAY_SIZE, SIZE_MEDIUM)

    fun setSize(context: Context, size: Int) {
        prefs(context).edit().putInt(KEY_OVERLAY_SIZE, size).apply()
    }

    fun isAutoTuck(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_TUCK, true)

    fun setAutoTuck(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_TUCK, enabled).apply()
    }

    fun getCorner(context: Context): Int =
        prefs(context).getInt(KEY_CORNER, 0)

    fun setCorner(context: Context, corner: Int) {
        prefs(context).edit().putInt(KEY_CORNER, corner).apply()
    }

    /** Scale factor applied to the 150 x 230 dp mini card. */
    fun scaleFor(context: Context): Float = when (getSize(context)) {
        SIZE_SMALL -> 0.85f
        SIZE_LARGE -> 1.30f
        else -> 1.0f
    }
}

package com.bee7.dayfloat

import android.content.Context
import android.content.SharedPreferences

/**
 * Small typed wrapper around SharedPreferences holding the floating card
 * geometry (background opacity, width, height), the auto-tuck toggle,
 * the last snapped corner, the set of device calendar IDs the user
 * wants to see on the timeline and the set of pinned event-block keys.
 */
object Prefs {

    private const val PREFS_FILE = "dayfloat_prefs"
    private const val KEY_CORNER = "corner"
    private const val KEY_OPACITY = "background_opacity"
    private const val KEY_WIDTH_DP = "card_width_dp"
    private const val KEY_HEIGHT_DP = "card_height_dp"
    private const val KEY_AUTO_TUCK = "auto_tuck"
    private const val KEY_SELECTED_CALENDARS = "selected_calendars"
    private const val KEY_CALENDARS_CONFIGURED = "calendars_configured"
    private const val KEY_PINNED_EVENTS = "pinned_event_keys"

    /** Background opacity range and default, in percent. */
    const val OPACITY_MIN = 20
    const val OPACITY_MAX = 100
    const val OPACITY_DEFAULT = 60

    /** Card width range and default, in dp. */
    const val WIDTH_MIN = 120
    const val WIDTH_MAX = 320
    const val WIDTH_DEFAULT = 170

    /** Card height range and default, in dp. */
    const val HEIGHT_MIN = 160
    const val HEIGHT_MAX = 460
    const val HEIGHT_DEFAULT = 250

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    // ------------------------------------------------------------------
    // Geometry
    // ------------------------------------------------------------------

    fun getOpacity(context: Context): Int =
        prefs(context).getInt(KEY_OPACITY, OPACITY_DEFAULT).coerceIn(OPACITY_MIN, OPACITY_MAX)

    fun setOpacity(context: Context, percent: Int) {
        prefs(context).edit().putInt(KEY_OPACITY, percent.coerceIn(OPACITY_MIN, OPACITY_MAX)).apply()
    }

    fun getWidthDp(context: Context): Int =
        prefs(context).getInt(KEY_WIDTH_DP, WIDTH_DEFAULT).coerceIn(WIDTH_MIN, WIDTH_MAX)

    fun setWidthDp(context: Context, widthDp: Int) {
        prefs(context).edit().putInt(KEY_WIDTH_DP, widthDp.coerceIn(WIDTH_MIN, WIDTH_MAX)).apply()
    }

    fun getHeightDp(context: Context): Int =
        prefs(context).getInt(KEY_HEIGHT_DP, HEIGHT_DEFAULT).coerceIn(HEIGHT_MIN, HEIGHT_MAX)

    fun setHeightDp(context: Context, heightDp: Int) {
        prefs(context).edit().putInt(KEY_HEIGHT_DP, heightDp.coerceIn(HEIGHT_MIN, HEIGHT_MAX)).apply()
    }

    // ------------------------------------------------------------------
    // Auto-tuck
    // ------------------------------------------------------------------

    fun isAutoTuck(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_TUCK, true)

    fun setAutoTuck(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_TUCK, enabled).apply()
    }

    // ------------------------------------------------------------------
    // Calendar selection
    // ------------------------------------------------------------------

    /**
     * The set of selected device calendar IDs (as strings). An empty set
     * after the user has configured selection means "show nothing".
     */
    fun getSelectedCalendarIds(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_SELECTED_CALENDARS, emptySet()) ?: emptySet()

    fun setSelectedCalendarIds(context: Context, ids: Set<String>) {
        prefs(context).edit().putStringSet(KEY_SELECTED_CALENDARS, ids).apply()
    }

    /**
     * True once the calendar list was loaded at least once and the
     * default "all calendars selected" was persisted.
     */
    fun isCalendarsConfigured(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CALENDARS_CONFIGURED, false)

    fun setCalendarsConfigured(context: Context) {
        prefs(context).edit().putBoolean(KEY_CALENDARS_CONFIGURED, true).apply()
    }

    // ------------------------------------------------------------------
    // Pinned blocks
    // ------------------------------------------------------------------

    /**
     * Keys of pinned event blocks, each formatted "title|startTimeMillis"
     * so a pin survives refreshes, reboots and provider ID churn without
     * depending on provider-side event IDs. Order is not meaningful; the
     * overlay sorts pinned blocks by start time.
     */
    fun getPinnedEventKeys(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_PINNED_EVENTS, emptySet()) ?: emptySet()

    fun setPinnedEventKeys(context: Context, keys: Set<String>) {
        prefs(context).edit().putStringSet(KEY_PINNED_EVENTS, keys).apply()
    }

    // ------------------------------------------------------------------
    // Window state
    // ------------------------------------------------------------------

    fun getCorner(context: Context): Int =
        prefs(context).getInt(KEY_CORNER, 0)

    fun setCorner(context: Context, corner: Int) {
        prefs(context).edit().putInt(KEY_CORNER, corner).apply()
    }
}

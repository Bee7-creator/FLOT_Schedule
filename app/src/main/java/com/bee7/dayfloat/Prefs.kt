package com.bee7.dayfloat

import android.content.Context
import android.content.SharedPreferences

/**
 * Small typed wrapper around SharedPreferences holding the floating card
 * geometry (background opacity, width, height), the auto-duck delay for
 * the bubble, the auto-pop-up threshold/duration near a block's end, the
 * hour-rail gutter width, the last snapped corner, the set of device
 * calendar IDs the user wants to see on the timeline, the set of pinned
 * event-block keys, the Google Calendar data source (OAuth tokens,
 * calendar selection, offline event cache) and the v2.1.5 scheduled
 * sleep / auto-wake quiet-hours window.
 *
 * Token values are only ever written or read here; they are never
 * logged anywhere in the app.
 */
object Prefs {

    private const val PREFS_FILE = "dayfloat_prefs"
    private const val KEY_CORNER = "corner"
    private const val KEY_OPACITY = "background_opacity"
    private const val KEY_WIDTH_DP = "card_width_dp"
    private const val KEY_HEIGHT_DP = "card_height_dp"
    private const val KEY_AUTO_TUCK_DELAY_SECONDS = "auto_tuck_delay_seconds"
    private const val KEY_AUTO_POPUP_THRESHOLD_SECONDS = "auto_popup_threshold_seconds"
    private const val KEY_AUTO_POPUP_EXPAND_SECONDS = "auto_popup_expand_seconds"
    private const val KEY_HOUR_RAIL_WIDTH_DP = "hour_rail_width_dp"
    private const val KEY_DOCK_MARGIN_DP = "dock_margin_dp"
    private const val KEY_SNAP_ZONE_DP = "snap_zone_dp"
    private const val KEY_FREE_X = "free_x"
    private const val KEY_FREE_Y = "free_y"
    private const val KEY_SELECTED_CALENDARS = "selected_calendars"
    private const val KEY_CALENDARS_CONFIGURED = "calendars_configured"
    private const val KEY_PINNED_EVENTS = "pinned_event_keys"
    private const val KEY_PERMISSIONS_EXPANDED = "permissions_expanded"

    // -----------------------------------------------------------------
    // Google Calendar data source
    // -----------------------------------------------------------------

    /** Which timeline data source is active: [DATA_SOURCE_LOCAL] or [DATA_SOURCE_GOOGLE]. */
    private const val KEY_DATA_SOURCE = "data_source"

    // OAuth tokens. Values are secret: never log them.
    private const val KEY_GOOGLE_ACCESS_TOKEN = "google_access_token"
    private const val KEY_GOOGLE_REFRESH_TOKEN = "google_refresh_token"
    private const val KEY_GOOGLE_TOKEN_EXPIRY = "google_token_expiry_ms"

    // In-flight PKCE authorization request (state + code verifier).
    private const val KEY_GOOGLE_PENDING_STATE = "google_pending_state"
    private const val KEY_GOOGLE_PENDING_VERIFIER = "google_pending_verifier"

    // Last human-readable OAuth sign-in failure, surfaced in the Google
    // cards instead of failing silently. Never contains token material.
    private const val KEY_GOOGLE_LAST_ERROR = "google_last_error"

    // The Google calendars the user selected in the picker.
    private const val KEY_GOOGLE_CALENDAR_IDS = "google_calendar_ids"
    private const val KEY_GOOGLE_CALENDARS_CONFIGURED = "google_calendars_configured"

    // Offline caches: calendar id -> backgroundColor JSON, and the last
    // successfully fetched Google event list as JSON.
    private const val KEY_GOOGLE_CALENDAR_COLORS = "google_calendar_colors_json"
    private const val KEY_GOOGLE_EVENTS_CACHE = "google_events_cache_json"
    private const val KEY_GOOGLE_EVENTS_CACHE_TIME = "google_events_cache_time_ms"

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

    /**
     * Distance the card AND the bubble park from an edge rail when
     * docking, in dp. 0 parks flush against the physical bezel; the same
     * value drives the bubble's edge offset so the setting applies
     * consistently to both.
     */
    const val DOCK_MARGIN_MIN = 0
    const val DOCK_MARGIN_MAX = 48
    const val DOCK_MARGIN_DEFAULT = 14

    /**
     * Release dead-zone for edge-rail docking, in dp: after a drag ends,
     * each axis springs to its nearest rail only when the card edge is
     * closer than this to that rail. 0 disables snapping entirely
     * (fully free placement).
     */
    const val SNAP_ZONE_MIN = 0
    const val SNAP_ZONE_MAX = 96
    const val SNAP_ZONE_DEFAULT = 32

    /**
     * Hour-rail gutter width inside the floating card, in dp: the slim
     * left axis with compact hour numerals. 0 hides the rail entirely
     * (blocks start at the card's 8 dp padding); larger values give the
     * rail more room and the event blocks correspondingly less.
     */
    const val HOUR_RAIL_WIDTH_MIN = 0
    const val HOUR_RAIL_WIDTH_MAX = 32
    const val HOUR_RAIL_WIDTH_DEFAULT = 14

    /** Data source values for [KEY_DATA_SOURCE]. */
    const val DATA_SOURCE_LOCAL = "local"
    const val DATA_SOURCE_GOOGLE = "google"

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
    // Hour rail (timeline gutter width)
    // ------------------------------------------------------------------

    fun getHourRailWidthDp(context: Context): Int =
        prefs(context).getInt(KEY_HOUR_RAIL_WIDTH_DP, HOUR_RAIL_WIDTH_DEFAULT)
            .coerceIn(HOUR_RAIL_WIDTH_MIN, HOUR_RAIL_WIDTH_MAX)

    fun setHourRailWidthDp(context: Context, widthDp: Int) {
        prefs(context).edit()
            .putInt(
                KEY_HOUR_RAIL_WIDTH_DP,
                widthDp.coerceIn(HOUR_RAIL_WIDTH_MIN, HOUR_RAIL_WIDTH_MAX)
            )
            .apply()
    }

    // ------------------------------------------------------------------
    // Docking (free placement + soft edge-rail snapping)
    // ------------------------------------------------------------------

    fun getDockMarginDp(context: Context): Int =
        prefs(context).getInt(KEY_DOCK_MARGIN_DP, DOCK_MARGIN_DEFAULT)
            .coerceIn(DOCK_MARGIN_MIN, DOCK_MARGIN_MAX)

    fun setDockMarginDp(context: Context, dp: Int) {
        prefs(context).edit().putInt(KEY_DOCK_MARGIN_DP, dp.coerceIn(DOCK_MARGIN_MIN, DOCK_MARGIN_MAX)).apply()
    }

    fun getSnapZoneDp(context: Context): Int =
        prefs(context).getInt(KEY_SNAP_ZONE_DP, SNAP_ZONE_DEFAULT)
            .coerceIn(SNAP_ZONE_MIN, SNAP_ZONE_MAX)

    fun setSnapZoneDp(context: Context, dp: Int) {
        prefs(context).edit().putInt(KEY_SNAP_ZONE_DP, dp.coerceIn(SNAP_ZONE_MIN, SNAP_ZONE_MAX)).apply()
    }

    // ------------------------------------------------------------------
    // Auto-duck (bubble tuck delay)
    // ------------------------------------------------------------------

    /**
     * User-selectable auto-duck delay in seconds; 0 disables auto-duck
     * entirely. The settings spinner offers Off/3s/5s/10s in the same
     * order as this array, and the overlay re-reads the value live via
     * ACTION_REFRESH_PREFS.
     */
    val AUTO_TUCK_DELAY_OPTIONS_SECONDS = intArrayOf(0, 3, 5, 10)
    const val AUTO_TUCK_DELAY_DEFAULT_SECONDS = 3

    fun getAutoTuckDelaySeconds(context: Context): Int =
        prefs(context).getInt(KEY_AUTO_TUCK_DELAY_SECONDS, AUTO_TUCK_DELAY_DEFAULT_SECONDS)

    fun setAutoTuckDelaySeconds(context: Context, seconds: Int) {
        val valid = AUTO_TUCK_DELAY_OPTIONS_SECONDS.contains(seconds)
        prefs(context).edit()
            .putInt(
                KEY_AUTO_TUCK_DELAY_SECONDS,
                if (valid) seconds else AUTO_TUCK_DELAY_DEFAULT_SECONDS
            )
            .apply()
    }

    /** Index into [AUTO_TUCK_DELAY_OPTIONS_SECONDS] for the settings spinner. */
    fun getAutoTuckDelayIndex(context: Context): Int =
        AUTO_TUCK_DELAY_OPTIONS_SECONDS.indexOf(getAutoTuckDelaySeconds(context))
            .coerceAtLeast(0)

    // ------------------------------------------------------------------
    // Auto-pop-up (expand the card near a block's end)
    // ------------------------------------------------------------------

    /**
     * User-selectable remaining-time threshold in seconds; 0 (Off)
     * disables auto-pop-up entirely. When the active block's remaining
     * time drops below this threshold and the overlay is currently a
     * bubble, the card expands automatically for
     * [getAutoPopupExpandSeconds]. The settings spinner offers
     * Off/3s/5s/10s/1m/2m in the same order as this array, and the
     * overlay re-reads the value live via ACTION_REFRESH_PREFS.
     */
    val AUTO_POPUP_THRESHOLD_OPTIONS_SECONDS = intArrayOf(0, 3, 5, 10, 60, 120)
    const val AUTO_POPUP_THRESHOLD_DEFAULT_SECONDS = 0

    fun getAutoPopupThresholdSeconds(context: Context): Int =
        prefs(context).getInt(KEY_AUTO_POPUP_THRESHOLD_SECONDS, AUTO_POPUP_THRESHOLD_DEFAULT_SECONDS)

    fun setAutoPopupThresholdSeconds(context: Context, seconds: Int) {
        val valid = AUTO_POPUP_THRESHOLD_OPTIONS_SECONDS.contains(seconds)
        prefs(context).edit()
            .putInt(
                KEY_AUTO_POPUP_THRESHOLD_SECONDS,
                if (valid) seconds else AUTO_POPUP_THRESHOLD_DEFAULT_SECONDS
            )
            .apply()
    }

    /** Index into [AUTO_POPUP_THRESHOLD_OPTIONS_SECONDS] for the settings spinner. */
    fun getAutoPopupThresholdIndex(context: Context): Int =
        AUTO_POPUP_THRESHOLD_OPTIONS_SECONDS.indexOf(getAutoPopupThresholdSeconds(context))
            .coerceAtLeast(0)

    /**
     * How long the card stays expanded after an auto-pop-up, in seconds,
     * before it returns to the bubble. Options: 3s/5s/10s/1m/2m. The
     * auto-collapse is cancelled by any user interaction (tap, drag,
     * scroll, pin toggle).
     */
    val AUTO_POPUP_EXPAND_OPTIONS_SECONDS = intArrayOf(3, 5, 10, 60, 120)
    const val AUTO_POPUP_EXPAND_DEFAULT_SECONDS = 10

    fun getAutoPopupExpandSeconds(context: Context): Int =
        prefs(context).getInt(KEY_AUTO_POPUP_EXPAND_SECONDS, AUTO_POPUP_EXPAND_DEFAULT_SECONDS)

    fun setAutoPopupExpandSeconds(context: Context, seconds: Int) {
        val valid = AUTO_POPUP_EXPAND_OPTIONS_SECONDS.contains(seconds)
        prefs(context).edit()
            .putInt(
                KEY_AUTO_POPUP_EXPAND_SECONDS,
                if (valid) seconds else AUTO_POPUP_EXPAND_DEFAULT_SECONDS
            )
            .apply()
    }

    /** Index into [AUTO_POPUP_EXPAND_OPTIONS_SECONDS] for the settings spinner. */
    fun getAutoPopupExpandIndex(context: Context): Int =
        AUTO_POPUP_EXPAND_OPTIONS_SECONDS.indexOf(getAutoPopupExpandSeconds(context))
            .coerceAtLeast(0)

    // ------------------------------------------------------------------
    // Scheduled sleep / auto-wake (v2.1.5 background quiet hours)
    // ------------------------------------------------------------------

    /**
     * The daily quiet-hours window that hides the floating timeline at
     * the sleep time and restores it at the wake time. Both times are
     * stored as minutes-from-midnight (0..1439) so window membership is
     * a pure integer comparison; sleep > wake encodes a cross-midnight
     * window (e.g. 23:30 -> 06:30) that wraps around midnight.
     */
    private const val KEY_SLEEP_SCHEDULE_ENABLED = "enabled"
    private const val KEY_SLEEP_MINUTES = "sleepMinutesFromMidnight"
    private const val KEY_WAKE_MINUTES = "wakeMinutesFromMidnight"

    private const val MINUTES_PER_DAY = 24 * 60

    /** Quiet-hours schedule defaults: enabled off, 23:30 -> 06:30. */
    const val SLEEP_ENABLED_DEFAULT = false
    const val SLEEP_MINUTES_DEFAULT = 23 * 60 + 30
    const val WAKE_MINUTES_DEFAULT = 6 * 60 + 30

    fun isSleepScheduleEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SLEEP_SCHEDULE_ENABLED, SLEEP_ENABLED_DEFAULT)

    fun setSleepScheduleEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SLEEP_SCHEDULE_ENABLED, enabled).apply()
    }

    fun getSleepMinutesFromMidnight(context: Context): Int =
        prefs(context).getInt(KEY_SLEEP_MINUTES, SLEEP_MINUTES_DEFAULT)
            .coerceIn(0, MINUTES_PER_DAY - 1)

    fun setSleepMinutesFromMidnight(context: Context, minutes: Int) {
        prefs(context).edit()
            .putInt(KEY_SLEEP_MINUTES, minutes.coerceIn(0, MINUTES_PER_DAY - 1))
            .apply()
    }

    fun getWakeMinutesFromMidnight(context: Context): Int =
        prefs(context).getInt(KEY_WAKE_MINUTES, WAKE_MINUTES_DEFAULT)
            .coerceIn(0, MINUTES_PER_DAY - 1)

    fun setWakeMinutesFromMidnight(context: Context, minutes: Int) {
        prefs(context).edit()
            .putInt(KEY_WAKE_MINUTES, minutes.coerceIn(0, MINUTES_PER_DAY - 1))
            .apply()
    }

    // ------------------------------------------------------------------
    // Settings UI state
    // ------------------------------------------------------------------

    /** Whether the collapsible Permissions section is expanded. */
    fun isPermissionsExpanded(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PERMISSIONS_EXPANDED, false)

    fun setPermissionsExpanded(context: Context, expanded: Boolean) {
        prefs(context).edit().putBoolean(KEY_PERMISSIONS_EXPANDED, expanded).apply()
    }

    // ------------------------------------------------------------------
    // Calendar selection (device provider, offline fallback source)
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
    // Data source
    // ------------------------------------------------------------------

    /** The active timeline data source; defaults to the offline device provider. */
    fun getDataSource(context: Context): String =
        prefs(context).getString(KEY_DATA_SOURCE, DATA_SOURCE_LOCAL) ?: DATA_SOURCE_LOCAL

    fun isGoogleSource(context: Context): Boolean =
        getDataSource(context) == DATA_SOURCE_GOOGLE

    fun setDataSource(context: Context, source: String) {
        val value = if (source == DATA_SOURCE_GOOGLE) DATA_SOURCE_GOOGLE else DATA_SOURCE_LOCAL
        prefs(context).edit().putString(KEY_DATA_SOURCE, value).apply()
    }

    // ------------------------------------------------------------------
    // Google OAuth tokens (secret: never logged)
    // ------------------------------------------------------------------

    fun getGoogleAccessToken(context: Context): String =
        prefs(context).getString(KEY_GOOGLE_ACCESS_TOKEN, "") ?: ""

    fun getGoogleRefreshToken(context: Context): String =
        prefs(context).getString(KEY_GOOGLE_REFRESH_TOKEN, "") ?: ""

    /** Epoch millis when the stored access token expires. */
    fun getGoogleTokenExpiry(context: Context): Long =
        prefs(context).getLong(KEY_GOOGLE_TOKEN_EXPIRY, 0L)

    /** Persists the token triple; only [GoogleAuth] should call this. */
    fun setGoogleTokens(context: Context, accessToken: String, refreshToken: String, expiryMillis: Long) {
        prefs(context).edit()
            .putString(KEY_GOOGLE_ACCESS_TOKEN, accessToken)
            .putString(KEY_GOOGLE_REFRESH_TOKEN, refreshToken)
            .putLong(KEY_GOOGLE_TOKEN_EXPIRY, expiryMillis)
            .apply()
    }

    fun clearGoogleTokens(context: Context) {
        prefs(context).edit()
            .remove(KEY_GOOGLE_ACCESS_TOKEN)
            .remove(KEY_GOOGLE_REFRESH_TOKEN)
            .remove(KEY_GOOGLE_TOKEN_EXPIRY)
            .apply()
    }

    // ------------------------------------------------------------------
    // In-flight PKCE authorization request
    // ------------------------------------------------------------------

    fun setGooglePendingAuth(context: Context, state: String, verifier: String) {
        prefs(context).edit()
            .putString(KEY_GOOGLE_PENDING_STATE, state)
            .putString(KEY_GOOGLE_PENDING_VERIFIER, verifier)
            .apply()
    }

    fun getGooglePendingState(context: Context): String =
        prefs(context).getString(KEY_GOOGLE_PENDING_STATE, "") ?: ""

    fun getGooglePendingVerifier(context: Context): String =
        prefs(context).getString(KEY_GOOGLE_PENDING_VERIFIER, "") ?: ""

    fun clearGooglePendingAuth(context: Context) {
        prefs(context).edit()
            .remove(KEY_GOOGLE_PENDING_STATE)
            .remove(KEY_GOOGLE_PENDING_VERIFIER)
            .apply()
    }

    // ------------------------------------------------------------------
    // Last OAuth sign-in error (visible, non-secret)
    // ------------------------------------------------------------------

    /** The last sign-in failure in human-readable form; empty when none. */
    fun getGoogleLastError(context: Context): String =
        prefs(context).getString(KEY_GOOGLE_LAST_ERROR, "") ?: ""

    /** Records a sign-in failure so both Google cards can display it. */
    fun setGoogleLastError(context: Context, message: String) {
        prefs(context).edit().putString(KEY_GOOGLE_LAST_ERROR, message).apply()
    }

    fun clearGoogleLastError(context: Context) {
        prefs(context).edit().remove(KEY_GOOGLE_LAST_ERROR).apply()
    }

    // ------------------------------------------------------------------
    // Google calendar selection (picker)
    // ------------------------------------------------------------------

    /** The selected Google calendar IDs (the API resource id strings). */
    fun getGoogleCalendarIds(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_GOOGLE_CALENDAR_IDS, emptySet()) ?: emptySet()

    fun setGoogleCalendarIds(context: Context, ids: Set<String>) {
        prefs(context).edit().putStringSet(KEY_GOOGLE_CALENDAR_IDS, ids).apply()
    }

    /** True once the Google picker ran at least once and a selection is persisted. */
    fun isGoogleCalendarsConfigured(context: Context): Boolean =
        prefs(context).getBoolean(KEY_GOOGLE_CALENDARS_CONFIGURED, false)

    fun setGoogleCalendarsConfigured(context: Context) {
        prefs(context).edit().putBoolean(KEY_GOOGLE_CALENDARS_CONFIGURED, true).apply()
    }

    // ------------------------------------------------------------------
    // Offline caches (calendar colors + last fetched events)
    // ------------------------------------------------------------------

    /** JSON object mapping Google calendar id -> backgroundColor hex string. */
    fun getGoogleCalendarColorsJson(context: Context): String =
        prefs(context).getString(KEY_GOOGLE_CALENDAR_COLORS, "") ?: ""

    fun setGoogleCalendarColorsJson(context: Context, json: String) {
        prefs(context).edit().putString(KEY_GOOGLE_CALENDAR_COLORS, json).apply()
    }

    /** JSON array of the last successfully fetched Google events. */
    fun getGoogleEventsCacheJson(context: Context): String =
        prefs(context).getString(KEY_GOOGLE_EVENTS_CACHE, "") ?: ""

    fun getGoogleEventsCacheTime(context: Context): Long =
        prefs(context).getLong(KEY_GOOGLE_EVENTS_CACHE_TIME, 0L)

    fun setGoogleEventsCache(context: Context, json: String, timeMillis: Long) {
        prefs(context).edit()
            .putString(KEY_GOOGLE_EVENTS_CACHE, json)
            .putLong(KEY_GOOGLE_EVENTS_CACHE_TIME, timeMillis)
            .apply()
    }

    // ------------------------------------------------------------------
    // Window state
    // ------------------------------------------------------------------

    fun getCorner(context: Context): Int =
        prefs(context).getInt(KEY_CORNER, 0)

    fun setCorner(context: Context, corner: Int) {
        prefs(context).edit().putInt(KEY_CORNER, corner).apply()
    }

    /**
     * The last free (or docked) window position in pixels relative to the
     * top-left of the display, or null if the card has never been placed
     * yet (first run falls back to the legacy corner heuristic).
     */
    fun getFreePosition(context: Context): Pair<Int, Int>? {
        val p = prefs(context)
        val x = p.getInt(KEY_FREE_X, Int.MIN_VALUE)
        val y = p.getInt(KEY_FREE_Y, Int.MIN_VALUE)
        return if (x == Int.MIN_VALUE || y == Int.MIN_VALUE) null else Pair(x, y)
    }

    fun setFreePosition(context: Context, x: Int, y: Int) {
        prefs(context).edit().putInt(KEY_FREE_X, x).putInt(KEY_FREE_Y, y).apply()
    }
}

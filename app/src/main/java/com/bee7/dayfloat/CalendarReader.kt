package com.bee7.dayfloat

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.CalendarContract
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Reads calendars and events entirely from the local device calendar
 * provider: no network access, no account login, no Google API.
 *
 * [queryCalendars] lists every calendar synced on the device (primary,
 * secondary, subscribed - nothing is filtered by IS_PRIMARY), and
 * [queryTodayEvents] expands [CalendarContract.Instances] into concrete
 * occurrences for the day, optionally restricted to the calendars the
 * user selected.
 *
 * Tablet resilience: on some OEM builds (e.g. Lenovo ZUI on Android 16)
 * the virtual Instances table can return 0 rows while the underlying
 * Events rows are perfectly readable - the provider expands instances
 * lazily and the expansion cache can lag behind sync. To stay robust:
 *  1. The Instances query is issued WITHOUT a SQL selection; the
 *     selected-calendar filter is applied in code instead, because some
 *     provider builds mishandle a CALENDAR_ID IN (...) selection against
 *     the virtual Instances table.
 *  2. When Instances truly returns nothing, a direct
 *     [CalendarContract.Events] fallback runs, including a lightweight
 *     RRULE expansion (DAILY / WEEKLY / MONTHLY / YEARLY with INTERVAL,
 *     UNTIL, COUNT and BYDAY / BYMONTHDAY) so recurring items still
 *     appear.
 *  3. A stale stored selection (calendar IDs that the provider re-issued
 *     after an account removal / sync reset) is detected and recovered
 *     instead of silently dropping every row.
 *  4. Nothing is swallowed silently: every query logs its window,
 *     selected calendar IDs and row counts under the "DayFloat" tag, and
 *     the Events fallback logs a per-reason drop breakdown so a
 *     "1980 raw, 0 usable" result names its cause immediately.
 */
object CalendarReader {

    private const val TAG = "DayFloat"

    /**
     * Occurrences spanning at least this long are treated as all-day style
     * entries and skipped: a block covering the whole day would drown the
     * mini timeline instead of helping at a glance.
     */
    private const val ALL_DAY_THRESHOLD_MS = 20L * 60L * 60L * 1000L

    /** How far back a recurring event's DTSTART may sit and still be expanded (covers yearly rules). */
    private const val RECURRENCE_LOOKBACK_MS = 370L * 24L * 60L * 60L * 1000L

    /** Hard iteration cap for RRULE expansion so a malformed rule can never spin forever. */
    private const val RECURRENCE_MAX_ITERATIONS = 5_000

    private const val WEEK_MS = 7L * 24L * 60L * 60L * 1000L

    private const val HOUR_MS = 60L * 60L * 1000L

    /**
     * Soft, dark-card-friendly palette used when an event carries neither
     * an EVENT_COLOR nor a CALENDAR_COLOR (typical for ICSx-5 ".ics"
     * imports and other local calendars). Values are tuned to stay
     * readable on the #121418 floating card.
     */
    private val SOFT_PALETTE = intArrayOf(
        0xFF8AB4F8.toInt(), // soft blue
        0xFF81C995.toInt(), // soft green
        0xFFFDD663.toInt(), // soft yellow
        0xFFFCAD70.toInt(), // soft orange
        0xFFF28B82.toInt(), // soft red
        0xFFC58AF9.toInt(), // soft purple
        0xFF78D9EC.toInt(), // soft cyan
        0xFFF6A6C9.toInt()  // soft pink
    )

    /** Keyword to color mapping, applied before the hash-based palette pick. */
    private val KEYWORD_COLORS: List<Pair<List<String>, Int>> = listOf(
        listOf("meeting", "standup", "sync", "call", "interview", "work", "office") to 0xFF8AB4F8.toInt(),
        listOf("gym", "workout", "run", "yoga", "health", "walk") to 0xFF81C995.toInt(),
        listOf("lunch", "dinner", "breakfast", "coffee", "meal", "food") to 0xFFFDD663.toInt(),
        listOf("errand", "shop", "grocery", "bill", "chores") to 0xFFFCAD70.toInt(),
        listOf("doctor", "dentist", "appointment", "deadline", "urgent", "exam") to 0xFFF28B82.toInt(),
        listOf("study", "class", "lecture", "course", "read") to 0xFFC58AF9.toInt(),
        listOf("travel", "flight", "train", "trip", "commute") to 0xFF78D9EC.toInt(),
        listOf("birthday", "party", "anniversary", "family") to 0xFFF6A6C9.toInt()
    )

    /**
     * Per-reason drop counters for the Events fallback. The summary is
     * logged every refresh so "raw N, kept 0" always names the reason(s).
     */
    private class DropStats {
        var calendarId = 0      // dropped: calendar not in the user's selection
        var deleted = 0         // dropped: DELETED != 0 (pending provider deletion)
        var cancelled = 0       // dropped: STATUS == CANCELED
        var missingDtStart = 0  // dropped: DTSTART null or <= 0
        var outOfWindow = 0     // dropped: does not overlap the queried day
        var allDay = 0          // dropped: span >= 20h (all-day style)
        var zeroLength = 0      // dropped: end <= begin after duration fix-ups
        var rruleNoMatch = 0    // recurring rule expanded but no occurrence landed in the window
        var rruleUnknown = 0    // unsupported FREQ; only the original occurrence was tried
        var blankTitle = 0      // informational only: blank titles are KEPT as "Event"
        var kept = 0

        fun summary(): String =
            "drops[calendarId=$calendarId, deleted=$deleted, cancelled=$cancelled, " +
                "missingDtStart=$missingDtStart, outOfWindow=$outOfWindow, allDay=$allDay, " +
                "zeroLength=$zeroLength, rruleNoMatch=$rruleNoMatch, rruleUnknown=$rruleUnknown] " +
                "kept=$kept" +
                (if (blankTitle > 0) " blankTitleKept=$blankTitle" else "")
    }

    /** One BYDAY entry: the weekday plus an optional nth-ordinal (2TU, -1FR). */
    private data class ByDayEntry(val ordinal: Int?, val dayOfWeek: Int)

    /**
     * One occurrence on the floating timeline. Google-sourced events carry
     * optional provenance fields (all defaulted, so every existing
     * positional construction keeps compiling): [labelId] is the event's
     * `eventLabelId` when a custom label color resolved, [colorId] the
     * official per-event palette key and [hex] the resolved #RRGGBB -
     * they are persisted in the offline snapshot so cache-first renders
     * keep the same colors without a network call. Local-provider events
     * leave them null. [description] carries the event body text (when
     * the source has one) for the tap-to-open detail mini-window; it
     * defaults to empty so no construction site has to change.
     */
    data class DayEvent(
        val title: String,
        val color: Int,
        val begin: Long,
        val end: Long,
        val labelId: String? = null,
        val colorId: String? = null,
        val hex: String? = null,
        val description: String = ""
    )

    /** A calendar synced on this device, for the settings-screen picker. */
    data class DeviceCalendar(
        val id: Long,
        val displayName: String,
        val accountName: String,
        val color: Int
    )

    /** Raw Instances row: kept separate so the calendar filter runs in code. */
    private data class EventRow(
        val calendarId: Long,
        val title: String,
        val color: Int,
        val begin: Long,
        val end: Long,
        val description: String
    )

    fun hasCalendarPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    fun startOfDay(millis: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = millis
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    fun endOfDay(startMillis: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = startMillis
        cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    /**
     * Lists every calendar available locally on the device. Queries
     * [CalendarContract.Calendars.CONTENT_URI] with selection = null and
     * selectionArgs = null, and deliberately does NOT filter by VISIBLE,
     * SYNC_EVENTS, IS_PRIMARY or OWNER_ACCOUNT, so every single raw row
     * in Android's Calendar Storage is returned - Google accounts,
     * "PC sync", device/local calendars, subscribed calendars,
     * hidden calendars, everything. Returns an empty list only when
     * permission is missing or the provider is unavailable; never throws.
     */
    fun queryCalendars(context: Context): List<DeviceCalendar> {
        val calendars = ArrayList<DeviceCalendar>()
        if (!hasCalendarPermission(context)) {
            Log.w(TAG, "queryCalendars: READ_CALENDAR not granted, returning empty")
            return calendars
        }

        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.CALENDAR_COLOR
        )

        val cursor: Cursor? = try {
            context.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                projection,
                null,
                null,
                CalendarContract.Calendars.CALENDAR_DISPLAY_NAME + " ASC"
            )
        } catch (t: Throwable) {
            Log.w(TAG, "queryCalendars: provider query threw", t)
            null
        }

        cursor?.use { c ->
            val idIdx = c.getColumnIndex(CalendarContract.Calendars._ID)
            val nameIdx = c.getColumnIndex(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME)
            val accountIdx = c.getColumnIndex(CalendarContract.Calendars.ACCOUNT_NAME)
            val colorIdx = c.getColumnIndex(CalendarContract.Calendars.CALENDAR_COLOR)

            while (c.moveToNext()) {
                if (idIdx < 0) continue
                val id = c.getLong(idIdx)
                val name = if (nameIdx >= 0) c.getString(nameIdx) ?: "" else ""
                val account = if (accountIdx >= 0) c.getString(accountIdx) ?: "" else ""
                val color = if (colorIdx >= 0) c.getInt(colorIdx) else 0
                calendars.add(
                    DeviceCalendar(
                        id = id,
                        displayName = name.ifBlank { "Calendar $id" },
                        accountName = account,
                        color = color
                    )
                )
            }
        }
        Log.d(
            TAG,
            "queryCalendars: ${calendars.size} calendar(s) [" +
                calendars.joinToString { "${it.id}:${it.displayName}" } + "]"
        )
        return calendars
    }

    /**
     * The set of calendar IDs currently present in the provider, or null
     * when the query fails (stale-selection validation is then skipped).
     */
    private fun currentCalendarIds(context: Context): Set<Long>? {
        if (!hasCalendarPermission(context)) return null
        val ids = HashSet<Long>()
        val cursor: Cursor? = try {
            context.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars._ID),
                null,
                null,
                null
            )
        } catch (t: Throwable) {
            Log.w(TAG, "currentCalendarIds: provider query threw", t)
            null
        }
        cursor?.use { c ->
            val idIdx = c.getColumnIndex(CalendarContract.Calendars._ID)
            if (idIdx >= 0) {
                while (c.moveToNext()) ids.add(c.getLong(idIdx))
            }
        }
        return ids
    }

    /**
     * Queries every occurrence overlapping [dayStartMillis, dayEndMillis).
     * Restricted to [selectedCalendarIds] when that set is non-null; a
     * non-null EMPTY set means the user unchecked every calendar, so no
     * events are returned. Returns an empty list when permission is
     * missing or the provider is unavailable; never throws.
     */
    fun queryTodayEvents(
        context: Context,
        dayStartMillis: Long,
        dayEndMillis: Long,
        selectedCalendarIds: Set<String>? = null
    ): List<DayEvent> {
        if (!hasCalendarPermission(context)) {
            Log.w(TAG, "queryTodayEvents: READ_CALENDAR not granted, returning empty")
            return emptyList()
        }
        if (selectedCalendarIds != null && selectedCalendarIds.isEmpty()) {
            Log.d(TAG, "queryTodayEvents: every calendar deselected, returning empty")
            return emptyList()
        }

        var allowedIds: Set<Long>? = selectedCalendarIds
            ?.mapNotNull { it.toLongOrNull() }
            ?.toSet()
        if (selectedCalendarIds != null && (allowedIds == null || allowedIds.isEmpty())) {
            Log.w(TAG, "queryTodayEvents: selection $selectedCalendarIds has no numeric ids")
            return emptyList()
        }

        // Stale-selection guard: the provider RE-ISSUES calendar IDs when
        // accounts are removed/re-added or sync is reset, so the stored
        // selection can end up referencing IDs that no longer exist. If
        // the stored selection matches none of the currently present IDs,
        // every provider row would be dropped by the calendar filter and
        // the card would stay empty forever. Recover by showing ALL
        // calendars and say so loudly.
        if (allowedIds != null) {
            val presentIds = currentCalendarIds(context)
            if (presentIds != null && presentIds.isNotEmpty() &&
                allowedIds.none { it in presentIds }
            ) {
                Log.w(
                    TAG,
                    "queryTodayEvents: stored selection $allowedIds matches NONE of the " +
                        "${presentIds.size} current calendar IDs $presentIds - stale selection " +
                        "(account/sync reset?). Showing ALL calendars instead."
                )
                allowedIds = null
            }
        }

        Log.d(
            TAG,
            "queryTodayEvents: window [$dayStartMillis .. $dayEndMillis] " +
                "selected=${allowedIds ?: "ALL"}"
        )

        // 1) Expansion table first. No SQL selection: some provider builds
        //    mishandle CALENDAR_ID IN (...) against the virtual Instances
        //    table, so the filter is applied in code below.
        val rows = queryInstances(context, dayStartMillis, dayEndMillis)
        Log.d(TAG, "queryTodayEvents: Instances returned ${rows.size} usable row(s)")

        if (rows.isEmpty()) {
            // 2) Resilience fallback: the underlying Events rows are often
            //    still readable when Instances expansion lags or fails.
            Log.w(
                TAG,
                "queryTodayEvents: Instances empty - falling back to Events table " +
                    "(window $dayStartMillis .. $dayEndMillis)"
            )
            val fallback = queryEventsDirect(context, dayStartMillis, dayEndMillis, allowedIds)
            Log.d(TAG, "queryTodayEvents: Events fallback returned ${fallback.size} event(s)")
            return fallback
        }

        val events = ArrayList<DayEvent>(rows.size)
        for (row in rows) {
            if (allowedIds != null && row.calendarId !in allowedIds) continue
            events.add(
                DayEvent(
                    row.title, row.color, row.begin, row.end,
                    description = row.description
                )
            )
        }
        Log.d(TAG, "queryTodayEvents: ${events.size} event(s) after calendar filter")
        events.sortBy { it.begin }
        return events
    }

    /**
     * Expands [CalendarContract.Instances] for the given range WITHOUT a
     * SQL selection. Applies only the structural filters that are safe at
     * this stage (zero-length rows, all-day style rows >= 20h); the
     * user-selected calendar filter is applied by the caller in code.
     */
    private fun queryInstances(
        context: Context,
        dayStartMillis: Long,
        dayEndMillis: Long
    ): List<EventRow> {
        val rows = ArrayList<EventRow>()
        val rangeUri = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(rangeUri, dayStartMillis)
        ContentUris.appendId(rangeUri, dayEndMillis)

        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.DISPLAY_COLOR,
            CalendarContract.Instances.CALENDAR_COLOR,
            CalendarContract.Instances.CALENDAR_ID,
            CalendarContract.Instances.DESCRIPTION
        )

        val cursor: Cursor? = try {
            context.contentResolver.query(
                rangeUri.build(),
                projection,
                null,
                null,
                CalendarContract.Instances.BEGIN + " ASC"
            )
        } catch (t: Throwable) {
            Log.w(TAG, "queryInstances: provider query threw", t)
            null
        }

        cursor?.use { c ->
            val titleIdx = c.getColumnIndex(CalendarContract.Instances.TITLE)
            val beginIdx = c.getColumnIndex(CalendarContract.Instances.BEGIN)
            val endIdx = c.getColumnIndex(CalendarContract.Instances.END)
            val displayIdx = c.getColumnIndex(CalendarContract.Instances.DISPLAY_COLOR)
            val calendarColorIdx = c.getColumnIndex(CalendarContract.Instances.CALENDAR_COLOR)
            val calendarIdIdx = c.getColumnIndex(CalendarContract.Instances.CALENDAR_ID)
            val descIdx = c.getColumnIndex(CalendarContract.Instances.DESCRIPTION)

            var rawRowCount = 0
            while (c.moveToNext()) {
                rawRowCount++
                val begin = if (beginIdx >= 0) c.getLong(beginIdx) else 0L
                val end = if (endIdx >= 0) c.getLong(endIdx) else begin
                if (end <= begin) continue
                if (end - begin >= ALL_DAY_THRESHOLD_MS) continue

                val title = if (titleIdx >= 0) c.getString(titleIdx) ?: "" else ""
                val description = if (descIdx >= 0) c.getString(descIdx) ?: "" else ""

                // Native per-event color first, then the calendar color,
                // then a deterministic keyword/palette fallback.
                var color = 0
                if (displayIdx >= 0) color = c.getInt(displayIdx)
                if (color == 0 && calendarColorIdx >= 0) color = c.getInt(calendarColorIdx)
                if (color == 0) color = fallbackColor(title)

                val calendarId = if (calendarIdIdx >= 0) c.getLong(calendarIdIdx) else 0L
                rows.add(
                    EventRow(
                        calendarId, title.ifBlank { "Event" }, color, begin, end,
                        description
                    )
                )
            }
            Log.d(
                TAG,
                "queryInstances: provider returned $rawRowCount raw row(s), " +
                    "${rows.size} usable after structural filters"
            )
        }
        return rows
    }

    /**
     * Direct fallback query against [CalendarContract.Events] used when
     * the Instances virtual table comes back empty. Includes a lightweight
     * RRULE expansion (DAILY / WEEKLY / MONTHLY / YEARLY with INTERVAL,
     * UNTIL, COUNT, BYDAY and BYMONTHDAY) so recurring items still appear
     * even though the provider is not asked to expand anything here.
     *
     * Every dropped row is counted per reason and logged, and up to five
     * raw rows are logged verbatim (calendar ID, title, DTSTART, RRULE)
     * so "raw N, kept 0" can be diagnosed from a single logcat capture.
     */
    private fun queryEventsDirect(
        context: Context,
        dayStartMillis: Long,
        dayEndMillis: Long,
        allowedCalendarIds: Set<Long>?
    ): List<DayEvent> {
        val events = ArrayList<DayEvent>()

        val projection = arrayOf(
            CalendarContract.Events.TITLE,
            CalendarContract.Events.DTSTART,
            CalendarContract.Events.DTEND,
            CalendarContract.Events.DURATION,
            CalendarContract.Events.RRULE,
            CalendarContract.Events.CALENDAR_ID,
            CalendarContract.Events.CALENDAR_COLOR,
            CalendarContract.Events.EVENT_COLOR,
            CalendarContract.Events.STATUS,
            CalendarContract.Events.DELETED,
            CalendarContract.Events.DESCRIPTION
        )

        // Bound the history scan to the recurrence look-back window so a
        // daily event that started years ago is still expanded, while the
        // query does not have to walk the entire provider. DELETED is NOT
        // filtered in SQL so the drop counter can count it explicitly.
        val selection = "(DTSTART >= ?) AND (DTSTART <= ?)"
        val selectionArgs = arrayOf(
            (dayStartMillis - RECURRENCE_LOOKBACK_MS).toString(),
            dayEndMillis.toString()
        )

        val cursor: Cursor? = try {
            context.contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                CalendarContract.Events.DTSTART + " ASC"
            )
        } catch (t: Throwable) {
            Log.w(TAG, "queryEventsDirect: provider query threw", t)
            null
        }

        cursor?.use { c ->
            val titleIdx = c.getColumnIndex(CalendarContract.Events.TITLE)
            val dtStartIdx = c.getColumnIndex(CalendarContract.Events.DTSTART)
            val dtEndIdx = c.getColumnIndex(CalendarContract.Events.DTEND)
            val durationIdx = c.getColumnIndex(CalendarContract.Events.DURATION)
            val rruleIdx = c.getColumnIndex(CalendarContract.Events.RRULE)
            val calendarIdIdx = c.getColumnIndex(CalendarContract.Events.CALENDAR_ID)
            val calendarColorIdx = c.getColumnIndex(CalendarContract.Events.CALENDAR_COLOR)
            val eventColorIdx = c.getColumnIndex(CalendarContract.Events.EVENT_COLOR)
            val statusIdx = c.getColumnIndex(CalendarContract.Events.STATUS)
            val deletedIdx = c.getColumnIndex(CalendarContract.Events.DELETED)
            val descIdx = c.getColumnIndex(CalendarContract.Events.DESCRIPTION)

            val stats = DropStats()
            val presentIds = sortedSetOf<Long>()
            val sampleFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            var rawRowCount = 0
            var samples = 0

            while (c.moveToNext()) {
                rawRowCount++

                val calendarId = if (calendarIdIdx >= 0) c.getLong(calendarIdIdx) else 0L
                presentIds.add(calendarId)

                if (allowedCalendarIds != null && calendarId !in allowedCalendarIds) {
                    stats.calendarId++
                    continue
                }

                if (deletedIdx >= 0 && c.getInt(deletedIdx) != 0) {
                    stats.deleted++
                    continue
                }

                if (statusIdx >= 0 && !c.isNull(statusIdx) &&
                    c.getInt(statusIdx) == CalendarContract.Events.STATUS_CANCELED
                ) {
                    stats.cancelled++
                    continue
                }

                val begin = if (dtStartIdx >= 0 && !c.isNull(dtStartIdx)) c.getLong(dtStartIdx) else 0L
                if (begin <= 0L) {
                    stats.missingDtStart++
                    continue
                }

                val title = if (titleIdx >= 0) c.getString(titleIdx) ?: "" else ""
                if (title.isBlank()) stats.blankTitle++
                val description = if (descIdx >= 0) c.getString(descIdx) ?: "" else ""

                // Log the first few raw rows verbatim so the provider's
                // actual data shape (DTSTART epoch, RRULE text, calendar
                // IDs) is visible in logcat without extra tooling.
                if (samples < 5) {
                    samples++
                    val sampleDtEnd = if (dtEndIdx >= 0 && !c.isNull(dtEndIdx)) c.getLong(dtEndIdx) else 0L
                    val sampleRrule = if (rruleIdx >= 0) c.getString(rruleIdx)?.trim() ?: "" else ""
                    Log.d(
                        TAG,
                        "queryEventsDirect: sample#$samples calId=$calendarId " +
                            "title='${title.ifBlank { "<blank>" }}' " +
                            "dtStart=${sampleFormat.format(Date(begin))} " +
                            "dtEnd=${if (sampleDtEnd > 0) sampleFormat.format(Date(sampleDtEnd)) else "0"} " +
                            "rrule='$sampleRrule'"
                    )
                }

                val dtEnd = if (dtEndIdx >= 0 && !c.isNull(dtEndIdx)) c.getLong(dtEndIdx) else 0L
                val durationText = if (durationIdx >= 0) c.getString(durationIdx) ?: "" else ""
                // Recurring events often have DTEND == null / 0; then use
                // DURATION, and fall back to a 1h default. A parsed duration
                // of <= 0 is floored to 1h so instant rows still render.
                var duration = when {
                    dtEnd > begin -> dtEnd - begin
                    durationText.isNotBlank() -> parseDuration(durationText)
                    else -> HOUR_MS
                }
                if (duration <= 0L) duration = HOUR_MS

                var color = 0
                if (eventColorIdx >= 0) color = c.getInt(eventColorIdx)
                if (color == 0 && calendarColorIdx >= 0) color = c.getInt(calendarColorIdx)
                if (color == 0) color = fallbackColor(title)

                val rrule = if (rruleIdx >= 0) c.getString(rruleIdx)?.trim() ?: "" else ""
                if (rrule.isEmpty()) {
                    addIfRelevant(
                        events, title, color, begin, begin + duration,
                        dayStartMillis, dayEndMillis, stats, description
                    )
                } else {
                    val before = events.size
                    expandRecurring(
                        rrule, begin, duration, title, color,
                        dayStartMillis, dayEndMillis, events, stats, description
                    )
                    if (events.size == before) stats.rruleNoMatch++
                }
            }

            Log.d(
                TAG,
                "queryEventsDirect: provider returned $rawRowCount raw row(s); " +
                    "calendar IDs present=$presentIds; allowed=${allowedCalendarIds ?: "ALL"}"
            )
            Log.d(TAG, "queryEventsDirect: ${events.size} usable event(s); ${stats.summary()}")
            if (rawRowCount > 0 && events.isEmpty()) {
                Log.w(
                    TAG,
                    "queryEventsDirect: ALL $rawRowCount raw row(s) dropped - ${stats.summary()} " +
                        "allowed=${allowedCalendarIds ?: "ALL"} presentIds=$presentIds"
                )
            }
        }
        events.sortBy { it.begin }
        return events
    }

    /**
     * Shared structural filters for candidate occurrences: zero-length,
     * overlap with the day window, all-day style blocks (>= 20h).
     * Returns true when the occurrence was added so callers can
     * attribute drops to [stats].
     */
    private fun addIfRelevant(
        out: MutableList<DayEvent>,
        title: String,
        color: Int,
        begin: Long,
        end: Long,
        dayStartMillis: Long,
        dayEndMillis: Long,
        stats: DropStats? = null,
        description: String = ""
    ): Boolean {
        if (end <= begin) {
            stats?.zeroLength++
            return false
        }
        if (end <= dayStartMillis || begin >= dayEndMillis) {
            stats?.outOfWindow++
            return false
        }
        if (end - begin >= ALL_DAY_THRESHOLD_MS) {
            stats?.allDay++
            return false
        }
        out.add(DayEvent(title.ifBlank { "Event" }, color, begin, end, description = description))
        stats?.kept++
        return true
    }

    /**
     * Minimal RRULE expansion. Supports FREQ = DAILY / WEEKLY / MONTHLY /
     * YEARLY, INTERVAL, UNTIL, COUNT, weekly/daily BYDAY and MONTHLY
     * BYDAY (with ordinals) / BYMONTHDAY (with negatives). Anything the
     * parser does not understand degrades gracefully: the rule's first
     * occurrence is still shown as a single event and counted as
     * rruleUnknown.
     */
    private fun expandRecurring(
        rrule: String,
        dtstart: Long,
        duration: Long,
        title: String,
        color: Int,
        dayStartMillis: Long,
        dayEndMillis: Long,
        out: MutableList<DayEvent>,
        stats: DropStats,
        description: String = ""
    ) {
        val parts = HashMap<String, String>()
        for (piece in rrule.uppercase(Locale.US).split(";")) {
            val idx = piece.indexOf('=')
            if (idx > 0) parts[piece.substring(0, idx).trim()] = piece.substring(idx + 1).trim()
        }

        val freq = parts["FREQ"]
        if (freq.isNullOrEmpty() || freq !in setOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY")) {
            // Unknown rule: at least surface the original occurrence.
            stats.rruleUnknown++
            addIfRelevant(
                out, title, color, dtstart, dtstart + duration,
                dayStartMillis, dayEndMillis, stats, description
            )
            return
        }

        val interval = parts["INTERVAL"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val until = parts["UNTIL"]?.let { parseRruleUntil(it) } ?: Long.MAX_VALUE
        val count = parts["COUNT"]?.toIntOrNull() ?: -1
        val byDayEntries = parseByDay(parts["BYDAY"] ?: "")
        val weeklyDays = byDayEntries.map { it.dayOfWeek }.toSet()
        val byMonthDay = parts["BYMONTHDAY"]
            ?.split(',')
            ?.mapNotNull { it.toIntOrNull() }
            ?.toSet()
            ?: emptySet()

        val cal = Calendar.getInstance()
        cal.timeInMillis = dtstart
        var occurrences = 0
        var iterations = 0

        while (iterations++ < RECURRENCE_MAX_ITERATIONS) {
            val candidate = cal.timeInMillis
            if (candidate > until || candidate >= dayEndMillis) break

            val isOccurrence = when (freq) {
                "DAILY" ->
                    // "Every weekday" arrives as FREQ=DAILY;BYDAY=MO,TU,...
                    weeklyDays.isEmpty() || cal.get(Calendar.DAY_OF_WEEK) in weeklyDays
                "WEEKLY" ->
                    if (weeklyDays.isEmpty()) {
                        true
                    } else {
                        cal.get(Calendar.DAY_OF_WEEK) in weeklyDays &&
                            (((candidate - dtstart) / WEEK_MS).toInt() % interval == 0)
                    }
                "MONTHLY" -> when {
                    byMonthDay.isNotEmpty() -> monthDayMatches(cal, byMonthDay)
                    byDayEntries.isNotEmpty() -> byDayEntries.any { entry ->
                        cal.get(Calendar.DAY_OF_WEEK) == entry.dayOfWeek &&
                            (entry.ordinal == null ||
                                (if (entry.ordinal > 0) {
                                    weekdayIndexFromStart(candidate) == entry.ordinal
                                } else {
                                    weekdayIndexFromEnd(candidate) == -entry.ordinal
                                }))
                    }
                    else -> true
                }
                else -> true
            }

            if (isOccurrence) {
                occurrences++
                addIfRelevant(
                    out, title, color, candidate, candidate + duration,
                    dayStartMillis, dayEndMillis, stats, description
                )
                if (count > 0 && occurrences >= count) break
            }

            when (freq) {
                "DAILY" -> cal.add(Calendar.DAY_OF_YEAR, interval)
                "WEEKLY" ->
                    if (weeklyDays.isEmpty()) cal.add(Calendar.WEEK_OF_YEAR, interval)
                    else cal.add(Calendar.DAY_OF_YEAR, 1)
                "MONTHLY" -> cal.add(Calendar.MONTH, interval)
                "YEARLY" -> cal.add(Calendar.YEAR, interval)
            }
        }
    }

    /**
     * Parses an RRULE UNTIL value (yyyyMMdd, yyyyMMddTHHmmss, optionally
     * with a trailing Z). Per RFC 5545 an UNTIL WITHOUT 'Z' is expressed
     * in the event's local time, so it must NOT be read as UTC - reading
     * it as UTC shifts the cutoff by the UTC offset (5.5h in India) and
     * silently drops occurrences on the boundary day. A date-only UNTIL
     * means that whole local day (23:59:59 local).
     */
    private fun parseRruleUntil(raw: String): Long = try {
        val cleaned = raw.trim().uppercase(Locale.US).replace("-", "")
        val isUtc = cleaned.endsWith("Z")
        val body = if (isUtc) cleaned.dropLast(1) else cleaned
        val datePart = body.substringBefore('T')
        val cal =
            if (isUtc) Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            else Calendar.getInstance()
        cal.clear()
        cal.set(
            datePart.substring(0, 4).toInt(),
            datePart.substring(4, 6).toInt() - 1,
            datePart.substring(6, 8).toInt()
        )
        val timePart = if (body.contains('T')) body.substringAfter('T') else null
        if (timePart != null && timePart.length >= 6) {
            cal.set(Calendar.HOUR_OF_DAY, timePart.substring(0, 2).toInt())
            cal.set(Calendar.MINUTE, timePart.substring(2, 4).toInt())
            cal.set(Calendar.SECOND, timePart.substring(4, 6).toInt())
        } else {
            cal.set(Calendar.HOUR_OF_DAY, 23)
            cal.set(Calendar.MINUTE, 59)
            cal.set(Calendar.SECOND, 59)
        }
        cal.timeInMillis
    } catch (t: Throwable) {
        Log.w(TAG, "parseRruleUntil: could not parse '$raw', ignoring UNTIL", t)
        Long.MAX_VALUE
    }

    /** Parses an RRULE BYDAY list ("MO,WE", "2TU,-1FR") into weekday + optional ordinal entries. */
    private fun parseByDay(value: String): List<ByDayEntry> =
        value.split(',')
            .mapNotNull { token ->
                val t = token.trim().uppercase(Locale.US)
                if (t.length < 2) return@mapNotNull null
                val day = byDayToDayOfWeek(t) ?: return@mapNotNull null
                val ordText = t.dropLast(2)
                val ordinal = when {
                    ordText.isEmpty() -> null
                    else -> ordText.toIntOrNull() ?: return@mapNotNull null
                }
                ByDayEntry(ordinal, day)
            }

    /** BYMONTHDAY match, supporting negative values (-1 = last day of the month). */
    private fun monthDayMatches(cal: Calendar, byMonthDay: Set<Int>): Boolean {
        val dom = cal.get(Calendar.DAY_OF_MONTH)
        val lastDom = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        return byMonthDay.any { md -> if (md > 0) md == dom else lastDom + md + 1 == dom }
    }

    /** 1st, 2nd, 3rd... occurrence of the candidate's weekday within its month. */
    private fun weekdayIndexFromStart(millis: Long): Int {
        val cal = Calendar.getInstance()
        cal.timeInMillis = millis
        return (cal.get(Calendar.DAY_OF_MONTH) - 1) / 7 + 1
    }

    /** Last, second-to-last... occurrence of the candidate's weekday within its month. */
    private fun weekdayIndexFromEnd(millis: Long): Int {
        val cal = Calendar.getInstance()
        cal.timeInMillis = millis
        val dom = cal.get(Calendar.DAY_OF_MONTH)
        val lastDom = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        return (lastDom - dom) / 7 + 1
    }

    private val DURATION_PATTERN =
        Regex("^P(?:(\\d+)W)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?$")

    /** Parses an RFC 2445 DURATION string such as PT1H30M or P1D. */
    private fun parseDuration(raw: String): Long = try {
        val match = DURATION_PATTERN.matchEntire(raw.trim().uppercase(Locale.US))
        if (match == null) {
            HOUR_MS
        } else {
            val g = match.groupValues
            val weeks = g[1].toLongOrNull() ?: 0L
            val days = g[2].toLongOrNull() ?: 0L
            val hours = g[3].toLongOrNull() ?: 0L
            val minutes = g[4].toLongOrNull() ?: 0L
            val seconds = g[5].toLongOrNull() ?: 0L
            ((weeks * 7L + days) * 24L + hours) * HOUR_MS +
                (minutes * 60L + seconds) * 1000L
        }
    } catch (t: Throwable) {
        HOUR_MS
    }

    /** Maps an RRULE BYDAY code (MO..SU, tolerating -1MO style ordinals) to a Calendar day. */
    private fun byDayToDayOfWeek(code: String): Int? = when (code.trim().uppercase(Locale.US).takeLast(2)) {
        "MO" -> Calendar.MONDAY
        "TU" -> Calendar.TUESDAY
        "WE" -> Calendar.WEDNESDAY
        "TH" -> Calendar.THURSDAY
        "FR" -> Calendar.FRIDAY
        "SA" -> Calendar.SATURDAY
        "SU" -> Calendar.SUNDAY
        else -> null
    }

    /**
     * Deterministic color for events without any provider color:
     * keyword match first (e.g. "gym" -> green, "meeting" -> blue), then a
     * stable hash pick from the soft palette so the same title always gets
     * the same color across refreshes.
     */
    internal fun fallbackColor(title: String): Int {
        val lower = title.lowercase(Locale.US)
        for ((keywords, color) in KEYWORD_COLORS) {
            for (keyword in keywords) {
                if (lower.contains(keyword)) return color
            }
        }
        return SOFT_PALETTE[(title.hashCode() and 0x7FFFFFFF) % SOFT_PALETTE.size]
    }
}

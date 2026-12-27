package com.bee7.dayfloat

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.CalendarContract
import android.util.Log
import java.util.Calendar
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
 *     UNTIL, COUNT and weekly BYDAY) so recurring items still appear.
 *  3. Nothing is swallowed silently: every query logs its window,
 *     selected calendar IDs and row counts under the "DayFloat" tag.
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

    data class DayEvent(
        val title: String,
        val color: Int,
        val begin: Long,
        val end: Long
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
        val end: Long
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
     * permission is missing or the provider is unavailable; never
     * throws.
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

        val allowedIds: Set<Long>? = selectedCalendarIds
            ?.mapNotNull { it.toLongOrNull() }
            ?.toSet()
        if (selectedCalendarIds != null && (allowedIds == null || allowedIds.isEmpty())) {
            Log.w(TAG, "queryTodayEvents: selection $selectedCalendarIds has no numeric ids")
            return emptyList()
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
            events.add(DayEvent(row.title, row.color, row.begin, row.end))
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
            CalendarContract.Instances.CALENDAR_ID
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

            var rawRowCount = 0
            while (c.moveToNext()) {
                rawRowCount++
                val begin = if (beginIdx >= 0) c.getLong(beginIdx) else 0L
                val end = if (endIdx >= 0) c.getLong(endIdx) else begin
                if (end <= begin) continue
                if (end - begin >= ALL_DAY_THRESHOLD_MS) continue

                val title = if (titleIdx >= 0) c.getString(titleIdx) ?: "" else ""

                // Native per-event color first, then the calendar color,
                // then a deterministic keyword/palette fallback.
                var color = 0
                if (displayIdx >= 0) color = c.getInt(displayIdx)
                if (color == 0 && calendarColorIdx >= 0) color = c.getInt(calendarColorIdx)
                if (color == 0) color = fallbackColor(title)

                val calendarId = if (calendarIdIdx >= 0) c.getLong(calendarIdIdx) else 0L
                rows.add(EventRow(calendarId, title.ifBlank { "Event" }, color, begin, end))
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
     * UNTIL, COUNT and weekly BYDAY) so recurring items still appear even
     * though the provider is not asked to expand anything here.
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
            CalendarContract.Events.EVENT_COLOR
        )

        // Bound the history scan to the recurrence look-back window so a
        // daily event that started years ago is still expanded, while the
        // query does not have to walk the entire provider.
        val selection = "(DELETED=0) AND (DTSTART >= ?) AND (DTSTART <= ?)"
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

            var rawRowCount = 0
            while (c.moveToNext()) {
                rawRowCount++

                if (allowedCalendarIds != null && calendarIdIdx >= 0) {
                    val calendarId = c.getLong(calendarIdIdx)
                    if (calendarId !in allowedCalendarIds) continue
                }

                val begin = if (dtStartIdx >= 0 && !c.isNull(dtStartIdx)) c.getLong(dtStartIdx) else 0L
                if (begin <= 0L) continue
                val title = if (titleIdx >= 0) c.getString(titleIdx) ?: "" else ""

                val dtEnd = if (dtEndIdx >= 0 && !c.isNull(dtEndIdx)) c.getLong(dtEndIdx) else 0L
                val durationText = if (durationIdx >= 0) c.getString(durationIdx) ?: "" else ""
                val duration = when {
                    dtEnd > begin -> dtEnd - begin
                    durationText.isNotBlank() -> parseDuration(durationText)
                    else -> HOUR_MS
                }

                var color = 0
                if (eventColorIdx >= 0) color = c.getInt(eventColorIdx)
                if (color == 0 && calendarColorIdx >= 0) color = c.getInt(calendarColorIdx)
                if (color == 0) color = fallbackColor(title)

                val rrule = if (rruleIdx >= 0) c.getString(rruleIdx)?.trim() ?: "" else ""
                if (rrule.isEmpty()) {
                    addIfRelevant(events, title, color, begin, begin + duration, dayStartMillis, dayEndMillis)
                } else {
                    expandRecurring(
                        rrule, begin, duration, title, color,
                        dayStartMillis, dayEndMillis, events
                    )
                }
            }
            Log.d(
                TAG,
                "queryEventsDirect: provider returned $rawRowCount raw row(s), " +
                    "${events.size} usable event(s)"
            )
        }
        events.sortBy { it.begin }
        return events
    }

    /** Shared structural filters: overlap with the day window and skip all-day style blocks. */
    private fun addIfRelevant(
        out: MutableList<DayEvent>,
        title: String,
        color: Int,
        begin: Long,
        end: Long,
        dayStartMillis: Long,
        dayEndMillis: Long
    ) {
        if (end <= begin) return
        if (end <= dayStartMillis || begin >= dayEndMillis) return
        if (end - begin >= ALL_DAY_THRESHOLD_MS) return
        out.add(DayEvent(title.ifBlank { "Event" }, color, begin, end))
    }

    /**
     * Minimal RRULE expansion. Supports FREQ = DAILY / WEEKLY / MONTHLY /
     * YEARLY, INTERVAL, UNTIL, COUNT and BYDAY (for WEEKLY). Anything the
     * parser does not understand degrades gracefully: the rule's first
     * occurrence is still shown as a single event.
     */
    private fun expandRecurring(
        rrule: String,
        dtstart: Long,
        duration: Long,
        title: String,
        color: Int,
        dayStartMillis: Long,
        dayEndMillis: Long,
        out: MutableList<DayEvent>
    ) {
        val parts = HashMap<String, String>()
        for (piece in rrule.uppercase(Locale.US).split(";")) {
            val idx = piece.indexOf('=')
            if (idx > 0) parts[piece.substring(0, idx).trim()] = piece.substring(idx + 1).trim()
        }

        val freq = parts["FREQ"]
        if (freq.isNullOrEmpty() || freq !in setOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY")) {
            // Unknown rule: at least surface the original occurrence.
            addIfRelevant(out, title, color, dtstart, dtstart + duration, dayStartMillis, dayEndMillis)
            return
        }

        val interval = parts["INTERVAL"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val until = parts["UNTIL"]?.let { parseRruleUntil(it) } ?: Long.MAX_VALUE
        val count = parts["COUNT"]?.toIntOrNull() ?: -1
        val byDay = parts["BYDAY"]
            ?.split(',')
            ?.mapNotNull { byDayToDayOfWeek(it) }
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
                "WEEKLY" ->
                    if (byDay.isEmpty()) {
                        true
                    } else {
                        dayOfWeekOf(candidate) in byDay &&
                            (((candidate - dtstart) / WEEK_MS).toInt() % interval == 0)
                    }
                else -> true
            }

            if (isOccurrence) {
                occurrences++
                addIfRelevant(out, title, color, candidate, candidate + duration, dayStartMillis, dayEndMillis)
                if (count > 0 && occurrences >= count) break
            }

            when (freq) {
                "DAILY" -> cal.add(Calendar.DAY_OF_YEAR, interval)
                "WEEKLY" ->
                    if (byDay.isEmpty()) cal.add(Calendar.WEEK_OF_YEAR, interval)
                    else cal.add(Calendar.DAY_OF_YEAR, 1)
                "MONTHLY" -> cal.add(Calendar.MONTH, interval)
                "YEARLY" -> cal.add(Calendar.YEAR, interval)
            }
        }
    }

    /** Parses an RRULE UNTIL value (yyyyMMdd, yyyyMMddTHHmmss, optionally with Z). */
    private fun parseRruleUntil(raw: String): Long = try {
        val cleaned = raw.trim().uppercase(Locale.US).replace("-", "")
        val datePart = cleaned.substringBefore('T')
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.clear()
        cal.set(
            datePart.substring(0, 4).toInt(),
            datePart.substring(4, 6).toInt() - 1,
            datePart.substring(6, 8).toInt()
        )
        val timePart = if (cleaned.contains('T')) cleaned.substringAfter('T').trimEnd('Z') else null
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

    private fun dayOfWeekOf(millis: Long): Int {
        val cal = Calendar.getInstance()
        cal.timeInMillis = millis
        return cal.get(Calendar.DAY_OF_WEEK)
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

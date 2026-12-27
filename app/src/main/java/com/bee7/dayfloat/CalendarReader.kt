package com.bee7.dayfloat

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.CalendarContract
import java.util.Calendar

/**
 * Reads calendars and events entirely from the local device calendar
 * provider: no network access, no account login, no Google API.
 *
 * [queryCalendars] lists every calendar synced on the device (primary,
 * secondary, subscribed - nothing is filtered by IS_PRIMARY), and
 * [queryTodayEvents] expands [CalendarContract.Instances] into concrete
 * occurrences for the day, optionally restricted to the calendars the
 * user selected.
 */
object CalendarReader {

    /**
     * Occurrences spanning at least this long are treated as all-day style
     * entries and skipped: a block covering the whole day would drown the
     * mini timeline instead of helping at a glance.
     */
    private const val ALL_DAY_THRESHOLD_MS = 20L * 60L * 60L * 1000L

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
        if (!hasCalendarPermission(context)) return calendars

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
        return calendars
    }

    /**
     * Queries every occurrence overlapping [dayStartMillis, dayEndMillis)
     * from [CalendarContract.Instances], restricted to
     * [selectedCalendarIds] when that set is non-null. The selection is
     * ONLY the CALENDAR_ID IN (...) clause - it deliberately does NOT
     * filter by VISIBLE = 1 (or by SYNC_EVENTS / IS_PRIMARY), so events
     * on calendars marked hidden or non-primary still show up. An empty
     * non-null set means the user unchecked every calendar, so no events
     * are returned. Returns an empty list when permission is missing or
     * the provider is unavailable; never throws.
     */
    fun queryTodayEvents(
        context: Context,
        dayStartMillis: Long,
        dayEndMillis: Long,
        selectedCalendarIds: Set<String>? = null
    ): List<DayEvent> {
        val events = ArrayList<DayEvent>()
        if (!hasCalendarPermission(context)) return events

        if (selectedCalendarIds != null && selectedCalendarIds.isEmpty()) return events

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

        var selection: String? = null
        var selectionArgs: Array<String>? = null
        if (selectedCalendarIds != null) {
            val ids = selectedCalendarIds.mapNotNull { it.toLongOrNull() }
            if (ids.isEmpty()) return events
            val placeholders = ids.joinToString(",") { "?" }
            selection = "(" + CalendarContract.Instances.CALENDAR_ID + " IN (" + placeholders + "))"
            selectionArgs = ids.map { it.toString() }.toTypedArray()
        }

        val cursor: Cursor? = try {
            context.contentResolver.query(
                rangeUri.build(),
                projection,
                selection,
                selectionArgs,
                CalendarContract.Instances.BEGIN + " ASC"
            )
        } catch (t: Throwable) {
            null
        }

        cursor?.use { c ->
            val titleIdx = c.getColumnIndex(CalendarContract.Instances.TITLE)
            val beginIdx = c.getColumnIndex(CalendarContract.Instances.BEGIN)
            val endIdx = c.getColumnIndex(CalendarContract.Instances.END)
            val displayIdx = c.getColumnIndex(CalendarContract.Instances.DISPLAY_COLOR)
            val calendarIdx = c.getColumnIndex(CalendarContract.Instances.CALENDAR_COLOR)

            while (c.moveToNext()) {
                val begin = if (beginIdx >= 0) c.getLong(beginIdx) else 0L
                val end = if (endIdx >= 0) c.getLong(endIdx) else begin
                if (end <= begin) continue
                if (end - begin >= ALL_DAY_THRESHOLD_MS) continue

                val title = if (titleIdx >= 0) c.getString(titleIdx) ?: "" else ""

                var color = 0
                if (displayIdx >= 0) color = c.getInt(displayIdx)
                if (color == 0 && calendarIdx >= 0) color = c.getInt(calendarIdx)

                events.add(DayEvent(title.ifBlank { "Event" }, color, begin, end))
            }
        }
        return events
    }
}

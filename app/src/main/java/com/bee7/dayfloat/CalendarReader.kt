package com.bee7.dayfloat

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.CalendarContract
import java.util.Calendar

/**
 * Reads today's calendar events through [CalendarContract.Instances], so
 * recurring events are expanded into concrete occurrences for the day.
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
     * Queries every occurrence overlapping [dayStartMillis, dayEndMillis).
     * Returns an empty list when permission is missing or the provider is
     * unavailable; never throws.
     */
    fun queryTodayEvents(
        context: Context,
        dayStartMillis: Long,
        dayEndMillis: Long
    ): List<DayEvent> {
        val events = ArrayList<DayEvent>()
        if (!hasCalendarPermission(context)) return events

        val rangeUri = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(rangeUri, dayStartMillis)
        ContentUris.appendId(rangeUri, dayEndMillis)

        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.DISPLAY_COLOR,
            CalendarContract.Instances.CALENDAR_COLOR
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

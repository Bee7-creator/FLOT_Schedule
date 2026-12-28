package com.bee7.dayfloat

import android.content.Context
import android.graphics.Color
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

/**
 * Minimal Google Calendar API v3 REST client (no external dependency:
 * HttpURLConnection + org.json).
 *
 *  - [listCalendars] reads `users/me/calendarList` (with nextPageToken
 *    paging) as the picker's data source and caches each calendar's
 *    backgroundColor in [Prefs] so event fetches can resolve colors
 *    without an extra request.
 *  - [fetchTodayEvents] reads the `events` endpoint per selected calendar
 *    with `singleEvents=true&orderBy=startTime&timeMin&timeMax` and
 *    `eventLabelVersion=1` (so each event carries its `eventLabelId`),
 *    follows `nextPageToken`, maps the official `colorId` 1-11 palette
 *    with a fallback to the calendar's `backgroundColor` (then to
 *    DayFloat's own keyword/hash palette), skips all-day style blocks and
 *    returns plain [CalendarReader.DayEvent]s so the overlay needs no
 *    changes. Additionally, custom event-label colors are loaded for the
 *    selected calendars via [EventLabelClient] (id -> backgroundColor
 *    map) and take precedence over the standard palette.
 *  - [loadCachedEvents] serves the last successful fetch as the offline
 *    fallback when the network is unavailable.
 */
object GoogleCalendarClient {

    private const val TAG = "DayFloat"

    private const val CALENDAR_LIST_URL = "https://www.googleapis.com/calendar/v3/users/me/calendarList"
    private const val EVENTS_URL_PREFIX = "https://www.googleapis.com/calendar/v3/calendars/"
    private const val MAX_RESULTS = 250
    private const val HTTP_TIMEOUT_MS = 15_000

    /** Same rule as CalendarReader: blocks spanning >= 20h drown the mini timeline. */
    private const val ALL_DAY_THRESHOLD_MS = 20L * 60L * 60L * 1000L

    /**
     * `eventLabelVersion=1` on events.list makes Google return each event's
     * custom label reference (`eventLabelId`), which is resolved against
     * the [EventLabelClient] label map (label id -> backgroundColor).
     */
    private const val EVENT_LABEL_VERSION = 1

    /**
     * Official Google Calendar event colors (calendarId 1-11 from the
     * calendar.colors.get API), as opaque Android color ints.
     */
    private val COLOR_ID_MAP: Map<String, Int> = mapOf(
        "1" to 0xFF7986CB.toInt(), // Lavender
        "2" to 0xFF33B679.toInt(), // Sage
        "3" to 0xFF8E24AA.toInt(), // Grape
        "4" to 0xFFE67C73.toInt(), // Flamingo
        "5" to 0xFFF6BF26.toInt(), // Banana
        "6" to 0xFFF4511E.toInt(), // Tangerine
        "7" to 0xFF039BE5.toInt(), // Peacock
        "8" to 0xFF616161.toInt(), // Graphite
        "9" to 0xFF3F51B5.toInt(), // Blueberry
        "10" to 0xFF0B8043.toInt(), // Basil
        "11" to 0xFFD50000.toInt() // Tomato
    )

    /** A calendar from users/me/calendarList, for the picker UI. */
    data class GoogleCalendar(
        val id: String,
        val summary: String,
        val accountName: String,
        val colorId: String,
        val backgroundColor: String,
        val isPrimary: Boolean
    ) {
        /** Best-effort Android color int for the picker row dot. */
        fun colorInt(): Int = try {
            Color.parseColor(backgroundColor)
        } catch (t: Throwable) {
            colorId.toIntOrNull()?.let { COLOR_ID_MAP[it.toString()] } ?: 0xFF8AB4F8.toInt()
        }
    }

    // ------------------------------------------------------------------
    // calendarList.list - picker source
    // ------------------------------------------------------------------

    /**
     * Lists every calendar on the user's Google account. Throws on network
     * or auth failure so the picker can show the error; also refreshes the
     * persisted calendar-color cache used by [fetchTodayEvents].
     */
    @Throws
    fun listCalendars(context: Context): List<GoogleCalendar> {
        val token = GoogleAuth.ensureFreshAccessToken(context)
            ?: throw IOException("Not signed in to Google Calendar")

        val calendars = ArrayList<GoogleCalendar>()
        var pageToken: String? = null
        do {
            val url = CALENDAR_LIST_URL +
                "?maxResults=" + MAX_RESULTS +
                (pageToken?.let { "&pageToken=" + URLEncoder.encode(it, "UTF-8") } ?: "")
            val json = getJson(url, token)
            val items = json.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                calendars.add(
                    GoogleCalendar(
                        id = item.optString("id", ""),
                        summary = item.optString("summary", "").ifBlank { "Calendar" },
                        accountName = item.optString("accountName", ""),
                        colorId = item.optString("colorId", ""),
                        backgroundColor = item.optString("backgroundColor", ""),
                        isPrimary = item.optBoolean("primary", false)
                    )
                )
            }
            pageToken = json.optString("nextPageToken", "").ifBlank { null }
        } while (pageToken != null)

        saveCalendarColors(context, calendars)
        Log.d(TAG, "calendarList: ${calendars.size} calendar(s) fetched")
        return calendars
    }

    /** Persists id -> backgroundColor so event fetches can resolve colors offline. */
    fun saveCalendarColors(context: Context, calendars: List<GoogleCalendar>) {
        val json = JSONObject()
        for (calendar in calendars) {
            if (calendar.id.isNotBlank()) json.put(calendar.id, calendar.backgroundColor)
        }
        Prefs.setGoogleCalendarColorsJson(context, json.toString())
    }

    // ------------------------------------------------------------------
    // events.list - today's occurrences per selected calendar
    // ------------------------------------------------------------------

    /**
     * Fetches today's occurrences for [calendarIds] (null = all calendars
     * on the account) between [dayStartMillis] and [dayEndMillis), and
     * persists them to the offline cache before returning.
     *
     * Custom event-label colors are loaded for the same selected calendars
     * from the Apps Script web app ([EventLabelClient], id -> backgroundColor
     * map; strictly best-effort: failures only log) and override the
     * standard palette for events that carry a matching label (via the
     * `eventLabelId` returned by Google thanks to `eventLabelVersion=1`).
     *
     * @throws IOException on missing token, network or HTTP failure -
     * callers fall back to [loadCachedEvents] / the device provider.
     */
    @Throws
    fun fetchTodayEvents(
        context: Context,
        dayStartMillis: Long,
        dayEndMillis: Long,
        calendarIds: Set<String>?
    ): List<CalendarReader.DayEvent> {
        val token = GoogleAuth.ensureFreshAccessToken(context)
            ?: throw IOException("Not signed in to Google Calendar")
        if (calendarIds != null && calendarIds.isEmpty()) {
            Log.d(TAG, "Google fetch: every calendar deselected, returning empty")
            return emptyList()
        }

        val calendarColors = try {
            JSONObject(Prefs.getGoogleCalendarColorsJson(context).ifBlank { "{}" })
        } catch (t: Throwable) {
            JSONObject()
        }

        val ids: List<String> = calendarIds?.filter { it.isNotBlank() }
            ?: calendarColors.keys().asSequence().toList()
        if (ids.isEmpty()) {
            Log.d(TAG, "Google fetch: no calendar ids known yet")
            return emptyList()
        }

        // Custom event-label colors (Apps Script web app) for exactly the
        // selected calendars. Strictly best-effort: [EventLabelClient] never
        // throws here, so a broken or unauthorized web app only logs a
        // warning and normal syncing with the standard colors continues
        // exactly as before.
        EventLabelClient.debugProbeSandbox(context)
        val labelSnapshot = EventLabelClient.snapshotForCalendars(context, ids)

        val timeMin = URLEncoder.encode(Instant.ofEpochMilli(dayStartMillis).toString(), "UTF-8")
        val timeMax = URLEncoder.encode(Instant.ofEpochMilli(dayEndMillis).toString(), "UTF-8")

        val events = ArrayList<CalendarReader.DayEvent>()
        for (calendarId in ids) {
            val background = try {
                Color.parseColor(calendarColors.optString(calendarId, ""))
            } catch (t: Throwable) {
                0
            }
            var pageToken: String? = null
            do {
                val url = EVENTS_URL_PREFIX + URLEncoder.encode(calendarId, "UTF-8") +
                    "/events" +
                    "?singleEvents=true" +
                    "&orderBy=startTime" +
                    "&timeMin=$timeMin" +
                    "&timeMax=$timeMax" +
                    "&maxResults=$MAX_RESULTS" +
                    "&eventLabelVersion=$EVENT_LABEL_VERSION" +
                    (pageToken?.let { "&pageToken=" + URLEncoder.encode(it, "UTF-8") } ?: "")
                val json = try {
                    getJson(url, token)
                } catch (t: Throwable) {
                    // One unreadable calendar (revoke, hidden, deleted) must not
                    // kill the whole refresh; keep the rest.
                    Log.w(TAG, "Google events fetch failed for a calendar: ${t.message}")
                    break
                }
                val items = json.optJSONArray("items") ?: JSONArray()
                for (i in 0 until items.length()) {
                    parseEvent(items.getJSONObject(i), background, labelSnapshot)?.let { events.add(it) }
                }
                pageToken = json.optString("nextPageToken", "").ifBlank { null }
            } while (pageToken != null)
        }

        events.sortBy { it.begin }
        cacheEvents(context, events)
        Log.d(TAG, "Google fetch: ${events.size} event(s) for window $dayStartMillis..$dayEndMillis")
        return events
    }

    /** Maps one events.list item to a DayEvent, or null when it must be skipped. */
    private fun parseEvent(
        item: JSONObject,
        calendarBackground: Int,
        labelSnapshot: EventLabelClient.LabelSnapshot
    ): CalendarReader.DayEvent? {
        if (item.optString("status", "") == "cancelled") return null

        val start = item.optJSONObject("start") ?: return null
        val end = item.optJSONObject("end") ?: return null
        val begin = parseRfc3339(start)
        val endMillis = parseRfc3339(end)
        if (begin <= 0L || endMillis <= begin) return null
        if (endMillis - begin >= ALL_DAY_THRESHOLD_MS) return null

        val title = item.optString("summary", "").ifBlank { "Event" }
        val eventId = item.optString("id", "")

        // Custom event-label color first (resolved from the event's
        // `eventLabelId` / extendedProperties against the label map), then
        // the official per-event colorId, then the calendar backgroundColor,
        // then DayFloat's own deterministic keyword/hash fallback.
        val colorId = item.optString("colorId", "")
        val color = labelSnapshot.colorForEvent(eventId, item)
            ?: COLOR_ID_MAP[colorId]
            ?: calendarBackground.takeIf { it != 0 }
            ?: CalendarReader.fallbackColor(title)

        return CalendarReader.DayEvent(title, color, begin, endMillis)
    }

    /** Parses an RFC3339 dateTime (with offset) or a plain all-day date. */
    private fun parseRfc3339(node: JSONObject): Long {
        val dateTime = node.optString("dateTime", "")
        if (dateTime.isNotBlank()) {
            return try {
                OffsetDateTime.parse(dateTime).toInstant().toEpochMilli()
            } catch (t: Throwable) {
                Log.w(TAG, "Unparseable Google dateTime, skipping event")
                0L
            }
        }
        val date = node.optString("date", "")
        if (date.isNotBlank()) {
            return try {
                LocalDate.parse(date).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            } catch (t: Throwable) {
                0L
            }
        }
        return 0L
    }

    // ------------------------------------------------------------------
    // Offline cache
    // ------------------------------------------------------------------

    private fun cacheEvents(context: Context, events: List<CalendarReader.DayEvent>) {
        val array = JSONArray()
        for (event in events) {
            array.put(
                JSONObject()
                    .put("t", event.title)
                    .put("c", event.color)
                    .put("b", event.begin)
                    .put("e", event.end)
            )
        }
        Prefs.setGoogleEventsCache(context, array.toString(), System.currentTimeMillis())
    }

    /**
     * The last successfully fetched Google events, for offline fallback.
     * Returns an empty list when no cache exists (or it is corrupt).
     */
    fun loadCachedEvents(context: Context): List<CalendarReader.DayEvent> {
        val json = Prefs.getGoogleEventsCacheJson(context)
        if (json.isBlank()) return emptyList()
        val events = ArrayList<CalendarReader.DayEvent>()
        try {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val begin = item.optLong("b", 0L)
                val end = item.optLong("e", 0L)
                if (end <= begin) continue
                events.add(
                    CalendarReader.DayEvent(
                        item.optString("t", "Event"),
                        item.optInt("c", 0),
                        begin,
                        end
                    )
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Google events cache corrupt - ignoring", t)
            return emptyList()
        }
        return events
    }

    // ------------------------------------------------------------------
    // Low-level HTTP
    // ------------------------------------------------------------------

    @Throws
    private fun getJson(url: String, accessToken: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = HTTP_TIMEOUT_MS
            connection.readTimeout = HTTP_TIMEOUT_MS
            connection.setRequestProperty("Authorization", "Bearer $accessToken")
            val status = connection.responseCode
            if (status !in 200..299) {
                throw IOException("HTTP $status from ${url.substringBefore('?')}")
            }
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            return JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }
}

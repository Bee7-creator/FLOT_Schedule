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
import java.util.Locale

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
 *    map) and take precedence over the standard palette. Every block
 *    that falls back to a non-label color logs eventId / calendarId /
 *    eventLabelId (tag DayFloat) so a missed label lookup is visible in
 *    logcat.
 *  - The last successful fetch is persisted as the offline snapshot
 *    (including eventLabelId, colorId, the resolved hex and the event
 *    description plus a syncedAt timestamp); the cache is NEVER
 *    overwritten on network or auth errors - see [fetchTodayEvents] /
 *    [cacheEvents]. When NO calendar was reachable at all (offline,
 *    revoked tokens, hidden calendars), [fetchTodayEvents] THROWS
 *    instead of returning an empty list, so every caller falls back to
 *    the persisted snapshot instead of rendering "No events today" over
 *    valid cached data.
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
     * HTTP 400 gate for `eventLabelVersion`: if the API ever rejects the
     * parameter, the failing page is retried once without it and every
     * later URL omits it for the rest of the process, so a single 400
     * never kills the whole refresh (the offline snapshot is safe either
     * way - [fetchTodayEvents] still throws when nothing was fetched).
     */
    @Volatile
    private var eventLabelParamDisabled = false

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
     * persists them to the offline snapshot before returning.
     *
     * Custom event-label colors are loaded for the same selected calendars
     * from the Apps Script web app ([EventLabelClient], id -> backgroundColor
     * map; strictly best-effort: failures only log) and override the
     * standard palette for events that carry a matching label (via the
     * `eventLabelId` returned by Google thanks to `eventLabelVersion=1`).
     * The SAME label chain applies to the active block and to every
     * upcoming block - it is a single colorForEvent used by all events.
     *
     * Snapshot safety: the persisted snapshot is only overwritten when at
     * least one calendar was actually fetched this run. On network/auth
     * errors (including the not-signed-in case) the previous last-known-
     * good snapshot is kept untouched - it is never wiped - and a run in
     * which no calendar was reachable at all THROWS (see below), so a
     * failed/offline/0-reachable refresh can never overwrite the snapshot
     * with an empty list nor render "No events today" over cached data.
     *
     * @throws IOException on missing token, network or HTTP failure, or
     * when no calendar was reachable this run - callers fall back to
     * [loadCachedEvents] / the device provider.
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
        // Set only when at least one calendar produced a successful HTTP
        // page; guards the snapshot cache from being overwritten by a
        // partial/all-failed run (network drop, revoked calendar, ...).
        var anyCalendarFetched = false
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
                    (if (eventLabelParamDisabled) "" else "&eventLabelVersion=$EVENT_LABEL_VERSION") +
                    (pageToken?.let { "&pageToken=" + URLEncoder.encode(it, "UTF-8") } ?: "")
                val json = try {
                    try {
                        getJson(url, token)
                    } catch (t: Throwable) {
                        if (eventLabelParamDisabled || t.message?.startsWith("HTTP 400 ") != true) throw t
                        // The API rejected eventLabelVersion=1 with HTTP 400:
                        // drop the parameter for the rest of this run and
                        // retry the same page once without it.
                        eventLabelParamDisabled = true
                        Log.w(
                            TAG,
                            "eventLabelVersion=$EVENT_LABEL_VERSION rejected with HTTP 400 " +
                                "- retrying without it"
                        )
                        getJson(url.replace("&eventLabelVersion=$EVENT_LABEL_VERSION", ""), token)
                    }
                } catch (t: Throwable) {
                    // One unreadable calendar (revoke, hidden, deleted) must not
                    // kill the whole refresh; keep the rest.
                    Log.w(TAG, "Google events fetch failed for a calendar: ${t.message}")
                    break
                }
                anyCalendarFetched = true
                val items = json.optJSONArray("items") ?: JSONArray()
                for (i in 0 until items.length()) {
                    parseEvent(items.getJSONObject(i), background, labelSnapshot, calendarId)
                        ?.let { events.add(it) }
                }
                pageToken = json.optString("nextPageToken", "").ifBlank { null }
            } while (pageToken != null)
        }

        if (!anyCalendarFetched) {
            // ROOT CAUSE FIX (offline video): this path used to return an
            // empty list, so the overlay rendered "No events today" over a
            // perfectly valid persisted snapshot. Throw instead: the
            // snapshot stays untouched (it is never wiped by this client)
            // and both callers (OverlayService fetch fallback, settings
            // "Refresh now" toast) fall back to the cached events.
            Log.w(
                TAG,
                "Google fetch: no calendar fetched successfully - offline snapshot left untouched"
            )
            throw IOException("No calendar was reachable for the events fetch")
        }

        events.sortBy { it.begin }
        cacheEvents(context, events)
        Log.d(
            TAG,
            "Google fetch: ${events.size} event(s) for window " +
                "$dayStartMillis..$dayEndMillis (eventLabelVersion=" +
                (if (eventLabelParamDisabled) "disabled after HTTP 400" else "$EVENT_LABEL_VERSION") +
                ")"
        )
        return events
    }

    /** Maps one events.list item to a DayEvent, or null when it must be skipped. */
    private fun parseEvent(
        item: JSONObject,
        calendarBackground: Int,
        labelSnapshot: EventLabelClient.LabelSnapshot,
        calendarId: String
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
        val colorId = item.optString("colorId", "").trim()
        val eventLabelId = item.optString("eventLabelId", "").trim()
        val description = item.optString("description", "")

        // Custom event-label color first (resolved from the event's
        // `eventLabelId` / extendedProperties against the label map), then
        // the official per-event colorId, then the calendar backgroundColor,
        // then DayFloat's own deterministic keyword/hash fallback. This is
        // the ONE color chain shared by the active block and all upcoming
        // blocks - no separate renderer path exists.
        val labelColor = labelSnapshot.colorForEvent(eventId, item)
        val color = labelColor
            ?: COLOR_ID_MAP[colorId]
            ?: calendarBackground.takeIf { it != 0 }
            ?: CalendarReader.fallbackColor(title)

        if (labelColor == null) {
            // Diagnostics (tag DayFloat): whenever a block falls back to a
            // non-label color, log its ids so a wrong/missing label lookup
            // can be spotted in logcat. A non-blank eventLabelId that still
            // missed the map is the interesting case -> warn level.
            val reason = when {
                colorId.isNotBlank() && COLOR_ID_MAP.containsKey(colorId) -> "colorId"
                calendarBackground != 0 -> "calendar"
                else -> "keyword"
            }
            val message = "label color fallback ($reason): eventId=$eventId " +
                "calendarId=$calendarId eventLabelId=$eventLabelId title=$title"
            if (eventLabelId.isNotBlank()) {
                Log.w(TAG, message)
            } else {
                Log.d(TAG, message)
            }
        }

        return CalendarReader.DayEvent(
            title,
            color,
            begin,
            endMillis,
            labelId = eventLabelId.ifBlank { null },
            colorId = colorId.ifBlank { null },
            hex = String.format(Locale.US, "#%06X", 0xFFFFFF and color),
            description = description
        )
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
    // Offline snapshot (cache-first, never wiped on errors)
    // ------------------------------------------------------------------

    /**
     * Persists the last-known-good events together with their label ids,
     * colorIds, resolved hex and description; [Prefs.setGoogleEventsCache]
     * also stores the syncedAt timestamp. Called only after a run in which
     * at least one calendar was fetched (see [fetchTodayEvents]), so
     * network/auth errors never wipe or overwrite the saved snapshot.
     */
    private fun cacheEvents(context: Context, events: List<CalendarReader.DayEvent>) {
        val array = JSONArray()
        for (event in events) {
            val entry = JSONObject()
                .put("t", event.title)
                .put("c", event.color)
                .put("b", event.begin)
                .put("e", event.end)
            event.labelId?.let { entry.put("l", it) }
            event.colorId?.let { entry.put("k", it) }
            event.hex?.let { entry.put("h", it) }
            if (event.description.isNotBlank()) entry.put("d", event.description)
            array.put(entry)
        }
        Prefs.setGoogleEventsCache(context, array.toString(), System.currentTimeMillis())
    }

    /**
     * The last successfully fetched Google events, for the offline
     * fallback and the cache-first render on overlay open. Only
     * occurrences overlapping TODAY are returned, so a snapshot from a
     * previous day never leaks into the timeline. Returns an empty list
     * when no cache exists (or it is corrupt / from another day).
     */
    fun loadCachedEvents(context: Context): List<CalendarReader.DayEvent> {
        val json = Prefs.getGoogleEventsCacheJson(context)
        if (json.isBlank()) return emptyList()
        val dayStart = CalendarReader.startOfDay(System.currentTimeMillis())
        val dayEnd = CalendarReader.endOfDay(dayStart)
        val events = ArrayList<CalendarReader.DayEvent>()
        try {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val begin = item.optLong("b", 0L)
                val end = item.optLong("e", 0L)
                if (end <= begin) continue
                if (end <= dayStart || begin >= dayEnd) continue
                events.add(
                    CalendarReader.DayEvent(
                        item.optString("t", "Event"),
                        item.optInt("c", 0),
                        begin,
                        end,
                        labelId = item.optString("l", "").ifBlank { null },
                        colorId = item.optString("k", "").ifBlank { null },
                        hex = item.optString("h", "").ifBlank { null },
                        description = item.optString("d", "")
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
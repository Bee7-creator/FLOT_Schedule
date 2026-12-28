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
import java.util.concurrent.ConcurrentHashMap

/**
 * Label ids are matched trimmed + lowercased EVERYWHERE: the Apps Script
 * payload builds the maps with normalized keys and every lookup (top-level
 * `eventLabelId`, extendedProperties) normalizes the same way, so a
 * "UUID" vs "uuid " style difference can never drop an upcoming block
 * back to its colorId/calendar color.
 */
private fun normalizeLabelId(raw: String): String = raw.trim().lowercase()

/**
 * Client for the custom event-label-color Apps Script web app.
 *
 * The web app exposes two operations:
 *
 *  1. GET  <execUrl>?calendarId=<calendarId>
 *       -> JSON {"eventLabels": [{"id": "<uuid>", "backgroundColor": "#1e293b"}, ...]}
 *     Builds and caches a map of backgroundColor (hex) -> label id (UUID), plus
 *     any explicit per-event assignments the payload may carry.
 *
 *  2. POST <execUrl>  (application/json)
 *       body: {"calendarId", "eventId", "hex"}  or  {"calendarId", "eventId", "labelId"}
 *     Applies a label color to an event. When the hex already exists in the
 *     cached map, the labelId form is sent instead of the hex.
 *
 * Behaviors implemented per spec:
 *  - Follows Apps Script 302/303 redirects on POST manually (HttpURLConnection
 *    does not follow POST redirects by itself): 302/303 convert to GET with no
 *    body, which is what the script.googleusercontent.com content server
 *    expects. Up to MAX_REDIRECTS hops, cross-host allowed.
 *  - Detects HTML responses (Google sign-in pages, 401/403) and reports them
 *    as auth errors instead of crashing.
 *  - Warn-and-skip policy: every failure only logs a warning and returns
 *    false / an empty snapshot, so normal event syncing is never broken.
 *
 * SANDBOX-FIRST: [SANDBOX_CALENDAR_ID] / [TEST_EVENT_ID] / [TEST_LABEL_UUID]
 * point at the test calendar and event and are used ONLY by the manual
 * self-test ([selfTestAgainstSandbox], wired to the debug section on the
 * setup screen). Regular sync targets the selected/main calendars via
 * [snapshotForCalendars], never the sandbox.
 */
object EventLabelClient {

    private const val TAG = "DayFloat"

    /** Deployed Apps Script web app /exec URL. */
    private const val EXEC_URL =
        "https://script.google.com/macros/s/" +
            "AKfycbyitVBFR2cNh_T_yddnYupcU6ah74b5P6anx05jo6-VlInhjE0jgn4wy3V9kar2Iebx8Q/exec"

    // --- sandbox-first test targets (do NOT use for production data) ------
    const val SANDBOX_CALENDAR_ID =
        "5ae7817c8c7c78c6e8b16bf2b5e5a0a24bfab14586da0545f9c477d148f4b435" +
            "@group.calendar.google.com"
    const val TEST_EVENT_ID = "k2earl8kf9lp498glajt0dve14"
    const val TEST_LABEL_UUID = "8667d149-e0f4-44e0-931a-dd6c45c1af7a"
    const val TEST_HEX = "#1e293b"

    /**
     * Sandbox logcat probe during regular sync. Was used to verify
     * connectivity against the SANDBOX calendar before going live; it is
     * now disabled so label syncing targets the selected/main calendars
     * only (see [snapshotForCalendars], called with the selected ids).
     */
    private const val PROBE_SANDBOX_IN_SYNC = false

    private const val HTTP_TIMEOUT_MS = 15_000
    private const val MAX_REDIRECTS = 6

    private const val PREFS_NAME = "dayfloat_event_labels"

    /** Keys checked (defensively) on event extendedProperties for a label id. */
    private val LABEL_PROP_KEYS = listOf("labelId", "eventLabelId", "flotLabelId")

    /** Auth/sign-in page markers used to classify HTML responses. */
    private val AUTH_MARKERS =
        listOf("accounts.google.com", "servicelogin", "sign in", "signin")

    /** Thrown for auth pages / unexpected HTML / bad status from the web app. */
    class LabelWebAppException(message: String, val isAuth: Boolean) : IOException(message)

    /**
     * Result of one sandbox self-test run. [success] is true only when the
     * GET probe, the label map parse and both POST applies (by UUID and by
     * hex) all worked. [message] carries either a summary or the error text.
     */
    class LabelSelfTestResult(val success: Boolean, val message: String)

    /**
     * Immutable result of GET eventLabels for one calendar. All label-id
     * map keys are normalized (trimmed + lowercased, see [normalizeLabelId]
     * at the top of this file) and the per-calendar snapshots are MERGED on
     * exactly those normalized keys in [snapshotForCalendars], so an event
     * on any active calendar resolves with the same lookup chain. All
     * lookups are null-safe; [isEmpty] marks a snapshot with nothing usable
     * in it.
     */
    class LabelSnapshot(
        val hexByLabelId: Map<String, String>,
        val labelIdByHex: Map<String, String>,
        val colorByLabelId: Map<String, Int>,
        val colorByEventId: Map<String, Int>
    ) {
        val isEmpty: Boolean
            get() = hexByLabelId.isEmpty() && colorByEventId.isEmpty()

        /**
         * Resolves the color an event should be rendered with, or null when
         * the event carries no (resolvable) custom label. Checks explicit
         * event assignments from the web app first, then the event's
         * top-level `eventLabelId` field (returned by Google with
         * `eventLabelVersion=1`), then the event's extendedProperties for a
         * labelId reference. Every label id is normalized (trimmed +
         * lowercased) before the map lookup - the SAME chain is used for
         * the active block and for upcoming blocks, because this is the
         * only colorForEvent in the app.
         */
        fun colorForEvent(eventId: String, item: JSONObject): Int? {
            if (eventId.isNotBlank()) colorByEventId[eventId.trim()]?.let { return it }
            val topLevelLabelId = item.optString("eventLabelId", "").trim()
            if (topLevelLabelId.isNotBlank()) {
                colorByLabelId[normalizeLabelId(topLevelLabelId)]?.let { return it }
            }
            val ext = item.optJSONObject("extendedProperties") ?: return null
            for (scope in listOf("private", "shared")) {
                val props = ext.optJSONObject(scope) ?: continue
                for (key in LABEL_PROP_KEYS) {
                    val labelId = props.optString(key, "").trim()
                    if (labelId.isNotBlank()) {
                        colorByLabelId[normalizeLabelId(labelId)]?.let { return it }
                    }
                }
            }
            return null
        }
    }

    private val EMPTY_SNAPSHOT = LabelSnapshot(emptyMap(), emptyMap(), emptyMap(), emptyMap())

    /** Per-calendar in-memory cache (one process-lifetime GET per calendar). */
    private val memory = ConcurrentHashMap<String, LabelSnapshot>()

    // ------------------------------------------------------------------
    // GET: label map
    // ------------------------------------------------------------------

    /**
     * Returns the merged label snapshot for [calendarIds]. Never throws: any
     * calendar that fails only logs a warning and contributes nothing, so the
     * surrounding sync keeps running with standard colors.
     */
    fun snapshotForCalendars(context: Context, calendarIds: List<String>): LabelSnapshot {
        if (calendarIds.isEmpty()) return EMPTY_SNAPSHOT
        val hexByLabel = HashMap<String, String>()
        val colorByLabel = HashMap<String, Int>()
        val colorByEvent = HashMap<String, Int>()
        for (calendarId in calendarIds) {
            val snapshot = try {
                fetchSnapshot(context, calendarId)
            } catch (t: Throwable) {
                Log.w(TAG, "eventLabels unavailable for a calendar: ${t.message}")
                continue
            }
            if (snapshot.isEmpty) continue
            hexByLabel.putAll(snapshot.hexByLabelId)
            colorByLabel.putAll(snapshot.colorByLabelId)
            colorByEvent.putAll(snapshot.colorByEventId)
        }
        if (hexByLabel.isEmpty() && colorByEvent.isEmpty()) return EMPTY_SNAPSHOT
        val labelIdByHex = HashMap<String, String>()
        for ((labelId, hex) in hexByLabel) labelIdByHex[hex] = labelId
        return LabelSnapshot(hexByLabel, labelIdByHex, colorByLabel, colorByEvent)
    }

    /**
     * Fetches (or loads from cache) the label snapshot for one calendar.
     * Never throws; falls back to the persisted copy, then the in-memory
     * copy, then an empty snapshot.
     */
    fun fetchSnapshot(context: Context, calendarId: String, forceRefresh: Boolean = false): LabelSnapshot {
        if (calendarId.isBlank()) return EMPTY_SNAPSHOT
        val cached = memory[calendarId]
        if (cached != null && !forceRefresh) return cached

        return try {
            val url = EXEC_URL + "?calendarId=" + URLEncoder.encode(calendarId, "UTF-8")
            val json = requestJson("GET", url, null)
            val snapshot = parseSnapshot(json)
            memory[calendarId] = snapshot
            try {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString("raw_$calendarId", json.toString())
                    .putLong("ts_$calendarId", System.currentTimeMillis())
                    .apply()
            } catch (t: Throwable) {
                Log.w(TAG, "eventLabels cache persist failed: ${t.message}")
            }
            Log.d(TAG, "eventLabels: ${snapshot.hexByLabelId.size} label(s) for a calendar")
            snapshot
        } catch (t: Throwable) {
            Log.w(TAG, "eventLabels fetch failed (using cache if any): ${t.message}")
            loadPersisted(context, calendarId) ?: cached ?: EMPTY_SNAPSHOT
        }
    }

    /** Parses the GET payload defensively into a [LabelSnapshot]. */
    private fun parseSnapshot(json: JSONObject): LabelSnapshot {
        val labels: JSONArray? = json.optJSONArray("eventLabels")
        if (labels == null) {
            Log.w(TAG, "eventLabels payload missing 'eventLabels' array")
            return EMPTY_SNAPSHOT
        }
        val hexByLabel = HashMap<String, String>()
        val colorByEvent = HashMap<String, Int>()
        for (i in 0 until labels.length()) {
            val entry = labels.optJSONObject(i) ?: continue
            var labelId = entry.optString("id", "")
            if (labelId.isBlank()) labelId = entry.optString("labelId", "")
            if (labelId.isBlank()) continue
            var hex = entry.optString("backgroundColor", "")
            if (hex.isBlank()) hex = entry.optString("backgroundColorHex", "")
            if (hex.isBlank()) hex = entry.optString("hex", "")
            if (hex.isNotBlank()) {
                val normalized = try {
                    normalizeHex(hex)
                } catch (t: Throwable) {
                    Log.w(TAG, "label $labelId has an unparsable hex $hex - skipping entry")
                    null
                }
                if (normalized != null) {
                    // Normalized key: trimmed + lowercased, so Google's
                    // eventLabelId always matches regardless of casing.
                    hexByLabel[normalizeLabelId(labelId)] = normalized
                }
            }
            // Optional explicit event assignments in the payload.
            val eventIds = ArrayList<String>()
            entry.optJSONArray("eventIds")?.let { array ->
                for (j in 0 until array.length()) {
                    val id = array.optString(j, "")
                    if (id.isNotBlank()) eventIds.add(id)
                }
            }
            entry.optString("eventId", "").takeIf { it.isNotBlank() }?.let { eventIds.add(it) }
            if (hex.isNotBlank() && eventIds.isNotEmpty()) {
                val color = parseColorOrMinus(hex)
                if (color != -1) for (eventId in eventIds) colorByEvent[eventId] = color
            }
        }
        val colorByLabel = HashMap<String, Int>()
        for ((labelId, hex) in hexByLabel) {
            val color = parseColorOrMinus(hex)
            if (color != -1) colorByLabel[labelId] = color
        }
        return LabelSnapshot(hexByLabel, HashMap(), colorByLabel, colorByEvent)
    }

    private fun loadPersisted(context: Context, calendarId: String): LabelSnapshot? {
        return try {
            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString("raw_$calendarId", "") ?: ""
            if (raw.isBlank()) null else parseSnapshot(JSONObject(raw))
        } catch (t: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------------
    // POST: apply a label color to an event
    // ------------------------------------------------------------------

    /**
     * Applies a label color to an event. Pass [hexColor] (resolved to the
     * cached labelId when that color already exists, per spec) or an explicit
     * [labelId]. Never throws: failures log a warning and return false so the
     * calling flow (sync, UI action) continues unaffected.
     */
    fun applyEventLabel(
        context: Context,
        calendarId: String,
        eventId: String,
        hexColor: String? = null,
        labelId: String? = null
    ): Boolean {
        try {
            if (calendarId.isBlank()) return warnSkip("no calendarId given")
            if (eventId.isBlank()) return warnSkip("no eventId given")
            val body = JSONObject()
                .put("calendarId", calendarId)
                .put("eventId", eventId)

            var resolvedLabelId = labelId
            if (resolvedLabelId == null && hexColor != null) {
                val hex = normalizeHex(hexColor)
                var snapshot = fetchSnapshot(context, calendarId)
                resolvedLabelId = snapshot.labelIdByHex[hex]
                if (resolvedLabelId == null && !snapshot.isEmpty) {
                    // Labels may have been created since the cache was filled.
                    snapshot = fetchSnapshot(context, calendarId, forceRefresh = true)
                    resolvedLabelId = snapshot.labelIdByHex[hex]
                }
            }
            if (resolvedLabelId == null && hexColor == null) return warnSkip("neither hex nor labelId given")

            if (resolvedLabelId != null) body.put("labelId", resolvedLabelId)
            else body.put("hex", "#" + normalizeHex(hexColor!!))

            requestJson("POST", EXEC_URL, body)
            Log.i(TAG, "event label applied to event $eventId (labelId=$resolvedLabelId)")
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "applyEventLabel skipped (event sync continues): ${t.message}")
            return false
        }
    }

    private fun warnSkip(reason: String): Boolean {
        Log.w(TAG, "applyEventLabel skipped: $reason")
        return false
    }

    // ------------------------------------------------------------------
    // Sandbox-first verification helpers
    // ------------------------------------------------------------------

    /**
     * Logs the sandbox calendar's label map once per sync run (see
     * [PROBE_SANDBOX_IN_SYNC]) so connectivity and the hex->id map can be
     * verified from logcat. No-op while the probe is disabled.
     */
    fun debugProbeSandbox(context: Context) {
        if (!PROBE_SANDBOX_IN_SYNC) return
        try {
            val snapshot = fetchSnapshot(context, SANDBOX_CALENDAR_ID)
            Log.i(
                TAG,
                "sandbox label probe: ${snapshot.hexByLabelId.size} label(s) " +
                    "map=${snapshot.hexByLabelId} eventColors=${snapshot.colorByEventId.keys}"
            )
        } catch (t: Throwable) {
            Log.w(TAG, "sandbox label probe failed (sync continues): ${t.message}")
        }
    }

    /**
     * Full manual self-test against the SANDBOX calendar and the test event:
     * GETs the label map, then applies the known test label by UUID and by
     * hex. Returns a [LabelSelfTestResult] whose message carries either a
     * summary or the concrete error text (HTTP status, auth page, ...).
     * Logs every step; never throws. Safe to call repeatedly.
     *
     * Runs network calls on the caller's thread - call it from a background
     * thread, never from the UI thread.
     */
    fun selfTestAgainstSandbox(context: Context): LabelSelfTestResult {
        Log.i(TAG, "sandbox label self-test: start")

        // Raw GET probe first so real HTTP/auth errors surface verbatim
        // (fetchSnapshot alone would silently fall back to the cache).
        try {
            requestJson(
                "GET",
                EXEC_URL + "?calendarId=" + URLEncoder.encode(SANDBOX_CALENDAR_ID, "UTF-8"),
                null
            )
        } catch (t: Throwable) {
            val error = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "self-test GET failed: $error")
            return LabelSelfTestResult(false, "GET failed: $error")
        }

        val snapshot = fetchSnapshot(context, SANDBOX_CALENDAR_ID, forceRefresh = true)
        if (snapshot.isEmpty) {
            Log.w(TAG, "self-test: GET ok but no labels parsed from the payload")
            return LabelSelfTestResult(false, "GET ok but no labels parsed from the web app payload")
        }
        Log.i(TAG, "self-test label map: ${snapshot.hexByLabelId}")

        val byUuid = applyEventLabel(
            context, SANDBOX_CALENDAR_ID, TEST_EVENT_ID, labelId = TEST_LABEL_UUID
        )
        val byHex = applyEventLabel(
            context, SANDBOX_CALENDAR_ID, TEST_EVENT_ID, hexColor = TEST_HEX
        )
        Log.i(TAG, "self-test result: applyByUuid=$byUuid applyByHex=$byHex")
        Log.i(TAG, "sandbox label self-test: done (check the event color in the sandbox calendar)")

        val message = if (byUuid && byHex) {
            "OK - ${snapshot.hexByLabelId.size} label(s); applied to test event by UUID and by hex"
        } else {
            "POST apply failed: byUuid=$byUuid byHex=$byHex"
        }
        return LabelSelfTestResult(byUuid && byHex, message)
    }

    // ------------------------------------------------------------------
    // Low-level HTTP (same style as GoogleCalendarClient, no dependencies)
    // ------------------------------------------------------------------

    /**
     * Performs the request with MANUAL redirect handling: HttpURLConnection
     * does not follow POST redirects, and Apps Script answers POSTs with
     * 302/303 to script.googleusercontent.com. On 302/303 the method is
     * switched to GET with no body (requests-library semantics); 307/308 keep
     * method and body. Returns the parsed JSON of the final response.
     */
    @Throws
    private fun requestJson(method: String, url: String, jsonBody: JSONObject?): JSONObject {
        var currentUrl = url
        var currentMethod = method
        var currentBody = jsonBody

        var status = 0
        var contentType = ""
        var text = ""
        for (hop in 0 until MAX_REDIRECTS) {
            val connection = URL(currentUrl).openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = HTTP_TIMEOUT_MS
                connection.readTimeout = HTTP_TIMEOUT_MS
                connection.setRequestProperty("Accept", "application/json")
                if (currentBody != null) {
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    val payload = currentBody.toString().toByteArray(Charsets.UTF_8)
                    connection.setFixedLengthStreamingMode(payload.size)
                    connection.outputStream.use { it.write(payload) }
                } else {
                    connection.requestMethod = currentMethod
                }
                status = connection.responseCode
                contentType = connection.contentType ?: ""

                if (status == 301 || status == 302 || status == 303 ||
                    status == 307 || status == 308) {
                    val location = connection.getHeaderField("Location")
                    if (location.isNullOrBlank()) {
                        throw LabelWebAppException("redirect $status without Location header", false)
                    }
                    if (status == 302 || status == 303) {
                        currentMethod = "GET"
                        currentBody = null
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }

                val stream = if (status in 200..299) connection.inputStream
                else connection.errorStream
                text = stream?.bufferedReader()?.use { it.readText() } ?: ""
                break
            } finally {
                connection.disconnect()
            }
        }

        if (status !in 200..299) {
            throw LabelWebAppException(
                "HTTP $status from label web app: ${text.take(200)}",
                isAuth = status == 401 || status == 403
            )
        }
        if (looksLikeHtml(contentType, text)) {
            throw LabelWebAppException(
                "label web app returned an HTML page instead of JSON " +
                    "(status $status) - check the deployment's 'Who has access' setting",
                isAuth = isAuthPage(status, text)
            )
        }
        if (text.isBlank()) return JSONObject()
        return JSONObject(text)
    }

    private fun looksLikeHtml(contentType: String, body: String): Boolean {
        if (contentType.contains("text/html", ignoreCase = true)) return true
        val trimmed = body.trimStart().lowercase()
        return trimmed.startsWith("<!doctype html") || trimmed.startsWith("<html")
    }

    private fun isAuthPage(status: Int, body: String): Boolean {
        if (status == 401 || status == 403) return true
        val lowered = body.lowercase()
        return AUTH_MARKERS.any { lowered.contains(it) }
    }

    // ------------------------------------------------------------------
    // Hex helpers
    // ------------------------------------------------------------------

    /** '#1E293B' -> '1e293b'; 3-digit shorthand expanded; throws on garbage. */
    fun normalizeHex(color: String): String {
        var h = color.trim().removePrefix("#")
        if (h.length == 3 && h.matches(Regex("[0-9a-fA-F]{3}"))) {
            h = h.map { c -> "$c$c" }.joinToString("")
        }
        require(h.matches(Regex("[0-9a-fA-F]{6}"))) { "invalid hex color: $color" }
        return h.lowercase()
    }

    private fun parseColorOrMinus(hex: String): Int = try {
        Color.parseColor(if (hex.startsWith("#")) hex else "#$hex")
    } catch (t: Throwable) {
        -1
    }
}

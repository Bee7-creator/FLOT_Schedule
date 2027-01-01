package com.bee7.dayfloat

import android.animation.Animator
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.CalendarContract
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Foreground service (specialUse) that owns the floating overlay window.
 *
 * State machine:
 *  - MINI:   compact timeline card, freely placeable anywhere on screen;
 *            on release each axis softly springs to its nearest edge rail
 *            when within the user's snap zone (parked at the dock margin,
 *            0 = flush against the physical bezel).
 *  - BUBBLE: 48 dp icon; reached by tapping the card, which morphs into
 *            the bubble with an interpolated bounds/alpha animation.
 *            The bubble keeps its vertical level and locks its horizontal
 *            level: it parks at the user's dock margin from the nearest
 *            left/right edge rail only when the snap zone > 0 (snap zone
 *            0 = Free, and 4-quadrant corner snapping is never forced).
 *  - TUCKED: bubble pushed halfway off-screen at reduced opacity after
 *            the user-selected auto-duck delay (Off/3s/5s/10s, persisted
 *            in [Prefs]); tap or pull inward to expand back.
 *
 * (This maps to the reusable transition model "window" | "docked" |
 * "collapsed": MINI = window, BUBBLE = collapsed, TUCKED = docked.
 * Every morph between the states runs through [TransitionConfig] and is
 * compositor-only - window bounds + alpha interpolate together, there
 * are no layout passes and no full fade-out: the docked peek stays
 * visible at [TransitionConfig.TUCK_ALPHA].)
 *
 * Bezel clamping: the card and bubble may sit FLUSH against the left,
 * right and bottom physical screen edges (0 clearance); only the top
 * keeps the status/notification-bar clearance. The "Edge dock margin"
 * setting is wired directly into the dock targets AND the bubble's edge
 * offset, with 0 = flush.
 *
 * Motion rules:
 *  - Dragging tracks the pointer 1:1 with touch slop and never changes
 *    state mid-drag (no magnets, no instant edge collapse).
 *  - Taps toggle expand/collapse: MINI morphs into a bubble that keeps
 *    its vertical level (horizontal edge-rail snap only when snap zone
 *    > 0); expanding back to the card happens at the bubble's spot -
 *    never a snap.
 *  - A single tap on a timeline block (not a scroll or window drag)
 *    opens the compact event-detail mini-window instead.
 *  - Dock springs run only on release, once past the snap-zone threshold.
 *  - When the keyboard (IME) opens, the card shifts up by the minimal
 *    occluded amount (or not at all if fully visible); when it closes,
 *    the pre-keyboard position is restored unless the user moved the card
 *    meanwhile.
 *  - Auto-pop-up: with the feature enabled, the card expands from the
 *    bubble shortly before the active block ends, stays open for the
 *    configured duration, then returns to the bubble; any user
 *    interaction cancels the pending auto-collapse.
 *
 * The window is a pure TYPE_APPLICATION_OVERLAY: no Activity and no
 * Picture-in-Picture is ever launched for the floating view.
 *
 * Quiet hours (v2.1.5): when the scheduled sleep time fires, the floating
 * window, the 60 s poll, the calendar observer, the auto-duck / auto-pop-up
 * timers and the per-minute tick are all torn down while the foreground
 * service itself stays alive (idle, notification kept) so the wake alarm
 * can restore everything with a plain startService call - no background
 * foreground-service start is ever needed. The schedule lives in
 * [Prefs] and the alarms are owned by [SleepWakeReceiver].
 *
 * Data sources:
 *  - Google Calendar (when connected and selected in [Prefs]): every 60 s
 *    tick the day window is re-fetched through [GoogleCalendarClient]
 *    (events endpoint, singleEvents + orderBy=startTime +
 *    eventLabelVersion=1), with the last successful fetch kept as the
 *    offline snapshot and the device calendar provider as the final
 *    fallback. On open the persisted snapshot renders immediately
 *    (cache-first, regardless of the current connection state) so the
 *    card never starts blank or flips to "No events today" while a
 *    valid snapshot exists; the live fetch then replaces it in place.
 *    While cached data is on screen the header shows "Offline" on the
 *    left and the cached time on the right (around the centered drag
 *    handle, zero overlap); the cue clears when live data arrives.
 *  - Local device provider (default/fallback): a ContentObserver on
 *    [CalendarContract.CONTENT_URI] (notifyForDescendants) reloads the
 *    timeline whenever any app updates local Calendar Storage (block
 *    shifts, title/color changes, additions, deletions), debounced 800 ms.
 *
 * The 60 s safety-net tick covers OEM builds (e.g. Lenovo ZUI) that
 * suppress observer callbacks and also acts as the Google poll interval;
 * ACTION_DATE_CHANGED / ACTION_TIMEZONE_CHANGED broadcasts handle day
 * rollover and travel; ACTION_SCREEN_OFF/ON pause the view's per-minute
 * tick (the bars animation is never throttled while the overlay is
 * visible). The notification carries a manual Refresh action.
 *
 * Pinning: long-pressing a block (or tapping a pill in the pinned
 * strip) toggles its pin; keys persist in SharedPreferences via
 * [Prefs.getPinnedEventKeys] and survive refreshes/reboots.
 */
class OverlayService : Service() {

    private enum class OverlayState { MINI, BUBBLE, TUCKED }

    /**
     * One reusable transition config for every window morph (the
     * compositor-only window <-> collapsed <-> docked transitions).
     * Bounds + alpha interpolate together over one animation; nothing
     * fades out fully - the docked peek stays visible at [TUCK_ALPHA].
     */
    private object TransitionConfig {
        /** Collapse/expand morph duration (bounds + alpha together). */
        const val MORPH_MS = 300L

        /** Docked peek transition duration (tuck / restore). */
        const val TUCK_MS = 250L

        /** Simple alpha restore duration (expand back, detail card). */
        const val FADE_MS = 180L

        /** Docked peek opacity (~50% off-edge, dimmed but clearly visible). */
        const val TUCK_ALPHA = 0.55f
    }

    private var windowManager: WindowManager? = null
    private var overlayView: TimelineOverlayView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var overlayState = OverlayState.MINI
    private var currentCorner = CORNER_TOP_LEFT
    private var tuckedOnLeft = true
    private var statusBarInset = 0
    private var navigationBarInset = 0

    private val mainHandler = Handler(Looper.getMainLooper())
    private var tuckRunnable: Runnable? = null
    private var tickRunnable: Runnable? = null
    private var positionAnimator: ValueAnimator? = null

    // Auto-pop-up checker + its one-shot auto-collapse timer.
    private var autoPopupCheckRunnable: Runnable? = null
    private var autoPopupCollapseRunnable: Runnable? = null
    private var autoPopupDoneKey: String? = null

    // Event detail mini-window (second overlay window; null = hidden).
    private var detailView: View? = null

    // Calendar-storage change monitoring (local provider source)
    private var calendarObserver: ContentObserver? = null
    private var calendarReceiver: BroadcastReceiver? = null
    private var observerRefreshRunnable: Runnable? = null

    private var dragLastX = 0f
    private var dragLastY = 0f
    private var dragAccumulatedInward = 0f

    /** Y position before the keyboard opened (Int.MIN_VALUE = closed). */
    private var preImeY = Int.MIN_VALUE

    /**
     * Set once the overlay has rendered its first event list for the
     * current window instance. Until then, [refreshEvents] shows the
     * persisted offline snapshot immediately (cache-first) so the card
     * never opens blank while the network fetch runs.
     */
    private var renderedSnapshotOnce = false

    /**
     * True when the last event list handed to the overlay came from the
     * persisted snapshot instead of a live fetch (offline fallback); the
     * render then carries the "Offline / cached time" header cue until
     * live data arrives.
     */
    private var lastRenderWasCached = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            teardown()
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        if (!Settings.canDrawOverlays(this)) {
            teardown()
            stopSelf()
            return START_NOT_STICKY
        }
        if (action == ACTION_SLEEP) {
            enterQuietHours()
            return START_STICKY
        }
        if (action == ACTION_WAKE) {
            exitQuietHours()
            return START_STICKY
        }
        if (isSleeping) {
            // Sticky restart during quiet hours: keep the window hidden.
            Log.d(TAG, "Service restarted during quiet hours - overlay stays hidden")
            return START_STICKY
        }
        if (overlayView == null) {
            showOverlay()
        } else {
            when (action) {
                ACTION_REFRESH_PREFS -> refreshForPrefsChange()
                ACTION_REFRESH -> refreshEvents()
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.post {
            if (overlayView == null) return@post
            recomputeInsets()
            reapplyCurrentPosition()
        }
    }

    override fun onDestroy() {
        teardown()
        isRunning = false
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Overlay lifecycle
    // ------------------------------------------------------------------

    private fun showOverlay() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val view = TimelineOverlayView(this)
        view.applyBackgroundOpacity(Prefs.getOpacity(this))
        view.setPinnedKeys(Prefs.getPinnedEventKeys(this))
        view.setHourRailWidthDp(Prefs.getHourRailWidthDp(this))
        view.setListener(object : TimelineOverlayView.TouchListener {
            override fun onSingleTap() {
                handleTap()
            }

            override fun onDragStart(rawX: Float, rawY: Float) {
                handleDragStart(rawX, rawY)
            }

            override fun onDragMove(rawX: Float, rawY: Float) {
                handleDragMove(rawX, rawY)
            }

            override fun onDragEnd(rawX: Float, rawY: Float) {
                handleDragEnd()
            }

            override fun onPinToggle(pinKey: String) {
                handlePinToggle(pinKey)
            }

            override fun onBlockTap(event: CalendarReader.DayEvent, rawX: Float, rawY: Float) {
                showEventDetail(event, rawX, rawY)
            }
        })
        view.setEmptyMessage(emptyMessage())

        val params = WindowManager.LayoutParams(
            miniWidthPx(),
            miniHeightPx(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        overlayState = OverlayState.MINI

        // Restore the last free position when there is one (the card
        // reopens exactly where the user left it); the legacy corner
        // heuristic only applies on the very first run.
        val bounds = currentBounds()
        val saved = Prefs.getFreePosition(this)
        val pos = if (saved != null) {
            params.width = miniWidthPx()
            params.height = miniHeightPx()
            Pair(
                saved.first.coerceIn(0, max(0, bounds.right - params.width)),
                saved.second.coerceIn(0, max(0, bounds.bottom - params.height))
            )
        } else {
            currentCorner = Prefs.getCorner(this).coerceIn(0, 3)
            cornerPosition(bounds, currentCorner, params.width, params.height)
        }
        params.x = pos.first
        params.y = pos.second

        overlayView = view
        layoutParams = params
        try {
            wm.addView(view, params)
        } catch (t: Throwable) {
            Log.w(TAG, "Could not add overlay view", t)
            overlayView = null
            layoutParams = null
            stopSelf()
            return
        }
        // IME avoidance: when the keyboard opens, shift the card up by the
        // minimal occluded amount (it never teleports across the screen),
        // and shift back once the keyboard closes — unless the user moved
        // the card meanwhile.
        view.setOnApplyWindowInsetsListener { v, insets ->
            handleImeInsets(insets.getInsets(WindowInsets.Type.ime()))
            insets
        }
        view.post {
            recomputeInsets()
            reapplyCurrentPosition()
        }
        registerCalendarMonitoring()
        // New window instance: re-allow the cache-first render in
        // [refreshEvents] so the card opens on the persisted snapshot
        // instead of an empty timeline while the network fetch runs.
        renderedSnapshotOnce = false
        refreshEvents()
        scheduleTick()
        scheduleAutoPopupCheck()
    }

    private fun teardown() {
        unregisterCalendarMonitoring()
        cancelTuckTimer()
        cancelAutoPopupCheck()
        cancelAutoPopupCollapse()
        dismissEventDetail()
        preImeY = Int.MIN_VALUE
        tickRunnable?.let { mainHandler.removeCallbacks(it) }
        tickRunnable = null
        positionAnimator?.cancel()
        positionAnimator = null
        val view = overlayView
        overlayView = null
        layoutParams = null
        if (view != null) {
            try {
                windowManager?.removeView(view)
            } catch (t: Throwable) {
            }
        }
    }

    // ------------------------------------------------------------------
    // Quiet hours (v2.1.5 scheduled sleep / auto-wake)
    // ------------------------------------------------------------------

    /**
     * Scheduled sleep: removes the floating window and stops every piece
     * of work owned by the service - the 60 s poll, the calendar
     * ContentObserver, the system-broadcast handling, the auto-duck and
     * auto-pop-up timers and the per-minute tick ([teardown] does all of
     * it) - while the foreground service itself stays alive so the wake
     * alarm can restore the overlay with a plain startService call. The
     * silent notification stays as the "DayFloat is running" anchor.
     */
    private fun enterQuietHours() {
        if (isSleeping) return
        isSleeping = true
        Log.d(TAG, "Quiet hours: overlay hidden until the scheduled wake time")
        teardown()
    }

    /**
     * Scheduled wake: rebuilds the floating window exactly like a fresh
     * start ([showOverlay] restores the cached snapshot, re-registers the
     * calendar monitoring and re-schedules the tick and auto-pop-up
     * probes). A stale wake while not sleeping is a no-op.
     */
    private fun exitQuietHours() {
        if (!isSleeping) return
        isSleeping = false
        Log.d(TAG, "Quiet hours ended - restoring the overlay")
        showOverlay()
    }

    /** Empty-state text matching the active data source and permissions. */
    private fun emptyMessage(): String = when {
        Prefs.isGoogleSource(this) && GoogleAuth.isConnected(this) ->
            getString(R.string.empty_no_events)
        CalendarReader.hasCalendarPermission(this) ->
            getString(R.string.empty_no_events)
        else ->
            getString(R.string.empty_no_permission)
    }

    /**
     * Cached time text (HH:mm from the snapshot's syncedAt) for the
     * header cue; empty when no timestamp is known. The view draws
     * "Offline" on the header's left and this time on its right,
     * around the centered drag handle - zero overlap.
     */
    private fun cachedHintText(): String {
        val syncedAt = Prefs.getGoogleEventsCacheTime(this)
        return if (syncedAt > 0) {
            SimpleDateFormat("HH:mm", Locale.US).format(Date(syncedAt))
        } else {
            ""
        }
    }

    // ------------------------------------------------------------------
    // Calendar storage monitoring (offline provider source)
    // ------------------------------------------------------------------

    /**
     * Registers the CalendarProvider ContentObserver and the local
     * system-broadcast receiver. The observer only matters for the local
     * device-provider source, but it is harmless while the Google source
     * is active (refreshes simply re-run the current source) and keeps
     * the fallback instant when the user switches back offline. The
     * receiver also pauses/resumes the view's per-minute tick on
     * screen off/on - the only place the bars animation is throttled.
     */
    private fun registerCalendarMonitoring() {
        if (calendarObserver == null && CalendarReader.hasCalendarPermission(this)) {
            val observer = object : ContentObserver(mainHandler) {
                override fun onChange(selfChange: Boolean) {
                    scheduleObserverRefresh()
                }
            }
            try {
                contentResolver.registerContentObserver(
                    CalendarContract.CONTENT_URI,
                    true,
                    observer
                )
                calendarObserver = observer
                Log.d(TAG, "ContentObserver registered on CalendarContract.CONTENT_URI")
            } catch (t: Throwable) {
                Log.w(TAG, "Could not register calendar ContentObserver", t)
            }
        }
        if (calendarReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    when (intent?.action) {
                        Intent.ACTION_DATE_CHANGED,
                        Intent.ACTION_TIMEZONE_CHANGED -> {
                            Log.d(TAG, "System time event: ${intent.action} - refreshing events")
                            refreshEvents()
                        }
                        Intent.ACTION_SCREEN_OFF -> overlayView?.setTickPaused(true)
                        Intent.ACTION_SCREEN_ON -> overlayView?.setTickPaused(false)
                    }
                }
            }
            // System broadcasts are exempt from the RECEIVER_EXPORTED /
            // RECEIVER_NOT_EXPORTED requirement on targetSdk 35.
            registerReceiver(
                receiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_DATE_CHANGED)
                    addAction(Intent.ACTION_TIMEZONE_CHANGED)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                }
            )
            calendarReceiver = receiver
        }
    }

    /** Debounces ContentObserver storms (e.g. a bulk sync) into one refresh. */
    private fun scheduleObserverRefresh() {
        observerRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            observerRefreshRunnable = null
            Log.d(TAG, "Calendar storage changed - refreshing events")
            refreshEvents()
        }
        observerRefreshRunnable = r
        mainHandler.postDelayed(r, OBSERVER_DEBOUNCE_MS)
    }

    private fun unregisterCalendarMonitoring() {
        observerRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        observerRefreshRunnable = null
        calendarObserver?.let {
            try {
                contentResolver.unregisterContentObserver(it)
            } catch (t: Throwable) {
            }
        }
        calendarObserver = null
        calendarReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (t: Throwable) {
            }
        }
        calendarReceiver = null
    }

    // ------------------------------------------------------------------
    // Events + periodic refresh
    // ------------------------------------------------------------------

    private fun refreshEvents() {
        if (isSleeping) return
        val view = overlayView ?: return
        val startMillis = CalendarReader.startOfDay(System.currentTimeMillis())
        val endMillis = CalendarReader.endOfDay(startMillis)

        // Cache-first render: on open (and before the first fetch of this
        // window has come back) the last-known-good offline snapshot is
        // shown immediately so the floating card never starts blank and
        // never flips to "No events today" while a valid snapshot exists -
        // regardless of the current connection state (offline, logged
        // out, or auth pending). The network fetch below then replaces it
        // in place; the snapshot only contains occurrences overlapping
        // today (loadCachedEvents) and is never wiped by a failed fetch.
        if (!renderedSnapshotOnce && Prefs.isGoogleSource(this)) {
            renderedSnapshotOnce = true
            val cached = GoogleCalendarClient.loadCachedEvents(this)
            if (cached.isNotEmpty()) {
                Log.d(
                    TAG,
                    "Cache-first render: ${cached.size} cached event(s) before the network fetch"
                )
                lastRenderWasCached = true
                mainHandler.post {
                    overlayView?.setEvents(cached)
                    overlayView?.setCachedHint(cachedHintText())
                }
            }
        }

        Thread {
            val list = try {
                fetchEventsForCurrentSource(startMillis, endMillis)
            } catch (t: Throwable) {
                Log.w(TAG, "Event refresh failed", t)
                emptyList()
            }
            Log.d(TAG, "refreshEvents: ${list.size} event(s) for window $startMillis..$endMillis")
            val showCue = lastRenderWasCached && list.isNotEmpty()
            mainHandler.post {
                view.setEvents(list)
                view.setCachedHint(if (showCue) cachedHintText() else "")
            }
        }.start()
    }

    /**
     * Fetches today's events from the active data source.
     *
     * Google Calendar (when selected and connected): live fetch first,
     * then the cached last fetch, then the local provider - so the card
     * still shows a timeline offline. A fetch that reaches NO calendar
     * throws ([GoogleCalendarClient.fetchTodayEvents]), so the cached
     * snapshot (with its Offline cue) is used instead of an empty list;
     * [lastRenderWasCached] records which path served the render. The
     * local device provider is the default and permanent fallback
     * otherwise.
     */
    private fun fetchEventsForCurrentSource(
        startMillis: Long,
        endMillis: Long
    ): List<CalendarReader.DayEvent> {
        lastRenderWasCached = false
        if (Prefs.isGoogleSource(this) && GoogleAuth.isConnected(this)) {
            try {
                val selection: Set<String>? =
                    if (Prefs.isGoogleCalendarsConfigured(this)) {
                        Prefs.getGoogleCalendarIds(this)
                    } else {
                        null
                    }
                val googleEvents = GoogleCalendarClient.fetchTodayEvents(
                    this,
                    startMillis,
                    endMillis,
                    selection
                )
                Log.d(TAG, "Google Calendar source: ${googleEvents.size} event(s)")
                return googleEvents
            } catch (t: Throwable) {
                Log.w(TAG, "Google Calendar fetch failed - falling back", t)
                val cached = GoogleCalendarClient.loadCachedEvents(this)
                if (cached.isNotEmpty()) {
                    Log.d(TAG, "Using cached Google events: ${cached.size} event(s)")
                    lastRenderWasCached = true
                    return cached
                }
                Log.d(TAG, "No Google cache available - falling back to local provider")
            }
        }

        // Local device provider (default + offline fallback).
        val selection: Set<String>? =
            if (Prefs.isCalendarsConfigured(this)) Prefs.getSelectedCalendarIds(this) else null
        val localEvents = try {
            CalendarReader.queryTodayEvents(this, startMillis, endMillis, selection)
        } catch (t: Throwable) {
            Log.w(TAG, "Local calendar refresh failed", t)
            emptyList()
        }
        Log.d(TAG, "Local provider source: ${localEvents.size} event(s)")
        return localEvents
    }

    /**
     * Safety-net poll: even if an OEM build silently suppresses
     * ContentObserver callbacks, the timeline never lags more than a
     * minute behind the active source. For the Google source this is the
     * regular poll interval.
     */
    private fun scheduleTick() {
        tickRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                if (!Settings.canDrawOverlays(this@OverlayService)) {
                    teardown()
                    stopSelf()
                    return
                }
                refreshEvents()
                mainHandler.postDelayed(this, TICK_MS)
            }
        }
        tickRunnable = r
        mainHandler.postDelayed(r, TICK_MS)
    }

    private fun refreshForPrefsChange() {
        val view = overlayView ?: return
        val lp = layoutParams ?: return
        view.applyBackgroundOpacity(Prefs.getOpacity(this))
        view.setEmptyMessage(emptyMessage())
        view.setHourRailWidthDp(Prefs.getHourRailWidthDp(this))
        scheduleAutoPopupCheck()
        if (Prefs.getAutoTuckDelaySeconds(this) <= 0 && overlayState == OverlayState.TUCKED) {
            overlayState = OverlayState.BUBBLE
            view.animate().alpha(1f).setDuration(TransitionConfig.FADE_MS).start()
        }
        when (overlayState) {
            OverlayState.MINI -> {
                lp.width = miniWidthPx()
                lp.height = miniHeightPx()
                // Clamp the resized window inside the screen so it never
                // ends up off-screen after a live size change, then re-run
                // the release-time docking rules so new margin/snap-zone
                // slider values take effect immediately.
                clampInside(currentBounds(), lp)
                dockAfterRelease()
            }
            OverlayState.BUBBLE -> snapBubbleToEdge(true)
            OverlayState.TUCKED -> applyTucked(true)
        }
        refreshEvents()
    }

    // ------------------------------------------------------------------
    // Pinning
    // ------------------------------------------------------------------

    /** Pin/unpin a block; the key persists in SharedPreferences. */
    private fun handlePinToggle(pinKey: String) {
        cancelAutoPopupCollapse()
        val view = overlayView ?: return
        val pinned = Prefs.getPinnedEventKeys(this).toMutableSet()
        val added = if (pinned.contains(pinKey)) {
            pinned.remove(pinKey)
            false
        } else {
            pinned.add(pinKey)
            true
        }
        Prefs.setPinnedEventKeys(this, pinned)
        view.setPinnedKeys(pinned)
        Log.d(TAG, "Pin toggled (added=$added): $pinKey; total pinned=${pinned.size}")
    }

    // ------------------------------------------------------------------
    // Touch handling: drag, dock, collapse, tuck, expand
    // ------------------------------------------------------------------

    /**
     * Tap = expand/collapse toggle. MINI morphs into a bubble that keeps
     * its level (horizontal edge-rail snap only when snap zone > 0);
     * BUBBLE/TUCKED expand to the card at the bubble's spot, never a snap.
     * A tap on a block opens the detail mini-window instead (handled in
     * [showEventDetail] via onBlockTap).
     */
    private fun handleTap() {
        cancelTuckTimer()
        cancelAutoPopupCollapse()
        dismissEventDetail()
        when (overlayState) {
            OverlayState.MINI -> collapseToBubble()
            OverlayState.BUBBLE, OverlayState.TUCKED -> expandToMini()
        }
    }

    private fun handleDragStart(rawX: Float, rawY: Float) {
        positionAnimator?.cancel()
        cancelTuckTimer()
        cancelAutoPopupCollapse()
        dismissEventDetail()
        dragLastX = rawX
        dragLastY = rawY
        dragAccumulatedInward = 0f
    }

    /**
     * 1:1 pointer tracking: every drag delta is applied directly to the
     * window position (no magnets, no mid-drag state changes). Docking
     * and tucking happen only on release, in [handleDragEnd].
     */
    private fun handleDragMove(rawX: Float, rawY: Float) {
        val lp = layoutParams ?: return
        val bounds = currentBounds()
        val dx = rawX - dragLastX
        val dy = rawY - dragLastY
        dragLastX = rawX
        dragLastY = rawY

        when (overlayState) {
            OverlayState.MINI, OverlayState.BUBBLE -> {
                lp.x += dx.roundToInt()
                lp.y += dy.roundToInt()
                clampInside(bounds, lp)
                updateWindow()
            }
            OverlayState.TUCKED -> {
                // Pull toward the screen center expands back to the card.
                val inward = if (tuckedOnLeft) dx else -dx
                dragAccumulatedInward += inward
                if (dragAccumulatedInward > dp(56f)) {
                    expandToMini()
                    return
                }
                lp.y += dy.roundToInt()
                clampVertical(bounds, lp)
                updateWindow()
            }
        }
    }

    /**
     * Release = the only moment dock springs run. Each axis independently
     * springs to its nearest edge rail if the card edge is within the
     * user's snap zone; otherwise the card stays exactly where released.
     */
    private fun handleDragEnd() {
        when (overlayState) {
            OverlayState.MINI -> dockAfterRelease()
            OverlayState.BUBBLE -> snapBubbleToEdge(true)
            OverlayState.TUCKED -> Unit
        }
    }

    /**
     * Soft edge-rail docking for the MINI card. Per-axis magnets: if the
     * card's left/right edge is within the snap zone of that rail, X
     * springs to the rail (parked at the user's dock margin, 0 = flush
     * against the bezel); same for top/bottom on Y. Both axes can engage
     * at once, so corners still exist — but only as the natural case of
     * two rails both in range, never as a hard 4-way magnet. A snap zone
     * of 0 keeps the card exactly where released (fully free placement).
     */
    private fun dockAfterRelease() {
        val lp = layoutParams ?: return
        val bounds = currentBounds()
        val snapZone = snapZonePx()
        var targetX = lp.x
        var targetY = lp.y

        if (snapZone > 0) {
            val distLeft = lp.x
            val distRight = bounds.right - (lp.x + lp.width)
            val distTop = lp.y
            val distBottom = bounds.bottom - (lp.y + lp.height)

            if (distLeft <= distRight) {
                if (distLeft <= snapZone) targetX = dockMarginX(bounds, lp, true)
            } else if (distRight <= snapZone) {
                targetX = dockMarginX(bounds, lp, false)
            }
            if (distTop <= distBottom) {
                if (distTop <= snapZone) targetY = dockMarginY(bounds, lp, true)
            } else if (distBottom <= snapZone) {
                targetY = dockMarginY(bounds, lp, false)
            }
        }

        // Keep the target on-screen even if the card is nearly as large
        // as the display (it can be resized up to 320 x 460 dp). Flush
        // bezels are allowed on left/right/bottom; only the top keeps the
        // status/notification-bar clearance.
        val minX = 0
        val minY = statusBarInset
        targetX = targetX.coerceIn(
            min(minX, bounds.right - lp.width),
            max(minX, bounds.right - lp.width)
        )
        targetY = targetY.coerceIn(
            min(minY, bounds.bottom - lp.height),
            max(minY, bounds.bottom - lp.height)
        )

        Prefs.setFreePosition(this, targetX, targetY)
        if (targetX != lp.x || targetY != lp.y) {
            moveWindowTo(targetX, targetY, animate = true)
        }
    }

    /** Docked X when parking on the left/right rail (margin 0 = flush). */
    private fun dockMarginX(bounds: Rect, lp: WindowManager.LayoutParams, left: Boolean): Int {
        val margin = dockMarginPx()
        return if (left) margin
        else bounds.right - lp.width - margin
    }

    /** Docked Y when parking on the top/bottom rail (margin 0 = flush at the bottom bezel). */
    private fun dockMarginY(bounds: Rect, lp: WindowManager.LayoutParams, top: Boolean): Int {
        val margin = dockMarginPx()
        return if (top) margin.coerceAtLeast(statusBarInset)
        else bounds.bottom - lp.height - margin
    }

    /**
     * Collapses the card into a bubble with a smooth, continuous morph:
     * the window bounds (position + size) and alpha are interpolated
     * together over one animation ([TransitionConfig.MORPH_MS]), so
     * nothing teleports and nothing jumps. The bubble keeps the card's
     * vertical level (only clamped below the status/timer clearance, see
     * [bubbleTopMargin], and flush to the bottom bezel) and locks its
     * horizontal level: it parks at the user's dock margin from the
     * nearest left/right edge rail only when the user's snap zone is
     * greater than 0 — with a snap zone of 0 (Free) the bubble stays
     * exactly where the card was, and 4-quadrant corner snapping is
     * never forced.
     */
    private fun collapseToBubble() {
        val view = overlayView ?: return
        val lp = layoutParams ?: return
        val bounds = currentBounds()
        val startWidth = lp.width
        val startHeight = lp.height
        val startX = lp.x
        val startY = lp.y
        val centerX = startX + startWidth / 2
        val centerY = startY + startHeight / 2

        overlayState = OverlayState.BUBBLE
        view.setMode(TimelineOverlayView.Mode.BUBBLE)
        view.invalidateOutline()

        val size = bubbleSizePx()
        val snapZone = snapZonePx()
        tuckedOnLeft = centerX < bounds.centerX()
        // The bubble parks at the user's dock margin from the rail
        // (0 = flush against the bezel), consistent with the card dock.
        val dock = dockMarginPx()
        val targetX = when {
            snapZone <= 0 ->
                (centerX - size / 2).coerceIn(0, max(0, bounds.right - size))
            tuckedOnLeft -> dock
            else -> bounds.right - size - dock
        }
        val minY = bubbleTopMargin()
        val maxY = bounds.bottom - size
        val targetY = (centerY - size / 2).coerceIn(minY, max(minY, maxY))

        // Morph: bounds + alpha animate together; the final spot is
        // persisted so the bubble is restored there next session.
        animateWindowBounds(startX, startY, startWidth, startHeight, targetX, targetY, size)
        Prefs.setFreePosition(this, targetX, targetY)
        scheduleTuckTimer()
    }

    /**
     * Snaps the bubble to the nearest horizontal edge rail on release -
     * only when the user's snap zone is greater than 0 (a snap zone of 0
     * means free placement and the bubble stays where released). The
     * offset is the user's dock margin (0 = flush against the bezel).
     * Always re-clamps vertically below the status/timer clearance and
     * re-arms the auto-duck timer.
     */
    private fun snapBubbleToEdge(animate: Boolean) {
        val lp = layoutParams ?: return
        val bounds = currentBounds()
        clampVertical(bounds, lp)
        if (snapZonePx() > 0) {
            tuckedOnLeft = (lp.x + lp.width / 2) < bounds.centerX()
            val dock = dockMarginPx()
            val targetX = if (tuckedOnLeft) dock
            else bounds.right - lp.width - dock
            moveWindowTo(targetX, lp.y, animate)
        } else {
            updateWindow()
        }
        scheduleTuckTimer()
    }

    private fun scheduleTuckTimer() {
        cancelTuckTimer()
        val delaySeconds = Prefs.getAutoTuckDelaySeconds(this)
        if (delaySeconds <= 0) return
        if (overlayState != OverlayState.BUBBLE) return
        val r = Runnable {
            tuckRunnable = null
            if (overlayView?.isUserDragging == true) {
                scheduleTuckTimer()
                return@Runnable
            }
            tuckBubble()
        }
        tuckRunnable = r
        mainHandler.postDelayed(r, delaySeconds * 1_000L)
    }

    private fun cancelTuckTimer() {
        tuckRunnable?.let { mainHandler.removeCallbacks(it) }
        tuckRunnable = null
    }

    private fun tuckBubble() {
        val lp = layoutParams ?: return
        if (overlayState != OverlayState.BUBBLE) return
        val bounds = currentBounds()
        tuckedOnLeft = (lp.x + lp.width / 2) < bounds.centerX()
        startTucked(true)
    }

    private fun startTucked(animate: Boolean) {
        dismissEventDetail()
        overlayState = OverlayState.TUCKED
        applyTucked(animate)
    }

    /**
     * Docked peek: the bubble slides ~50% off the horizontal edge and
     * dims to [TransitionConfig.TUCK_ALPHA] over
     * [TransitionConfig.TUCK_MS] - a partial visibility state, never a
     * full fade-out. The per-minute bars tick keeps running (it is only
     * paused while the screen is off).
     */
    private fun applyTucked(animate: Boolean) {
        val view = overlayView ?: return
        val lp = layoutParams ?: return
        val bounds = currentBounds()
        clampVertical(bounds, lp)
        val half = lp.width / 2
        val targetX = if (tuckedOnLeft) -half else bounds.right - half
        view.animate()
            .alpha(TransitionConfig.TUCK_ALPHA)
            .setDuration(if (animate) TransitionConfig.TUCK_MS else 0L)
            .start()
        moveWindowTo(targetX, lp.y, animate)
    }

    /**
     * Expands the bubble/tucked state back into the card AT THE CURRENT
     * SPOT: the card keeps the bubble's visual center and is only clamped
     * to stay on-screen. Never snaps to a corner.
     */
    private fun expandToMini() {
        cancelTuckTimer()
        dismissEventDetail()
        val view = overlayView ?: return
        val lp = layoutParams ?: return
        val bounds = currentBounds()
        val visibleCenterX: Int = when (overlayState) {
            OverlayState.TUCKED ->
                if (tuckedOnLeft) dp(8f).roundToInt()
                else bounds.right - dp(8f).roundToInt()
            else -> lp.x + lp.width / 2
        }
        val centerY = lp.y + lp.height / 2
        overlayState = OverlayState.MINI
        view.setMode(TimelineOverlayView.Mode.MINI)
        view.animate().alpha(1f).setDuration(TransitionConfig.FADE_MS).start()
        lp.width = miniWidthPx()
        lp.height = miniHeightPx()
        lp.x = visibleCenterX - lp.width / 2
        lp.y = centerY - lp.height / 2
        clampInside(bounds, lp)
        view.invalidateOutline()
        updateWindow()
        Prefs.setFreePosition(this, lp.x, lp.y)
    }

    private fun reapplyCurrentPosition() {
        val lp = layoutParams ?: return
        val bounds = currentBounds()
        when (overlayState) {
            // Free placement: a configuration change (rotation, density,
            // IME reflow) only clamps the card back on-screen — it never
            // re-docks or teleports anywhere.
            OverlayState.MINI -> {
                clampInside(bounds, lp)
                updateWindow()
                Prefs.setFreePosition(this, lp.x, lp.y)
            }
            OverlayState.BUBBLE -> snapBubbleToEdge(false)
            OverlayState.TUCKED -> applyTucked(false)
        }
    }

    // ------------------------------------------------------------------
    // Event detail mini-window
    // ------------------------------------------------------------------

    /**
     * Shows the compact connected event-detail mini-window near the
     * tapped block: a small second overlay window (compositor-only alpha
     * entrance, no layout thrashing) built by [EventDetailCard] with the
     * color badge, full title, time range and description. Dismissed by
     * tap-outside (FLAG_WATCH_OUTSIDE_TOUCH), the close button, any touch
     * on the main window or a state change.
     */
    private fun showEventDetail(event: CalendarReader.DayEvent, rawX: Float, rawY: Float) {
        val wm = windowManager ?: return
        dismissEventDetail()
        val bounds = currentBounds()
        val margin = dp(8f).roundToInt()
        val card = EventDetailCard.build(this, event) { dismissEventDetail() }
        card.alpha = 0f
        card.setOnTouchListener { _, touch ->
            if (touch.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                dismissEventDetail()
                true
            } else {
                false
            }
        }
        val maxW = min(
            dp(300f).roundToInt(),
            bounds.right - 2 * margin
        ).coerceAtLeast(dp(120f).roundToInt())
        val params = WindowManager.LayoutParams(
            maxW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        card.measure(
            View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val h = card.measuredHeight.coerceAtLeast(1)

        // Prefer the right side of the tap point, fall back to the left;
        // clamp strictly inside the screen on both axes.
        var x = rawX.roundToInt() + margin
        if (x + maxW > bounds.right - margin) x = rawX.roundToInt() - maxW - margin
        x = x.coerceIn(margin, max(margin, bounds.right - maxW - margin))
        val minY = statusBarInset + dp(4f).roundToInt()
        val maxY = bounds.bottom - h - max(dp(4f).roundToInt(), navigationBarInset)
        val y = (rawY.roundToInt() - h / 2).coerceIn(minY, max(minY, maxY))
        params.x = x
        params.y = y
        try {
            wm.addView(card, params)
        } catch (t: Throwable) {
            Log.w(TAG, "Could not show event detail card", t)
            return
        }
        detailView = card
        Log.d(TAG, "Event detail shown: ${event.title}")
        card.animate().alpha(1f).setDuration(TransitionConfig.FADE_MS).start()
    }

    /** Hides the detail mini-window with a short compositor-only fade. */
    private fun dismissEventDetail() {
        val view = detailView ?: return
        detailView = null
        view.animate().alpha(0f).setDuration(120L).withEndAction {
            try {
                windowManager?.removeView(view)
            } catch (t: Throwable) {
            }
        }.start()
    }

    // ------------------------------------------------------------------
    // Auto-pop-up (expand the card shortly before a block ends)
    // ------------------------------------------------------------------

    /** Starts/stops the 1 s auto-pop-up probe from the current prefs. */
    private fun scheduleAutoPopupCheck() {
        autoPopupCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        autoPopupCheckRunnable = null
        if (Prefs.getAutoPopupThresholdSeconds(this) <= 0) return
        val r = object : Runnable {
            override fun run() {
                if (checkAutoPopup()) {
                    mainHandler.postDelayed(this, AUTO_POPUP_CHECK_MS)
                } else {
                    autoPopupCheckRunnable = null
                }
            }
        }
        autoPopupCheckRunnable = r
        mainHandler.postDelayed(r, AUTO_POPUP_CHECK_MS)
    }

    private fun cancelAutoPopupCheck() {
        autoPopupCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        autoPopupCheckRunnable = null
    }

    /**
     * One auto-pop-up probe; returns true while the probe should keep
     * running. Fires once per active occurrence (key = title|begin):
     * when the running block is within the configured remaining-time
     * threshold and the overlay is currently collapsed/docked (never
     * interrupts an already expanded card or a drag), the card expands
     * for the configured duration and then returns to the bubble. User
     * interaction cancels only the pending auto-collapse, not the probe.
     */
    private fun checkAutoPopup(): Boolean {
        val thresholdSeconds = Prefs.getAutoPopupThresholdSeconds(this)
        if (thresholdSeconds <= 0) return false
        val view = overlayView ?: return false
        if (overlayState == OverlayState.MINI || view.isUserDragging) return true
        val now = System.currentTimeMillis()
        val running = view.runningEvent(now) ?: return true
        if (running.end - now > thresholdSeconds * 1_000L) return true
        val key = "${running.title}|${running.begin}"
        if (key == autoPopupDoneKey) return true
        autoPopupDoneKey = key
        Log.d(TAG, "Auto-pop-up: expanding for '${running.title}' (<= ${thresholdSeconds}s left)")
        expandToMini()
        scheduleAutoPopupCollapse()
        return true
    }

    /** Returns the card to the bubble after the auto-expand duration. */
    private fun scheduleAutoPopupCollapse() {
        cancelAutoPopupCollapse()
        val seconds = Prefs.getAutoPopupExpandSeconds(this)
        if (seconds <= 0) return
        val r = Runnable {
            autoPopupCollapseRunnable = null
            if (overlayState == OverlayState.MINI && overlayView?.isUserDragging != true) {
                Log.d(TAG, "Auto-pop-up: returning to the bubble")
                collapseToBubble()
            }
        }
        autoPopupCollapseRunnable = r
        mainHandler.postDelayed(r, seconds * 1_000L)
    }

    /** Cancels a pending auto-collapse (the user interacted meanwhile). */
    private fun cancelAutoPopupCollapse() {
        autoPopupCollapseRunnable?.let { mainHandler.removeCallbacks(it) }
        autoPopupCollapseRunnable = null
    }

    // ------------------------------------------------------------------
    // Window positioning helpers
    // ------------------------------------------------------------------

    private fun dockMarginPx(): Int = dp(Prefs.getDockMarginDp(this).toFloat()).roundToInt()

    private fun snapZonePx(): Int = dp(Prefs.getSnapZoneDp(this).toFloat()).roundToInt()

    /**
     * Top clearance for bubble/tucked states: the bubble always stays
     * below the status-bar / top-timer clearance zone (in any
     * orientation) so it can never get trapped behind the clock or other
     * top-of-screen indicators, while the bottom may sit flush against
     * the physical bezel.
     */
    private fun bubbleTopMargin(): Int =
        max(statusBarInset + dp(6f), dp(28f)).roundToInt()

    /**
     * IME occlusion handling for the floating window. Overlay windows are
     * never resized by the keyboard, so occlusion is computed from the
     * IME insets: the card only moves when its bottom edge actually sits
     * under the keyboard, and then only by the minimal amount needed.
     * When the keyboard closes, the pre-keyboard position is restored
     * unless the user dragged the card in the meantime (that position
     * then simply becomes the new resting spot).
     */
    private fun handleImeInsets(ime: android.graphics.Insets) {
        val lp = layoutParams ?: return
        val view = overlayView ?: return
        if (view.isUserDragging) return
        val bounds = currentBounds()
        val minY = statusBarInset + dp(4f).roundToInt()
        val maxY = bounds.bottom - lp.height -
            max(dp(4f).roundToInt(), navigationBarInset)
        if (ime.bottom > 0) {
            val keyboardTop = bounds.bottom - ime.bottom
            val cardBottom = lp.y + lp.height
            // Small breathing gap between the card and the keyboard.
            if (cardBottom + dp(8f) > keyboardTop) {
                if (preImeY == Int.MIN_VALUE) preImeY = lp.y
                val targetY = max(minY, (keyboardTop - dp(8f) - lp.height).roundToInt())
                    .coerceAtMost(max(minY, maxY))
                if (abs(targetY - lp.y) > 1) {
                    Log.d(TAG, "IME occludes card: shifting up minimally by ${lp.y - targetY}px")
                    moveWindowTo(lp.x, targetY, animate = true)
                }
            }
        } else if (preImeY != Int.MIN_VALUE) {
            val restore = preImeY
            preImeY = Int.MIN_VALUE
            val targetY = restore.coerceIn(minY, max(minY, maxY))
            if (abs(targetY - lp.y) > 1) {
                moveWindowTo(lp.x, targetY, animate = true)
            }
        }
    }

    /**
     * Moves the window with a soft spring settle (underdamped, slight
     * overshoot) instead of a hard jump; used for release-time docking,
     * IME avoidance and tuck transitions. Zero distance is a no-op.
     */
    private fun moveWindowTo(targetX: Int, targetY: Int, animate: Boolean) {
        val lp = layoutParams ?: return
        positionAnimator?.cancel()
        positionAnimator = null
        if (!animate) {
            lp.x = targetX
            lp.y = targetY
            updateWindow()
            return
        }
        val startX = lp.x
        val startY = lp.y
        val distPx = hypot(
            (targetX - startX).toFloat(),
            (targetY - startY).toFloat()
        )
        if (distPx < 1.5f) {
            lp.x = targetX
            lp.y = targetY
            updateWindow()
            return
        }
        // Longer travel = a bit more settle time, capped so flicks still
        // feel snappy.
        val duration = (260f + 220f * (distPx / dp(600f)).coerceIn(0f, 1f)).roundToInt().toLong()
        positionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = SpringInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                lp.x = (startX + (targetX - startX) * t).roundToInt()
                lp.y = (startY + (targetY - startY) * t).roundToInt()
                updateWindow()
            }
            start()
        }
    }

    /**
     * Interpolates the whole window bounds (x, y, width, height) together
     * with a subtle alpha dip over [TransitionConfig.MORPH_MS], giving
     * the card -> bubble collapse a smooth, continuous morph instead of
     * an abrupt resize/jump. A cancel mid-flight (a drag or tap starts)
     * snaps the window to the final bounds, so the window size can never
     * get stuck halfway through the morph.
     */
    private fun animateWindowBounds(
        startX: Int,
        startY: Int,
        startWidth: Int,
        startHeight: Int,
        targetX: Int,
        targetY: Int,
        targetSize: Int
    ) {
        val view = overlayView ?: return
        val lp = layoutParams ?: return
        positionAnimator?.cancel()
        positionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = TransitionConfig.MORPH_MS
            interpolator = SpringInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                lp.x = (startX + (targetX - startX) * t).roundToInt()
                lp.y = (startY + (targetY - startY) * t).roundToInt()
                lp.width = (startWidth + (targetSize - startWidth) * t).roundToInt()
                lp.height = (startHeight + (targetSize - startHeight) * t).roundToInt()
                // Subtle dip while morphing; restored to full opacity at
                // the end (and on cancel) via the listener below.
                view.alpha = 1f - 0.3f * sin(Math.PI * t).toFloat()
                updateWindow()
            }
            addListener(object : Animator.AnimatorListener {
                override fun onAnimationStart(animation: Animator) = Unit
                override fun onAnimationEnd(animation: Animator) {
                    view.alpha = 1f
                }
                override fun onAnimationCancel(animation: Animator) {
                    lp.x = targetX
                    lp.y = targetY
                    lp.width = targetSize
                    lp.height = targetSize
                    view.alpha = 1f
                    updateWindow()
                }
                override fun onAnimationRepeat(animation: Animator) = Unit
            })
            start()
        }
    }

    private fun updateWindow() {
        val view = overlayView ?: return
        val lp = layoutParams ?: return
        try {
            windowManager?.updateViewLayout(view, lp)
        } catch (t: Throwable) {
        }
    }

    private fun currentBounds(): Rect {
        val wm = windowManager
        if (wm != null) {
            try {
                return Rect(wm.maximumWindowMetrics.bounds)
            } catch (t: Throwable) {
            }
        }
        return Rect(
            0,
            0,
            resources.displayMetrics.widthPixels,
            resources.displayMetrics.heightPixels
        )
    }

    private fun cornerPosition(bounds: Rect, corner: Int, width: Int, height: Int): Pair<Int, Int> {
        val marginX = dp(14f).roundToInt()
        val topMargin = max(dp(10f), statusBarInset + dp(6f)).roundToInt()
        val bottomMargin = max(dp(10f), navigationBarInset + dp(6f)).roundToInt()
        val leftX = marginX
        val rightX = bounds.right - width - marginX
        val topY = topMargin
        val bottomY = bounds.bottom - height - bottomMargin
        // Keep the window on-screen even if it is nearly as large as the
        // screen itself (the card can be resized up to 320 x 460 dp).
        val maxX = max(leftX, bounds.right - width)
        val maxY = max(topY, bounds.bottom - height)
        return when (corner) {
            CORNER_TOP_RIGHT -> Pair(rightX.coerceIn(0, maxX), topY)
            CORNER_BOTTOM_LEFT -> Pair(leftX, bottomY.coerceIn(0, maxY))
            CORNER_BOTTOM_RIGHT -> Pair(rightX.coerceIn(0, maxX), bottomY.coerceIn(0, maxY))
            else -> Pair(leftX, topY)
        }
    }

    /**
     * Bezel clamping for the MINI card: flush against the left, right
     * and bottom physical edges (0 clearance); only the top keeps the
     * status/notification-bar clearance.
     */
    private fun clampInside(bounds: Rect, lp: WindowManager.LayoutParams) {
        val maxX = bounds.right - lp.width
        val minY = statusBarInset
        val maxY = bounds.bottom - lp.height
        lp.x = lp.x.coerceIn(0, max(0, maxX))
        lp.y = lp.y.coerceIn(minY, max(minY, maxY))
    }

    /**
     * Vertical clamp for bubble/tucked states: the top margin always
     * keeps the bubble below the status/timer clearance ([bubbleTopMargin],
     * any orientation) and the bottom may sit flush against the physical
     * bezel (no navigation-bar margin).
     */
    private fun clampVertical(bounds: Rect, lp: WindowManager.LayoutParams) {
        val minY = bubbleTopMargin()
        val maxY = bounds.bottom - lp.height
        lp.y = lp.y.coerceIn(minY, max(minY, maxY))
    }

    private fun recomputeInsets() {
        val view = overlayView ?: return
        var statusTop = 0
        var navBottom = 0
        val insets = view.rootWindowInsets
        if (insets != null) {
            statusTop = insets.getInsets(WindowInsets.Type.statusBars()).top
            navBottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
        }
        statusBarInset = if (statusTop > 0) statusTop
        else fallbackDimen("status_bar_height", dp(24f).roundToInt())
        navigationBarInset = if (navBottom > 0) navBottom
        else fallbackDimen("navigation_bar_height", dp(24f).roundToInt())
    }

    private fun fallbackDimen(name: String, fallbackPx: Int): Int {
        return try {
            val id = resources.getIdentifier(name, "dimen", "android")
            if (id > 0) resources.getDimensionPixelSize(id) else fallbackPx
        } catch (t: Throwable) {
            fallbackPx
        }
    }

    private fun miniWidthPx(): Int = dp(Prefs.getWidthDp(this).toFloat()).roundToInt()
    private fun miniHeightPx(): Int = dp(Prefs.getHeightDp(this).toFloat()).roundToInt()
    private fun bubbleSizePx(): Int = dp(48f).roundToInt()

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    /**
     * Underdamped spring response over normalized time: approaches 1 with
     * a slight overshoot and settles with no lingering jitter, giving
     * release-time docking its soft, physical feel.
     */
    private class SpringInterpolator(
        private val damping: Float = 0.72f,
        private val frequency: Float = 10.5f
    ) : android.animation.TimeInterpolator {
        override fun getInterpolation(input: Float): Float {
            if (input <= 0f) return 0f
            if (input >= 1f) return 1f
            val damped = kotlin.math.exp(-damping * frequency * input)
            val oscillation = kotlin.math.cos(
                frequency * kotlin.math.sqrt(1f - damping * damping) * input
            )
            return (1f - damped * oscillation).coerceIn(0f, 1f)
        }
    }

    // ------------------------------------------------------------------
    // Notification (silent, low priority)
    // ------------------------------------------------------------------

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_MIN
        )
        channel.description = getString(R.string.notif_channel_desc)
        channel.setShowBadge(false)
        channel.setSound(null, null)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val refreshIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, OverlayService::class.java).setAction(ACTION_REFRESH),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(R.drawable.ic_stat_dayfloat)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notif_action_refresh), refreshIntent)
            .addAction(0, getString(R.string.notif_action_stop), stopIntent)
            .build()
    }

    companion object {
        private const val TAG = "DayFloat"

        const val ACTION_START = "com.bee7.dayfloat.action.START"
        const val ACTION_STOP = "com.bee7.dayfloat.action.STOP"
        const val ACTION_REFRESH_PREFS = "com.bee7.dayfloat.action.REFRESH_PREFS"
        /** Manual Refresh action from the running notification. */
        const val ACTION_REFRESH = "com.bee7.dayfloat.action.REFRESH"
        /** v2.1.5 quiet hours: scheduled sleep / auto-wake, sent by [SleepWakeReceiver]. */
        const val ACTION_SLEEP = "com.bee7.dayfloat.action.SLEEP"
        const val ACTION_WAKE = "com.bee7.dayfloat.action.WAKE"

        private const val CHANNEL_ID = "dayfloat_overlay_channel"
        private const val NOTIFICATION_ID = 42
        /** Poll/safety-net interval (Google poll + OEM observer fallback). */
        private const val TICK_MS = 60_000L
        /** Debounce window for Calendar Storage change notifications. */
        private const val OBSERVER_DEBOUNCE_MS = 800L
        /** Auto-pop-up remaining-time probe interval. */
        private const val AUTO_POPUP_CHECK_MS = 1_000L

        private const val CORNER_TOP_LEFT = 0
        private const val CORNER_TOP_RIGHT = 1
        private const val CORNER_BOTTOM_LEFT = 2
        private const val CORNER_BOTTOM_RIGHT = 3

        var isRunning = false
            private set

        /** True while scheduled quiet hours have the floating window removed. */
        var isSleeping = false
            private set
    }
}

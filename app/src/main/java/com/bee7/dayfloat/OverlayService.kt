package com.bee7.dayfloat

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
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Foreground service (specialUse) that owns the floating overlay window.
 *
 * State machine:
 *  - MINI:   compact timeline card, snaps to any of the 4 corners.
 *  - BUBBLE: 48 dp icon shown after dragging the card to a screen edge.
 *  - TUCKED: bubble pushed halfway off-screen at 55% opacity after 3 s of
 *            inactivity (or when pushed against the edge); tap or pull
 *            inward to expand back to MINI.
 *
 * The window is a pure TYPE_APPLICATION_OVERLAY: no Activity and no
 * Picture-in-Picture is ever launched for the floating view.
 *
 * Data sources:
 *  - Google Calendar (when connected and selected in [Prefs]): every 60 s
 *    tick the day window is re-fetched through [GoogleCalendarClient]
 *    (events endpoint, singleEvents + orderBy=startTime), with the last
 *    successful fetch kept as the offline cache and the device calendar
 *    provider as the final fallback.
 *  - Local device provider (default/fallback): a ContentObserver on
 *    [CalendarContract.CONTENT_URI] (notifyForDescendants) reloads the
 *    timeline whenever any app updates local Calendar Storage (block
 *    shifts, title/color changes, additions, deletions), debounced 800 ms.
 *
 * The 60 s safety-net tick covers OEM builds (e.g. Lenovo ZUI) that
 * suppress observer callbacks and also acts as the Google poll interval;
 * ACTION_DATE_CHANGED / ACTION_TIMEZONE_CHANGED broadcasts handle day
 * rollover and travel. The notification carries a manual Refresh action.
 *
 * Pinning: long-pressing a block (or tapping a pill in the pinned
 * strip) toggles its pin; keys persist in SharedPreferences via
 * [Prefs.getPinnedEventKeys] and survive refreshes/reboots.
 */
class OverlayService : Service() {

    private enum class OverlayState { MINI, BUBBLE, TUCKED }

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

    // Calendar-storage change monitoring (local provider source)
    private var calendarObserver: ContentObserver? = null
    private var calendarReceiver: BroadcastReceiver? = null
    private var observerRefreshRunnable: Runnable? = null

    private var dragLastX = 0f
    private var dragLastY = 0f
    private var dragAccumulatedInward = 0f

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
        currentCorner = Prefs.getCorner(this).coerceIn(0, 3)
        overlayState = OverlayState.MINI

        val bounds = currentBounds()
        val pos = cornerPosition(bounds, currentCorner, params.width, params.height)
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
        view.post {
            recomputeInsets()
            reapplyCurrentPosition()
        }
        registerCalendarMonitoring()
        refreshEvents()
        scheduleTick()
    }

    private fun teardown() {
        unregisterCalendarMonitoring()
        cancelTuckTimer()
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

    /** Empty-state text matching the active data source and permissions. */
    private fun emptyMessage(): String = when {
        Prefs.isGoogleSource(this) && GoogleAuth.isConnected(this) ->
            getString(R.string.empty_no_events)
        CalendarReader.hasCalendarPermission(this) ->
            getString(R.string.empty_no_events)
        else ->
            getString(R.string.empty_no_permission)
    }

    // ------------------------------------------------------------------
    // Calendar storage monitoring (offline provider source)
    // ------------------------------------------------------------------

    /**
     * Registers the CalendarProvider ContentObserver and the local
     * system-broadcast receiver. The observer only matters for the local
     * device-provider source, but it is harmless while the Google source
     * is active (refreshes simply re-run the current source) and keeps
     * the fallback instant when the user switches back offline.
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
        val view = overlayView ?: return
        val startMillis = CalendarReader.startOfDay(System.currentTimeMillis())
        val endMillis = CalendarReader.endOfDay(startMillis)
        Thread {
            val list = try {
                fetchEventsForCurrentSource(startMillis, endMillis)
            } catch (t: Throwable) {
                Log.w(TAG, "Event refresh failed", t)
                emptyList()
            }
            Log.d(TAG, "refreshEvents: ${list.size} event(s) for window $startMillis..$endMillis")
            mainHandler.post { view.setEvents(list) }
        }.start()
    }

    /**
     * Fetches today's events from the active data source.
     *
     * Google Calendar (when selected and connected): live fetch first,
     * then the cached last fetch, then the local provider - so the card
     * still shows a timeline offline. The local device provider is the
     * default and permanent fallback otherwise.
     */
    private fun fetchEventsForCurrentSource(
        startMillis: Long,
        endMillis: Long
    ): List<CalendarReader.DayEvent> {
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
        if (!Prefs.isAutoTuck(this) && overlayState == OverlayState.TUCKED) {
            overlayState = OverlayState.BUBBLE
            view.animate().alpha(1f).setDuration(150L).start()
        }
        when (overlayState) {
            OverlayState.MINI -> {
                lp.width = miniWidthPx()
                lp.height = miniHeightPx()
                // Clamp the resized window inside the screen so it never
                // ends up off-screen after a live size change.
                clampInside(currentBounds(), lp)
                snapToNearestCorner(true)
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
    // Touch handling: drag, snap, collapse, tuck, expand
    // ------------------------------------------------------------------

    private fun handleTap() {
        cancelTuckTimer()
        when (overlayState) {
            OverlayState.MINI -> Unit
            OverlayState.BUBBLE, OverlayState.TUCKED -> expandToMini(true)
        }
    }

    private fun handleDragStart(rawX: Float, rawY: Float) {
        positionAnimator?.cancel()
        cancelTuckTimer()
        dragLastX = rawX
        dragLastY = rawY
        dragAccumulatedInward = 0f
    }

    private fun handleDragMove(rawX: Float, rawY: Float) {
        val lp = layoutParams ?: return
        val bounds = currentBounds()
        val dx = rawX - dragLastX
        val dy = rawY - dragLastY
        dragLastX = rawX
        dragLastY = rawY

        when (overlayState) {
            OverlayState.MINI -> {
                lp.x += dx.roundToInt()
                lp.y += dy.roundToInt()
                clampInside(bounds, lp)
                updateWindow()
                val leftReached = lp.x <= edgeSnapPx()
                val rightReached = lp.x + lp.width >= bounds.right - edgeSnapPx()
                if (leftReached || rightReached) {
                    collapseToBubble(leftReached)
                }
            }
            OverlayState.BUBBLE -> {
                lp.x += dx.roundToInt()
                lp.y += dy.roundToInt()
                clampInside(bounds, lp)
                updateWindow()
                if (Prefs.isAutoTuck(this)) {
                    val pushedLeft = lp.x <= edgeSnapPx()
                    val pushedRight = lp.x + lp.width >= bounds.right - edgeSnapPx()
                    if (pushedLeft || pushedRight) {
                        tuckedOnLeft = pushedLeft
                        startTucked(true)
                    }
                }
            }
            OverlayState.TUCKED -> {
                // Pull toward the screen center expands back to the card.
                val inward = if (tuckedOnLeft) dx else -dx
                dragAccumulatedInward += inward
                if (dragAccumulatedInward > dp(56f)) {
                    expandToMini(true)
                    return
                }
                lp.y += dy.roundToInt()
                clampVertical(bounds, lp)
                updateWindow()
            }
        }
    }

    private fun handleDragEnd() {
        when (overlayState) {
            OverlayState.MINI -> snapToNearestCorner(true)
            OverlayState.BUBBLE -> snapBubbleToEdge(true)
            OverlayState.TUCKED -> Unit
        }
    }

    private fun snapToNearestCorner(animate: Boolean) {
        val lp = layoutParams ?: return
        val bounds = currentBounds()
        val centerX = lp.x + lp.width / 2
        val centerY = lp.y + lp.height / 2
        currentCorner = when {
            centerX < bounds.centerX() && centerY < bounds.centerY() -> CORNER_TOP_LEFT
            centerX >= bounds.centerX() && centerY < bounds.centerY() -> CORNER_TOP_RIGHT
            centerX < bounds.centerX() && centerY >= bounds.centerY() -> CORNER_BOTTOM_LEFT
            else -> CORNER_BOTTOM_RIGHT
        }
        Prefs.setCorner(this, currentCorner)
        val pos = cornerPosition(bounds, currentCorner, lp.width, lp.height)
        moveWindowTo(pos.first, pos.second, animate)
    }

    private fun collapseToBubble(leftSide: Boolean) {
        val view = overlayView ?: return
        val lp = layoutParams ?: return
        val bounds = currentBounds()
        overlayState = OverlayState.BUBBLE
        view.setMode(TimelineOverlayView.Mode.BUBBLE)
        view.animate().alpha(1f).setDuration(120L).start()
        val oldCenterY = lp.y + lp.height / 2
        lp.width = bubbleSizePx()
        lp.height = bubbleSizePx()
        lp.y = max(oldCenterY - lp.height / 2, statusBarInset + dp(4f).roundToInt())
        lp.x = if (leftSide) dp(6f).roundToInt()
        else bounds.right - lp.width - dp(6f).roundToInt()
        view.invalidateOutline()
        updateWindow()
        scheduleTuckTimer()
    }

    private fun snapBubbleToEdge(animate: Boolean) {
        val lp = layoutParams ?: return
        val bounds = currentBounds()
        tuckedOnLeft = (lp.x + lp.width / 2) < bounds.centerX()
        clampVertical(bounds, lp)
        val targetX = if (tuckedOnLeft) dp(6f).roundToInt()
        else bounds.right - lp.width - dp(6f).roundToInt()
        moveWindowTo(targetX, lp.y, animate)
        scheduleTuckTimer()
    }

    private fun scheduleTuckTimer() {
        cancelTuckTimer()
        if (!Prefs.isAutoTuck(this)) return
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
        mainHandler.postDelayed(r, TUCK_DELAY_MS)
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
        overlayState = OverlayState.TUCKED
        applyTucked(animate)
    }

    private fun applyTucked(animate: Boolean) {
        val view = overlayView ?: return
        val lp = layoutParams ?: return
        val bounds = currentBounds()
        clampVertical(bounds, lp)
        val half = lp.width / 2
        val targetX = if (tuckedOnLeft) -half else bounds.right - half
        view.animate().alpha(0.55f).setDuration(if (animate) 180L else 0L).start()
        moveWindowTo(targetX, lp.y, animate)
    }

    private fun expandToMini(animate: Boolean) {
        cancelTuckTimer()
        val view = overlayView ?: return
        val lp = layoutParams ?: return
        val bounds = currentBounds()
        val visibleCenterX: Int = when (overlayState) {
            OverlayState.TUCKED ->
                if (tuckedOnLeft) dp(8f).roundToInt()
                else bounds.right - dp(8f).roundToInt()
            else -> lp.x + lp.width / 2
        }
        overlayState = OverlayState.MINI
        view.setMode(TimelineOverlayView.Mode.MINI)
        view.animate().alpha(1f).setDuration(150L).start()
        lp.width = miniWidthPx()
        lp.height = miniHeightPx()
        currentCorner = if (visibleCenterX < bounds.centerX()) {
            if (lp.y + lp.height / 2 < bounds.centerY()) CORNER_TOP_LEFT else CORNER_BOTTOM_LEFT
        } else {
            if (lp.y + lp.height / 2 < bounds.centerY()) CORNER_TOP_RIGHT
            else CORNER_BOTTOM_RIGHT
        }
        Prefs.setCorner(this, currentCorner)
        val pos = cornerPosition(bounds, currentCorner, lp.width, lp.height)
        view.invalidateOutline()
        moveWindowTo(pos.first, pos.second, animate)
    }

    private fun reapplyCurrentPosition() {
        when (overlayState) {
            OverlayState.MINI -> snapToNearestCorner(true)
            OverlayState.BUBBLE -> snapBubbleToEdge(false)
            OverlayState.TUCKED -> applyTucked(false)
        }
    }

    // ------------------------------------------------------------------
    // Window positioning helpers
    // ------------------------------------------------------------------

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
        positionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                lp.x = (startX + (targetX - startX) * t).roundToInt()
                lp.y = (startY + (targetY - startY) * t).roundToInt()
                updateWindow()
            }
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

    private fun clampInside(bounds: Rect, lp: WindowManager.LayoutParams) {
        val minX = edgeSnapPx()
        val maxX = bounds.right - lp.width - minX
        val minY = statusBarInset + dp(4f).roundToInt()
        val maxY = bounds.bottom - lp.height - max(dp(4f).roundToInt(), navigationBarInset)
        lp.x = lp.x.coerceIn(minX, max(minX, maxX))
        lp.y = lp.y.coerceIn(minY, max(minY, maxY))
    }

    private fun clampVertical(bounds: Rect, lp: WindowManager.LayoutParams) {
        val minY = statusBarInset + dp(4f).roundToInt()
        val maxY = bounds.bottom - lp.height - max(dp(4f).roundToInt(), navigationBarInset)
        lp.y = lp.y.coerceIn(minY, max(minY, maxY))
    }

    private fun edgeSnapPx(): Int = dp(2f).roundToInt()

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

        private const val CHANNEL_ID = "dayfloat_overlay_channel"
        private const val NOTIFICATION_ID = 42
        /** Poll/safety-net interval (Google poll + OEM observer fallback). */
        private const val TICK_MS = 60_000L
        /** Debounce window for Calendar Storage change notifications. */
        private const val OBSERVER_DEBOUNCE_MS = 800L
        private const val TUCK_DELAY_MS = 3_000L

        private const val CORNER_TOP_LEFT = 0
        private const val CORNER_TOP_RIGHT = 1
        private const val CORNER_BOTTOM_LEFT = 2
        private const val CORNER_BOTTOM_RIGHT = 3

        var isRunning = false
            private set
    }
}

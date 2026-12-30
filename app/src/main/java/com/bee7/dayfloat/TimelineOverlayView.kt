package com.bee7.dayfloat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.widget.OverScroller
import androidx.core.graphics.ColorUtils
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Custom Canvas view rendering the Google Calendar-style Day View.
 *
 * MINI mode draws a translucent dark rounded card with four zones:
 *
 *  - a top drag-handle bar (grabber pill): dragging ONLY this bar moves
 *    the floating window around the screen (free placement with soft
 *    edge-rail docking on release, handled by the service). When the
 *    service is serving the persisted offline snapshot, the header shows
 *    "Offline" on the LEFT and the cached time (HH:mm) on the RIGHT,
 *    around the centered handle - zero overlap ([setCachedHint]);
 *  - an optional pinned strip just below the bar, showing pinned blocks
 *    as compact pills sorted by start time (tap a pill to unpin);
 *  - a slim low-contrast hour rail on the left: compact hour numerals
 *    aligned to the hour gridlines (i.e. to the block start/end
 *    geometry) with a tiny tick per hour - flush inside the card, no
 *    heavy border or clutter. Its gutter width is user-configurable
 *    ([setHourRailWidthDp], 0 = rail hidden) so the rail can be squeezed
 *    to give event blocks more width;
 *  - a scrollable 24-hour timeline occupying the rest of the card:
 *    vertical drag scrolls to earlier/later blocks (with fling), and the
 *    view auto-scrolls the now-line into the viewport when the card
 *    opens or refreshes - as long as the user has not scrolled away
 *    manually; if they have, it re-centers only once "now" leaves the
 *    visible window.
 *
 * Long-pressing an event block pins/unpins it (haptic feedback, brighter
 * border and a pin dot mark pinned blocks). Pin keys are
 * "title|startTimeMillis" so they survive refreshes and reboots; the
 * service persists them via [Prefs].
 *
 * A single TAP on a timeline block (distinguished from a scroll or a
 * window drag by the touch-slop logic below) reports the tapped
 * occurrence via [TouchListener.onBlockTap] so the service can show the
 * compact event-detail mini-window; tapping anywhere else still toggles
 * collapse/expand.
 *
 * BUBBLE mode draws the compact 48 dp icon; the entire bubble surface
 * drags the window, as before. The view is refreshed on every
 * wall-clock minute boundary by an internal tick, so the clock label
 * and remaining-minutes countdown never drift; the tick can be paused
 * (screen off) via [setTickPaused] to save work while nothing is
 * visible.
 */
class TimelineOverlayView(context: Context) : View(context) {

    enum class Mode { MINI, BUBBLE }

    interface TouchListener {
        fun onSingleTap()
        fun onDragStart(rawX: Float, rawY: Float)
        fun onDragMove(rawX: Float, rawY: Float)
        fun onDragEnd(rawX: Float, rawY: Float)

        /** A block was long-pressed (or a pinned pill tapped): toggle its pin. */
        fun onPinToggle(pinKey: String)

        /**
         * A single tap (not a scroll or window drag) landed on an event
         * block: the service shows the compact detail mini-window near
         * [rawX]/[rawY]. Default no-op so implementers only need the
         * callbacks they actually use.
         */
        fun onBlockTap(event: CalendarReader.DayEvent, rawX: Float, rawY: Float) {
            // Optional callback; implemented by OverlayService.
        }
    }

    companion object {
        private const val MILLIS_PER_HOUR = 3_600_000L
        private const val DAY_MS = 24L * MILLIS_PER_HOUR
        private const val VISIBLE_HOURS = 4.0f
        private const val HEADER_DP = 18f
        private const val PIN_STRIP_DP = 24f
        private const val SNAP_ANIM_MS = 250
        /** Below this gutter width the numerals would clip: ticks only. */
        private const val RAIL_NUMERAL_MIN_DP = 12f
        private val DEFAULT_EVENT_COLOR = Color.rgb(138, 180, 248)
        private val CARD_BACKGROUND = Color.parseColor("#121418")
        private val CARD_BORDER = Color.parseColor("#33FFFFFF")
        private val TEXT_ON_BRIGHT = Color.parseColor("#121212")
        private val TEXT_ON_DARK = Color.WHITE
        private const val LUMINANCE_THRESHOLD = 0.5
    }

    var mode = Mode.MINI
        private set

    /** True only while the user drags the WINDOW via the header bar. */
    var isUserDragging = false
        private set

    private var touchListener: TouchListener? = null
    private var events: List<CalendarReader.DayEvent> = emptyList()
    private var emptyMessage = ""
    private var currentRadius = dp(18f)

    /** Last user-selected opacity in percent (20..100); scales blocks too. */
    private var opacityPercent = 100

    /** Keys ("title|startTimeMillis") of pinned blocks; persisted by the service. */
    private var pinnedKeys: Set<String> = emptySet()

    /** Cached time (HH:mm) for the header cue; empty = hidden. */
    private var cachedHint = ""

    /** "Offline" label drawn on the header's left while cached. */
    private val offlineLabel = context.getString(R.string.offline_cached_label)

    /** Hour-rail gutter width in px; 0 hides the rail entirely. */
    private var hourRailWidthPx = dp(14f)

    // Timeline scrolling state
    private val scroller = OverScroller(context)
    private var scrollOffsetPx = 0f
    private var followNow = true
    private var pendingSnap = false

    private val rect = RectF()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    // ViewConfiguration.getScaledMaximumFlingVelocity() is an int; the
    // VelocityTracker API wants a Float, so convert once up front.
    private val maxFlingVelocity =
        ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat()
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()

    private enum class TouchRegion { HEADER, PIN_STRIP, TIMELINE }

    private var downRawX = 0f
    private var downRawY = 0f
    private var downX = 0f
    private var downY = 0f
    private var lastTouchY = 0f
    private var touchDecided = false
    private var isWindowDrag = false
    private var isTimelineScroll = false
    private var longPressFired = false
    private var touchRegion = TouchRegion.TIMELINE
    private var velocityTracker: VelocityTracker? = null
    private var longPressRunnable: Runnable? = null

    private val tickHandler = Handler(Looper.getMainLooper())
    private var tickPaused = false
    private val tickRunnable = object : Runnable {
        override fun run() {
            invalidate()
            tickHandler.postDelayed(this, msToNextMinuteBoundary())
        }
    }

    /**
     * Delay until the next wall-clock minute boundary, so the on-screen
     * clock and the remaining-minutes countdown flip exactly when the
     * system clock does instead of drifting on a fixed 60 s interval.
     * Each tick re-derives the delay from the real clock, so scheduling
     * jitter can never accumulate.
     */
    private fun msToNextMinuteBoundary(): Long =
        60_000L - (System.currentTimeMillis() % 60_000L)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = CARD_BACKGROUND
        alpha = (255f * 0.6f).roundToInt().coerceIn(0, 255)
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = CARD_BORDER
        strokeWidth = dp(1f)
    }
    private val hourLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#33373E")
        strokeWidth = dp(1f)
    }
    private val hourLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5F6368")
        textSize = sp(9f)
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val eventFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val eventStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val eventTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = TEXT_ON_DARK
        textSize = sp(11f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        setShadowLayer(dp(2f), 0f, 0f, Color.argb(150, 0, 0, 0))
    }
    private val nowLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = dp(2f)
    }
    private val nowDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    private val nowInfoPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = sp(10f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        setShadowLayer(dp(2f), 0f, 0f, Color.argb(170, 0, 0, 0))
    }
    // Dark pill drawn behind the now-line labels so they stay readable
    // when they cross an event block or its title text.
    private val nowLabelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = CARD_BACKGROUND
        alpha = 216
    }
    private val emptyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9AA0A6")
        textSize = sp(11f)
        textAlign = Paint.Align.CENTER
    }
    private val cachedHintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9AA0A6")
        textSize = sp(8.5f)
    }
    private val bubbleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grabberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66FFFFFF")
    }
    private val pinPillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pinPillTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(9f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val pinDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        setShadowLayer(dp(2f), 0f, 0f, Color.argb(170, 0, 0, 0))
    }

    private val roundedOutline = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(
                0,
                0,
                view.width.coerceAtLeast(1),
                view.height.coerceAtLeast(1),
                currentRadius
            )
        }
    }

    init {
        outlineProvider = roundedOutline
        clipToOutline = true
    }

    fun setListener(listener: TouchListener?) {
        touchListener = listener
    }

    fun setMode(newMode: Mode) {
        if (mode == newMode) return
        mode = newMode
        currentRadius = if (mode == Mode.MINI) dp(18f) else dp(16f)
        if (mode == Mode.MINI) {
            // Freshly opened card: re-anchor on the current time.
            followNow = true
            scroller.forceFinished(true)
            pendingSnap = true
            snapToNow()
        }
        invalidateOutline()
        invalidate()
    }

    /**
     * Applies the user-selected background opacity (20..100 percent).
     * Scales the card background AND the event block fills; block
     * strokes, titles and the now-line stay fully opaque so they remain
     * crisp and legible on top of the translucent card.
     */
    fun applyBackgroundOpacity(opacityPercent: Int) {
        val pct = opacityPercent.coerceIn(20, 100)
        this.opacityPercent = pct
        bgPaint.alpha = (255f * pct / 100f).roundToInt().coerceIn(0, 255)
        invalidate()
    }

    fun setEvents(list: List<CalendarReader.DayEvent>) {
        events = list
        if (followNow) {
            snapToNow()
        } else {
            // The user scrolled away manually; only take over again once
            // the now-line has left the visible window so the card never
            // goes stale, but without fighting the user either.
            val ppm = pxPerMillis()
            if (ppm > 0f) {
                val now = System.currentTimeMillis()
                val nowY = timelineTopPx() +
                    (now - CalendarReader.startOfDay(now)) * ppm - scrollOffsetPx
                if (nowY < timelineTopPx() || nowY > height) {
                    followNow = true
                    snapToNow()
                }
            }
        }
        invalidate()
    }

    /** Replaces the pinned-key set (called by the service after toggling). */
    fun setPinnedKeys(keys: Set<String>) {
        pinnedKeys = keys
        invalidate()
    }

    fun setEmptyMessage(message: String) {
        emptyMessage = message
        invalidate()
    }

    /**
     * Sets/clears the cached-time for the header cue shown while the
     * overlay is serving the persisted snapshot: the view draws
     * "Offline" on the header's LEFT and this time on its RIGHT, around
     * the centered drag handle - zero overlap. Empty hides the cue once
     * live data arrives.
     */
    fun setCachedHint(hint: String) {
        if (cachedHint == hint) return
        cachedHint = hint
        invalidate()
    }

    /**
     * Applies the user-configured hour-rail gutter width (0..32 dp).
     * 0 hides the rail entirely (blocks start at the card's 8 dp
     * padding); narrow widths show ticks only; from 12 dp up the compact
     * hour numerals are drawn as well.
     */
    fun setHourRailWidthDp(widthDp: Int) {
        val px = dp(widthDp.coerceIn(0, 32).toFloat())
        if (hourRailWidthPx == px) return
        hourRailWidthPx = px
        invalidate()
    }

    /**
     * Pauses/resumes the per-minute invalidation tick. While paused
     * (screen off) nothing redraws; on resume the tick re-derives its
     * next boundary and repaints immediately. The bars animation is
     * never throttled while the overlay is visible - it runs on the
     * minute-boundary tick in every state (window, collapsed, docked).
     */
    fun setTickPaused(paused: Boolean) {
        if (tickPaused == paused) return
        tickPaused = paused
        if (paused) {
            tickHandler.removeCallbacks(tickRunnable)
        } else {
            tickHandler.removeCallbacks(tickRunnable)
            tickHandler.postDelayed(tickRunnable, msToNextMinuteBoundary())
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!tickPaused) {
            tickHandler.postDelayed(tickRunnable, msToNextMinuteBoundary())
        }
    }

    override fun onDetachedFromWindow() {
        tickHandler.removeCallbacks(tickRunnable)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        scrollOffsetPx = scrollOffsetPx.coerceIn(0f, maxScrollPx())
        if (pendingSnap && h > 0) {
            pendingSnap = false
            snapToNow()
        }
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollOffsetPx = scroller.currY.toFloat().coerceIn(0f, maxScrollPx())
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        if (mode == Mode.BUBBLE) {
            drawBubble(canvas)
        } else {
            drawTimeline(canvas)
        }
    }

    // ------------------------------------------------------------------
    // Scroll geometry
    // ------------------------------------------------------------------

    private fun headerPx(): Float = if (mode == Mode.MINI) dp(HEADER_DP) else 0f

    private fun pinStripPx(): Float =
        if (mode == Mode.MINI && pinnedKeys.isNotEmpty()) dp(PIN_STRIP_DP) else 0f

    private fun timelineTopPx(): Float = headerPx() + pinStripPx()

    private fun pxPerMillis(): Float {
        val viewport = height - timelineTopPx()
        if (viewport <= 0f) return 0f
        return viewport / (VISIBLE_HOURS * MILLIS_PER_HOUR)
    }

    private fun maxScrollPx(): Float {
        val ppm = pxPerMillis()
        if (ppm <= 0f) return 0f
        return (DAY_MS * ppm - (height - timelineTopPx())).coerceAtLeast(0f)
    }

    /**
     * Scrolls the now-line into the middle of the timeline viewport
     * (clamped near midnight so no dead space appears), animating when
     * the jump is large and snapping instantly otherwise.
     */
    fun snapToNow() {
        if (width <= 0 || height <= 0) {
            pendingSnap = true
            return
        }
        val ppm = pxPerMillis()
        if (ppm <= 0f) {
            pendingSnap = true
            return
        }
        val now = System.currentTimeMillis()
        val dayStart = CalendarReader.startOfDay(now)
        val spanMillis = (height - timelineTopPx()) / ppm
        val targetMillis = when {
            spanMillis >= DAY_MS -> 0f
            else -> ((now - dayStart) - spanMillis / 2f).coerceIn(0f, DAY_MS - spanMillis)
        }
        val targetPx = targetMillis * ppm
        val current = scrollOffsetPx.coerceIn(0f, maxScrollPx())
        if (abs(targetPx - current) > dp(24f)) {
            scroller.startScroll(
                0,
                current.roundToInt(),
                0,
                (targetPx - current).roundToInt(),
                SNAP_ANIM_MS
            )
            postInvalidateOnAnimation()
        } else {
            scroller.forceFinished(true)
            scrollOffsetPx = targetPx
            invalidate()
        }
    }

    // ------------------------------------------------------------------
    // Pin keys
    // ------------------------------------------------------------------

    /**
     * Stable identity of an occurrence across refreshes: title + start
     * time. DayEvent carries no provider event ID, and this key survives
     * calendar-ID re-issuing; titles are editable, so editing a pinned
     * event's title simply retires the pin rather than pinning a block
     * the user never chose.
     */
    private fun pinKeyOf(event: CalendarReader.DayEvent): String = "${event.title}|${event.begin}"

    private fun titleOfKey(key: String): String = key.substringBeforeLast('|')

    private fun beginOfKey(key: String): Long =
        key.substringAfterLast('|', "0").toLongOrNull() ?: 0L

    // ------------------------------------------------------------------
    // Drawing
    // ------------------------------------------------------------------

    private fun drawTimeline(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, currentRadius, currentRadius, bgPaint)
        canvas.drawRoundRect(rect, currentRadius, currentRadius, borderPaint)

        val now = System.currentTimeMillis()
        val dayStart = CalendarReader.startOfDay(now)
        val dayEnd = CalendarReader.endOfDay(dayStart)

        val headerH = headerPx()
        val stripH = pinStripPx()
        val timelineTop = headerH + stripH
        val viewportH = height - timelineTop
        val ppm = if (viewportH > 0f) viewportH / (VISIBLE_HOURS * MILLIS_PER_HOUR) else 0f
        if (ppm <= 0f) return

        // Drag-handle bar: grabber pill centered near the top.
        if (headerH > 0f) {
            rect.set(width / 2f - dp(20f), dp(6.5f), width / 2f + dp(20f), dp(10.5f))
            canvas.drawRoundRect(rect, dp(2f), dp(2f), grabberPaint)
        }

        // Split header cue while the card serves the persisted snapshot:
        // "Offline" on the left, the cached time on the right, and the
        // centered drag handle between them - zero overlap.
        if (cachedHint.isNotEmpty() && headerH > 0f) {
            cachedHintPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(offlineLabel, dp(8f), dp(12.5f), cachedHintPaint)
            cachedHintPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(cachedHint, width - dp(8f), dp(12.5f), cachedHintPaint)
        }

        drawPinnedStrip(canvas, headerH, stripH)

        fun y(millis: Long): Float =
            timelineTop + (millis - dayStart) * ppm - scrollOffsetPx

        // Slim, user-configurable hour rail: a low-contrast left gutter
        // with compact hour numerals aligned to the hour gridlines (the
        // block start/end geometry). 0 width hides the rail; narrow
        // widths draw ticks only; from 12 dp up numerals join in. Blocks
        // start right of the rail - no heavy border, box or clutter.
        val railEnabled = hourRailWidthPx > 0f
        val showNumerals = hourRailWidthPx >= dp(RAIL_NUMERAL_MIN_DP)
        val contentLeft = if (railEnabled) hourRailWidthPx + dp(3f) else dp(8f)
        val contentRight = width - dp(8f)

        // Everything below belongs to the scrollable timeline area; clip
        // it so scrolled content never bleeds under the header/strip.
        canvas.save()
        canvas.clipRect(0f, timelineTop, width.toFloat(), height.toFloat())

        // Subtle horizontal hour gridlines with the hour-rail numerals:
        // compact 12-hour numerals (1..12) sit just above each line,
        // right-aligned inside the gutter, with a tiny tick bridging the
        // gutter to the gridline.
        val firstVisibleMillis = dayStart + (scrollOffsetPx / ppm).toLong()
        val rawStartHour = ((firstVisibleMillis - dayStart) / MILLIS_PER_HOUR).toInt()
        val startHour = rawStartHour.coerceIn(0, 24)
        for (h in startHour..24) {
            val millis = dayStart + h * MILLIS_PER_HOUR
            val lineY = y(millis)
            if (lineY < timelineTop - dp(12f)) continue
            if (lineY > height + dp(12f)) break
            canvas.drawLine(contentLeft, lineY, contentRight, lineY, hourLinePaint)
            if (railEnabled) {
                if (showNumerals) {
                    val hour12 = if (h % 12 == 0) 12 else h % 12
                    canvas.drawText("$hour12", hourRailWidthPx - dp(2f), lineY - dp(3f), hourLabelPaint)
                }
                canvas.drawLine(hourRailWidthPx, lineY, contentLeft, lineY, hourLinePaint)
            }
        }

        // Now-label geometry: the labels sit BELOW the line when there is
        // room (above it only when the line hugs the card bottom) and get
        // a dark pill behind them. Event titles never get suppressed: a
        // title whose usual spot would land inside the label band is
        // shifted below the band instead, so both stay readable.
        val nowY = y(now)
        val nowVisible = nowY >= timelineTop - dp(20f) && nowY <= height + dp(20f)
        var labelBandTop = 0f
        var labelBandBottom = 0f
        if (nowVisible) {
            val labelBelow = nowY <= height - dp(20f)
            val labelBaseline = if (labelBelow) nowY + dp(14f) else nowY - dp(6f)
            val labelMetrics = nowInfoPaint.fontMetrics
            labelBandTop = labelBaseline + labelMetrics.top - dp(3f)
            labelBandBottom = labelBaseline + labelMetrics.bottom + dp(3f)
        }

        // Rounded, color-coded event blocks with a crisp 3 dp gap between
        // back-to-back events (1.5 dp inset on top and bottom each).
        var runningEvent: CalendarReader.DayEvent? = null
        for (event in events) {
            val beginClamped = max(event.begin, dayStart)
            val endClamped = min(event.end, dayEnd)
            if (endClamped <= beginClamped) continue

            val top = y(beginClamped)
            val bottom = y(endClamped)
            if (bottom < timelineTop + dp(2f) || top > height) continue

            val blockTop = max(top, timelineTop + dp(1f)) + dp(1.5f)
            val blockBottom = min(bottom, height - dp(2f)) - dp(1.5f)
            if (blockBottom - blockTop < dp(3f)) continue

            val blockColor = adjustedColor(event.color)
            eventFillPaint.color = blockColor
            // The opacity slider scales the block fill too, but keeps a
            // visibility floor so blocks never disappear entirely.
            eventFillPaint.alpha = (225f * opacityPercent / 100f).roundToInt().coerceIn(56, 225)
            val isPinned = pinnedKeys.contains(pinKeyOf(event))
            eventStrokePaint.color = blockColor
            eventStrokePaint.alpha = if (isPinned) 235 else 140

            rect.set(contentLeft, blockTop, contentRight, blockBottom)
            canvas.drawRoundRect(rect, dp(7f), dp(7f), eventFillPaint)
            canvas.drawRoundRect(rect, dp(7f), dp(7f), eventStrokePaint)
            if (isPinned && blockBottom - blockTop >= dp(10f)) {
                canvas.drawCircle(contentRight - dp(9f), blockTop + dp(9f), dp(2.5f), pinDotPaint)
            }

            // Title row pinned at the top of the block's visible portion
            // (blockTop is already clamped to the visible area) with a
            // small top padding. If the now-line labels occupy that spot
            // (the now line sits at the top of the active block), the
            // title shifts below the label band instead of being hidden:
            // the title is ALWAYS drawn when the block is tall enough,
            // and the time pills never overlap it.
            val titleMetrics = eventTitlePaint.fontMetrics
            var titleBaseline = blockTop + dp(13f)
            if (titleBaseline + titleMetrics.top < blockTop + dp(2f)) {
                titleBaseline = blockTop + dp(2f) - titleMetrics.top
            }
            if (nowVisible &&
                titleBaseline + titleMetrics.bottom > labelBandTop &&
                titleBaseline + titleMetrics.top < labelBandBottom
            ) {
                val shifted = labelBandBottom - titleMetrics.top + dp(3f)
                if (shifted + titleMetrics.bottom <= blockBottom - dp(2f)) {
                    titleBaseline = shifted
                }
            }
            if (blockBottom - blockTop >= dp(16f)) {
                val avail = rect.width() - dp(12f)
                if (avail > sp(12f)) {
                    val darkText = ColorUtils.calculateLuminance(blockColor) > LUMINANCE_THRESHOLD
                    eventTitlePaint.color = if (darkText) TEXT_ON_BRIGHT else TEXT_ON_DARK
                    if (darkText) {
                        eventTitlePaint.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                    } else {
                        eventTitlePaint.setShadowLayer(dp(2f), 0f, 0f, Color.argb(150, 0, 0, 0))
                    }
                    val title = TextUtils.ellipsize(
                        event.title,
                        eventTitlePaint,
                        avail,
                        TextUtils.TruncateAt.END
                    ).toString()
                    canvas.drawText(title, rect.left + dp(6f), titleBaseline, eventTitlePaint)
                }
            }

            if (event.begin <= now && event.end > now) runningEvent = event
        }

        // Empty state near the top of the timeline area so the now-line
        // never cuts through the text.
        if (events.isEmpty() && emptyMessage.isNotEmpty()) {
            canvas.drawText(emptyMessage, width / 2f, timelineTop + dp(28f), emptyPaint)
        }

        // Crisp white now-line with a small dot on the left, clock time
        // and remaining minutes drawn on dark pills; titles shift out of
        // their way instead of disappearing (see the block loop above).
        if (nowVisible) {
            val labelBelow = nowY <= height - dp(20f)
            val labelBaseline = if (labelBelow) nowY + dp(14f) else nowY - dp(6f)
            val lineStart = dp(9f)
            val lineEnd = width - dp(10f)
            canvas.drawLine(lineStart, nowY, lineEnd, nowY, nowLinePaint)
            canvas.drawCircle(lineStart, nowY, dp(3.5f), nowDotPaint)

            drawNowLabel(canvas, formatClock(now), lineStart + dp(10f), labelBaseline, Paint.Align.LEFT)

            runningEvent?.let { ev ->
                // Recomputed straight from the event end every draw, so
                // the countdown is always derived from the real clock.
                val remainMin = ceil(max(0L, ev.end - now) / 60000.0).toInt()
                drawNowLabel(canvas, "${remainMin}m left", lineEnd, labelBaseline, Paint.Align.RIGHT)
            }
        }

        canvas.restore()
    }

    /** Draws one now-line label on a dark rounded pill for readability. */
    private fun drawNowLabel(
        canvas: Canvas,
        text: String,
        anchorX: Float,
        baselineY: Float,
        align: Paint.Align
    ) {
        val textWidth = nowInfoPaint.measureText(text)
        val metrics = nowInfoPaint.fontMetrics
        val padH = dp(6f)
        val padV = dp(2f)
        val left = when (align) {
            Paint.Align.RIGHT -> anchorX - textWidth - padH
            Paint.Align.CENTER -> anchorX - textWidth / 2f - padH
            else -> anchorX - padH
        }
        rect.set(
            left,
            baselineY + metrics.top - padV,
            left + textWidth + padH * 2f,
            baselineY + metrics.bottom + padV
        )
        canvas.drawRoundRect(rect, dp(7f), dp(7f), nowLabelBgPaint)
        nowInfoPaint.textAlign = align
        canvas.drawText(text, anchorX, baselineY, nowInfoPaint)
    }

    // ------------------------------------------------------------------
    // Pinned strip
    // ------------------------------------------------------------------

    private class PinnedPill(val rect: RectF, val key: String, val label: String)

    /**
     * Lays out the pinned-strip pills (shared by drawing and tap
     * hit-testing), sorted by start time and clipped to the card width.
     */
    private fun pinnedPills(): List<PinnedPill> {
        if (mode != Mode.MINI || pinnedKeys.isEmpty()) return emptyList()
        val pills = ArrayList<PinnedPill>()
        val pillH = dp(15f)
        val y0 = headerPx() + (pinStripPx() - pillH) / 2f
        val maxRight = width - dp(6f)
        var x = dp(8f)
        for (key in pinnedKeys.sortedBy { beginOfKey(it) }) {
            val title = titleOfKey(key).ifBlank { "Event" }
            val label = TextUtils.ellipsize(
                title,
                pinPillTextPaint,
                dp(64f),
                TextUtils.TruncateAt.END
            ).toString()
            val pillW = pinPillTextPaint.measureText(label) + dp(14f)
            if (x + pillW > maxRight) break
            pills.add(PinnedPill(RectF(x, y0, x + pillW, y0 + pillH), key, label))
            x += pillW + dp(5f)
        }
        return pills
    }

    private fun drawPinnedStrip(canvas: Canvas, headerH: Float, stripH: Float) {
        if (stripH <= 0f) return
        val pills = pinnedPills()
        val pillH = dp(15f)
        val y0 = headerH + (stripH - pillH) / 2f
        val fm = pinPillTextPaint.fontMetrics
        for (pill in pills) {
            val title = titleOfKey(pill.key).ifBlank { "Event" }
            val color = events.firstOrNull { pinKeyOf(it) == pill.key }?.color
                ?: CalendarReader.fallbackColor(title)
            pinPillPaint.color = color
            pinPillPaint.alpha = (225f * opacityPercent / 100f).roundToInt().coerceIn(90, 225)
            canvas.drawRoundRect(pill.rect, dp(7f), dp(7f), pinPillPaint)
            val darkText = ColorUtils.calculateLuminance(color) > LUMINANCE_THRESHOLD
            pinPillTextPaint.color = if (darkText) TEXT_ON_BRIGHT else TEXT_ON_DARK
            val baseline = pill.rect.centerY() - (fm.ascent + fm.descent) / 2f
            canvas.drawText(pill.label, pill.rect.left + dp(7f), baseline, pinPillTextPaint)
        }
        if (pills.isNotEmpty() && pills.size < pinnedKeys.size) {
            pinPillTextPaint.color = Color.parseColor("#CCCCCC")
            val baseline = y0 + pillH / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(
                "+${pinnedKeys.size - pills.size}",
                pills.last().rect.right + dp(6f),
                baseline,
                pinPillTextPaint
            )
        }
    }

    private fun drawBubble(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, currentRadius, currentRadius, bgPaint)
        canvas.drawRoundRect(rect, currentRadius, currentRadius, borderPaint)

        bubbleFillPaint.color = Color.rgb(138, 180, 248)
        rect.set(dp(11f), dp(13f), dp(33f), dp(19f))
        canvas.drawRoundRect(rect, dp(3f), dp(3f), bubbleFillPaint)

        bubbleFillPaint.color = Color.rgb(242, 139, 130)
        rect.set(dp(11f), dp(23f), dp(27f), dp(29f))
        canvas.drawRoundRect(rect, dp(3f), dp(3f), bubbleFillPaint)

        canvas.drawLine(dp(9f), dp(36f), width - dp(9f), dp(36f), nowLinePaint)
        canvas.drawCircle(dp(9f), dp(36f), dp(3f), nowDotPaint)
    }

    private fun adjustedColor(color: Int): Int {
        // CalendarReader already guarantees a non-zero color via its
        // keyword/palette fallback; this remains the last-resort safety
        // net plus a contrast bump for very dark colors.
        var c = if (color == 0 || Color.alpha(color) == 0) DEFAULT_EVENT_COLOR else color
        val luminance =
            (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)) / 255f
        if (luminance < 0.30f) c = ColorUtils.blendARGB(c, Color.WHITE, 0.35f)
        return c
    }

    /** 12-hour clock label (h:mm a), e.g. "1:17 PM", independent of device locale quirks. */
    private fun formatClock(millis: Long): String {
        val cal = Calendar.getInstance()
        cal.timeInMillis = millis
        val hour24 = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val amPm = if (hour24 < 12) "AM" else "PM"
        val rawHour12 = hour24 % 12
        val hour12 = if (rawHour12 == 0) 12 else rawHour12
        return String.format(Locale.US, "%d:%02d %s", hour12, minute, amPm)
    }

    // ------------------------------------------------------------------
    // Touch handling: header drags the window, timeline scrolls, blocks pin
    // ------------------------------------------------------------------

    private fun regionAt(x: Float, y: Float): TouchRegion = when {
        mode == Mode.BUBBLE -> TouchRegion.HEADER // the whole bubble surface drags
        y < headerPx() -> TouchRegion.HEADER
        pinnedKeys.isNotEmpty() && y < headerPx() + pinStripPx() -> TouchRegion.PIN_STRIP
        else -> TouchRegion.TIMELINE
    }

    /** The event occurrence under the given view-local Y, if any. */
    private fun eventAt(viewY: Float): CalendarReader.DayEvent? {
        val ppm = pxPerMillis()
        if (ppm <= 0f) return null
        val dayStart = CalendarReader.startOfDay(System.currentTimeMillis())
        val millis = dayStart + ((viewY - timelineTopPx() + scrollOffsetPx) / ppm).toLong()
        return events.firstOrNull { it.begin <= millis && millis < it.end }
    }

    /** The event currently running at [nowMillis], if any (auto-pop-up). */
    fun runningEvent(nowMillis: Long): CalendarReader.DayEvent? =
        events.firstOrNull { it.begin <= nowMillis && nowMillis < it.end }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain()
                velocityTracker?.addMovement(event)
                downRawX = event.rawX
                downRawY = event.rawY
                downX = event.x
                downY = event.y
                lastTouchY = event.y
                isUserDragging = false
                isWindowDrag = false
                isTimelineScroll = false
                longPressFired = false
                touchDecided = false
                scroller.forceFinished(true)
                touchRegion = regionAt(event.x, event.y)
                if (touchRegion == TouchRegion.TIMELINE) {
                    scheduleLongPress()
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                if (!touchDecided && !longPressFired &&
                    (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop)
                ) {
                    touchDecided = true
                    cancelLongPressTimer()
                    when (touchRegion) {
                        TouchRegion.HEADER -> {
                            // Only the header bar moves the floating window.
                            isWindowDrag = true
                            isUserDragging = true
                            touchListener?.onDragStart(downRawX, downRawY)
                        }
                        TouchRegion.TIMELINE -> {
                            // Dragging inside the calendar area scrolls it.
                            isTimelineScroll = true
                            followNow = false
                            scroller.forceFinished(true)
                        }
                        TouchRegion.PIN_STRIP -> Unit // strip is tap-only
                    }
                }
                if (isWindowDrag) {
                    touchListener?.onDragMove(event.rawX, event.rawY)
                } else if (isTimelineScroll) {
                    val dy = event.y - lastTouchY
                    lastTouchY = event.y
                    scrollOffsetPx = (scrollOffsetPx - dy).coerceIn(0f, maxScrollPx())
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000, maxFlingVelocity)
                val velocityY = velocityTracker?.yVelocity ?: 0f
                if (isWindowDrag) {
                    isUserDragging = false
                    touchListener?.onDragEnd(event.rawX, event.rawY)
                } else if (isTimelineScroll) {
                    startFling(velocityY)
                } else if (!longPressFired &&
                    abs(event.x - downX) + abs(event.y - downY) <= touchSlop
                ) {
                    when (touchRegion) {
                        TouchRegion.PIN_STRIP ->
                            pinnedPills().firstOrNull { it.rect.contains(downX, downY) }?.let { pill ->
                                touchListener?.onPinToggle(pill.key)
                            }
                        TouchRegion.TIMELINE -> {
                            // A tap on a block opens its detail mini-window;
                            // a tap on empty timeline still toggles collapse.
                            // Scrolls and window drags never reach this
                            // branch (touchDecided / isWindowDrag guard it).
                            val tapped = eventAt(downY)
                            if (tapped == null) {
                                performClick()
                            } else {
                                touchListener?.onBlockTap(tapped, downRawX, downRawY)
                            }
                        }
                        else -> performClick()
                    }
                }
                endTouch()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (isWindowDrag) {
                    isUserDragging = false
                    touchListener?.onDragEnd(event.rawX, event.rawY)
                }
                endTouch()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun startFling(rawVelocityY: Float) {
        val maxScroll = maxScrollPx().roundToInt()
        if (maxScroll <= 0) return
        val current = scrollOffsetPx.roundToInt().coerceIn(0, maxScroll)
        // Finger moving down (positive velocity) reveals earlier hours,
        // i.e. the scroll offset decreases - hence the negation.
        scroller.fling(0, current, 0, (-rawVelocityY).roundToInt(), 0, 0, 0, maxScroll)
        postInvalidateOnAnimation()
    }

    private fun endTouch() {
        cancelLongPressTimer()
        velocityTracker?.recycle()
        velocityTracker = null
        isWindowDrag = false
        isTimelineScroll = false
    }

    private fun scheduleLongPress() {
        cancelLongPressTimer()
        val r = Runnable {
            longPressRunnable = null
            if (longPressFired || touchDecided || isWindowDrag || isTimelineScroll) return@Runnable
            val target = eventAt(downY) ?: return@Runnable
            longPressFired = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            touchListener?.onPinToggle(pinKeyOf(target))
        }
        longPressRunnable = r
        postDelayed(r, longPressTimeout)
    }

    // Named ...Timer because View already declares a final
    // cancelLongPress(); a private helper must not hide it.
    private fun cancelLongPressTimer() {
        longPressRunnable?.let { removeCallbacks(it) }
        longPressRunnable = null
    }

    override fun performClick(): Boolean {
        super.performClick()
        touchListener?.onSingleTap()
        return true
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
}

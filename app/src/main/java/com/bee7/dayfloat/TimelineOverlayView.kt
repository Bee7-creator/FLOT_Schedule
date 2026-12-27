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
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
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
 * MINI mode draws a translucent dark rounded card with a vertical
 * 24-hour timeline: rounded color-coded event blocks spanning the full
 * card width (no left hour gutter), subtle horizontal hour gridlines and
 * a crisp white now-line ("1:05 PM" on the left, "10m left" on the right)
 * that auto-centers on the current time. Both labels are drawn on a
 * small dark pill below the line and never overlap block titles. Title
 * text color adapts to the luminance of each event block color, and the
 * opacity slider scales the card background AND the event blocks. BUBBLE
 * mode draws a compact 48 dp rounded-square icon. The view is refreshed
 * every 60 seconds by an internal tick.
 */
class TimelineOverlayView(context: Context) : View(context) {

    enum class Mode { MINI, BUBBLE }

    interface TouchListener {
        fun onSingleTap()
        fun onDragStart(rawX: Float, rawY: Float)
        fun onDragMove(rawX: Float, rawY: Float)
        fun onDragEnd(rawX: Float, rawY: Float)
    }

    companion object {
        private const val TICK_MS = 60_000L
        private const val MILLIS_PER_HOUR = 3_600_000L
        private const val VISIBLE_HOURS = 4.0f
        private val DEFAULT_EVENT_COLOR = Color.rgb(138, 180, 248)
        private val CARD_BACKGROUND = Color.parseColor("#121418")
        private val CARD_BORDER = Color.parseColor("#33FFFFFF")
        private val TEXT_ON_BRIGHT = Color.parseColor("#121212")
        private val TEXT_ON_DARK = Color.WHITE
        private const val LUMINANCE_THRESHOLD = 0.5
    }

    var mode = Mode.MINI
        private set

    var isUserDragging = false
        private set

    private var touchListener: TouchListener? = null
    private var events: List<CalendarReader.DayEvent> = emptyList()
    private var emptyMessage = ""
    private var currentRadius = dp(18f)

    /** Last user-selected opacity in percent (20..100); scales blocks too. */
    private var opacityPercent = 100

    private val rect = RectF()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downRawX = 0f
    private var downRawY = 0f

    private val tickHandler = Handler(Looper.getMainLooper())
    private val tickRunnable = object : Runnable {
        override fun run() {
            invalidate()
            tickHandler.postDelayed(this, TICK_MS)
        }
    }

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
    private val bubbleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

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
        invalidate()
    }

    fun setEmptyMessage(message: String) {
        emptyMessage = message
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        tickHandler.postDelayed(tickRunnable, TICK_MS)
    }

    override fun onDetachedFromWindow() {
        tickHandler.removeCallbacks(tickRunnable)
        super.onDetachedFromWindow()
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

    private fun drawTimeline(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, currentRadius, currentRadius, bgPaint)
        canvas.drawRoundRect(rect, currentRadius, currentRadius, borderPaint)

        val now = System.currentTimeMillis()
        val dayStart = CalendarReader.startOfDay(now)
        val dayEnd = CalendarReader.endOfDay(dayStart)

        val pxPerHour = height / VISIBLE_HOURS
        val pxPerMillis = pxPerHour / MILLIS_PER_HOUR
        val spanMillis = (height / pxPerMillis).toLong()
        val halfSpan = spanMillis / 2

        // Auto-center on "now" while keeping the timeline filled with the
        // current day (clamped near midnight so no dead space appears).
        val center = when {
            now - dayStart < halfSpan -> dayStart + halfSpan
            dayEnd - now < halfSpan -> dayEnd - halfSpan
            else -> now
        }

        fun y(millis: Long): Float = height / 2f + (millis - center) * pxPerMillis

        // No left hour gutter: event blocks span the full card width with
        // an 8 dp horizontal inner padding on both sides.
        val contentLeft = dp(8f)
        val contentRight = width - dp(8f)

        // Subtle horizontal hour gridlines (no hour number labels).
        val firstVisibleMillis = center - halfSpan
        val rawStartHour = ((firstVisibleMillis - dayStart) / MILLIS_PER_HOUR).toInt()
        val startHour = rawStartHour.coerceIn(0, 24)
        for (h in startHour..24) {
            val millis = dayStart + h * MILLIS_PER_HOUR
            val lineY = y(millis)
            if (lineY < dp(-12f)) continue
            if (lineY > height + dp(12f)) break
            canvas.drawLine(contentLeft, lineY, contentRight, lineY, hourLinePaint)
        }

        // Now-label geometry: the labels sit BELOW the line when there is
        // room (above it only when the line hugs the card bottom) and get
        // a dark pill behind them. Event titles are suppressed while they
        // would land inside the label band, so the two never overlap.
        val nowY = y(now)
        val labelBelow = nowY <= height - dp(20f)
        val labelBaseline = if (labelBelow) nowY + dp(14f) else nowY - dp(6f)
        val labelMetrics = nowInfoPaint.fontMetrics
        val labelBandTop = labelBaseline + labelMetrics.top - dp(3f)
        val labelBandBottom = labelBaseline + labelMetrics.bottom + dp(3f)

        // Rounded, color-coded event blocks with a crisp 3 dp gap between
        // back-to-back events (1.5 dp inset on top and bottom each).
        var runningEvent: CalendarReader.DayEvent? = null
        for (event in events) {
            val beginClamped = max(event.begin, dayStart)
            val endClamped = min(event.end, dayEnd)
            if (endClamped <= beginClamped) continue

            val top = y(beginClamped)
            val bottom = y(endClamped)
            if (bottom < dp(4f) || top > height - dp(4f)) continue

            val blockTop = max(top, dp(8f)) + dp(1.5f)
            val blockBottom = min(bottom, height - dp(8f)) - dp(1.5f)
            if (blockBottom - blockTop < dp(3f)) continue

            val blockColor = adjustedColor(event.color)
            eventFillPaint.color = blockColor
            // The opacity slider scales the block fill too, but keeps a
            // visibility floor so blocks never disappear entirely.
            eventFillPaint.alpha = (225f * opacityPercent / 100f).roundToInt().coerceIn(56, 225)
            eventStrokePaint.color = blockColor
            eventStrokePaint.alpha = 140

            rect.set(contentLeft, blockTop, contentRight, blockBottom)
            canvas.drawRoundRect(rect, dp(7f), dp(7f), eventFillPaint)
            canvas.drawRoundRect(rect, dp(7f), dp(7f), eventStrokePaint)

            // Tiny title text only when the block height allows it AND the
            // title would not collide with the now-line label band, in a
            // color chosen from the block's luminance so it is readable on
            // both bright (yellow, light blue) and dark blocks.
            val titleBaseline = blockTop + dp(13f)
            if (blockBottom - blockTop >= dp(16f) &&
                (titleBaseline < labelBandTop || titleBaseline > labelBandBottom)
            ) {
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

        // Empty state near the top of the card so the now-line never
        // cuts through the text.
        if (events.isEmpty() && emptyMessage.isNotEmpty()) {
            canvas.drawText(emptyMessage, width / 2f, dp(30f), emptyPaint)
        }

        // Crisp white now-line with a small dot on the left, clock time
        // and remaining minutes drawn on dark pills that never collide
        // with event titles.
        val lineStart = dp(9f)
        val lineEnd = width - dp(10f)
        canvas.drawLine(lineStart, nowY, lineEnd, nowY, nowLinePaint)
        canvas.drawCircle(lineStart, nowY, dp(3.5f), nowDotPaint)

        drawNowLabel(canvas, formatClock(now), lineStart + dp(10f), labelBaseline, Paint.Align.LEFT)

        runningEvent?.let { ev ->
            val remainMin = ceil(max(0L, ev.end - now) / 60000.0).toInt()
            drawNowLabel(canvas, "${remainMin}m left", lineEnd, labelBaseline, Paint.Align.RIGHT)
        }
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                isUserDragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val movedX = abs(event.rawX - downRawX)
                val movedY = abs(event.rawY - downRawY)
                if (!isUserDragging && (movedX > touchSlop || movedY > touchSlop)) {
                    isUserDragging = true
                    touchListener?.onDragStart(downRawX, downRawY)
                }
                if (isUserDragging) {
                    touchListener?.onDragMove(event.rawX, event.rawY)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (isUserDragging) {
                    touchListener?.onDragEnd(event.rawX, event.rawY)
                } else {
                    performClick()
                }
                isUserDragging = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (isUserDragging) {
                    touchListener?.onDragEnd(event.rawX, event.rawY)
                }
                isUserDragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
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

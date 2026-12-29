package com.bee7.dayfloat

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Builds the compact connected event-detail mini-card shown as a second
 * overlay window when the user taps a timeline block (distinguished from
 * a scroll or a drag by the view's touch handling). Pure framework
 * widgets with a programmatic layout - no new XML resources, no new
 * dependencies.
 *
 * Shows a color badge, the full title, the start-end time range and the
 * description when present. Dismissal (tap-outside via
 * FLAG_WATCH_OUTSIDE_TOUCH, the close button) is wired by the service
 * through [onClose]; the alpha entrance runs on the compositor.
 */
object EventDetailCard {

    private val CARD_BG = Color.parseColor("#16181D")
    private val CARD_STROKE = Color.parseColor("#33FFFFFF")
    private val TEXT_PRIMARY = Color.WHITE
    private val TEXT_SECONDARY = Color.parseColor("#9AA0A6")
    private val TEXT_BODY = Color.parseColor("#BDC1C6")

    /** Builds the detail card content view for one event occurrence. */
    fun build(context: Context, event: CalendarReader.DayEvent, onClose: () -> Unit): View {
        val root = LinearLayout(context)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(
            dp(context, 14f).roundToInt(),
            dp(context, 12f).roundToInt(),
            dp(context, 14f).roundToInt(),
            dp(context, 14f).roundToInt()
        )
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.RECTANGLE
        bg.cornerRadius = dp(context, 16f)
        bg.setColor(CARD_BG)
        bg.setStroke(dp(context, 1f).roundToInt(), CARD_STROKE)
        root.background = bg

        // Header row: color badge + full title + close button.
        val header = LinearLayout(context)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL

        val badge = View(context)
        val badgeBg = GradientDrawable()
        badgeBg.shape = GradientDrawable.RECTANGLE
        badgeBg.cornerRadius = dp(context, 3f)
        badgeBg.setColor(event.color)
        badge.background = badgeBg
        header.addView(
            badge,
            LinearLayout.LayoutParams(
                dp(context, 10f).roundToInt(),
                dp(context, 10f).roundToInt()
            )
        )

        val title = TextView(context)
        title.text = event.title
        title.setTextColor(TEXT_PRIMARY)
        title.textSize = 15f
        title.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        title.maxLines = 2
        title.ellipsize = TextUtils.TruncateAt.END
        val titleParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        titleParams.marginStart = dp(context, 8f).roundToInt()
        header.addView(title, titleParams)

        val close = TextView(context)
        close.text = "\u2715"
        close.contentDescription = context.getString(R.string.event_detail_close)
        close.setTextColor(TEXT_SECONDARY)
        close.textSize = 14f
        close.setPadding(
            dp(context, 6f).roundToInt(),
            dp(context, 2f).roundToInt(),
            0,
            dp(context, 2f).roundToInt()
        )
        close.setOnClickListener { onClose() }
        header.addView(close)

        root.addView(header)

        // Start - end time range on one compact line.
        val fmt = SimpleDateFormat("h:mm a", Locale.US)
        val range = TextView(context)
        range.text = fmt.format(Date(event.begin)) + " \u2013 " + fmt.format(Date(event.end))
        range.setTextColor(TEXT_SECONDARY)
        range.textSize = 13f
        val rangeParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        rangeParams.topMargin = dp(context, 6f).roundToInt()
        root.addView(range, rangeParams)

        // Description, only when the source actually carries one.
        if (event.description.isNotBlank()) {
            val desc = TextView(context)
            desc.text = event.description
            desc.setTextColor(TEXT_BODY)
            desc.textSize = 13f
            desc.maxLines = 8
            desc.ellipsize = TextUtils.TruncateAt.END
            val descParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            descParams.topMargin = dp(context, 8f).roundToInt()
            root.addView(desc, descParams)
        }

        return root
    }

    private fun dp(context: Context, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)
}

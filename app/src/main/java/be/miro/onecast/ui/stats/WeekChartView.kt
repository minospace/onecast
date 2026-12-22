package be.miro.onecast.ui.stats

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import be.miro.onecast.R
import be.miro.onecast.playback.EpochDay
import be.miro.onecast.ui.DesignTokens
import be.miro.onecast.ui.ExpressiveTheme
import be.miro.onecast.ui.Format
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Seven bars, one per day, with the selected day's time written above its bar. Starts on today (or
 * the last day with anything on it); tapping a day selects it. The whole chart reads out as text to
 * a screen reader.
 */
class WeekChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var days: List<ListeningStats.Day> = emptyList()
    private var selected = -1

    private val density = resources.displayMetrics.density

    @Suppress("DEPRECATION")
    private val scaled = resources.displayMetrics.scaledDensity

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ExpressiveTheme.accent(context) }
    private val linePaint = Paint().apply {
        color = DesignTokens.divider(context)
        strokeWidth = density
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12 * scaled
        textAlign = Paint.Align.CENTER
    }
    private val textPrimary = DesignTokens.color(context, android.R.attr.textColorPrimary)
    private val textSecondary = DesignTokens.color(context, android.R.attr.textColorSecondary)
    private val regular = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val bold = Typeface.create("sans-serif", Typeface.BOLD)

    private val barWidth = 24 * density
    private val barRadius = 4 * density
    private val labelGap = 8 * density
    private val bar = RectF()
    private val barPath = Path()

    fun submit(days: List<ListeningStats.Day>) {
        if (days == this.days) return
        // Keep the day the user picked while the numbers move under it.
        val keep = this.days.getOrNull(selected)?.epochDay
        this.days = days
        selected = days.indexOfFirst { it.epochDay == keep }.takeIf { it >= 0 }
            ?: days.indexOfLast { it.listenedMs > 0 }.takeIf { it >= 0 }
            ?: days.lastIndex
        contentDescription = days.joinToString(", ") {
            context.getString(R.string.stats_chart_day, dayName(it.epochDay, "EEEE"), time(it.listenedMs))
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = (HEIGHT_DP * density + 2 * textPaint.fontSpacing).toInt()
        setMeasuredDimension(getDefaultSize(suggestedMinimumWidth, widthMeasureSpec), resolveSize(height, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        if (days.isEmpty()) return
        val top = textPaint.fontSpacing + labelGap
        val baseline = height - textPaint.fontSpacing - labelGap
        val column = width.toFloat() / days.size
        val max = days.maxOf { it.listenedMs }.coerceAtLeast(1L)

        canvas.drawLine(0f, baseline, width.toFloat(), baseline, linePaint)
        days.forEachIndexed { i, day ->
            val center = columnCenter(i, column)
            val isSelected = i == selected
            var barTop = baseline
            if (day.listenedMs > 0) {
                // At least tall enough to be seen as a bar.
                val h = ((baseline - top) * day.listenedMs / max).coerceAtLeast(barRadius)
                barTop = baseline - h
                bar.set(center - barWidth / 2, barTop, center + barWidth / 2, baseline)
                barPath.rewind()
                barPath.addRoundRect(
                    bar,
                    floatArrayOf(barRadius, barRadius, barRadius, barRadius, 0f, 0f, 0f, 0f),
                    Path.Direction.CW,
                )
                canvas.drawPath(barPath, barPaint)
            }
            textPaint.color = if (isSelected) textPrimary else textSecondary
            textPaint.typeface = if (isSelected) bold else regular
            canvas.drawText(dayName(day.epochDay, "EEE"), center, height - textPaint.descent(), textPaint)
            if (isSelected) {
                val label = time(day.listenedMs)
                // Kept inside the chart when the first or last day's label is wider than its column.
                val half = textPaint.measureText(label) / 2
                val x = center.coerceIn(half, (width - half).coerceAtLeast(half))
                canvas.drawText(label, x, barTop - labelGap, textPaint)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility") // the content description already says every day's time
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (days.isEmpty()) return false
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val i = (event.x / (width.toFloat() / days.size)).toInt().coerceIn(0, days.lastIndex)
            val index = if (isRtl()) days.lastIndex - i else i
            if (index != selected) {
                selected = index
                invalidate()
            }
        }
        return true
    }

    private fun columnCenter(index: Int, column: Float): Float =
        column * ((if (isRtl()) days.lastIndex - index else index) + 0.5f)

    private fun isRtl() = layoutDirection == LAYOUT_DIRECTION_RTL

    private fun time(ms: Long): String =
        Format.durationLabel(ms).ifEmpty { context.getString(R.string.stats_no_time) }

    /** An epoch day is a calendar day, so it's formatted in UTC, where it starts at midnight. */
    private fun dayName(epochDay: Long, pattern: String): String =
        SimpleDateFormat(pattern, Locale.getDefault())
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(epochDay * EpochDay.DAY_MS))

    private companion object {
        const val HEIGHT_DP = 140
    }
}

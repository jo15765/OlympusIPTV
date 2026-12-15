package com.olympus.iptv.ui.browse

import android.content.Context
import android.graphics.Canvas
import android.util.TypedValue
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.EpgProgram

/**
 * One drawn program row. Blocks are painted directly, so the guide does not
 * build a horizontal scroller and a text view for every program.
 */
class ProgramRowView(context: Context) : View(context) {
    data class Cell(
        val title: String,
        val left: Int,
        val width: Int,
        val kind: EpgKind,
        val channel: Channel,
        val program: EpgProgram?
    ) {
        @Volatile internal var ellipsizedTitle: CharSequence? = null
        @Volatile internal var ellipsizedRoom: Int = -1
    }

    var cells: List<Cell> = emptyList()
    var rowIndex: Int = 0
    var focusedColumn: Int = 0
    var striped: Boolean = false
    var onPlay: (Channel, EpgProgram?) -> Unit = { _, _ -> }
    var onHold: (Channel, EpgProgram?) -> Unit = { _, _ -> }
    var onFocused: (Channel, EpgProgram?) -> Unit = { _, _ -> }
    var onReveal: (Int) -> Unit = {}

    private val density = resources.displayMetrics.density
    private val pad = (12 * density).toInt()
    private val inset = (6 * density).toInt()
    private val labelMin = (56 * density).toInt()
    private val radius = 8f * density
    private val box = RectF()
    private val palette = EpgProgramStyle.Palette(context)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
        color = palette.textPrimary
    }

    val columnCount: Int get() = cells.size

    init {
        setWillNotDraw(true)
        isFocusable = true
        isClickable = true
        setOnClickListener {
            val cell = cells.getOrNull(focusedColumn) ?: return@setOnClickListener
            onPlay(cell.channel, cell.program)
        }
        setOnLongClickListener {
            val cell = cells.getOrNull(focusedColumn) ?: return@setOnLongClickListener false
            onHold(cell.channel, cell.program)
            true
        }
        setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) publishFocus()
            redraw()
        }
    }

    fun focusColumn(column: Int): Boolean {
        if (cells.isEmpty()) return false
        focusedColumn = column.coerceIn(0, cells.lastIndex)
        tag = ProgramGuideAdapter.Slot(rowIndex, focusedColumn)
        reveal()
        redraw()
        val focused = requestFocus()
        if (isFocused) publishFocus()
        return focused
    }

    private fun redraw() {
        val host = parent as? android.view.View ?: return
        if (width > 0 && height > 0) {
            @Suppress("DEPRECATION")
            host.invalidate(left, top, right, bottom)
        } else {
            host.invalidate()
        }
    }

    private fun publishFocus() {
        if (cells.isEmpty()) return
        focusedColumn = focusedColumn.coerceIn(0, cells.lastIndex)
        tag = ProgramGuideAdapter.Slot(rowIndex, focusedColumn)
        val cell = cells[focusedColumn]
        onFocused(cell.channel, cell.program)
    }

    private fun reveal() {
        val cell = cells.getOrNull(focusedColumn) ?: return
        val viewport = width
        if (viewport <= 0) return
        val shownLeft = scrollX
        val shownRight = shownLeft + viewport
        val left = cell.left
        val right = cell.left + cell.width
        val edge = (16 * density).toInt()
        val next = when {
            left >= shownLeft && right <= shownRight -> shownLeft
            left < shownLeft -> (left - edge).coerceAtLeast(0)
            right > shownRight && right - left >= viewport -> (left - edge).coerceAtLeast(0)
            right > shownRight -> (right - viewport + edge).coerceAtLeast(0)
            else -> shownLeft
        }
        if (next != shownLeft) onReveal(next)
    }

    fun paintRow(canvas: Canvas) {
        if (striped) canvas.drawColor(0x0FFFFFFF)
        canvas.save()
        canvas.translate(-scrollX.toFloat(), 0f)
        val focused = isFocused
        val ink = palette.bg
        val primary = palette.textPrimary
        val top = inset.toFloat()
        val bottom = (height - inset).toFloat()
        val baseline = top + (bottom - top) / 2f - (text.ascent() + text.descent()) / 2f
        val viewLeft = scrollX
        val viewRight = scrollX + width
        val strokeNormal = density
        val strokeHot = 2f * density
        for (index in cells.indices) {
            val cell = cells[index]
            if (cell.width <= 0) continue
            if (cell.left + cell.width < viewLeft || cell.left > viewRight) continue
            val hot = focused && index == focusedColumn
            box.set(cell.left.toFloat(), top, (cell.left + cell.width).toFloat(), bottom)
            fill.style = Paint.Style.FILL
            fill.color = palette.fill(cell.kind, hot)
            canvas.drawRoundRect(box, radius, radius, fill)
            fill.style = Paint.Style.STROKE
            fill.strokeWidth = if (hot) strokeHot else strokeNormal
            fill.color = palette.stroke(cell.kind, hot)
            canvas.drawRoundRect(box, radius, radius, fill)
            val room = (cell.width - pad * 2).coerceAtLeast(0)
            if (room <= 0 || bottom <= top) continue
            canvas.save()
            canvas.clipRect(box)
            text.color = if (hot) ink else primary
            val shown = if (cell.ellipsizedRoom == room && cell.ellipsizedTitle != null) {
                cell.ellipsizedTitle!!
            } else {
                TextUtils.ellipsize(cell.title, text, room.toFloat(), TextUtils.TruncateAt.END).also {
                    cell.ellipsizedTitle = it
                    cell.ellipsizedRoom = room
                }
            }
            val pin = maxOf(cell.left, viewLeft) + pad
            val limit = cell.left + cell.width - labelMin - pad
            val x = if (limit > cell.left) pin.coerceAtMost(limit) else cell.left + pad
            canvas.drawText(shown, 0, shown.length, x.toFloat(), baseline, text)
            canvas.restore()
        }
        canvas.restore()
    }
}

package com.olympus.iptv.ui.browse

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import androidx.recyclerview.widget.RecyclerView

/**
 * Paints every visible program row in one pass so timeline scrubbing
 * does not run a separate draw for each row.
 */
class ProgramGuideList @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : RecyclerView(context, attrs, defStyle) {
    override fun dispatchDraw(canvas: Canvas) {
        val count = childCount
        for (index in 0 until count) {
            val child = getChildAt(index) as? ProgramRowView ?: continue
            val save = canvas.save()
            canvas.translate(0f, child.top.toFloat())
            canvas.clipRect(0, 0, width, child.height)
            child.paintRow(canvas)
            canvas.restoreToCount(save)
        }
    }
}

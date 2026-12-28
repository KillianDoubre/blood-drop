package com.blooddrop.android

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.core.view.isInvisible
import kotlin.math.abs

/** Une carte posée sur une poubelle : glisser vers la droite la découvre. */
class SwipeRow(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {
    private val trash: View get() = getChildAt(0)
    private val card: View get() = getChildAt(1)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val gap = 6 * resources.displayMetrics.density
    private var downX = 0f
    private var downY = 0f
    private var from = 0f
    private var dragging = false

    /** Appelé quand la poubelle apparaît : une seule ligne reste ouverte à la fois. */
    var onOpen: (SwipeRow) -> Unit = {}

    fun close(animate: Boolean = true) = settle(0f, animate)
    fun open() = settle(trash.width + gap, true)

    private fun slide(x: Float) {
        card.translationX = x.coerceIn(0f, trash.width + gap)
        trash.isInvisible = card.translationX == 0f
    }

    private fun settle(x: Float, animate: Boolean) {
        card.animate().cancel()
        if (!animate) return slide(x)
        if (x > 0) { trash.isInvisible = false; onOpen(this) }
        card.animate().translationX(x).setDuration(150).withEndAction { trash.isInvisible = x == 0f }
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; from = card.translationX; dragging = false
                // Ligne ouverte : toucher la carte la referme, sans l'activer.
                return from > 0 && e.x > from
            }
            MotionEvent.ACTION_MOVE -> return startDrag(e)
        }
        return false
    }

    private fun startDrag(e: MotionEvent): Boolean {
        val dx = e.x - downX
        if (!dragging && abs(dx) > slop && abs(dx) > abs(e.y - downY) && (dx > 0 || from > 0)) {
            dragging = true
            parent.requestDisallowInterceptTouchEvent(true)
        }
        return dragging
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (startDrag(e)) slide(from + e.x - downX)
            MotionEvent.ACTION_UP -> if (dragging && card.translationX > trash.width / 2) open() else close()
            MotionEvent.ACTION_CANCEL -> if (from > 0) open() else close()
        }
        return true
    }
}

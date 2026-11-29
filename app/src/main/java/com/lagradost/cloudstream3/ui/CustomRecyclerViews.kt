package com.lagradost.cloudstream3.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import androidx.core.content.withStyledAttributes
import androidx.core.view.children
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs

class GrdLayoutManager(val context: Context, spanCount: Int) :
    GridLayoutManager(context, spanCount) {
    override fun onFocusSearchFailed(
        focused: View,
        focusDirection: Int,
        recycler: RecyclerView.Recycler,
        state: RecyclerView.State
    ): View? {
        return try {
            val fromPos = getPosition(focused)
            val nextPos = getNextViewPos(fromPos, focusDirection) ?: return null
            findViewByPosition(nextPos)
        } catch (_: Exception) {
            null
        }
    }

    // Allows moving cleanly between grid cards while returning null on outer borders
    // so Android FocusFinder / nextFocus* can escape rows with <= spanCount (e.g. <= 6 cards on TV).
    override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
        return try {
            val fromPos = getPosition(focused)
            val nextPos = getNextViewPos(fromPos, direction) ?: return null
            val candidate = findViewByPosition(nextPos) ?: return null
            if (candidate.isFocusable && candidate.isShown) {
                candidate
            } else {
                // Skip hidden/unfocusable items (e.g., filtered cards on TV) or release focus cleanly
                findNextFocusableFrom(nextPos, direction)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun findNextFocusableFrom(startPos: Int, direction: Int): View? {
        var pos = startPos
        val step = calcOffsetToNextView(direction)
        if (step == 0) return null
        while (pos in 0 until itemCount) {
            val candidate = findViewByPosition(pos)
            if (candidate != null && candidate.isFocusable && candidate.isShown) {
                return candidate
            }
            if (hitBorder(pos, step)) return null
            pos += step
        }
        return null
    }

    private fun getNextViewPos(fromPos: Int, direction: Int): Int? {
        val count = itemCount
        val spans = spanCount
        if (fromPos == RecyclerView.NO_POSITION || count <= 0 || spans <= 0) {
            return null
        }
        val offset = calcOffsetToNextView(direction)
        if (offset == 0) return null

        if (hitBorder(fromPos, offset)) {
            // If moving DOWN from an upper row onto a shorter partial bottom row, land on the last card
            if (orientation == VERTICAL && offset == spans) {
                val fromRow = fromPos / spans
                val lastRow = (count - 1) / spans
                if (fromRow < lastRow) {
                    return count - 1
                }
            }
            // Release focus to outer parent / FocusFinder (Nav Rail, Search bar, Tabs, Chips)
            return null
        }

        val target = fromPos + offset
        return if (target in 0 until count) target else null
    }

    private fun calcOffsetToNextView(direction: Int): Int {
        val spanCount = this.spanCount
        val orientation = this.orientation

        // fixes arabic by inverting left and right layout focus
        val correctDirection = if (this.isLayoutRTL) {
            when (direction) {
                View.FOCUS_RIGHT -> View.FOCUS_LEFT
                View.FOCUS_LEFT -> View.FOCUS_RIGHT
                else -> direction
            }
        } else direction

        if (orientation == VERTICAL) {
            when (correctDirection) {
                View.FOCUS_DOWN -> {
                    return spanCount
                }

                View.FOCUS_UP -> {
                    return -spanCount
                }

                View.FOCUS_RIGHT -> {
                    return 1
                }

                View.FOCUS_LEFT -> {
                    return -1
                }
            }
        } else if (orientation == HORIZONTAL) {
            when (correctDirection) {
                View.FOCUS_DOWN -> {
                    return 1
                }

                View.FOCUS_UP -> {
                    return -1
                }

                View.FOCUS_RIGHT -> {
                    return spanCount
                }

                View.FOCUS_LEFT -> {
                    return -spanCount
                }
            }
        }
        return 0
    }

    private fun hitBorder(from: Int, offset: Int): Boolean {
        val spanCount = spanCount

        return if (abs(offset) == 1) {
            val spanIndex = from % spanCount
            val newSpanIndex = spanIndex + offset
            newSpanIndex < 0 || newSpanIndex >= spanCount
        } else {
            val newPos = from + offset
            newPos < 0 || newPos >= itemCount
        }
    }
}

// https://riptutorial.com/android/example/4810/gridlayoutmanager-with-dynamic-span-count
class AutofitRecyclerView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    RecyclerView(context, attrs) {

    private val manager = GrdLayoutManager(context, 2) // THIS CONTROLS SPANS

    private var columnWidth = -1

    var spanCount = 0
        set(value) {
            field = value
            if (value > 0) {
                manager.spanCount = value
            }
        }

    val itemWidth: Int
        get() = measuredWidth / manager.spanCount

    init {
        if (attrs != null) {
            context.withStyledAttributes(attrs, intArrayOf(android.R.attr.columnWidth)) {
                columnWidth = getDimensionPixelSize(0, -1)
            }
        }

        layoutManager = manager
    }
}

/**
 * Recyclerview wherein the max item width or height is set by the biggest view to prevent inconsistent view sizes.
 */
class MaxRecyclerView(ctx: Context, attrs: AttributeSet) : RecyclerView(ctx, attrs) {
    private var biggestObserved: Int = 0
    private val orientation = LayoutManager.getProperties(context, attrs, 0, 0).orientation
    private val isHorizontal = orientation == HORIZONTAL
    private fun View.updateMaxSize() {
        if (isHorizontal) {
            this.minimumHeight = biggestObserved
        } else {
            this.minimumWidth = biggestObserved
        }
    }

    override fun onChildAttachedToWindow(child: View) {
        child.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
        val observed = if (isHorizontal) child.measuredHeight else child.measuredWidth
        if (observed > biggestObserved) {
            biggestObserved = observed
            children.forEach { it.updateMaxSize() }
        } else {
            child.updateMaxSize()
        }
        super.onChildAttachedToWindow(child)
    }
}
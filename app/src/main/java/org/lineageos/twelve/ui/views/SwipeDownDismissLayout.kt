/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.ui.views

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * A layout that follows the finger when dragged down and calls [onDismiss] when released far
 * or fast enough, like closing the player in the big music apps. Horizontal drags (the seek
 * bar) and taps are left to the children.
 */
class SwipeDownDismissLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {
    /**
     * Called once the drag goes past the threshold. The layout is already off screen by then.
     */
    var onDismiss: (() -> Unit)? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFlingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity

    private var downX = 0f
    private var downY = 0f
    private var isDragging = false
    private var velocityTracker: VelocityTracker? = null

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                isDragging = false
                trackVelocity(ev, reset = true)
            }

            MotionEvent.ACTION_MOVE -> {
                trackVelocity(ev)

                val dx = ev.rawX - downX
                val dy = ev.rawY - downY

                // Only take over clear downward drags
                if (dy > touchSlop && dy > abs(dx) * 1.5f) {
                    isDragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> recycleVelocityTracker()
        }

        return isDragging
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        trackVelocity(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true

            MotionEvent.ACTION_MOVE -> {
                val dy = (event.rawY - downY).coerceAtLeast(0f)
                if (!isDragging && dy > touchSlop) {
                    isDragging = true
                }
                if (isDragging) {
                    translationY = dy
                    alpha = 1f - (dy / height.coerceAtLeast(1)) * 0.5f
                }
            }

            MotionEvent.ACTION_UP -> {
                val dy = event.rawY - downY
                val velocityY = velocityTracker?.let {
                    it.computeCurrentVelocity(1000)
                    it.yVelocity
                } ?: 0f

                val shouldDismiss = isDragging && (
                        dy > height * DISMISS_FRACTION ||
                                (dy > touchSlop && velocityY > minFlingVelocity * FLING_FACTOR)
                        )

                if (shouldDismiss) {
                    animate()
                        .translationY(height.toFloat())
                        .alpha(0.5f)
                        .setDuration(ANIMATION_DURATION_MS)
                        .withEndAction { onDismiss?.invoke() }
                        .start()
                } else {
                    settle()
                }

                isDragging = false
                recycleVelocityTracker()
            }

            MotionEvent.ACTION_CANCEL -> {
                settle()
                isDragging = false
                recycleVelocityTracker()
            }
        }

        return true
    }

    private fun settle() {
        animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(ANIMATION_DURATION_MS)
            .start()
    }

    private fun trackVelocity(event: MotionEvent, reset: Boolean = false) {
        if (reset) {
            recycleVelocityTracker()
        }

        val tracker = velocityTracker ?: VelocityTracker.obtain().also { velocityTracker = it }

        // Raw coordinates: the view itself moves while dragging
        val copy = MotionEvent.obtain(event)
        copy.setLocation(event.rawX, event.rawY)
        tracker.addMovement(copy)
        copy.recycle()
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    companion object {
        private const val DISMISS_FRACTION = 0.25f
        private const val FLING_FACTOR = 8
        private const val ANIMATION_DURATION_MS = 200L
    }
}

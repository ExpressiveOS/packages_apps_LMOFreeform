package com.libremobileos.freeform.server.ui

import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.util.Slog
import android.view.Display
import android.view.GestureDetector.SimpleOnGestureListener
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import com.libremobileos.freeform.server.LMOFreeformServiceHolder
import com.libremobileos.freeform.server.SystemServiceHolder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt

private const val TOUCH_TAG = "LMOFreeform/TouchListener"

// Zero-dependency damped spring curve matching M3 Expressive fast spatial feel (freeform-server
// links only against services.core, without androidx.dynamicanimation).
private val HANDLE_SPRING_INTERPOLATOR = TimeInterpolator { t ->
    if (t <= 0f) return@TimeInterpolator 0f
    if (t >= 1f) return@TimeInterpolator 1f
    val raw = 1.0 - exp(-7.5 * t) * cos(8.8 * t)
    val endVal = 1.0 - exp(-7.5) * cos(8.8)
    (raw / endVal).toFloat()
}

private fun morphIndicator(
    target: View?,
    active: Boolean,
    activeScaleX: Float = 1.35f,
    activeScaleY: Float = 1.25f,
    restingAlpha: Float = 0.88f,
) {
    val view = target ?: return
    view.animate().cancel()
    val targetScaleX = if (active) activeScaleX else 1f
    val targetScaleY = if (active) activeScaleY else 1f
    val targetAlpha = if (active) 1f else restingAlpha
    if (!ValueAnimator.areAnimatorsEnabled()) {
        view.scaleX = targetScaleX
        view.scaleY = targetScaleY
        view.alpha = targetAlpha
    } else {
        view.animate()
            .scaleX(targetScaleX)
            .scaleY(targetScaleY)
            .alpha(targetAlpha)
            .setDuration(if (active) 180L else 240L)
            .setInterpolator(HANDLE_SPRING_INTERPOLATOR)
            .start()
    }
}

class MoveTouchListener(
    private val window: FreeformWindow
) : View.OnTouchListener {
    private var startX = 0.0f
    private var startY = 0.0f
    private var initialRawX = 0.0f
    private var initialRawY = 0.0f
    private var hasDragged = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        if (window.isDestroyed.get()) return true
        val layout = window.freeformLayout ?: return true
        if (!layout.isAttachedToWindow) return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
                initialRawX = event.rawX
                initialRawY = event.rawY
                hasDragged = false
                v.performHapticFeedback(HapticFeedbackConstants.GESTURE_START)
                morphIndicator(window.topDragHandleView, active = true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!hasDragged &&
                    (abs(event.rawX - initialRawX) > 6f || abs(event.rawY - initialRawY) > 6f)
                ) {
                    hasDragged = true
                }
                val dx = event.rawX - startX
                val dy = event.rawY - startY
                window.safeUpdateViewLayout {
                    x = (x + dx).roundToInt()
                    y = (y + dy).roundToInt()
                }
                startX = event.rawX
                startY = event.rawY
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                morphIndicator(window.topDragHandleView, active = false)
                if (hasDragged && event.actionMasked == MotionEvent.ACTION_UP) {
                    v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                }
                window.makeSureFreeformInScreen()
            }
        }
        return true
    }
}

class LeftViewClickListener(private val window: FreeformWindow) : View.OnClickListener {
    override fun onClick(v: View) {
        if (window.isDestroyed.get()) return
        v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        window.close()
    }
}

/**
 * Maximize freeform window to full screen display
 */
class MaximizeClickListener(private val window: FreeformWindow) : View.OnClickListener {
    companion object {
        private const val TAG = TOUCH_TAG
    }

    override fun onClick(v: View) {
        if (window.isDestroyed.get()) return
        v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        val listener = window.freeformTaskStackListener ?: return
        if (listener.taskId == -1) {
            Slog.e(TAG, "taskId is -1, can`t move")
            return
        }
        runCatching {
            SystemServiceHolder.activityTaskManager.moveRootTaskToDisplay(
                listener.taskId,
                Display.DEFAULT_DISPLAY
            )
        }.onFailure { Slog.e(TAG, "moveRootTaskToDisplay failed", it) }
    }
}

/**
 * Pin / minimize freeform window into floating hang-up mini-card
 */
class PinClickListener(private val window: FreeformWindow) : View.OnClickListener {
    override fun onClick(v: View) {
        if (window.isDestroyed.get()) return
        v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        window.handler.post {
            if (!window.isDestroyed.get()) {
                window.handleHangUp()
            }
        }
    }
}

class RightViewClickListener(private val displayId: Int) : View.OnClickListener {
    override fun onClick(v: View) {
        if (displayId == Display.INVALID_DISPLAY) return
        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        LMOFreeformServiceHolder.back(displayId)
    }
}

class ScaleTouchListener(
    private val window: FreeformWindow,
    private val isRight: Boolean = true
) : View.OnTouchListener {
    private var startX = 0.0f
    private var startY = 0.0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        if (window.isDestroyed.get()) return true
        val rootView = window.freeformRootView ?: return true
        val veilView = window.veilView ?: return true
        val freeformView = window.freeformView ?: return true
        val gripIndicator = if (isRight) {
            window.rightScaleIndicatorView
        } else {
            window.leftScaleIndicatorView
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
                v.performHapticFeedback(HapticFeedbackConstants.GESTURE_START)
                morphIndicator(gripIndicator, active = true, activeScaleX = 1.45f, activeScaleY = 1.3f, restingAlpha = 1f)
                rootView.visibility = View.INVISIBLE
                veilView.visibility = View.VISIBLE
            }
            MotionEvent.ACTION_MOVE -> {
                val density = window.context.resources.displayMetrics.density
                val minSizePx = (200f * density).roundToInt()
                val maxWidthPx = max(minSizePx, window.defaultDisplayWidth)
                val maxHeightPx = max(minSizePx, (window.defaultDisplayHeight * 0.9f).roundToInt())
                rootView.layoutParams = rootView.layoutParams.apply {
                    val xDelta = if (isRight) (event.rawX - startX) else (startX - event.rawX)
                    val yDelta = event.rawY - startY
                    width = (rootView.width + xDelta).roundToInt().coerceIn(minSizePx, maxWidthPx)
                    height = (rootView.height + yDelta).roundToInt().coerceIn(minSizePx, maxHeightPx)
                }
                startX = event.rawX
                startY = event.rawY
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                morphIndicator(gripIndicator, active = false, restingAlpha = 1f)
                v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                var unveilDelay = 0L
                try {
                    freeformView.surfaceTexture?.let { surfaceTexture ->
                        window.freeformConfig.width = rootView.layoutParams.width
                        window.freeformConfig.height = rootView.layoutParams.height
                        window.handler.post { window.makeSureFreeformInScreen() }
                        window.measureScale()
                        LMOFreeformServiceHolder.resizeFreeform(
                            window,
                            window.freeformConfig.freeformWidth,
                            window.freeformConfig.freeformHeight,
                            window.freeformConfig.densityDpi
                        )
                        surfaceTexture.setDefaultBufferSize(
                            window.freeformConfig.freeformWidth,
                            window.freeformConfig.freeformHeight
                        )
                        unveilDelay = if (ValueAnimator.areAnimatorsEnabled()) 220L else 0L
                    }
                } catch (e: Exception) {
                    Slog.e(TOUCH_TAG, "Failed to resize freeform window", e)
                } finally {
                    val unveilRunnable = Runnable {
                        if (!window.isDestroyed.get()) {
                            rootView.visibility = View.VISIBLE
                            veilView.visibility = View.GONE
                        }
                    }
                    if (unveilDelay > 0L) {
                        window.handler.postDelayed(unveilRunnable, unveilDelay)
                    } else {
                        unveilRunnable.run()
                    }
                }
            }
        }
        return true
    }
}

class HangUpGestureListener(private val window: FreeformWindow) : SimpleOnGestureListener() {
    private var startX = 0
    private var startY = 0

    override fun onDown(e: MotionEvent): Boolean {
        startX = window.windowParams.x
        startY = window.windowParams.y
        return super.onDown(e)
    }

    override fun onSingleTapUp(e: MotionEvent): Boolean {
        if (window.isDestroyed.get()) return true
        window.handler.post {
            if (!window.isDestroyed.get()) {
                window.handleHangUp()
            }
        }
        return true
    }

    override fun onScroll(
        e1: MotionEvent?,
        e2: MotionEvent,
        distanceX: Float,
        distanceY: Float
    ): Boolean {
        if (window.isDestroyed.get()) return true
        if (!isValidMotionEvent(e1) || !isValidMotionEvent(e2)) {
            return true
        }

        val e1RawX = e1?.rawX ?: 0f
        val e1RawY = e1?.rawY ?: 0f

        if (!isValidCoordinate(e1RawX) || !isValidCoordinate(e1RawY) ||
            !isValidCoordinate(e2.rawX) || !isValidCoordinate(e2.rawY)
        ) {
            return true
        }

        val newX = (startX + e2.rawX - e1RawX).roundToInt()
        val newY = (startY + e2.rawY - e1RawY).roundToInt()

        window.handler.post {
            window.safeUpdateViewLayout {
                x = newX
                y = newY
            }
        }
        return true
    }

    fun isValidMotionEvent(event: MotionEvent?): Boolean {
        return event != null &&
            !event.rawX.isNaN() &&
            !event.rawY.isNaN() &&
            event.rawX.isFinite() &&
            event.rawY.isFinite()
    }

    fun isValidCoordinate(coordinate: Float): Boolean {
        return !coordinate.isNaN() && coordinate.isFinite()
    }
}

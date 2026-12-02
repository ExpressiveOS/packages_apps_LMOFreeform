package com.libremobileos.freeform.server.ui

import android.animation.Animator
import android.animation.AnimatorSet
import android.animation.ValueAnimator
import android.view.animation.PathInterpolator

object FreeformAnimation {
    private val EXPRESSIVE_SPATIAL_INTERPOLATOR = PathInterpolator(0.2f, 0f, 0f, 1f)

    fun moveInScreenAnimator(
        start: Int,
        end: Int,
        dur: Long,
        moveX: Boolean,
        window: FreeformWindow
    ) {
        if (window.isDestroyed.get()) return
        val layout = window.freeformLayout ?: return
        if (!layout.isAttachedToWindow) return

        if (!ValueAnimator.areAnimatorsEnabled()) {
            window.safeUpdateViewLayout {
                if (moveX) x = end else y = end
            }
            return
        }

        val animatorSet = AnimatorSet()
        val valueAnimator = ValueAnimator.ofInt(start, end).apply {
            interpolator = EXPRESSIVE_SPATIAL_INTERPOLATOR
            addUpdateListener {
                if (window.isDestroyed.get() || !layout.isAttachedToWindow) {
                    animatorSet.cancel()
                    return@addUpdateListener
                }
                val animated = it.animatedValue as Int
                if (!window.safeUpdateViewLayout {
                        if (moveX) x = animated else y = animated
                    }) {
                    animatorSet.cancel()
                }
            }
        }
        animatorSet.apply {
            play(valueAnimator)
            duration = dur
            window.trackAnimator(this)
            start()
        }
    }

    fun toFullScreen(window: FreeformWindow, dur: Long, listener: Animator.AnimatorListener) {
        if (window.isDestroyed.get()) return
        val layout = window.freeformLayout ?: return
        val rootView = window.freeformRootView ?: return
        if (!layout.isAttachedToWindow) return

        if (!ValueAnimator.areAnimatorsEnabled()) {
            window.safeUpdateViewLayout {
                x = 0
                y = 0
            }
            rootView.layoutParams = rootView.layoutParams.apply {
                width = window.defaultDisplayWidth
                height = window.defaultDisplayHeight
            }
            val immediate = ValueAnimator.ofInt(0, 1).apply { duration = 0L }
            listener.onAnimationStart(immediate)
            listener.onAnimationEnd(immediate)
            return
        }

        val animatorSet = AnimatorSet()
        val xAnim = ValueAnimator.ofInt(window.windowParams.x, 0).apply {
            interpolator = EXPRESSIVE_SPATIAL_INTERPOLATOR
            addUpdateListener {
                if (window.isDestroyed.get() || !layout.isAttachedToWindow) {
                    animatorSet.cancel()
                    return@addUpdateListener
                }
                val animated = it.animatedValue as Int
                if (!window.safeUpdateViewLayout { x = animated }) {
                    animatorSet.cancel()
                }
            }
        }
        val yAnim = ValueAnimator.ofInt(window.windowParams.y, 0).apply {
            interpolator = EXPRESSIVE_SPATIAL_INTERPOLATOR
            addUpdateListener {
                if (window.isDestroyed.get() || !layout.isAttachedToWindow) {
                    animatorSet.cancel()
                    return@addUpdateListener
                }
                val animated = it.animatedValue as Int
                if (!window.safeUpdateViewLayout { y = animated }) {
                    animatorSet.cancel()
                }
            }
        }
        val widthAnim = ValueAnimator.ofInt(window.freeformConfig.width, window.defaultDisplayWidth).apply {
            interpolator = EXPRESSIVE_SPATIAL_INTERPOLATOR
            addUpdateListener {
                if (window.isDestroyed.get() || !layout.isAttachedToWindow) {
                    animatorSet.cancel()
                    return@addUpdateListener
                }
                rootView.layoutParams = rootView.layoutParams.apply {
                    width = it.animatedValue as Int
                }
            }
        }
        val heightAnim = ValueAnimator.ofInt(window.freeformConfig.height, window.defaultDisplayHeight).apply {
            interpolator = EXPRESSIVE_SPATIAL_INTERPOLATOR
            addUpdateListener {
                if (window.isDestroyed.get() || !layout.isAttachedToWindow) {
                    animatorSet.cancel()
                    return@addUpdateListener
                }
                rootView.layoutParams = rootView.layoutParams.apply {
                    height = it.animatedValue as Int
                }
            }
        }

        animatorSet.apply {
            playTogether(xAnim, yAnim, widthAnim, heightAnim)
            duration = dur
            addListener(listener)
            window.trackAnimator(this)
            start()
        }
    }
}

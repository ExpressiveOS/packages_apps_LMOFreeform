package com.libremobileos.sidebar.service

import android.content.Context
import android.view.GestureDetector
import android.view.GestureDetector.SimpleOnGestureListener
import android.view.MotionEvent
import kotlin.math.abs

class MGestureManager(context: Context, private val mListener: MGestureListener) {
    private val mGestureDetector: GestureDetector
    private val minVelocity = 50

    companion object {
        private const val TAG = "MGestureManager"
    }

    interface MGestureListener {
        fun singleFingerSlipAction(
            gestureEvent: GestureEvent?,
            startEvent: MotionEvent?,
            endEvent: MotionEvent?,
            velocity: Float
        ): Boolean

        fun onTouchEvent(event: MotionEvent)
        fun onSingleTapUp(e: MotionEvent): Boolean
    }

    enum class GestureEvent {
        SINGLE_GINGER_LEFT_SLIP, SINGLE_GINGER_RIGHT_SLIP, SINGLE_GINGER_UP_SLIP, SINGLE_GINGER_DOWN_SLIP
    }

    fun onTouchEvent(event: MotionEvent): Boolean {
        mListener.onTouchEvent(event)
        return mGestureDetector.onTouchEvent(event)
    }

    private inner class SimpleGesture : SimpleOnGestureListener() {

        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float
        ): Boolean {
            val start = e1 ?: return false
            val dx = start.x - e2.x
            val dy = start.y - e2.y
            return if (dx > 0 && abs(dx.toInt()) > abs(dy.toInt()) && abs(velocityX) > minVelocity) {
                mListener.singleFingerSlipAction(
                    GestureEvent.SINGLE_GINGER_LEFT_SLIP,
                    start,
                    e2,
                    abs(velocityX)
                )
            } else if (dx < 0 && abs(dx.toInt()) > abs(dy.toInt()) && abs(velocityX) > minVelocity) {
                mListener.singleFingerSlipAction(
                    GestureEvent.SINGLE_GINGER_RIGHT_SLIP,
                    start,
                    e2,
                    abs(velocityX)
                )
            } else if (dy > 0 && abs(dy.toInt()) > abs(dx.toInt()) && abs(velocityY) > minVelocity) {
                mListener.singleFingerSlipAction(
                    GestureEvent.SINGLE_GINGER_UP_SLIP,
                    start,
                    e2,
                    abs(velocityY)
                )
            } else if (dy < 0 && abs(dy.toInt()) > abs(dx.toInt()) && abs(velocityY) > minVelocity) {
                mListener.singleFingerSlipAction(
                    GestureEvent.SINGLE_GINGER_DOWN_SLIP,
                    start,
                    e2,
                    abs(velocityY)
                )
            } else {
                true
            }
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            return mListener.onSingleTapUp(e)
        }
    }

    init {
        mGestureDetector =
            GestureDetector(context, SimpleGesture(), null, true)
    }
}

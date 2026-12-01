// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
package app.wewe.player

import android.annotation.SuppressLint
import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs

/**
 * Full-screen touch handling for the player:
 *  - single tap: toggle controls
 *  - double tap: left third -10s, right third +10s, middle play/pause
 *  - horizontal drag: seek (full width ≈ 90 s)
 *  - vertical drag on the left half: brightness, right half: volume
 *  - pinch: zoom to fill / back to fit
 */
class PlayerGestures(context: Context, private val cb: Callbacks) : View.OnTouchListener {

    interface Callbacks {
        fun isLocked(): Boolean
        fun onTap()
        fun onDoubleTap(zone: Int)
        fun onSeekPreview(deltaMs: Long)
        fun onSeekCommit(deltaMs: Long)
        fun onBrightnessDelta(delta: Float)
        fun onVolumeDelta(delta: Float)
        fun onGestureEnd()
        fun onPinch(zoomIn: Boolean)
    }

    private enum class Mode { NONE, SEEK, BRIGHTNESS, VOLUME }

    private var mode = Mode.NONE
    private var seekDelta = 0L
    private var scaling = false
    private var scaleAccum = 1f
    private var width = 1
    private var height = 1

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            cb.onTap()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (cb.isLocked()) return false
            val zone = when {
                e.x < width / 3f -> -1
                e.x > width * 2 / 3f -> 1
                else -> 0
            }
            cb.onDoubleTap(zone)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (cb.isLocked() || scaling || e1 == null) return false
            val totalX = e2.x - e1.x
            val totalY = e2.y - e1.y
            if (mode == Mode.NONE) {
                if (abs(totalX) < SLOP && abs(totalY) < SLOP) return false
                mode = when {
                    abs(totalX) > abs(totalY) -> Mode.SEEK
                    e1.x < width / 2f -> Mode.BRIGHTNESS
                    else -> Mode.VOLUME
                }
            }
            when (mode) {
                Mode.SEEK -> {
                    seekDelta = (totalX / width * SEEK_RANGE_MS).toLong()
                    cb.onSeekPreview(seekDelta)
                }
                // dy > 0 when the finger moves up.
                Mode.BRIGHTNESS -> cb.onBrightnessDelta(dy / height)
                Mode.VOLUME -> cb.onVolumeDelta(dy / height)
                Mode.NONE -> {}
            }
            return true
        }
    })

    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            if (cb.isLocked()) return false
            scaling = true
            scaleAccum = 1f
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            scaleAccum *= d.scaleFactor
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            if (scaleAccum > 1.15f) cb.onPinch(true) else if (scaleAccum < 0.87f) cb.onPinch(false)
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        width = v.width.coerceAtLeast(1)
        height = v.height.coerceAtLeast(1)
        scale.onTouchEvent(event)
        if (event.pointerCount == 1 && !scaling) gestures.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (mode == Mode.SEEK && event.actionMasked == MotionEvent.ACTION_UP) cb.onSeekCommit(seekDelta)
                if (mode != Mode.NONE) cb.onGestureEnd()
                mode = Mode.NONE
                seekDelta = 0
                scaling = false
            }
        }
        return true
    }

    private companion object {
        const val SLOP = 24f
        const val SEEK_RANGE_MS = 90_000f
    }
}

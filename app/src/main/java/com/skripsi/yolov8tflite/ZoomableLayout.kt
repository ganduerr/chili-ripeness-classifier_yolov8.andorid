package com.skripsi.yolov8tflite

import android.content.Context
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.core.view.isEmpty
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Kontainer yang mendukung pinch-to-zoom, pan (geser saat diperbesar), dan double-tap zoom
 * untuk foto beserta OverlayView di atasnya secara bersamaan.
 */
class ZoomableLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    var isZoomEnabled: Boolean = true

    private var currentScale = MIN_SCALE
    private var transX = 0f
    private var transY = 0f
    private var contentAspectRatio = 0f

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downX = 0f
    private var downY = 0f
    private var hasMoved = false
    private var isScaling = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isScaling = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val child = getChildAt(0) ?: return true
                val prevScale = currentScale
                val nextScale = (currentScale * detector.scaleFactor).coerceIn(MIN_SCALE, MAX_SCALE)
                val factor = nextScale / prevScale
                currentScale = nextScale

                transX = detector.focusX - child.left - (detector.focusX - child.left - transX) * factor
                transY = detector.focusY - child.top - (detector.focusY - child.top - transY) * factor
                clampAndApplyTransform()
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isScaling = false
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val child = getChildAt(0) ?: return true
                if (currentScale > MIN_SCALE + 0.05f) {
                    resetZoom()
                } else {
                    val factor = DOUBLE_TAP_SCALE / currentScale
                    currentScale = DOUBLE_TAP_SCALE
                    transX = e.x - child.left - (e.x - child.left - transX) * factor
                    transY = e.y - child.top - (e.y - child.top - transY) * factor
                    clampAndApplyTransform()
                }
                return true
            }
        }
    )

    /** Mengatur rasio lebar:tinggi konten agar area zoom pas dengan ukuran foto di dalam kontainer. */
    fun setContentAspectRatio(contentWidth: Int, contentHeight: Int) {
        contentAspectRatio = if (contentWidth > 0 && contentHeight > 0) {
            contentWidth.toFloat() / contentHeight.toFloat()
        } else {
            0f
        }
        requestLayout()
    }

    /** Mengembalikan skala dan posisi ke kondisi awal (1x). */
    fun resetZoom() {
        currentScale = MIN_SCALE
        transX = 0f
        transY = 0f
        clampAndApplyTransform()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (contentAspectRatio <= 0f || isEmpty()) return

        val availW = measuredWidth - paddingLeft - paddingRight
        val availH = measuredHeight - paddingTop - paddingBottom
        if (availW <= 0 || availH <= 0) return

        val childW: Int
        val childH: Int
        if (availW.toFloat() / availH > contentAspectRatio) {
            childH = availH
            childW = (availH * contentAspectRatio).roundToInt()
        } else {
            childW = availW
            childH = (availW / contentAspectRatio).roundToInt()
        }

        val childWSpec = MeasureSpec.makeMeasureSpec(childW, MeasureSpec.EXACTLY)
        val childHSpec = MeasureSpec.makeMeasureSpec(childH, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) {
            getChildAt(i).measure(childWSpec, childHSpec)
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        clampAndApplyTransform()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isZoomEnabled || isEmpty()) return false

        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        val disallowParentIntercept = currentScale > MIN_SCALE || event.pointerCount > 1
        parent?.requestDisallowInterceptTouchEvent(disallowParentIntercept)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastTouchX = event.x
                lastTouchY = event.y
                hasMoved = false
                activePointerId = event.getPointerId(0)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                hasMoved = true
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_MOVE -> {
                if (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop) {
                    hasMoved = true
                }
                if (!scaleDetector.isInProgress && !isScaling && currentScale > MIN_SCALE) {
                    val pointerIndex = event.findPointerIndex(activePointerId)
                    if (pointerIndex != -1) {
                        val x = event.getX(pointerIndex)
                        val y = event.getY(pointerIndex)
                        transX += x - lastTouchX
                        transY += y - lastTouchY
                        lastTouchX = x
                        lastTouchY = y
                        clampAndApplyTransform()
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val pointerIndex = event.actionIndex
                val pointerId = event.getPointerId(pointerIndex)
                if (pointerId == activePointerId) {
                    val newIndex = if (pointerIndex == 0) 1 else 0
                    if (newIndex < event.pointerCount) {
                        lastTouchX = event.getX(newIndex)
                        lastTouchY = event.getY(newIndex)
                        activePointerId = event.getPointerId(newIndex)
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                if (!hasMoved && !isScaling) performClick()
                activePointerId = MotionEvent.INVALID_POINTER_ID
                isScaling = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }

            MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                isScaling = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }

        return true
    }

    private fun clampAndApplyTransform() {
        val child = getChildAt(0) ?: return
        if (child.width == 0 || child.height == 0 || width == 0 || height == 0) return

        val contentW = child.width * currentScale
        val contentH = child.height * currentScale

        transX = if (contentW <= width) {
            (width - contentW) / 2f - child.left
        } else {
            transX.coerceIn(width - child.left - contentW, -child.left.toFloat())
        }

        transY = if (contentH <= height) {
            (height - contentH) / 2f - child.top
        } else {
            transY.coerceIn(height - child.top - contentH, -child.top.toFloat())
        }

        child.pivotX = 0f
        child.pivotY = 0f
        child.scaleX = currentScale
        child.scaleY = currentScale
        child.translationX = transX
        child.translationY = transY
    }

    companion object {
        private const val MIN_SCALE = 1f
        private const val MAX_SCALE = 5f
        private const val DOUBLE_TAP_SCALE = 2.5f
    }
}

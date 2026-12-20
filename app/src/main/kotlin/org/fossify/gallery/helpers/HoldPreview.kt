package org.fossify.gallery.helpers

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.drawable.PictureDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import com.bumptech.glide.Glide
import com.bumptech.glide.Priority
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.request.RequestOptions
import org.fossify.gallery.svg.SvgSoftwareLayerSetter
import kotlin.math.abs

class HoldPreview(private val activity: Activity) {
    private enum class Phase { IDLE, DOWN, ARMED, PREVIEW }

    private val handler = Handler(Looper.getMainLooper())
    private val slop = ViewConfiguration.get(activity).scaledTouchSlop
    private var phase = Phase.IDLE
    private var activeView: View? = null
    private var pendingLoad: ((ImageView) -> Unit)? = null
    private var downX = 0f
    private var downY = 0f
    private var overlay: FrameLayout? = null
    private var image: ImageView? = null

    private val previewRunnable = Runnable {
        if (phase != Phase.ARMED) return@Runnable
        phase = Phase.PREVIEW
        pendingLoad?.let { show(it) }
    }

    private val armRunnable = Runnable {
        if (phase != Phase.DOWN) return@Runnable
        phase = Phase.ARMED
        activeView?.let {
            it.parent?.requestDisallowInterceptTouchEvent(true)
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
        val rest = PREVIEW_HOLD_MS - ViewConfiguration.getLongPressTimeout()
        handler.postDelayed(previewRunnable, if (rest > 0) rest else 0L)
    }

    /**
     * Only active while [enabled] is true (a selection is running), otherwise the normal touch flow runs.
     * Tap: toggles the item. Hold then release: normal long press (range select). Hold then swipe: normal long press
     * and drag select. Hold in place until [PREVIEW_HOLD_MS]: preview, closes on release without touching the selection.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attach(view: View, enabled: () -> Boolean, load: (ImageView) -> Unit) {
        view.setOnTouchListener { v, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                reset()
                if (!enabled()) return@setOnTouchListener false
                phase = Phase.DOWN
                activeView = v
                pendingLoad = load
                downX = event.x
                downY = event.y
                handler.postDelayed(armRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                return@setOnTouchListener true
            }

            if (phase == Phase.IDLE) return@setOnTouchListener false

            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) {
                        when (phase) {
                            Phase.DOWN -> reset()
                            Phase.ARMED -> {
                                val target = activeView
                                reset()
                                target?.performLongClick()
                            }

                            else -> Unit
                        }
                    }
                }

                MotionEvent.ACTION_UP -> {
                    val before = phase
                    val target = activeView
                    reset()
                    when (before) {
                        Phase.DOWN -> target?.performClick()
                        Phase.ARMED -> target?.performLongClick()
                        else -> Unit
                    }
                }

                MotionEvent.ACTION_CANCEL -> reset()
            }
            true
        }
    }

    private fun reset() {
        handler.removeCallbacks(armRunnable)
        handler.removeCallbacks(previewRunnable)
        phase = Phase.IDLE
        activeView = null
        pendingLoad = null
        hideOverlay()
    }

    fun hide() = reset()

    private fun show(load: (ImageView) -> Unit) {
        if (overlay != null || activity.isFinishing || activity.isDestroyed) return
        val decor = activity.window.decorView as? ViewGroup ?: return
        val metrics = activity.resources.displayMetrics
        val width = (metrics.widthPixels * 0.9f).toInt()
        val height = (metrics.heightPixels * 0.85f).toInt()

        val imageView = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val frame = FrameLayout(activity).apply {
            setBackgroundColor(0xB3000000.toInt())
            isClickable = false
            isFocusable = false
            addView(imageView, FrameLayout.LayoutParams(width, height, Gravity.CENTER))
        }
        decor.addView(frame, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay = frame
        image = imageView
        load(imageView)
    }

    private fun hideOverlay() {
        val frame = overlay ?: return
        overlay = null
        image?.let { runCatching { Glide.with(activity).clear(it) } }
        image = null
        (frame.parent as? ViewGroup)?.removeView(frame)
    }

    fun load(target: ImageView, path: String, isSvg: Boolean) {
        val metrics = activity.resources.displayMetrics
        val width = (metrics.widthPixels * 0.9f).toInt()
        val height = (metrics.heightPixels * 0.85f).toInt()
        if (isSvg) {
            Glide.with(activity)
                .`as`(PictureDrawable::class.java)
                .listener(SvgSoftwareLayerSetter())
                .load(path)
                .into(target)
        } else {
            Glide.with(activity)
                .load(path)
                .apply(
                    RequestOptions()
                        .override(width, height)
                        .fitCenter()
                        .dontAnimate()
                        .priority(Priority.IMMEDIATE)
                        .format(DecodeFormat.PREFER_ARGB_8888)
                )
                .into(target)
        }
    }

    companion object {
        const val PREVIEW_HOLD_MS = 1500L
    }
}

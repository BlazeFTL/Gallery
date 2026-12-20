package org.fossify.gallery.helpers

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.drawable.PictureDrawable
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
    private var overlay: FrameLayout? = null
    private var image: ImageView? = null

    @SuppressLint("ClickableViewAccessibility")
    fun attach(view: View, enabled: () -> Boolean, load: (ImageView) -> Unit) {
        val slop = ViewConfiguration.get(view.context).scaledTouchSlop
        var consuming = false
        var moved = false
        var downX = 0f
        var downY = 0f
        val showRunnable = Runnable {
            view.parent?.requestDisallowInterceptTouchEvent(true)
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            show(load)
        }

        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    consuming = enabled()
                    moved = false
                    if (consuming) {
                        downX = event.x
                        downY = event.y
                        v.postDelayed(showRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                    }
                    consuming
                }

                MotionEvent.ACTION_MOVE -> {
                    if (consuming && overlay == null && !moved && (abs(event.x - downX) > slop || abs(event.y - downY) > slop)) {
                        moved = true
                        v.removeCallbacks(showRunnable)
                    }
                    consuming
                }

                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(showRunnable)
                    val wasShowing = overlay != null
                    hide()
                    if (consuming && !wasShowing && !moved) {
                        v.performClick()
                    }
                    val result = consuming
                    consuming = false
                    result
                }

                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(showRunnable)
                    hide()
                    val result = consuming
                    consuming = false
                    result
                }

                else -> consuming
            }
        }
    }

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

    fun hide() {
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
}

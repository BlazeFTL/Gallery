package org.fossify.gallery.helpers

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.drawable.PictureDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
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
    private val handler = Handler(Looper.getMainLooper())
    private var overlay: FrameLayout? = null
    private var image: ImageView? = null
    private var pendingLoad: ((ImageView) -> Unit)? = null
    private val showRunnable = Runnable { pendingLoad?.let { show(it) } }

    @SuppressLint("ClickableViewAccessibility")
    fun attach(view: View, enabled: () -> Boolean, load: (ImageView) -> Unit) {
        val slop = ViewConfiguration.get(view.context).scaledTouchSlop
        var tracking = false
        var downX = 0f
        var downY = 0f

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelPending()
                    tracking = enabled()
                    if (tracking) {
                        downX = event.x
                        downY = event.y
                        pendingLoad = load
                        handler.postDelayed(showRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (tracking && overlay == null && (abs(event.x - downX) > slop || abs(event.y - downY) > slop)) {
                        tracking = false
                        cancelPending()
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tracking = false
                    hide()
                }
            }
            false
        }
    }

    private fun cancelPending() {
        handler.removeCallbacks(showRunnable)
        pendingLoad = null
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
        cancelPending()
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

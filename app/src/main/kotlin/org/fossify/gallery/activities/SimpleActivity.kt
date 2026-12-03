package org.fossify.gallery.activities

import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore.Images
import android.provider.MediaStore.Video
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.dialogs.FilePickerDialog
import org.fossify.commons.extensions.*
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isPiePlus
import org.fossify.gallery.R
import org.fossify.gallery.dialogs.StoragePermissionRequiredDialog
import org.fossify.gallery.extensions.applyExpressivePopupTheme
import org.fossify.gallery.extensions.config
import org.fossify.gallery.helpers.MediaStoreDelta
import org.fossify.gallery.helpers.getPermissionsToRequest

open class SimpleActivity : BaseSimpleActivity() {

    companion object {
        private const val MEDIA_CHANGE_DEBOUNCE = 300L

        // a long copy fires change events without a pause, the screen must not wait for the end of it
        private const val MEDIA_CHANGE_MAX_WAIT = 1500L
    }

    private var dialog: AlertDialog? = null

    private val mediaChangeHandler = Handler(Looper.getMainLooper())
    private var firstPendingChangeMs = 0L
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            super.onChange(selfChange, uri)
            mediaChangeHandler.post { scheduleMediaCheck() }
        }
    }

    // a single capture fires several change events, wait for them to settle, but never longer than the max wait
    private fun scheduleMediaCheck() {
        val now = SystemClock.uptimeMillis()
        if (firstPendingChangeMs == 0L) {
            firstPendingChangeMs = now
        }

        val delay = if (now - firstPendingChangeMs >= MEDIA_CHANGE_MAX_WAIT) 0L else MEDIA_CHANGE_DEBOUNCE
        mediaChangeHandler.removeCallbacksAndMessages(null)
        mediaChangeHandler.postDelayed({
            firstPendingChangeMs = 0L
            checkNewMedia()
        }, delay)
    }

    // caches media added since the last check and lets the activity show them right away
    protected fun checkNewMedia() {
        ensureBackgroundThread {
            val changedFolders = MediaStoreDelta.apply(applicationContext, sweep = true)
            runOnUiThread {
                if (isDestroyed || isFinishing) {
                    return@runOnUiThread
                }

                if (changedFolders.isNotEmpty()) {
                    onNewMediaCached(changedFolders)
                }
            }
        }
    }

    protected open fun onNewMediaCached(changedFolders: Set<String>) {}

    override fun getAppIconIDs() = arrayListOf(
        R.mipmap.ic_launcher_red,
        R.mipmap.ic_launcher_pink,
        R.mipmap.ic_launcher_purple,
        R.mipmap.ic_launcher_deep_purple,
        R.mipmap.ic_launcher_indigo,
        R.mipmap.ic_launcher_blue,
        R.mipmap.ic_launcher_light_blue,
        R.mipmap.ic_launcher_cyan,
        R.mipmap.ic_launcher_teal,
        R.mipmap.ic_launcher,
        R.mipmap.ic_launcher_light_green,
        R.mipmap.ic_launcher_lime,
        R.mipmap.ic_launcher_yellow,
        R.mipmap.ic_launcher_amber,
        R.mipmap.ic_launcher_orange,
        R.mipmap.ic_launcher_deep_orange,
        R.mipmap.ic_launcher_brown,
        R.mipmap.ic_launcher_blue_grey,
        R.mipmap.ic_launcher_grey_black
    )

    private var isInBaseCreate = false

    override fun onCreate(savedInstanceState: Bundle?) {
        isInBaseCreate = true
        try {
            super.onCreate(savedInstanceState)
        } finally {
            isInBaseCreate = false
        }
    }

    // commons shows a "fake version" dialog at random when the package is not org.fossify.*; only its own
    // check inside onCreate sees the original package name here, everything else gets the real one
    override fun getPackageName(): String {
        if (isInBaseCreate && Throwable().stackTrace.getOrNull(1)?.className?.startsWith("org.fossify.commons.") == true) {
            return "org.fossify.gallery"
        }
        return super.getPackageName()
    }

    override fun onResume() {
        super.onResume()
        applyExpressivePopupTheme()
    }

    override fun getAppLauncherName() = getString(R.string.app_launcher_name)

    override fun getRepositoryName() = "Gallery"

    protected fun checkNotchSupport() {
        if (isPiePlus()) {
            val cutoutMode = when {
                config.showNotch -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                else -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }

            window.attributes.layoutInDisplayCutoutMode = cutoutMode
            if (config.showNotch) {
                window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            }
        }
    }

    protected fun registerFileUpdateListener() {
        try {
            contentResolver.registerContentObserver(Images.Media.EXTERNAL_CONTENT_URI, true, observer)
            contentResolver.registerContentObserver(Video.Media.EXTERNAL_CONTENT_URI, true, observer)
        } catch (ignored: Exception) {
        }
    }

    protected fun unregisterFileUpdateListener() {
        try {
            contentResolver.unregisterContentObserver(observer)
            mediaChangeHandler.removeCallbacksAndMessages(null)
            firstPendingChangeMs = 0L
        } catch (ignored: Exception) {
        }
    }

    protected fun showAddIncludedFolderDialog(callback: () -> Unit) {
        FilePickerDialog(this, config.lastFilepickerPath, false, config.shouldShowHidden, false, true) {
            config.lastFilepickerPath = it
            config.addIncludedFolder(it)
            callback()
            ensureBackgroundThread {
                scanPathRecursively(it)
            }
        }
    }

    protected fun requestMediaPermissions(enableRationale: Boolean = false, onGranted: () -> Unit) {
        when {
            hasAllPermissions(getPermissionsToRequest()) -> onGranted()
            config.showPermissionRationale -> {
                if (enableRationale) {
                    showPermissionRationale()
                } else {
                    onPermissionDenied()
                }
            }

            else -> {
                handlePartialMediaPermissions(getPermissionsToRequest(), force = true) { granted ->
                    if (granted) {
                        onGranted()
                    } else {
                        config.showPermissionRationale = true
                        showPermissionRationale()
                    }
                }
            }
        }
    }

    private fun showPermissionRationale() {
        dialog?.dismiss()
        StoragePermissionRequiredDialog(
            activity = this,
            onOkay = ::openDeviceSettings,
            onCancel = ::onPermissionDenied
        ) { dialog ->
            this.dialog = dialog
        }
    }

    private fun onPermissionDenied() {
        toast(org.fossify.commons.R.string.no_storage_permissions)
        finish()
    }
}

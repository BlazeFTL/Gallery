package org.fossify.gallery.helpers

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.text.format.Formatter
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.gallery.BuildConfig
import org.fossify.gallery.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

object UpdateChecker {
    const val RELAUNCH = "relaunch"
    const val NOTIFICATION_ID = 7301
    const val APK_NAME = "update.apk"
    private const val LAST_CHECK = "last_check"
    private const val IGNORED = "ignored_version"
    private const val API = "https://api.github.com/repos/BlazeFTL/Gallery/releases?per_page=20"
    private const val WEEK = 7L * 24 * 60 * 60 * 1000

    private class Release(val version: String, val notes: String, val url: String, val size: Long, val date: String)

    private var pending: File? = null
    private var busy = false

    fun prefs(context: Context) = context.getSharedPreferences("updater", Context.MODE_PRIVATE)

    fun check(activity: BaseSimpleActivity) {
        activity.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        val prefs = prefs(activity)
        if (BuildConfig.DEBUG || System.currentTimeMillis() - prefs.getLong(LAST_CHECK, 0) < WEEK) return
        ensureBackgroundThread {
            try {
                val release = fetch()
                prefs.edit().putLong(LAST_CHECK, System.currentTimeMillis()).apply()
                if (release != null && release.version != prefs.getString(IGNORED, null)) {
                    activity.runOnUiThread { showUpdate(activity, release) }
                }
            } catch (ignored: Exception) {
            }
        }
    }

    fun resume(activity: BaseSimpleActivity) {
        val apk = pending ?: return
        pending = null
        install(activity, apk)
    }

    private fun versionOf(release: JSONObject) = release.getString("tag_name").removePrefix("v").substringBefore("-")

    private fun compare(first: String, second: String): Int {
        val a = first.split(".").map { it.toIntOrNull() ?: 0 }
        val b = second.split(".").map { it.toIntOrNull() ?: 0 }
        return (0 until maxOf(a.size, b.size))
            .map { a.getOrElse(it) { 0 }.compareTo(b.getOrElse(it) { 0 }) }
            .firstOrNull { it != 0 } ?: 0
    }

    private fun fetch(): Release? {
        val connection = URL(API).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 15000
        val releases = JSONArray(connection.inputStream.bufferedReader().use { it.readText() })
        val newer = (0 until releases.length())
            .map { releases.getJSONObject(it) }
            .filter { !it.getBoolean("draft") && !it.getBoolean("prerelease") && compare(versionOf(it), BuildConfig.VERSION_NAME) > 0 }
            .sortedWith(Comparator { a, b -> compare(versionOf(b), versionOf(a)) })
        val latest = newer.firstOrNull() ?: return null
        val assets = latest.getJSONArray("assets")
        val apks = (0 until assets.length()).map { assets.getJSONObject(it) }
        val apk = (Build.SUPPORTED_ABIS.toList() + "universal").firstNotNullOfOrNull { abi ->
            apks.firstOrNull { it.getString("name").endsWith("-$abi.apk") }
        } ?: return null
        val notes = newer.joinToString("\n\n") { release ->
            val lines = release.optString("body").lines()
                .filterNot { it.isBlank() || it.startsWith("#") || it.startsWith("**Full diff") }
                .joinToString("\n") { it.trim().replaceFirst("- ", "• ") }
            "${release.getString("tag_name")}\n$lines"
        }
        return Release(
            versionOf(latest),
            notes,
            apk.getString("browser_download_url"),
            apk.getLong("size"),
            latest.getString("published_at").substringBefore("T")
        )
    }

    private fun padding(context: Context) = (24 * context.resources.displayMetrics.density).toInt()

    private fun message(activity: BaseSimpleActivity, value: String) = ScrollView(activity).apply {
        addView(TextView(activity).apply {
            text = value
            setTextColor(activity.getProperTextColor())
            setPadding(padding(activity), padding(activity) / 2, padding(activity), 0)
        })
    }

    private fun showUpdate(activity: BaseSimpleActivity, release: Release) {
        if (activity.isFinishing || activity.isDestroyed) return
        val info = activity.getString(
            R.string.update_info,
            BuildConfig.VERSION_NAME,
            release.version,
            Formatter.formatShortFileSize(activity, release.size),
            release.date
        )
        activity.getAlertDialogBuilder()
            .setPositiveButton(R.string.update_now) { _, _ -> download(activity, release) }
            .setNegativeButton(R.string.update_never) { _, _ ->
                prefs(activity).edit().putString(IGNORED, release.version).apply()
            }
            .apply {
                activity.setupDialogStuff(message(activity, "$info\n\n${release.notes}"), this, R.string.update_available)
            }
    }

    private fun download(activity: BaseSimpleActivity, release: Release) {
        if (busy) return
        busy = true
        val cancelled = AtomicBoolean()
        var dialog: AlertDialog? = null
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal)
        val view = FrameLayout(activity).apply {
            setPadding(padding(activity), padding(activity) / 2, padding(activity), 0)
            addView(bar)
        }
        activity.getAlertDialogBuilder()
            .setNegativeButton(org.fossify.commons.R.string.cancel) { _, _ -> cancelled.set(true) }
            .apply {
                activity.setupDialogStuff(view, this, R.string.update_downloading, cancelOnTouchOutside = false) {
                    it.setCancelable(false)
                    dialog = it
                }
            }

        ensureBackgroundThread {
            val apk = File(activity.cacheDir, APK_NAME)
            try {
                val connection = URL(release.url).openConnection() as HttpURLConnection
                connection.connectTimeout = 15000
                connection.readTimeout = 30000
                connection.inputStream.use { input ->
                    apk.outputStream().use { output ->
                        val buffer = ByteArray(65536)
                        var total = 0L
                        var shown = 0
                        while (true) {
                            if (cancelled.get()) throw IOException()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            total += read
                            val percent = (total * 100 / release.size).toInt()
                            if (percent != shown) {
                                shown = percent
                                activity.runOnUiThread { bar.progress = percent }
                            }
                        }
                        if (total != release.size) throw IOException()
                    }
                }
                activity.runOnUiThread {
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        install(activity, apk)
                    } else {
                        pending = apk
                    }
                }
            } catch (e: Exception) {
                apk.delete()
                if (!cancelled.get()) {
                    activity.runOnUiThread { Toast.makeText(activity, R.string.update_failed, Toast.LENGTH_LONG).show() }
                }
            } finally {
                busy = false
                activity.runOnUiThread { if (!activity.isDestroyed) dialog?.dismiss() }
            }
        }
    }

    private fun install(activity: BaseSimpleActivity, apk: File) {
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.provider", apk)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            prefs(activity).edit().putBoolean(RELAUNCH, true).commit()
            activity.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(activity, R.string.update_failed, Toast.LENGTH_LONG).show()
        }
    }
}

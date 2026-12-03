package org.fossify.gallery.helpers

import java.util.concurrent.ConcurrentHashMap

/**
 * Paths of files the app is deleting or moving to the Recycle Bin right now.
 *
 * MediaStore keeps the row of such a file for a short moment and reports it as changed. Without this, the media
 * delta or a scan that started before the delete writes the row back into the cache, the file reappears in the grid
 * and the count of its folder is too high until the next full scan.
 */
object DeleteGuard {
    private const val HOLD_MS = 20_000L
    private val paths = ConcurrentHashMap<String, Long>()

    fun add(items: Collection<String>) {
        val until = System.currentTimeMillis() + HOLD_MS
        items.forEach { paths[it.lowercase()] = until }
    }

    fun remove(items: Collection<String>) {
        items.forEach { paths.remove(it.lowercase()) }
    }

    fun contains(path: String): Boolean {
        if (paths.isEmpty()) {
            return false
        }

        val key = path.lowercase()
        val until = paths[key] ?: return false
        if (until < System.currentTimeMillis()) {
            paths.remove(key)
            return false
        }

        return true
    }
}

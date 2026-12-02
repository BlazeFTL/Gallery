package org.fossify.gallery.helpers

import android.content.Context
import android.provider.MediaStore
import android.provider.MediaStore.Files
import android.provider.MediaStore.MediaColumns
import org.fossify.commons.extensions.getParentPath
import org.fossify.commons.extensions.isGif
import org.fossify.commons.extensions.isImageFast
import org.fossify.commons.extensions.isRawFast
import org.fossify.commons.extensions.isSvg
import org.fossify.commons.extensions.isVideoFast
import org.fossify.commons.helpers.NOMEDIA
import org.fossify.commons.helpers.SORT_BY_SIZE
import org.fossify.commons.helpers.isQPlus
import org.fossify.commons.helpers.isRPlus
import org.fossify.gallery.R
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.createDirectoryFromMedia
import org.fossify.gallery.extensions.directoryDB
import org.fossify.gallery.extensions.getFavoritePaths
import org.fossify.gallery.extensions.getNoMediaFoldersSync
import org.fossify.gallery.extensions.mediaDB
import org.fossify.gallery.extensions.shouldFolderBeVisible
import org.fossify.gallery.extensions.updateDBDirectory
import org.fossify.gallery.models.Medium
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Asks MediaStore only for the rows added or changed since the previous check and writes them into the local cache,
 * so a fresh photo or screenshot shows up without waiting for a full rescan of every folder.
 *
 * Differences to the first version of this idea:
 * - the position of the check is stored only after the rows are cached, an error asks for the same rows again
 * - rows of the last seconds are asked for by time too, not only by generation
 * - a folder is only touched when a row really differs from the cache
 * - cached rows of files that are gone are dropped, so the count of a folder is right from the first moment
 * - big copies are cached as well, up to MAX_ROWS rows
 */
object MediaStoreDelta {
    private const val MAX_ROWS = 5000
    private const val MAX_PRUNE_ROWS = 3000
    private const val DATE_CHECK_OVERLAP_SECS = 2L
    private val lock = Any()

    private class Delta(val media: ArrayList<Medium>, val generation: Long, val checkSecs: Long)

    /** Returns the paths of the folders whose cached content changed. */
    fun apply(context: Context): Set<String> = synchronized(lock) {
        try {
            val delta = getChangedMedia(context)
            val changed: Set<String> = if (delta.media.isEmpty()) emptySet() else cacheMedia(context, delta.media)
            val config = context.config
            if (delta.generation >= 0L) {
                config.lastMediaStoreGeneration = delta.generation
            }
            config.lastMediaStoreCheck = delta.checkSecs
            changed
        } catch (ignored: Exception) {
            emptySet()
        }
    }

    private fun getChangedMedia(context: Context): Delta {
        val config = context.config
        val nowSecs = System.currentTimeMillis() / 1000
        val lastCheckSecs = config.lastMediaStoreCheck
        var generation = -1L
        val clauses = ArrayList<String>()
        val args = ArrayList<String>()
        if (isRPlus()) {
            try {
                generation = MediaStore.getGeneration(context, MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val lastGeneration = config.lastMediaStoreGeneration
                if (lastGeneration >= 0) {
                    clauses.add("${MediaColumns.GENERATION_MODIFIED} > ?")
                    args.add(lastGeneration.toString())
                }
            } catch (ignored: Exception) {
                generation = -1L
            }
        }

        if (lastCheckSecs > 0L) {
            val since = (lastCheckSecs - DATE_CHECK_OVERLAP_SECS).toString()
            clauses.add("${MediaColumns.DATE_MODIFIED} > ?")
            clauses.add("${MediaColumns.DATE_ADDED} > ?")
            args.add(since)
            args.add(since)
        }

        if (clauses.isEmpty()) {
            // first check: only the starting point is stored
            return Delta(ArrayList(), generation, nowSecs)
        }

        val projection = arrayListOf(
            MediaColumns._ID,
            MediaColumns.DISPLAY_NAME,
            MediaColumns.DATA,
            MediaColumns.DATE_MODIFIED,
            MediaColumns.DATE_TAKEN,
            MediaColumns.SIZE
        )

        if (isQPlus()) {
            projection.add(MediaColumns.DURATION)
        }

        val showHidden = config.shouldShowHidden
        val favoritePaths = context.getFavoritePaths().toHashSet()
        val media = ArrayList<Medium>()
        val uri = Files.getContentUri("external")
        val selection = clauses.joinToString(" OR ")
        context.contentResolver.query(uri, projection.toTypedArray(), selection, args.toTypedArray(), null)?.use { cursor ->
            if (cursor.count > MAX_ROWS) {
                // something like a restore, leave it to the full rescan
                return Delta(ArrayList(), generation, nowSecs)
            }

            val idIndex = cursor.getColumnIndexOrThrow(MediaColumns._ID)
            val nameIndex = cursor.getColumnIndexOrThrow(MediaColumns.DISPLAY_NAME)
            val pathIndex = cursor.getColumnIndexOrThrow(MediaColumns.DATA)
            val modifiedIndex = cursor.getColumnIndexOrThrow(MediaColumns.DATE_MODIFIED)
            val takenIndex = cursor.getColumnIndexOrThrow(MediaColumns.DATE_TAKEN)
            val sizeIndex = cursor.getColumnIndexOrThrow(MediaColumns.SIZE)
            val durationIndex = cursor.getColumnIndex(MediaColumns.DURATION)

            while (cursor.moveToNext()) {
                val path = cursor.getString(pathIndex) ?: continue
                val filename = cursor.getString(nameIndex) ?: continue
                val size = cursor.getLong(sizeIndex)
                if (size <= 0L || (!showHidden && path.contains("/."))) {
                    continue
                }

                val type = when {
                    path.isImageFast() -> TYPE_IMAGES
                    path.isVideoFast() -> TYPE_VIDEOS
                    path.isGif() -> TYPE_GIFS
                    path.isRawFast() -> TYPE_RAWS
                    path.isSvg() -> TYPE_SVGS
                    else -> continue
                }

                // a row of a file that is already gone (moved or deleted a moment ago) must not bring it back
                if (!File(path).exists()) {
                    continue
                }

                val lastModified = cursor.getLong(modifiedIndex) * 1000
                var dateTaken = cursor.getLong(takenIndex)
                if (dateTaken == 0L) {
                    dateTaken = lastModified
                }

                val videoDuration = if (durationIndex != -1) (cursor.getLong(durationIndex) / 1000.0).roundToInt() else 0
                media.add(
                    Medium(
                        id = null,
                        name = filename,
                        path = path,
                        parentPath = path.getParentPath(),
                        modified = lastModified,
                        taken = dateTaken,
                        size = size,
                        type = type,
                        videoDuration = videoDuration,
                        isFavorite = favoritePaths.contains(path),
                        deletedTS = 0L,
                        mediaStoreId = cursor.getLong(idIndex)
                    )
                )
            }
        }

        return Delta(media, generation, nowSecs)
    }

    private fun cacheMedia(context: Context, newMedia: ArrayList<Medium>): Set<String> {
        val config = context.config
        val excludedPaths: MutableSet<String> = if (config.temporarilyShowExcluded) HashSet() else config.excludedFolders
        val includedPaths = config.includedFolders
        val noMediaFolders = context.getNoMediaFoldersSync()
        val folderNoMediaStatuses = HashMap<String, Boolean>()
        noMediaFolders.forEach { folder ->
            folderNoMediaStatuses["$folder/$NOMEDIA"] = true
        }

        val albumCovers = config.parseAlbumCovers()
        val hiddenString = context.getString(R.string.hidden)
        val getProperFileSize = config.directorySorting and SORT_BY_SIZE != 0
        val cachedDirPaths = context.directoryDB.getAll().map { it.path.lowercase(Locale.getDefault()) }.toHashSet()
        val mediaFetcher = MediaFetcher(context)
        val changedFolders = HashSet<String>()

        newMedia.groupBy { it.parentPath }.forEach { (folder, media) ->
            val isVisible = folder.shouldFolderBeVisible(excludedPaths, includedPaths, config.shouldShowHidden, folderNoMediaStatuses) { path, hasNoMedia ->
                folderNoMediaStatuses[path] = hasNoMedia
            }

            if (!isVisible) {
                return@forEach
            }

            // only rows which differ from the cache count as a change
            val cachedByPath = HashMap<String, Medium>()
            context.mediaDB.getMediaFromPath(folder).forEach {
                cachedByPath[it.path.lowercase(Locale.getDefault())] = it
            }

            val changedMedia = media.filter {
                val cached = cachedByPath[it.path.lowercase(Locale.getDefault())]
                cached == null || cached.modified != it.modified || cached.size != it.size
            }

            if (changedMedia.isEmpty()) {
                return@forEach
            }

            context.mediaDB.insertAll(changedMedia)
            val folderMedia = ArrayList(context.mediaDB.getMediaFromPath(folder))

            // rows of files that are gone would count as photos of the folder until the next full scan
            if (folderMedia.size <= MAX_PRUNE_ROWS) {
                val gone = folderMedia.filter { !File(it.path).exists() }
                if (gone.isNotEmpty()) {
                    gone.forEach { context.mediaDB.deleteMediumPath(it.path) }
                    folderMedia.removeAll(gone.toSet())
                }
            }

            if (folderMedia.isEmpty()) {
                context.directoryDB.deleteDirPath(folder)
                changedFolders.add(folder)
                return@forEach
            }

            mediaFetcher.sortMedia(folderMedia, config.getFolderSorting(folder))
            val directory = context.createDirectoryFromMedia(
                path = folder,
                curMedia = folderMedia,
                albumCovers = albumCovers,
                hiddenString = hiddenString,
                includedFolders = includedPaths,
                getProperFileSize = getProperFileSize,
                noMediaFolders = noMediaFolders
            )

            if (cachedDirPaths.contains(folder.lowercase(Locale.getDefault()))) {
                context.updateDBDirectory(directory)
            } else {
                context.directoryDB.insert(directory)
            }

            changedFolders.add(folder)
        }

        return changedFolders
    }
}

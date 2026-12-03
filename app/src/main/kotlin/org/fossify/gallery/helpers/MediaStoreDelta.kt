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
import org.fossify.gallery.models.AlbumCover
import org.fossify.gallery.models.Directory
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
 * - a folder is only reported when its cached tile really changes
 * - the tile counts what the folder list counts (type filter, hidden files), so it does not jump after the full scan
 * - cached rows of files that are gone are dropped, so the count of a folder is right from the first moment
 * - rows of files the app is deleting right now are left out ([DeleteGuard]), they can not come back
 * - with a sweep, files another app removed are noticed too: MediaStore reports no row for a deleted file
 */
object MediaStoreDelta {
    private const val MAX_ROWS = 5000
    private const val MAX_PRUNE_ROWS = 8000
    private const val MAX_FIRST_LOOK_ROWS = 1500
    private const val SWEEP_FOLDERS = 12
    private const val SWEEP_MIN_INTERVAL_MS = 1500L
    private const val DATE_CHECK_OVERLAP_SECS = 2L
    private val lock = Any()

    // folder path (lowercase) -> time its directory last changed, a change means files were added or removed there
    private val folderStamps = HashMap<String, Long>()
    private var lastSweepMs = 0L

    private class Delta(val media: ArrayList<Medium>, val generation: Long, val checkSecs: Long)

    // everything needed to rebuild the tile of a folder, read once per run
    private class TileSettings(context: Context) {
        val config = context.config
        val showHidden = config.shouldShowHidden
        val filterMedia = config.filterMedia
        val albumCovers: ArrayList<AlbumCover> = config.parseAlbumCovers()
        val hiddenString: String = context.getString(R.string.hidden)
        val includedFolders = config.includedFolders
        val getProperFileSize = config.directorySorting and SORT_BY_SIZE != 0
        val noMediaFolders = context.getNoMediaFoldersSync()
        val mediaFetcher = MediaFetcher(context)
    }

    /**
     * Returns the paths of the folders whose cached content changed.
     * [sweep] also looks for files that are gone, use it from the change observer and not before the first paint.
     */
    fun apply(context: Context, sweep: Boolean = false): Set<String> = synchronized(lock) {
        try {
            val delta = getChangedMedia(context)
            val changed = HashSet<String>()
            if (delta.media.isNotEmpty()) {
                changed.addAll(cacheMedia(context, delta.media))
            }

            val config = context.config
            if (delta.generation >= 0L) {
                config.lastMediaStoreGeneration = delta.generation
            }
            config.lastMediaStoreCheck = delta.checkSecs

            if (sweep) {
                changed.addAll(sweepRecentFolders(context))
            }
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
                if (DeleteGuard.contains(path) || !File(path).exists()) {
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

        val settings = TileSettings(context)
        val cachedDirs = HashMap<String, Directory>()
        context.directoryDB.getAll().forEach {
            cachedDirs[it.path.lowercase(Locale.getDefault())] = it
        }

        val changedFolders = HashSet<String>()
        newMedia.groupBy { it.parentPath }.forEach { (folder, media) ->
            val isVisible = folder.shouldFolderBeVisible(excludedPaths, includedPaths, config.shouldShowHidden, folderNoMediaStatuses) { path, hasNoMedia ->
                folderNoMediaStatuses[path] = hasNoMedia
            }

            if (!isVisible) {
                return@forEach
            }

            val cachedRows = context.mediaDB.getMediaFromPath(folder)
            val cachedByPath = HashMap<String, Medium>()
            cachedRows.forEach {
                cachedByPath[it.path.lowercase(Locale.getDefault())] = it
            }

            val changedMedia = media.filter {
                val cached = cachedByPath[it.path.lowercase(Locale.getDefault())]
                cached == null || cached.modified != it.modified || cached.size != it.size
            }

            if (changedMedia.isNotEmpty()) {
                context.mediaDB.insertAll(changedMedia)
            }

            // rows that are known already and a tile that shows the same number: nothing to do for this folder
            val cachedDir = cachedDirs[folder.lowercase(Locale.getDefault())]
            val shownCount = cachedRows.count { isShown(it, settings) }
            if (changedMedia.isEmpty() && cachedDir != null && cachedDir.mediaCnt == shownCount) {
                return@forEach
            }

            if (rebuildTile(context, folder, cachedDir, settings)) {
                changedFolders.add(folder)
            }
        }

        return changedFolders
    }

    /**
     * Folders another app changed are noticed by the time of their directory, MediaStore tells nothing about a
     * deleted file. Only the folders on top of the list are looked at, the full scan takes care of the rest.
     */
    private fun sweepRecentFolders(context: Context): Set<String> {
        val now = System.currentTimeMillis()
        if (now - lastSweepMs < SWEEP_MIN_INTERVAL_MS) {
            return emptySet()
        }

        lastSweepMs = now
        val otgPath = context.config.OTGPath
        val dirs = context.directoryDB.getAll()
            .filter { !it.isRecycleBin() && !it.areFavorites() && (otgPath.isEmpty() || !it.path.startsWith(otgPath)) }
            .sortedByDescending { it.modified }
            .take(SWEEP_FOLDERS)

        if (dirs.isEmpty()) {
            return emptySet()
        }

        val settings = TileSettings(context)
        val changedFolders = HashSet<String>()
        for (dir in dirs) {
            val folder = File(dir.path)
            if (!folder.isDirectory) {
                continue
            }

            val stamp = folder.lastModified()
            val previous = folderStamps.put(dir.path.lowercase(Locale.getDefault()), stamp)
            if (previous == stamp || (previous == null && dir.mediaCnt > MAX_FIRST_LOOK_ROWS)) {
                continue
            }

            if (rebuildTile(context, dir.path, dir, settings)) {
                changedFolders.add(dir.path)
            }
        }

        return changedFolders
    }

    // true when the cached tile of the folder was added, changed or removed
    private fun rebuildTile(context: Context, folder: String, cachedDir: Directory?, settings: TileSettings): Boolean {
        val rows = ArrayList(context.mediaDB.getMediaFromPath(folder))

        // rows of files that are gone would count as photos of the folder until the next full scan
        if (rows.size <= MAX_PRUNE_ROWS && File(folder).isDirectory) {
            val gone = rows.filter { !File(it.path).exists() }
            if (gone.isNotEmpty()) {
                gone.forEach { context.mediaDB.deleteMediumPath(it.path) }
                rows.removeAll(gone.toSet())
            }
        }

        val folderMedia = ArrayList(rows.filter { isShown(it, settings) })
        if (folderMedia.isEmpty()) {
            if (cachedDir == null) {
                return false
            }

            context.directoryDB.deleteDirPath(folder)
            return true
        }

        settings.mediaFetcher.sortMedia(folderMedia, settings.config.getFolderSorting(folder))
        val directory = context.createDirectoryFromMedia(
            path = folder,
            curMedia = folderMedia,
            albumCovers = settings.albumCovers,
            hiddenString = settings.hiddenString,
            includedFolders = settings.includedFolders,
            getProperFileSize = settings.getProperFileSize,
            noMediaFolders = settings.noMediaFolders
        )

        if (cachedDir == null) {
            context.directoryDB.insert(directory)
            return true
        }

        val isSame = cachedDir.mediaCnt == directory.mediaCnt
            && cachedDir.tmb == directory.tmb
            && cachedDir.modified == directory.modified
            && cachedDir.taken == directory.taken
            && cachedDir.size == directory.size
            && cachedDir.types == directory.types

        if (isSame) {
            return false
        }

        context.updateDBDirectory(directory)
        return true
    }

    // the same rules the folder list uses when it counts the media of a folder
    private fun isShown(medium: Medium, settings: TileSettings): Boolean {
        return settings.filterMedia and medium.type != 0
            && (settings.showHidden || !medium.name.startsWith('.'))
            && !DeleteGuard.contains(medium.path)
    }
}

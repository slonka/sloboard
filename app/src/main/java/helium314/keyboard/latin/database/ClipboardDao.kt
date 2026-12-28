// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.database

import android.content.ClipDescription
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.core.database.getStringOrNull
import helium314.keyboard.latin.ClipboardHistoryEntry
import helium314.keyboard.latin.common.FileUtils
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.ChecksumCalculator
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.prefs
import java.io.File
import java.security.MessageDigest
import kotlin.collections.joinToString

/** Class providing cached access to the clipboard table */
// currently we should not need to worry about synchronizing access (though maybe we could addClip in a coroutine, then it might be relevant)
class ClipboardDao private constructor(private val db: Database) {
    interface Listener {
        fun onClipInserted(position: Int)
        fun onClipsRemoved(position: Int, count: Int)
        fun onClipMoved(oldPosition: Int, newPosition: Int)
        fun onClipsReloaded() {}
    }

    var listener: Listener? = null

    // we clean up old clips when a new clip is added, but not too frequently
    private var lastClearOldClips = 0L

    private val cache = mutableListOf<ClipboardHistoryEntry>()

    private var lastDataVersion = -1L

    init {
        cache.addAll(loadAll())
        cache.sort()
        lastDataVersion = currentDataVersion()
    }

    private fun loadAll(): List<ClipboardHistoryEntry> {
        val entries = mutableListOf<ClipboardHistoryEntry>()
        db.readableDatabase.query(
            TABLE,
            arrayOf(COLUMN_ID, COLUMN_TIMESTAMP, COLUMN_PINNED, COLUMN_TEXT, COLUMN_FILE, COLUMN_MIME_TYPE),
            null,
            null,
            null,
            null,
            "$COLUMN_PINNED, $COLUMN_TIMESTAMP DESC"
        ).use {
            while (it.moveToNext()) {
                entries.add(ClipboardHistoryEntry(
                    it.getLong(0),
                    it.getLong(1),
                    it.getInt(2) != 0,
                    it.getStringOrNull(3),
                    it.getStringOrNull(4),
                    it.getStringOrNull(5)?.split('§')?.filter { it.isNotEmpty() },
                ))
            }
        }
        return entries
    }

    private fun currentDataVersion(): Long = try {
        db.readableDatabase.rawQuery("PRAGMA data_version", null).use {
            if (it.moveToFirst()) it.getLong(0) else -1L
        }
    } catch (t: Throwable) {
        Log.w(TAG, "data_version check failed", t)
        -1L
    }

    /** Returns true if another process changed the table and the cache was reloaded. */
    fun reloadIfStale(): Boolean {
        val version = currentDataVersion()
        if (version < 0 || version == lastDataVersion) return false
        val entries = try {
            loadAll()
        } catch (t: Throwable) {
            Log.w(TAG, "clipboard cache reload failed", t)
            return false
        }
        lastDataVersion = version
        cache.clear()
        cache.addAll(entries)
        cache.sort()
        listener?.onClipsReloaded()
        return true
    }

    fun addClip(timestamp: Long, pinned: Boolean, text: String) {
        reloadIfStale()
        synchronized(this) {
            if (wasDeleted(text, timestamp)) return@synchronized
            clearOldClips()
            val existingIndex = cache.indexOfFirst { it.text == text }
            if (existingIndex >= 0 && cache[existingIndex].timeStamp == timestamp)
                return@synchronized
            if (existingIndex >= 0) {
                updateTimestampAt(existingIndex, timestamp)
                return@synchronized
            }
            insertNewEntry(timestamp, pinned, text, null, null, null)
        }
    }

    fun addClipUri(timestamp: Long, pinned: Boolean, uri: Uri, description: ClipDescription, context: Context) {
        reloadIfStale()
        synchronized(this) {
            clearOldClips()
            val extension = if (description.mimeTypeCount == 0) ""
                else ".${MimeTypeMap.getSingleton().getExtensionFromMimeType(description.getMimeType(0))}"
            val tempFile = File(context.filesDir, "temp_clip_${Process.myPid()}_${System.nanoTime()}")
            tempFile.delete()
            runCatching { FileUtils.copyContentUriToNewFile(uri, context, tempFile) }.onFailure { return@synchronized }
            val sha256 = ChecksumCalculator.checksum(tempFile)
            val file = File(clipFilesDir, sha256 + extension)
            if (wasDeleted(file.name, timestamp)) {
                tempFile.delete()
                return@synchronized
            }
            val existingIndex = cache.indexOfFirst { it.filename == file.name }
            if (existingIndex >= 0) {
                if (cache[existingIndex].timeStamp != timestamp)
                    updateTimestampAt(existingIndex, timestamp)
                tempFile.delete()
                return@synchronized
            }
            tempFile.renameTo(file)
            insertNewEntry(timestamp, pinned, description.label?.toString(), file.name, description.getMimeTypes(), context)
        }
    }

    // keep pinned and the first non-pinned, others can be deleted
    private fun deleteIfSizeExceeded(prefs: SharedPreferences) {
        val sizeLimit = prefs.getInt(Settings.PREF_CLIPBOARD_FILES_SIZE_LIMIT, Defaults.PREF_CLIPBOARD_FILES_SIZE_LIMIT) * 1000000
        var size = 0L
        var keepMin = 1
        val toRemove = mutableListOf<ClipboardHistoryEntry>()
        cache.forEach {
            if (it.filename == null) return@forEach
            val file = File(clipFilesDir, it.filename)
            size += file.length()
            if (it.isPinned)
                return@forEach
            if (size > sizeLimit) {
                if (keepMin > 0) --keepMin
                else toRemove.add(it)
            }
        }
        delete(toRemove)
    }

    /** The cache is sorted pinned first, then newest first, so the oldest unpinned entries go last. */
    private fun deleteIfCountExceeded() {
        var excess = cache.size + 1 - MAX_ENTRIES
        if (excess <= 0) return
        val toRemove = mutableListOf<ClipboardHistoryEntry>()
        for (i in cache.indices.reversed()) {
            if (excess <= 0) break
            val entry = cache[i]
            if (entry.isPinned) continue
            toRemove.add(entry)
            --excess
        }
        delete(toRemove)
    }

    /** only public for restoring backups */
    fun insertNewEntry(timestamp: Long, pinned: Boolean, text: String?, filename: String?, mimeTypes: List<String>?, context: Context?) {
        reloadIfStale()
        val cv = ContentValues(5)
        cv.put(COLUMN_TIMESTAMP, timestamp)
        cv.put(COLUMN_PINNED, pinned)
        cv.put(COLUMN_TEXT, text)
        cv.put(COLUMN_FILE, filename)
        // § should be a safe separator, not allowed in mime types: https://datatracker.ietf.org/doc/html/rfc6838#section-4.2
        cv.put(COLUMN_MIME_TYPE, mimeTypes?.joinToString("§"))
        val rowId = db.writableDatabase.insert(TABLE, null, cv)

        val entry = ClipboardHistoryEntry(rowId, timestamp, pinned, text, filename, mimeTypes)
        if (filename != null && context != null)
            deleteIfSizeExceeded(context.prefs())
        deleteIfCountExceeded()
        cache.add(entry)
        cache.sort()
        listener?.onClipInserted(cache.indexOf(entry))
    }

    private fun updateTimestampAt(index: Int, timestamp: Long) {
        val entry = cache[index]
        entry.timeStamp = timestamp
        cache.sort()
        listener?.onClipMoved(index, cache.indexOf(entry))
        val cv = ContentValues(1)
        cv.put(COLUMN_TIMESTAMP, timestamp)
        db.writableDatabase.update(TABLE, cv, "$COLUMN_ID = ${entry.id}", null)
    }

    fun getAt(index: Int): ClipboardHistoryEntry {
        reloadIfStale()
        return cache[index]
    }

    fun get(id: Long): ClipboardHistoryEntry? {
        reloadIfStale()
        return cache.firstOrNull { it.id == id }
    }

    fun getAll(): List<ClipboardHistoryEntry> {
        reloadIfStale()
        return cache
    }

    fun count(): Int {
        reloadIfStale()
        return cache.size
    }

    fun sort() {
        reloadIfStale()
        cache.sort()
    }

    fun togglePinned(id: Long) {
        reloadIfStale()
        synchronized(this) {
            val entry = cache.firstOrNull { it.id == id } ?: return@synchronized
            entry.isPinned = !entry.isPinned
            entry.timeStamp = System.currentTimeMillis()
            if (listener != null) {
                val oldPos = cache.indexOf(entry)
                cache.sort()
                val newPos = cache.indexOf(entry)
                listener?.onClipMoved(oldPos, newPos)
            } else {
                cache.sort()
            }
            val cv = ContentValues(2)
            cv.put(COLUMN_PINNED, entry.isPinned)
            cv.put(COLUMN_TIMESTAMP, entry.timeStamp)
            db.writableDatabase.update(TABLE, cv, "$COLUMN_ID = ${entry.id}", null)
        }
    }

    /**
     * Removes an entry the user asked to delete, pinned or not. Does not call the listener, the caller updates its view.
     * The deletion is remembered, so re-reading a primary clip that is still set does not bring the entry back.
     */
    fun deleteClip(id: Long) {
        reloadIfStale()
        val entry = cache.firstOrNull { it.id == id } ?: return
        rememberDeleted(entry.filename ?: entry.text)
        delete(listOf(entry))
    }

    private fun rememberDeleted(key: String?) {
        if (key == null) return
        val line = "${System.currentTimeMillis()} ${hashOf(key)}"
        runCatching { deletedFile.writeText((deletedLines() + line).takeLast(MAX_REMEMBERED_DELETIONS).joinToString("\n")) }
            .onFailure { Log.w(TAG, "can't remember deleted clip", it) }
    }

    /** A clip copied after the deletion has a newer timestamp and is added again. */
    private fun wasDeleted(key: String, timestamp: Long): Boolean {
        val hash = hashOf(key)
        return deletedLines().any {
            it.substringAfter(' ') == hash && timestamp <= (it.substringBefore(' ').toLongOrNull() ?: 0L)
        }
    }

    private fun deletedLines() = runCatching { deletedFile.readLines() }.getOrDefault(emptyList())

    private val deletedFile get() = File(clipFilesDir.parentFile, "clipboard_deleted")

    private fun hashOf(key: String) = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun delete(entries: List<ClipboardHistoryEntry>) = synchronized(this) {
        if (entries.isEmpty()) return@synchronized
        cache.removeAll(entries)
        db.writableDatabase.delete(TABLE, "$COLUMN_ID IN (${entries.joinToString(",") { it.id.toString() }})", null)
        entries.forEach {
            if (it.filename != null && cache.none { entry -> entry.filename == it.filename })
                File(clipFilesDir, it.filename).delete()
        }
    }

    fun clearOldClips(now: Boolean = false) {
        reloadIfStale()
        if (listener != null)
            return // never clear when clipboard is visible
        if (!now && lastClearOldClips > SystemClock.elapsedRealtime() - 5 * 1000)
            return

        lastClearOldClips = SystemClock.elapsedRealtime()
        val retentionTime = Settings.getValues()?.mClipboardHistoryRetentionTime ?: 121L
        if (retentionTime > 120) return
        val minTime = System.currentTimeMillis() - retentionTime * 60 * 1000L
        val toRemove = cache.filter { it.timeStamp < minTime && !it.isPinned }
        delete(toRemove)
    }

    fun clearNonPinned() {
        reloadIfStale()
        val indicesToRemove = mutableListOf<Int>()
        cache.forEachIndexed { idx, clip ->
            if (!clip.isPinned)
                indicesToRemove.add(idx)
        }
        if (indicesToRemove.isEmpty())
            return // nothing to remove
        delete(cache.filter { !it.isPinned })
        listener?.onClipsRemoved(indicesToRemove[0], indicesToRemove.size)
    }

    fun clear() {
        reloadIfStale()
        if (count() == 0) return
        cache.clear()
        listener?.onClipsRemoved(0, count())
        db.writableDatabase.delete(TABLE, null, null)
    }

    fun cleanupFiles(prefs: SharedPreferences) {
        reloadIfStale()
        if (!prefs.getBoolean(Settings.PREF_CLIPBOARD_USE_FILES, Defaults.PREF_CLIPBOARD_USE_FILES)) {
            delete(cache.filter { it.filename != null && !it.isPinned })
            return
        }

        val files = clipFilesDir.listFiles()?.toMutableList() ?: return
        val fnames = files.mapTo(HashSet()) { it.name }
        val entries = cache.filter { it.filename != null }
        val enames = entries.mapTo(HashSet()) { it.filename }

        val filesToRemove = files.filter {
            it.name !in enames && it.lastModified() < System.currentTimeMillis() - 60_000L
        }
        val entriesToRemove = entries.filter { it.filename!! !in fnames }
        if (filesToRemove.isEmpty() && entriesToRemove.isEmpty()) {
            deleteIfSizeExceeded(prefs)
            return
        }

        Log.w(TAG, "deleting ${filesToRemove.size} files and ${entriesToRemove.size} clipboard entries")
        filesToRemove.forEach { it.delete() }
        delete(entriesToRemove)

        deleteIfSizeExceeded(prefs)
    }

    companion object {
        private const val TAG = "ClipboardDao"

        const val MAX_ENTRIES = 1000
        private const val MAX_REMEMBERED_DELETIONS = 50

        private const val TABLE = "CLIPBOARD"
        // it's possible timestamp is not unique, so we use a separate ID
        // ID is generated and returned on insert, see https://sqlite.org/rowidtable.html
        private const val COLUMN_ID = "ID"
        private const val COLUMN_TIMESTAMP = "TIMESTAMP"
        private const val COLUMN_PINNED = "PINNED"
        private const val COLUMN_TEXT = "TEXT" // we could enforce unique text, but that's only necessary if we can drop the cache (later)
        private const val COLUMN_FILE = "FILE" // path relative to files dir
        private const val COLUMN_MIME_TYPE = "MIME_TYPE" // for files, actually a list of mime types according to clipboard description
        const val CREATE_TABLE = """
            CREATE TABLE $TABLE (
                $COLUMN_ID INTEGER PRIMARY KEY,
                $COLUMN_TIMESTAMP INTEGER NOT NULL,
                $COLUMN_PINNED TINYINT NOT NULL,
                $COLUMN_TEXT TEXT
            )
        """

        const val ADD_FILE_COLUMN = "ALTER TABLE $TABLE ADD COLUMN $COLUMN_FILE TEXT"
        const val ADD_MIME_TYPE_COLUMN = "ALTER TABLE $TABLE ADD COLUMN $COLUMN_MIME_TYPE TEXT"

        private var instance: ClipboardDao? = null
        lateinit var clipFilesDir: File
            private set

        /** Returns the instance or creates a new one. Returns null if instance can't be created (e.g. no access to db due to device being locked) */
        fun getInstance(context: Context): ClipboardDao? {
            if (instance == null)
                try {
                    instance = ClipboardDao(Database.getInstance(context))
                    clipFilesDir = File(context.filesDir, "clipboard")
                    clipFilesDir.mkdirs()
                    instance?.cleanupFiles(context.prefs())
                } catch (e: Throwable) {
                    Log.e(TAG, "can't create ClipboardDao", e)
                }
            return instance
        }

        private fun ClipDescription.getMimeTypes(): List<String> {
            val types = mutableListOf<String>()
            for (i in 0..<mimeTypeCount) {
                types.add(getMimeType(i))
            }
            if (types.isEmpty())
                types.add("*/*")
            return types
        }
    }
}

class ClipboardContentProvider : FileProvider()

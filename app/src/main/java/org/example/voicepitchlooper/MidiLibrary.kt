package org.example.voicepitchlooper

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.provider.BaseColumns
import android.provider.MediaStore
import java.util.Locale

/** Read-only access to MIDI files indexed as audio in shared storage. */
internal object MidiLibrary {
    data class Entry(val uri: Uri, val name: String, val folder: String)

    fun isMidiName(name: String): Boolean =
        name.endsWith(".mid", ignoreCase = true) || name.endsWith(".midi", ignoreCase = true)

    fun isLibraryFolder(folder: String): Boolean {
        val root = folder.substringBefore('/').lowercase(Locale.ROOT)
        return root == "download" || root == "music"
    }

    fun filter(entries: List<Entry>, query: String): List<Entry> {
        val term = query.trim()
        return if (term.isEmpty()) entries else entries.filter { it.name.contains(term, ignoreCase = true) }
    }

    fun scan(context: Context, signal: CancellationSignal): List<Entry> {
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val columns = arrayOf(BaseColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.VOLUME_NAME)
        val selection = "(LOWER(${MediaStore.MediaColumns.DISPLAY_NAME}) LIKE ? OR " +
            "LOWER(${MediaStore.MediaColumns.DISPLAY_NAME}) LIKE ?) AND " +
            "(LOWER(${MediaStore.MediaColumns.RELATIVE_PATH}) LIKE ? OR " +
            "LOWER(${MediaStore.MediaColumns.RELATIVE_PATH}) LIKE ?)"
        val args = arrayOf("%.mid", "%.midi", "download/%", "music/%")
        val entries = mutableListOf<Entry>()
        val cursor = context.contentResolver.query(collection, columns, selection, args, null, signal)
            ?: error("MediaStore query failed")
        cursor.use {
            while (it.moveToNext()) {
                signal.throwIfCanceled()
                val name = it.getString(1) ?: continue
                val folder = it.getString(2) ?: continue
                val volume = it.getString(3) ?: continue
                if (!isMidiName(name) || !isLibraryFolder(folder)) continue
                val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.getContentUri(volume), it.getLong(0))
                entries.add(Entry(uri, name, folder.trimEnd('/')))
            }
        }
        return entries.distinctBy { it.uri }.sortedWith(
            compareBy<Entry> { it.name.lowercase(Locale.ROOT) }
                .thenBy { it.folder.lowercase(Locale.ROOT) }.thenBy { it.uri.toString() })
    }

    /** Resolve a SAF document to the corresponding indexed media item, when supported. */
    private fun indexedUri(context: Context, uri: Uri): Uri? = try {
        if (uri.authority == MediaStore.AUTHORITY) uri else MediaStore.getMediaUri(context, uri)
    } catch (_: Exception) { null }

    private data class MediaIdentity(val volume: String, val id: Long)
    private fun identity(uri: Uri): MediaIdentity? = try {
        if (uri.authority != MediaStore.AUTHORITY) null
        else MediaIdentity(MediaStore.getVolumeName(uri), ContentUris.parseId(uri))
    } catch (_: Exception) { null }

    /** Exact file URI or the same indexed row, including merged external-volume aliases. */
    fun sameFile(context: Context, previous: Uri, current: Uri): Boolean {
        if (previous == current) return true
        val a = indexedUri(context, previous)?.let(::identity) ?: return false
        val b = indexedUri(context, current)?.let(::identity) ?: return false
        return a.id == b.id && (a.volume == b.volume ||
            a.volume == MediaStore.VOLUME_EXTERNAL || b.volume == MediaStore.VOLUME_EXTERNAL)
    }

    /** Full unfiltered snapshot; one SAF resolution per saved file, not per library entry. */
    fun membership(context: Context, entries: List<Entry>): (Uri) -> Boolean {
        val exact = entries.mapTo(hashSetOf()) { it.uri }
        val ids = exact.mapNotNull(::identity).toHashSet()
        val rowIds = ids.mapTo(hashSetOf()) { it.id }
        return { uri ->
            uri in exact || indexedUri(context, uri)?.let(::identity)?.let { id ->
                id in ids || (id.volume == MediaStore.VOLUME_EXTERNAL && id.id in rowIds) ||
                    MediaIdentity(MediaStore.VOLUME_EXTERNAL, id.id) in ids
            } == true
        }
    }
}

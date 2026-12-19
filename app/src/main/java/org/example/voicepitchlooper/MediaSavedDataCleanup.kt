package org.example.voicepitchlooper

import android.content.SharedPreferences
import android.net.Uri

/** The selection list is unfiltered; only volumes fully scanned with full access are eligible. */
internal class StaffGameBgmScan(val entries: List<StaffGameBgmFile>, private val completeVolumes: Set<String>) {
    val presentKeys = entries.mapTo(hashSetOf()) { it.key }

    fun missingKeys(keys: Set<String>): Set<String> = keys.filterTo(linkedSetOf()) { key ->
        val parts = key.split('/')
        parts.size == 3 && parts[2].isNotEmpty() &&
            Uri.decode(parts[0]) in completeVolumes && key !in presentKeys
    }
}

/** Delete only records that still exist; report names only after a successful commit. */
internal fun removeSavedMediaPreferences(prefs: SharedPreferences, keys: Set<String>): Set<String> {
    val existing = keys.filterTo(linkedSetOf()) { prefs.contains(it) }
    if (existing.isEmpty()) return emptySet()
    val editor = prefs.edit()
    existing.forEach { editor.remove(it) }
    check(editor.commit()) { "Media saved data deletion failed" }
    return existing
}

internal fun savedMediaDisplayName(key: String): String = Uri.decode(key.substringAfterLast('/')) ?: key.substringAfterLast('/')

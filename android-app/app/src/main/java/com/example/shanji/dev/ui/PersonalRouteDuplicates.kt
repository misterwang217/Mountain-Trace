package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow

/** Same original file bytes, regardless of saved name, provenance or local revision. */
internal fun matchingPersonalRouteCopies(
    rows: List<PersonalRouteRow>,
    bytes: ByteArray,
    excludingId: String? = null,
): List<PersonalRouteRow> = rows.filter {
    it.id != excludingId && it.gpxBytes.contentEquals(bytes)
}

/** Read-only identification: no merging or removal of independently saved routes. */
internal fun duplicatePersonalRouteIds(rows: List<PersonalRouteRow>): Set<String> {
    val duplicates = mutableSetOf<String>()
    rows.groupBy { it.gpxBytes.size to it.gpxBytes.contentHashCode() }.values.forEach { group ->
        if (group.size < 2) return@forEach
        // Equal files need one representative comparison each, rather than every pair.
        val contents = mutableListOf<Pair<PersonalRouteRow, MutableSet<String>>>()
        group.forEach { route ->
            val sameContent = contents.firstOrNull { (representative, _) ->
                representative.gpxBytes.contentEquals(route.gpxBytes)
            }
            if (sameContent == null) contents += route to linkedSetOf(route.id)
            else sameContent.second += route.id
        }
        contents.forEach { (_, ids) -> if (ids.size > 1) duplicates += ids }

    }
    return duplicates
}

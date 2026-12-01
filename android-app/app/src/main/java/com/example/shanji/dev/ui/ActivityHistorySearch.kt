package com.example.shanji.dev.ui

/** Literal, case-insensitive search of saved metadata; never reads GPX or editor drafts. */
internal fun historySearchMatches(query: String, vararg fields: String?): Boolean {
    val needle = query.trim()
    return needle.isEmpty() || fields.any { it?.contains(needle, ignoreCase = true) == true }
}

/** Bounded context around a note hit. Original saved text is never changed. */
internal fun historyNotesExcerpt(notes: String?, query: String): String? {
    val needle = query.trim()
    if (notes == null || needle.isEmpty()) return null
    val hit = notes.indexOf(needle, ignoreCase = true)
    if (hit < 0) return null
    var start = maxOf(0, hit - 24)
    if (start > 0 && notes[start].isLowSurrogate() && notes[start - 1].isHighSurrogate()) start--
    var end = minOf(notes.length, start + 120)
    if (end < notes.length && notes[end - 1].isHighSurrogate() && notes[end].isLowSurrogate()) end--
    val text = buildString {
        var pendingSpace = false
        for (ch in notes.substring(start, end)) {
            if (Character.isWhitespace(ch) || Character.isSpaceChar(ch)) pendingSpace = true
            else {
                if (pendingSpace && isNotEmpty()) append(' ')
                append(ch)
                pendingSpace = false
            }
        }
    }
    return (if (start > 0) "…" else "") + text + (if (end < notes.length) "…" else "")
}

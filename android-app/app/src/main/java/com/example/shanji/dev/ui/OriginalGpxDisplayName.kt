package com.example.shanji.dev.ui

import java.time.LocalDate

/** A suggested external filename from saved metadata, never a private asset path. */
internal fun originalGpxDisplayName(title: String?, originalName: String?, dateLocal: String): String {
    val prefix = dateLocal.takeIf {
        it.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")) && runCatching { LocalDate.parse(it) }.isSuccess
    } ?: "shanji"
    val originalLeaf = originalName?.substringAfterLast('/')?.substringAfterLast('\\')
    var stem = title?.trim()?.takeIf { it.isNotEmpty() } ?: originalLeaf?.trim().orEmpty()
    while (stem.endsWith(".gpx", ignoreCase = true)) stem = stem.dropLast(4).trim()
    stem = stem.map { ch ->
        if (Character.isISOControl(ch) || ch in "\\/:*?\"<>|" || ch in "\u061c\u200e\u200f" || ch in '\u202a'..'\u202e' ||
            ch in '\u2066'..'\u2069') '_' else ch
    }.joinToString("").trim(' ', '.')
    if (stem.isEmpty()) stem = "徒步活动"
    // 60 UTF-16 units keep even Chinese filenames below common 255-byte UTF-8 limits.
    var end = minOf(stem.length, 60)
    if (end < stem.length && stem[end - 1].isHighSurrogate() && stem[end].isLowSurrogate()) end--
    return "$prefix-${stem.substring(0, end).trimEnd(' ', '.')}.gpx"
}

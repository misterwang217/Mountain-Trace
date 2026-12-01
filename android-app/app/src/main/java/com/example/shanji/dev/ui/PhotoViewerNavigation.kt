package com.example.shanji.dev.ui

internal data class PhotoViewerPosition(
    val number: Int,
    val total: Int,
    val previousId: String?,
    val nextId: String?,
)

/** Uses the saved activity order; never wraps, sorts, or writes photo metadata. */
internal fun photoViewerPosition(photoIds: List<String>, currentId: String): PhotoViewerPosition? {
    if (photoIds.distinct().size != photoIds.size) return null
    val index = photoIds.indexOf(currentId)
    if (index < 0) return null
    return PhotoViewerPosition(index + 1, photoIds.size, photoIds.getOrNull(index - 1), photoIds.getOrNull(index + 1))
}

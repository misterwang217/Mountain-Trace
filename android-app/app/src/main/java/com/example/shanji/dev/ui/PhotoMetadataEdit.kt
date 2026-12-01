package com.example.shanji.dev.ui

internal const val PHOTO_CAPTION_LIMIT = 500

internal fun normalizedPhotoCaption(value: String): String? = value.takeUnless { it.isBlank() }

internal enum class PhotoCaptionCloseAction { BLOCK, CONFIRM_DISCARD, CLOSE }

internal fun photoCaptionCloseAction(busy: Boolean, draft: String, savedCaption: String?): PhotoCaptionCloseAction =
    when {
        busy -> PhotoCaptionCloseAction.BLOCK
        normalizedPhotoCaption(draft) != savedCaption -> PhotoCaptionCloseAction.CONFIRM_DISCARD
        else -> PhotoCaptionCloseAction.CLOSE
    }

internal fun photoMetadataEditAllowed(state: ImportScreenState, activityId: String): Boolean =
    !state.busy && !state.loading && !state.loadingPhotos && !state.photoLoadFailed && state.selectedId == activityId

/** Returns a new full order; invalid or boundary moves are not writes. */
internal fun movedPhotoOrder(order: List<String>, photoId: String, direction: Int): List<String>? {
    if (direction != -1 && direction != 1 || order.distinct().size != order.size) return null
    val index = order.indexOf(photoId)
    val target = index + direction
    if (index < 0 || target !in order.indices) return null
    return order.toMutableList().also { it[index] = order[target]; it[target] = photoId }
}

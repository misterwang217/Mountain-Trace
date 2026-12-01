package com.example.shanji.dev.data

sealed interface PhotoDeletionResult {
    data class Deleted(val photoId: String, val cleanupPending: Boolean) : PhotoDeletionResult
    data object ActivityNotFound : PhotoDeletionResult
    data object PhotoNotFound : PhotoDeletionResult
    data object PhotoChanged : PhotoDeletionResult
}

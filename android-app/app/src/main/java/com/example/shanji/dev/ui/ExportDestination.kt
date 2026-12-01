package com.example.shanji.dev.ui

import android.net.Uri

/** System document destinations must not write back into our private GPX provider. */
internal fun isSafeExportDestination(uri: Uri, applicationId: String): Boolean {
    if (uri.scheme != "content") return false
    val authority = uri.authority?.substringAfterLast('@') ?: return false
    return authority.isNotBlank() && authority != "$applicationId.gpxshare"
}

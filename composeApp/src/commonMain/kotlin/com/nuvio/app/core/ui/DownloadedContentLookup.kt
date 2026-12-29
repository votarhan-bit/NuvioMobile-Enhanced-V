package com.nuvio.app.core.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf

@Immutable
class DownloadedContentLookup(
    private val downloadedIds: Set<String> = emptySet(),
) {
    fun contains(id: String?): Boolean {
        val normalized = id?.trim().orEmpty()
        return normalized.isNotEmpty() && normalized in downloadedIds
    }

    companion object {
        val NONE = DownloadedContentLookup()
    }
}

val LocalDownloadedContentLookup = compositionLocalOf { DownloadedContentLookup.NONE }

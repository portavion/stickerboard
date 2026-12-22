package com.portavion.stickerboard

import android.content.ClipDescription
import android.net.Uri
import androidx.core.content.FileProvider

/**
 * Serves sticker files to chat apps via [FileProvider], reporting WhatsApp's private
 * `image/webp.wasticker` MIME type and non-null [getStreamTypes] for apps that probe streams.
 */
class StickerFileProvider : FileProvider() {
    override fun getType(uri: Uri): String? {
        val ext = uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase().orEmpty()
        return when (ext) {
            "wasticker" -> MIME_WASTICKER
            "webp" -> MIME_WEBP
            "png" -> MIME_PNG
            "gif" -> MIME_GIF
            "jpg", "jpeg" -> MIME_JPEG
            else -> super.getType(uri)
        }
    }

    override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String> {
        val type = getType(uri) ?: return emptyArray()
        return if (ClipDescription.compareMimeTypes(type, mimeTypeFilter)) arrayOf(type) else emptyArray()
    }
}

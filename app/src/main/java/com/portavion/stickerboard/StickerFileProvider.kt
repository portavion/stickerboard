package com.portavion.stickerboard

import android.content.ClipDescription
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Serves sticker files to chat apps via [FileProvider], reporting WhatsApp's private
 * `image/webp.wasticker` MIME type, non-null [getStreamTypes] for apps that probe streams, and
 * optional dual-open routing so Messenger's non-E2EE photo path receives transparent GIF89a on its
 * single read while its E2EE sticker converter receives full-quality VP8X WebP on subsequent reads.
 */
class StickerFileProvider : FileProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val token = if (mode == "r") uri.getQueryParameter(ALTERNATE_PARAM) else null
        val entry = token?.let { synchronized(alternates) { alternates[it] } }
        if (entry != null) {
            val openIndex = entry.opens.getAndIncrement()
            val target = if (openIndex == 0) entry.primaryFile else entry.secondaryFile
            if (target.isFile) {
                Log.d("stickerboard", "openFile dual#$openIndex -> ${target.name}")
                return ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY)
            }
        }
        return super.openFile(uri, mode)
    }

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

    private data class AlternateEntry(
        val primaryFile: File,
        val secondaryFile: File,
        val opens: AtomicInteger = AtomicInteger(0),
    )

    companion object {
        private const val ALTERNATE_PARAM = "sb_alt"
        private const val MAX_ALTERNATES = 16
        private val nextToken = AtomicLong(1L)
        private val alternates = object : LinkedHashMap<String, AlternateEntry>(MAX_ALTERNATES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AlternateEntry>?): Boolean =
                size > MAX_ALTERNATES
        }

        /**
         * Registers a per-send dual-file route on [primaryUri]: the first read serves
         * [primaryFile] and subsequent reads serve [secondaryFile].
         */
        fun registerAlternate(primaryUri: Uri, primaryFile: File, secondaryFile: File): Uri {
            val token = nextToken.getAndIncrement().toString()
            synchronized(alternates) {
                alternates[token] = AlternateEntry(primaryFile, secondaryFile)
            }
            return primaryUri.buildUpon().appendQueryParameter(ALTERNATE_PARAM, token).build()
        }
    }
}

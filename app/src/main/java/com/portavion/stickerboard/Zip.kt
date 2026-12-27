package com.portavion.stickerboard

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Writes every requested file relative to [root], propagating any read or write failure. */
internal fun zipFiles(root: File, files: List<File>, out: OutputStream) {
    ZipOutputStream(out).apply { setLevel(Deflater.NO_COMPRESSION) }.use { zip ->
        for (file in files) {
            file.inputStream().use { input ->
                val entry = ZipEntry(file.relativeTo(root).invariantSeparatorsPath)
                entry.time = file.lastModified()
                zip.putNextEntry(entry)
                input.copyTo(zip)
                zip.closeEntry()
            }
        }
    }
}

/** Extracts files under [dir], ignoring entries that would escape it. */
internal fun unzipInto(zip: InputStream, dir: File) {
    dir.mkdirs()
    val canonicalDir = dir.canonicalFile
    ZipInputStream(zip).use { zin ->
        while (true) {
            val entry = zin.nextEntry ?: break
            if (entry.isDirectory) continue
            val dest = File(dir, entry.name).canonicalFile
            if (!dest.path.startsWith(canonicalDir.path + File.separator)) continue
            dest.parentFile?.mkdirs()
            dest.outputStream().use { zin.copyTo(it) }
            if (entry.time >= 0) dest.setLastModified(entry.time)
            zin.closeEntry()
        }
    }
}

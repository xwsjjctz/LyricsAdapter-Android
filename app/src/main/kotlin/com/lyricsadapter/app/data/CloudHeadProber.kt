package com.lyricsadapter.app.data

import android.util.Log
import com.lyricsadapter.audiotags.AudioTags
import com.lyricsadapter.audiotags.TagException
import com.lyricsadapter.audiotags.readTagsFromPath
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** How much of a song is read for its tags; the second size covers large embedded covers. */
private val HEAD_SIZES = listOf(512L * 1024, 4L * 1024 * 1024)

/**
 * Reads a cloud song's tags the way desktop does for files its metadata does not
 * describe: fetch the start of the file, lay it out in a sparse file of the
 * song's full size (so formats that estimate a duration from the file size still
 * get it right) and let the Rust tag library read it. The bytes come through a
 * callback — a WebDAV range request or a Drive one — so both clouds share the
 * same reading, cover and embedded-lyrics quality.
 */
class CloudHeadProber(private val scratchDirectory: File) {
    /** The song's tags, or null when they cannot be read; a larger head is tried when a tag is cut off. */
    suspend fun probe(name: String, size: Long, fetch: suspend (start: Long, endInclusive: Long) -> ByteArray): AudioTags? {
        if (size <= 0) return null
        for (limit in HEAD_SIZES) {
            val end = minOf(size, limit) - 1
            if (end < 0) return null
            val bytes = try {
                fetch(0, end)
            } catch (error: IOException) {
                Log.w(TAG, "Could not read the start of $name", error)
                return null
            }
            scratchDirectory.mkdirs()
            val scratch = File.createTempFile("head", "." + name.substringAfterLast('.', "bin"), scratchDirectory)
            try {
                RandomAccessFile(scratch, "rw").use { file ->
                    file.setLength(maxOf(size, bytes.size.toLong()))
                    file.write(bytes)
                }
                return readTagsFromPath(scratch.path)
            } catch (error: TagException) {
                // Cut off inside a big cover or tag; try a larger piece unless the whole file was read.
                if (end + 1 >= size) return null
            } catch (error: IOException) {
                Log.w(TAG, "Could not lay out the head of $name", error)
                return null
            } finally {
                scratch.delete()
            }
        }
        return null
    }

    private companion object {
        const val TAG = "CloudHeadProber"
    }
}

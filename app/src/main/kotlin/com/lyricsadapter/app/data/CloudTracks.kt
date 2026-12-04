package com.lyricsadapter.app.data

import com.lyricsadapter.audiotags.AudioTags
import com.lyricsadapter.gdrive.isDriveFileId
import com.lyricsadapter.library.Track
import com.lyricsadapter.lyrics.WordLyricsFormat
import com.lyricsadapter.webdav.ManifestEntry
import com.lyricsadapter.webdav.WebDavFile
import org.json.JSONObject
import java.io.File
import com.lyricsadapter.audiotags.WordLyricsFormat as TagWordLyricsFormat

/** Where the cloud list stands. */
sealed interface CloudStatus {
    data object NotConnected : CloudStatus
    data object Idle : CloudStatus
    data object Loading : CloudStatus
    data class Failed(val message: String) : CloudStatus
}

/** The two clouds the cloud slot shows, each with its own cache, covers and health. */
enum class CloudSource { WebDav, GDrive }

private const val WEBDAV_PREFIX = "webdav:"
private const val GDRIVE_PREFIX = "gdrive:"

/** A WebDAV track's id is its library path behind a prefix, so it never collides with a document URI. */
fun cloudTrackId(path: String) = WEBDAV_PREFIX + path
fun cloudPathOf(trackId: String): String? = trackId.takeIf { it.startsWith(WEBDAV_PREFIX) }?.removePrefix(WEBDAV_PREFIX)

/** A Google Drive track's id is its file id behind its own prefix, so the two clouds never collide either. */
fun gdriveTrackId(fileId: String) = GDRIVE_PREFIX + fileId
/** A Drive track's file id, only when it is a well-formed Drive id (URL-safe), so no other path can be built from it. */
fun gdriveFileIdOf(trackId: String): String? =
    trackId.takeIf { it.startsWith(GDRIVE_PREFIX) }?.removePrefix(GDRIVE_PREFIX)?.takeIf(::isDriveFileId)

/**
 * A song in one of the cloud libraries. [path] is a WebDAV path or, for Drive, the
 * file id; the id the player and the lists use is built from [source] and [path].
 */
data class CloudTrack(
    val path: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val durationMs: Long,
    val size: Long,
    val lastModified: String,
    val coverPath: String?,
    val lyrics: String?,
    val wordLyrics: String? = null,
    val wordLyricsFormat: WordLyricsFormat? = null,
    /** The file's own tags were read (or could not be), so they are not read again. */
    val probed: Boolean = false,
    val source: CloudSource = CloudSource.WebDav,
    /** Drive's fingerprint of the file, when the song came from there. */
    val md5Checksum: String? = null,
    /** The `.lrc` beside a Drive song, whose id is part of that fingerprint. */
    val lrcFileId: String? = null,
    /** The cloud file's own display name, part of the fingerprint so a renamed file refreshes its title. */
    val sourceName: String? = null,
) {
    val trackId: String get() = when (source) {
        CloudSource.WebDav -> cloudTrackId(path)
        CloudSource.GDrive -> gdriveTrackId(path)
    }

    /** Fills in what the file's tags hold, keeping what is already known. */
    fun withTags(tags: AudioTags?, covers: CoverStore): CloudTrack {
        if (tags == null) return copy(probed = true)
        return copy(
            title = tags.title?.takeIf(String::isNotBlank) ?: title,
            artist = tags.artist?.takeIf(String::isNotBlank) ?: artist,
            album = tags.album?.takeIf(String::isNotBlank) ?: album,
            durationMs = tags.durationMs.takeIf { it > 0 } ?: durationMs,
            coverPath = coverPath ?: tags.cover?.let { covers.save(it.mimeType, it.data) },
            lyrics = lyrics ?: tags.lyrics?.takeIf(String::isNotBlank),
            wordLyrics = wordLyrics ?: tags.wordLyrics?.text,
            wordLyricsFormat = wordLyricsFormat ?: tags.wordLyrics?.format?.let { if (it == TagWordLyricsFormat.YRC) WordLyricsFormat.YRC else WordLyricsFormat.QRC },
            probed = true,
        )
    }

    fun toTrack() = Track(
        id = trackId,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        coverPath = coverPath,
        lyrics = lyrics,
        wordLyrics = wordLyrics,
        wordLyricsFormat = wordLyricsFormat,
        addedAtMs = 0,
    )

    fun toJson(): JSONObject = JSONObject()
        .put("path", path).put("title", title).put("artist", artist).put("album", album)
        .put("durationMs", durationMs).put("size", size).put("lastModified", lastModified)
        .put("coverPath", coverPath).put("lyrics", lyrics)
        .put("wordLyrics", wordLyrics).put("wordLyricsFormat", wordLyricsFormat?.name).put("probed", probed)
        .put("source", source.name).put("md5Checksum", md5Checksum).put("lrcFileId", lrcFileId).put("sourceName", sourceName)

    companion object {
        /** A track the WebDAV manifest describes, or that an earlier read knew and the file has not changed since. */
        fun from(file: WebDavFile, entry: ManifestEntry?, known: CloudTrack?) = CloudTrack(
            path = file.path,
            title = entry?.title?.takeIf(String::isNotBlank) ?: known?.title ?: file.name.substringBeforeLast('.'),
            artist = entry?.artist?.takeIf(String::isNotBlank) ?: known?.artist,
            album = entry?.album?.takeIf(String::isNotBlank) ?: known?.album,
            durationMs = entry?.let { (it.duration * 1000).toLong() } ?: known?.durationMs ?: 0,
            size = file.size,
            lastModified = file.lastModified,
            coverPath = known?.coverPath,
            lyrics = known?.lyrics,
            wordLyrics = known?.wordLyrics,
            wordLyricsFormat = known?.wordLyricsFormat,
            // A manifest entry already describes the song; otherwise keep what an earlier read found.
            probed = entry != null || known?.probed == true,
            source = CloudSource.WebDav,
        )

        fun fromJson(json: JSONObject) = CloudTrack(
            path = json.getString("path"),
            title = json.getString("title"),
            artist = json.optStringOrNull("artist"),
            album = json.optStringOrNull("album"),
            durationMs = json.optLong("durationMs"),
            size = json.optLong("size"),
            lastModified = json.optString("lastModified"),
            coverPath = json.optStringOrNull("coverPath")?.takeIf { File(it).exists() },
            lyrics = json.optStringOrNull("lyrics"),
            wordLyrics = json.optStringOrNull("wordLyrics"),
            wordLyricsFormat = json.optStringOrNull("wordLyricsFormat")?.let { name -> WordLyricsFormat.entries.firstOrNull { it.name == name } },
            probed = json.optBoolean("probed"),
            source = json.optStringOrNull("source")?.let { name -> CloudSource.entries.firstOrNull { it.name == name } } ?: CloudSource.WebDav,
            md5Checksum = json.optStringOrNull("md5Checksum"),
            lrcFileId = json.optStringOrNull("lrcFileId"),
            sourceName = json.optStringOrNull("sourceName"),
        )

        internal fun JSONObject.optStringOrNull(name: String): String? = if (isNull(name)) null else optString(name).ifEmpty { null }
    }
}

/** A cloud list, cached as one JSON file that says which server (or account) it belongs to. */
internal object CloudCache {
    fun read(file: File, owner: String, value: String): List<CloudTrack> = try {
        val root = JSONObject(file.readText())
        if (root.optString(owner) != value) emptyList() else {
            val list = root.getJSONArray("tracks")
            (0 until list.length()).map { CloudTrack.fromJson(list.getJSONObject(it)) }
        }
    } catch (_: java.io.IOException) {
        emptyList()
    } catch (_: org.json.JSONException) {
        emptyList()
    }

    fun write(file: File, owner: String, value: String, tracks: List<CloudTrack>) {
        val root = JSONObject()
            .put(owner, value)
            .put("tracks", org.json.JSONArray(tracks.map(CloudTrack::toJson)))
        val partial = File(file.path + ".part")
        partial.writeText(root.toString())
        partial.renameTo(file)
    }
}

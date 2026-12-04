package com.lyricsadapter.gdrive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Where Drive's REST API answers. */
internal const val FILES_ENDPOINT = "https://www.googleapis.com/drive/v3/files"

/** Drive's own mime types for the things a music root holds. */
internal const val FOLDER_MIME = "application/vnd.google-apps.folder"
internal const val SHORTCUT_MIME = "application/vnd.google-apps.shortcut"

/** My Drive's root, which every scan starts at unless the user picked a folder. */
const val DRIVE_ROOT_ID = "root"

/** The fields every listing asks for: enough to name a song, fingerprint it and follow a shortcut. */
private const val FILE_FIELDS = "files(id,name,mimeType,size,modifiedTime,md5Checksum,shortcutDetails)"

/** How many pages one listing may take before Drive is assumed to be looping. */
internal const val MAX_PAGES = 100

/** How many folders one scan may walk, so a huge drive cannot hold the sync for ever. */
const val MAX_FOLDERS = 500

/** The most one ranged read returns, so an upstream that ignores `Range` cannot fill the heap. */
private const val MAX_RANGE_BYTES = 8L * 1024 * 1024

/** The most a `.lrc` may hold. */
internal const val MAX_TEXT_BYTES = 2 * 1024 * 1024

/** The most a listing's JSON may hold. */
private const val MAX_JSON_BYTES = 16L * 1024 * 1024

/** What Google's 403 body says when it is a limit rather than a permission problem. */
private val RATE_LIMIT_REASONS = setOf("rateLimitExceeded", "userRateLimitExceeded", "sharingRateLimitExceeded")

/** The extensions the scan treats as songs (a mime type of `application/octet-stream` still counts). */
private val AUDIO_EXTENSIONS = setOf("flac", "mp3", "m4a", "aac", "wav", "ogg", "opus", "wma", "ape", "alac")

/** The address of a song's bytes, which playback and ranged reads both use. Drive ids are URL-safe. */
fun driveMediaUrl(fileId: String): String = "$FILES_ENDPOINT/$fileId?alt=media"

/**
 * One entry of a listing. For a shortcut, [id] is the shortcut's own id and
 * [shortcutTargetId] is what it points at: [followShortcut] turns it into the
 * file every later read has to use.
 */
data class DriveFile(
    val id: String,
    val name: String,
    val mimeType: String?,
    val size: Long = 0,
    val modifiedTime: String? = null,
    val md5Checksum: String? = null,
    val shortcutTargetId: String? = null,
    val shortcutTargetMimeType: String? = null,
) {
    val isFolder: Boolean get() = mimeType == FOLDER_MIME

    val isShortcut: Boolean get() = mimeType == SHORTCUT_MIME

    val isLrc: Boolean get() = name.endsWith(".lrc", ignoreCase = true)

    val isAudio: Boolean
        get() = !isFolder && !isShortcut && (mimeType?.startsWith("audio/") == true || extension() in AUDIO_EXTENSIONS)

    /** The name without its extension, which a `.lrc` beside it shares. */
    fun stem(): String = name.substringBeforeLast('.').lowercase()

    private fun extension(): String = name.substringAfterLast('.', "").lowercase()
}

/** An audio file with the `.lrc` that sits beside it, when the folder has one. */
data class GDriveSong(val file: DriveFile, val lrc: DriveFile?)

/**
 * What one scan of a music root found. [truncated] is set when the folder limit
 * was reached with folders still to walk, so the list must never be taken as the
 * whole library.
 */
data class GDriveScanResult(val songs: List<GDriveSong>, val foldersScanned: Int, val truncated: Boolean)

/**
 * Drive's REST API, as far as the cloud slot needs it: list folders, walk a music
 * root for songs and their `.lrc` sidecars, read a byte range for a tag probe and
 * read a lyric file. Every call carries the access token the account hands out and
 * follows Google's guidance for limits: 429, the 5xx family and the rate-limit 403
 * are retried with a bounded, cancellable backoff that respects `Retry-After`,
 * while a permission 403 fails at once.
 */
class DriveApi(
    http: OkHttpClient = OkHttpClient(),
    private val filesEndpoint: String = FILES_ENDPOINT,
    private val retryDelays: List<Duration> = DEFAULT_RETRY_DELAYS,
) {
    private val http = http
    private val endpoint = filesEndpoint.trimEnd('/')

    /** The first [pageSize] entries of My Drive's root, the read that proves the token and the scope. */
    suspend fun listRootFiles(accessToken: String, pageSize: Int = 5): List<DriveFile> =
        page(accessToken, query = "'$DRIVE_ROOT_ID' in parents and trashed = false", pageSize = pageSize.coerceIn(1, 100), once = true)

    /**
     * The folders directly in [parentId] (My Drive's root by default), including
     * the shortcuts that point at a folder: a shortcut is followed to its target,
     * and a target listed twice is listed once.
     */
    suspend fun listFolders(accessToken: String, parentId: String = DRIVE_ROOT_ID): List<DriveFile> {
        val query = "'${parentId.escape()}' in parents and trashed = false and " +
            "(mimeType = '$FOLDER_MIME' or mimeType = '$SHORTCUT_MIME')"
        return page(accessToken, query)
            .mapNotNull { it.asFolder() }
            .distinctBy(DriveFile::id)
    }

    /**
     * Walks [folderId] breadth first for songs, matching each with the `.lrc` of
     * the same name in the same folder. Stops after [maxFolders] folders, and says
     * so with `truncated` when it stopped with folders still to walk.
     */
    suspend fun scanAudioFiles(accessToken: String, folderId: String = DRIVE_ROOT_ID, maxFolders: Int = MAX_FOLDERS): GDriveScanResult {
        require(maxFolders > 0) { "maxFolders must be positive" }
        val queue = ArrayDeque(listOf(folderId))
        val visited = HashSet<String>()
        val songs = ArrayList<GDriveSong>()
        while (queue.isNotEmpty() && visited.size < maxFolders) {
            val id = queue.removeFirst()
            if (!visited.add(id)) continue
            val entries = page(accessToken, "'${id.escape()}' in parents and trashed = false")
            val lyrics = HashMap<String, MutableList<DriveFile>>()
            val audio = ArrayList<DriveFile>()
            for (entry in entries) {
                val file = entry.followShortcut()
                when {
                    file.isFolder -> if (file.id !in visited) queue.addLast(file.id)
                    file.isLrc -> lyrics.getOrPut(file.stem()) { mutableListOf() }.add(file)
                    file.isAudio -> audio.add(file)
                }
            }
            audio.sortedBy { it.name.lowercase() }.forEach { song -> songs.add(GDriveSong(song, lyrics.beside(song))) }
        }
        return GDriveScanResult(songs, visited.size, truncated = queue.isNotEmpty())
    }

    /**
     * Bytes [start] to [endInclusive] of a song. The request is capped at
     * [MAX_RANGE_BYTES], a `206` is required, and only the requested number of
     * bytes is ever read: an upstream that ignores `Range` cannot fill the heap.
     */
    suspend fun fetchRange(accessToken: String, fileId: String, start: Long, endInclusive: Long): ByteArray {
        require(start >= 0 && endInclusive >= start) { "invalid range $start-$endInclusive" }
        val end = minOf(endInclusive, start + MAX_RANGE_BYTES - 1)
        val wanted = (end - start + 1).toInt()
        val body = get(accessToken, mediaUrl(fileId), range = "bytes=$start-$end", limit = wanted.toLong())
        if (body.code != 206) throw DriveException("Drive ignored the byte range (answered ${body.code})")
        return if (body.bytes.size > wanted) body.bytes.copyOf(wanted) else body.bytes
    }

    /** A text file such as a `.lrc`, decoded as UTF-8 or, for older Chinese lyric files, as GB18030. */
    suspend fun fetchText(accessToken: String, fileId: String, maxBytes: Int = MAX_TEXT_BYTES): String {
        val body = get(accessToken, mediaUrl(fileId), limit = maxBytes + 1L)
        if (body.readMore || body.bytes.size > maxBytes) throw DriveException("Drive file is larger than ${maxBytes / (1024 * 1024)} MB")
        return decodeText(body.bytes)
    }

    /** One file's bytes, at the endpoint this client was built for (a test points it elsewhere). */
    private fun mediaUrl(fileId: String): HttpUrl = "$endpoint/$fileId?alt=media".toHttpUrl()

    /** Every page of one query, refusing to loop: a repeated page token or a hundred pages is an error, not an end. */
    private suspend fun page(accessToken: String, query: String, pageSize: Int = LIST_PAGE_SIZE, once: Boolean = false): List<DriveFile> {
        val files = ArrayList<DriveFile>()
        val seenTokens = HashSet<String>()
        var token: String? = null
        var pages = 0
        while (true) {
            if (++pages > MAX_PAGES) throw DriveException("Drive listing did not finish after $MAX_PAGES pages")
            val url = endpoint.toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("pageSize", pageSize.toString())
                .addQueryParameter("fields", "nextPageToken,$FILE_FIELDS")
                .apply { token?.let { addQueryParameter("pageToken", it) } }
                .build()
            val body = get(accessToken, url, limit = MAX_JSON_BYTES)
            if (body.readMore) throw DriveException("Drive listing is larger than the app can read")
            val json = runCatching { Json.parseToJsonElement(body.text).jsonObject }.getOrNull()
                ?: throw DriveException("Invalid files.list response")
            val entries = json["files"] as? JsonArray ?: throw DriveException("Invalid files.list response")
            entries.forEach { entry -> (entry as? JsonObject)?.let { files += driveFileFromJson(it) } }
            val next = json.string("nextPageToken")
            if (once || next == null) break
            if (!seenTokens.add(next)) throw DriveException("Drive listing repeated a page token")
            token = next
        }
        return files
    }

    /** One GET with the retrying Google asks for; anything else that is not 2xx becomes a [DriveException]. */
    private suspend fun get(accessToken: String, url: HttpUrl, range: String? = null, limit: Long): Body {
        var attempt = 0
        while (true) {
            val result = withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $accessToken")
                    .apply { if (range != null) header("Range", range) }
                    .get()
                    .build()
                try {
                    http.newCall(request).execute().use { response ->
                        // At most `limit` bytes, never the whole body: an upstream that ignores Range is cut here.
                        val (bytes, more) = readLimited(response.body, limit)
                        Body(response.code, response.headers["Retry-After"], bytes, more)
                    }
                } catch (error: IOException) {
                    throw DriveException(error.message ?: error.javaClass.simpleName, error)
                }
            }
            if (result.code in 200..299) return result
            val error = describeError(result.text)
            val retryable = result.code == 429 || result.code in 500..599 || (result.code == 403 && isRateLimit(result.text))
            if (!retryable || attempt >= retryDelays.size) throw DriveException("Drive request failed: ${result.code}$error")
            val wait = result.retryAfter?.let(::retryAfter) ?: retryDelays[attempt]
            attempt += 1
            delay(wait.inWholeMilliseconds)
        }
    }

    /** Up to [limit] bytes of [body], and whether the body carried more than that. */
    private fun readLimited(body: okhttp3.ResponseBody, limit: Long): Pair<ByteArray, Boolean> {
        val source = body.source()
        val buffer = Buffer()
        var kept = 0L
        while (kept < limit) {
            val chunk = minOf(limit - kept, 64L * 1024)
            val read = try {
                source.read(buffer, chunk)
            } catch (_: java.io.EOFException) {
                -1L
            }
            if (read <= 0) break
            kept += read
        }
        return buffer.readByteArray() to (kept >= limit && !source.exhausted())
    }

    private class Body(val code: Int, val retryAfter: String?, val bytes: ByteArray, val readMore: Boolean) {
        val text: String get() = String(bytes, Charsets.UTF_8)
    }

    private companion object {
        const val LIST_PAGE_SIZE = 1000

        /** The backoff of the cloud sync: short enough that a person waits, long enough that Google stops refusing. */
        val DEFAULT_RETRY_DELAYS: List<Duration> = listOf(400.milliseconds, 1.seconds, 2.seconds)

        /** `Retry-After` is seconds or an HTTP date; a huge one is cut to what a phone should wait. */
        val MAX_RETRY_AFTER: Duration = 10.seconds

        fun retryAfter(header: String): Duration {
            header.trim().toLongOrNull()?.let { seconds -> return seconds.seconds.coerceAtMost(MAX_RETRY_AFTER) }
            val date = runCatching { ZonedDateTime.parse(header.trim(), DateTimeFormatter.RFC_1123_DATE_TIME) }.getOrNull()
                ?: return 1.seconds
            val millis = date.toInstant().toEpochMilli() - System.currentTimeMillis()
            return millis.milliseconds.coerceIn(Duration.ZERO, MAX_RETRY_AFTER)
        }

        fun isRateLimit(body: String): Boolean = RATE_LIMIT_REASONS.any { body.contains(it) } || body.contains("RESOURCE_EXHAUSTED")
    }
}

/** `name.lrc` (or `name.ext.lrc`) belongs to `name.ext`. */
private fun Map<String, MutableList<DriveFile>>.beside(song: DriveFile): DriveFile? =
    this[song.stem()]?.firstOrNull() ?: this[song.name.lowercase()]?.firstOrNull()

/** The file a shortcut points at, with the target's own mime type: a broken shortcut is left as it is and skipped by the scan. */
private fun DriveFile.followShortcut(): DriveFile = if (isShortcut) {
    copy(id = shortcutTargetId ?: id, mimeType = shortcutTargetMimeType, shortcutTargetId = null, shortcutTargetMimeType = null)
} else {
    this
}

/** A folder, whether a real one or a shortcut that points at one. */
private fun DriveFile.asFolder(): DriveFile? = when {
    isFolder -> this
    isShortcut -> shortcutTargetId?.takeIf { shortcutTargetMimeType == FOLDER_MIME }
        ?.let { copy(id = it, mimeType = FOLDER_MIME, shortcutTargetId = null, shortcutTargetMimeType = null) }
    else -> null
}

private fun driveFileFromJson(json: JsonObject): DriveFile {
    val details = json["shortcutDetails"] as? JsonObject
    return DriveFile(
        id = json.string("id") ?: throw DriveException("Invalid files.list response"),
        name = json.string("name").orEmpty(),
        mimeType = json.string("mimeType"),
        size = json.string("size")?.toLongOrNull() ?: 0L,
        modifiedTime = json.string("modifiedTime"),
        md5Checksum = json.string("md5Checksum"),
        shortcutTargetId = details?.string("targetId")?.takeIf(String::isNotEmpty),
        shortcutTargetMimeType = details?.string("targetMimeType"),
    )
}

private fun String.escape(): String = replace("\\", "\\\\").replace("'", "\\'")

/**
 * Lyric files from older Chinese libraries are GB18030; anything that is not
 * valid UTF-8 is read that way rather than shown as question marks.
 */
private fun decodeText(bytes: ByteArray): String {
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return runCatching { decoder.decode(ByteBuffer.wrap(bytes)).toString() }
        .getOrElse { String(bytes, charset("GB18030")) }
}

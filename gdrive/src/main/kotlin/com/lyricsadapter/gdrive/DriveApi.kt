package com.lyricsadapter.gdrive

import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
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
private const val FILE_FIELDS = "files(id,name,mimeType,size,modifiedTime,md5Checksum,trashed,shortcutDetails)"

/** The fields a shortcut's target is described with. */
private const val TARGET_FIELDS = "id,name,mimeType,size,modifiedTime,md5Checksum,trashed"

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

/** A Drive id is URL-safe, and nothing else may become a path segment of a Drive request. */
private val DRIVE_ID = Regex("[A-Za-z0-9_-]+")

/** True for a well-formed Drive file or folder id. */
fun isDriveFileId(id: String): Boolean = DRIVE_ID.matches(id)

/**
 * The address of a song's bytes, which playback and ranged reads both use.
 * Refuses anything that is not a Drive id, so a track id can never become a
 * request path of its own.
 */
fun driveMediaUrl(fileId: String): String {
    require(isDriveFileId(fileId)) { "Not a Drive file id" }
    return "$FILES_ENDPOINT/$fileId?alt=media"
}

/**
 * One entry of a listing. For a shortcut, [id] is the shortcut's own id and
 * [shortcutTargetId] is what it points at; the scan asks Drive for the target's
 * own size and checksum, since the shortcut carries none.
 */
data class DriveFile(
    val id: String,
    val name: String,
    val mimeType: String?,
    val size: Long = 0,
    val modifiedTime: String? = null,
    val md5Checksum: String? = null,
    val trashed: Boolean = false,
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

/** An audio file with the `.lrc` that sits beside it, when the folder has one; [shortcut] marks a song reached through one. */
data class GDriveSong(val file: DriveFile, val lrc: DriveFile?, val shortcut: Boolean = false)

/**
 * What one scan of a music root found. [truncated] is set when the folder limit
 * was reached with folders still to walk, so the list must never be taken as the
 * whole library.
 */
data class GDriveScanResult(val songs: List<GDriveSong>, val foldersScanned: Int, val truncated: Boolean)

/**
 * Drive's REST API, as far as the cloud slot needs it: list folders, walk a music
 * root for songs and their `.lrc` sidecars, describe the target of a shortcut,
 * read a byte range for a tag probe and read a lyric file. Every call carries the
 * access token the account hands out and follows Google's guidance for limits:
 * 429, the 5xx family and the rate-limit 403 are retried with a bounded,
 * cancellable backoff that respects `Retry-After`, while a permission 403 fails at
 * once. A cancelled coroutine cancels its request in flight, not only the wait.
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
        require(isDriveFileId(parentId)) { "Not a Drive folder id" }
        val query = "'${parentId.escape()}' in parents and trashed = false and " +
            "(mimeType = '$FOLDER_MIME' or mimeType = '$SHORTCUT_MIME')"
        return page(accessToken, query)
            .mapNotNull { it.asFolder() }
            .distinctBy(DriveFile::id)
    }

    /**
     * One file's metadata. A shortcut's own entry carries no size or checksum, so
     * the scan asks for its target this way; a target that is gone, unreadable or
     * in the trash reads as null.
     */
    suspend fun fileMetadata(accessToken: String, fileId: String): DriveFile? {
        if (!isDriveFileId(fileId)) return null
        val url = endpoint.toHttpUrl().newBuilder()
            .addPathSegment(fileId)
            .addQueryParameter("fields", TARGET_FIELDS)
            .build()
        val body = get(accessToken, url, limit = MAX_JSON_BYTES, missingIsNull = true) ?: return null
        if (body.readMore) throw DriveException("Drive file is larger than the app can read")
        val json = runCatching { Json.parseToJsonElement(body.text).jsonObject }.getOrNull()
            ?: throw DriveException("Invalid files.get response")
        val file = driveFileFromJson(json)
        return file.takeUnless { it.trashed }
    }

    /**
     * Walks [folderId] breadth first for songs, matching each with the `.lrc` of
     * the same name in the same folder. Stops after [maxFolders] folders, and says
     * so with `truncated` when it stopped with folders still to walk.
     *
     * A folder shortcut is followed through its target id without another request
     * (the listing says it points at a folder); any other shortcut is described by
     * its target's metadata, so a song behind one has a real size, time and md5.
     */
    suspend fun scanAudioFiles(accessToken: String, folderId: String = DRIVE_ROOT_ID, maxFolders: Int = MAX_FOLDERS): GDriveScanResult {
        require(maxFolders > 0) { "maxFolders must be positive" }
        require(isDriveFileId(folderId)) { "Not a Drive folder id" }
        val queue = ArrayDeque(listOf(folderId))
        val visited = HashSet<String>()
        // Folders seen or already waiting: a shortcut back into the tree must not
        // leave an entry in the queue that would look like a truncated scan.
        val planned = HashSet(listOf(folderId))
        val songs = ArrayList<GDriveSong>()
        // One song per file id however many ways the scan reaches it: a shortcut in
        // another folder must not list the same `gdrive:<id>` twice.
        val byTarget = HashMap<String, Int>()
        while (queue.isNotEmpty() && visited.size < maxFolders) {
            val id = queue.removeFirst()
            if (!visited.add(id)) continue
            val entries = page(accessToken, "'${id.escape()}' in parents and trashed = false")
            val lyrics = HashMap<String, MutableList<DriveFile>>()
            val audio = ArrayList<Pair<DriveFile, Boolean>>()
            for (entry in entries) {
                if (entry.isShortcut && entry.shortcutTargetMimeType == FOLDER_MIME) {
                    entry.shortcutTargetId?.let { target -> if (planned.add(target)) queue.addLast(target) }
                    continue
                }
                val throughShortcut = entry.isShortcut
                val file = if (throughShortcut) resolveShortcut(accessToken, entry) ?: continue else entry
                when {
                    file.isFolder -> if (planned.add(file.id)) queue.addLast(file.id)
                    file.isLrc -> lyrics.getOrPut(file.stem()) { mutableListOf() }.add(file)
                    file.isAudio -> audio.add(file to throughShortcut)
                }
            }
            audio.sortedBy { it.first.name.lowercase() }.forEach { (song, throughShortcut) ->
                addSong(songs, byTarget, GDriveSong(song, lyrics.beside(song), shortcut = throughShortcut))
            }
        }
        return GDriveScanResult(songs, visited.size, truncated = queue.isNotEmpty())
    }

    /**
     * Bytes [start] to [endInclusive] of a song. The request is capped at
     * [MAX_RANGE_BYTES], a `206` is required, and only the requested number of
     * bytes is ever read: an upstream that ignores `Range` cannot fill the heap.
     */
    suspend fun fetchRange(accessToken: String, fileId: String, start: Long, endInclusive: Long): ByteArray {
        require(isDriveFileId(fileId)) { "Not a Drive file id" }
        require(start >= 0 && endInclusive >= start) { "invalid range $start-$endInclusive" }
        val end = minOf(endInclusive, start + MAX_RANGE_BYTES - 1)
        val wanted = (end - start + 1).toInt()
        val body = get(accessToken, mediaUrl(fileId), range = "bytes=$start-$end", limit = wanted.toLong())
            ?: throw DriveException("Drive file is gone")
        if (body.code != 206) throw DriveException("Drive ignored the byte range (answered ${body.code})")
        return if (body.bytes.size > wanted) body.bytes.copyOf(wanted) else body.bytes
    }

    /** A text file such as a `.lrc`, decoded as UTF-8 or, for older Chinese lyric files, as GB18030. */
    suspend fun fetchText(accessToken: String, fileId: String, maxBytes: Int = MAX_TEXT_BYTES): String {
        require(isDriveFileId(fileId)) { "Not a Drive file id" }
        val body = get(accessToken, mediaUrl(fileId), limit = maxBytes + 1L) ?: throw DriveException("Drive file is gone")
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
            val body = get(accessToken, url, limit = MAX_JSON_BYTES) ?: throw DriveException("Invalid files.list response")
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

    /**
     * One GET with the retrying Google asks for; anything else that is not 2xx
     * becomes a [DriveException], except a 404 when [missingIsNull] is set (a
     * shortcut's target may be gone). The call runs through a coroutine that
     * cancels the OkHttp call itself, so a cancelled sync stops its traffic too.
     */
    private suspend fun get(accessToken: String, url: HttpUrl, range: String? = null, limit: Long, missingIsNull: Boolean = false): Body? {
        var attempt = 0
        while (true) {
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .apply { if (range != null) header("Range", range) }
                .get()
                .build()
            val result = callAsync(request) { response ->
                // At most `limit` bytes, never the whole body: an upstream that ignores Range is cut here.
                val (bytes, more) = readLimited(response.body, limit)
                Body(response.code, response.headers["Retry-After"], bytes, more)
            }
            if (result.code in 200..299) return result
            if (missingIsNull && result.code == 404) return null
            val error = describeError(result.text)
            val retryable = result.code == 429 || result.code in 500..599 || (result.code == 403 && isRateLimit(result.text))
            if (!retryable || attempt >= retryDelays.size) throw DriveException("Drive request failed: ${result.code}$error")
            val wait = result.retryAfter?.let(::retryAfter) ?: retryDelays[attempt]
            attempt += 1
            delay(wait.inWholeMilliseconds)
        }
    }

    /**
     * Runs [request] on OkHttp's own threads and suspends until it answers, so
     * cancelling the coroutine cancels the call instead of leaving it to time out.
     */
    private suspend fun <T> callAsync(request: Request, read: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (!continuation.isActive) return
                continuation.resumeWithException(DriveException(error.message ?: error.javaClass.simpleName, error))
            }

            override fun onResponse(call: Call, response: Response) {
                val value = try {
                    response.use(read)
                } catch (error: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(DriveException(error.message ?: error.javaClass.simpleName, error))
                    return
                } catch (error: RuntimeException) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                    return
                }
                if (continuation.isActive) continuation.resume(value)
            }
        })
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

/**
 * Adds one song, or folds it into the entry the scan already has for its file id:
 * a real file wins over a shortcut that points at it, two shortcuts keep the
 * first, and an `.lrc` found beside either is kept.
 */
private fun addSong(songs: MutableList<GDriveSong>, byTarget: MutableMap<String, Int>, song: GDriveSong) {
    val index = byTarget[song.file.id]
    if (index == null) {
        byTarget[song.file.id] = songs.size
        songs.add(song)
        return
    }
    val known = songs[index]
    val lrc = known.lrc ?: song.lrc
    songs[index] = when {
        known.shortcut && !song.shortcut -> song.copy(lrc = lrc)
        else -> known.copy(lrc = lrc)
    }
}

/** `name.lrc` (or `name.ext.lrc`) belongs to `name.ext`. */
private fun Map<String, MutableList<DriveFile>>.beside(song: DriveFile): DriveFile? =
    this[song.stem()]?.firstOrNull() ?: this[song.name.lowercase()]?.firstOrNull()

/** A shortcut's target, described as a file: the shortcut's name, the target's size, time and checksum. */
private suspend fun DriveApi.resolveShortcut(accessToken: String, shortcut: DriveFile): DriveFile? {
    val targetId = shortcut.shortcutTargetId ?: return null
    val target = fileMetadata(accessToken, targetId) ?: return null
    return target.copy(name = shortcut.name.ifBlank { target.name })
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
        trashed = json["trashed"]?.toString() == "true",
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

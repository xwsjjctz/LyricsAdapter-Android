package com.lyricsadapter.app.data

import android.util.Log
import com.lyricsadapter.webdav.Chunk
import com.lyricsadapter.webdav.CloudMetadataReader
import com.lyricsadapter.webdav.CloudMetadataWriter
import com.lyricsadapter.webdav.LocalMetadata
import com.lyricsadapter.webdav.ManifestEntry
import com.lyricsadapter.webdav.SyncedLine
import com.lyricsadapter.webdav.WebDavClient
import com.lyricsadapter.webdav.WebDavConfig
import com.lyricsadapter.webdav.WebDavException
import com.lyricsadapter.webdav.WebDavFile
import com.lyricsadapter.webdav.decodeDataUrl
import com.lyricsadapter.webdav.toLrc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.Base64

/** How many chunk files are fetched at once; desktop keeps this low for slow WebDAV hosts. */
private const val CHUNK_CONCURRENCY = 2

/**
 * The WebDAV library, read the way desktop's `useWebDAV` reads it: list the
 * root directory, take titles and durations from `Metadata/_manifest.json`
 * where its fingerprint still matches the file, and fill in covers and
 * lyrics from the manifest's chunks in the background. Files the manifest
 * does not describe get their tags read from the start of the file. The list is
 * cached on the device, so it appears at once on the next start.
 */
class WebDavLibrary(
    private val settings: AppSettings,
    private val health: CloudHealth,
    private val cacheFile: File,
    private val covers: CoverStore,
    private val prober: CloudHeadProber,
    private val scope: CoroutineScope,
) {
    private val state = MutableStateFlow<List<CloudTrack>>(emptyList())
    private val statusState = MutableStateFlow<CloudStatus>(CloudStatus.NotConnected)
    private var job: Job? = null

    val tracks: StateFlow<List<CloudTrack>> = state.asStateFlow()
    val status: StateFlow<CloudStatus> = statusState.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            settings.webDavConfig.collect { config ->
                job?.cancel()
                if (config == null) {
                    state.value = emptyList()
                    statusState.value = CloudStatus.NotConnected
                    cacheFile.delete()
                    covers.deleteExcept(emptySet())
                } else {
                    state.value = readCache(config)
                    statusState.value = CloudStatus.Idle
                }
            }
        }
    }

    /** Lists the server again; a refresh already running is replaced. */
    fun refresh() {
        val config = settings.webDavConfig.value ?: return
        job?.cancel()
        job = scope.launch(Dispatchers.IO) {
            statusState.value = CloudStatus.Loading
            statusState.value = try {
                load(config)
                health.markConnected(CloudSource.WebDav)
                CloudStatus.Idle
            } catch (error: WebDavException) {
                Log.w(TAG, "Could not load the cloud library", error)
                health.markUnreachable(CloudSource.WebDav)
                CloudStatus.Failed(error.message.orEmpty())
            }
        }
    }

    /** Drops what was read from this server; its credentials and its files stay. */
    fun clearCache() {
        job?.cancel()
        state.value = emptyList()
        statusState.value = CloudStatus.NotConnected
        cacheFile.delete()
        covers.deleteExcept(emptySet())
    }

    private suspend fun load(config: WebDavConfig) {
        val client = WebDavClient(config)
        val reader = CloudMetadataReader(client)
        val files = client.list("/").filterNot(WebDavFile::isDirectory)
        val manifest = reader.manifest()
        val previous = state.value.associateBy(CloudTrack::path)
        val listed = files.map { file ->
            val entry = manifest?.entries?.get(file.path)?.takeIf { it.matches(file) }
            val known = previous[file.path]?.takeIf { it.size == file.size && it.lastModified == file.lastModified }
            CloudTrack.from(file, entry, known)
        }
        state.value = listed
        writeCache(config, listed)
        if (manifest != null) fillDetails(reader, manifest.entries, config)
        val read = readHeads(client, config)
        if (read.isNotEmpty() && writesMetadata(config)) shareMetadata(client, read, files.mapTo(HashSet(), WebDavFile::path))
        covers.deleteExcept(state.value.mapNotNullTo(HashSet()) { it.coverPath })
    }

    /** Fetches the chunks that hold covers or lyrics not loaded yet, publishing after each one. */
    private suspend fun fillDetails(reader: CloudMetadataReader, entries: Map<String, ManifestEntry>, config: WebDavConfig) {
        val wanted = state.value.filter { track ->
            val entry = entries[track.path] ?: return@filter false
            (entry.hasCover && track.coverPath == null) || ((entry.hasLyrics || entry.hasSyncedLyrics) && track.lyrics == null)
        }
        val chunkIds = wanted.mapNotNullTo(LinkedHashSet()) { entries[it.path]?.chunkId?.takeIf(String::isNotEmpty) }
        val gate = Semaphore(CHUNK_CONCURRENCY)
        coroutineScope {
            chunkIds.map { chunkId ->
                async {
                    val chunk = gate.withPermit { reader.chunk(chunkId) } ?: return@async
                    apply(chunk)
                }
            }.awaitAll()
        }
        writeCache(config, state.value)
    }

    /** Reads the tags from the start of the songs the manifest does not describe. */
    private suspend fun readHeads(client: WebDavClient, config: WebDavConfig): Set<String> {
        val pending = state.value.filter { !it.probed && it.durationMs == 0L }
        if (pending.isEmpty()) return emptySet()
        val gate = Semaphore(CHUNK_CONCURRENCY)
        coroutineScope {
            pending.map { track ->
                async {
                    val tags = gate.withPermit {
                        prober.probe(track.path.substringAfterLast('/'), track.size) { start, end -> client.fetchRange(track.path, start, end) }
                    }
                    update(track.path) { it.withTags(tags, covers) }
                }
            }.awaitAll()
        }
        writeCache(config, state.value)
        return pending.mapTo(HashSet(), CloudTrack::path)
    }

    /**
     * Shares what the file heads told us through the metadata folder, so other
     * devices list these songs without reading them again. Desktop writes the
     * folder only on 123pan (`providerConfig.ts`; generic WebDAV is read-only),
     * and so does Android. A failed write leaves the library as it is.
     */
    private suspend fun shareMetadata(client: WebDavClient, paths: Set<String>, listed: Set<String>) {
        val songs = state.value.filter { it.path in paths && it.durationMs > 0 }.map { track ->
            val synced = track.toTrack().parsedLyrics().lines.map { SyncedLine(it.startMs / 1000.0, it.text) }
            LocalMetadata(
                path = track.path,
                title = track.title,
                artist = track.artist.orEmpty(),
                album = track.album.orEmpty(),
                duration = track.durationMs / 1000.0,
                fileSize = track.size,
                lastModified = track.lastModified,
                coverDataUrl = track.coverPath?.let(::dataUrl),
                lyrics = track.lyrics,
                syncedLyrics = synced.ifEmpty { null },
            )
        }
        if (songs.isEmpty()) return
        try {
            CloudMetadataWriter(client).upload(songs, listed)
        } catch (error: WebDavException) {
            Log.w(TAG, "Could not write the cloud metadata folder", error)
        }
    }

    /** A cover file as a self-contained `data:` URL, the only kind the metadata folder may hold. */
    private fun dataUrl(path: String): String? {
        val file = File(path).takeIf(File::exists) ?: return null
        val mime = when (file.extension.lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
        return "data:$mime;base64," + Base64.getEncoder().encodeToString(file.readBytes())
    }

    @Synchronized
    private fun update(path: String, change: (CloudTrack) -> CloudTrack) {
        state.value = state.value.map { if (it.path == path) change(it) else it }
    }

    @Synchronized
    private fun apply(chunk: Chunk) {
        state.value = state.value.map { track ->
            val entry = chunk.entries[track.path] ?: return@map track
            track.copy(
                coverPath = track.coverPath ?: entry.coverUrl?.let(::decodeDataUrl)?.let { covers.save(it.mimeType, it.data) },
                lyrics = track.lyrics ?: entry.syncedLyrics?.takeIf { it.isNotEmpty() }?.toLrc() ?: entry.lyrics?.takeIf(String::isNotBlank),
            )
        }
    }

    private fun readCache(config: WebDavConfig): List<CloudTrack> = CloudCache.read(cacheFile, "serverUrl", config.serverUrl)

    private fun writeCache(config: WebDavConfig, tracks: List<CloudTrack>) = CloudCache.write(cacheFile, "serverUrl", config.serverUrl, tracks)

    private companion object {
        /** Desktop's `detectProvider`: only 123pan gets the metadata folder written. */
        fun writesMetadata(config: WebDavConfig) = "123pan.cn" in config.serverUrl.lowercase()

        const val TAG = "WebDavLibrary"
    }
}

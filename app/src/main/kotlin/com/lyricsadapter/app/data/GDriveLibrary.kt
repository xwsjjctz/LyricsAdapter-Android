package com.lyricsadapter.app.data

import android.util.Log
import com.lyricsadapter.gdrive.DRIVE_ROOT_ID
import com.lyricsadapter.gdrive.DriveAccount
import com.lyricsadapter.gdrive.DriveApi
import com.lyricsadapter.gdrive.DriveException
import com.lyricsadapter.gdrive.GDriveScanResult
import com.lyricsadapter.gdrive.GDriveSong
import kotlinx.coroutines.CancellationException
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
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** How many songs are probed at once: two range requests at a time, as the WebDAV library does for chunks. */
private const val PROBE_CONCURRENCY = 2

/** How many probed songs go to disk at once, so a sync that is killed keeps what it read. */
private const val PROGRESS_FLUSH = 5

/** Where the Google Drive sync stands, for the settings page and the cloud slot. */
data class CloudSync(
    val running: Boolean = false,
    val foldersScanned: Int = 0,
    val found: Int = 0,
    val probed: Int = 0,
    val truncated: Boolean = false,
    val cancelled: Boolean = false,
    val error: String? = null,
    val finishedAtMillis: Long = 0,
)

/** A scan that stopped at the folder limit: the list is not the whole library, so it is refused. */
private class ScanTruncated(message: String) : DriveException(message)

/**
 * The Google Drive library: walk the music root, fingerprint every song so an
 * unchanged one is never fetched twice, read tags, covers and embedded lyrics
 * from the head of the new and changed ones through the shared [CloudHeadProber],
 * and take a `.lrc` from the same folder when the file has no embedded lyrics.
 *
 * Its cache, covers and cache-cleanup are its own (`gdrive-library.json`,
 * `gdrive-covers/`), so the WebDAV library never deletes them. A truncated or
 * cancelled scan leaves the listed songs exactly as they were; the partial cache
 * written on the way (every [PROGRESS_FLUSH] songs) is the resume point.
 */
class GDriveLibrary(
    private val account: DriveAccount,
    private val api: DriveApi,
    private val settings: AppSettings,
    private val cacheFile: File,
    private val covers: CoverStore,
    private val prober: CloudHeadProber,
    private val health: CloudHealth,
    private val scope: CoroutineScope,
) {
    private val state = MutableStateFlow<List<CloudTrack>>(emptyList())
    private val statusState = MutableStateFlow<CloudStatus>(CloudStatus.NotConnected)
    private val syncState = MutableStateFlow(CloudSync())

    /** Guards the job, its generation and the account transitions: a running sync and a disconnect never interleave. */
    private val syncLock = Any()

    private var job: Job? = null

    /** Which sync is the current one: a replaced, cancelled or disconnected one may not write state or progress any more. */
    @Volatile
    private var attempt = 0

    val tracks: StateFlow<List<CloudTrack>> = state.asStateFlow()
    val status: StateFlow<CloudStatus> = statusState.asStateFlow()
    val sync: StateFlow<CloudSync> = syncState.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            account.account.collect { drive ->
                synchronized(syncLock) {
                    // Signing out (or in again) ends whatever was running, and its progress must not
                    // linger as "syncing" in the page: the gate starts from a clean state.
                    attempt += 1
                    job?.cancel()
                    job = null
                    syncState.value = CloudSync()
                    if (!drive.connected) {
                        state.value = emptyList()
                        statusState.value = CloudStatus.NotConnected
                    } else {
                        state.value = readCache()
                        statusState.value = CloudStatus.Idle
                    }
                }
            }
        }
    }

    /** Scans the music root again; one already running is replaced. */
    fun refresh() {
        beginSync()
    }

    /**
     * Starts a sync as the current generation and returns it, or null when the
     * account is not signed in. The job is created under the same lock that a
     * cancel or a disconnect takes, so neither can miss it.
     */
    private fun beginSync(): Int? = synchronized(syncLock) {
        if (!account.account.value.connected) return null
        attempt += 1
        val mine = attempt
        job?.cancel()
        syncState.value = CloudSync(running = true)
        statusState.value = CloudStatus.Loading
        job = scope.launch(Dispatchers.IO) { runSync(mine) }
        mine
    }

    /**
     * Stops the sync that is under way. What it already published stays; a scan
     * that had not finished never replaces the list, so the library is the last
     * complete one.
     */
    fun cancelSync() {
        synchronized(syncLock) {
            if (!syncState.value.running) return
            attempt += 1
            job?.cancel()
            job = null
            statusState.value = if (account.account.value.connected) CloudStatus.Idle else CloudStatus.NotConnected
            syncState.value = syncState.value.copy(
                running = false,
                cancelled = true,
                truncated = false,
                error = null,
                finishedAtMillis = System.currentTimeMillis(),
            )
        }
    }

    /**
     * Drops what was read from Drive; the account, its tokens and its files stay.
     * The account is still signed in, so the cloud stays open: the list is empty
     * until the next sync, which a refresh starts again.
     */
    fun clearCache() {
        synchronized(syncLock) {
            attempt += 1
            job?.cancel()
            job = null
            state.value = emptyList()
            syncState.value = CloudSync()
            statusState.value = if (account.account.value.connected) CloudStatus.Idle else CloudStatus.NotConnected
            cacheFile.delete()
            covers.deleteExcept(emptySet())
        }
    }

    private suspend fun runSync(mine: Int) {
        try {
            load(mine)
            if (attempt != mine) return
            statusState.value = CloudStatus.Idle
        } catch (cancelled: CancellationException) {
            // A cancelled scan leaves the list alone; saying so is up to cancelSync() or the disconnect.
            if (attempt == mine) statusState.value = CloudStatus.Idle
            throw cancelled
        } catch (error: ScanTruncated) {
            // A scan that stopped early is an answer to show, not a reason to hide the account:
            // load() has already marked the cloud connected, so the songs it had stay visible.
            if (attempt == mine) {
                statusState.value = CloudStatus.Failed(error.message.orEmpty())
                syncState.value = syncState.value.copy(
                    running = false,
                    truncated = true,
                    error = error.message,
                    finishedAtMillis = System.currentTimeMillis(),
                )
            }
        } catch (error: DriveException) {
            Log.w(TAG, "Could not load the Drive library", error)
            health.markUnreachable(CloudSource.GDrive)
            if (attempt == mine) {
                statusState.value = CloudStatus.Failed(error.message.orEmpty())
                syncState.value = syncState.value.copy(running = false, error = error.message, finishedAtMillis = System.currentTimeMillis())
            }
        } finally {
            if (attempt == mine) syncState.value = syncState.value.copy(running = false)
        }
    }

    private suspend fun load(mine: Int) {
        val token = account.accessToken()
        val rootId = settings.gdriveRootFolderId.value.value.ifBlank { DRIVE_ROOT_ID }
        val scan = api.scanAudioFiles(token, rootId)
        // The scan answered, so the cloud is reachable even if it then turns out to
        // be too large to walk: a truncated scan must not keep hiding a cached list.
        health.markConnected(CloudSource.GDrive)
        if (attempt != mine) throw CancellationException("Cancelled")
        syncState.value = syncState.value.copy(foldersScanned = scan.foldersScanned, found = scan.songs.size)
        if (scan.truncated) {
            throw ScanTruncated("The scan stopped after ${scan.foldersScanned} folders; the library was left as it was")
        }
        val previous = state.value.associateBy(CloudTrack::path)
        val slots = arrayOfNulls<CloudTrack>(scan.songs.size)
        val pending = ArrayList<Int>()
        scan.songs.forEachIndexed { index, song ->
            val known = previous[song.file.id]?.takeIf { it.matches(song) }
            if (known != null) {
                slots[index] = known
            } else {
                pending.add(index)
                slots[index] = placeholder(song)
            }
        }
        if (pending.isEmpty()) {
            publish(mine, slots, scan)
            return
        }
        val done = AtomicInteger()
        val flushed = AtomicInteger()
        val gate = Semaphore(PROBE_CONCURRENCY)
        coroutineScope {
            pending.map { index ->
                async {
                    gate.withPermit {
                        val song = scan.songs[index]
                        slots[index] = probe(token, song)
                        syncState.value = syncState.value.copy(probed = done.incrementAndGet())
                        if (flushed.incrementAndGet() % PROGRESS_FLUSH == 0) flush(mine, rootId, slots)
                    }
                }
            }.awaitAll()
        }
        publish(mine, slots, scan)
        flush(mine, rootId, slots)
    }

    /** Publishes a finished scan: the list, its cache and the counts the page shows. */
    private fun publish(mine: Int, slots: Array<CloudTrack?>, scan: GDriveScanResult) {
        if (attempt != mine) return
        val listed = slots.filterNotNull()
        state.value = listed
        covers.deleteExcept(listed.mapNotNullTo(HashSet()) { it.coverPath })
        syncState.value = syncState.value.copy(
            running = false,
            foldersScanned = scan.foldersScanned,
            found = scan.songs.size,
            probed = listed.count { it.probed },
            truncated = false,
            cancelled = false,
            error = null,
            finishedAtMillis = System.currentTimeMillis(),
        )
    }

    /** The whole song: its own tags first, and the `.lrc` beside it when the file carries no lyrics. */
    private suspend fun probe(token: String, song: GDriveSong): CloudTrack {
        val base = placeholder(song)
        // A shortcut whose target Drive could not describe has no size; there is
        // nothing to read a head of, and leaving it unprobed lets a later sync retry.
        if (song.file.size <= 0) return base
        val tags = try {
            prober.probe(song.file.name, song.file.size) { start, end -> api.fetchRange(token, song.file.id, start, end) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: DriveException) {
            Log.w(TAG, "Could not read the head of ${song.file.name}", error)
            null
        }
        val track = base.withTags(tags, covers)
        val sidecar = song.lrc
        if (track.lyrics == null && sidecar != null) {
            val text = try {
                api.fetchText(token, sidecar.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: DriveException) {
                Log.w(TAG, "Could not read the lyrics of ${song.file.name}", error)
                null
            }
            if (!text.isNullOrBlank()) return track.copy(lyrics = text)
        }
        return track
    }

    private fun placeholder(song: GDriveSong) = CloudTrack(
        path = song.file.id,
        title = titleOf(song),
        artist = null,
        album = null,
        durationMs = 0,
        size = song.file.size,
        lastModified = song.file.modifiedTime.orEmpty(),
        coverPath = null,
        lyrics = null,
        source = CloudSource.GDrive,
        md5Checksum = song.file.md5Checksum,
        lrcFileId = song.lrc?.id,
        sourceName = song.file.name,
    )

    /**
     * True when nothing about the song changed since it was read: size, time,
     * checksum, its lyric file, and the name the file or its shortcut is shown
     * under — a rename must refresh the title, not be skipped as unchanged.
     */
    private fun CloudTrack.matches(song: GDriveSong) =
        probed && size > 0 && size == song.file.size && lastModified == song.file.modifiedTime.orEmpty() &&
            md5Checksum == song.file.md5Checksum && lrcFileId == song.lrc?.id && sourceName == song.file.name

    /** The name a song is listed under before its tags are read: the file's, without its extension. */
    private fun titleOf(song: GDriveSong): String = song.file.name.substringBeforeLast('.').ifBlank { song.file.name }

    private fun flush(mine: Int, rootId: String, slots: Array<CloudTrack?>) {
        // A cancelled sync must not bring a cache back that clearCache() has just dropped.
        if (attempt != mine) return
        val listed = slots.filterNotNull()
        try {
            val root = JSONObject()
                .put("rootFolderId", rootId)
                .put("tracks", JSONArray(listed.map(CloudTrack::toJson)))
            val partial = File(cacheFile.path + ".part")
            partial.writeText(root.toString())
            partial.renameTo(cacheFile)
        } catch (error: java.io.IOException) {
            Log.w(TAG, "Could not write the Drive library cache", error)
        }
    }

    private fun readCache(): List<CloudTrack> = try {
        val root = JSONObject(cacheFile.readText())
        val rootId = settings.gdriveRootFolderId.value.value.ifBlank { DRIVE_ROOT_ID }
        if (root.optString("rootFolderId") != rootId) {
            emptyList()
        } else {
            val list = root.getJSONArray("tracks")
            (0 until list.length()).map { CloudTrack.fromJson(list.getJSONObject(it)) }.filter { it.source == CloudSource.GDrive }
        }
    } catch (_: java.io.IOException) {
        emptyList()
    } catch (_: JSONException) {
        emptyList()
    }

    private companion object {
        const val TAG = "GDriveLibrary"
    }
}

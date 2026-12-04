package com.lyricsadapter.app.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The cloud slot: WebDAV and Google Drive together. Either one alone is enough to
 * open the slot; each keeps its own cache and covers, and a cloud that has become
 * unreachable hides its songs from the list and from the counts until it answers
 * again (or, after three days, has its cache dropped). The order is the desktop's:
 * the WebDAV library first, then Drive.
 */
class CloudLibrary(
    private val settings: AppSettings,
    private val health: CloudHealth,
    private val webdav: WebDavLibrary,
    private val gdrive: GDriveLibrary,
    driveConnected: Flow<Boolean>,
    private val scope: CoroutineScope,
) {
    /** Whether the account is signed in, which is what a Drive refresh needs: its status may be Idle after a cache drop. */
    private val driveAuthorized: StateFlow<Boolean> =
        driveConnected.stateIn(scope, SharingStarted.Eagerly, false)

    private val connected: StateFlow<Boolean> =
        combine(settings.webDavConfig, driveAuthorized) { config, drive -> config != null || drive }
            .stateIn(scope, SharingStarted.Eagerly, false)

    /** The songs of the clouds that can be reached, in the order the slot shows them. */
    val tracks: StateFlow<List<CloudTrack>> = combine(webdav.tracks, gdrive.tracks, health.sources) { webdavTracks, driveTracks, health ->
        buildList {
            if (health.reachable(CloudSource.WebDav)) addAll(webdavTracks)
            if (health.reachable(CloudSource.GDrive)) addAll(driveTracks)
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The clouds this app can show now; the slot's filter offers only these. */
    val sources: StateFlow<List<CloudSource>> =
        combine(settings.webDavConfig, driveAuthorized, health.sources) { config, drive, health ->
            listOfNotNull(
                CloudSource.WebDav.takeIf { config != null && health.reachable(CloudSource.WebDav) },
                CloudSource.GDrive.takeIf { drive && health.reachable(CloudSource.GDrive) },
            )
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val status: StateFlow<CloudStatus> =
        combine(webdav.status, gdrive.status, tracks, connected) { webdavStatus, driveStatus, visible, connected ->
            when {
                !connected -> CloudStatus.NotConnected
                webdavStatus == CloudStatus.Loading || driveStatus == CloudStatus.Loading -> CloudStatus.Loading
                visible.isEmpty() -> listOf(webdavStatus, driveStatus).firstNotNullOfOrNull { it as? CloudStatus.Failed }
                    ?: CloudStatus.Idle
                else -> CloudStatus.Idle
            }
        }.stateIn(scope, SharingStarted.Eagerly, CloudStatus.NotConnected)

    init {
        // A cloud that has not answered for three days loses its local copy; nothing remote and nothing saved is touched.
        scope.launch(Dispatchers.IO) {
            health.expired().forEach { source ->
                when (source) {
                    CloudSource.WebDav -> webdav.clearCache()
                    CloudSource.GDrive -> gdrive.clearCache()
                }
                health.forget(source)
            }
        }
    }

    /** Lists every reachable cloud again; a signed-in Drive is always asked, whatever its status says. */
    fun refresh() {
        if (settings.webDavConfig.value != null) webdav.refresh()
        if (driveAuthorized.value) gdrive.refresh()
    }

    fun refresh(source: CloudSource) {
        when (source) {
            CloudSource.WebDav -> webdav.refresh()
            CloudSource.GDrive -> gdrive.refresh()
        }
    }
}

/** A cloud is shown unless the last attempt to reach it failed; a cloud never asked yet counts as reachable. */
private fun Map<CloudSource, SourceHealth>.reachable(source: CloudSource): Boolean = this[source]?.state != SourceState.Unreachable

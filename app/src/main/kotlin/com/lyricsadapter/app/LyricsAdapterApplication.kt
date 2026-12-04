package com.lyricsadapter.app

import android.app.Application
import android.content.Context
import com.lyricsadapter.app.data.AppSettings
import com.lyricsadapter.app.data.CloudHealth
import com.lyricsadapter.app.data.CloudHeadProber
import com.lyricsadapter.app.data.CloudLibrary
import com.lyricsadapter.app.data.CoverStore
import com.lyricsadapter.app.data.DriveFolderBrowser
import com.lyricsadapter.app.data.GDriveLibrary
import com.lyricsadapter.app.data.WebDavLibrary
import com.lyricsadapter.app.data.FolderScanner
import com.lyricsadapter.app.data.LibraryDatabase
import com.lyricsadapter.app.data.LibraryRepository
import com.lyricsadapter.app.data.SecretStore
import com.lyricsadapter.app.data.TrackReader
import com.lyricsadapter.app.data.googleDriveAccount
import com.lyricsadapter.app.playback.PlayerConnection
import com.lyricsadapter.app.plugins.AndroidPluginStore
import com.lyricsadapter.app.plugins.LyricsTranslation
import com.lyricsadapter.app.plugins.MusicSources
import com.lyricsadapter.app.plugins.OnlineDownloads
import com.lyricsadapter.app.plugins.OnlineLibrary
import com.lyricsadapter.app.plugins.PluginCatalog
import com.lyricsadapter.app.plugins.PluginRegistry
import com.lyricsadapter.app.playback.SystemVolume
import com.lyricsadapter.app.update.AppUpdater
import com.lyricsadapter.gdrive.DriveApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import java.io.File

class LyricsAdapterApplication : Application() {
    val container: AppContainer by lazy { AppContainer(this) }
}

/** App-wide services, created once. */
class AppContainer(context: Context) {
    private val secrets = SecretStore(context)
    val settings = AppSettings(context, secrets)
    private val database: LibraryDatabase = LibraryDatabase.create(context)
    /** Work that outlives any screen, such as refreshing the cloud library. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val library = LibraryRepository(
        resolver = context.contentResolver,
        tracks = database.tracks(),
        reader = TrackReader(context.contentResolver, CoverStore(File(context.filesDir, "covers"))),
        scanner = FolderScanner(context.contentResolver),
        folders = settings.libraryFolders,
        exclusions = settings.folderExclusions,
    )
    /** The Google Drive gate: desktop's OAuth client, the loopback authorisation and the tokens it keeps. */
    val drive = googleDriveAccount(context, settings, secrets, scope)
    /** How each cloud last answered, and for how long it has not: what the cloud slot hides and expires. */
    val cloudHealth = CloudHealth(File(context.filesDir, "cloud-health.json"))
    private val prober = CloudHeadProber(File(context.cacheDir, "cloud-heads"))
    private val webdavLibrary = WebDavLibrary(
        settings = settings,
        health = cloudHealth,
        cacheFile = File(context.filesDir, "cloud-library.json"),
        covers = CoverStore(File(context.filesDir, "cloud-covers")),
        prober = prober,
        scope = scope,
    )
    private val gdriveLibrary = GDriveLibrary(
        account = drive,
        api = DriveApi(),
        settings = settings,
        cacheFile = File(context.filesDir, "gdrive-library.json"),
        covers = CoverStore(File(context.filesDir, "gdrive-covers")),
        prober = prober,
        health = cloudHealth,
        scope = scope,
    )
    val cloud = CloudLibrary(settings, cloudHealth, webdavLibrary, gdriveLibrary, drive.account.map { it.connected }, scope)
    /** The settings page's Drive folder browser. */
    val driveBrowser = DriveFolderBrowser(drive, DriveApi())
    /** The cloud lists themselves, for the settings page and the slot's source filter. */
    val gdriveCloud: GDriveLibrary get() = gdriveLibrary
    val webdavCloud: WebDavLibrary get() = webdavLibrary
    private val pluginStore = AndroidPluginStore(context, secrets)
    val plugins = PluginRegistry(context, File(context.filesDir, "plugins"), pluginStore, File(context.filesDir, "plugin-data")).also { registry ->
        pluginStore.onSecretsChanged = { registry.refresh() }
    }
    val catalog = PluginCatalog(plugins)
    val translation = LyricsTranslation(plugins)
    val sources = MusicSources(plugins)
    val online = OnlineLibrary(sources, File(context.filesDir, "online-library.json"), scope)
    val downloads = OnlineDownloads(context.contentResolver, sources, library, File(context.cacheDir, "downloads"), scope)
    val player = PlayerConnection(context)

    /** Newer versions of the app itself, from its releases. */
    val updater = AppUpdater(context, BuildConfig.UPDATE_FEED_URL, scope)

    /** Whether this process has shown its startup screen: once per launch, not again when the activity is recreated. */
    var startupShown = false
    val volume = SystemVolume(context)
}

val Context.container: AppContainer get() = (applicationContext as LyricsAdapterApplication).container

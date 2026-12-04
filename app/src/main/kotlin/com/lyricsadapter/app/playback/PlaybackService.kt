package com.lyricsadapter.app.playback

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import android.content.Context
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import com.lyricsadapter.app.plugins.MusicSourceException
import com.lyricsadapter.app.plugins.MusicSources
import com.lyricsadapter.app.plugins.OnlineLibrary
import com.lyricsadapter.app.plugins.parseOnlineTrackId
import com.lyricsadapter.gdrive.DriveAccount
import com.lyricsadapter.gdrive.driveMediaUrl
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.concurrent.TimeUnit
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.lyricsadapter.app.MainActivity
import com.lyricsadapter.app.container
import com.lyricsadapter.app.data.AppSettings
import com.lyricsadapter.app.data.cloudPathOf
import com.lyricsadapter.app.data.gdriveFileIdOf
import com.lyricsadapter.webdav.WebDavPath
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

/** Where Drive serves a file's bytes; only requests under it may carry the account's token. */
private const val DRIVE_HOST = "www.googleapis.com"
private const val DRIVE_FILES_PATH = "/drive/v3/files/"

/** The longest a playback request waits for a stalled connection, and the longest it may take to start answering. */
private const val PLAYBACK_CONNECT_TIMEOUT_SECONDS = 20L
private const val PLAYBACK_READ_TIMEOUT_SECONDS = 30L

/**
 * Owns the player, so playback, the notification, lock-screen and headset
 * controls keep working after the activity is gone.
 */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val settings = container.settings
        val drive = container.drive
        // Local documents and http(s) streams. WebDAV requests get the saved account's credentials, Drive
        // requests the account's access token; a token the server refuses is renewed once and retried.
        // No call timeout on this client: a long FLAC may stream for an hour.
        val http = OkHttpClient.Builder()
            .connectTimeout(PLAYBACK_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(PLAYBACK_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .addInterceptor(WebDavAuthorization(settings))
            .addInterceptor(GDriveAuthorization(drive))
            .authenticator(GDriveAuthenticator(drive))
            .build()
        // Online songs are resolved through their plugin each time a stream opens, since the URLs expire.
        val dataSources = ResolvingDataSource.Factory(DefaultDataSource.Factory(this, OkHttpDataSource.Factory(http)), OnlineStreams(container.sources, container.online))
        // A token Google has just refused must not be retried for ever, while a rate limit or a server
        // hiccup is worth waiting out; everything else fails at once, as Media3 does by default.
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSources)
            .setLoadErrorHandlingPolicy(CloudLoadErrorPolicy())
        // The renderers tap the decoded audio for the flowing background's beat.
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf(TeeAudioProcessor(AudioPulse))).build()
        }
        val player = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            // "Previous" always goes to the previous track, as desktop's skipBackward does
            // (`src/hooks/usePlayback.ts`), from the app's controls, the notification and a headset alike.
            // Media3 would otherwise restart the current track once it has played for three seconds.
            .setMaxSeekToPreviousPositionMs(Long.MAX_VALUE)
            // A big FLAC keeps streaming while the screen is off: the CPU and the network stay awake with the player.
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, player)
            .setSessionActivity(openApp)
            .setCallback(ItemsCallback(settings))
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    /**
     * Controllers send items without their playback URI. A local track's id is
     * its document URI; a WebDAV track's id names its server path; a Drive
     * track's id names its file, which Drive serves at `alt=media`.
     */
    private class ItemsCallback(private val settings: AppSettings) : MediaSession.Callback {
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(
            mediaItems.map { item -> item.buildUpon().setUri(uriOf(item.mediaId)).build() }.toMutableList(),
        )

        private fun uriOf(id: String): String {
            gdriveFileIdOf(id)?.let { fileId -> return driveMediaUrl(fileId) }
            val path = cloudPathOf(id) ?: return id
            val config = settings.webDavConfig.value ?: return id
            return WebDavPath.url(config.serverUrl, path).toString()
        }
    }
}

/**
 * Turns an `online:<source>:<songmid>` URI into the song's current stream URL
 * and the headers its plugin asks for. Resolved URLs are reused for a while,
 * so seeking does not ask the plugin again.
 */
private class OnlineStreams(private val sources: MusicSources, private val online: OnlineLibrary) : ResolvingDataSource.Resolver {
    private val resolved = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Pair<String, Map<String, String>>>>()

    override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
        val id = dataSpec.uri.toString()
        val (source, songmid) = parseOnlineTrackId(id) ?: return dataSpec
        val now = System.currentTimeMillis()
        val (url, headers) = resolved[id]?.takeIf { it.first > now }?.second ?: try {
            runBlocking { sources.stream(source, songmid, online.find(id)?.song?.mediaMid).let { it.url to it.headers } }
        } catch (error: MusicSourceException) {
            throw IOException(error.message, error)
        }.also { resolved[id] = (now + STREAM_TTL_MS) to it }
        return dataSpec.withUri(Uri.parse(url)).withAdditionalHeaders(headers)
    }

    private companion object {
        const val STREAM_TTL_MS = 10 * 60 * 1000L
    }
}

/**
 * Adds Basic authentication to requests for the saved WebDAV server only. It
 * runs before redirects are followed, and OkHttp drops the header when a
 * redirect leaves the host, so a CDN never sees the password.
 */
private class WebDavAuthorization(private val settings: AppSettings) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val config = settings.webDavConfig.value ?: return chain.proceed(request)
        val server = config.serverUrl.toHttpUrlOrNull() ?: return chain.proceed(request)
        if (request.url.host != server.host || request.url.port != server.port || request.header("Authorization") != null) {
            return chain.proceed(request)
        }
        return chain.proceed(request.newBuilder().header("Authorization", Credentials.basic(config.username, config.password, Charsets.UTF_8)).build())
    }
}

/** True only for Drive's own file bytes: the token never goes to another host or another endpoint. */
private fun Request.isDriveFile(): Boolean =
    url.host == DRIVE_HOST && url.encodedPath.startsWith(DRIVE_FILES_PATH)

/**
 * Puts the account's access token on Drive file requests, and on nothing else:
 * the host and the path are both checked, so a redirect elsewhere or a request
 * the plugin code makes cannot pick it up.
 */
private class GDriveAuthorization(private val account: DriveAccount) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.isDriveFile() || request.header("Authorization") != null) return chain.proceed(request)
        val token = try {
            runBlocking { account.accessToken() }
        } catch (error: Exception) {
            throw IOException("Google Drive is not signed in", error)
        }
        return chain.proceed(request.newBuilder().header("Authorization", "Bearer $token").build())
    }
}

/**
 * Renews a Drive token that the server refused, once: a second 401 ends the
 * request rather than looping, since the account itself must be signed in again.
 */
private class GDriveAuthenticator(private val account: DriveAccount) : Authenticator {
    override fun authenticate(route: Route?, response: Response): Request? {
        if (!response.request.isDriveFile() || response.priorResponse != null) return null
        // The token the server refused: when a request that failed at the same time has
        // already replaced it, that newer token is handed out instead of refreshing again.
        val failed = response.request.header("Authorization")?.removePrefix("Bearer ")?.trim()?.takeIf(String::isNotEmpty)
        val token = try {
            runBlocking { account.replaceAccessToken(failed) }
        } catch (error: Exception) {
            return null
        }
        return response.request.newBuilder().header("Authorization", "Bearer $token").build()
    }
}

/**
 * Media3's default retries every network error; this one waits out the codes
 * Google uses for "later" (429 and the 5xx family) and fails at once on a
 * permanent answer such as 401 or 404, so a song that is not there does not hold
 * the queue for a minute.
 */
private class CloudLoadErrorPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val code = (loadErrorInfo.exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode ?: return C.TIME_UNSET
        // Everything Google means with "later" and nothing a second try cannot fix; 401 and 404 fail at once.
        if (code != 429 && code !in 500..599) return C.TIME_UNSET
        return minOf(5_000L * (1L shl loadErrorInfo.errorCount.coerceIn(0, 2)), 20_000L)
    }
}

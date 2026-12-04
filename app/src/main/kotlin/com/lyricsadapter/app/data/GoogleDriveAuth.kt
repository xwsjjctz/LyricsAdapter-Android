package com.lyricsadapter.app.data

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import com.lyricsadapter.gdrive.DriveApi
import com.lyricsadapter.gdrive.DriveClient
import com.lyricsadapter.gdrive.DriveException
import com.lyricsadapter.gdrive.DriveFile
import com.lyricsadapter.gdrive.DriveTokens
import com.lyricsadapter.gdrive.GoogleDriveOAuth
import com.lyricsadapter.gdrive.LoopbackCallback
import com.lyricsadapter.gdrive.LoopbackServer
import com.lyricsadapter.gdrive.Pkce
import com.lyricsadapter.gdrive.randomToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/** The one action the settings page is running, so its buttons wait for it. */
enum class DriveAction { SignIn, Refresh, List }

/** What the last action did, for the page to show; a failure is a message to read, never a token. */
sealed interface DriveOutcome {
    /** The tokens were exchanged and stored. */
    data object SignedIn : DriveOutcome

    /** The refresh token still works, and the new access token lasts until [expiresAtMillis]. */
    data class Refreshed(val expiresAtMillis: Long) : DriveOutcome

    /** The account's Drive was readable: these are the first entries of its root. */
    data class Listed(val files: List<DriveFile>) : DriveOutcome

    data class Failed(val message: String) : DriveOutcome

    /** [GoogleDriveAuth.disconnect] forgot the account. */
    data object SignedOut : DriveOutcome
}

/**
 * Where the Google Drive gate stands, for the settings page: whether a client
 * secret is stored, and the account the tokens belong to. Never a token.
 */
data class DriveState(
    val hasClientSecret: Boolean = false,
    val connected: Boolean = false,
    val email: String? = null,
    val expiresAtMillis: Long? = null,
)

/** Token names in [SecretStore], beside desktop's `webdavPassword`. */
private const val SECRET_CLIENT_SECRET = "gdriveClientSecret"
private const val SECRET_ACCESS_TOKEN = "gdriveAccessToken"
private const val SECRET_REFRESH_TOKEN = "gdriveRefreshToken"
private const val SECRET_EXPIRES_AT = "gdriveTokenExpiresAt"
private const val SECRET_EMAIL = "gdriveAccountEmail"

/** An access token this close to running out is refreshed before it is used. */
private const val EXPIRY_MARGIN_MILLIS = 60_000L

/**
 * The Google Drive account of the M0 gate: desktop's OAuth client (its id from
 * settings, its secret from [SecretStore]), the loopback authorisation on a
 * socket of this device, and the tokens a later cloud slot will read.
 *
 * All of it runs on the application's [scope], not a screen's: the browser takes
 * the user away for a while, so rotating the phone or leaving the app while the
 * authorisation page is open must not close the socket the callback arrives at.
 * Refreshes are single-flight through [mutex], and [generation] makes a token
 * that arrives for an attempt the user has since abandoned get thrown away.
 */
class GoogleDriveAuth(
    context: Context,
    private val settings: AppSettings,
    private val secrets: SecretStore,
    private val scope: CoroutineScope,
    private val oauth: GoogleDriveOAuth = GoogleDriveOAuth(),
    private val api: DriveApi = DriveApi(),
) {
    private val context = context.applicationContext
    private val mutex = Mutex()

    /** Bumped by [disconnect]: work started before it must not store what it fetched. */
    @Volatile
    private var generation = 0

    /** Set by every action, so a cancelled one that finishes late cannot clear a newer one's state. */
    private var actionMark = 0

    /** The socket a running authorisation waits on, so [disconnect] can end that wait. */
    @Volatile
    private var pending: LoopbackServer? = null

    private var runningJob: Job? = null

    private val state = MutableStateFlow(readState())
    val account: StateFlow<DriveState> = state.asStateFlow()

    private val running = MutableStateFlow<DriveAction?>(null)
    val action: StateFlow<DriveAction?> = running.asStateFlow()

    private val result = MutableStateFlow<DriveOutcome?>(null)
    val outcome: StateFlow<DriveOutcome?> = result.asStateFlow()

    /** The client id in settings, trimmed; the page shows the same value. */
    val clientId: String get() = settings.gdriveClientId.value.value.trim()

    /**
     * Saves what the page's fields say. A blank [clientSecret] keeps the stored
     * one — the field never shows it back, so it cannot be sent again by
     * accident. Another client id drops tokens granted to the old one, which
     * Google would refuse anyway.
     */
    fun saveClient(clientId: String, clientSecret: String?) {
        val id = clientId.trim()
        if (id != this.clientId) clearTokens()
        settings.gdriveClientId.set(id)
        if (!clientSecret.isNullOrBlank()) secrets.put(SECRET_CLIENT_SECRET, clientSecret.trim())
        state.value = readState()
    }

    /** Forgets the client secret; the tokens stay, though a Desktop client that needs the secret can no longer refresh. */
    fun clearClientSecret() {
        secrets.put(SECRET_CLIENT_SECRET, null)
        state.value = readState()
    }

    /**
     * The whole gate: a loopback socket on this device, Google's page in a
     * Custom Tab (or the system browser where there is no Custom Tabs host), the
     * code back through the socket checked against a random `state`, and the code
     * traded for tokens with the PKCE verifier that never left the app.
     */
    fun signIn() {
        act(DriveAction.SignIn) {
            mutex.withLock {
                val client = client()
                val attempt = generation
                val verifier = Pkce.verifier()
                val state = randomToken()
                LoopbackServer.open().use { server ->
                    pending = server
                    try {
                        val url = oauth.authorizationUrl(client, server.redirectUri, state, Pkce.challenge(verifier))
                        if (!openInBrowser(url)) throw DriveException("No browser accepted the authorisation page")
                        val code = when (val callback = server.awaitCallback(state)) {
                            is LoopbackCallback.Authorized -> callback.code
                            is LoopbackCallback.Denied -> throw DriveException("Authorization was refused: ${callback.error}")
                            LoopbackCallback.TimedOut -> throw DriveException("The browser did not answer within five minutes")
                        }
                        if (generation != attempt) throw CancellationException("Authorization was abandoned")
                        store(oauth.exchange(client, code, verifier, server.redirectUri))
                    } finally {
                        pending = null
                    }
                }
                DriveOutcome.SignedIn
            }
        }
    }

    /** Refreshes on purpose, the gate's own check that the refresh token Google gave still works. */
    fun testRefresh() {
        act(DriveAction.Refresh) {
            mutex.withLock {
                val stored = storedTokens() ?: throw DriveException("Not signed in")
                DriveOutcome.Refreshed(refreshLocked(stored).expiresAtMillis)
            }
        }
    }

    /** Lists the first five entries of the account's root, the read that proves the token and the scope. */
    fun testListRoot() {
        act(DriveAction.List) {
            mutex.withLock { DriveOutcome.Listed(api.listRootFiles(tokenLocked())) }
        }
    }

    /**
     * Forgets the account: the tokens go, the client id and secret stay so the
     * gate can be run again without retyping them, and a running attempt ends.
     */
    fun disconnect() {
        generation += 1
        actionMark += 1
        runningJob?.cancel()
        runningJob = null
        pending?.let { runCatching { it.close() } }
        pending = null
        clearTokens()
        state.value = readState()
        running.value = null
        result.value = DriveOutcome.SignedOut
    }

    /** An access token a later cloud slot can use, refreshed first when it is about to run out. */
    suspend fun accessToken(): String = mutex.withLock { tokenLocked() }

    private fun act(action: DriveAction, block: suspend () -> DriveOutcome) {
        if (running.value != null) return
        running.value = action
        actionMark += 1
        val mark = actionMark
        runningJob = scope.launch {
            try {
                result.value = block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: DriveException) {
                result.value = DriveOutcome.Failed(error.message.orEmpty())
            } catch (error: IOException) {
                result.value = DriveOutcome.Failed(error.message ?: error.javaClass.simpleName)
            } finally {
                if (actionMark == mark) running.value = null
            }
        }
    }

    private fun client(): DriveClient {
        val id = clientId
        if (id.isEmpty()) throw DriveException("Client ID is not set")
        return DriveClient(id, secrets.get(SECRET_CLIENT_SECRET)?.takeIf { it.isNotBlank() })
    }

    /** The token to send now: the stored one while it lasts, otherwise a fresh one from the refresh token. */
    private suspend fun tokenLocked(): String {
        val stored = storedTokens() ?: throw DriveException("Not signed in")
        return if (stored.expiresWithin(System.currentTimeMillis(), EXPIRY_MARGIN_MILLIS)) {
            refreshLocked(stored).accessToken
        } else {
            stored.accessToken
        }
    }

    private suspend fun refreshLocked(current: DriveTokens): DriveTokens {
        val client = client()
        val attempt = generation
        val fresh = oauth.refresh(client, current)
        if (generation != attempt) throw CancellationException("Disconnected")
        store(fresh)
        return fresh
    }

    /**
     * Opens [url] in a Chrome Custom Tab, which needs no Google Play services,
     * and falls back to the system browser's plain view intent — the usual case
     * on phones whose ROM ships no Custom Tabs host.
     */
    private fun openInBrowser(url: String): Boolean {
        val uri = Uri.parse(url)
        // A browser without Custom Tabs support still opens the page, ignoring the extras.
        val tab = CustomTabsIntent.Builder().setShowTitle(true).build().intent.apply {
            data = uri
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (start(tab)) return true
        return start(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun start(intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun storedTokens(): DriveTokens? {
        val access = secrets.get(SECRET_ACCESS_TOKEN) ?: return null
        return DriveTokens(
            accessToken = access,
            refreshToken = secrets.get(SECRET_REFRESH_TOKEN),
            expiresAtMillis = secrets.get(SECRET_EXPIRES_AT)?.toLongOrNull() ?: 0L,
            email = secrets.get(SECRET_EMAIL),
        )
    }

    private fun store(tokens: DriveTokens) {
        secrets.put(SECRET_ACCESS_TOKEN, tokens.accessToken)
        tokens.refreshToken?.let { secrets.put(SECRET_REFRESH_TOKEN, it) }
        secrets.put(SECRET_EXPIRES_AT, tokens.expiresAtMillis.toString())
        tokens.email?.let { secrets.put(SECRET_EMAIL, it) }
        state.value = readState()
    }

    private fun clearTokens() {
        secrets.put(SECRET_ACCESS_TOKEN, null)
        secrets.put(SECRET_REFRESH_TOKEN, null)
        secrets.put(SECRET_EXPIRES_AT, null)
        secrets.put(SECRET_EMAIL, null)
    }

    private fun readState(): DriveState {
        val access = secrets.get(SECRET_ACCESS_TOKEN)
        val refresh = secrets.get(SECRET_REFRESH_TOKEN)
        return DriveState(
            hasClientSecret = secrets.get(SECRET_CLIENT_SECRET) != null,
            connected = access != null || refresh != null,
            email = secrets.get(SECRET_EMAIL),
            expiresAtMillis = secrets.get(SECRET_EXPIRES_AT)?.toLongOrNull(),
        )
    }
}

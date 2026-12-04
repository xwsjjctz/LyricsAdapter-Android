package com.lyricsadapter.gdrive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * What the gate is busy with, so the page's buttons wait for it. [Disconnect] is
 * the cleanup that follows [DriveAccount.disconnect]: it keeps the gate busy
 * until the tokens are gone, so a sign-in cannot slip in front of it.
 */
enum class DriveAction { SignIn, Refresh, List, Disconnect }

/** What the last action did, for the page to show; a failure is a message to read, never a token. */
sealed interface DriveOutcome {
    /** The tokens were exchanged and stored. */
    data object SignedIn : DriveOutcome

    /** The refresh token still works, and the new access token lasts until [expiresAtMillis]. */
    data class Refreshed(val expiresAtMillis: Long) : DriveOutcome

    /** The account's Drive was readable: these are the first entries of its root. */
    data class Listed(val files: List<DriveFile>) : DriveOutcome

    data class Failed(val message: String) : DriveOutcome

    /** [DriveAccount.disconnect] forgot the account. */
    data object SignedOut : DriveOutcome
}

/**
 * Where the account's client id, client secret and tokens live. The app keeps
 * them in its settings and its encrypted secret store; a test keeps them in
 * memory. Every call happens inside [DriveAccount]'s one critical section, so an
 * implementation needs no locking of its own.
 */
interface DriveAccountStore {
    /** The client id last saved, empty when none was. */
    fun readClientId(): String

    fun writeClientId(clientId: String)

    fun readClientSecret(): String?

    fun writeClientSecret(clientSecret: String?)

    /** The stored tokens; null when no access token was kept. */
    fun readTokens(): DriveTokens?

    /** Replaces the tokens. A null [DriveTokens.refreshToken] leaves the stored one alone, as Google sends it only once. */
    fun writeTokens(tokens: DriveTokens)

    fun clearTokens()
}

/**
 * Where the gate stands, for the settings page: whether a client secret is
 * stored, and the account the tokens belong to. Never a token.
 */
data class DriveAccountState(
    val hasClientSecret: Boolean = false,
    val connected: Boolean = false,
    val email: String? = null,
    val expiresAtMillis: Long? = null,
)

/** An access token this close to running out is refreshed before it is used. */
private const val EXPIRY_MARGIN_MILLIS = 60_000L

/**
 * The Google Drive account of the M0 gate: desktop's OAuth client, the loopback
 * authorisation, the tokens, and the reads that prove them.
 *
 * Everything that touches the store — the client id and secret a page sends, the
 * tokens a flow fetches, the clearing [disconnect] does — runs inside one
 * [mutex] critical section, so a configuration change, a stale token and a
 * disconnect can never interleave. A flow re-checks the generation it started
 * with inside that same section before it persists anything.
 *
 * The flows run on [scope] (the app's, not a screen's): the browser takes the
 * user away, so rotating the phone or leaving the app must not close the socket
 * the callback arrives at. [disconnect] is the one entry point that cannot wait
 * for the lock — it has to bump the generation, cancel and close first, which is
 * what makes a waiting flow leave the section — so its clearing runs as the
 * gate's last action, keeping the gate busy until it has done so. That barrier is
 * what keeps a late clear away from the tokens of a sign-in started afterwards.
 */
class DriveAccount(
    private val store: DriveAccountStore,
    private val scope: CoroutineScope,
    private val openBrowser: (url: String) -> Boolean,
    private val oauth: GoogleDriveOAuth = GoogleDriveOAuth(),
    private val api: DriveApi = DriveApi(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()

    /** Bumped by [disconnect] before anything else, so a flow that is under way fails its next check. */
    @Volatile
    private var generation = 0

    /**
     * True from [disconnect] until its cleanup has run under the mutex. Nothing
     * may hand out a token meanwhile: the tokens are still in the store until the
     * cleanup gets the lock, but they belong to an account the user has forgotten.
     */
    @Volatile
    private var disconnectPending = false

    /** Set by every action, so a cancelled one that finishes late cannot clear a newer one's state. */
    private var actionMark = 0

    /** The socket a running authorisation waits on; [disconnect] closes it to end that wait. */
    @Volatile
    private var pending: LoopbackServer? = null

    /** The refresh an [accessToken] call is waiting for, which [disconnect] cancels. Guarded by [tokenGuard]. */
    @Volatile
    private var tokenInFlight: Job? = null

    /**
     * Makes "no disconnect pending, and this refresh is registered" one step: a
     * disconnect either sees the work (and cancels it) or wins the flag first (and
     * the registration is refused), so no refresh can start behind its back.
     */
    private val tokenGuard = Any()

    private var runningJob: Job? = null

    private val state = MutableStateFlow(readState())
    val account: StateFlow<DriveAccountState> = state.asStateFlow()

    private val running = MutableStateFlow<DriveAction?>(null)
    val action: StateFlow<DriveAction?> = running.asStateFlow()

    private val result = MutableStateFlow<DriveOutcome?>(null)
    val outcome: StateFlow<DriveOutcome?> = result.asStateFlow()

    /** The client id in the store, trimmed; the page shows the same value. */
    val clientId: String get() = store.readClientId().trim()

    /**
     * The whole gate: saves the client the page shows, opens a loopback socket on
     * this device, Google's page in a Custom Tab (or the system browser where
     * there is no Custom Tabs host), takes the code back through the socket after
     * checking it against a random `state`, and trades it for tokens with the PKCE
     * verifier that never left the app.
     *
     * False when the gate is busy — another action, or the cleanup of a disconnect —
     * in which case nothing was read, saved or opened.
     */
    fun signIn(clientId: String, clientSecret: String?): Boolean {
        return act(DriveAction.SignIn) {
            mutex.withLock {
                checkActiveLocked()
                applyClientLocked(clientId, clientSecret)
                val client = clientLocked()
                val attempt = generation
                val verifier = Pkce.verifier()
                val state = randomToken()
                LoopbackServer.open().use { server ->
                    pending = server
                    try {
                        val url = oauth.authorizationUrl(client, server.redirectUri, state, Pkce.challenge(verifier))
                        if (!openBrowser(url)) throw DriveException("No browser accepted the authorisation page")
                        val code = when (val callback = server.awaitCallback(state)) {
                            is LoopbackCallback.Authorized -> callback.code
                            is LoopbackCallback.Denied -> throw DriveException("Authorization was refused: ${callback.error}")
                            LoopbackCallback.TimedOut -> throw DriveException("The browser did not answer within five minutes")
                        }
                        storeLocked(attempt, oauth.exchange(client, code, verifier, server.redirectUri))
                    } finally {
                        pending = null
                    }
                }
                DriveOutcome.SignedIn
            }
        }
    }

    /** Refreshes on purpose, the gate's own check that the refresh token Google gave still works. */
    fun testRefresh(clientId: String, clientSecret: String?): Boolean {
        return act(DriveAction.Refresh) {
            mutex.withLock {
                checkActiveLocked()
                applyClientLocked(clientId, clientSecret)
                val stored = store.readTokens() ?: throw DriveException("Not signed in")
                DriveOutcome.Refreshed(refreshLocked(generation, stored).expiresAtMillis)
            }
        }
    }

    /** Lists the first five entries of the account's root, the read that proves the token and the scope. */
    fun testListRoot(clientId: String, clientSecret: String?): Boolean {
        return act(DriveAction.List) {
            mutex.withLock {
                checkActiveLocked()
                applyClientLocked(clientId, clientSecret)
                DriveOutcome.Listed(api.listRootFiles(tokenLocked(generation)))
            }
        }
    }

    /** Forgets the client secret; runs on [scope], inside the critical section, so a running flow cannot interleave. */
    fun clearClientSecret() {
        scope.launch {
            mutex.withLock {
                store.writeClientSecret(null)
                state.value = readState()
            }
        }
    }

    /**
     * Forgets the account: the tokens go, the client id and secret stay so the
     * gate can be run again without retyping them.
     *
     * The generation is bumped and [disconnectPending] set at once, so a flow
     * that is under way (or a refresh an [accessToken] call is waiting for)
     * cannot hand out or keep what it finds. The in-flight work is then cancelled
     * and the loopback socket closed — that is what lets a running flow leave the
     * critical section — and the cleanup becomes the gate's action, keeping the
     * page busy until the tokens are gone. Because of that barrier no later sign-in
     * can start in front of the cleanup, so this clear can never wipe tokens that
     * belong to a newer account.
     */
    fun disconnect() {
        generation += 1
        synchronized(tokenGuard) {
            disconnectPending = true
            tokenInFlight?.cancel()
            tokenInFlight = null
        }
        actionMark += 1
        runningJob?.cancel()
        runningJob = null
        pending?.let { runCatching { it.close() } }
        pending = null
        result.value = DriveOutcome.SignedOut
        running.value = DriveAction.Disconnect
        val mark = actionMark
        runningJob = scope.launch {
            try {
                mutex.withLock {
                    // A later disconnect cancels this cleanup and owns the clearing itself.
                    if (actionMark == mark) {
                        store.clearTokens()
                        disconnectPending = false
                        state.value = readState()
                    }
                }
            } finally {
                if (actionMark == mark) running.value = null
            }
        }
    }

    /**
     * An access token a later cloud slot can use, refreshed first when it is about
     * to run out — or at once when [forceRefresh] is set, for a token the server
     * has just refused. The refresh is cancelled by [disconnect], and the token is
     * only returned when the account is still the one this call started with: a
     * disconnected account never hands out an old or freshly refreshed token.
     */
    suspend fun accessToken(forceRefresh: Boolean = false): String = mutex.withLock {
        checkActiveLocked()
        val attempt = generation
        val token = tokenWork { tokenLocked(attempt, forceRefresh) }
        if (disconnectPending || generation != attempt) throw CancellationException("Disconnected")
        token
    }

    /**
     * The token that replaces [failedToken], the one a server has just refused.
     *
     * The mutex makes this single-flight: when several requests fail with the
     * same token, the first one here performs the refresh and stores the new
     * token; the others find a token that no longer matches [failedToken] and is
     * still good, and are handed that one without another token request. Only a
     * token that is genuinely still the refused one is refreshed.
     */
    suspend fun replaceAccessToken(failedToken: String?): String = mutex.withLock {
        checkActiveLocked()
        val attempt = generation
        val stored = store.readTokens() ?: throw CancellationException("Not signed in")
        if (failedToken != null && stored.accessToken != failedToken && !stored.expiresWithin(now(), EXPIRY_MARGIN_MILLIS)) {
            return@withLock stored.accessToken
        }
        val token = tokenWork { refreshLocked(attempt, stored).accessToken }
        if (disconnectPending || generation != attempt) throw CancellationException("Disconnected")
        token
    }

    /**
     * Runs one token fetch as a cancellable child job that [disconnect] can find:
     * the lazy start keeps "no disconnect pending" and "this work is registered"
     * one step, so no fetch can begin behind a disconnect's back.
     */
    private suspend fun tokenWork(block: suspend () -> String): String = coroutineScope {
        val work = async(start = CoroutineStart.LAZY) { block() }
        synchronized(tokenGuard) {
            if (disconnectPending) throw CancellationException("Disconnected")
            tokenInFlight = work
        }
        try {
            work.start()
            work.await()
        } finally {
            synchronized(tokenGuard) { if (tokenInFlight === work) tokenInFlight = null }
        }
    }

    /** Runs [block] as the gate's action; false when another one (or a disconnect's cleanup) is still busy. */
    private fun act(action: DriveAction, block: suspend () -> DriveOutcome): Boolean {
        if (running.value != null) return false
        running.value = action
        actionMark += 1
        val mark = actionMark
        runningJob = scope.launch {
            try {
                val done = block()
                // A cancelled flow can still reach its end (a blocking call is not a suspension point),
                // so what it found is only reported while it is still the action the page waits for.
                if (actionMark == mark) result.value = done
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: DriveException) {
                if (actionMark == mark) result.value = DriveOutcome.Failed(error.message.orEmpty())
            } catch (error: IOException) {
                if (actionMark == mark) result.value = DriveOutcome.Failed(error.message ?: error.javaClass.simpleName)
            } finally {
                if (actionMark == mark) running.value = null
            }
        }
        return true
    }

    /**
     * Takes what the page shows into the store. Another client id drops tokens
     * granted to the old one, which Google would refuse anyway; a blank id leaves
     * the stored one alone (the page does not let an action start without one),
     * and a blank secret keeps the stored one, which the field never shows back.
     */
    private fun applyClientLocked(clientId: String, clientSecret: String?) {
        val id = clientId.trim()
        if (id.isNotEmpty()) {
            if (id != store.readClientId().trim()) store.clearTokens()
            store.writeClientId(id)
        }
        if (!clientSecret.isNullOrBlank()) store.writeClientSecret(clientSecret.trim())
        state.value = readState()
    }

    private fun clientLocked(): DriveClient {
        val id = store.readClientId().trim()
        if (id.isEmpty()) throw DriveException("Client ID is not set")
        return DriveClient(id, store.readClientSecret()?.takeIf { it.isNotBlank() })
    }

    /** The token to send now: the stored one while it lasts, otherwise — or when asked — a fresh one from the refresh token. */
    private suspend fun tokenLocked(attempt: Int, forceRefresh: Boolean = false): String {
        val stored = store.readTokens() ?: throw DriveException("Not signed in")
        return if (forceRefresh || stored.expiresWithin(now(), EXPIRY_MARGIN_MILLIS)) refreshLocked(attempt, stored).accessToken else stored.accessToken
    }

    private suspend fun refreshLocked(attempt: Int, current: DriveTokens): DriveTokens {
        val client = clientLocked()
        val fresh = oauth.refresh(client, current)
        storeLocked(attempt, fresh)
        return fresh
    }

    /** Refuses work that was started before a [disconnect] but only reached the critical section after it. */
    private fun checkActiveLocked() {
        if (disconnectPending) throw CancellationException("Disconnected")
    }

    /**
     * Persists what a flow fetched, in the same critical section it was fetched
     * for: the generation is re-checked here, and so is a disconnect that has just
     * been asked for, so a flow started before it cannot keep what it found.
     */
    private fun storeLocked(attempt: Int, tokens: DriveTokens) {
        if (disconnectPending || generation != attempt) throw CancellationException("Disconnected")
        store.writeTokens(tokens)
        state.value = readState()
    }

    private fun readState(): DriveAccountState {
        val tokens = store.readTokens()
        return DriveAccountState(
            hasClientSecret = store.readClientSecret() != null,
            connected = tokens != null,
            email = tokens?.email,
            expiresAtMillis = tokens?.expiresAtMillis,
        )
    }
}

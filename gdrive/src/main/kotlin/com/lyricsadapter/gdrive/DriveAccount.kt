package com.lyricsadapter.gdrive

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

/** The one action the page is running, so its buttons wait for it. */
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
 * for the lock — it has to cancel and close first, which is what makes a waiting
 * flow leave the section — so its own state change is queued behind the flow and
 * therefore always lands after whatever that flow managed to store.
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

    /** Bumped inside the critical section by [disconnect]: a flow started before it must not keep what it fetched. */
    @Volatile
    private var generation = 0

    /** Set by every action, so a cancelled one that finishes late cannot clear a newer one's state. */
    private var actionMark = 0

    /** The socket a running authorisation waits on; [disconnect] closes it to end that wait. */
    @Volatile
    private var pending: LoopbackServer? = null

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
     */
    fun signIn(clientId: String, clientSecret: String?) {
        act(DriveAction.SignIn) {
            mutex.withLock {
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
    fun testRefresh(clientId: String, clientSecret: String?) {
        act(DriveAction.Refresh) {
            mutex.withLock {
                applyClientLocked(clientId, clientSecret)
                val stored = store.readTokens() ?: throw DriveException("Not signed in")
                DriveOutcome.Refreshed(refreshLocked(stored).expiresAtMillis)
            }
        }
    }

    /** Lists the first five entries of the account's root, the read that proves the token and the scope. */
    fun testListRoot(clientId: String, clientSecret: String?) {
        act(DriveAction.List) {
            mutex.withLock {
                applyClientLocked(clientId, clientSecret)
                DriveOutcome.Listed(api.listRootFiles(tokenLocked()))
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
     * Cancelling and closing come first because they are what lets a running flow
     * leave the critical section; the state change is then queued behind it, so a
     * token a cancelled attempt still manages to write is cleared after it.
     */
    fun disconnect() {
        actionMark += 1
        runningJob?.cancel()
        runningJob = null
        pending?.let { runCatching { it.close() } }
        pending = null
        running.value = null
        result.value = DriveOutcome.SignedOut
        scope.launch {
            mutex.withLock {
                generation += 1
                store.clearTokens()
                state.value = readState()
            }
        }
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

    /** The token to send now: the stored one while it lasts, otherwise a fresh one from the refresh token. */
    private suspend fun tokenLocked(): String {
        val stored = store.readTokens() ?: throw DriveException("Not signed in")
        return if (stored.expiresWithin(now(), EXPIRY_MARGIN_MILLIS)) refreshLocked(stored).accessToken else stored.accessToken
    }

    private suspend fun refreshLocked(current: DriveTokens): DriveTokens {
        val client = clientLocked()
        val attempt = generation
        val fresh = oauth.refresh(client, current)
        storeLocked(attempt, fresh)
        return fresh
    }

    /**
     * Persists what a flow fetched, in the same critical section it was fetched
     * for: the generation is re-checked here, so a flow started before a
     * disconnect cannot keep what it found.
     */
    private fun storeLocked(attempt: Int, tokens: DriveTokens) {
        if (generation != attempt) throw CancellationException("Disconnected")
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

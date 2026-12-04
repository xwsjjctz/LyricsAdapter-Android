package com.lyricsadapter.gdrive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLDecoder
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The account's critical section, end to end: the "browser" is this test (it
 * calls the loopback back), the token endpoint is a MockWebServer, and the store
 * records every call in order — so a write that lands after a clear, or a token
 * stored for a client the page has already replaced, would be visible.
 */
class DriveAccountTest {
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = FakeStore()

    @BeforeTest
    fun start() = server.start()

    @AfterTest
    fun stop() {
        scope.cancel()
        server.close()
    }

    @Test
    fun `signs in through the loopback the fake browser opens`() = runBlocking {
        store.clientSecret = null
        server.enqueue(MockResponse.Builder().code(200).body(tokenResponse()).build())
        val account = account(scope) { url ->
            val page = url.toHttpUrl()
            val state = page.queryParameter("state")!!
            val redirect = page.queryParameter("redirect_uri")!!
            scope.launch(Dispatchers.IO) { callback(redirect, state, code = "4/code-1") }
            true
        }

        account.signIn("client-1", "secret-1")
        val outcome = awaitDone(account)

        assertEquals(DriveOutcome.SignedIn, outcome)
        assertEquals("client-1", store.clientId)
        assertEquals("secret-1", store.clientSecret)
        assertEquals("access-1", store.tokens?.accessToken)
        assertEquals("refresh-1", store.tokens?.refreshToken)
        assertEquals("someone@example.com", store.tokens?.email)
        assertEquals(true, account.account.value.connected)
        val form = formOf(server.takeRequest().body?.utf8().orEmpty())
        assertEquals("authorization_code", form["grant_type"])
        assertEquals("4/code-1", form["code"])
        assertTrue(!form["code_verifier"].isNullOrBlank(), "the exchange must send the verifier")
        assertTrue(form["redirect_uri"]!!.startsWith("http://127.0.0.1:"), form["redirect_uri"]!!)
    }

    @Test
    fun `a disconnect clears the tokens the running refresh still writes, after it wrote them`() = runBlocking {
        store.tokens = DriveTokens("old-access", "refresh-1", expiresAtMillis = 0, email = "someone@example.com")
        store.writeGate = FakeStore.Gate()
        server.enqueue(MockResponse.Builder().code(200).body(tokenResponse(access = "new-access")).build())
        val account = account(scope) { true }

        account.testRefresh("client-1", null)
        // The store is now being written from inside the critical section, which the disconnect cannot enter.
        assertTrue(store.writeGate!!.entered.await(10, TimeUnit.SECONDS), "the refresh must reach the token write")
        account.disconnect()
        store.writeGate!!.release.countDown()

        withTimeout(11_000) { while (store.tokens != null) delay(10) }
        assertEquals(listOf("tokens", "clear"), store.calls.filter { it == "tokens" || it == "clear" })
        assertEquals(DriveOutcome.SignedOut, account.outcome.value)
        assertEquals(false, account.account.value.connected)
        assertEquals(1, server.requestCount, "only the one refresh the disconnect interrupted")
    }

    @Test
    fun `another client id drops the tokens before the action reads them`() = runBlocking {
        store.tokens = DriveTokens("old-access", "refresh-1", expiresAtMillis = 2_000_000, email = "someone@example.com")
        val account = account(scope) { true }

        account.testListRoot("client-2", null)

        assertEquals(DriveOutcome.Failed("Not signed in"), awaitDone(account))
        assertEquals("client-2", store.clientId)
        assertEquals(null, store.tokens)
        assertEquals(0, server.requestCount, "no request may carry a token granted to the old client")
    }

    @Test
    fun `clearing the secret is serialised behind a running flow`() = runBlocking {
        store.tokens = DriveTokens("old-access", "refresh-1", expiresAtMillis = 0, email = "someone@example.com")
        store.writeGate = FakeStore.Gate()
        server.enqueue(MockResponse.Builder().code(200).body(tokenResponse(access = "new-access")).build())
        val account = account(scope) { true }

        account.testRefresh("client-1", null)
        assertTrue(store.writeGate!!.entered.await(10, TimeUnit.SECONDS), "the refresh must reach the token write")
        account.clearClientSecret()
        store.writeGate!!.release.countDown()

        withTimeout(11_000) { while (store.clientSecret != null) delay(10) }
        assertEquals(listOf("tokens", "secret"), store.calls.filter { it == "tokens" || it == "secret" })
        assertEquals("new-access", store.tokens?.accessToken)
        assertEquals(false, account.account.value.hasClientSecret)
    }

    @Test
    fun `with no client id anywhere the action fails before a browser is opened`() = runBlocking {
        store.clientId = ""
        store.clientSecret = null
        var opened = false
        val account = account(scope) {
            opened = true
            true
        }

        account.signIn("   ", null)

        assertEquals(DriveOutcome.Failed("Client ID is not set"), awaitDone(account))
        assertEquals(false, opened)
        assertEquals("", store.clientId)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `lists the root with the stored access token`() = runBlocking {
        store.tokens = DriveTokens("access-1", "refresh-1", expiresAtMillis = 2_000_000, email = "someone@example.com")
        server.enqueue(MockResponse.Builder().code(200).body("""{"files":[{"id":"1","name":"Song.flac"}]}""").build())
        val account = account(scope) { true }

        account.testListRoot("client-1", null)

        assertEquals(DriveOutcome.Listed(listOf(DriveFile("1", "Song.flac", null))), awaitDone(account))
        assertEquals("Bearer access-1", server.takeRequest().headers["Authorization"])
    }

    @Test
    fun `an access token that is about to expire is refreshed before it is handed out`() = runBlocking {
        store.tokens = DriveTokens("old-access", "refresh-1", expiresAtMillis = 1_000_000, email = "someone@example.com")
        server.enqueue(MockResponse.Builder().code(200).body(tokenResponse(access = "new-access", refresh = null)).build())
        val account = account(scope) { true }

        assertEquals("new-access", account.accessToken())
        assertEquals("new-access", store.tokens?.accessToken)
        assertEquals("refresh-1", store.tokens?.refreshToken)
        assertEquals("refresh_token", formOf(server.takeRequest().body?.utf8().orEmpty())["grant_type"])
    }

    @Test
    fun `a disconnect's cleanup cannot clear the tokens of a sign-in that follows it`() = runBlocking {
        // A refresh holds the critical section, so the disconnect's cleanup has to queue behind it.
        store.tokens = DriveTokens("old-access", "refresh-1", expiresAtMillis = 0, email = "someone@example.com")
        store.writeGate = FakeStore.Gate()
        server.enqueue(MockResponse.Builder().code(200).body(tokenResponse(access = "refresh-access")).build())
        var browserOpened = 0
        val account = account(scope) { url ->
            browserOpened += 1
            val page = url.toHttpUrl()
            val redirect = page.queryParameter("redirect_uri")!!
            val state = page.queryParameter("state")!!
            scope.launch(Dispatchers.IO) { callback(redirect, state, code = "4/fresh-code") }
            true
        }

        account.testRefresh("client-1", null)
        assertTrue(store.writeGate!!.entered.await(10, TimeUnit.SECONDS), "the refresh must reach the token write")

        account.disconnect()
        // The gate stays busy until the cleanup has cleared: nothing can start in front of it.
        assertEquals(DriveAction.Disconnect, account.action.value)
        account.signIn("client-1", "secret-1")
        assertEquals(0, browserOpened, "a sign-in asked for during the cleanup must not run")

        store.writeGate!!.release.countDown()
        withTimeout(11_000) { account.action.first { it == null } }
        assertEquals(null, store.tokens, "the tokens of the account that was disconnected are gone")

        // Now a sign-in runs to its end, and nothing can clear what it stored.
        server.enqueue(MockResponse.Builder().code(200).body(tokenResponse(access = "access-2")).build())
        account.signIn("client-1", "secret-1")
        assertEquals(DriveOutcome.SignedIn, awaitDone(account))
        assertEquals("access-2", store.tokens?.accessToken)
        delay(200)
        assertEquals("access-2", store.tokens?.accessToken, "no late cleanup may wipe the new sign-in's tokens")
    }

    @Test
    fun `a disconnect cancels the refresh an access token call is waiting for`() = runBlocking {
        store.tokens = DriveTokens("old-access", "refresh-1", expiresAtMillis = 0, email = "someone@example.com")
        store.writeGate = FakeStore.Gate()
        server.enqueue(MockResponse.Builder().code(200).body(tokenResponse(access = "new-access")).build())
        val account = account(scope) { true }

        val caller = async(Dispatchers.Default) { runCatching { account.accessToken() } }
        assertTrue(store.writeGate!!.entered.await(10, TimeUnit.SECONDS), "the refresh must reach the token write")

        account.disconnect()
        store.writeGate!!.release.countDown()

        val result = caller.await()
        assertTrue(result.isFailure, "a disconnected account must not hand out a token: ${result.getOrNull()}")
        assertTrue(
            result.exceptionOrNull() is CancellationException,
            "the refresh must be cancelled, not return a token: ${result.exceptionOrNull()}",
        )
        withTimeout(11_000) { account.action.first { it == null } }
        assertEquals(null, store.tokens, "the cancelled refresh must not leave a token behind")
        assertEquals(DriveOutcome.SignedOut, account.outcome.value)
    }

    @Test
    fun `concurrent 401s share one token refresh`() = runBlocking {
        store.tokens = DriveTokens("old-access", "refresh-1", expiresAtMillis = 2_000_000, email = "someone@example.com")
        server.enqueue(MockResponse.Builder().code(200).body(tokenResponse(access = "new-access", refresh = null)).build())
        val account = account(scope) { true }

        val first = async(Dispatchers.Default) { runCatching { account.replaceAccessToken("old-access") } }
        val second = async(Dispatchers.Default) { runCatching { account.replaceAccessToken("old-access") } }

        assertEquals("new-access", first.await().getOrThrow())
        assertEquals("new-access", second.await().getOrThrow())
        assertEquals("new-access", store.tokens?.accessToken)
        assertEquals(1, server.requestCount, "the second refusal finds the token already replaced and asks for nothing")
    }

    @Test
    fun `replacing a token that was already renewed asks for nothing`() = runBlocking {
        store.tokens = DriveTokens("newer-access", "refresh-1", expiresAtMillis = 2_000_000, email = "someone@example.com")
        val account = account(scope) { true }

        assertEquals("newer-access", account.replaceAccessToken("stale-access"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `an access token asked for after a disconnect is refused`() = runBlocking {
        store.tokens = DriveTokens("old-access", "refresh-1", expiresAtMillis = 2_000_000, email = "someone@example.com")
        val account = account(scope) { true }

        account.disconnect()
        val result = runCatching { account.accessToken() }

        assertTrue(result.exceptionOrNull() is CancellationException, "nothing may be handed out: ${result.getOrNull()}")
        withTimeout(11_000) { account.action.first { it == null } }
        assertEquals(null, store.tokens)
    }

    private fun account(scope: CoroutineScope, openBrowser: (String) -> Boolean) = DriveAccount(
        store = store,
        scope = scope,
        openBrowser = openBrowser,
        oauth = GoogleDriveOAuth(tokenEndpoint = server.url("/token").toString(), now = { 1_000_000L }),
        api = DriveApi(filesEndpoint = server.url("/files").toString()),
        now = { 1_000_000L },
    )

    /** Completes once the account has finished an action, whether or not it had already started when this was called. */
    private suspend fun awaitDone(account: DriveAccount): DriveOutcome = withTimeout(11_000) {
        account.action.first { it == null && account.outcome.value != null }
        account.outcome.value!!
    }

    /** Plays the browser: opens the redirect the authorisation page named, on the port the app is listening on. */
    private fun callback(redirectUri: String, state: String, code: String) {
        val url = redirectUri.toHttpUrl()
        Socket().use { socket ->
            socket.connect(InetSocketAddress(url.host, url.port), 5_000)
            socket.getOutputStream().apply {
                write("GET ${url.encodedPath}?code=$code&state=$state HTTP/1.1\r\nHost: ${url.host}\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            BufferedInputStream(socket.getInputStream()).readBytes()
        }
    }

    private fun formOf(body: String): Map<String, String> = body.split('&').associate { field ->
        URLDecoder.decode(field.substringBefore('='), "UTF-8") to URLDecoder.decode(field.substringAfter('=', ""), "UTF-8")
    }

    /** A token response of the shape Google sends, cut down to the fields the app reads. */
    private fun tokenResponse(access: String = "access-1", refresh: String? = "refresh-1", lifetime: Int = 3599): String {
        val fields = listOfNotNull(
            "\"access_token\":\"$access\"",
            "\"expires_in\":$lifetime",
            "\"id_token\":\"${idToken("someone@example.com")}\"",
            refresh?.let { "\"refresh_token\":\"$it\"" },
        )
        return fields.joinToString(",", "{", "}")
    }

    private fun idToken(email: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"RS256","typ":"JWT"}""".toByteArray())
        val claims = encoder.encodeToString("""{"iss":"https://accounts.google.com","email":"$email"}""".toByteArray())
        return "$header.$claims.signature"
    }

    /** A store in memory that records every call, and can hold the token write so a disconnect runs into it. */
    private class FakeStore : DriveAccountStore {
        class Gate {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
        }

        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

        @Volatile
        var clientId = "client-1"

        @Volatile
        var clientSecret: String? = "secret-1"

        @Volatile
        var tokens: DriveTokens? = null

        @Volatile
        var writeGate: Gate? = null

        override fun readClientId(): String = clientId

        override fun writeClientId(clientId: String) {
            calls += "clientId"
            this.clientId = clientId
        }

        override fun readClientSecret(): String? = clientSecret

        override fun writeClientSecret(clientSecret: String?) {
            calls += "secret"
            this.clientSecret = clientSecret
        }

        override fun readTokens(): DriveTokens? = tokens

        override fun writeTokens(tokens: DriveTokens) {
            calls += "tokens"
            writeGate?.let { gate ->
                gate.entered.countDown()
                gate.release.await()
            }
            this.tokens = tokens
        }

        override fun clearTokens() {
            calls += "clear"
            tokens = null
        }
    }
}

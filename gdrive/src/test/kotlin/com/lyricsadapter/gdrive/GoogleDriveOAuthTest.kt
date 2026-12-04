package com.lyricsadapter.gdrive

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URLDecoder
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GoogleDriveOAuthTest {
    private val tokens = MockWebServer()

    /** A token response of the shape Google sends, cut down to the fields the app reads. */
    private fun tokenResponse(access: String = "access-1", refresh: String? = "refresh-1", lifetime: Int = 3599): String {
        val fields = listOfNotNull(
            "\"access_token\":\"$access\"",
            "\"expires_in\":$lifetime",
            "\"scope\":\"$DRIVE_SCOPES\"",
            "\"token_type\":\"Bearer\"",
            "\"id_token\":\"${idToken("someone@example.com")}\"",
            refresh?.let { "\"refresh_token\":\"$it\"" },
        )
        return fields.joinToString(",", "{", "}")
    }

    /** An id_token of the shape Google sends: header.claims.signature, the claims base64url JSON. */
    private fun idToken(email: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"RS256","typ":"JWT"}""".toByteArray())
        val claims = encoder.encodeToString("""{"iss":"https://accounts.google.com","email":"$email","email_verified":true}""".toByteArray())
        return "$header.$claims.signature"
    }

    @BeforeTest
    fun start() = tokens.start()

    @AfterTest
    fun stop() = tokens.close()

    /** The app never contacts the authorisation endpoint itself (the browser does), so only the token one is redirected. */
    private fun oauth(now: () -> Long = { 1_000_000L }) = GoogleDriveOAuth(tokenEndpoint = tokens.url("/token").toString(), now = now)

    private fun formOf(body: String): Map<String, String> = body.split('&').associate { field ->
        URLDecoder.decode(field.substringBefore('='), "UTF-8") to URLDecoder.decode(field.substringAfter('=', ""), "UTF-8")
    }

    @Test
    fun `the authorisation address asks for a code with PKCE and an offline refresh token`() {
        val url = GoogleDriveOAuth().authorizationUrl(
            client = DriveClient("123.apps.googleusercontent.com"),
            redirectUri = "http://127.0.0.1:45678/gdrive-auth",
            state = "state-1",
            codeChallenge = "challenge-1",
        ).toHttpUrl()

        assertEquals("https://accounts.google.com/o/oauth2/v2/auth", "${url.scheme}://${url.host}${url.encodedPath}")
        assertEquals("123.apps.googleusercontent.com", url.queryParameter("client_id"))
        assertEquals("http://127.0.0.1:45678/gdrive-auth", url.queryParameter("redirect_uri"))
        assertEquals("code", url.queryParameter("response_type"))
        assertEquals(DRIVE_SCOPES, url.queryParameter("scope"))
        assertEquals("challenge-1", url.queryParameter("code_challenge"))
        assertEquals("S256", url.queryParameter("code_challenge_method"))
        assertEquals("state-1", url.queryParameter("state"))
        assertEquals("offline", url.queryParameter("access_type"))
        assertEquals("consent", url.queryParameter("prompt"))
    }

    @Test
    fun `exchanging the code sends the verifier and reads the tokens and the account address`() = runTest {
        tokens.enqueue(MockResponse.Builder().code(200).body(tokenResponse()).build())

        val result = oauth().exchange(
            client = DriveClient("123.apps.googleusercontent.com", "the-secret"),
            code = "4/authorised-code",
            codeVerifier = "the-verifier",
            redirectUri = "http://127.0.0.1:45678/gdrive-auth",
        )

        val request = tokens.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/token", request.url.encodedPath)
        val form = formOf(request.body?.utf8().orEmpty())
        assertEquals("authorization_code", form["grant_type"])
        assertEquals("123.apps.googleusercontent.com", form["client_id"])
        assertEquals("the-secret", form["client_secret"])
        assertEquals("4/authorised-code", form["code"])
        assertEquals("the-verifier", form["code_verifier"])
        assertEquals("http://127.0.0.1:45678/gdrive-auth", form["redirect_uri"])

        assertEquals("access-1", result.accessToken)
        assertEquals("refresh-1", result.refreshToken)
        assertEquals(1_000_000L + 3_599_000L, result.expiresAtMillis)
        assertEquals("someone@example.com", result.email)
    }

    @Test
    fun `a client without a secret leaves the field out`() = runTest {
        tokens.enqueue(MockResponse.Builder().code(200).body(tokenResponse()).build())

        oauth().exchange(DriveClient("123.apps.googleusercontent.com"), "code", "verifier", "http://127.0.0.1:1/gdrive-auth")

        val form = formOf(tokens.takeRequest().body?.utf8().orEmpty())
        assertFalse(form.containsKey("client_secret"), form.toString())
    }

    @Test
    fun `refreshing keeps the stored refresh token and address when Google sends neither`() = runTest {
        tokens.enqueue(MockResponse.Builder().code(200).body(tokenResponse(access = "access-2", refresh = null)).build())

        val result = oauth().refresh(
            DriveClient("123.apps.googleusercontent.com"),
            DriveTokens("access-1", "refresh-1", expiresAtMillis = 0, email = "someone@example.com"),
        )

        val form = formOf(tokens.takeRequest().body?.utf8().orEmpty())
        assertEquals("refresh_token", form["grant_type"])
        assertEquals("refresh-1", form["refresh_token"])
        assertEquals("access-2", result.accessToken)
        assertEquals("refresh-1", result.refreshToken)
        assertEquals("someone@example.com", result.email)
    }

    @Test
    fun `a refusal carries Google's own words and nothing the app sent`() = runTest {
        tokens.enqueue(
            MockResponse.Builder().code(400)
                .body("""{"error":"invalid_grant","error_description":"Bad Request"}""").build(),
        )

        val error = assertFailsWith<DriveException> {
            oauth().exchange(DriveClient("123.apps.googleusercontent.com"), "4/secret-code", "the-verifier", "http://127.0.0.1:1/gdrive-auth")
        }

        assertTrue(error.message!!.startsWith("Token request failed: 400"), error.message!!)
        assertTrue(error.message!!.contains("invalid_grant"), error.message!!)
        assertFalse(error.message!!.contains("secret-code"), error.message!!)
        assertFalse(error.message!!.contains("the-verifier"), error.message!!)
    }

    @Test
    fun `a token response without an access token is refused`() = runTest {
        tokens.enqueue(MockResponse.Builder().code(200).body("""{"expires_in":3599}""").build())

        val error = assertFailsWith<DriveException> {
            oauth().exchange(DriveClient("123.apps.googleusercontent.com"), "code", "verifier", "http://127.0.0.1:1/gdrive-auth")
        }

        assertEquals("Token response carried no access_token", error.message)
    }

    @Test
    fun `an address is read from an id_token payload, and a damaged one gives none`() {
        assertEquals("someone@example.com", emailFromIdToken(idToken("someone@example.com")))
        assertNull(emailFromIdToken(null))
        assertNull(emailFromIdToken("not-a-jwt"))
        assertNull(emailFromIdToken("header.not-base64-json.signature"))
    }

    @Test
    fun `a token that is about to run out is worth refreshing`() {
        val token = DriveTokens("access", "refresh", expiresAtMillis = 1_000_000L)

        assertFalse(token.expiresWithin(nowMillis = 400_000L, marginMillis = 60_000L))
        assertTrue(token.expiresWithin(nowMillis = 960_000L, marginMillis = 60_000L))
        assertTrue(token.expiresWithin(nowMillis = 1_000_000L, marginMillis = 60_000L))
    }
}

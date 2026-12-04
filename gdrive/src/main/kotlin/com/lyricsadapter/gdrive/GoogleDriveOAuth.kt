package com.lyricsadapter.gdrive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/** Where Google's authorisation page lives. */
internal const val AUTHORIZATION_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"

/** Where codes and refresh tokens are traded for an access token. */
internal const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"

/**
 * The M0 scopes: read the whole Drive (which a Desktop client may be granted,
 * unlike the mobile SDK's `drive.file`), the account's address, and its email.
 */
const val DRIVE_SCOPES = "https://www.googleapis.com/auth/drive.readonly openid email"

/**
 * The Desktop OAuth client the app is lent: desktop's own, so the user needs no
 * Google Cloud project of their own. A Desktop client may carry a secret, shown
 * for clients created as "Desktop app" before Google stopped issuing them.
 */
data class DriveClient(val clientId: String, val clientSecret: String? = null)

/**
 * What a code exchange or a refresh gave. Google sends the refresh token only
 * when it first grants the app, so a refresh keeps the stored one.
 */
data class DriveTokens(
    val accessToken: String,
    val refreshToken: String?,
    val expiresAtMillis: Long,
    val email: String? = null,
    val scope: String? = null,
) {
    /** True when less than [marginMillis] of the token is left, when it is worth refreshing before a request uses it. */
    fun expiresWithin(nowMillis: Long, marginMillis: Long): Boolean = expiresAtMillis - marginMillis <= nowMillis
}

/** A request Google refused or could not answer, with a message for people; it never carries a token or a code. */
open class DriveException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * OAuth 2.0's authorisation code flow with PKCE for a Desktop client, as RFC
 * 8252 §7.3 prescribes for an app that is not a browser: the authorisation page
 * opens in the system browser, and Google sends the code back to a socket on
 * 127.0.0.1 that this app opened ([LoopbackServer]), matched by `state`, and
 * useless to anyone without the verifier.
 *
 * Endpoints and the clock are parameters so tests can point them elsewhere.
 */
class GoogleDriveOAuth(
    http: OkHttpClient = OkHttpClient(),
    private val authorizationEndpoint: String = AUTHORIZATION_ENDPOINT,
    private val tokenEndpoint: String = TOKEN_ENDPOINT,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val http = http

    /**
     * The address to open in the browser. `access_type=offline` asks for a
     * refresh token, and `prompt=consent` makes Google send one even to an
     * account that has authorised this client before.
     */
    fun authorizationUrl(
        client: DriveClient,
        redirectUri: String,
        state: String,
        codeChallenge: String,
        scope: String = DRIVE_SCOPES,
    ): String = authorizationEndpoint.toHttpUrl().newBuilder()
        .addQueryParameter("client_id", client.clientId)
        .addQueryParameter("redirect_uri", redirectUri)
        .addQueryParameter("response_type", "code")
        .addQueryParameter("scope", scope)
        .addQueryParameter("code_challenge", codeChallenge)
        .addQueryParameter("code_challenge_method", "S256")
        .addQueryParameter("state", state)
        .addQueryParameter("access_type", "offline")
        .addQueryParameter("prompt", "consent")
        .build()
        .toString()

    /**
     * Trades the code the loopback received for tokens. Sending the verifier is
     * what proves the code came back to the app that asked for it.
     */
    suspend fun exchange(client: DriveClient, code: String, codeVerifier: String, redirectUri: String): DriveTokens = postToken(
        buildList {
            add("client_id" to client.clientId)
            client.clientSecret?.takeIf { it.isNotBlank() }?.let { add("client_secret" to it) }
            add("code" to code)
            add("code_verifier" to codeVerifier)
            add("redirect_uri" to redirectUri)
            add("grant_type" to "authorization_code")
        },
    )

    /**
     * A new access token from the stored refresh token. Google sometimes sends a
     * new refresh token; when it does not, the stored one stays valid, and the
     * account address is kept from the first consent.
     */
    suspend fun refresh(client: DriveClient, tokens: DriveTokens): DriveTokens {
        val refreshToken = tokens.refreshToken ?: throw DriveException("No refresh token is stored")
        val fresh = postToken(
            buildList {
                add("client_id" to client.clientId)
                client.clientSecret?.takeIf { it.isNotBlank() }?.let { add("client_secret" to it) }
                add("refresh_token" to refreshToken)
                add("grant_type" to "refresh_token")
            },
        )
        return fresh.copy(refreshToken = fresh.refreshToken ?: refreshToken, email = fresh.email ?: tokens.email)
    }

    private suspend fun postToken(fields: List<Pair<String, String>>): DriveTokens = withContext(Dispatchers.IO) {
        val body = FormBody.Builder().apply { fields.forEach { (name, value) -> add(name, value) } }.build()
        val request = Request.Builder().url(tokenEndpoint).post(body).header("Accept", "application/json").build()
        val (status, text) = try {
            http.newCall(request).execute().use { it.code to it.body.string() }
        } catch (error: IOException) {
            throw DriveException(error.message ?: error.javaClass.simpleName, error)
        }
        if (status !in 200..299) throw DriveException("Token request failed: $status${describeError(text)}")
        val json = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: throw DriveException("Invalid token response")
        val accessToken = json.string("access_token") ?: throw DriveException("Token response carried no access_token")
        val lifetimeSeconds = json.string("expires_in")?.toLongOrNull() ?: 0L
        DriveTokens(
            accessToken = accessToken,
            refreshToken = json.string("refresh_token"),
            expiresAtMillis = now() + lifetimeSeconds * 1000L,
            email = emailFromIdToken(json.string("id_token")),
            scope = json.string("scope"),
        )
    }
}

package com.lyricsadapter.gdrive

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** 256 random bits: 32 bytes, which base64url turns into the 43 characters RFC 7636 §4.1 asks for at least. */
private const val TOKEN_BYTES = 32

/**
 * A random base64url token of the kind OAuth needs twice: PKCE's code verifier
 * and the `state` the authorisation page echoes back (RFC 6749 §10.12). Both
 * must be unguessable, and neither is derived from anything the app already has.
 */
fun randomToken(random: SecureRandom = SecureRandom()): String {
    val bytes = ByteArray(TOKEN_BYTES)
    random.nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/**
 * RFC 7636 (PKCE) with the S256 method: the app keeps a random verifier and
 * Google receives only its SHA-256 hash, so an authorisation code read off the
 * redirect by something else is useless without the verifier, which never
 * leaves the app.
 */
object Pkce {
    /** A fresh code verifier: a [randomToken], the shortest length RFC 7636 §4.1 allows. */
    fun verifier(random: SecureRandom = SecureRandom()): String = randomToken(random)

    /** BASE64URL-ENCODE(SHA256(ASCII(verifier))), RFC 7636 §4.2. */
    fun challenge(verifier: String): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
}

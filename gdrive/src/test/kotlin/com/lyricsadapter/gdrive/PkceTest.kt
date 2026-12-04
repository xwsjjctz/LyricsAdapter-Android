package com.lyricsadapter.gdrive

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PkceTest {
    /**
     * The verifier RFC 7636's example shape has (43 unreserved characters) and
     * the challenge Node prints for it, the value Google must receive:
     * `node -e 'console.log(createHash("sha256").update(v,"ascii").digest("base64url"))'`.
     */
    private val verifier = "dBjftJeZ4G5MDW7l3Rt9L1V-WVtvzGfKZ2tBW-12345"

    @Test
    fun `the challenge is the SHA-256 of the verifier in base64url without padding`() {
        assertEquals("DNuxKJ0hqXu2K9h0qER5wcdYEJN0uJKzu8cHBR0N7k8", Pkce.challenge(verifier))
    }

    @Test
    fun `a fresh verifier is 43 unreserved characters and never repeats`() {
        val first = Pkce.verifier()
        val second = Pkce.verifier()

        assertEquals(43, first.length)
        assertTrue(first.all { it.isLetterOrDigit() || it == '-' || it == '_' }, "unexpected characters in $first")
        assertNotEquals(first, second)
        assertEquals(first, first.trim())
    }

    @Test
    fun `a state is as unguessable as a verifier`() {
        val first = randomToken()
        assertEquals(43, first.length)
        assertNotEquals(first, randomToken())
        assertNotEquals(Pkce.challenge(first), Pkce.challenge(randomToken()))
    }
}

package com.lyricsadapter.gdrive

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DriveApiTest {
    private val server = MockWebServer()

    @BeforeTest
    fun start() = server.start()

    @AfterTest
    fun stop() = server.close()

    private fun api() = DriveApi(filesEndpoint = server.url("/drive/v3/files").toString())

    @Test
    fun `lists the first five entries of the root with the access token`() = runTest {
        server.enqueue(
            MockResponse.Builder().code(200)
                .body("""{"files":[{"id":"1","name":"Song.flac","mimeType":"audio/flac"},{"id":"2","name":"Album","mimeType":"application/vnd.google-apps.folder"}]}""")
                .build(),
        )

        val files = api().listRootFiles("access-1")

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/drive/v3/files", request.url.encodedPath)
        assertEquals("5", request.url.queryParameter("pageSize"))
        assertEquals("files(id,name,mimeType)", request.url.queryParameter("fields"))
        assertEquals("Bearer access-1", request.headers["Authorization"])
        assertEquals(
            listOf(
                DriveFile("1", "Song.flac", "audio/flac"),
                DriveFile("2", "Album", "application/vnd.google-apps.folder"),
            ),
            files,
        )
    }

    @Test
    fun `an empty root lists nothing`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("""{"files":[]}""").build())

        assertEquals(emptyList(), api().listRootFiles("access-1"))
    }

    @Test
    fun `a refused token is reported with Google's own words, never the token`() = runTest {
        server.enqueue(
            MockResponse.Builder().code(401)
                .body("""{"error":{"code":401,"message":"Request had invalid authentication credentials."}}""").build(),
        )

        val error = assertFailsWith<DriveException> { api().listRootFiles("access-1") }

        assertTrue(error.message!!.startsWith("Drive request failed: 401"), error.message!!)
        assertTrue(error.message!!.contains("invalid authentication credentials"), error.message!!)
        assertFalse(error.message!!.contains("access-1"), error.message!!)
    }

    @Test
    fun `a response without a file list is refused`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("""{"kind":"drive#fileList"}""").build())

        val error = assertFailsWith<DriveException> { api().listRootFiles("access-1") }

        assertEquals("Invalid files.list response", error.message)
    }
}

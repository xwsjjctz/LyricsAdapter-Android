package com.lyricsadapter.gdrive

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class DriveApiTest {
    private val server = MockWebServer()

    @BeforeTest
    fun start() = server.start()

    @AfterTest
    fun stop() = server.close()

    /** No real waiting in tests: the backoff list is what the production client uses, shortened to a millisecond. */
    private fun api(retries: Int = 3) = DriveApi(
        filesEndpoint = server.url("/drive/v3/files").toString(),
        retryDelays = List(retries) { 1.milliseconds },
    )

    private fun files(vararg entries: String, next: String? = null): MockResponse {
        val token = next?.let { ""","nextPageToken":"$it"""" } ?: ""
        return MockResponse.Builder().code(200).body("""{"files":[${entries.joinToString(",")}]$token}""").build()
    }

    private fun file(id: String, name: String, mime: String = "audio/flac", extra: String = "") =
        """{"id":"$id","name":"$name","mimeType":"$mime","size":"1234","modifiedTime":"2026-11-29T10:00:00.000Z","md5Checksum":"abc$id"$extra}"""

    private fun folder(id: String, name: String) = """{"id":"$id","name":"$name","mimeType":"application/vnd.google-apps.folder"}"""

    private fun folderShortcut(id: String, targetId: String, name: String) =
        """{"id":"$id","name":"$name","mimeType":"application/vnd.google-apps.shortcut",""" +
            """"shortcutDetails":{"targetId":"$targetId","targetMimeType":"application/vnd.google-apps.folder"}}"""

    @Test
    fun `lists the first five entries of the root with the access token`() = runTest {
        server.enqueue(files(file("1", "Song.flac"), folder("2", "Album")))

        val listed = api().listRootFiles("access-1")

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/drive/v3/files", request.url.encodedPath)
        assertEquals("5", request.url.queryParameter("pageSize"))
        assertEquals("'root' in parents and trashed = false", request.url.queryParameter("q"))
        assertEquals("nextPageToken,files(id,name,mimeType,size,modifiedTime,md5Checksum,shortcutDetails)", request.url.queryParameter("fields"))
        assertEquals("Bearer access-1", request.headers["Authorization"])
        assertEquals(
            listOf(
                DriveFile("1", "Song.flac", "audio/flac", 1234, "2026-11-29T10:00:00.000Z", "abc1"),
                DriveFile("2", "Album", "application/vnd.google-apps.folder"),
            ),
            listed,
        )
    }

    @Test
    fun `an empty root lists nothing`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body("""{"files":[]}""").build())

        assertEquals(emptyList(), api().listRootFiles("access-1"))
    }

    @Test
    fun `lists the folders of a folder, following a folder shortcut to its target and listing a target once`() = runTest {
        server.enqueue(
            files(
                folder("f1", "Albums"),
                folderShortcut("s1", "f2", "Live"),
                folderShortcut("s2", "f1", "Albums again"),
                file("song", "Song.flac"),
            ),
        )

        val folders = api().listFolders("access-1", parentId = "root")

        assertEquals(
            listOf(DriveFile("f1", "Albums", FOLDER_MIME), DriveFile("f2", "Live", FOLDER_MIME)),
            folders,
        )
        assertEquals("'root' in parents and trashed = false and (mimeType = 'application/vnd.google-apps.folder' or mimeType = 'application/vnd.google-apps.shortcut')", server.takeRequest().url.queryParameter("q"))
    }

    @Test
    fun `walks every page a listing has`() = runTest {
        server.enqueue(files(folder("f1", "One"), next = "page-2"))
        server.enqueue(files(folder("f2", "Two")))

        assertEquals(listOf("f1", "f2"), api().listFolders("access-1").map { it.id })
        val first = server.takeRequest()
        val second = server.takeRequest()
        assertNull(first.url.queryParameter("pageToken"))
        assertEquals("page-2", second.url.queryParameter("pageToken"))
    }

    @Test
    fun `refuses a listing that repeats a page token instead of looping`() = runTest {
        server.enqueue(files(folder("f1", "One"), next = "same"))
        server.enqueue(files(folder("f2", "Two"), next = "same"))

        val error = assertFailsWith<DriveException> { api().listFolders("access-1") }

        assertTrue(error.message!!.contains("repeated a page token"), error.message!!)
    }

    @Test
    fun `scans folders for songs and the lrc beside each of them`() = runTest {
        server.enqueue(
            files(
                folder("albums", "Albums"),
                folderShortcut("shortcut", "live", "Live"),
                file("root-song", "Root.mp3", mime = "audio/mpeg"),
                """{"id":"root-lrc","name":"Root.lrc","mimeType":"text/plain"}""",
            ),
        )
        server.enqueue(
            files(
                file("album-song", "晴天.flac"),
                """{"id":"album-lrc","name":"晴天.lrc","mimeType":"text/plain"}""",
                file("album-song-2", "Song.flac"),
                """{"id":"album-lrc-2","name":"Song.flac.lrc","mimeType":"text/plain"}""",
                """{"id":"cover","name":"cover.jpg","mimeType":"image/jpeg"}""",
            ),
        )
        server.enqueue(files(file("live-song", "Live.flac")))

        val scan = api().scanAudioFiles("access-1", folderId = "root")

        assertEquals(3, scan.foldersScanned)
        assertFalse(scan.truncated)
        assertEquals(
            listOf(
                "Root.mp3" to "root-lrc",
                "Song.flac" to "album-lrc-2",
                "晴天.flac" to "album-lrc",
                "Live.flac" to null,
            ),
            scan.songs.map { it.file.name to it.lrc?.id },
        )
    }

    @Test
    fun `says a scan is truncated when it stopped with folders still to walk`() = runTest {
        server.enqueue(files(folder("a", "A"), folder("b", "B")))
        server.enqueue(files(file("a-song", "A.flac"), folder("a-child", "A child")))

        val scan = api().scanAudioFiles("access-1", folderId = "root", maxFolders = 2)

        assertEquals(2, scan.foldersScanned)
        assertTrue(scan.truncated, "a scan that stopped early must not look complete")
        assertEquals(listOf("A.flac"), scan.songs.map { it.file.name })
    }

    @Test
    fun `retries a 500 and then answers`() = runTest {
        server.enqueue(MockResponse.Builder().code(500).body("""{"error":{"message":"backend"}}""").build())
        server.enqueue(files(file("1", "Song.flac")))

        val listed = api().listRootFiles("access-1")

        assertEquals(listOf("1"), listed.map { it.id })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `gives up after the last retry`() = runTest {
        repeat(3) { server.enqueue(MockResponse.Builder().code(503).build()) }

        val error = assertFailsWith<DriveException> { api(retries = 2).listRootFiles("access-1") }

        assertTrue(error.message!!.startsWith("Drive request failed: 503"), error.message!!)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `retries a rate-limit 403 but fails a permission 403 at once`() = runTest {
        server.enqueue(
            MockResponse.Builder().code(403)
                .body("""{"error":{"errors":[{"reason":"userRateLimitExceeded"}],"message":"Rate Limit Exceeded"}}""").build(),
        )
        server.enqueue(files(file("1", "Song.flac")))

        assertEquals(listOf("1"), api().listRootFiles("access-1").map { it.id })
        assertEquals(2, server.requestCount)

        val before = server.requestCount
        server.enqueue(
            MockResponse.Builder().code(403)
                .body("""{"error":{"errors":[{"reason":"insufficientFilePermissions"}],"message":"The user does not have sufficient permissions"}}""").build(),
        )
        val error = assertFailsWith<DriveException> { api().listRootFiles("access-1") }
        assertTrue(error.message!!.contains("sufficient permissions"), error.message!!)
        assertEquals(before + 1, server.requestCount, "a permission 403 must not be retried")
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

        assertEquals("Invalid files.list response", assertFailsWith<DriveException> { api().listRootFiles("access-1") }.message)
    }

    @Test
    fun `reads a byte range and refuses an answer that ignored it`() = runTest {
        server.enqueue(
            MockResponse.Builder().code(206).body("head-bytes".repeat(100)).build(),
        )

        val bytes = api().fetchRange("access-1", "file-1", 0, 999)

        assertEquals(1000, bytes.size)
        assertEquals("bytes=0-999", server.takeRequest().headers["Range"])

        server.enqueue(MockResponse.Builder().code(200).body("whole file").build())
        val error = assertFailsWith<DriveException> { api().fetchRange("access-1", "file-1", 0, 3) }
        assertTrue(error.message!!.contains("ignored the byte range"), error.message!!)
    }

    @Test
    fun `reads no more than the range asked for, whatever the server sends`() = runTest {
        server.enqueue(MockResponse.Builder().code(206).body("x".repeat(5_000)).build())

        val bytes = api().fetchRange("access-1", "file-1", 0, 99)

        assertEquals(100, bytes.size)
    }

    @Test
    fun `reads a lrc as text and refuses one that is too large`() = runTest {
        server.enqueue(MockResponse.Builder().code(200).body(Buffer().write("[00:01.00]晴天".toByteArray(Charsets.UTF_8))).build())
        assertEquals("[00:01.00]晴天", api().fetchText("access-1", "lrc-1"))

        server.enqueue(MockResponse.Builder().code(200).body("y".repeat(2 * 1024 * 1024 + 10)).build())
        val error = assertFailsWith<DriveException> { api().fetchText("access-1", "lrc-2") }
        assertTrue(error.message!!.contains("larger than"), error.message!!)
    }

    @Test
    fun `decodes a gb18030 lrc rather than showing question marks`() = runTest {
        val gb = "[00:01.00]晴天".toByteArray(charset("GB18030"))
        server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(gb)).build())

        assertEquals("[00:01.00]晴天", api().fetchText("access-1", "lrc-1"))
    }
}

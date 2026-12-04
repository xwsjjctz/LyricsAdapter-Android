package com.lyricsadapter.gdrive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/** Where Drive's REST API answers. */
internal const val FILES_ENDPOINT = "https://www.googleapis.com/drive/v3/files"

/** One entry of a listing; M1–M4 will need [id] and [name], the M0 gate only shows them. */
data class DriveFile(val id: String, val name: String, val mimeType: String?)

/**
 * Drive's REST API, as far as the M0 gate needs it: whether an access token lets
 * the app see the account's files at all. A read of the first five entries of My
 * Drive's root proves the token and the `drive.readonly` scope in one request.
 */
class DriveApi(
    http: OkHttpClient = OkHttpClient(),
    private val filesEndpoint: String = FILES_ENDPOINT,
) {
    private val http = http

    suspend fun listRootFiles(accessToken: String, pageSize: Int = 5): List<DriveFile> = withContext(Dispatchers.IO) {
        val url = filesEndpoint.toHttpUrl().newBuilder()
            .addQueryParameter("pageSize", pageSize.coerceIn(1, 100).toString())
            .addQueryParameter("fields", "files(id,name,mimeType)")
            .build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer $accessToken").get().build()
        val (status, text) = try {
            http.newCall(request).execute().use { it.code to it.body.string() }
        } catch (error: IOException) {
            throw DriveException(error.message ?: error.javaClass.simpleName, error)
        }
        if (status !in 200..299) throw DriveException("Drive request failed: $status${describeError(text)}")
        val files = runCatching { Json.parseToJsonElement(text).jsonObject["files"] as? JsonArray }.getOrNull()
            ?: throw DriveException("Invalid files.list response")
        files.mapNotNull { entry ->
            val file = entry as? JsonObject ?: return@mapNotNull null
            DriveFile(file.string("id") ?: return@mapNotNull null, file.string("name").orEmpty(), file.string("mimeType"))
        }
    }
}

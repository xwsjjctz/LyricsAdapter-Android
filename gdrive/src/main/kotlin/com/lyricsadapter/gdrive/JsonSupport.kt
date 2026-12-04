package com.lyricsadapter.gdrive

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.util.Base64

/** A string member, absent or null when Google sent neither. */
internal fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

/**
 * Google's own words for a refusal, taken from `error` / `error_description`
 * (the OAuth endpoints) or `error.message` (the REST API). Nothing the request
 * carried is echoed, so a message can be shown as it is.
 */
internal fun describeError(body: String): String {
    val json = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return ""
    val message = when (val error = json["error"]) {
        is JsonPrimitive -> listOfNotNull(error.contentOrNull, json.string("error_description")).joinToString(": ")
        is JsonObject -> error.string("message").orEmpty()
        else -> ""
    }
    return if (message.isBlank()) "" else " ($message)"
}

/**
 * The account address from an id_token's payload. It is only ever shown to the
 * user: the signature is not checked, because the token came from Google over
 * TLS in answer to this app's own code exchange, which is the same trust the
 * access token beside it rests on.
 */
internal fun emailFromIdToken(idToken: String?): String? {
    val payload = idToken?.split('.')?.getOrNull(1) ?: return null
    val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
    return runCatching {
        Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)).jsonObject.string("email")
    }.getOrNull()
}

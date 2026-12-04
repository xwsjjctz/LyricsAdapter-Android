package com.lyricsadapter.app.data

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import com.lyricsadapter.gdrive.DriveAccount
import com.lyricsadapter.gdrive.DriveAccountStore
import com.lyricsadapter.gdrive.DriveApi
import com.lyricsadapter.gdrive.DriveTokens
import com.lyricsadapter.gdrive.GoogleDriveOAuth
import kotlinx.coroutines.CoroutineScope

/** Token names in [SecretStore], beside desktop's `webdavPassword`. */
private const val SECRET_CLIENT_SECRET = "gdriveClientSecret"
private const val SECRET_ACCESS_TOKEN = "gdriveAccessToken"
private const val SECRET_REFRESH_TOKEN = "gdriveRefreshToken"
private const val SECRET_EXPIRES_AT = "gdriveTokenExpiresAt"
private const val SECRET_EMAIL = "gdriveAccountEmail"

/**
 * The app's Google Drive account: [DriveAccount] wired to this device's storage
 * and browser. The flow itself — the loopback socket, the browser, the client
 * entering the page's fields, the tokens — lives in the pure module, where it is
 * tested on the JVM; here only the two device services are named.
 */
fun googleDriveAccount(
    context: Context,
    settings: AppSettings,
    secrets: SecretStore,
    scope: CoroutineScope,
): DriveAccount {
    val appContext = context.applicationContext
    return DriveAccount(
        store = SecretStoreDriveAccountStore(settings, secrets),
        scope = scope,
        openBrowser = { url -> openAuthorizationPage(appContext, url) },
        oauth = GoogleDriveOAuth(),
        api = DriveApi(),
    )
}

/**
 * The Drive folder browser of the settings page: one listing at a time, with the
 * account's token. It reads only, so a wrong folder costs a request, not a change.
 */
class DriveFolderBrowser(private val account: DriveAccount, private val api: DriveApi) {
    suspend fun listFolders(parentId: String) = api.listFolders(account.accessToken(), parentId)
}

/** The client id in settings, the secret and the tokens in [SecretStore] (AES key in the Android Keystore). */
private class SecretStoreDriveAccountStore(
    private val settings: AppSettings,
    private val secrets: SecretStore,
) : DriveAccountStore {
    override fun readClientId(): String = settings.gdriveClientId.value.value

    override fun writeClientId(clientId: String) = settings.gdriveClientId.set(clientId)

    override fun readClientSecret(): String? = secrets.get(SECRET_CLIENT_SECRET)

    override fun writeClientSecret(clientSecret: String?) = secrets.put(SECRET_CLIENT_SECRET, clientSecret)

    override fun readTokens(): DriveTokens? {
        val accessToken = secrets.get(SECRET_ACCESS_TOKEN) ?: return null
        return DriveTokens(
            accessToken = accessToken,
            refreshToken = secrets.get(SECRET_REFRESH_TOKEN),
            expiresAtMillis = secrets.get(SECRET_EXPIRES_AT)?.toLongOrNull() ?: 0L,
            email = secrets.get(SECRET_EMAIL),
        )
    }

    /** A null refresh token leaves the stored one alone: Google sends it only when it first grants the app. */
    override fun writeTokens(tokens: DriveTokens) {
        secrets.put(SECRET_ACCESS_TOKEN, tokens.accessToken)
        tokens.refreshToken?.let { secrets.put(SECRET_REFRESH_TOKEN, it) }
        secrets.put(SECRET_EXPIRES_AT, tokens.expiresAtMillis.toString())
        tokens.email?.let { secrets.put(SECRET_EMAIL, it) }
    }

    override fun clearTokens() {
        secrets.put(SECRET_ACCESS_TOKEN, null)
        secrets.put(SECRET_REFRESH_TOKEN, null)
        secrets.put(SECRET_EXPIRES_AT, null)
        secrets.put(SECRET_EMAIL, null)
    }
}

/**
 * Opens the authorisation page in a Chrome Custom Tab, which needs no Google
 * Play services, and falls back to the system browser's plain view intent — the
 * usual case on phones whose ROM ships no Custom Tabs host. A browser without
 * Custom Tabs support still opens the page, ignoring the extras.
 */
private fun openAuthorizationPage(context: Context, url: String): Boolean {
    val uri = Uri.parse(url)
    val tab = CustomTabsIntent.Builder().setShowTitle(true).build().intent.apply {
        data = uri
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    if (startActivity(context, tab)) return true
    return startActivity(context, Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

private fun startActivity(context: Context, intent: Intent): Boolean = try {
    context.startActivity(intent)
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}

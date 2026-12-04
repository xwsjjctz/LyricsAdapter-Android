package com.lyricsadapter.app.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lyricsadapter.app.AppContainer
import com.lyricsadapter.app.R
import com.lyricsadapter.gdrive.DriveAccountState
import com.lyricsadapter.gdrive.DriveAction
import com.lyricsadapter.gdrive.DriveOutcome
import com.lyricsadapter.app.ui.LabeledField
import com.lyricsadapter.app.ui.PillButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The Google Drive gate of M0, under the WebDAV section: desktop's OAuth client
 * as the user enters it, the browser authorisation, the refresh that proves the
 * refresh token, and one read of the drive's root. It shows the account, the
 * token's lifetime and the files it saw — never a secret, a code or a token.
 */
@Composable
fun GoogleDriveGroup(container: AppContainer) {
    val drive = container.drive
    val account by drive.account.collectAsStateWithLifecycle()
    val action by drive.action.collectAsStateWithLifecycle()
    val outcome by drive.outcome.collectAsStateWithLifecycle()

    // The client id is not sensitive and may be restored; the secret is a password and must not
    // reach the saved state, so it is remembered (and dropped) for this composition only.
    var clientIdField by rememberSaveable { mutableStateOf(drive.clientId) }
    var secretField by remember { mutableStateOf("") }
    val idle = action == null

    // Every action hands the page's fields to the flow, which saves them inside the same critical
    // section that writes the tokens; the secret then leaves the field at once — unless the gate was
    // busy, in which case nothing ran and the field keeps what was typed.
    fun start(action: (clientId: String, clientSecret: String?) -> Boolean) {
        if (action(clientIdField, secretField.takeIf(String::isNotBlank))) secretField = ""
    }

    SettingsGroup(title = stringResource(R.string.gdrive_title), footer = stringResource(R.string.gdrive_footer)) {
        Column(Modifier.padding(16.dp)) {
            LabeledField(
                label = stringResource(R.string.gdrive_client_id),
                value = clientIdField,
                onValueChange = { clientIdField = it.trim() },
                placeholder = "…apps.googleusercontent.com",
            )
            Spacer(Modifier.height(12.dp))
            LabeledField(
                label = stringResource(R.string.gdrive_client_secret),
                value = secretField,
                onValueChange = { secretField = it },
                placeholder = stringResource(
                    if (account.hasClientSecret) R.string.gdrive_client_secret_keep else R.string.gdrive_client_secret_optional,
                ),
                trailingLabel = stringResource(R.string.gdrive_client_secret_saved).takeIf { account.hasClientSecret },
                password = true,
            )
        }
    }
    Box(Modifier.fillMaxWidth().padding(14.dp), contentAlignment = Alignment.Center) {
        PillButton(
            stringResource(if (action == DriveAction.SignIn) R.string.gdrive_sign_in_pending else R.string.gdrive_sign_in),
            enabled = clientIdField.isNotBlank() && idle,
            onClick = { start(drive::signIn) },
        )
    }
    outcomeText(outcome)?.let { (text, error) -> StatusText(text, error) }

    SettingsGroup(title = stringResource(R.string.gdrive_account)) {
        SettingsRow(
            stringResource(R.string.gdrive_account_email),
            detail = account.email ?: if (account.connected) "—" else stringResource(R.string.cloud_not_connected),
            chevron = false,
        )
        RowDivider()
        SettingsRow(stringResource(R.string.gdrive_token_state), detail = tokenState(account), chevron = false)
    }
    SettingsGroup {
        SettingsRow(
            stringResource(if (action == DriveAction.Refresh) R.string.gdrive_refreshing else R.string.gdrive_test_refresh),
            chevron = false,
            onClick = if (idle) ({ start(drive::testRefresh) }) else null,
        )
        RowDivider()
        SettingsRow(
            stringResource(if (action == DriveAction.List) R.string.gdrive_listing else R.string.gdrive_test_list),
            chevron = false,
            onClick = if (idle) ({ start(drive::testListRoot) }) else null,
        )
        if (account.hasClientSecret) {
            RowDivider()
            SettingsRow(stringResource(R.string.gdrive_client_secret_clear), danger = true, chevron = false, onClick = drive::clearClientSecret)
        }
        if (account.connected) {
            RowDivider()
            SettingsRow(
                stringResource(R.string.gdrive_disconnect),
                danger = true,
                chevron = false,
                onClick = if (idle) ({ drive.disconnect() }) else null,
            )
        }
    }
}

/** What the last action did, in words; errors are red, and a token is never part of a message. */
@Composable
private fun outcomeText(outcome: DriveOutcome?): Pair<String, Boolean>? = when (outcome) {
    null -> null
    DriveOutcome.SignedIn -> stringResource(R.string.gdrive_signed_in) to false
    DriveOutcome.SignedOut -> stringResource(R.string.gdrive_signed_out) to false
    is DriveOutcome.Refreshed -> stringResource(R.string.gdrive_refresh_ok, clock(outcome.expiresAtMillis)) to false
    is DriveOutcome.Listed -> if (outcome.files.isEmpty()) {
        stringResource(R.string.gdrive_list_empty) to false
    } else {
        stringResource(R.string.gdrive_list_ok, outcome.files.size, outcome.files.joinToString(", ") { it.name }) to false
    }
    is DriveOutcome.Failed -> outcome.message to true
}

/** The access token's state in words: a lifetime in the same clock the phone shows elsewhere. */
@Composable
private fun tokenState(account: DriveAccountState): String {
    val expires = account.expiresAtMillis
    return when {
        !account.connected -> stringResource(R.string.cloud_not_connected)
        expires == null -> "—"
        expires <= System.currentTimeMillis() -> stringResource(R.string.gdrive_token_expired)
        else -> stringResource(R.string.gdrive_token_valid_until, clock(expires))
    }
}

/** `14:05` in the phone's locale, enough for a token that lives about an hour. */
private fun clock(millis: Long): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(millis))

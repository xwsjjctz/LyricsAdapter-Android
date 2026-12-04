package com.lyricsadapter.app.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lyricsadapter.app.AppContainer
import com.lyricsadapter.app.R
import com.lyricsadapter.app.ui.LabeledField
import com.lyricsadapter.app.ui.LocalAppColors
import com.lyricsadapter.app.ui.PillButton
import com.lyricsadapter.gdrive.DRIVE_ROOT_ID
import com.lyricsadapter.gdrive.DriveAccountState
import com.lyricsadapter.gdrive.DriveAction
import com.lyricsadapter.gdrive.DriveFile
import com.lyricsadapter.gdrive.DriveOutcome
import kotlinx.coroutines.CancellationException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One folder of the browser's path, from My Drive down to the one being looked at. */
private data class FolderRef(val id: String, val name: String)

/**
 * The Google Drive settings: desktop's OAuth client as the user enters it (with
 * the four steps that make one), the authorisation, the music folder the library
 * starts from — browsed here rather than typed — and a manual sync with its
 * progress. It shows the account, the token's lifetime and what a sync found;
 * never a secret, a code or a token.
 */
@Composable
fun GoogleDriveGroup(container: AppContainer) {
    val drive = container.drive
    val account by drive.account.collectAsStateWithLifecycle()
    val action by drive.action.collectAsStateWithLifecycle()
    val outcome by drive.outcome.collectAsStateWithLifecycle()
    val sync by container.gdriveCloud.sync.collectAsStateWithLifecycle()
    val sources by container.cloud.sources.collectAsStateWithLifecycle()
    val rootId by container.settings.gdriveRootFolderId.value.collectAsStateWithLifecycle()
    val rootName by container.settings.gdriveRootFolderName.value.collectAsStateWithLifecycle()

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

    val myDrive = stringResource(R.string.gdrive_root_my_drive)
    var browsing by rememberSaveable { mutableStateOf(false) }
    var path by remember { mutableStateOf(listOf(FolderRef(DRIVE_ROOT_ID, myDrive))) }
    var listing by remember { mutableStateOf<List<DriveFile>>(emptyList()) }
    var listingFailed by remember { mutableStateOf<String?>(null) }
    var listingLoading by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    val current = path.last()

    LaunchedEffect(browsing, current.id, reload) {
        if (!browsing) return@LaunchedEffect
        listingLoading = true
        listingFailed = null
        try {
            listing = container.driveBrowser.listFolders(current.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            listing = emptyList()
            listingFailed = error.message ?: error.javaClass.simpleName
        }
        listingLoading = false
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
    GuideGroup()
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

    if (account.connected) {
        SettingsGroup(title = stringResource(R.string.gdrive_root_title)) {
            SettingsRow(
                stringResource(R.string.gdrive_root_current),
                detail = rootName.ifBlank { myDrive },
                chevron = false,
            )
            RowDivider()
            SettingsRow(
                stringResource(if (browsing) R.string.gdrive_root_close else R.string.gdrive_root_browse),
                chevron = !browsing,
                onClick = { browsing = !browsing },
            )
            if (browsing) {
                RowDivider()
                Box(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    BasicText(
                        path.joinToString(" / ") { it.name },
                        style = TextStyle(color = LocalAppColors.current.secondaryText, fontSize = 13.sp),
                    )
                }
                RowDivider()
                when {
                    listingLoading -> SettingsRow(stringResource(R.string.gdrive_folder_loading), chevron = false)
                    listingFailed != null -> SettingsRow(
                        stringResource(R.string.gdrive_folders_failed, listingFailed!!),
                        danger = true,
                        chevron = false,
                        onClick = { reload++ },
                    )
                    listing.isEmpty() -> SettingsRow(stringResource(R.string.gdrive_folders_empty), chevron = false)
                    else -> listing.forEachIndexed { index, folder ->
                        if (index > 0) RowDivider(indent = true)
                        SettingsRow(folder.name, R.drawable.ui_folder, onClick = { path = path + FolderRef(folder.id, folder.name) })
                    }
                }
                RowDivider()
                SettingsRow(stringResource(R.string.gdrive_root_use), chevron = false, onClick = {
                    container.settings.gdriveRootFolderId.set(current.id.takeIf { it != DRIVE_ROOT_ID }.orEmpty())
                    container.settings.gdriveRootFolderName.set(current.name.takeIf { current.id != DRIVE_ROOT_ID }.orEmpty())
                    browsing = false
                    container.gdriveCloud.refresh()
                })
                RowDivider()
                SettingsRow(stringResource(R.string.gdrive_root_refresh), chevron = false, onClick = { reload++ })
                if (path.size > 1) {
                    RowDivider()
                    SettingsRow(stringResource(R.string.gdrive_root_up), chevron = false, onClick = { path = path.dropLast(1) })
                }
            }
        }
        SettingsGroup(title = stringResource(R.string.gdrive_sync_title)) {
            SettingsRow(
                stringResource(if (sync.running) R.string.gdrive_syncing else R.string.gdrive_sync_now),
                detail = syncSummary(sync.probed, sync.found, sync.foldersScanned, sync.running, sync.truncated, sync.cancelled, sync.error, sync.finishedAtMillis),
                chevron = false,
                onClick = if (sync.running) null else ({ container.gdriveCloud.refresh() }),
            )
            if (sync.running) {
                RowDivider()
                SettingsRow(stringResource(R.string.gdrive_sync_cancel), danger = true, chevron = false, onClick = container.gdriveCloud::cancelSync)
            }
        }
        if (sources.isEmpty()) TextNote(stringResource(R.string.gdrive_unreachable))
    }

    SettingsGroup {
        if (account.hasClientSecret) {
            SettingsRow(stringResource(R.string.gdrive_client_secret_clear), danger = true, chevron = false, onClick = drive::clearClientSecret)
            if (account.connected) RowDivider()
        }
        if (account.connected) {
            SettingsRow(stringResource(R.string.gdrive_disconnect), danger = true, chevron = false, onClick = if (idle) ({ drive.disconnect() }) else null)
        }
    }
}

/** The four steps that make a Desktop OAuth client, as a numbered note. */
@Composable
private fun GuideGroup() {
    SettingsGroup(title = stringResource(R.string.gdrive_steps_title)) {
        Column(Modifier.padding(16.dp)) {
            listOf(R.string.gdrive_step_1, R.string.gdrive_step_2, R.string.gdrive_step_3, R.string.gdrive_step_4)
                .forEachIndexed { index, step ->
                    if (index > 0) Spacer(Modifier.height(8.dp))
                    BasicText(
                        "${index + 1}. ${stringResource(step)}",
                        style = TextStyle(color = LocalAppColors.current.secondaryText, fontSize = 13.sp, lineHeight = 19.sp),
                    )
                }
        }
    }
}

@Composable
private fun TextNote(text: String) {
    BasicText(
        text,
        style = TextStyle(color = LocalAppColors.current.secondaryText, fontSize = 13.sp, lineHeight = 19.sp),
        modifier = Modifier.padding(horizontal = 32.dp, vertical = 6.dp),
    )
}

/** What a sync found, in words; a truncated scan says so rather than pretending the list is complete. */
@Composable
private fun syncSummary(probed: Int, found: Int, folders: Int, running: Boolean, truncated: Boolean, cancelled: Boolean, error: String?, finishedAt: Long): String = when {
    running -> stringResource(R.string.gdrive_syncing)
    truncated -> stringResource(R.string.gdrive_sync_truncated)
    error != null -> error
    cancelled -> stringResource(R.string.gdrive_sync_cancelled)
    finishedAt > 0 -> stringResource(R.string.gdrive_sync_done, probed, folders)
    else -> stringResource(R.string.gdrive_sync_none)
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

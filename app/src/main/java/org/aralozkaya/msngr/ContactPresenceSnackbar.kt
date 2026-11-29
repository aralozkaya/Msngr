@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.aralozkaya.msngr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.aralozkaya.msngr.data.Contact
import org.aralozkaya.msngr.enums.Presence
import org.aralozkaya.msngr.pages.components.LoadingButtonContent

@Composable
internal fun ContactPresenceSnackbar(
    contact: Contact?,
    isConversationAvailable: Boolean = true,
    ownPresence: Presence = Presence.Online,
    onAddToContactList: (suspend (String) -> Result<Unit>)? = null,
) {
    val hostState = remember { SnackbarHostState() }
    val nonContact = contact?.takeIf { !it.isGroup && !it.isForwardListContact }
    val isNonContact = nonContact != null
    var dismissedNonContact by rememberSaveable(contact?.id, isNonContact) { mutableStateOf(false) }
    var adding by remember(contact?.id, isNonContact) { mutableStateOf(false) }
    var addError by remember(contact?.id, isNonContact) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val addFailedFallback = stringResource(R.string.contact_add_failed)

    if (nonContact != null) {
        LaunchedEffect(nonContact.id) { hostState.currentSnackbarData?.dismiss() }
        if (!nonContact.isBlocked && !dismissedNonContact) {
            Snackbar(
                modifier = Modifier
                    .padding(12.dp)
                    .testTag("chat-non-contact-snackbar"),
                actionOnNewLine = true,
                action = onAddToContactList?.let { addAction ->
                    {
                        TextButton(
                            onClick = {
                                if (!adding) {
                                    adding = true
                                    addError = null
                                    scope.launch {
                                        try {
                                            val result = addAction(nonContact.email)
                                            if (result.isFailure) {
                                                addError = result.exceptionOrNull()?.message ?: addFailedFallback
                                            }
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            addError = addFailedFallback
                                        } finally {
                                            adding = false
                                        }
                                    }
                                }
                            },
                            enabled = !adding,
                            shapes = ButtonDefaults.shapes(),
                            colors = ButtonDefaults.textButtonColors(contentColor = SnackbarDefaults.actionColor),
                            modifier = Modifier.testTag("chat-add-to-contact-list"),
                        ) {
                            LoadingButtonContent(
                                loading = adding,
                                label = stringResource(R.string.contact_add_busy),
                                indicatorModifier = Modifier.testTag("chat-add-to-contact-list-loading"),
                            ) {
                                Text(stringResource(R.string.chat_add_to_contact_list))
                            }
                        }
                    }
                },
                dismissAction = {
                    IconButton(
                        onClick = { dismissedNonContact = true },
                        enabled = !adding,
                        modifier = Modifier.testTag("chat-non-contact-dismiss"),
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.chat_dismiss_status),
                            tint = SnackbarDefaults.dismissActionContentColor,
                        )
                    }
                },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.chat_not_in_contact_list_you_singular, nonContact.email))
                    addError?.let { error ->
                        Text(
                            text = localizeUserMessage(error),
                            color = SnackbarDefaults.actionColor,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("chat-add-to-contact-list-error"),
                        )
                    }
                }
            }
        }
        return
    }

    val showAppearOfflineNotice = contact?.isGroup == false &&
        contact.presence.isOnline && ownPresence == Presence.Offline
    var dismissed by rememberSaveable(
        contact?.id, contact?.presence, isConversationAvailable, showAppearOfflineNotice,
    ) { mutableStateOf(false) }
    val name = contact?.displayName?.messengerPlusPlainText().orEmpty()
    val message = if (contact?.isGroup == true) when {
        !isConversationAvailable -> stringResource(R.string.chat_group_removed_you_singular, name)
        !contact.presence.isOnline -> stringResource(R.string.chat_group_offline_you_singular, name)
        else -> null
    } else if (showAppearOfflineNotice) {
        stringResource(R.string.chat_appear_offline_you_singular)
    } else when (contact?.presence) {
        Presence.Busy, Presence.Away -> stringResource(
            R.string.chat_contact_unavailable,
            name,
            stringResource(contact.presence.labelRes).lowercase(currentAppLocale()),
        )
        Presence.Offline -> stringResource(R.string.chat_contact_offline_you_singular, name)
        Presence.Online, null -> null
    }
    val dismissLabel = stringResource(R.string.chat_dismiss_status)

    LaunchedEffect(contact?.id, message, dismissed, dismissLabel) {
        if (message != null && !dismissed) {
            hostState.showSnackbar(
                message = message,
                actionLabel = dismissLabel,
                duration = SnackbarDuration.Indefinite,
            )
            // Remember explicit dismissal across recompositions and rotation, but
            // allow a fresh notice when the contact's presence or our visibility changes.
            dismissed = true
        }
    }

    SnackbarHost(hostState = hostState) { data ->
        Snackbar(
            snackbarData = data,
            actionOnNewLine = showAppearOfflineNotice || contact?.isGroup == true || contact?.presence == Presence.Offline,
        )
    }
}

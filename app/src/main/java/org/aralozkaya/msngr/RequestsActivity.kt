package org.aralozkaya.msngr

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.aralozkaya.msngr.data.MessengerRepository
import org.aralozkaya.msngr.pages.RequestsPage
import org.aralozkaya.msngr.pages.components.SecondaryPageScaffold
import org.aralozkaya.msngr.ui.theme.MsngrTheme

class RequestsActivity : MsngrActivity() {
    private var refreshing by mutableStateOf(false)
    private var refreshError by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (redirectToLoginIfNeeded()) return
        setContent {
            MsngrTheme {
                RequestsRoute(appContainer.messengerRepository, ::finish,
                    refreshing, refreshError, ::refreshRequests,
                    onJoined = { startActivity(GroupDetailsActivity.createIntent(this, it)) },
                    onOpenMessageRequest = { startActivity(ChatActivity.createIntent(this, it)) })
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!redirectToLoginIfNeeded()) refreshRequests()
    }

    private fun refreshRequests() {
        if (refreshing) return
        refreshing = true
        refreshError = null
        lifecycleScope.launch {
            try {
                val repository = appContainer.messengerRepository
                // Try both inboxes even if one service returns a failure.
                val contacts = repository.refreshContactRequests()
                val groups = repository.refreshGroupInvitations()
                refreshError = listOfNotNull(contacts.exceptionOrNull(), groups.exceptionOrNull())
                    .takeIf { it.isNotEmpty() }
                    ?.joinToString("\n") { error -> error.message?.let { localizeUserMessage(it) } ?: getString(R.string.requests_refresh_failed) }
            } finally { refreshing = false }
        }
    }

    companion object {
        fun createIntent(context: Context): Intent = Intent(context, RequestsActivity::class.java)
    }
}

@Composable
internal fun RequestsRoute(repository: MessengerRepository, onBack: () -> Unit,
                          refreshing: Boolean, refreshError: String?, onRefresh: () -> Unit,
                          onJoined: (String) -> Unit,
                          onOpenMessageRequest: (String) -> Unit = {}) {
    val requests by repository.contactRequests.collectAsState()
    val invitations by repository.groupInvitations.collectAsState()
    val messageRequests by repository.messageRequests.collectAsState()
    val context = LocalContext.current
    val invitationSettings by remember(context) { ContactInvitationPrefs.state(context) }.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var snackbarJob by remember { mutableStateOf<Job?>(null) }
    val undoLabel = stringResource(R.string.request_dismiss_undo)
    val contactDismissedMessage = stringResource(R.string.contact_request_dismissed)
    val groupDismissedMessage = stringResource(R.string.group_invitation_dismissed)
    val messageDismissedMessage = stringResource(R.string.message_request_dismissed)
    val showUndoSnackbar: (String, () -> Unit) -> Unit = { message, onUndo ->
        snackbarJob?.cancel()
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarJob = scope.launch {
            val result = snackbarHostState.showSnackbar(
                message = message,
                actionLabel = undoLabel,
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) onUndo()
        }
    }
    SecondaryPageScaffold(
        stringResource(R.string.requests_title), onBack,
        actions = {
            IconButton(onClick = onRefresh, enabled = !refreshing,
                modifier = Modifier.testTag("requests-refresh")) {
                Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.requests_refresh))
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding, scrollBehavior ->
        RequestsPage(padding, scrollBehavior, requests, repository::respondToContactRequest,
            refreshing, refreshError, onRefresh, SessionPrefs.isMockServerActive(),
            invitations, repository::respondToGroupInvitation, onJoined,
            messageRequests = messageRequests,
            onOpenMessageRequest = onOpenMessageRequest,
            invitationSettings = invitationSettings,
            onSaveDeclineDefaults = { ContactInvitationPrefs.saveDeclineDefaults(context, it) },
            onDismissContactRequest = { request ->
                if (repository.dismissContactRequest(request)) {
                    showUndoSnackbar(contactDismissedMessage) {
                        repository.restoreContactRequest(request)
                    }
                }
            },
            onDismissGroupInvitation = { invitation ->
                if (repository.dismissGroupInvitation(invitation)) {
                    showUndoSnackbar(groupDismissedMessage) {
                        repository.restoreGroupInvitation(invitation)
                    }
                }
            },
            onDismissMessageRequest = { request ->
                repository.dismissMessageRequest(request.id)?.let { removed ->
                    showUndoSnackbar(messageDismissedMessage) {
                        repository.restoreMessageRequest(removed)
                    }
                }
            })
    }
}

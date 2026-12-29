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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.aralozkaya.msngr.data.ContactRequest
import org.aralozkaya.msngr.data.GroupInvitation
import org.aralozkaya.msngr.data.MessageRequest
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

internal sealed interface PendingRequestDismissalUndo {
    val token: Long
    val accountId: String?

    data class Contact(
        override val token: Long,
        override val accountId: String?,
        val request: ContactRequest,
    ) : PendingRequestDismissalUndo

    data class Group(
        override val token: Long,
        override val accountId: String?,
        val invitation: GroupInvitation,
    ) : PendingRequestDismissalUndo

    data class Message(
        override val token: Long,
        override val accountId: String?,
        val request: MessageRequest,
    ) : PendingRequestDismissalUndo
}

internal val PendingRequestDismissalUndoSaver: Saver<PendingRequestDismissalUndo?, Any> =
    listSaver<PendingRequestDismissalUndo?, String?>(
        save = { pending ->
            when (pending) {
                null -> emptyList()
                is PendingRequestDismissalUndo.Contact -> listOf(
                    "contact",
                    pending.token.toString(),
                    pending.accountId,
                    pending.request.email,
                    pending.request.membershipId,
                    pending.request.displayName,
                    pending.request.message,
                )
                is PendingRequestDismissalUndo.Group -> listOf(
                    "group",
                    pending.token.toString(),
                    pending.accountId,
                    pending.invitation.groupId,
                    pending.invitation.groupName,
                    pending.invitation.inviterEmail,
                    pending.invitation.inviterName,
                    pending.invitation.message,
                )
                is PendingRequestDismissalUndo.Message -> listOf(
                    "message",
                    pending.token.toString(),
                    pending.accountId,
                    pending.request.email,
                    pending.request.lastMessagePreview,
                    pending.request.timestampMillis.toString(),
                    pending.request.unreadCount.toString(),
                    pending.request.conversationId,
                )
            }
        },
        restore = { saved ->
            if (saved.isEmpty()) return@listSaver null
            val kind = saved.getOrNull(0) ?: return@listSaver null
            val token = saved.getOrNull(1)?.toLongOrNull() ?: return@listSaver null
            val accountId = saved.getOrNull(2)
            when (kind) {
                "contact" -> {
                    if (saved.size != 7) return@listSaver null
                    val email = saved[3] ?: return@listSaver null
                    val membershipId = saved[4] ?: return@listSaver null
                    PendingRequestDismissalUndo.Contact(
                        token = token,
                        accountId = accountId,
                        request = ContactRequest(
                            email = email,
                            membershipId = membershipId,
                            displayName = saved[5],
                            message = saved[6],
                        ),
                    )
                }
                "group" -> {
                    if (saved.size != 8) return@listSaver null
                    val groupId = saved[3] ?: return@listSaver null
                    val groupName = saved[4] ?: return@listSaver null
                    PendingRequestDismissalUndo.Group(
                        token = token,
                        accountId = accountId,
                        invitation = GroupInvitation(
                            groupId = groupId,
                            groupName = groupName,
                            inviterEmail = saved[5],
                            inviterName = saved[6],
                            message = saved[7],
                        ),
                    )
                }
                "message" -> {
                    if (saved.size != 8) return@listSaver null
                    val email = saved[3] ?: return@listSaver null
                    val preview = saved[4] ?: return@listSaver null
                    val timestampMillis = saved[5]?.toLongOrNull() ?: return@listSaver null
                    val unreadCount = saved[6]?.toIntOrNull() ?: return@listSaver null
                    val conversationId = saved[7] ?: return@listSaver null
                    PendingRequestDismissalUndo.Message(
                        token = token,
                        accountId = accountId,
                        request = MessageRequest(
                            email = email,
                            lastMessagePreview = preview,
                            timestampMillis = timestampMillis,
                            unreadCount = unreadCount,
                            conversationId = conversationId,
                        ),
                    )
                }
                else -> null
            }
        },
    )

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
    var pendingUndo by rememberSaveable(stateSaver = PendingRequestDismissalUndoSaver) {
        mutableStateOf<PendingRequestDismissalUndo?>(null)
    }
    var nextUndoToken by rememberSaveable { mutableLongStateOf(0L) }
    val undoLabel = stringResource(R.string.request_dismiss_undo)
    val contactDismissedMessage = stringResource(R.string.contact_request_dismissed)
    val groupDismissedMessage = stringResource(R.string.group_invitation_dismissed)
    val messageDismissedMessage = stringResource(R.string.message_request_dismissed)
    LaunchedEffect(pendingUndo?.token) {
        val current = pendingUndo ?: return@LaunchedEffect
        if (current.accountId != repository.contactRequestAccountId) {
            pendingUndo = null
            return@LaunchedEffect
        }
        val message = when (current) {
            is PendingRequestDismissalUndo.Contact -> contactDismissedMessage
            is PendingRequestDismissalUndo.Group -> groupDismissedMessage
            is PendingRequestDismissalUndo.Message -> messageDismissedMessage
        }
        snackbarHostState.currentSnackbarData?.dismiss()
        val result = snackbarHostState.showSnackbar(
            message = message,
            actionLabel = undoLabel,
            duration = SnackbarDuration.Short,
        )
        if (pendingUndo?.token == current.token) pendingUndo = null
        if (result == SnackbarResult.ActionPerformed && current.accountId == repository.contactRequestAccountId) {
            when (current) {
                is PendingRequestDismissalUndo.Contact -> repository.restoreContactRequest(current.request)
                is PendingRequestDismissalUndo.Group -> repository.restoreGroupInvitation(current.invitation)
                is PendingRequestDismissalUndo.Message -> repository.restoreMessageRequest(current.request)
            }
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
                val accountId = repository.contactRequestAccountId
                if (repository.dismissContactRequest(request)) {
                    nextUndoToken += 1L
                    pendingUndo = PendingRequestDismissalUndo.Contact(nextUndoToken, accountId, request)
                }
            },
            onDismissGroupInvitation = { invitation ->
                val accountId = repository.contactRequestAccountId
                if (repository.dismissGroupInvitation(invitation)) {
                    nextUndoToken += 1L
                    pendingUndo = PendingRequestDismissalUndo.Group(nextUndoToken, accountId, invitation)
                }
            },
            onDismissMessageRequest = { request ->
                val accountId = repository.contactRequestAccountId
                repository.dismissMessageRequest(request.id)?.let { removed ->
                    nextUndoToken += 1L
                    pendingUndo = PendingRequestDismissalUndo.Message(nextUndoToken, accountId, removed)
                }
            })
    }
}

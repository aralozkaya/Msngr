package org.aralozkaya.msngr.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.aralozkaya.msngr.AccountIdentity
import org.aralozkaya.msngr.MessengerPlusTextCodec
import org.aralozkaya.msngr.MsnEmoticonRange
import org.aralozkaya.msngr.NativeTextStyle
import org.aralozkaya.msngr.ServerConfig
import org.aralozkaya.msngr.UserProfileSnapshot
import org.aralozkaya.msngr.enums.Presence
import org.aralozkaya.msngr.messengerPlusPlainText
import org.aralozkaya.msngr.protocol.CurrentMedia
import org.aralozkaya.msngr.protocol.InkDrawing
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

internal class CredentialsRejectedException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
internal class SessionUnavailableException(message: String) : IllegalStateException(message)

data class SignInRequest(
    val email: String,
    val password: String,
    val serverConfig: ServerConfig,
    val initialPresence: Presence = Presence.Online,
)

data class Contact(
    val id: String,
    val nickname: String?,
    val email: String,
    val presence: Presence,
    val statusMessage: String = "",
    val currentMedia: CurrentMedia? = null,
    val avatarUri: String? = null,
    val unreadCount: Int = 0,
    val isBlocked: Boolean = false,
    val isForwardListContact: Boolean = true,
    val isMarkedUnread: Boolean = false,
    val isGroup: Boolean = false,
    val members: List<GroupMember> = emptyList(),
    val clientCapabilities: Long = 0L,
    val extendedCapabilities: Long = 0L,
    val networkId: Int = MSNP_WINDOWS_LIVE_NETWORK_ID,
    val categoryIds: Set<String> = emptySet(),
) {
    /** Accepted members only; pending invitations do not participate in the conversation. */
    val joinedMembers: List<GroupMember>
        get() = members.filterNot(GroupMember::isPending)

    val isUnread: Boolean
        get() = isMarkedUnread || unreadCount > 0

    val displayName: String
        get() = nickname?.takeIf { it.messengerPlusPlainText().isNotBlank() } ?: email
}

enum class MessageAuthor { Me, Contact, System }

data class GroupMember(
    val email: String,
    val displayName: String = email,
    val presence: Presence = Presence.Offline,
    val avatarUri: String? = null,
    val storageId: String? = null,
    val role: GroupMemberRole = GroupMemberRole.Unknown,
    val clientCapabilities: Long = 0L,
    val extendedCapabilities: Long = 0L,
    val networkId: Int = MSNP_WINDOWS_LIVE_NETWORK_ID,
    /** The group invitation has been sent and is still awaiting a response. */
    val isPending: Boolean = false,
)

internal fun Contact.withGroupPresence(ownEmail: String): Contact = if (!isGroup) this else copy(
    presence = if (!isBlocked && joinedMembers.any { !it.email.equals(ownEmail, true) && it.presence.isOnline })
        Presence.Online else Presence.Offline,
)

/** Resolve group-only members without adding them to the user's contact list. */
internal fun List<Contact>.resolveContact(contactId: String, profile: UserProfileSnapshot? = null): Contact? {
    firstOrNull { it.id.equals(contactId, ignoreCase = true) }?.let { return it }
    if (profile != null && profile.email.equals(contactId, ignoreCase = true)) {
        return Contact(
            profile.email.lowercase(),
            profile.username,
            profile.email,
            profile.presence,
            statusMessage = profile.statusMessage,
            currentMedia = profile.currentMedia,
            avatarUri = profile.avatarUri,
            isForwardListContact = false,
            clientCapabilities = if (profile.presence.isOnline) org.aralozkaya.msngr.protocol.Msnp18Protocol.CLIENT_ID else 0L,
            extendedCapabilities = if (profile.presence.isOnline) org.aralozkaya.msngr.protocol.Msnp18Protocol.EXTENDED_CAPABILITIES.toLong() else 0L,
        )
    }
    val members = asSequence().filter(Contact::isGroup).flatMap { it.members.asSequence() }
        .filter { it.email.equals(contactId, ignoreCase = true) }.toList()
    val member = members.minByOrNull { it.presence.priority } ?: return null
    return Contact(
        member.email.lowercase(),
        member.displayName,
        member.email,
        member.presence,
        avatarUri = members.firstNotNullOfOrNull { it.avatarUri },
        isForwardListContact = false,
        clientCapabilities = member.clientCapabilities,
        extendedCapabilities = member.extendedCapabilities,
        networkId = member.networkId,
    )
}

data class ChatMessage(
    val id: Long,
    val contactId: String,
    val author: MessageAuthor,
    val text: String,
    val timestampMillis: Long,
    val isNudge: Boolean = false,
    /** Null renders every shortcut; a non-null list renders only the listed local ranges. */
    val renderedEmoticonRanges: List<MsnEmoticonRange>? = null,
    val isSending: Boolean = false,
    val deliveryError: String? = null,
    val senderEmail: String? = null,
    val senderName: String? = null,
    val nativeStyle: NativeTextStyle = NativeTextStyle(),
    val inkDrawing: InkDrawing? = null,
    val voiceClip: org.aralozkaya.msngr.protocol.VoiceClip? = null,
    val isVoiceClipPending: Boolean = false,
    val voiceClipTransferError: String? = null,
    val wink: org.aralozkaya.msngr.protocol.WinkReference? = null,
    val isWinkPending: Boolean = false,
    val winkTransferError: String? = null,
    val autoPlayWink: Boolean = false,
    val autoPlayEmotionSound: Boolean = false,
    val fileTransfer: FileTransfer? = null,
) {
    val emotionSound: org.aralozkaya.msngr.protocol.EmotionSoundMessage?
        get() = if (author != MessageAuthor.System && !isInk && !isVoiceClip && wink == null && fileTransfer == null) org.aralozkaya.msngr.protocol.MsnEmotionSound.parse(text) else null
    val isInk: Boolean get() = inkDrawing != null
    val isVoiceClip: Boolean get() = voiceClip != null || isVoiceClipPending || voiceClipTransferError != null
}

data class ConversationState(
    val messages: List<ChatMessage> = emptyList(),
    val isContactTyping: Boolean = false,
    val isHistoryLoaded: Boolean = false,
    val canLoadOlderMessages: Boolean = false,
)

sealed interface MessengerEvent {
    data class IncomingMessage(
        val contactId: String,
        val messageId: Long,
        val isOffline: Boolean = false,
    ) : MessengerEvent {
        internal var account: AccountIdentity? = null
            private set
        internal var sessionToken: Any? = null
            private set

        internal constructor(
            contactId: String,
            messageId: Long,
            isOffline: Boolean = false,
            account: AccountIdentity?,
            sessionToken: Any? = null,
        ) : this(contactId, messageId, isOffline) {
            this.account = account
            this.sessionToken = sessionToken
        }
    }
    data object OfflineMessagesReceived : MessengerEvent
    data class IncomingNudge(
        val contactId: String,
    ) : MessengerEvent {
        internal var account: AccountIdentity? = null
            private set
        internal var sessionToken: Any? = null
            private set

        internal constructor(
            contactId: String,
            account: AccountIdentity?,
            sessionToken: Any? = null,
        ) : this(contactId) {
            this.account = account
            this.sessionToken = sessionToken
        }
    }
    data class PresenceChanged(
        val contactId: String,
        val presence: Presence,
        val previousPresence: Presence,
    ) : MessengerEvent
    data class ConnectionLost(
        val reason: String?,
        internal val sessionToken: Any? = null,
    ) : MessengerEvent
    data class SignedOut(val reason: String) : MessengerEvent
    data class OwnDisplayPictureChanged(val account: AccountIdentity, val personalMessage: String? = null) : MessengerEvent
    data class OwnPersonalStatusChanged(val account: AccountIdentity, val statusMessage: String) : MessengerEvent
    data class OwnCurrentMediaChanged(val account: AccountIdentity, val currentMedia: CurrentMedia?) : MessengerEvent
    data class OwnPresenceChanged(val account: AccountIdentity, val presence: Presence) : MessengerEvent
    data class ConversationRepliedElsewhere(
        val contactId: String,
    ) : MessengerEvent {
        internal var account: AccountIdentity? = null
            private set
        internal var sessionToken: Any? = null
            private set

        internal constructor(
            contactId: String,
            account: AccountIdentity?,
            sessionToken: Any? = null,
        ) : this(contactId) {
            this.account = account
            this.sessionToken = sessionToken
        }
    }
}

data class PortalState(
    val config: MsgrClientConfig = MsgrClientConfig(),
    val bannerAd: MessengerBannerAd? = null,
    val textAd: MessengerTextAd? = null,
    val whatsNew: List<WhatsNewActivity> = emptyList(),
    val isLoadingConfig: Boolean = false,
    val isLoadingWhatsNew: Boolean = false,
    val configError: String? = null,
    val whatsNewError: String? = null,
)

enum class ObservedMediaSource {
    LiveEvent,
    SignInSnapshot,
}

data class ObservedAccountMedia(
    val sequence: Long,
    val account: AccountIdentity,
    val media: CurrentMedia?,
    val source: ObservedMediaSource = ObservedMediaSource.LiveEvent,
)

class MessengerRepository(
    private val client: MsnpClient,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    private val awaitNetworkAccess: suspend () -> Unit = {},
    private val historyStore: ConversationHistoryStore = InMemoryConversationHistoryStore(),
    private val messengerPlusEnabled: () -> Boolean = { true },
    private val draftStore: ConversationDraftStore = ConversationDraftStore(),
    private val onConversationRead: (String) -> Unit = {},
    private val useMockServer: Boolean = client is MockMsnp18Client,
    private val onRemoteSignOut: (AccountIdentity) -> Unit = {},
    private val signOutOtherSessionsOnSignIn: (AccountIdentity) -> Boolean = { false },
    private val styleStore: ConversationStyleStore = ConversationStyleStore(),
    private val messageRequestStore: MessageRequestStore = MessageRequestStore(),
    private val onOwnPresenceChanged: (AccountIdentity, Presence) -> Unit = { _, _ -> },
    private val onReconnected: suspend (MessengerRepository, AccountIdentity, UserProfileSnapshot) -> Unit = { _, _, _ -> },
    private val dismissedRequestStore: DismissedRequestStore = DismissedRequestStore(),
) {
    private val repositoryScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private var nicknameJob: Job? = null
    private var personalMessageJob: Job? = null
    private var displayPictureJob: Job? = null
    private var automaticReconnectJob: Job? = null
    private val connectionMutex = Mutex()
    private val mediaPublishMutex = Mutex()
    private val sessionLock = Any()
    @Volatile private var sessionGeneration = 0L
    private val observedMediaSequence = AtomicLong(0L)
    private var retired = false
    @Volatile private var lastSignInRequest: SignInRequest? = null
    @Volatile private var appInForeground = true
    @Volatile private var persistentBackgroundConnection = false
    private sealed interface PendingMessageRequestEvent {
        val generation: Long
        val sessionToken: Any?

        data class Incoming(
            override val generation: Long,
            override val sessionToken: Any? = null,
            val contactId: String,
            val email: String,
            val preview: String,
            val timestampMillis: Long,
        ) : PendingMessageRequestEvent

        data class ReadCheckpoint(
            override val generation: Long,
            override val sessionToken: Any? = null,
            val contactId: String,
        ) : PendingMessageRequestEvent
    }
    private var pendingSignInGeneration: Long? = null
    private var pendingSignInAccount: AccountIdentity? = null
    private var pendingSignInPreviousToken: Any? = null
    private var pendingSignInConnectionLost: String? = null
    private var activeReconnectRestoreJob: Job? = null
    private val pendingMessageRequestEvents = mutableListOf<PendingMessageRequestEvent>()
    private val mutableConnectionIssue = MutableStateFlow<String?>(null)
    private val mutableSignOutReason = MutableStateFlow<String?>(null)
    private val mutableProfile = MutableStateFlow(
        UserProfileSnapshot("You", "", Presence.Online),
    )
    private val mutableObservedAccountMedia = MutableStateFlow<ObservedAccountMedia?>(null)
    private val mutableRequestAccount = MutableStateFlow<String?>(null)
    private val mutablePendingNudgeShakes = MutableStateFlow<Set<String>>(emptySet())

    val profile: StateFlow<UserProfileSnapshot> = mutableProfile.asStateFlow()
    val observedAccountMedia: StateFlow<ObservedAccountMedia?> = mutableObservedAccountMedia.asStateFlow()
    internal val currentObservedMediaSequence: Long get() = observedMediaSequence.get()
    val drafts: StateFlow<Map<String, String>> = accountData(draftStore.drafts)
    val textStyles = accountData(styleStore.styles)
    val contacts: StateFlow<List<Contact>> = client.contacts
    val lastMessageTimes: StateFlow<Map<String, Long>> =
        combine(historyStore.lastMessageTimes, client.messages, mutableRequestAccount) { stored, live, owner ->
            if (owner == null) return@combine emptyMap()
            if (live.isEmpty()) return@combine stored
            val merged = stored.toMutableMap()
            live.forEach { (contactId, entries) ->
                val liveTime = entries.latestExchangeTimestampMillis() ?: return@forEach
                val existing = merged[contactId]
                if (existing == null || liveTime > existing) {
                    merged[contactId] = liveTime
                }
            }
            merged.toMap()
        }.stateIn(repositoryScope + Dispatchers.Unconfined, SharingStarted.Eagerly, emptyMap())
    val portalState: StateFlow<PortalState> = client.portalState
    internal val liveTransferMessages get() = client.messages
    val nudgeCooldowns: StateFlow<Map<String, Long>> = client.nudgeCooldowns
    private val mutablePendingEmotionSounds = MutableStateFlow<Map<String, ChatMessage>>(emptyMap())
    private val queuedEmotionSoundIds = java.util.concurrent.ConcurrentHashMap<String, Long>()
    val pendingEmotionSounds = mutablePendingEmotionSounds.asStateFlow()
    fun consumePendingEmotionSound(contactId: String, id: Long) {
        mutablePendingEmotionSounds.update { if (it[contactId]?.id == id) it - contactId else it }
    }
    private val mutablePendingWinks = MutableStateFlow<Map<String, ChatMessage>>(emptyMap())
    private val queuedWinkIds = java.util.concurrent.ConcurrentHashMap<String, Long>()
    val pendingWinks = mutablePendingWinks.asStateFlow()
    fun consumePendingWink(contactId: String, id: Long) {
        mutablePendingWinks.update { if (it[contactId]?.id == id) it - contactId else it }
    }
    val pendingNudgeShakes: StateFlow<Set<String>> = mutablePendingNudgeShakes.asStateFlow()
    val contactRequests: StateFlow<List<ContactRequest>> = combine(
        client.contactRequests,
        dismissedRequestStore.state,
    ) { requests, dismissed ->
        requests.filterNot {
            dismissed.contactRequests[it.id.trim().lowercase(Locale.ROOT)] == it.membershipId
        }
    }.stateIn(repositoryScope + Dispatchers.Unconfined, SharingStarted.Eagerly, client.contactRequests.value)
    val groupInvitations: StateFlow<List<GroupInvitation>> = combine(
        client.groupInvitations,
        dismissedRequestStore.state,
    ) { invitations, dismissed ->
        invitations.filterNot {
            dismissed.groupInvitations[it.id.trim().lowercase(Locale.ROOT)] == groupInvitationFingerprint(it)
        }
    }.stateIn(repositoryScope + Dispatchers.Unconfined, SharingStarted.Eagerly, client.groupInvitations.value)
    val categories: StateFlow<List<ContactCategory>> = client.categories
    val messageRequests: StateFlow<List<MessageRequest>> = combine(
        messageRequestStore.requests,
        client.contacts,
        mutableRequestAccount,
    ) { stored, currentContacts, owner ->
        if (owner == null) return@combine emptyList()
        val byId = currentContacts.associateBy { it.id.lowercase(Locale.ROOT) }
        val byEmail = currentContacts.associateBy { it.email.trim().lowercase(Locale.ROOT) }
        stored.values
            .filter { request ->
                val contact = byId[request.conversationId.lowercase(Locale.ROOT)]
                    ?: byId[request.id]
                    ?: byEmail[request.id]
                contact == null || (!contact.isGroup && !contact.isForwardListContact && !contact.isBlocked)
            }
            .sortedByDescending { it.timestampMillis }
    }.stateIn(repositoryScope + Dispatchers.Unconfined, SharingStarted.Eagerly, emptyList())
    val groupInvitationInbox: StateFlow<GroupInvitationInbox> = combine(groupInvitations, mutableRequestAccount) { invitations, account ->
        GroupInvitationInbox(account, if (account == null) emptyList() else invitations)
    }.stateIn(repositoryScope, SharingStarted.Eagerly, GroupInvitationInbox())
    val contactRequestInbox: StateFlow<ContactRequestInbox> = combine(contactRequests, mutableRequestAccount) { requests, account ->
        ContactRequestInbox(account, if (account == null) emptyList() else requests)
    }.stateIn(repositoryScope, SharingStarted.Eagerly, ContactRequestInbox())
    val messageRequestInbox: StateFlow<MessageRequestInbox> = combine(messageRequests, mutableRequestAccount) { requests, account ->
        MessageRequestInbox(account, if (account == null) emptyList() else requests)
    }.stateIn(repositoryScope, SharingStarted.Eagerly, MessageRequestInbox())
    val events: SharedFlow<MessengerEvent> = client.events
    val sessions: StateFlow<List<AccountSession>> = client.sessions
    val displayPictureStorageIssue: StateFlow<String?> = client.displayPictureStorageIssue
    val signOutReason: StateFlow<String?> = mutableSignOutReason.asStateFlow()
    val connectionIssue: StateFlow<String?> = mutableConnectionIssue.asStateFlow()
    val hasSignedInSession: Boolean get() = lastSignInRequest != null
    val signedInAccountIdentity: AccountIdentity? get() = lastSignInRequest?.let {
        AccountIdentity.forServer(it.email, it.serverConfig, useMockServer)
    }
    val contactRequestAccountId: String? get() = mutableRequestAccount.value
    internal val activeClientSessionToken: Any? get() = client.activeSessionToken

    private fun <T> accountData(source: StateFlow<Map<String, T>>): StateFlow<Map<String, T>> =
        combine(source, mutableRequestAccount) { values, owner -> if (owner == null) emptyMap() else values }
            .stateIn(repositoryScope + Dispatchers.Unconfined, SharingStarted.Eagerly, emptyMap())

    internal fun isOutsideContactList(
        contactId: String,
        contact: Contact? = contactSnapshot(contactId),
    ): Boolean {
        val ownEmail = lastSignInRequest?.email?.takeIf(String::isNotBlank) ?: profile.value.email
        if (ownEmail.isNotBlank() && contactId.equals(ownEmail, ignoreCase = true)) return false
        return contact == null || (!contact.isGroup && !contact.isForwardListContact)
    }

    private fun matchesActiveSession(
        eventAccount: AccountIdentity?,
        eventSessionToken: Any?,
    ): Boolean {
        if (eventSessionToken != null && eventSessionToken !== client.activeSessionToken) return false
        if (eventAccount == null) return true
        val expected = if (mutableRequestAccount.value != null) signedInAccountIdentity else pendingSignInAccount
        return expected == eventAccount
    }

    private fun recordOrBufferMessageRequest(
        generation: Long,
        eventAccount: AccountIdentity? = null,
        eventSessionToken: Any? = null,
        contactId: String,
        preview: String,
        timestampMillis: Long,
    ) {
        synchronized(sessionLock) {
            if (retired || generation != sessionGeneration || !matchesActiveSession(eventAccount, eventSessionToken)) return
            val existing = client.contacts.value.firstOrNull {
                it.id.equals(contactId, ignoreCase = true) || it.email.equals(contactId, ignoreCase = true)
            }
            if (mutableRequestAccount.value != null) {
                if (isOutsideContactList(contactId, existing) && existing?.isBlocked != true) {
                    messageRequestStore.recordIncoming(
                        email = existing?.email ?: contactId,
                        preview = preview,
                        timestampMillis = timestampMillis,
                        conversationId = contactId,
                    )
                }
            } else {
                val activeSignIn = pendingSignInGeneration ?: return
                if (activeSignIn == sessionGeneration) {
                    pendingMessageRequestEvents += PendingMessageRequestEvent.Incoming(
                        generation = activeSignIn,
                        sessionToken = eventSessionToken,
                        contactId = contactId,
                        email = existing?.email ?: contactId,
                        preview = preview,
                        timestampMillis = timestampMillis,
                    )
                }
            }
        }
    }

    private fun markMessageRequestReadOrBuffer(
        generation: Long,
        eventAccount: AccountIdentity? = null,
        eventSessionToken: Any? = null,
        contactId: String,
    ) {
        synchronized(sessionLock) {
            if (retired || generation != sessionGeneration || !matchesActiveSession(eventAccount, eventSessionToken)) return
            if (mutableRequestAccount.value != null) {
                messageRequestStore.markRead(contactId)
            } else {
                val activeSignIn = pendingSignInGeneration ?: return
                if (activeSignIn == sessionGeneration) {
                    pendingMessageRequestEvents += PendingMessageRequestEvent.ReadCheckpoint(
                        generation = activeSignIn,
                        sessionToken = eventSessionToken,
                        contactId = contactId,
                    )
                }
            }
        }
    }

    init {
        repositoryScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { event ->
                if (event is MessengerEvent.IncomingMessage) {
                    val (message, generation) = synchronized(sessionLock) {
                        if (retired || !matchesActiveSession(event.account, event.sessionToken)) return@collect
                        messageSnapshot(event.contactId, event.messageId) to sessionGeneration
                    }
                    recordOrBufferMessageRequest(
                        generation = generation,
                        eventAccount = event.account,
                        eventSessionToken = event.sessionToken,
                        contactId = event.contactId,
                        preview = message?.text.orEmpty(),
                        timestampMillis = message?.timestampMillis ?: System.currentTimeMillis(),
                    )
                } else if (event is MessengerEvent.IncomingNudge) {
                    synchronized(sessionLock) {
                        if (retired || !matchesActiveSession(event.account, event.sessionToken)) return@collect
                        recordOrBufferMessageRequest(
                            generation = sessionGeneration,
                            eventAccount = event.account,
                            eventSessionToken = event.sessionToken,
                            contactId = event.contactId,
                            preview = "You received a nudge!",
                            timestampMillis = System.currentTimeMillis(),
                        )
                    }
                    val key = normalizeNudgeShakeKey(event.contactId)
                    if (key.isNotEmpty()) {
                        mutablePendingNudgeShakes.update { it + key }
                    }
                } else if (event is MessengerEvent.OwnDisplayPictureChanged && event.account == signedInAccountIdentity) {
                    event.personalMessage?.let { status -> mutableProfile.update { it.copy(statusMessage = status) } }
                } else if (event is MessengerEvent.OwnPersonalStatusChanged && event.account == signedInAccountIdentity) {
                    mutableProfile.update { it.copy(statusMessage = event.statusMessage) }
                } else if (event is MessengerEvent.OwnCurrentMediaChanged) {
                    synchronized(sessionLock) {
                        if (!retired && matchesActiveSession(event.account, null)) {
                            val seq = observedMediaSequence.incrementAndGet()
                            mutableObservedAccountMedia.value = ObservedAccountMedia(seq, event.account, event.currentMedia)
                            if (event.account == signedInAccountIdentity) {
                                mutableProfile.update { it.copy(currentMedia = event.currentMedia) }
                            }
                        }
                    }
                } else if (event is MessengerEvent.OwnPresenceChanged && event.account == signedInAccountIdentity) {
                    mutableProfile.update { it.copy(presence = event.presence) }
                    onOwnPresenceChanged(event.account, event.presence)
                } else if (event is MessengerEvent.ConversationRepliedElsewhere) {
                    synchronized(sessionLock) {
                        if (retired || !matchesActiveSession(event.account, event.sessionToken)) return@collect
                        markMessageRequestReadOrBuffer(
                            generation = sessionGeneration,
                            eventAccount = event.account,
                            eventSessionToken = event.sessionToken,
                            contactId = event.contactId,
                        )
                    }
                    clearPendingNudgeShake(event.contactId)
                    mutablePendingWinks.update { it - event.contactId }
                    mutablePendingEmotionSounds.update { it - event.contactId }
                    onConversationRead(event.contactId)
                } else if (event is MessengerEvent.SignedOut) {
                    val generation = synchronized(sessionLock) { sessionGeneration }
                    repositoryScope.launch {
                        connectionMutex.withLock {
                            val account = synchronized(sessionLock) {
                                if (retired || generation != sessionGeneration) return@withLock
                                val owner = signedInAccountIdentity ?: return@withLock
                                logout()
                                owner
                            }
                            onRemoteSignOut(account)
                            mutableSignOutReason.value = event.reason
                        }
                    }
                } else if (event is MessengerEvent.ConnectionLost) {
                    val reason = event.reason?.takeIf(String::isNotBlank) ?: "Connection interrupted"
                    val shouldReconnect = synchronized(sessionLock) {
                        if (retired || (event.sessionToken != null && event.sessionToken !== client.activeSessionToken)) {
                            return@synchronized false
                        }
                        if (pendingSignInGeneration == sessionGeneration) {
                            val matchesReplacement = event.sessionToken == null ||
                                (event.sessionToken === client.activeSessionToken && event.sessionToken !== pendingSignInPreviousToken)
                            if (matchesReplacement) {
                                pendingSignInConnectionLost = reason
                            }
                        }
                        if (lastSignInRequest != null) {
                            mutableConnectionIssue.value = reason
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldReconnect) startAutomaticReconnect()
                }
            }
        }
        repositoryScope.launch {
            client.messages.collect { messages ->
                synchronized(sessionLock) {
                    if (mutableRequestAccount.value != null && messages == client.messages.value) {
                        historyStore.merge(messages)
                        messages.forEach { (contactId, entries) ->
                            entries.lastOrNull { it.autoPlayEmotionSound && it.emotionSound != null }?.let { message ->
                                if (message.id > (queuedEmotionSoundIds[contactId] ?: Long.MIN_VALUE)) {
                                    queuedEmotionSoundIds[contactId] = message.id
                                    mutablePendingEmotionSounds.update { it + (contactId to message) }
                                }
                            }
                            entries.lastOrNull { it.autoPlayWink && it.wink != null && it.winkTransferError == null }?.let { message ->
                                if (message.id > (queuedWinkIds[contactId] ?: Long.MIN_VALUE)) {
                                    queuedWinkIds[contactId] = message.id
                                    mutablePendingWinks.update { it + (contactId to message) }
                                }
                            }
                        }
                    }
                }
            }
        }
        repositoryScope.launch(Dispatchers.Default) {
            client.contacts.collect { currentContacts ->
                synchronized(sessionLock) {
                    if (mutableRequestAccount.value != null && !retired && currentContacts === client.contacts.value) {
                        pruneResolvedMessageRequests(currentContacts)
                    }
                }
            }
        }
        repositoryScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            client.authoritativeContactRequests.collect { snapshot ->
                if (snapshot == null) return@collect
                synchronized(sessionLock) {
                    if (!retired && mutableRequestAccount.value != null && matchesActiveSession(snapshot.account, snapshot.sessionToken)) {
                        dismissedRequestStore.retainActiveContactRequests(snapshot.items)
                    }
                }
            }
        }
        repositoryScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            client.authoritativeGroupInvitations.collect { snapshot ->
                if (snapshot == null) return@collect
                synchronized(sessionLock) {
                    if (!retired && mutableRequestAccount.value != null && matchesActiveSession(snapshot.account, snapshot.sessionToken)) {
                        dismissedRequestStore.retainActiveGroupInvitations(snapshot.items)
                    }
                }
            }
        }
    }

    private fun pruneResolvedMessageRequests(currentContacts: List<Contact>) {
        currentContacts.forEach { contact ->
            if (contact.isForwardListContact || contact.isBlocked || contact.isGroup) {
                messageRequestStore.remove(contact.id)
                if (!contact.email.equals(contact.id, ignoreCase = true)) {
                    messageRequestStore.remove(contact.email)
                }
            }
            if (contact.isGroup) {
                dismissedRequestStore.clearGroupInvitation(contact.id)
            } else if (contact.isForwardListContact || contact.isBlocked) {
                dismissedRequestStore.clearContactRequest(contact.id)
                if (!contact.email.equals(contact.id, ignoreCase = true)) {
                    dismissedRequestStore.clearContactRequest(contact.email)
                }
            }
        }
    }

    suspend fun signIn(request: SignInRequest): Result<UserProfileSnapshot> =
        signIn(request, isRememberedCurrent = { true }, activateRemembered = null)

    internal suspend fun signIn(
        request: SignInRequest,
        isRememberedCurrent: () -> Boolean,
        activateRemembered: (() -> Boolean)?,
    ): Result<UserProfileSnapshot> = connectionMutex.withLock {
        val account = AccountIdentity.forServer(request.email, request.serverConfig, useMockServer)
        val generation = synchronized(sessionLock) {
            if (retired || (activateRemembered != null && lastSignInRequest != null && signedInAccountIdentity != account)) {
                return@withLock expiredSession()
            }
            if (lastSignInRequest == request && mutableConnectionIssue.value == null) {
                if (activateRemembered?.invoke() == false) return@withLock expiredSession()
                return@withLock Result.success(mutableProfile.value)
            }
            if (lastSignInRequest != null && account != signedInAccountIdentity) logout()
            mutableSignOutReason.value = null
            if (lastSignInRequest == null) sessionGeneration++
            sessionGeneration
        }
        authenticate(request, account, generation, isRememberedCurrent, activateRemembered)
    }

    suspend fun reconnect(
        expected: AccountIdentity? = null,
        onlyIfDisconnected: Boolean = false,
    ): Result<UserProfileSnapshot> {
        var restoreJobToAwait: Job? = null
        val result = connectionMutex.withLock {
            val request = lastSignInRequest
                ?: return@withLock Result.failure(
                    SessionUnavailableException("The previous sign-in session is no longer available."),
                )
            val account = AccountIdentity.forServer(request.email, request.serverConfig, useMockServer)
            val generation = synchronized(sessionLock) {
                if (request !== lastSignInRequest || retired || (expected != null && expected != account)) {
                    return@withLock expiredSession()
                }
                if (onlyIfDisconnected && mutableConnectionIssue.value == null) {
                    restoreJobToAwait = activeReconnectRestoreJob
                    return@withLock Result.success(mutableProfile.value)
                }
                sessionGeneration
            }
            val reconnectRequest = request.copy(initialPresence = mutableProfile.value.presence)
            authenticate(reconnectRequest, account, generation).onSuccess { serverProfile ->
                val restoreJob = repositoryScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        onReconnected(this@MessengerRepository, account, serverProfile)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Keep the reconnected session active if profile restoration hits a transient fault.
                    }
                }
                synchronized(sessionLock) {
                    if (!retired && sessionGeneration == generation) {
                        activeReconnectRestoreJob?.cancel()
                        activeReconnectRestoreJob = restoreJob
                        restoreJobToAwait = restoreJob
                    }
                }
                if (restoreJobToAwait === restoreJob) {
                    restoreJob.invokeOnCompletion {
                        synchronized(sessionLock) {
                            if (activeReconnectRestoreJob === restoreJob) {
                                activeReconnectRestoreJob = null
                            }
                        }
                    }
                    restoreJob.start()
                } else {
                    restoreJob.cancel()
                }
            }
        }
        restoreJobToAwait?.join()
        return result
    }

    private fun expiredSession() = Result.failure<UserProfileSnapshot>(
        SessionUnavailableException("The sign-in session has ended."),
    )

    private suspend fun authenticate(
        request: SignInRequest,
        account: AccountIdentity,
        generation: Long,
        isRememberedCurrent: () -> Boolean = { true },
        activateRemembered: (() -> Boolean)? = null,
    ): Result<UserProfileSnapshot> {
        var clientAccepted = false
        var observedSeqBeforeSignIn = 0L
        try {
            synchronized(sessionLock) {
                requireCurrentSession(generation)
                pendingSignInGeneration = generation
                pendingSignInAccount = account
                pendingSignInPreviousToken = client.activeSessionToken
                pendingSignInConnectionLost = null
                pendingMessageRequestEvents.clear()
                observedSeqBeforeSignIn = observedMediaSequence.get()
            }
            val profile = client.signIn(request).getOrThrow()
            clientAccepted = true
            synchronized(sessionLock) { requireCurrentSession(generation) }
            if (signOutOtherSessionsOnSignIn(account)) {
                if (!isRememberedCurrent()) throw SessionUnavailableException("The selected account has changed.")
                try {
                    client.logOutOtherSessions()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    throw IllegalStateException("Could not sign you out of all other places. ${error.message.orEmpty()}", error)
                }
            }
            var committedProfile = profile
            withContext(Dispatchers.IO) {
                synchronized(sessionLock) {
                    requireCurrentSession(generation)
                    pendingSignInConnectionLost?.let { reason -> throw IllegalStateException(reason) }
                    draftStore.selectAccount(account.storageId)
                    styleStore.selectAccount(account.storageId)
                    messageRequestStore.selectAccount(account.storageId)
                    dismissedRequestStore.selectAccount(account.storageId)
                    historyStore.selectAccount(account.storageId)
                    historyStore.merge(client.messages.value)
                    if (activateRemembered?.invoke() == false) throw SessionUnavailableException("The selected account has changed.")
                    pruneResolvedMessageRequests(client.contacts.value)
                    client.authoritativeContactRequests.value?.let { snapshot ->
                        if (matchesActiveSession(snapshot.account, snapshot.sessionToken)) {
                            dismissedRequestStore.retainActiveContactRequests(snapshot.items)
                        }
                    }
                    client.authoritativeGroupInvitations.value?.let { snapshot ->
                        if (matchesActiveSession(snapshot.account, snapshot.sessionToken)) {
                            dismissedRequestStore.retainActiveGroupInvitations(snapshot.items)
                        }
                    }
                    val existingObserved = mutableObservedAccountMedia.value
                    if (existingObserved != null &&
                        existingObserved.account == account &&
                        existingObserved.sequence > observedSeqBeforeSignIn
                    ) {
                        committedProfile = profile.copy(currentMedia = existingObserved.media)
                    } else {
                        committedProfile = profile
                        mutableObservedAccountMedia.value = ObservedAccountMedia(
                            sequence = observedMediaSequence.incrementAndGet(),
                            account = account,
                            media = profile.currentMedia,
                            source = ObservedMediaSource.SignInSnapshot,
                        )
                    }
                    lastSignInRequest = request
                    mutableRequestAccount.value = account.storageId
                    mutableProfile.value = committedProfile
                    activeReconnectRestoreJob?.cancel()
                    activeReconnectRestoreJob = null
                    mutableConnectionIssue.value = null
                    val buffered = pendingMessageRequestEvents.filter { it.generation == generation }
                    pendingMessageRequestEvents.clear()
                    if (pendingSignInGeneration == generation) {
                        pendingSignInGeneration = null
                        pendingSignInAccount = null
                        pendingSignInPreviousToken = null
                        pendingSignInConnectionLost = null
                    }
                    buffered.forEach { pending ->
                        if (pending.sessionToken != null && pending.sessionToken !== client.activeSessionToken) {
                            return@forEach
                        }
                        when (pending) {
                            is PendingMessageRequestEvent.Incoming -> {
                                val existing = client.contacts.value.firstOrNull {
                                    it.id.equals(pending.contactId, ignoreCase = true) ||
                                        it.email.equals(pending.contactId, ignoreCase = true)
                                }
                                if (isOutsideContactList(pending.contactId, existing) && existing?.isBlocked != true) {
                                    messageRequestStore.recordIncoming(
                                        email = existing?.email ?: pending.email,
                                        preview = pending.preview,
                                        timestampMillis = pending.timestampMillis,
                                        conversationId = pending.contactId,
                                    )
                                }
                            }
                            is PendingMessageRequestEvent.ReadCheckpoint -> {
                                messageRequestStore.markRead(pending.contactId)
                            }
                        }
                    }
                    startOfflineMessageDelivery(account)
                }
            }
            return Result.success(committedProfile)
        } catch (error: Exception) {
            synchronized(sessionLock) {
                if (pendingSignInGeneration == generation) {
                    pendingSignInGeneration = null
                    pendingSignInAccount = null
                    pendingSignInPreviousToken = null
                    pendingSignInConnectionLost = null
                }
                pendingMessageRequestEvents.removeAll { it.generation == generation }
                if (clientAccepted || error is CancellationException) client.close()
                if (generation == sessionGeneration) {
                    if (lastSignInRequest == null) {
                        deselectStores()
                    } else {
                        mutableConnectionIssue.value = error.message?.takeIf(String::isNotBlank) ?: "Connection interrupted"
                    }
                }
            }
            if (error is CancellationException) throw error
            return Result.failure(error)
        }
    }

    private fun requireCurrentSession(generation: Long) {
        if (generation != sessionGeneration) throw SessionUnavailableException("The sign-in session has ended.")
    }

    private fun startOfflineMessageDelivery(account: AccountIdentity) {
        client.startOfflineMessageDelivery { message ->
            withContext(Dispatchers.IO) {
                synchronized(sessionLock) {
                    check(mutableRequestAccount.value == account.storageId) { "The account changed while offline messages were downloading." }
                    historyStore.persistOfflineMessage(message)
                }
            }
        }
    }

    fun setLocalProfile(
        profile: UserProfileSnapshot,
        publishStoredSettings: Boolean = false,
        displayPictureBytes: ByteArray? = null,
        publishDisplayPicture: Boolean = true,
        publishStatusMessage: Boolean = publishStoredSettings,
        account: AccountIdentity? = null,
    ): Unit = synchronized(sessionLock) {
        if (account != null && signedInAccountIdentity != account) return
        mutableProfile.value = if (
            profile.email.equals(mutableProfile.value.email, ignoreCase = true) &&
            profile.currentMedia == null
        ) {
            profile.copy(currentMedia = mutableProfile.value.currentMedia)
        } else {
            profile
        }
        if (publishStoredSettings) {
            nicknameJob?.cancel()
            nicknameJob = repositoryScope.launch {
                runCatching {
                    client.changeNickname(
                        profile.username.trim().withoutMessengerPlusFormattingIfDisabled(),
                    )
                }
            }
            if (publishStatusMessage) {
                personalMessageJob?.cancel()
                personalMessageJob = repositoryScope.launch {
                    runCatching {
                        client.changePersonalMessage(
                            profile.statusMessage.trim().withoutMessengerPlusFormattingIfDisabled(),
                        )
                    }
                }
            }
            if (publishDisplayPicture && (displayPictureBytes != null || profile.avatarUri == null)) {
                displayPictureJob?.cancel()
                displayPictureJob = repositoryScope.launch {
                    runCatching { client.changeDisplayPicture(displayPictureBytes) }
                }
            }
        }
    }

    fun setPresence(presence: Presence) {
        mutableProfile.update { it.copy(presence = presence) }
        repositoryScope.launch { client.changePresence(presence) }
    }

    fun setStatusMessage(statusMessage: String) {
        val normalized = statusMessage
            .replace('\r', ' ')
            .replace('\n', ' ')
            .withoutMessengerPlusFormattingIfDisabled()
        if (mutableProfile.value.statusMessage == normalized) return
        mutableProfile.update { it.copy(statusMessage = normalized) }
        personalMessageJob?.cancel()
        personalMessageJob = repositoryScope.launch {
            delay(PERSONAL_MESSAGE_DEBOUNCE_MILLIS)
            runCatching { client.changePersonalMessage(normalized.trim()) }
        }
    }

    /** Updates and awaits publication of the signed-in user's personal status message. */
    suspend fun updateStatusMessage(statusMessage: String, account: AccountIdentity? = null): Result<Unit> = connectionMutex.withLock {
        if (account != null && signedInAccountIdentity != account) {
            return@withLock Result.failure(SessionUnavailableException("The signed-in account changed."))
        }
        val normalized = statusMessage
            .replace('\r', ' ')
            .replace('\n', ' ')
            .withoutMessengerPlusFormattingIfDisabled()
            .trim()
        personalMessageJob?.cancel()
        val generation = sessionGeneration
        val previous = mutableProfile.value.statusMessage
        mutableProfile.update { it.copy(statusMessage = normalized) }
        val result = runCatching {
            client.changePersonalMessage(normalized)
        }
        result.onFailure { error ->
            mutableProfile.update { current ->
                if (generation == sessionGeneration && current.statusMessage == normalized) current.copy(statusMessage = previous) else current
            }
            if (error is CancellationException) throw error
        }
        result
    }

    /** Updates and awaits publication of the signed-in user's MSNP `<CurrentMedia>` state. */
    suspend fun updateCurrentMedia(
        media: CurrentMedia?,
        account: AccountIdentity? = null,
        expectedObservedSequence: Long? = null,
        expectedPreviousMedia: CurrentMedia? = null,
        requireExpectedPrevious: Boolean = false,
    ): Result<Unit> = mediaPublishMutex.withLock {
        val (generation, seqBefore, previous) = synchronized(sessionLock) {
            if (!hasSignedInSession) return@withLock Result.success(Unit)
            if (account != null && signedInAccountIdentity != account) {
                return@withLock Result.failure(SessionUnavailableException("The signed-in account changed."))
            }
            val currentSeq = observedMediaSequence.get()
            if (expectedObservedSequence != null && currentSeq != expectedObservedSequence) {
                return@withLock Result.failure(SessionUnavailableException("Account media changed before sending."))
            }
            Triple(sessionGeneration, currentSeq, mutableProfile.value.currentMedia)
        }
        val result = runCatching {
            if (requireExpectedPrevious) {
                val applied = client.changeCurrentMediaIfMatches(media, expectedPreviousMedia)
                if (!applied) {
                    throw SessionUnavailableException("Account media changed before sending.")
                }
            } else {
                client.changeCurrentMedia(media)
            }
        }
        synchronized(sessionLock) {
            if (result.isSuccess) {
                if (generation == sessionGeneration && observedMediaSequence.get() == seqBefore) {
                    mutableProfile.update { it.copy(currentMedia = media) }
                }
            } else {
                val error = result.exceptionOrNull()
                if (error is CancellationException) throw error
                if (generation == sessionGeneration &&
                    observedMediaSequence.get() == seqBefore &&
                    mutableProfile.value.currentMedia == media
                ) {
                    mutableProfile.update { it.copy(currentMedia = previous) }
                }
            }
        }
        result
    }

    suspend fun updateProfile(
        username: String,
        avatarUri: String?,
        displayPictureBytes: ByteArray? = null,
        updateDisplayPicture: Boolean? = null,
    ): Result<Unit> = connectionMutex.withLock {
        clientResult {
            val generation = sessionGeneration
            val normalizedUsername = username.trim().withoutMessengerPlusFormattingIfDisabled()
            val nicknameChanged = mutableProfile.value.username != normalizedUsername
            val displayPictureChanged = updateDisplayPicture ?: (mutableProfile.value.avatarUri != avatarUri ||
                displayPictureBytes != null)
            if (displayPictureChanged) {
                displayPictureJob?.cancel()
                client.changeDisplayPicture(displayPictureBytes)
            }
            if (nicknameChanged) {
                nicknameJob?.cancel()
                client.changeNickname(normalizedUsername)
            }
            synchronized(sessionLock) {
                requireCurrentSession(generation)
                mutableProfile.update {
                    it.copy(username = normalizedUsername, avatarUri = if (displayPictureChanged) avatarUri else it.avatarUri)
                }
            }
        }
    }

    fun contact(contactId: String): Flow<Contact?> =
        combine(contacts, profile, messageRequests) { list, currentProfile, pendingMessages ->
            resolveContactOrMessageRequest(list, currentProfile, pendingMessages, contactId)
        }

    suspend fun refreshContactPicture(contactId: String) = client.refreshContactPicture(contactId)

    suspend fun fetchOwnDisplayPicture(): org.aralozkaya.msngr.IncomingDisplayPicture =
        client.fetchOwnDisplayPicture()

    fun syncedDisplayPictureStorageHash(localBytes: ByteArray?): String? =
        client.syncedDisplayPictureStorageHash(localBytes)

    internal fun showStoredDisplayPicture(avatarUri: String?, account: AccountIdentity) {
        mutableProfile.update { current ->
            if (signedInAccountIdentity == account && current.email.trim().equals(account.email, ignoreCase = true))
                current.copy(avatarUri = avatarUri)
            else current
        }
    }

    /** Reconciliation changes only the picture; it must not overwrite newer profile text edits. */
    suspend fun useDisplayPicture(avatarUri: String?, bytes: ByteArray?, publish: Boolean, account: AccountIdentity) = connectionMutex.withLock {
        check(signedInAccountIdentity == account) { "The signed-in account changed. Please try again." }
        displayPictureJob?.cancel()
        if (publish) client.changeDisplayPicture(bytes) else client.adoptIncomingDisplayPicture(bytes)
        synchronized(sessionLock) {
            check(signedInAccountIdentity == account) { "The signed-in account changed. Please try again." }
            mutableProfile.update { it.copy(avatarUri = avatarUri) }
        }
    }

    fun conversation(contactId: String): Flow<ConversationState> =
        combine(historyStore.messages, client.typing, historyStore.pageStates, mutableRequestAccount) {
                messages, typing, pageStates, owner ->
            if (owner == null) return@combine ConversationState()
            val pageState = pageStates[contactId] ?: ConversationHistoryPageState()
            ConversationState(
                messages = messages[contactId].orEmpty(),
                isContactTyping = typing[contactId] == true,
                isHistoryLoaded = pageState.isInitialPageLoaded,
                canLoadOlderMessages = pageState.canLoadOlder,
            )
        }

    private suspend fun withHistory(action: () -> Unit) {
        val generation = synchronized(sessionLock) { sessionGeneration }
        withContext(Dispatchers.IO) {
            synchronized(sessionLock) {
                if (retired || generation != sessionGeneration) throw CancellationException("The account changed.")
                action()
            }
        }
    }

    suspend fun loadConversation(contactId: String) = withHistory { historyStore.loadLatest(contactId) }

    suspend fun loadOlderMessages(contactId: String) = withHistory { historyStore.loadOlder(contactId) }

    fun sendMessage(
        contactId: String,
        text: String,
        renderedEmoticonRanges: List<MsnEmoticonRange>? = null,
    ) = synchronized(sessionLock) {
        val outgoing = prepareOutgoingMessage(text, renderedEmoticonRanges)
        val style = textStyles.value[contactId.lowercase(java.util.Locale.ROOT)] ?: NativeTextStyle()
        queueSessionSend { client.sendStyledMessage(contactId, outgoing.first, outgoing.second, style) }
    }

    private fun queueSessionSend(action: suspend () -> Unit) {
        val generation = sessionGeneration
        val account = mutableRequestAccount.value
        repositoryScope.launch {
            connectionMutex.withLock {
                if (sessionGeneration == generation && mutableRequestAccount.value == account) action()
            }
        }
    }

    suspend fun sendMessageNow(contactId: String, text: String): Result<Unit> =
        client.sendStyledMessage(
            contactId,
            text.withoutMessengerPlusFormattingIfDisabled(),
            null,
            textStyles.value[contactId.lowercase(java.util.Locale.ROOT)] ?: NativeTextStyle(),
        )

    /** A null contact means the notification target was removed or blocked before delivery. */
    internal suspend fun sendNotificationAction(
        accountKey: String,
        contactId: String,
        reply: String?,
    ): Result<Contact?> = connectionMutex.withLock {
        if (signedInAccountIdentity?.storageKey != accountKey) {
            return@withLock Result.failure(SessionUnavailableException("The account for this notification has changed."))
        }
        val contact = contactSnapshot(contactId)?.takeUnless(Contact::isBlocked)
            ?: return@withLock Result.success(null)
        clientResult {
            if (reply == null) {
                sendNudgeNow(contactId).getOrThrow()
            } else {
                markRead(contactId, dismissNotification = false)
                sendMessageNow(contactId, reply).getOrThrow()
            }
            contact
        }
    }

    fun sendInk(contactId: String, drawing: InkDrawing) {
        queueSessionSend { client.sendInkMessage(contactId, drawing) }
    }

    suspend fun sendInkNow(contactId: String, drawing: InkDrawing): Result<Unit> =
        client.sendInkMessage(contactId, drawing)

    suspend fun sendEmotionSound(contactId: String, sound: org.aralozkaya.msngr.protocol.EmotionSound): Result<Unit> {
        val result = client.sendStyledMessage(contactId, org.aralozkaya.msngr.protocol.MsnEmotionSound.message(sound), null,
            textStyles.value[contactId.lowercase(java.util.Locale.ROOT)] ?: NativeTextStyle())
        if (result.isSuccess) client.messages.value[contactId]?.lastOrNull { it.author == MessageAuthor.Me && it.emotionSound?.sound?.id == sound.id }?.let { message ->
            mutablePendingEmotionSounds.update { it + (contactId to message) }
        }
        return result
    }

    val photoShares: StateFlow<Map<String, PhotoShare>> get() = client.photoShares
    suspend fun requestPhotoOriginal(contactId: String, shareId: String, photoId: String): Result<Unit> = client.requestPhotoOriginal(contactId, shareId, photoId)
    suspend fun sharePhotos(contactId: String, photos: List<PhotoToShare>): Result<Unit> = client.sharePhotos(contactId, photos)
    suspend fun acceptPhotos(contactId: String, id: String): Result<Unit> = client.acceptPhotos(contactId, id)
    suspend fun stopPhotos(contactId: String, id: String): Result<Unit> = client.stopPhotos(contactId, id)
    suspend fun selectPhoto(contactId: String, id: String, photoId: String): Result<Unit> = client.selectPhoto(contactId, id, photoId)

    val gameSessions: StateFlow<Map<String, GameSession>> get() = client.gameSessions
    suspend fun startGame(contactId: String, entry: GameCatalogEntry): Result<Unit> = client.startGame(contactId, entry)
    suspend fun acceptGame(contactId: String, id: String): Result<Unit> = client.acceptGame(contactId, id)
    suspend fun stopGame(contactId: String, id: String): Result<Unit> = client.stopGame(contactId, id)
    suspend fun initializeGameChannel(contactId: String, id: String): Result<Unit> = client.initializeGameChannel(contactId, id)
    suspend fun sendGameData(contactId: String, id: String, payload: String): Result<Unit> = client.sendGameData(contactId, id, payload)

    suspend fun sendFile(contactId: String, file: java.io.File, name: String): Result<Unit> = client.sendFile(contactId, file, name)
    suspend fun acceptFile(contactId: String, id: String): Result<Unit> = client.acceptFile(contactId, id)
    suspend fun cancelFile(contactId: String, id: String): Result<Unit> = client.cancelFile(contactId, id)

    suspend fun sendWink(contactId: String, wink: org.aralozkaya.msngr.protocol.WinkReference, bytes: ByteArray): Result<Unit> =
        client.sendWink(contactId, wink, bytes)

    suspend fun sendVoiceClip(contactId: String, clip: org.aralozkaya.msngr.protocol.VoiceClip): Result<Unit> =
        client.sendVoiceClip(contactId, clip)

    fun retryMessage(contactId: String, messageId: Long) {
        queueSessionSend {
            val message = messageSnapshot(contactId, messageId) ?: return@queueSessionSend
            if ((message.author == MessageAuthor.Me && !message.isNudge &&
                !message.isSending && message.deliveryError != null) ||
                (message.author == MessageAuthor.Contact && message.wink != null &&
                    !message.isWinkPending && message.winkTransferError != null)
            ) {
                client.retryMessage(message)
            }
        }
    }

    private fun prepareOutgoingMessage(
        text: String,
        renderedEmoticonRanges: List<MsnEmoticonRange>?,
    ): Pair<String, List<MsnEmoticonRange>?> {
        if (messengerPlusEnabled()) return text to renderedEmoticonRanges
        val parsed = MessengerPlusTextCodec.parse(text)
        return parsed.text to renderedEmoticonRanges?.mapNotNull(parsed::textRangeForSource)
    }

    private fun String.withoutMessengerPlusFormattingIfDisabled(): String =
        if (messengerPlusEnabled()) this else messengerPlusPlainText()

    fun updateDraft(contactId: String, text: String) = synchronized(sessionLock) {
        if (mutableRequestAccount.value != null) draftStore.update(contactId, text)
    }

    fun updateTextStyle(contactId: String, style: NativeTextStyle) = synchronized(sessionLock) {
        if (mutableRequestAccount.value != null) styleStore.update(contactId, style)
    }

    fun markTextSizeNoticeShown(contactId: String): Boolean = synchronized(sessionLock) {
        mutableRequestAccount.value != null && styleStore.markSizeNoticeShown(contactId)
    }

    fun sendTyping(contactId: String) {
        queueSessionSend { client.sendTyping(contactId) }
    }

    fun sendNudge(contactId: String) {
        queueSessionSend { client.sendNudge(contactId) }
    }

    suspend fun sendNudgeNow(contactId: String): Result<Unit> =
        client.sendNudgeWithResult(contactId)

    fun consumePendingNudgeShake(contactId: String): Boolean {
        val key = normalizeNudgeShakeKey(contactId)
        if (key.isEmpty()) return false
        var consumed = false
        mutablePendingNudgeShakes.update { current ->
            if (key in current) {
                consumed = true
                current - key
            } else {
                consumed = false
                current
            }
        }
        return consumed
    }

    private fun clearPendingNudgeShake(contactId: String) {
        val key = normalizeNudgeShakeKey(contactId)
        if (key.isNotEmpty()) {
            mutablePendingNudgeShakes.update { it - key }
        }
    }

    private fun normalizeNudgeShakeKey(contactId: String): String =
        contactId.trim().lowercase(Locale.ROOT)

    fun blockContact(contactId: String) {
        val blockGeneration = synchronized(sessionLock) {
            if (!retired && mutableRequestAccount.value != null) {
                messageRequestStore.remove(contactId)
                sessionGeneration
            } else null
        }
        clearPendingNudgeShake(contactId)
        repositoryScope.launch {
            if (runCatching { client.blockContact(contactId) }.isSuccess && blockGeneration != null) {
                synchronized(sessionLock) {
                    if (!retired && blockGeneration == sessionGeneration && mutableRequestAccount.value != null) {
                        dismissedRequestStore.clearContactRequest(contactId)
                    }
                }
            }
        }
    }

    fun unblockContact(contactId: String) {
        repositoryScope.launch { runCatching { client.unblockContact(contactId) } }
    }

    suspend fun addContact(email: String, message: String = ""): Result<Unit> {
        val generation = synchronized(sessionLock) { sessionGeneration }
        return signedInOperation("Sign in before adding a contact.") {
            client.addContact(email, message)
        }.also { result ->
            if (result.isSuccess) {
                synchronized(sessionLock) {
                    if (!retired && generation == sessionGeneration && mutableRequestAccount.value != null) {
                        messageRequestStore.remove(email)
                        dismissedRequestStore.clearContactRequest(email)
                    }
                }
            }
        }
    }

    suspend fun addContactFromConversation(email: String): Result<Unit> {
        val normalized = email.trim().lowercase(Locale.ROOT)
        val pendingRequest = client.contactRequests.value.firstOrNull {
            it.id.trim().lowercase(Locale.ROOT) == normalized
        }
        return if (pendingRequest != null) {
            respondToContactRequest(pendingRequest.id, accept = true, block = false)
        } else {
            addContact(email)
        }
    }

    suspend fun createCategory(name: String, memberIds: List<String> = emptyList()): Result<String> =
        signedInOperation { client.createCategory(name, memberIds) }

    suspend fun renameCategory(categoryId: String, newName: String): Result<Unit> =
        signedInOperation { client.renameCategory(categoryId, newName) }

    suspend fun updateCategoryMembers(categoryId: String, memberIds: Set<String>): Result<Unit> =
        signedInOperation { client.updateCategoryMembers(categoryId, memberIds) }

    suspend fun deleteCategory(categoryId: String): Result<Unit> =
        signedInOperation { client.deleteCategory(categoryId) }

    suspend fun setContactCategories(contactId: String, categoryIds: Set<String>): Result<Unit> =
        signedInOperation { client.setContactCategories(contactId, categoryIds) }

    suspend fun setContactFavorite(contactId: String, favorite: Boolean): Result<Unit> =
        signedInOperation { client.setContactFavorite(contactId, favorite) }

    suspend fun createGroup(name: String): Result<String> = signedInOperation { client.createGroup(name) }
    suspend fun setGroupBlocked(groupId: String, blocked: Boolean): Result<Unit> = signedInOperation {
        val group = client.contacts.value.firstOrNull { it.id == groupId && it.isGroup }
            ?: error("This group is no longer available.")
        if (blocked) client.blockContact(group.id) else client.unblockContact(group.id)
        if (blocked) {
            clearPendingNudgeShake(groupId)
            mutablePendingWinks.update { it - groupId }
            mutablePendingEmotionSounds.update { it - groupId }
            queuedEmotionSoundIds.remove(groupId)
            onConversationRead(groupId)
        }
    }
    suspend fun inviteGroupMembers(groupId: String, emails: List<String>, message: String = ""): Result<Unit> = signedInOperation { client.inviteGroupMembers(groupId, emails, message) }
    suspend fun leaveGroup(groupId: String): Result<Unit> {
        val generation = synchronized(sessionLock) { sessionGeneration }
        return signedInOperation {
            client.leaveGroup(groupId)
            clearPendingNudgeShake(groupId)
            onConversationRead(groupId)
        }.also { result ->
            if (result.isSuccess) {
                synchronized(sessionLock) {
                    if (!retired && generation == sessionGeneration && mutableRequestAccount.value != null) {
                        dismissedRequestStore.clearGroupInvitation(groupId)
                    }
                }
            }
        }
    }

    private fun reconcileGroupInvitationDismissals() {
        if (client.providesAuthoritativeRequestSnapshots) {
            client.authoritativeGroupInvitations.value?.let { snapshot ->
                if (matchesActiveSession(snapshot.account, snapshot.sessionToken)) {
                    dismissedRequestStore.retainActiveGroupInvitations(snapshot.items)
                }
            }
        } else {
            dismissedRequestStore.retainActiveGroupInvitations(client.groupInvitations.value)
        }
    }

    private fun reconcileContactRequestDismissals() {
        if (client.providesAuthoritativeRequestSnapshots) {
            client.authoritativeContactRequests.value?.let { snapshot ->
                if (matchesActiveSession(snapshot.account, snapshot.sessionToken)) {
                    dismissedRequestStore.retainActiveContactRequests(snapshot.items)
                }
            }
        } else {
            dismissedRequestStore.retainActiveContactRequests(client.contactRequests.value)
        }
    }

    suspend fun refreshGroupInvitations(): Result<Unit> {
        val generation = synchronized(sessionLock) { sessionGeneration }
        return signedInOperation { client.refreshGroupInvitations() }.also { result ->
            if (result.isSuccess) {
                synchronized(sessionLock) {
                    if (!retired && generation == sessionGeneration && mutableRequestAccount.value != null) {
                        reconcileGroupInvitationDismissals()
                    }
                }
            }
        }
    }

    suspend fun respondToGroupInvitation(groupId: String, accept: Boolean): Result<Unit> {
        val generation = synchronized(sessionLock) { sessionGeneration }
        return signedInOperation { client.respondToGroupInvitation(groupId, accept) }.also { result ->
            if (result.isSuccess) {
                synchronized(sessionLock) {
                    if (!retired && generation == sessionGeneration && mutableRequestAccount.value != null) {
                        dismissedRequestStore.clearGroupInvitation(groupId)
                    }
                }
            }
        }
    }

    private suspend fun <T> signedInOperation(
        signInMessage: String = "Sign in before updating groups.",
        operation: suspend () -> T,
    ): Result<T> = connectionMutex.withLock {
        clientResult {
            check(lastSignInRequest != null) { signInMessage }
            operation()
        }
    }

    suspend fun deleteContact(contactId: String, block: Boolean = false): Result<Unit> =
        signedInOperation("Sign in before deleting a contact.") {
            client.deleteContact(contactId, block)
            clearPendingNudgeShake(contactId)
            mutablePendingWinks.update { it - contactId }
            mutablePendingEmotionSounds.update { it - contactId }
            queuedEmotionSoundIds.remove(contactId)
            queuedWinkIds.remove(contactId)
            onConversationRead(contactId)
        }

    suspend fun refreshContactRequests(): Result<Unit> {
        val generation = synchronized(sessionLock) { sessionGeneration }
        return signedInOperation("Sign in to load contact requests.") {
            client.refreshContactRequests()
        }.also { result ->
            if (result.isSuccess) {
                synchronized(sessionLock) {
                    if (!retired && generation == sessionGeneration && mutableRequestAccount.value != null) {
                        reconcileContactRequestDismissals()
                    }
                }
            }
        }
    }

    suspend fun refreshBlockedContacts(): Result<Unit> =
        signedInOperation("Sign in to load blocked contacts.") { client.refreshBlockedContacts() }

    suspend fun respondToContactRequest(requestId: String, accept: Boolean, block: Boolean = false): Result<Unit> {
        val generation = synchronized(sessionLock) { sessionGeneration }
        return signedInOperation("Sign in before responding to a contact request.") {
            client.respondToContactRequest(requestId, accept, block)
        }.also { result ->
            if (result.isSuccess) {
                synchronized(sessionLock) {
                    if (!retired && generation == sessionGeneration && mutableRequestAccount.value != null) {
                        if (accept || block) messageRequestStore.remove(requestId)
                        dismissedRequestStore.clearContactRequest(requestId)
                    }
                }
            }
        }
    }

    fun dismissContactRequest(request: ContactRequest): Boolean {
        val dismissed = synchronized(sessionLock) {
            if (retired || mutableRequestAccount.value == null) return false
            dismissedRequestStore.dismissContactRequest(request)
        }
        if (dismissed) onConversationRead(request.id)
        return dismissed
    }

    fun restoreContactRequest(request: ContactRequest): Boolean = synchronized(sessionLock) {
        if (retired || mutableRequestAccount.value == null) return false
        val normalizedId = request.id.trim().lowercase(Locale.ROOT)
        val stillActive = client.contactRequests.value.any {
            it.id.trim().lowercase(Locale.ROOT) == normalizedId && it.membershipId == request.membershipId
        }
        if (!stillActive) return false
        dismissedRequestStore.restoreContactRequest(request)
    }

    fun dismissGroupInvitation(invitation: GroupInvitation): Boolean {
        val dismissed = synchronized(sessionLock) {
            if (retired || mutableRequestAccount.value == null) return false
            dismissedRequestStore.dismissGroupInvitation(invitation)
        }
        if (dismissed) onConversationRead(invitation.id)
        return dismissed
    }

    fun restoreGroupInvitation(invitation: GroupInvitation): Boolean = synchronized(sessionLock) {
        if (retired || mutableRequestAccount.value == null) return false
        val normalizedId = invitation.id.trim().lowercase(Locale.ROOT)
        val fingerprint = groupInvitationFingerprint(invitation)
        val stillActive = client.groupInvitations.value.any {
            it.id.trim().lowercase(Locale.ROOT) == normalizedId && groupInvitationFingerprint(it) == fingerprint
        }
        if (!stillActive) return false
        dismissedRequestStore.restoreGroupInvitation(invitation)
    }

    fun dismissMessageRequest(contactId: String): MessageRequest? {
        val removed = synchronized(sessionLock) {
            if (retired || mutableRequestAccount.value == null) return null
            messageRequestStore.remove(contactId)
        } ?: return null
        onConversationRead(removed.conversationId)
        return removed
    }

    fun restoreMessageRequest(request: MessageRequest): Boolean = synchronized(sessionLock) {
        if (retired || mutableRequestAccount.value == null) return false
        val currentContacts = client.contacts.value
        val existing = currentContacts.firstOrNull { it.id.equals(request.conversationId, ignoreCase = true) }
            ?: currentContacts.firstOrNull { it.id.equals(request.id, ignoreCase = true) }
            ?: currentContacts.firstOrNull { it.email.trim().equals(request.id, ignoreCase = true) }
        if (!isOutsideContactList(request.conversationId, existing) || existing?.isBlocked == true) {
            return false
        }
        messageRequestStore.restore(request)
    }

    fun markRead(contactId: String, dismissNotification: Boolean = true) {
        messageRequestStore.markRead(contactId)
        client.markRead(contactId)
        if (dismissNotification) onConversationRead(contactId)
    }

    fun markUnread(contactId: String) = client.markUnread(contactId)

    suspend fun clearConversationHistory(contactId: String) = withHistory {
        historyStore.clearContact(contactId)
        messageRequestStore.remove(contactId)
        clearPendingNudgeShake(contactId)
        mutablePendingWinks.update { it - contactId }
        mutablePendingEmotionSounds.update { it - contactId }
        queuedEmotionSoundIds.remove(contactId)
        queuedWinkIds.remove(contactId)
        client.clearMessages(contactId)
    }

    suspend fun clearConversationHistory() = withHistory {
        historyStore.clearAll()
        messageRequestStore.clearAll()
        mutablePendingNudgeShakes.value = emptySet()
        mutablePendingWinks.value = emptyMap()
        mutablePendingEmotionSounds.value = emptyMap()
        queuedEmotionSoundIds.clear()
        queuedWinkIds.clear()
        client.clearMessages()
    }

    fun setAppInForeground(isForeground: Boolean) {
        appInForeground = isForeground
        client.setAppInForeground(isForeground)
        if (isForeground && mutableConnectionIssue.value != null) {
            startAutomaticReconnect()
        } else if (!isForeground && !persistentBackgroundConnection) {
            automaticReconnectJob?.cancel()
            automaticReconnectJob = null
        }
    }

    fun setPersistentBackgroundConnection(enabled: Boolean) {
        persistentBackgroundConnection = enabled
        if (enabled && mutableConnectionIssue.value != null) {
            startAutomaticReconnect()
        } else if (!enabled && !appInForeground) {
            automaticReconnectJob?.cancel()
            automaticReconnectJob = null
        }
    }

    fun contactSnapshot(contactId: String): Contact? =
        resolveContactOrMessageRequest(contacts.value, profile.value, messageRequests.value, contactId)

    private fun resolveContactOrMessageRequest(
        list: List<Contact>,
        currentProfile: UserProfileSnapshot,
        pendingMessages: List<MessageRequest>,
        contactId: String,
    ): Contact? {
        list.resolveContact(contactId, currentProfile)?.let { return it }
        val request = pendingMessages.firstOrNull {
            it.conversationId.equals(contactId, ignoreCase = true) || it.id.equals(contactId, ignoreCase = true)
        } ?: return null
        return Contact(
            id = request.conversationId,
            nickname = null,
            email = request.email,
            presence = Presence.Offline,
            isForwardListContact = false,
            unreadCount = request.unreadCount,
        )
    }

    suspend fun refreshPortal(includeAds: Boolean = true) = client.refreshPortal(includeAds)

    suspend fun refreshWhatsNew() = client.refreshWhatsNew()

    suspend fun refreshAds() = client.refreshAds()

    fun messageSnapshot(contactId: String, messageId: Long): ChatMessage? = synchronized(sessionLock) {
        if (retired) return null
        client.messages.value[contactId]?.firstOrNull { it.id == messageId }
            ?: historyStore.messages.value[contactId]?.firstOrNull { it.id == messageId }
    }

    private fun deselectStores() {
        historyStore.deselectAccount()
        draftStore.deselectAccount()
        styleStore.deselectAccount()
        messageRequestStore.deselectAccount()
        dismissedRequestStore.deselectAccount()
    }

    internal fun retireIfIdle(): Boolean {
        if (!connectionMutex.tryLock()) return false
        try {
            if (hasSignedInSession) return false
            retire()
            return true
        } finally {
            connectionMutex.unlock()
        }
    }

    internal fun retire(): Unit = synchronized(sessionLock) {
        if (retired) return
        retired = true
        logout()
        repositoryScope.cancel()
    }

    fun logout(): Unit = synchronized(sessionLock) {
        sessionGeneration++
        pendingSignInGeneration = null
        pendingSignInAccount = null
        pendingSignInPreviousToken = null
        pendingSignInConnectionLost = null
        activeReconnectRestoreJob?.cancel()
        activeReconnectRestoreJob = null
        pendingMessageRequestEvents.clear()
        if (mutableRequestAccount.value != null) deselectStores()
        mutablePendingWinks.value = emptyMap()
        mutablePendingEmotionSounds.value = emptyMap()
        queuedEmotionSoundIds.clear()
        queuedWinkIds.clear()
        mutableRequestAccount.value = null
        mutablePendingNudgeShakes.value = emptySet()
        automaticReconnectJob?.cancel()
        automaticReconnectJob = null
        persistentBackgroundConnection = false
        nicknameJob?.cancel()
        nicknameJob = null
        personalMessageJob?.cancel()
        personalMessageJob = null
        displayPictureJob?.cancel()
        displayPictureJob = null
        lastSignInRequest = null
        mutableConnectionIssue.value = null
        client.close()
        mutableObservedAccountMedia.value = null
        mutableProfile.value = UserProfileSnapshot("You", "", Presence.Online)
    }

    suspend fun logOutSessions(sessionIds: Set<String>): Result<Unit> =
        signedInOperation("This session has already ended.") {
            val selected = sessions.value.filter { it.id in sessionIds }
            for (session in selected.filterNot(AccountSession::isCurrent)) {
                if (sessions.value.any { it.id == session.id }) client.logOutSession(session.id)
            }
            if (selected.any(AccountSession::isCurrent)) logout()
        }

    private fun startAutomaticReconnect() {
        if (
            automaticReconnectJob?.isActive == true ||
            lastSignInRequest == null ||
            !appInForeground && !persistentBackgroundConnection
        ) {
            return
        }
        automaticReconnectJob = repositoryScope.launch {
            var attempt = 0
            while (isActive && mutableConnectionIssue.value != null && lastSignInRequest != null) {
                delay(reconnectDelayMillis(attempt++))
                awaitNetworkAccess()
                if (mutableConnectionIssue.value == null) break
                reconnect(onlyIfDisconnected = true)
            }
        }
    }

    private inline fun <T> clientResult(operation: () -> T): Result<T> = try {
        Result.success(operation())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    private companion object {
        const val PERSONAL_MESSAGE_DEBOUNCE_MILLIS = 500L

        fun reconnectDelayMillis(attempt: Int): Long = when (attempt) {
            0 -> 1_000L
            1 -> 2_000L
            2 -> 5_000L
            3 -> 10_000L
            4 -> 30_000L
            else -> 60_000L
        }
    }
}

package org.aralozkaya.msngr.data

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.aralozkaya.msngr.AccountIdentity
import org.aralozkaya.msngr.BuildConfig
import org.aralozkaya.msngr.MessengerPlusTextCodec
import org.aralozkaya.msngr.MsnEmoticonRange
import org.aralozkaya.msngr.NativeTextStyle
import org.aralozkaya.msngr.ServerConfig
import org.aralozkaya.msngr.UserProfileSnapshot
import org.aralozkaya.msngr.deviceEndpointName
import org.aralozkaya.msngr.enums.Presence
import org.aralozkaya.msngr.protocol.escapeXml
import org.aralozkaya.msngr.protocol.CurrentMedia
import org.aralozkaya.msngr.protocol.DisplayPictureFormat
import org.aralozkaya.msngr.protocol.InkDrawing
import org.aralozkaya.msngr.protocol.MsnBase64
import org.aralozkaya.msngr.protocol.MsnDisplayPicture
import org.aralozkaya.msngr.protocol.MsnInkCodec
import org.aralozkaya.msngr.protocol.MsnVoiceClip
import org.aralozkaya.msngr.protocol.MessageNotSubmittedException
import org.aralozkaya.msngr.protocol.Msnp18Protocol
import org.aralozkaya.msngr.protocol.Msnp18SocketTransport
import org.aralozkaya.msngr.protocol.MsnpCommand
import org.aralozkaya.msngr.protocol.MsnpTransport
import org.aralozkaya.msngr.protocol.VoiceClip
import org.aralozkaya.msngr.protocol.parseProtocolXml
import org.aralozkaya.msngr.sha256Hex
import org.aralozkaya.msngr.trimMessengerPlusWhitespace
import org.aralozkaya.msngr.withoutUnicodeEmoji
import org.w3c.dom.Element
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Network-backed MSNP18 client. This implementation never substitutes sample contacts, messages,
 * or login results: connection, protocol negotiation, redirects, and SSO all use the selected
 * community service's endpoints.
 */
internal class LiveMsnp18Client(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val transport: MsnpTransport = Msnp18SocketTransport(),
    private val switchboardTransportFactory: () -> MsnpTransport = { Msnp18SocketTransport() },
    private val authenticateSso: suspend (
        host: String,
        email: String,
        password: String,
        policy: String,
        nonce: String,
    ) -> SsoToken = { host, email, password, policy, nonce ->
        MsnpSsoAuthenticator.authenticate(host, email, password, policy, nonce)
    },
    private val fetchAddressBook: suspend (
        host: String,
        ticket: String,
        signedInEmail: String,
    ) -> AddressBookSnapshot = { host, ticket, signedInEmail ->
        MsnpAddressBookService.fetchContacts(host, ticket, signedInEmail)
    },
    private val fetchDisplayPicture: suspend (url: String, maxBytes: Int) -> ByteArray? =
        ::fetchRemoteDisplayPicture,
    private val fetchStorageProfile: (suspend (
        host: String,
        ticket: String,
    ) -> StorageProfile)? = null,
    private val updateStorageDisplayPicture: suspend (
        host: String,
        ticket: String,
        photoResourceId: String,
        image: ByteArray,
    ) -> Unit = MsnpStorageService::updateDisplayPicture,
    private val createStorageDisplayPicture: suspend (
        host: String,
        ticket: String,
        profileResourceId: String,
        image: ByteArray,
    ) -> String = MsnpStorageService::createDisplayPicture,
    private val removeStorageDisplayPicture: suspend (
        host: String,
        ticket: String,
        expressionProfileResourceId: String,
        photoResourceId: String,
    ) -> Unit = MsnpStorageService::removeDisplayPicture,
    private val updateStoragePersonalStatus: suspend (
        host: String,
        ticket: String,
        profileResourceId: String,
        personalStatus: String,
    ) -> Unit = MsnpStorageService::updatePersonalStatus,
    private val winkStore: WinkStore? = null,
    private val fileTransferDirectory: java.io.File? = null,
    private val contactDisplayPictureCache: ContactDisplayPictureCache =
        EmptyContactDisplayPictureCache,
    private val contactTilePollIntervalMillis: Long = CONTACT_TILE_POLL_INTERVAL_MILLIS,
    private val initialContactPictureRefreshDelayMillis: Long =
        INITIAL_CONTACT_PICTURE_REFRESH_DELAY_MILLIS,
    private val offlineMessageService: OfflineMessageService = MsnpOfflineMessages,
    private val offlineRetryDelayMillis: Long = 30_000L,
    private val endpointName: () -> String = { deviceEndpointName() },
    private val endpointId: () -> String = { UUID.randomUUID().toString() },
    private val localEndpointStore: LocalEndpointStore = InMemoryLocalEndpointStore(),
    private val matchesUploadedDisplayPicture: (uploaded: ByteArray, stored: ByteArray) -> Boolean =
        { uploaded, stored -> org.aralozkaya.msngr.matchesUploadedDisplayPicture(uploaded, stored) },
    private val encodeDisplayPictureAsPng: (ByteArray) -> ByteArray? =
        { bytes -> org.aralozkaya.msngr.encodeRoamingDisplayPicturePng(bytes) },
    private val addAddressBookContact: suspend (String, String, String, String, String) -> String =
        MsnpAddressBookService::addContact,
    private val removeAddressBookContact: suspend (String, String, String) -> Unit =
        MsnpAddressBookService::removeContact,
    private val restoreAddressBookContact: suspend (String, String, String) -> Unit =
        MsnpAddressBookService::restoreContact,
    private val fetchMessengerMemberships: suspend (String, String, String) -> MessengerMemberships =
        MsnpAddressBookService::fetchMemberships,
    private val changeMembership: suspend (String, String, String, String, Boolean, String?) -> Unit =
        MsnpAddressBookService::changeMembership,
    private val acceptAddressBookContact: suspend (String, String, String, String) -> String =
        MsnpAddressBookService::acceptContact,
    private val createAddressBookGroup: suspend (String, String, String, String) -> String = MsnpAddressBookService::createGroup,
    private val inviteAddressBookGroupMember: suspend (String, String, String, String, String) -> Unit = MsnpAddressBookService::inviteGroupMember,
    private val respondAddressBookGroupInvitation: suspend (String, String, String, Boolean) -> Unit = MsnpAddressBookService::respondToGroupInvitation,
    private val leaveAddressBookGroup: suspend (String, String, String, String) -> Unit = MsnpAddressBookService::leaveGroup,
    private val fetchAddressBookGroupMembers: suspend (String, String, String) -> List<GroupMember> = MsnpAddressBookService::fetchGroupMembers,
    private val createAddressBookCategory: suspend (String, String, String, Boolean) -> String = MsnpAddressBookService::createCategory,
    private val renameAddressBookCategory: suspend (String, String, String, String) -> Unit = MsnpAddressBookService::renameCategory,
    private val deleteAddressBookCategory: suspend (String, String, String) -> Unit = MsnpAddressBookService::deleteCategory,
    private val addContactToAddressBookCategory: suspend (String, String, String, String) -> Unit = MsnpAddressBookService::addContactToCategory,
    private val removeContactFromAddressBookCategory: suspend (String, String, String, String) -> Unit = MsnpAddressBookService::removeContactFromCategory,
    private val setAddressBookContactFavorite: suspend (String, String, String, Boolean) -> Unit = MsnpAddressBookService::setContactFavoriteFlag,
    private val categoryMembershipOverlayStore: CategoryMembershipOverlayStore = InMemoryCategoryMembershipOverlayStore,
    private val nudgeLimiter: NudgeRateLimiter = NudgeRateLimiter(),
    private val useRoamingProfile: (AccountIdentity) -> Boolean = { true },
    private val fetchClientConfig: suspend (ServerConfig) -> MsgrClientConfig =
        MsnpClientConfigService::fetchConfig,
    private val fetchBannerAd: suspend (String) -> MessengerBannerAd? =
        MsnpClientConfigService::fetchBannerAd,
    private val fetchTextAd: suspend (String) -> MessengerTextAd? =
        MsnpClientConfigService::fetchTextAd,
    private val fetchWhatsNew: suspend (String, String, Int, String) -> List<WhatsNewActivity> =
        MsnpWhatsNewService::fetchContactsRecentActivity,
    private val savedLocalDisplayPicture: (AccountIdentity) -> org.aralozkaya.msngr.SavedDisplayPicture? = { null },
    private val signInSiblingPresenceWaitMillis: Long = 0L,
    private val staleEndpointRetirementTimeoutMillis: Long = STALE_ENDPOINT_RETIREMENT_TIMEOUT_MILLIS,
    private val staleEndpointRetirementDisappearanceTimeoutMillis: Long = staleEndpointRetirementTimeoutMillis,
) : MsnpClient {
    private val mutableContacts = MutableStateFlow<List<Contact>>(emptyList())
    private val mutableCategories = MutableStateFlow<List<ContactCategory>>(emptyList())
    private val mutableContactRequests = MutableStateFlow<List<ContactRequest>>(emptyList())
    private val mutableGroupInvitations = MutableStateFlow<List<GroupInvitation>>(emptyList())
    private val authoritativeSnapshotSequence = AtomicLong(0L)
    private val mutableAuthoritativeContactRequests = MutableStateFlow<AuthoritativeRequestSnapshot<ContactRequest>?>(null)
    private val mutableAuthoritativeGroupInvitations = MutableStateFlow<AuthoritativeRequestSnapshot<GroupInvitation>?>(null)
    private var favoriteCategoryGuid: String? = null
    private var localCategoryOverlay: Map<String, Set<String>> = emptyMap()
    // Escargot's personal roster may lag behind successful create/join responses until reconnect.
    private val pendingRosterGroups = ConcurrentHashMap<String, Contact>()
    private val leftGroupIds = ConcurrentHashMap.newKeySet<String>()
    private val handledGroupInvitations = ConcurrentHashMap.newKeySet<String>()
    private var requestsAccountId = ""
    private val mutableMessages = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    private val mutableTyping = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    private val mutableSessions = MutableStateFlow<List<AccountSession>>(emptyList())
    private var accountSessionsReceived: CompletableDeferred<Unit>? = null
    private val localEndpointLock = Any()
    private val supersededLocalEndpoints = ConcurrentHashMap.newKeySet<String>()
    private val retirementAttemptedEndpoints = ConcurrentHashMap.newKeySet<String>()
    private val mutableEvents = MutableSharedFlow<MessengerEvent>(extraBufferCapacity = 16)
    override val nudgeCooldowns = nudgeLimiter.cooldowns
    private val transactionIds = AtomicInteger(0)
    private val messageIds = AtomicLong(System.currentTimeMillis() shl 16)
    // A late reader or writer must only fail work owned by its notification connection.
    private class NotificationConnection {
        val sessionToken: Any = Any()
        val lossReported = AtomicBoolean(false)
        val pendingSwitchboards = ConcurrentHashMap.newKeySet<MsnpSwitchboardSession>()
        val transactions = ConcurrentHashMap<Int, CompletableDeferred<MsnpCommand>>()
        val sessionLogoutMutexes = ConcurrentHashMap<String, Mutex>()
        val confirmedRetiredEndpoints = ConcurrentHashMap.newKeySet<String>()
        val nonEmptyReportedRemoteIds = MutableStateFlow<Set<String>?>(null)
        val backgroundRetirementAcked = MutableStateFlow<Set<String>>(emptySet())
        val retirementJobs = ConcurrentHashMap.newKeySet<Job>()
    }
    @Volatile private var notificationConnection = NotificationConnection()
    private val knownContactPresences = ConcurrentHashMap<String, Presence>()
    private var presenceAccountId = ""
    private var restoringContactPresence = false
    private var initialPresenceSync = false
    private val sendMutex = Mutex()
    private val rosterMutationMutex = Mutex()
    private var subscribedContacts = emptyMap<String, Contact>()
    private val deletedContactIds = ConcurrentHashMap.newKeySet<String>()
    private val switchboardMutexes = ConcurrentHashMap<String, Mutex>()
    private val displayPictureRequestSemaphore = Semaphore(MAX_CONCURRENT_DISPLAY_PICTURE_REQUESTS)
    private val switchboards = ConcurrentHashMap<String, MsnpSwitchboardSession>()
    private val activeSwitchboards = ConcurrentHashMap.newKeySet<MsnpSwitchboardSession>()
    private val pictureSessions = ConcurrentHashMap<String, MsnpP2pSession>()
    private val applicationP2pPeers = ConcurrentHashMap<String, MsnpP2pSession>()
    private data class SharedPhotoObject(val recipients: Set<String>, val data: LocalDisplayPicture, val created: Long = System.nanoTime())
    private val sharedPhotoObjects = ConcurrentHashMap<String, SharedPhotoObject>()
    private fun localPhotoObject(peer: String, hash: String): LocalDisplayPicture? = sharedPhotoObjects[hash]?.takeIf {
        (peer.lowercase() in it.recipients || peer.equals(signedInEmail, true)) && System.nanoTime() - it.created < 600_000_000_000L
    }?.data
    private data class SharedOriginal(val recipients: Set<String>, val original: OriginalPhoto)
    private val sharedOriginals = ConcurrentHashMap<String, SharedOriginal>()
    private val photoProgressTimestamps = ConcurrentHashMap<String, Long>()
    private fun localOriginalPhoto(peer: String, id: String): OriginalPhoto? = sharedOriginals[id.uppercase()]?.takeIf {
        peer.lowercase() in it.recipients || peer.equals(signedInEmail, true)
    }?.original
    private fun publishOriginalPhoto(peer: String, id: String, original: OriginalPhoto) {
        sharedOriginals[id.uppercase()] = SharedOriginal(setOf(peer.lowercase()), original)
    }
    private fun recordOutgoingPhotoProgress(contactEmail: String, sha1d: String, sent: Long, total: Long) {
        val contactId = contactEmail.lowercase()
        if (contactId.isBlank()) return
        val now = System.nanoTime()
        val key = "$contactId\n$sha1d"
        val previous = photoProgressTimestamps[key] ?: 0L
        if (sent < total && now - previous < 200_000_000L) return
        photoProgressTimestamps[key] = now
        mutablePhotoShares.update { all ->
            val share = all[contactId] ?: return@update all
            if (share.photos.none { it.outgoing && it.preview.sha1d == sha1d }) return@update all
            all + (contactId to share.copy(photos = share.photos.map { photo ->
                if (photo.outgoing && photo.preview.sha1d == sha1d) {
                    photo.copy(
                        previewSentBytes = maxOf(
                            photo.previewSentBytes,
                            sent.coerceIn(0L, photo.preview.size.toLong()),
                        ),
                    )
                } else {
                    photo
                }
            }))
        }
    }
    private fun publishPhotoObject(peer: String, data: LocalDisplayPicture) {
        sharedPhotoObjects.entries.removeIf { System.nanoTime() - it.value.created > 600_000_000_000L }
        sharedPhotoObjects.compute(data.metadata.sha1d) { _, previous ->
            SharedPhotoObject(previous?.recipients.orEmpty() + peer.lowercase(), data)
        }
    }
    private data class SharedVoice(val data: LocalDisplayPicture, val createdAt: Long)
    private val sharedVoiceClips = ConcurrentHashMap<String, SharedVoice>()
    private data class SharedWink(val data: LocalDisplayPicture, val createdAt: Long, val recipients: Set<String>)
    private val sharedWinks = ConcurrentHashMap<String, SharedWink>()
    private class PendingWink(val messageId: Long)
    private val pendingWinks = ConcurrentHashMap<String, PendingWink>()
    private val winkLimiter = NudgeRateLimiter()
    private val pendingVoiceClips = ConcurrentHashMap<String, Long>()
    private val circleDeliveries = ConcurrentHashMap<Int, Pair<String, Long>>()
    private val circleSegments = CircleSegmentAssembler()
    private val typingJobs = ConcurrentHashMap<String, Job>()
    private val lastTypingSentAt = ConcurrentHashMap<String, Long>()
    private val contactDisplayPictures = ConcurrentHashMap<String, MsnDisplayPicture>()
    private val displayedContactDisplayPictureHashes = ConcurrentHashMap<String, String>()
    private val removedContactTileHashes = ConcurrentHashMap<String, String>()
    private val contactTileClearTokens = ConcurrentHashMap<String, Any>()
    private val contactEndpointIds = ConcurrentHashMap<String, String>()
    private val contactEndpointWaiters =
        ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val contactDisplayPictureJobs = ConcurrentHashMap<String, Job>()
    private val contactDisplayPictureStateLock = Any()
    private val contactDisplayPictureCacheMutex = Mutex()
    private val ownDisplayPictureMutex = Mutex()
    private val personalMessageMutex = Mutex()
    private val mediaStateLock = Any()
    private val personalMessageVersion = AtomicLong(0L)
    private val mutablePictureStorageIssue = MutableStateFlow<String?>(null)
    private val mutablePortalState = MutableStateFlow(PortalState())
    private val contactStorageIds = ConcurrentHashMap<String, String>()
    private val inFlightContactAdds = ConcurrentHashMap.newKeySet<String>()
    private val contactTileThumbnailHashes = ConcurrentHashMap<String, String>()
    private val contactTileHashes = ConcurrentHashMap<String, String>()
    private var receiverJob: Job? = null
    private var offlineReceiverJob: Job? = null
    private var offlineRefreshRequests: Channel<Unit>? = null
    private var offlineServer = ""
    private var offlineTicket = ""
    private var addressBookRefreshJob: Job? = null
    private var addressBookFollowupJob: Job? = null
    private var addressBookRefreshRequests: Channel<Unit>? = null
    private var addressBookServer = ""
    private var addressBookTicket = ""
    private var currentDisplayName = ""
    private var circleAuthenticated = false
    private var heartbeatJob: Job? = null
    private var contactTilePollJob: Job? = null
    private var initialContactPictureRefreshJob: Job? = null
    private var initialContactPictureRefreshSignal: CompletableDeferred<Unit>? = null
    private var signedInEmail = ""
    private var signedInAtMillis = 0L
    private var signedInStorageAccount = ""
    private var signedInIdentity: AccountIdentity? = null
    @Volatile private var currentSessionToken: Any? = null
    private var machineGuid = ""
    private var switchboardFallbackPort = DEFAULT_SWITCHBOARD_PORT
    @Volatile private var currentPresence = Presence.Online
    private var currentPersonalMessage = ""
    @Volatile private var currentMedia: CurrentMedia? = null
    private var mediaStateVersion: Long = 0L
    private var storagePersonalStatus: String? = null
    private var storagePersonalStatusConfirmed = false
    private var receivedLivePersonalMessage = false
    private var storageServer = ""
    private var storageOwnerCid = "0"
    private var activeServerConfig: ServerConfig? = null
    private var socialServer = ""
    private var socialTicket = ""
    private var portalRefreshJob: Job? = null
    private var contactTileHosts = emptyList<String>()
    private var notificationServerHost = ""
    private var storageTicket = ""
    private var storageProfileResourceId: String? = null
    @Volatile private var lastUploadedPictureMapping: Pair<String, String>? = null
    @Volatile
    private var localDisplayPicture: LocalDisplayPicture? = null
    @Volatile
    private var appInForeground = true
    private var lastAdvertisedDisplayPictureHash: String? = null
    @Volatile private var ownPresencePicture: String? = null
    private var ownPresencePicturePending = false
    @Volatile private var ownPictureSourceEndpoint: String? = null
    @Volatile private var ownPresenceSourceHint: String? = null
    @Volatile private var ownAnnouncedEndpoints: List<String> = emptyList()
    private var ownPresencePictureReceived: CompletableDeferred<Unit>? = null
    @Volatile private var ignoredOwnPresencePicture: String? = null
    @Volatile private var downloadedOwnPicture: ByteArray? = null
    private var ownPictureDownload: CompletableDeferred<ByteArray>? = null

    override val contacts = mutableContacts.asStateFlow()
    override val categories = mutableCategories.asStateFlow()
    override val contactRequests = mutableContactRequests.asStateFlow()
    override val groupInvitations = mutableGroupInvitations.asStateFlow()
    override val providesAuthoritativeRequestSnapshots: Boolean get() = true
    override val authoritativeContactRequests = mutableAuthoritativeContactRequests.asStateFlow()
    override val authoritativeGroupInvitations = mutableAuthoritativeGroupInvitations.asStateFlow()
    override val messages = mutableMessages.asStateFlow()
    override val typing = mutableTyping.asStateFlow()
    override val events = mutableEvents.asSharedFlow()
    override val activeSessionToken: Any? get() = currentSessionToken
    override val sessions = mutableSessions.asStateFlow()
    override val displayPictureStorageIssue = mutablePictureStorageIssue.asStateFlow()
    override val portalState = mutablePortalState.asStateFlow()

    internal suspend fun awaitBackgroundEndpointRetirements() {
        notificationConnection.retirementJobs.toList().forEach { it.join() }
    }

    internal suspend fun awaitBackgroundRetirementAcknowledged(endpointId: String) {
        val normalized = endpointId.lowercase()
        notificationConnection.backgroundRetirementAcked.first { normalized in it }
    }

    override suspend fun signIn(request: SignInRequest): Result<UserProfileSnapshot> = runCatching {
        val email = request.email.trim()
        require(email.isNotEmpty() && request.password.isNotEmpty()) {
            "Email and password are required."
        }

        val accountId = AccountIdentity.forServer(email, request.serverConfig, false).storageId
        nudgeLimiter.selectAccount(accountId)
        val sameAccount = requestsAccountId == accountId
        val restoreContactPresence = presenceAccountId == accountId
        val hadHealthySession = signedInEmail.isNotEmpty() && !notificationConnection.lossReported.get()
        val priorLocalEndpoints = buildSet {
            addAll(localEndpointStore.load(accountId))
            if (signedInStorageAccount == accountId && machineGuid.isNotBlank()) {
                normalizeEndpointId(machineGuid)?.lowercase()?.let(::add)
            }
        }
        resetConnection(
            preserveRequests = sameAccount,
            preserveContactPresence = restoreContactPresence,
            sendLogout = hadHealthySession,
        )
        val connection = notificationConnection
        restoringContactPresence = restoreContactPresence
        initialPresenceSync = true
        switchboardFallbackPort = request.serverConfig.switchboardPort
        val challenge = negotiate(request.serverConfig, email, connection)
        val token = authenticateSso(
            request.serverConfig.authServer,
            email,
            request.password,
            challenge.policy,
            challenge.nonce,
        )
        val endpointGuid = requireNotNull(normalizeEndpointId(endpointId())) {
            "Invalid MSNP endpoint identifier."
        }
        val transactionId = nextTransactionId()
        send(
            MsnpCommand(
                verb = "USR",
                transactionId = transactionId,
                parameters = listOf(
                    "SSO",
                    "S",
                    token.ticket,
                    token.response,
                    endpointGuid,
                ),
            ),
            connection,
        )
        val authenticated = awaitTransaction(transactionId, setOf("USR"))
        if (authenticated.parameters.firstOrNull()?.equals("OK", ignoreCase = true) != true) {
            throw LiveMsnpException("The community server did not accept this sign-in.")
        }

        signedInEmail = email
        signedInAtMillis = System.currentTimeMillis()
        signedInStorageAccount = AccountIdentity.forServer(email, request.serverConfig, false).storageId
        winkLimiter.selectAccount(signedInStorageAccount)
        signedInIdentity = AccountIdentity.forServer(email, request.serverConfig, false)
        currentSessionToken = connection.sessionToken
        machineGuid = endpointGuid
        val initialSession = AccountSession(
            endpointGuid,
            endpointName(),
            isCurrent = true,
            presence = request.initialPresence,
        )
        synchronized(localEndpointLock) {
            check(connection === notificationConnection && machineGuid == endpointGuid) {
                "This session was signed out during sign-in."
            }
            supersededLocalEndpoints.clear()
            retirementAttemptedEndpoints.clear()
            val currentEndpointLower = endpointGuid.lowercase()
            supersededLocalEndpoints.addAll(priorLocalEndpoints.filterNot { it == currentEndpointLower })
            localEndpointStore.record(accountId, endpointGuid)
            mutableSessions.value = listOf(initialSession)
        }
        accountSessionsReceived = CompletableDeferred()
        ownPresencePictureReceived = CompletableDeferred()
        currentPresence = request.initialPresence
        storageServer = request.serverConfig.storageServer
        MsnpGameCatalogService.currentActivitiesServer = request.serverConfig.activitiesServer
        storageTicket = token.storageTicket
        offlineServer = request.serverConfig.mainServer
        offlineTicket = token.offlineTicket
        offlineRefreshRequests = Channel(Channel.CONFLATED)
        val accountIdentity = AccountIdentity.forServer(email, request.serverConfig, false)
        val roamingProfile = useRoamingProfile(accountIdentity)
        val signInData = coroutineScope {
            val addressBook = async {
                fetchAddressBook(
                    request.serverConfig.addressBookServer,
                    token.contactsTicket,
                    email,
                )
            }
            val storage = async {
                storageOwnerCid = addressBook.await().ownerCid ?: "0"
                if (!roamingProfile) {
                    return@async StorageSignInData(profile = null, picture = null, available = false)
                }
                val profileResult = runCatching {
                    fetchCurrentStorageProfile()
                }
                val profile = profileResult.getOrNull()
                val picture = profile?.displayPictureUrl?.let { url ->
                    runCatching {
                        fetchDisplayPicture(url, MAX_DISPLAY_PICTURE_BYTES)
                    }.getOrNull()
                }
                StorageSignInData(
                    profile = profile,
                    picture = picture,
                    available = profileResult.isSuccess,
                )
            }
            SignInData(addressBook.await(), storage.await())
        }
        val addressBook = signInData.addressBook
        val storageProfile = signInData.storage.profile
        val storedDisplayPicture = signInData.storage.picture?.takeUnless(ClearedUserTile::matches)
        val savedLocal = if (roamingProfile) {
            runCatching { savedLocalDisplayPicture(accountIdentity) }.getOrNull()
        } else {
            null
        }
        val storedHash = storedDisplayPicture?.takeIf(ByteArray::isNotEmpty)?.sha256Hex()
        val localMatchesStorage = savedLocal != null &&
            savedLocal.initialized &&
            savedLocal.bytes != null &&
            savedLocal.bytes.isNotEmpty() &&
            storedDisplayPicture != null &&
            storedHash != null &&
            (
                savedLocal.bytes.contentEquals(storedDisplayPicture) ||
                    savedLocal.syncedServerHash == storedHash ||
                    (
                        savedLocal.syncedServerHash == null &&
                            DisplayPictureFormat.detect(savedLocal.bytes) == DisplayPictureFormat.GIF &&
                            DisplayPictureFormat.detect(storedDisplayPicture) != DisplayPictureFormat.GIF &&
                            matchesUploadedDisplayPicture(savedLocal.bytes, storedDisplayPicture)
                        )
                )
        val deferInitialStoragePicture = roamingProfile &&
            storedDisplayPicture != null &&
            !localMatchesStorage &&
            signInSiblingPresenceWaitMillis > 0L
        storageProfileResourceId = storageProfile?.profileResourceId
        val initialServerStatus = normalizePersonalStatus(storageProfile?.personalStatus)
        storagePersonalStatus = initialServerStatus
        storagePersonalStatusConfirmed = signInData.storage.available && storageProfile != null
        receivedLivePersonalMessage = false
        currentPersonalMessage = initialServerStatus.orEmpty()
        if (localMatchesStorage) {
            val localBytes = requireNotNull(savedLocal.bytes)
            localDisplayPicture = LocalDisplayPicture(MsnDisplayPicture.create(email, localBytes), localBytes)
            lastUploadedPictureMapping = localBytes.sha256Hex() to requireNotNull(storedHash)
        } else if (deferInitialStoragePicture) {
            localDisplayPicture = null
        } else {
            localDisplayPicture = storedDisplayPicture
                ?.takeIf(ByteArray::isNotEmpty)
                ?.let { bytes ->
                    LocalDisplayPicture(MsnDisplayPicture.create(email, bytes), bytes)
                }
        }
        val groupMembers = addressBook.contacts.flatMap(Contact::members)
        val cachedPictures = runCatching {
            contactDisplayPictureCache.load(signedInStorageAccount,
                (addressBook.contacts.map(Contact::email) + groupMembers.map(GroupMember::email)).distinct())
        }.getOrDefault(emptyMap())
        groupMembers.forEach { member -> member.storageId?.let { contactStorageIds[member.email.lowercase()] = it } }
        contactStorageIds.putAll(addressBook.contactStorageIds)
        contactTileHosts = listOfNotNull(
            request.serverConfig.storageServer.serviceOriginOrNull(),
            request.serverConfig.addressBookServer.serviceOriginOrNull(),
            request.serverConfig.mainServer.httpHostOrNull(),
            notificationServerHost.httpHostOrNull(),
        ).distinct()
        contactTileHashes.putAll(
            cachedPictures.mapValues { (_, cached) -> cached.bytes.sha256Hex() },
        )
        displayedContactDisplayPictureHashes.putAll(
            cachedPictures.mapValues { (_, cached) -> cached.picture.sha1d },
        )
        favoriteCategoryGuid = addressBook.favoriteCategoryGuid
        mutableCategories.value = addressBook.categories
        localCategoryOverlay = categoryMembershipOverlayStore.load(signedInStorageAccount)
        val validCategoryIds = addressBook.categories.map(ContactCategory::id).toSet()
        mutableContacts.value = addressBook.contacts.map { contact ->
            val overlay = localCategoryOverlay[contact.id].orEmpty().filter {
                it == FAVORITES_CATEGORY_ID || it in validCategoryIds
            }.toSet()
            contact.copy(
                avatarUri = cachedPictures[contact.email.lowercase()]?.bytes?.toImageDataUri() ?: contact.avatarUri,
                members = contact.members.map { member ->
                    member.copy(avatarUri = cachedPictures[member.email.lowercase()]?.bytes?.toImageDataUri() ?: member.avatarUri)
                },
                categoryIds = contact.categoryIds + overlay,
            ).withGroupPresence(email)
        }
        mutableMessages.value = emptyMap()
        mutableTyping.value = emptyMap()
        val pendingIds = addressBook.contactRequests.map(ContactRequest::id).toSet()
        publishInitialContactList(addressBook.contacts.filterNot { it.isGroup || it.id in pendingIds })
        send(Msnp18Protocol.endpointCapabilities(nextTransactionId()))
        send(Msnp18Protocol.endpointMachineGuid(nextTransactionId(), machineGuid))
        send(
            Msnp18Protocol.privateEndpointData(
                nextTransactionId(),
                request.initialPresence,
                endpointName = endpointName(),
            ),
        )
        send(
            Msnp18Protocol.changePresence(
                nextTransactionId(),
                request.initialPresence,
                localDisplayPicture?.metadata,
                omitDisplayPicture = deferInitialStoragePicture,
            ),
        )
        lastAdvertisedDisplayPictureHash = localDisplayPicture?.metadata?.sha1d
        transport.setReadTimeout(0)
        scheduleInitialContactPictureRefresh()
        // Queue events received during circle authentication until sign-in has completed.
        val refreshRequests = Channel<Unit>(Channel.CONFLATED)
        addressBookRefreshRequests = refreshRequests
        startReceiver()
        val circles = addressBook.contacts.filter(Contact::isGroup)
        if (circles.isNotEmpty() || addressBook.circleTicket != null) {
            val ticket = checkNotNull(addressBook.circleTicket) { "The group authentication ticket is missing." }
            val authenticatedCircles = requestNotification(MsnpCircles.authenticate(nextTransactionId(), ticket))
            if (authenticatedCircles.verb != "USR" || authenticatedCircles.parameters.firstOrNull() != "OK") {
                throw authenticatedCircles.toProtocolError()
            }
            circleAuthenticated = true
            circles.chunked(MAX_CONTACTS_PER_ADL).forEach { batch ->
                val response = requestNotification(MsnpCircles.subscribe(nextTransactionId(), batch))
                if (response.verb != "ADL" || response.parameters.firstOrNull() != "OK") {
                    throw response.toProtocolError()
                }
            }
        }
        addressBookServer = request.serverConfig.addressBookServer
        addressBookTicket = token.contactsTicket
        activeServerConfig = request.serverConfig
        socialServer = request.serverConfig.socialServer
        socialTicket = token.socialTicket
        currentDisplayName = addressBook.ownerDisplayName?.takeIf(String::isNotBlank)
            ?: storageProfile?.displayName?.takeIf(String::isNotBlank) ?: email.substringBefore('@')
        val signInAccount = AccountIdentity.forServer(email, request.serverConfig, false)
        val sessionToken = connection.sessionToken
        if (!addressBook.failedBlockedLookup) updateContactRequests(addressBook.contactRequests, signInAccount, sessionToken)
        updateGroupInvitations(addressBook.groupInvitations, signInAccount, sessionToken)
        requestsAccountId = signedInStorageAccount
        presenceAccountId = signedInStorageAccount
        startAddressBookRefresh(
            refreshRequests,
            request.serverConfig.addressBookServer,
            token.contactsTicket,
            email,
            endpointGuid,
            signInAccount,
            sessionToken,
        )
        if (addressBook.failedBlockedLookup) refreshRequests.trySend(Unit)
        startHeartbeat()
        startContactTilePolling()

        check(machineGuid == endpointGuid) { "This session was signed out during sign-in." }
        if (token.socialTicket.isNotBlank()) {
            portalRefreshJob = scope.launch { refreshPortal(includeAds = true) }
        }
        val resolvedSignInPicture = when {
            localMatchesStorage -> savedLocal.bytes
            deferInitialStoragePicture -> {
                withTimeoutOrNull(signInSiblingPresenceWaitMillis) {
                    accountSessionsReceived?.await()
                }
                check(machineGuid == endpointGuid) { "This session was signed out during sign-in." }
                val hasSibling = mutableSessions.value.any {
                    !it.isCurrent && it.id.lowercase() !in supersededLocalEndpoints
                }
                val resolved = if (hasSibling) {
                    if (ownPresencePicture == null) {
                        withTimeoutOrNull(400L) {
                            ownPresencePictureReceived?.await()
                        }
                    }
                    check(machineGuid == endpointGuid) { "This session was signed out during sign-in." }
                    val sibling = if (hasRemoteOwnPictureAnnouncement()) {
                        ownDisplayPictureMutex.withLock {
                            fetchOwnPictureFromEndpoint(storedDisplayPicture)
                        }
                    } else {
                        org.aralozkaya.msngr.IncomingDisplayPicture()
                    }
                    if (sibling.fetched) sibling.bytes else storedDisplayPicture
                } else {
                    storedDisplayPicture
                }
                ownDisplayPictureMutex.withLock {
                    adoptIncomingDisplayPictureLocked(resolved)
                }
                resolved
            }
            else -> storedDisplayPicture
        }

        UserProfileSnapshot(
            username = addressBook.ownerDisplayName
                ?.takeIf(String::isNotBlank)
                ?: storageProfile?.displayName
                ?.takeIf(String::isNotBlank)
                ?: email.substringBefore('@').ifBlank { "You" },
            email = email,
            presence = currentPresence,
            avatarUri = resolvedSignInPicture?.toImageDataUri(),
            statusMessage = if (receivedLivePersonalMessage) currentPersonalMessage else storagePersonalStatus.orEmpty(),
            displayPictureFetched = signInData.storage.available && storageProfile != null && storageProfile.displayPictureStateKnown &&
                (storageProfile.displayPictureUrl == null || signInData.storage.picture?.isNotEmpty() == true),
            currentMedia = synchronized(mediaStateLock) { currentMedia },
        )
    }.onFailure {
        val accountId = AccountIdentity.forServer(request.email, request.serverConfig, false).storageId
        resetConnection(
            preserveRequests = requestsAccountId == accountId,
            preserveContactPresence = presenceAccountId == accountId,
            sendLogout = signedInEmail.isNotEmpty() && !notificationConnection.lossReported.get(),
        )
    }

    override suspend fun changePresence(presence: Presence) {
        if (signedInEmail.isEmpty()) return
        currentPresence = presence
        synchronized(localEndpointLock) {
            mutableSessions.update { list -> list.map { if (it.isCurrent) it.copy(presence = presence) else it } }
        }
        runCatching {
            send(
                Msnp18Protocol.changePresence(
                    nextTransactionId(),
                    presence,
                    localDisplayPicture?.metadata,
                ),
            )
        }.onSuccess {
            lastAdvertisedDisplayPictureHash = localDisplayPicture?.metadata?.sha1d
        }
    }

    override suspend fun changeNickname(nickname: String) {
        if (signedInEmail.isEmpty()) return
        runCatching { send(Msnp18Protocol.changeNickname(nextTransactionId(), nickname)) }
            .onSuccess { currentDisplayName = nickname }
    }

    override suspend fun changePersonalMessage(statusMessage: String) {
        if (signedInEmail.isEmpty()) return
        val normalized = normalizePersonalStatus(statusMessage).orEmpty()
        personalMessageMutex.withLock {
            val endpoint = machineGuid
            if (signedInEmail.isEmpty()) return@withLock
            personalMessageVersion.incrementAndGet()
            currentPersonalMessage = normalized
            sendCurrentPersonalMessage()
            if (isRoamingProfileEnabled()) {
                persistStoragePersonalStatusLocked(endpoint, normalized)
            }
        }
    }

    override suspend fun changeCurrentMedia(media: CurrentMedia?) {
        if (signedInEmail.isEmpty()) return
        personalMessageMutex.withLock {
            if (signedInEmail.isEmpty()) return@withLock
            val mediaEpoch = synchronized(mediaStateLock) {
                if (currentMedia == media) return@withLock
                mediaStateVersion
            }
            if (!sendCurrentPersonalMessageIfMediaUnchanged(media = media, expectedEpoch = mediaEpoch)) {
                throw SessionUnavailableException("Account media changed before sending.")
            }
        }
    }

    override suspend fun changeCurrentMediaIfMatches(
        media: CurrentMedia?,
        expectedCurrent: CurrentMedia?,
    ): Boolean {
        if (signedInEmail.isEmpty()) return false
        return personalMessageMutex.withLock {
            if (signedInEmail.isEmpty()) return@withLock false
            var changed = false
            val mediaEpoch = synchronized(mediaStateLock) {
                if (currentMedia != expectedCurrent) return@withLock false
                changed = currentMedia != media
                mediaStateVersion
            }
            if (!changed) return@withLock true
            sendCurrentPersonalMessageIfMediaUnchanged(media = media, expectedEpoch = mediaEpoch)
        }
    }

    override suspend fun refreshPortal(includeAds: Boolean) {
        val serverConfig = activeServerConfig ?: return
        val endpoint = machineGuid
        if (signedInEmail.isBlank() || endpoint.isBlank()) return
        coroutineScope {
            val configJob = launch {
                refreshClientConfigLocked(serverConfig, endpoint, includeAds)
            }
            val whatsNewJob = launch {
                refreshWhatsNew()
            }
            configJob.join()
            whatsNewJob.join()
        }
    }

    override suspend fun refreshWhatsNew() {
        val host = socialServer
        val ticket = socialTicket
        val endpoint = machineGuid
        if (signedInEmail.isBlank() || endpoint.isBlank() || host.isBlank() || ticket.isBlank()) return
        mutablePortalState.update { it.copy(isLoadingWhatsNew = true, whatsNewError = null) }
        val result = runCatching {
            fetchWhatsNew(host, ticket, 25, "en-us")
        }
        if (endpoint != machineGuid) return
        mutablePortalState.update { current ->
            current.copy(
                whatsNew = result.getOrElse { current.whatsNew },
                isLoadingWhatsNew = false,
                whatsNewError = result.exceptionOrNull()?.message,
            )
        }
    }

    override suspend fun refreshAds() {
        val serverConfig = activeServerConfig ?: return
        val endpoint = machineGuid
        if (signedInEmail.isBlank() || endpoint.isBlank()) return
        val config = mutablePortalState.value.config
        if (config.bannerAdUrl == null && config.textAdUrl == null) {
            refreshClientConfigLocked(serverConfig, endpoint, includeAds = true)
            return
        }
        fetchAdsForConfig(config, endpoint)
    }

    private suspend fun refreshClientConfigLocked(
        serverConfig: ServerConfig,
        endpoint: String,
        includeAds: Boolean,
    ) {
        mutablePortalState.update { it.copy(isLoadingConfig = true, configError = null) }
        val configResult = runCatching { fetchClientConfig(serverConfig) }
        if (endpoint != machineGuid) return
        val resolvedConfig = configResult.getOrNull()
        if (resolvedConfig != null) {
            resolvedConfig.appDirServiceUrl?.let { discoveredUrl ->
                if (serverConfig.activitiesServer.isBlank() ||
                    serverConfig.activitiesServer.equals(serverConfig.mainServer, ignoreCase = true)
                ) {
                    MsnpGameCatalogService.currentActivitiesServer = discoveredUrl
                }
            }
            resolvedConfig.addressBookUrl?.let { discoveredUrl ->
                if (serverConfig.addressBookServer.isBlank() ||
                    serverConfig.addressBookServer.equals(serverConfig.mainServer, ignoreCase = true)
                ) {
                    addressBookServer = discoveredUrl
                }
            }
            resolvedConfig.storageServiceUrl?.let { discoveredUrl ->
                // Contact-card discovery is a fallback. Keep the endpoint that supplied the profile.
                val usesDefault = serverConfig.storageServer.isBlank() ||
                    serverConfig.storageServer.equals(serverConfig.mainServer, ignoreCase = true)
                if (usesDefault && storageProfileResourceId == null) {
                    storageServer = discoveredUrl
                }
            }
            val discoveredTileOrigins = listOfNotNull(
                resolvedConfig.storageServiceUrl?.serviceOriginOrNull(),
                resolvedConfig.addressBookUrl?.serviceOriginOrNull(),
            )
            if (discoveredTileOrigins.isNotEmpty()) {
                contactTileHosts = (discoveredTileOrigins + contactTileHosts).distinct()
            }
        }
        mutablePortalState.update { current ->
            current.copy(
                config = resolvedConfig ?: current.config,
                isLoadingConfig = false,
                configError = configResult.exceptionOrNull()?.message,
            )
        }
        if (includeAds && resolvedConfig != null) {
            fetchAdsForConfig(resolvedConfig, endpoint)
        }
    }

    private suspend fun fetchAdsForConfig(config: MsgrClientConfig, endpoint: String) {
        coroutineScope {
            val bannerDeferred = async {
                config.bannerAdUrl?.let { url -> runCatching { fetchBannerAd(url) }.getOrNull() }
            }
            val textAdDeferred = async {
                config.textAdUrl?.let { url -> runCatching { fetchTextAd(url) }.getOrNull() }
            }
            val banner = bannerDeferred.await()
            val textAd = textAdDeferred.await()
            if (endpoint != machineGuid) return@coroutineScope
            mutablePortalState.update { current ->
                current.copy(
                    bannerAd = banner ?: current.bannerAd,
                    textAd = textAd ?: current.textAd,
                )
            }
        }
    }

    override suspend fun fetchOwnDisplayPicture() = ownDisplayPictureMutex.withLock { fetchOwnDisplayPictureLocked() }

    private suspend fun fetchOwnDisplayPictureLocked(): org.aralozkaya.msngr.IncomingDisplayPicture {
        if (signedInEmail.isBlank() || !isRoamingProfileEnabled()) return org.aralozkaya.msngr.IncomingDisplayPicture()
        val endpoint = machineGuid
        val account = signedInStorageAccount
        return try {
            val versionBefore = personalMessageVersion.get()
            val profile = fetchCurrentStorageProfile()
            if (endpoint != machineGuid || account != signedInStorageAccount) return org.aralozkaya.msngr.IncomingDisplayPicture()
            storageProfileResourceId = profile.profileResourceId
            reconcileFetchedPersonalStatus(profile.personalStatus, versionBefore)
            if (!profile.displayPictureStateKnown) return fetchOwnPictureFromEndpoint()
            val bytes = profile.displayPictureUrl?.let { url ->
                val downloaded = fetchDisplayPicture(url, MAX_DISPLAY_PICTURE_BYTES)?.takeIf { it.isNotEmpty() }
                    ?: return fetchOwnPictureFromEndpoint()
                downloaded.takeUnless(ClearedUserTile::matches)
            }
            if (endpoint != machineGuid || account != signedInStorageAccount) return org.aralozkaya.msngr.IncomingDisplayPicture()
            if (hasRemoteOwnPictureAnnouncement()) fetchOwnPictureFromEndpoint(bytes)
            else org.aralozkaya.msngr.IncomingDisplayPicture(bytes, fetched = true)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { fetchOwnPictureFromEndpoint() }
    }

    private fun remoteOwnPictureEndpoints(): List<String> {
        val activeRemote = mutableSessions.value.filterNot {
            it.isCurrent || it.id.lowercase() in supersededLocalEndpoints
        }
        if (activeRemote.isEmpty()) return emptyList()
        val activeById = activeRemote.associateBy { it.id.lowercase() }
        val ordered = linkedSetOf<String>()
        fun addCandidate(id: String?) {
            val normalized = id?.let(::normalizeEndpointId)?.takeIf { it != machineGuid } ?: return
            val session = activeById[normalized.lowercase()] ?: return
            ordered += session.id
        }
        addCandidate(ownPresenceSourceHint)
        addCandidate(ownPictureSourceEndpoint)
        ownAnnouncedEndpoints.forEach { endpointId ->
            val session = activeById[endpointId.lowercase()]
            if (session != null && session.presence != Presence.Offline) addCandidate(session.id)
        }
        activeRemote.filter { it.presence != Presence.Offline }.forEach { addCandidate(it.id) }
        ownAnnouncedEndpoints.forEach(::addCandidate)
        activeRemote.forEach { addCandidate(it.id) }
        return ordered.toList()
    }

    /** Roaming storage and another active endpoint are independent picture sources. */
    private fun hasRemoteOwnPictureAnnouncement(): Boolean {
        val raw = ownPresencePicture ?: return false
        if (raw == ignoredOwnPresencePicture || ownPresenceSourceHint == machineGuid) return false
        val endpoints = remoteOwnPictureEndpoints()
        if (endpoints.isEmpty()) return false
        if (raw == NO_DISPLAY_PICTURE_OBJECT) {
            val source = ownPresenceSourceHint ?: ownPictureSourceEndpoint ?: return false
            return source != machineGuid && endpoints.any { it.equals(source, ignoreCase = true) }
        }
        if (ownPresenceSourceHint == null && ownPictureSourceEndpoint == machineGuid) {
            val picture = MsnDisplayPicture.parse(raw) ?: return false
            if (picture.sha1d == lastAdvertisedDisplayPictureHash) return false
        }
        return true
    }

    private suspend fun fetchOwnPictureFromEndpoint(storageBytes: ByteArray? = null): org.aralozkaya.msngr.IncomingDisplayPicture {
        if (!hasRemoteOwnPictureAnnouncement()) return org.aralozkaya.msngr.IncomingDisplayPicture()
        val raw = ownPresencePicture ?: return org.aralozkaya.msngr.IncomingDisplayPicture()
        if (raw == NO_DISPLAY_PICTURE_OBJECT) return org.aralozkaya.msngr.IncomingDisplayPicture(fetched = true)
        val picture = MsnDisplayPicture.parse(raw) ?: return org.aralozkaya.msngr.IncomingDisplayPicture()
        fun recordMatchingStorageMapping(resolvedBytes: ByteArray) {
            if (storageBytes != null &&
                !ClearedUserTile.matches(storageBytes) &&
                (resolvedBytes.contentEquals(storageBytes) || matchesUploadedDisplayPicture(resolvedBytes, storageBytes))
            ) {
                lastUploadedPictureMapping = resolvedBytes.sha256Hex() to storageBytes.sha256Hex()
            }
        }
        listOfNotNull(storageBytes, downloadedOwnPicture, localDisplayPicture?.bytes).firstOrNull(picture::matches)?.let {
            recordMatchingStorageMapping(it)
            return org.aralozkaya.msngr.IncomingDisplayPicture(it.copyOf(), true)
        }
        picture.downloadUrl?.let { url ->
            val downloaded = try {
                fetchDisplayPicture(url, MAX_DISPLAY_PICTURE_BYTES)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            downloaded?.takeIf(picture::matches)?.let {
                if (ownPresencePicture == raw) {
                    downloadedOwnPicture = it.copyOf()
                    recordMatchingStorageMapping(it)
                    return org.aralozkaya.msngr.IncomingDisplayPicture(it, true)
                }
            }
        }
        val endpoint = machineGuid
        val emailKey = signedInEmail.lowercase()
        val candidates = remoteOwnPictureEndpoints()
        val perCandidateTimeoutMillis = if (candidates.size > 1) 6_000L else NOTIFICATION_TRANSACTION_TIMEOUT_MILLIS
        for (source in candidates) {
            if (endpoint != machineGuid || ownPresencePicture != raw) break
            val existingSwitchboard = switchboards[emailKey]
            val existingEndpoint = existingSwitchboard?.let {
                normalizeEndpointId(it.pictureSession.destination.substringAfter(';', ""))
            }
            if (existingSwitchboard != null && existingEndpoint != source) {
                closeSwitchboards(emailKey)
            }
            val download = CompletableDeferred<ByteArray>()
            ownPictureDownload = download
            try {
                contactEndpointIds[emailKey] = source
                val bytes = withTimeoutOrNull(perCandidateTimeoutMillis) {
                    switchboardFor(signedInEmail).requestDisplayPicture(picture)
                    download.await()
                }
                if (bytes != null &&
                    bytes.isNotEmpty() &&
                    picture.matches(bytes) &&
                    endpoint == machineGuid &&
                    ownPresencePicture == raw
                ) {
                    downloadedOwnPicture = bytes.copyOf()
                    recordMatchingStorageMapping(bytes)
                    return org.aralozkaya.msngr.IncomingDisplayPicture(bytes, true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Try next remote endpoint candidate.
            } finally {
                if (ownPictureDownload === download) ownPictureDownload = null
            }
        }
        return org.aralozkaya.msngr.IncomingDisplayPicture()
    }

    override fun syncedDisplayPictureStorageHash(localBytes: ByteArray?): String? {
        val localHash = localBytes?.takeIf(ByteArray::isNotEmpty)?.sha256Hex() ?: return null
        return lastUploadedPictureMapping?.takeIf { it.first == localHash }?.second
    }

    override suspend fun changeDisplayPicture(image: ByteArray?) = ownDisplayPictureMutex.withLock {
        check(signedInEmail.isNotEmpty()) { "Sign in before changing your display picture." }
        val endpoint = machineGuid
        val normalized = image?.takeIf(ByteArray::isNotEmpty)?.copyOf()
        require(normalized == null || !ClearedUserTile.matches(normalized)) {
            "This image is reserved for removing a display picture. Choose another image."
        }
        val normalizedHash = normalized?.sha256Hex()
        if (!isRoamingProfileEnabled()) {
            lastUploadedPictureMapping = null
            ignoredOwnPresencePicture = ownPresencePicture
            adoptIncomingDisplayPictureLocked(normalized)
            mutablePictureStorageIssue.value = null
            return@withLock
        }
        // A different endpoint can delete or replace the photo resource at any moment.
        // Never mutate a resource ID cached at sign-in, or report success after a storage outage.
        val ownPresenceBeforeUpload = ownPresencePicture
        val host = storageServer
        fun checkEndpoint() {
            check(endpoint == machineGuid && host == storageServer) { "The signed-in session changed. Please try again." }
        }
        fun announcementToIgnore(): String? =
            if (normalized == null) checkedClearAnnouncement(ownPresenceBeforeUpload) else ownPresencePicture

        val initial = try { refreshStorageProfileIdentifiers() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            checkEndpoint()
            // MSNP pictures also work without roaming (as in WLM with roaming disabled).
            // Keep that ability during a profile-service outage, with an explicit notice.
            ignoredOwnPresencePicture = announcementToIgnore()
            lastUploadedPictureMapping = null
            adoptIncomingDisplayPictureLocked(normalized)
            mutablePictureStorageIssue.value = "Picture updated for this session. Your service couldn't save it for future sign-ins."
            return@withLock
        }
        checkEndpoint()
        // Re-read incomplete identifiers once. Never combine a tile or IDs from different snapshots.
        val missingIds = if (normalized == null) {
            initial.displayPictureUrl != null && (initial.photoResourceId == null || initial.expressionProfileResourceId == null)
        } else {
            initial.photoResourceId == null && initial.profileResourceId == null
        }
        val profile = if (missingIds) refreshStorageProfileIdentifiers() else initial
        checkEndpoint()
        check(profile.displayPictureStateKnown) { "The service did not return a complete display picture. Try again." }
        val remoteBytes = profile.displayPictureUrl?.let { fetchDisplayPicture(it, MAX_DISPLAY_PICTURE_BYTES) }
        checkEndpoint()
        val previousRemoteHash = remoteBytes?.sha256Hex()
        suspend fun uploadRoamingPicture(targetProfile: StorageProfile, payload: ByteArray): String? {
            val photoResourceId = targetProfile.photoResourceId
            return if (photoResourceId != null) {
                updateStorageDisplayPicture(host, storageTicket, photoResourceId, payload)
                photoResourceId
            } else {
                val profileResourceId = targetProfile.profileResourceId
                    ?: throw LiveMsnpException("The storage service did not return a profile resource ID.")
                createStorageDisplayPicture(host, storageTicket, profileResourceId, payload)
                    .takeIf(String::isNotBlank)
            }
        }
        var storageIssueNotice: String? = null
        val confirmedServerHash = when {
            normalized == null -> {
                if (profile.displayPictureUrl != null && remoteBytes?.let(ClearedUserTile::matches) != true) {
                    removeRoamingPicture(host, profile, remoteBytes) {
                        checkEndpoint()
                        checkedClearAnnouncement(ownPresenceBeforeUpload)
                    }
                }
                null
            }
            normalizedHash == previousRemoteHash ||
                lastUploadedPictureMapping == (normalizedHash to previousRemoteHash) -> previousRemoteHash
            else -> {
                val uploadedPhotoId = uploadRoamingPicture(profile, normalized)
                val confirmation = confirmUploadedStorageUpload(
                    endpoint = endpoint,
                    host = host,
                    uploaded = normalized,
                    uploadedHash = requireNotNull(normalizedHash),
                    ownPresenceBeforeUpload = ownPresenceBeforeUpload,
                )
                when (confirmation) {
                    is UploadConfirmation.Confirmed -> confirmation.hash
                    UploadConfirmation.Interrupted -> null
                    is UploadConfirmation.Unconfirmed -> {
                        val obs = confirmation.observation
                        val expectedPhotoId = uploadedPhotoId ?: profile.photoResourceId
                        val safeObservation = if (obs == null) {
                            previousRemoteHash == null
                        } else {
                            val sameTarget = expectedPhotoId == null ||
                                obs.profile.photoResourceId == null ||
                                obs.profile.photoResourceId == expectedPhotoId
                            sameTarget && if (obs.tileDownloadFailed) {
                                previousRemoteHash == null
                            } else {
                                obs.bytes == null ||
                                    obs.hash == previousRemoteHash ||
                                    ClearedUserTile.matches(obs.bytes)
                            }
                        }
                        val fallbackPhotoId = obs?.profile?.photoResourceId ?: uploadedPhotoId
                        val shouldRetryAsPng = DisplayPictureFormat.detect(normalized) != DisplayPictureFormat.PNG &&
                            endpoint == machineGuid &&
                            host == storageServer &&
                            !wasInterruptedByRemotePresence(ownPresenceBeforeUpload) &&
                            safeObservation &&
                            fallbackPhotoId != null
                        if (shouldRetryAsPng) {
                            val pngFallback = encodeDisplayPictureAsPng(normalized)?.takeIf {
                                it.isNotEmpty() && it.size <= MAX_DISPLAY_PICTURE_BYTES && !ClearedUserTile.matches(it)
                            }
                            if (pngFallback != null) {
                                checkEndpoint()
                                if (wasInterruptedByRemotePresence(ownPresenceBeforeUpload)) {
                                    null
                                } else {
                                    try {
                                        updateStorageDisplayPicture(host, storageTicket, fallbackPhotoId, pngFallback)
                                        val fallbackConfirmation = confirmUploadedStorageUpload(
                                            endpoint = endpoint,
                                            host = host,
                                            uploaded = normalized,
                                            uploadedHash = requireNotNull(normalizedHash),
                                            fallbackHash = pngFallback.sha256Hex(),
                                            ownPresenceBeforeUpload = ownPresenceBeforeUpload,
                                        )
                                        (fallbackConfirmation as? UploadConfirmation.Confirmed)?.hash
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        checkEndpoint()
                                        storageIssueNotice =
                                            "Picture updated for this session. Your service couldn't save it for future sign-ins."
                                        null
                                    }
                                }
                            } else {
                                null
                            }
                        } else {
                            null
                        }
                    }
                }
            }
        }
        checkEndpoint()
        // Only suppress the publication we checked, including when storage already held the marker.
        ignoredOwnPresencePicture = announcementToIgnore()
        lastUploadedPictureMapping = if (normalizedHash != null && confirmedServerHash != null) {
            normalizedHash to confirmedServerHash
        } else {
            null
        }
        adoptIncomingDisplayPictureLocked(normalized)
        mutablePictureStorageIssue.value = storageIssueNotice
    }

    private fun checkedClearAnnouncement(original: String?): String? {
        val latest = ownPresencePicture
        if (latest == null || latest == original || latest == NO_DISPLAY_PICTURE_OBJECT) return original
        // Only an echo of the picture this endpoint advertised is harmless.
        val announcedHash = MsnDisplayPicture.parse(latest)?.sha1d
        check(announcedHash != null && announcedHash == lastAdvertisedDisplayPictureHash) {
            "Your display picture changed on another device. Refresh and try again."
        }
        return latest
    }

    private suspend fun removeRoamingPicture(
        host: String,
        profile: StorageProfile,
        original: ByteArray?,
        checkSession: () -> Unit,
    ) {
        val photoId = profile.photoResourceId
            ?: throw LiveMsnpException("The storage service did not return a photo resource ID.")
        val expressionId = profile.expressionProfileResourceId
            ?: throw LiveMsnpException("The storage service did not return an expression profile resource ID.")

        // Some services acknowledge DeleteRelationships without detaching the photo.
        // Allow time for deletion to propagate before checking for an unchanged tile.
        val failed = "The service did not remove the roaming picture. Your local picture was kept. Try again."
        suspend fun readBack(expectBlank: Boolean): StorageProfile? {
            var latest: StorageProfile? = null
            repeat(3) { attempt ->
                if (attempt > 0) delay(500L * attempt)
                checkSession()
                try {
                    val stored = refreshStorageProfileIdentifiers()
                    latest = stored
                    if (!stored.displayPictureStateKnown) return@repeat
                    val url = stored.displayPictureUrl ?: return null
                    if (expectBlank && fetchDisplayPicture(url, MAX_DISPLAY_PICTURE_BYTES)?.let(ClearedUserTile::matches) == true) {
                        return null
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // A transient read failure must neither repeat the write nor confirm removal.
                    if (attempt == 2) throw error
                }
            }
            return checkNotNull(latest) { failed }
        }

        checkSession()
        removeStorageDisplayPicture(host, storageTicket, expressionId, photoId)
        val remaining = readBack(expectBlank = false) ?: return
        checkSession()
        check(remaining.displayPictureStateKnown &&
            remaining.photoResourceId == photoId && remaining.expressionProfileResourceId == expressionId) { failed }
        val current = fetchDisplayPicture(checkNotNull(remaining.displayPictureUrl), MAX_DISPLAY_PICTURE_BYTES)
            ?: error(failed)
        if (ClearedUserTile.matches(current)) return
        check(current.isNotEmpty() && current.contentEquals(original)) { failed }
        checkSession()
        updateStorageDisplayPicture(host, storageTicket, photoId, ClearedUserTile.bytes())
        check(readBack(expectBlank = true) == null) { failed }
        checkSession()
    }

    private fun wasInterruptedByRemotePresence(ownPresenceBeforeUpload: String?): Boolean {
        val current = ownPresencePicture
        return current != ownPresenceBeforeUpload && current != ignoredOwnPresencePicture
    }

    private class ReadbackObservation(
        val profile: StorageProfile,
        val bytes: ByteArray?,
        val hash: String?,
        val tileDownloadFailed: Boolean,
    )

    private sealed interface UploadConfirmation {
        data class Confirmed(val hash: String) : UploadConfirmation
        data object Interrupted : UploadConfirmation
        data class Unconfirmed(val observation: ReadbackObservation?) : UploadConfirmation
    }

    private suspend fun confirmUploadedStorageUpload(
        endpoint: String,
        host: String,
        uploaded: ByteArray,
        uploadedHash: String,
        fallbackHash: String? = null,
        ownPresenceBeforeUpload: String?,
    ): UploadConfirmation {
        var latestObservation: ReadbackObservation? = null
        for (attempt in 0 until 4) {
            if (attempt > 0) delay(300L * (1 shl (attempt - 1)))
            val refreshed = try {
                refreshStorageProfileIdentifiers()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                continue
            }
            if (endpoint != machineGuid || host != storageServer || wasInterruptedByRemotePresence(ownPresenceBeforeUpload)) {
                return UploadConfirmation.Interrupted
            }
            if (!refreshed.displayPictureStateKnown) {
                latestObservation = ReadbackObservation(refreshed, bytes = null, hash = null, tileDownloadFailed = true)
                continue
            }
            val url = refreshed.displayPictureUrl
            if (url == null) {
                latestObservation = ReadbackObservation(refreshed, bytes = null, hash = null, tileDownloadFailed = false)
                continue
            }
            val storedBytes = try {
                fetchDisplayPicture(url, MAX_DISPLAY_PICTURE_BYTES)?.takeIf(ByteArray::isNotEmpty)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (endpoint != machineGuid || host != storageServer || wasInterruptedByRemotePresence(ownPresenceBeforeUpload)) {
                return UploadConfirmation.Interrupted
            }
            if (storedBytes == null) {
                latestObservation = ReadbackObservation(refreshed, bytes = null, hash = null, tileDownloadFailed = true)
                continue
            }
            val hash = storedBytes.sha256Hex()
            latestObservation = ReadbackObservation(refreshed, storedBytes, hash, tileDownloadFailed = false)
            if (!ClearedUserTile.matches(storedBytes) && (
                    hash == uploadedHash ||
                        (fallbackHash != null && hash == fallbackHash) ||
                        matchesUploadedDisplayPicture(uploaded, storedBytes)
                )
            ) {
                return UploadConfirmation.Confirmed(hash)
            }
        }
        return UploadConfirmation.Unconfirmed(latestObservation)
    }

    override suspend fun adoptIncomingDisplayPicture(image: ByteArray?) = ownDisplayPictureMutex.withLock {
        adoptIncomingDisplayPictureLocked(image)
    }

    private suspend fun adoptIncomingDisplayPictureLocked(image: ByteArray?) {
        if (signedInEmail.isEmpty()) return
        val normalized = image?.takeIf(ByteArray::isNotEmpty)?.copyOf()
        localDisplayPicture = normalized
            ?.takeIf(ByteArray::isNotEmpty)
            ?.let { bytes ->
                LocalDisplayPicture(MsnDisplayPicture.create(signedInEmail, bytes), bytes)
            }
        val advertisedHash = localDisplayPicture?.metadata?.sha1d
        val pictureContentChanged = advertisedHash != lastAdvertisedDisplayPictureHash
        if (advertisedHash == lastAdvertisedDisplayPictureHash) return
        val targetPresence = currentPresence
        if (pictureContentChanged) {
            // Escargot stores a new MSNObject from a same-status CHG without notifying contacts.
            // Briefly transition to another online state and immediately restore the real state
            // so its presence worker broadcasts the new MSNObject. The back-to-back commands are
            // coalesced by Escargot, while the final CHG contains the user's actual state.
            displayPictureRefreshPresence(targetPresence)?.let { refreshPresence ->
                send(
                    Msnp18Protocol.changePresence(
                        nextTransactionId(),
                        refreshPresence,
                        localDisplayPicture?.metadata,
                    ),
                )
            }
        }
        send(
            Msnp18Protocol.changePresence(
                nextTransactionId(),
                targetPresence,
                localDisplayPicture?.metadata,
            ),
        )
        lastAdvertisedDisplayPictureHash = advertisedHash
        if (pictureContentChanged) {
            // Re-publish the rest of the presence data as the Messenger-era clients did.
            personalMessageMutex.withLock {
                if (signedInEmail.isNotEmpty()) {
                    sendCurrentPersonalMessage()
                }
            }
        }
    }

    private suspend fun refreshStorageProfileIdentifiers(): StorageProfile {
        val endpoint = machineGuid
        val profile = fetchCurrentStorageProfile()
        check(endpoint == machineGuid && signedInEmail.isNotEmpty()) { "The signed-in session changed. Please try again." }
        storageProfileResourceId = profile.profileResourceId
        return profile
    }

    private suspend fun fetchCurrentStorageProfile(): StorageProfile =
        fetchStorageProfile?.invoke(storageServer, storageTicket)
            ?: MsnpStorageService.fetchProfile(storageServer, storageTicket, storageOwnerCid)

    private fun displayPictureRefreshPresence(presence: Presence = currentPresence): Presence? = when (presence) {
        Presence.Online -> Presence.Away
        Presence.Busy, Presence.Away -> Presence.Online
        Presence.Offline -> null
    }

    private suspend fun sendCurrentPersonalMessage() {
        var connection: NotificationConnection? = null
        try {
            sendMutex.withLock {
                if (signedInEmail.isEmpty()) return@withLock
                val activeMedia = synchronized(mediaStateLock) { currentMedia }
                connection = notificationConnection
                transport.send(
                    Msnp18Protocol.personalMessage(
                        transactionId = nextTransactionId(),
                        statusMessage = currentPersonalMessage,
                        machineGuid = machineGuid,
                        currentMedia = activeMedia,
                    ),
                )
            }
        } catch (error: Exception) {
            connection?.let { reportConnectionLoss(it, error) }
            throw error
        }
    }

    private suspend fun sendCurrentPersonalMessageIfMediaUnchanged(
        media: CurrentMedia?,
        expectedEpoch: Long,
    ): Boolean {
        var connection: NotificationConnection? = null
        try {
            return sendMutex.withLock {
                val shouldSend = synchronized(mediaStateLock) {
                    signedInEmail.isNotEmpty() && mediaStateVersion == expectedEpoch
                }
                if (!shouldSend) return@withLock false
                connection = notificationConnection
                transport.send(
                    Msnp18Protocol.personalMessage(
                        transactionId = nextTransactionId(),
                        statusMessage = currentPersonalMessage,
                        machineGuid = machineGuid,
                        currentMedia = media,
                    ),
                )
                synchronized(mediaStateLock) {
                    if (mediaStateVersion == expectedEpoch) {
                        currentMedia = media
                        mediaStateVersion++
                    }
                }
                true
            }
        } catch (error: Exception) {
            connection?.let { reportConnectionLoss(it, error) }
            throw error
        }
    }

    override suspend fun sendMessage(
        contactId: String,
        text: String,
        renderedEmoticonRanges: List<MsnEmoticonRange>?,
    ) {
        sendMessageWithResult(contactId, text, renderedEmoticonRanges)
    }

    override suspend fun sendMessageWithResult(
        contactId: String,
        text: String,
        renderedEmoticonRanges: List<MsnEmoticonRange>?,
    ): Result<Unit> = sendStyledMessage(contactId, text, renderedEmoticonRanges, NativeTextStyle())

    override suspend fun sendStyledMessage(
        contactId: String,
        text: String,
        renderedEmoticonRanges: List<MsnEmoticonRange>?,
        style: NativeTextStyle,
    ): Result<Unit> {
        val encoded = MessengerPlusTextCodec.normalizeProfileMarkupForChat(
            text.withoutUnicodeEmoji(),
        )
        // Plus! pads custom sound announcements to a minimum length understood by native clients.
        val normalized = if (org.aralozkaya.msngr.protocol.MsnEmotionSound.parse(encoded) != null) encoded
            else encoded.trimMessengerPlusWhitespace().text
        if (normalized.isEmpty()) return Result.success(Unit)
        val email = contactEmail(contactId)
        val message = ChatMessage(
            id = messageIds.incrementAndGet(),
            contactId = email.lowercase(),
            author = MessageAuthor.Me,
            text = normalized,
            timestampMillis = System.currentTimeMillis(),
            renderedEmoticonRanges = renderedEmoticonRanges,
            isSending = true,
            nativeStyle = style,
        )
        appendMessage(message)
        return deliverMessage(message)
    }

    override suspend fun sendInkMessage(contactId: String, drawing: InkDrawing): Result<Unit> {
        val nonEmpty = drawing.strokes.filter { it.points.isNotEmpty() }
        if (nonEmpty.isEmpty()) return Result.success(Unit)
        val email = contactEmail(contactId)
        val message = ChatMessage(
            id = messageIds.incrementAndGet(),
            contactId = email.lowercase(),
            author = MessageAuthor.Me,
            text = "Handwriting",
            timestampMillis = System.currentTimeMillis(),
            isSending = true,
            inkDrawing = drawing.copy(strokes = nonEmpty),
        )
        appendMessage(message)
        return deliverMessage(message)
    }

    override suspend fun retryMessage(message: ChatMessage): Result<Unit> {
        if (message.author == MessageAuthor.Contact && message.wink != null) return retryWinkDownload(message)
        while (true) {
            val conversations = mutableMessages.value
            val messages = conversations[message.contactId].orEmpty()
            // A restored failure may exist only in history until its first retry.
            val current = messages.firstOrNull { it.id == message.id } ?: message
            if (current.author != MessageAuthor.Me || current.isNudge ||
                current.isSending || current.deliveryError == null
            ) return Result.success(Unit)
            val pending = current.copy(isSending = true, deliveryError = null)
            val updated = if (messages.any { it.id == current.id }) {
                messages.map { if (it.id == current.id) pending else it }
            } else {
                (messages + pending).sortedBy { it.timestampMillis }
            }
            // Claim the retry before suspending so repeated taps cannot send twice.
            if (mutableMessages.compareAndSet(
                    conversations,
                    conversations + (message.contactId to updated),
                )
            ) return deliverMessage(pending)
        }
    }

    private suspend fun retryWinkDownload(message: ChatMessage): Result<Unit> = withContext(Dispatchers.IO) {
        val account = signedInStorageAccount
        var pendingMessage: ChatMessage
        while (true) {
            val conversations = mutableMessages.value
            val messages = conversations[message.contactId].orEmpty()
            val current = messages.firstOrNull { it.id == message.id } ?: message
            if (current.author != MessageAuthor.Contact || current.wink == null ||
                current.isWinkPending || current.winkTransferError == null) return@withContext Result.success(Unit)
            pendingMessage = current.copy(isWinkPending = true, winkTransferError = null, autoPlayWink = false)
            val updated = if (messages.any { it.id == current.id }) {
                messages.map { if (it.id == current.id) pendingMessage else it }
            } else (messages + pendingMessage).sortedBy { it.timestampMillis }
            if (mutableMessages.compareAndSet(conversations, conversations + (message.contactId to updated))) break
        }
        val metadata = pendingMessage.wink!!.metadata
        val contactId = message.contactId
        val key = "$contactId\n${metadata.creator.lowercase()}\n${metadata.sha1d}"
        val pending = PendingWink(message.id)
        if (pendingWinks.putIfAbsent(key, pending) != null) {
            val error = IllegalStateException("This wink is already downloading. Try again shortly.")
            updateWink(contactId, message.id, error.message)
            return@withContext Result.failure(error)
        }
        startWinkTimeout(key, contactId, pending)
        try {
            check(account.isNotBlank()) { "Sign in before retrying this wink." }
            val email = contactEmail(contactId)
            checkGroupAvailable(email)
            val group = mutableContacts.value.firstOrNull { it.id == email.lowercase() && it.isGroup }
            if (group != null) check(group.joinedMembers.any {
                it.email.equals(metadata.creator, true) && it.presence.isOnline
            }) {
                "The wink sender is no longer online in this group."
            }
            check(mutableContacts.value.none { it.id == contactId && it.isBlocked }) { "Unblock this contact before retrying." }
            val session = switchboardFor(if (group != null) metadata.creator else email)
            check(account == signedInStorageAccount) { "The selected account changed. Try again." }
            session.retryWink(metadata)
            Result.success(Unit)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            if (pendingWinks.remove(key, pending) && account == signedInStorageAccount)
                updateWink(contactId, message.id, "Wink download was interrupted.")
            throw cancel
        } catch (error: Exception) {
            if (pendingWinks.remove(key, pending) && account == signedInStorageAccount)
                updateWink(contactId, message.id, error.message ?: "Wink download failed.")
            Result.failure(error)
        }
    }

    private fun contactForFeatureCheck(email: String): Contact? =
        mutableContacts.value.resolveContact(email)

    override suspend fun sendWink(contactId: String, wink: org.aralozkaya.msngr.protocol.WinkReference, bytes: ByteArray): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val email = contactEmail(contactId)
            checkGroupAvailable(email)
            val target = contactForFeatureCheck(email)
            check(target != null && !target.isBlocked && target.presence.isOnline) {
                "Winks require the contact to be online."
            }
            check(target.recipientFeatures(signedInEmail).winks) {
                if (target.isGroup) "All online group members must support winks."
                else "This contact's client does not support winks."
            }
            check(wink.metadata.matches(bytes)) { "Wink data does not match its metadata." }
            requireNotNull(org.aralozkaya.msngr.protocol.MsnWinkPackage.parse(bytes)) { "Invalid wink package." }
            val metadata = MsnDisplayPicture.create(signedInEmail, bytes, 8,
                location = wink.metadata.location,
                friendly = MsnBase64.encode((wink.name + '\u0000').toByteArray(Charsets.UTF_16LE)))
                .copy(extraAttributes = wink.metadata.extraAttributes)
            val reference = wink.copy(metadata = metadata)
            winkStore?.receive(signedInStorageAccount, email, reference, bytes)
            sharedWinks["${email.lowercase()}\n${metadata.sha1d}"] = SharedWink(
                LocalDisplayPicture(metadata, bytes), System.nanoTime(), emptySet())
            val message = ChatMessage(messageIds.incrementAndGet(), email.lowercase(), MessageAuthor.Me,
                "Wink: ${wink.name}", System.currentTimeMillis(), isSending = true, wink = reference)
            appendMessage(message)
            deliverMessage(message).getOrThrow()
            updateWink(message.contactId, message.id, null)
        }
    }

    private val mutablePhotoShares = MutableStateFlow<Map<String, PhotoShare>>(emptyMap())
    private val photoOriginalRequestMutex = Mutex()
    override val photoShares = mutablePhotoShares.asStateFlow()
    override suspend fun requestPhotoOriginal(contactId: String, shareId: String, photoId: String): Result<Unit> = withContext(Dispatchers.IO) {
        photoOriginalRequestMutex.withLock {
            runCatching {
                val share = requireNotNull(mutablePhotoShares.value[contactId])
                require(share.id == shareId)
                val photo = requireNotNull(share.photos.firstOrNull { it.id.equals(photoId, true) })
                if (photo.originalPath == null && !photo.originalPending) photoSession(contactId, shareId).requestPhotoOriginal(shareId, photo)
                Unit
            }.onFailure { error ->
                mutablePhotoShares.update { all ->
                    val share = all[contactId]?.takeIf { it.id == shareId } ?: return@update all
                    all + (contactId to share.copy(photos = share.photos.map { photo ->
                        if (photo.id.equals(photoId, true)) photo.copy(originalPending = false,
                            originalError = error.message ?: "The original photo could not be requested.") else photo
                    }))
                }
            }
        }
    }
    override suspend fun sharePhotos(contactId: String, photos: List<PhotoToShare>): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val email = contactEmail(contactId)
            val contact = contactForFeatureCheck(email)
            check(contact != null && !contact.isGroup && !contact.isBlocked && contact.presence != Presence.Offline) { "This contact is unavailable for photo sharing." }
            check(contact.recipientFeatures(signedInEmail).photos) { "This contact's client does not support photo sharing." }
            val active = mutablePhotoShares.value[email.lowercase()]?.takeIf { it.status == PhotoShareStatus.Active }
            if (active != null) photoSession(email, active.id).startPhotos(photos, active.id)
            else switchboardFor(email).startPhotos(photos)
            Unit
        }
    }
    private suspend fun photoSession(contactId: String, id: String): MsnpSwitchboardSession =
        switchboardFor(contactId).also { check(it.hasPhotoShare(id)) { "This photo share has ended." } }
    override suspend fun acceptPhotos(contactId: String, id: String): Result<Unit> = withContext(Dispatchers.IO) { runCatching { photoSession(contactId, id).acceptPhotos(id) } }
    override suspend fun stopPhotos(contactId: String, id: String): Result<Unit> = withContext(Dispatchers.IO) { runCatching { photoSession(contactId, id).stopPhotos(id) } }
    override suspend fun selectPhoto(contactId: String, id: String, photoId: String): Result<Unit> = withContext(Dispatchers.IO) { runCatching { photoSession(contactId, id).selectPhoto(id, photoId) } }

    private val mutableGameSessions = MutableStateFlow<Map<String, GameSession>>(emptyMap())
    override val gameSessions = mutableGameSessions.asStateFlow()
    private suspend fun gameSession(contactId: String, id: String): MsnpSwitchboardSession =
        switchboardFor(contactId).also { check(it.hasGameSession(id)) { "This game session has ended." } }
    override suspend fun startGame(contactId: String, entry: GameCatalogEntry): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val email = contactEmail(contactId)
            val contact = contactForFeatureCheck(email)
            check(contact != null && !contact.isGroup && !contact.isBlocked && contact.presence != Presence.Offline) {
                "This contact is unavailable for games and activities."
            }
            check(contact.recipientFeatures(signedInEmail).activities) {
                "This contact's client does not support games and activities."
            }
            switchboardFor(email).startGame(entry)
            Unit
        }
    }
    override suspend fun acceptGame(contactId: String, id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { gameSession(contactId, id).acceptGame(id) }
    }
    override suspend fun stopGame(contactId: String, id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { gameSession(contactId, id).stopGame(id) }
    }
    override suspend fun initializeGameChannel(contactId: String, id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { gameSession(contactId, id).initializeGameChannel(id) }
    }
    override suspend fun sendGameData(contactId: String, id: String, payload: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { gameSession(contactId, id).sendGameData(id, payload) }
    }

    private fun transferArea(): java.io.File {
        check(signedInStorageAccount.isNotBlank()) { "Sign in before sharing files." }
        val key = signedInStorageAccount.sha256Hex()
        return java.io.File(requireNotNull(fileTransferDirectory), key)
    }

    override suspend fun sendFile(contactId: String, file: java.io.File, name: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val email = contactEmail(contactId)
            check(!isGroup(email)) { "File transfers are only available in one-to-one chats." }
            val contact = contactForFeatureCheck(email)
            check(contact != null && !contact.isBlocked && contact.presence != Presence.Offline) { "This contact is unavailable for file transfers." }
            check(contact.recipientFeatures(signedInEmail).files) { "This contact's client does not support file transfers." }
            check(signedInEmail.isNotBlank()) { "Sign in before sharing files." }
            switchboardFor(email).offerFile(file, name)
            Unit
        }
    }

    override suspend fun acceptFile(contactId: String, id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { fileSession(contactId, id).acceptFile(id) }
    }
    override suspend fun cancelFile(contactId: String, id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { fileSession(contactId, id).cancelFile(id); Unit }
    }
    private suspend fun fileSession(contactId: String, id: String): MsnpSwitchboardSession =
        switchboardFor(contactId).also { check(it.hasFileTransfer(id)) { "This file offer has ended." } }

    override suspend fun sendVoiceClip(contactId: String, clip: VoiceClip): Result<Unit> {
        val email = contactEmail(contactId)
        if (isGroup(email)) return Result.failure(IllegalStateException("Voice clips are not supported in group chats."))
        val contact = contactForFeatureCheck(email)
        if (contact == null || contact.isBlocked || !contact.presence.isOnline) {
            return Result.failure(IllegalStateException("Voice clips require the contact to be online."))
        }
        if (!contact.recipientFeatures(signedInEmail).voiceClips) {
            return Result.failure(IllegalStateException("This contact's client does not support voice clips."))
        }
        val valid = MsnVoiceClip.parse(clip.bytes())
            ?: return Result.failure(IllegalArgumentException("Invalid voice clip."))
        val message = ChatMessage(messageIds.incrementAndGet(), email.lowercase(), MessageAuthor.Me,
            "Voice clip", System.currentTimeMillis(), isSending = true, voiceClip = valid)
        appendMessage(message)
        return deliverMessage(message)
    }

    private suspend fun deliverMessage(message: ChatMessage): Result<Unit> {
        val email = contactEmail(message.contactId)
        var usedBoard: MsnpSwitchboardSession? = null
        val result = runCatching {
            if (signedInEmail.isEmpty()) throw MessageNotSubmittedException("The Messenger session is not connected.")
            checkGroupAvailable(email)
            check(
                mutableContacts.value.firstOrNull { it.id == email.lowercase() }?.isBlocked != true,
            ) {
                "Messages cannot be sent to a blocked contact."
            }
            if (message.wink != null) {
                val target = contactForFeatureCheck(email)
                check(target != null && target.presence != Presence.Offline) {
                    "Winks require the contact to be online."
                }
                check(target.recipientFeatures(signedInEmail).winks) {
                    if (target.isGroup) "All online group members must support winks."
                    else "This contact's client does not support winks."
                }
                val group = target.takeIf { it.isGroup }
                val metadata = message.wink.metadata
                val bytes = winkStore?.bytes(signedInStorageAccount, metadata)
                    ?: sharedWinks["${email.lowercase()}\n${metadata.sha1d}"]?.data?.bytes
                    ?: error("This wink is no longer cached. Add it to your library to send it again.")
                val now = System.nanoTime()
                sharedWinks.entries.removeIf { now - it.value.createdAt > 600_000_000_000L }
                while (sharedWinks.size >= 16) sharedWinks.entries.minByOrNull { it.value.createdAt }?.let { sharedWinks.remove(it.key, it.value) }
                val recipients = group?.joinedMembers?.filter {
                    it.presence.isOnline && !it.email.equals(signedInEmail, true)
                }?.map { it.email.lowercase() }?.toSet() ?: setOf(email.lowercase())
                sharedWinks["${email.lowercase()}\n${metadata.sha1d}"] = SharedWink(LocalDisplayPicture(metadata, bytes), now, recipients)
                if (group != null) {
                    sendCircleMessages(message, MsnpCircles.winkMessages(
                        email, signedInEmail, machineGuid, metadata, ::nextTransactionId,
                    ))
                } else {
                    val board = switchboardFor(email)
                    usedBoard = board
                    board.sendWink(metadata)
                }
            } else if (message.voiceClip != null) {
                check(!isGroup(email)) { "Voice clips are not supported in group chats." }
                val contact = contactForFeatureCheck(email)
                check(contact != null && contact.presence != Presence.Offline) {
                    "Voice clips require the contact to be online."
                }
                check(contact.recipientFeatures(signedInEmail).voiceClips) {
                    "This contact's client does not support voice clips."
                }
                val bytes = message.voiceClip.bytes()
                val metadata = MsnDisplayPicture.create(signedInEmail, bytes, 11)
                    .copy(location = "0", sha1c = null)
                val now = System.nanoTime()
                sharedVoiceClips.entries.removeIf { now - it.value.createdAt > 600_000_000_000L }
                if (sharedVoiceClips.size >= 64) sharedVoiceClips.entries.minByOrNull { it.value.createdAt }
                    ?.let { sharedVoiceClips.remove(it.key, it.value) }
                sharedVoiceClips["${email.lowercase()}\n${metadata.sha1d}"] = SharedVoice(LocalDisplayPicture(metadata, bytes), now)
                val board = switchboardFor(email)
                usedBoard = board
                board.sendVoiceClip(metadata)
            } else if (message.inkDrawing != null) {
                val target = contactForFeatureCheck(email)
                if (isGroup(email)) {
                    val format = target?.groupFeatures(signedInEmail)?.inkFormat
                    check(format != null) { "All online group members must support handwriting." }
                    val commands = MsnpCircles.inkMessages(
                        groupEmail = email,
                        senderEmail = signedInEmail,
                        endpointId = machineGuid,
                        drawing = message.inkDrawing,
                        useGif = format == GroupInkFormat.Gif,
                        nextTransactionId = ::nextTransactionId,
                    )
                    sendCircleMessages(message, commands)
                } else {
                    check(target != null && target.presence != Presence.Offline) {
                        "Handwriting messages require the contact to be online."
                    }
                    val format = target.recipientFeatures(signedInEmail).inkFormat
                    check(format != null) {
                        "This contact's client does not support handwriting."
                    }
                    val board = try {
                        switchboardFor(email)
                    } catch (error: SwitchboardException) {
                        if (error.protocolCode == 217) {
                            setContactOffline(email)
                            throw LiveMsnpException("Handwriting messages require the contact to be online.")
                        }
                        throw error
                    }
                    usedBoard = board
                    board.sendInk(message.inkDrawing, useGif = format == GroupInkFormat.Gif)
                }
            } else if (isGroup(email)) {
                val command = MsnpCircles.message(nextTransactionId(), email, signedInEmail, machineGuid, message.text, style = message.nativeStyle)
                val transaction = checkNotNull(command.transactionId)
                circleDeliveries[transaction] = message.contactId to message.id
                try {
                    send(command)
                } catch (error: Exception) {
                    circleDeliveries.remove(transaction)
                    throw error
                }
                scope.launch {
                    delay(NOTIFICATION_TRANSACTION_TIMEOUT_MILLIS)
                    circleDeliveries.remove(transaction)
                }
            } else if (mutableContacts.value.firstOrNull { it.id == email.lowercase() }?.let { it.isForwardListContact && it.presence == Presence.Offline } == true) {
                sendOfflineMessage(email, message)
            } else {
                val board = try { switchboardForDelivery(email) } catch (error: SwitchboardException) {
                    // CAL 217 proves no message was submitted to the switchboard. A timeout
                    // or a failure after send must never trigger an automatic duplicate send.
                    if (error.protocolCode != 217) throw error
                    if (mutableContacts.value.firstOrNull { it.id == email.lowercase() }?.isForwardListContact == true) {
                        setContactOffline(email)
                    }
                    sendOfflineMessage(email, message)
                    null
                }
                usedBoard = board
                board?.sendText(message.text, message.nativeStyle)
            }
            Unit
        }
        val failure = result.exceptionOrNull()
        mutableMessages.update { conversations ->
            // Do not restore a conversation erased while this message was sending.
            val messages = conversations[message.contactId] ?: return@update conversations
            conversations + (message.contactId to messages.map {
                if (it.id == message.id) it.copy(
                    isSending = false,
                    deliveryError = failure?.let { error ->
                        error.message?.trim()?.takeIf(String::isNotBlank)
                            ?: "Message could not be sent."
                    } ?: it.deliveryError,
                ) else it
            })
        }
        result.onFailure {
            // A switchboard has its own socket. Notification failures are reported
            // by send(), requestNotification() and the notification reader.
            if (signedInEmail.isNotEmpty()) usedBoard?.let { board -> discardSwitchboard(email, board) }
        }
        return result
    }

    private suspend fun sendOfflineMessage(email: String, message: ChatMessage) {
        val command = MsnpOfflineMessages.send(nextTransactionId(), email, message.text, message.nativeStyle)
        val transaction = checkNotNull(command.transactionId)
        circleDeliveries[transaction] = message.contactId to message.id
        try { send(command) } catch (error: Exception) {
            circleDeliveries.remove(transaction)
            throw error
        }
        // UUM has no success ACK. Preserve correlated server rejections, as with SDG.
        scope.launch {
            delay(NOTIFICATION_TRANSACTION_TIMEOUT_MILLIS)
            circleDeliveries.remove(transaction)
        }
    }

    override suspend fun sendTyping(contactId: String) {
        if (signedInEmail.isEmpty()) return
        val email = contactEmail(contactId)
        val id = email.lowercase()
        val currentContact = mutableContacts.value.firstOrNull { it.id == id }
        if (currentContact != null && currentContact.isForwardListContact && currentContact.presence == Presence.Offline) return
        val switchboard = switchboards[id]
        if (switchboard == null && !isGroup(id)) return
        if (isGroup(id) && mutableContacts.value.firstOrNull { it.id == id }?.presence?.isOnline != true) return
        if (mutableContacts.value.firstOrNull { it.id == id }?.isBlocked == true) return
        val now = System.currentTimeMillis()
        var shouldSend = false
        lastTypingSentAt.compute(id) { _, previous ->
            if (previous == null || now - previous >= TYPING_SEND_INTERVAL_MILLIS) {
                shouldSend = true
                now
            } else {
                previous
            }
        }
        if (!shouldSend) return
        try {
            if (isGroup(id)) {
                send(MsnpCircles.message(nextTransactionId(), email, signedInEmail, machineGuid, type = "Control"))
            } else switchboard?.sendTyping()
        } catch (_: Exception) {
            lastTypingSentAt.remove(id, now)
            switchboard?.let { discardSwitchboard(email, it) }
        }
    }

    override suspend fun sendNudge(contactId: String) {
        sendNudgeWithResult(contactId)
    }

    override suspend fun sendNudgeWithResult(contactId: String): Result<Unit> {
        var usedBoard: MsnpSwitchboardSession? = null
        return runCatching {
            if (signedInEmail.isEmpty()) throw MessageNotSubmittedException("The Messenger session is not connected.")
            val email = contactEmail(contactId)
            check(mutableContacts.value.firstOrNull { it.id == email.lowercase() }?.presence != Presence.Offline) {
                "Nudges cannot be sent to an offline contact."
            }
            checkGroupAvailable(email)
            check(mutableContacts.value.firstOrNull { it.id == email.lowercase() }?.isBlocked != true) {
                "Nudges cannot be sent to a blocked contact."
            }
            val target = contactForFeatureCheck(email)
            check(target != null && target.recipientFeatures(signedInEmail).nudges) {
                if (target?.isGroup == true) "All online group members must support nudges."
                else "This contact's client does not support nudges."
            }
            val reservation = nudgeLimiter.reserveSend(email)
            var succeeded = false
            try {
                if (isGroup(email)) {
                    send(MsnpCircles.message(nextTransactionId(), email, signedInEmail, machineGuid, type = "Nudge"))
                } else {
                    val board = switchboardForDelivery(email)
                    usedBoard = board
                    board.sendNudge()
                }
                succeeded = true
            } finally {
                nudgeLimiter.finishSend(reservation, succeeded)
            }
            appendMessage(
                ChatMessage(
                    id = messageIds.incrementAndGet(),
                    contactId = email.lowercase(),
                    author = MessageAuthor.System,
                    text = "You sent a nudge.",
                    timestampMillis = System.currentTimeMillis(),
                    isNudge = true,
                ),
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            if (error is NudgeCooldownException) return@onFailure
            if (signedInEmail.isNotEmpty()) {
                val email = runCatching { contactEmail(contactId) }.getOrDefault(contactId)
                usedBoard?.let { board -> discardSwitchboard(email, board) }
                appendDeliveryFailure(
                    contactId = email.lowercase(),
                    operation = "Nudge",
                    error = error,
                )
            }
        }
    }

    override suspend fun blockContact(contactId: String) = rosterMutationMutex.withLock {
        changeContactBlocking(contactId, blocked = true)
    }

    override suspend fun addContact(email: String, message: String) = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in before adding a contact." }
        val normalized = validateContactAddress(email, owner, mutableContacts.value)
        fun checkSession() {
            check(machineGuid == endpoint && signedInEmail == owner) { "This session ended while adding the contact." }
        }
        val guid = addAddressBookContact(addressBookServer, addressBookTicket, normalized, currentDisplayName, message)
        checkSession()
        inFlightContactAdds.add(normalized)
        try {
            // A removed entry may be absent from ABFindContactsPaged. Always restore its flag by the returned GUID.
            restoreAddressBookContact(addressBookServer, addressBookTicket, guid)
            checkSession()
            // WLM sends these as two incremental commands after ABContactAdd succeeds.
            for (list in listOf(Msnp18Protocol.ALLOW_LIST, Msnp18Protocol.FORWARD_LIST)) {
                checkSession()
                val response = requestNotification(Msnp18Protocol.addToContactList(nextTransactionId(), normalized, list))
                checkSession()
                if (response.verb != "ADL" || response.parameters.firstOrNull() != "OK") throw response.toProtocolError()
            }
            contactStorageIds[normalized] = guid
            deletedContactIds.remove(normalized)
            updateContact(normalized) { existing ->
                (existing ?: Contact(normalized, null, normalized, Presence.Offline))
                    .copy(isForwardListContact = true)
            }
            subscribedContacts = subscribedContacts + (normalized to mutableContacts.value.first { it.id == normalized })
        } catch (error: TimeoutCancellationException) {
            // A transaction timeout is a failed network operation, not a cancelled form.
            throw LiveMsnpException("The contact was saved, but the connection timed out. Reconnect to refresh your contacts.", error)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw LiveMsnpException("The contact was saved, but this session could not update it. Reconnect to refresh your contacts.", error)
        } finally {
            inFlightContactAdds.remove(normalized)
            // Recover a persisted SOAP add even if the current socket could not subscribe.
            if (machineGuid == endpoint && signedInEmail == owner) {
                addressBookRefreshRequests?.trySend(Unit)
                if (mutableContacts.value.firstOrNull { it.id == normalized }?.isForwardListContact == true) {
                    scope.launch { runCatching { refreshContactPicture(normalized) } }
                }
            }
        }
    }

    override suspend fun deleteContact(contactId: String, block: Boolean) = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        val ticket = addressBookTicket
        val host = addressBookServer
        check(owner.isNotBlank() && ticket.isNotBlank()) { "Sign in before deleting a contact." }
        val id = contactEmail(contactId).lowercase()
        val current = mutableContacts.value.firstOrNull { it.id == id }
        require(!id.equals(owner, true)) { "You cannot delete yourself as a contact." }
        require(current?.isGroup != true) { "Groups cannot be deleted with this action." }
        require(current?.isForwardListContact == true || id in deletedContactIds) { "This contact is no longer in your contacts." }
        fun checkSession() {
            check(machineGuid == endpoint && signedInEmail == owner) { "This session ended while deleting the contact." }
        }
        var appliedBlock = false
        try {
            if (block && current?.isBlocked != true) {
                if (current == null) updateContact(id) { Contact(id, null, id, Presence.Offline, isForwardListContact = false) }
                changeContactBlocking(id, blocked = true)
                checkSession()
                appliedBlock = true
            }
            if (id !in deletedContactIds || current?.isForwardListContact == true) {
                val guid = contactStorageIds[id] ?: throw LiveMsnpException("The contact identifier is unavailable. Reconnect and try again.")
                removeAddressBookContact(host, ticket, guid)
            }
            checkSession()
        } catch (error: TimeoutCancellationException) {
            throw LiveMsnpException("The connection timed out while deleting the contact. Reconnect and check your contacts before trying again.", error)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (appliedBlock) throw LiveMsnpException("The contact was blocked, but could not be deleted. Please try again.", error)
            throw error
        }
        // SOAP has persisted the deletion. Keep late presence and conversation events off the roster.
        deletedContactIds.add(id)
        updateContact(id) { it?.copy(isForwardListContact = false) }
        closeSwitchboards(id)
        typingJobs.remove(id)?.cancel()
        contactDisplayPictureJobs.remove(id)?.cancel()
        mutableTyping.update { it - id }
        mutableContacts.value.firstOrNull { it.id == id }?.let { subscribedContacts = subscribedContacts + (id to it) }
        try {
            val response = requestNotification(Msnp18Protocol.removeFromContactList(nextTransactionId(), id, Msnp18Protocol.FORWARD_LIST))
            checkSession()
            if (response.verb != "RML" || response.parameters.firstOrNull() != "OK") throw response.toProtocolError()
        } catch (error: TimeoutCancellationException) {
            throw LiveMsnpException("The contact was deleted, but the connection timed out. Reconnect to refresh your contacts.", error)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw LiveMsnpException("The contact was deleted, but this session could not update it. Reconnect to refresh your contacts.", error)
        } finally {
            if (machineGuid == endpoint && signedInEmail == owner) addressBookRefreshRequests?.trySend(Unit)
        }
    }

    override suspend fun unblockContact(contactId: String) = rosterMutationMutex.withLock {
        changeContactBlocking(contactId, blocked = false)
    }

    override suspend fun createGroup(name: String): String = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in before creating a group." }
        val normalized = validateGroupName(name)
        val guid = createAddressBookGroup(addressBookServer, addressBookTicket, normalized, owner)
        checkGroupSession(owner, endpoint)
        val id = "${guid.lowercase()}@live.com"
        val group = Contact(id, normalized, id, Presence.Offline, isGroup = true,
            members = listOf(GroupMember(owner, currentDisplayName, currentPresence, role = GroupMemberRole.Owner)))
        pendingRosterGroups[id] = group
        mutableContacts.update { it.filterNot { old -> old.id == id } + group }
        addressBookRefreshRequests?.trySend(Unit)
        id
    }

    override suspend fun inviteGroupMembers(groupId: String, emails: List<String>, message: String) = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in before inviting group members." }
        val group = mutableContacts.value.firstOrNull { it.id == groupId && it.isGroup }
            ?: error("This group is no longer available.")
        val members = fetchAddressBookGroupMembers(addressBookServer, addressBookTicket, group.email.substringBefore('@'))
        checkGroupSession(owner, endpoint)
        require(group.copy(members = members).canInviteGroupMembers(owner)) { "Only owners and administrators can invite group members." }
        // The service checks current pending state on every retry. A local sent-email cache
        // would prevent inviting someone again after they decline or leave the group.
        val invitees = validateGroupInvitees(emails, owner).filterNot { email -> members.any { it.email.equals(email, true) } }
        try {
            for (email in invitees) {
                checkGroupSession(owner, endpoint)
                inviteAddressBookGroupMember(addressBookServer, addressBookTicket, group.email.substringBefore('@'), email, message)
                checkGroupSession(owner, endpoint)
            }
        } finally {
            if (signedInEmail == owner && machineGuid == endpoint) addressBookRefreshRequests?.trySend(Unit)
        }
    }

    override suspend fun leaveGroup(groupId: String): Unit = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in before leaving a group." }
        val group = mutableContacts.value.firstOrNull { it.id == groupId && it.isGroup }
            ?: error("This group is no longer available.")
        // Check the current server membership, so a role change cannot bypass the owner guard.
        val members = fetchAddressBookGroupMembers(addressBookServer, addressBookTicket, group.email.substringBefore('@'))
        checkGroupSession(owner, endpoint)
        require(group.copy(members = members).canLeaveGroup(owner)) { "Group owners cannot leave their group." }
        val ownGuid = members.first { it.email.equals(owner, true) }.storageId
            ?: error("Your group member identifier is unavailable. Refresh and try again.")
        leaveAddressBookGroup(addressBookServer, addressBookTicket, group.email.substringBefore('@'), ownGuid)
        checkGroupSession(owner, endpoint)
        leftGroupIds += groupId
        pendingRosterGroups.remove(groupId)
        mutableContacts.update { it.filterNot { old -> old.id == groupId } }
        mutableTyping.update { it - groupId }
        typingJobs.remove(groupId)?.cancel()
        subscribedContacts = subscribedContacts - groupId
        addressBookRefreshRequests?.trySend(Unit)
    }

    override suspend fun refreshGroupInvitations() = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        val account = signedInIdentity ?: currentAccountIdentity()
        val sessionToken = currentSessionToken
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in to load group invitations." }
        val snapshot = fetchAddressBook(addressBookServer, addressBookTicket, owner)
        checkGroupSession(owner, endpoint)
        updateGroupInvitations(snapshot.groupInvitations, account, sessionToken)
    }

    override suspend fun respondToGroupInvitation(groupId: String, accept: Boolean): Unit = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        val account = signedInIdentity ?: currentAccountIdentity()
        val sessionToken = currentSessionToken
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in before responding to a group invitation." }
        val snapshot = fetchAddressBook(addressBookServer, addressBookTicket, owner)
        checkGroupSession(owner, endpoint)
        updateGroupInvitations(snapshot.groupInvitations, account, sessionToken)
        val invitation = mutableGroupInvitations.value.firstOrNull { it.id == groupId }
            ?: error("This group invitation has already been handled or withdrawn.")
        respondAddressBookGroupInvitation(addressBookServer, addressBookTicket, invitation.id.substringBefore('@'), accept)
        checkGroupSession(owner, endpoint)
        handledGroupInvitations += groupId
        mutableGroupInvitations.update { it.filterNot { old -> old.id == groupId } }
        if (accept) {
            val group = Contact(invitation.id, invitation.groupName, invitation.id, Presence.Offline, isGroup = true)
            pendingRosterGroups[group.id] = group
            mutableContacts.update { it.filterNot { old -> old.id == groupId } + group }
        }
        addressBookRefreshRequests?.trySend(Unit)
    }

    override suspend fun createCategory(name: String, memberIds: List<String>): String = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in before creating a category." }
        val normalized = validateCategoryName(name, mutableCategories.value)
        val guid = createAddressBookCategory(addressBookServer, addressBookTicket, normalized, false).lowercase()
        checkGroupSession(owner, endpoint)
        val created = ContactCategory(id = guid, name = normalized, serverGuid = guid)
        mutableCategories.update { list -> list.filterNot { it.id == guid } + created }
        val targetIds = memberIds.map(String::lowercase).distinct()
        targetIds.forEach { contactId ->
            syncSingleCategoryMembership(contactId, guid, add = true)
            checkGroupSession(owner, endpoint)
        }
        if (targetIds.isNotEmpty()) {
            val targetSet = targetIds.toSet()
            mutableContacts.update { list ->
                list.map { contact ->
                    if (contact.id.lowercase() in targetSet) {
                        contact.copy(categoryIds = (contact.categoryIds - OTHER_CONTACTS_CATEGORY_ID) + guid)
                    } else contact
                }
            }
        }
        addressBookRefreshRequests?.trySend(Unit)
        guid
    }

    override suspend fun renameCategory(categoryId: String, newName: String): Unit = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in before editing a category." }
        val existing = mutableCategories.value.firstOrNull { it.id == categoryId }
            ?: error("This category no longer exists.")
        require(existing.isEditable) { "This category cannot be edited." }
        val normalized = validateCategoryName(newName, mutableCategories.value, excludeCategoryId = categoryId)
        val serverGuid = existing.serverGuid ?: existing.id
        renameAddressBookCategory(addressBookServer, addressBookTicket, serverGuid, normalized)
        checkGroupSession(owner, endpoint)
        mutableCategories.update { list ->
            list.map { if (it.id == categoryId) it.copy(name = normalized) else it }
        }
        addressBookRefreshRequests?.trySend(Unit)
    }

    override suspend fun updateCategoryMembers(categoryId: String, memberIds: Set<String>): Unit = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in before updating a category." }
        val existing = mutableCategories.value.firstOrNull { it.id == categoryId }
            ?: error("This category no longer exists.")
        require(existing.isEditable) { "This category cannot be edited." }
        val targetSet = memberIds.map(String::lowercase).toSet()
        val currentContacts = mutableContacts.value
        val toAdd = currentContacts.filter { it.id.lowercase() in targetSet && categoryId !in it.categoryIds }
        val toRemove = currentContacts.filter { it.id.lowercase() !in targetSet && categoryId in it.categoryIds }
        toAdd.forEach { contact ->
            syncSingleCategoryMembership(contact.id, categoryId, add = true)
            checkGroupSession(owner, endpoint)
        }
        toRemove.forEach { contact ->
            syncSingleCategoryMembership(contact.id, categoryId, add = false)
            checkGroupSession(owner, endpoint)
        }
        mutableContacts.update { list ->
            list.map { contact ->
                val shouldContain = contact.id.lowercase() in targetSet
                val next = if (shouldContain) {
                    (contact.categoryIds - OTHER_CONTACTS_CATEGORY_ID) + categoryId
                } else {
                    contact.categoryIds - categoryId
                }
                if (next == contact.categoryIds) contact else contact.copy(categoryIds = next)
            }
        }
        addressBookRefreshRequests?.trySend(Unit)
    }

    override suspend fun deleteCategory(categoryId: String): Unit = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in before deleting a category." }
        val existing = mutableCategories.value.firstOrNull { it.id == categoryId }
            ?: error("This category no longer exists.")
        require(existing.isDeletable) { "This category cannot be deleted." }
        val serverGuid = existing.serverGuid ?: existing.id
        // Remove all contacts from the group before deleting it so the server never drops them from the forward list.
        mutableContacts.value.filter { categoryId in it.categoryIds }.forEach { contact ->
            val contactGuid = contactStorageIds[contact.id.lowercase()]
            if (contactGuid != null) {
                runCatching {
                    removeContactFromAddressBookCategory(addressBookServer, addressBookTicket, serverGuid, contactGuid)
                }
            }
            checkGroupSession(owner, endpoint)
        }
        deleteAddressBookCategory(addressBookServer, addressBookTicket, serverGuid)
        checkGroupSession(owner, endpoint)
        mutableCategories.update { list -> list.filterNot { it.id == categoryId } }
        mutableContacts.update { list ->
            list.map { contact ->
                if (categoryId in contact.categoryIds) {
                    contact.copy(categoryIds = contact.categoryIds - categoryId)
                } else contact
            }
        }
        updateLocalOverlay { current ->
            current.mapValues { (_, set) -> set - categoryId }.filterValues { it.isNotEmpty() }
        }
        addressBookRefreshRequests?.trySend(Unit)
    }

    override suspend fun setContactCategories(contactId: String, categoryIds: Set<String>): Unit = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in before updating categories." }
        val normalizedContactId = contactId.lowercase()
        val contact = mutableContacts.value.firstOrNull { it.id.equals(normalizedContactId, ignoreCase = true) }
            ?: error("This contact is no longer available.")
        val validCustomIds = mutableCategories.value.map(ContactCategory::id).toSet()
        val effective = categoryIds.filter {
            it == FAVORITES_CATEGORY_ID || it in validCustomIds
        }.toSet()
        val current = contact.categoryIds
        val toAdd = effective - current
        val toRemove = current - effective
        toAdd.forEach { catId ->
            syncSingleCategoryMembership(contact.id, catId, add = true)
            checkGroupSession(owner, endpoint)
        }
        toRemove.forEach { catId ->
            syncSingleCategoryMembership(contact.id, catId, add = false)
            checkGroupSession(owner, endpoint)
        }
        mutableContacts.update { list ->
            list.map { if (it.id.equals(contact.id, ignoreCase = true)) it.copy(categoryIds = effective) else it }
        }
        addressBookRefreshRequests?.trySend(Unit)
    }

    override suspend fun setContactFavorite(contactId: String, favorite: Boolean): Unit = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in before updating favorites." }
        val normalizedContactId = contactId.lowercase()
        val contact = mutableContacts.value.firstOrNull { it.id.equals(normalizedContactId, ignoreCase = true) }
            ?: error("This contact is no longer available.")
        val alreadyFavorite = FAVORITES_CATEGORY_ID in contact.categoryIds
        if (alreadyFavorite == favorite) return@withLock
        syncSingleCategoryMembership(contact.id, FAVORITES_CATEGORY_ID, add = favorite)
        checkGroupSession(owner, endpoint)
        mutableContacts.update { list ->
            list.map {
                if (!it.id.equals(contact.id, ignoreCase = true)) it
                else it.copy(
                    categoryIds = if (favorite) it.categoryIds + FAVORITES_CATEGORY_ID
                    else it.categoryIds - FAVORITES_CATEGORY_ID,
                )
            }
        }
        addressBookRefreshRequests?.trySend(Unit)
    }

    private suspend fun syncSingleCategoryMembership(contactId: String, categoryId: String, add: Boolean) {
        val normalizedContactId = contactId.lowercase()
        if (categoryId == OTHER_CONTACTS_CATEGORY_ID) return
        val contact = mutableContacts.value.firstOrNull { it.id.equals(normalizedContactId, ignoreCase = true) }
        val contactGuid = contactStorageIds[normalizedContactId]
        var syncedOnServer = false
        if (categoryId == FAVORITES_CATEGORY_ID) {
            // Always use MSN's existing server Favorites group when present; never create a duplicate "Favorites" group.
            val serverFavGuid = favoriteCategoryGuid
            if (contactGuid != null) {
                val result = runCatching {
                    if (serverFavGuid != null) {
                        if (add) {
                            addContactToAddressBookCategory(addressBookServer, addressBookTicket, serverFavGuid, contactGuid)
                        } else {
                            removeContactFromAddressBookCategory(addressBookServer, addressBookTicket, serverFavGuid, contactGuid)
                        }
                    } else {
                        setAddressBookContactFavorite(addressBookServer, addressBookTicket, contactGuid, add)
                    }
                }
                if (result.isSuccess) syncedOnServer = true
            }
        } else {
            val serverGroupGuid = mutableCategories.value.firstOrNull { it.id == categoryId }?.serverGuid ?: categoryId
            if (contactGuid != null) {
                val result = runCatching {
                    if (add) {
                        addContactToAddressBookCategory(addressBookServer, addressBookTicket, serverGroupGuid, contactGuid)
                    } else {
                        removeContactFromAddressBookCategory(addressBookServer, addressBookTicket, serverGroupGuid, contactGuid)
                    }
                }
                if (result.isSuccess) {
                    syncedOnServer = true
                } else if (contact?.isGroup != true) {
                    throw result.exceptionOrNull()!!
                }
            }
        }
        // Persist locally if the server could not store this membership (e.g. circles or Favorites without server group).
        updateLocalOverlay { current ->
            val existing = current[normalizedContactId].orEmpty()
            val updated = when {
                !add -> existing - categoryId
                !syncedOnServer || contact?.isGroup == true -> existing + categoryId
                else -> existing - categoryId
            }
            if (updated.isEmpty()) current - normalizedContactId else current + (normalizedContactId to updated)
        }
    }

    private fun updateLocalOverlay(transform: (Map<String, Set<String>>) -> Map<String, Set<String>>) {
        val updated = transform(localCategoryOverlay)
        localCategoryOverlay = updated
        if (signedInStorageAccount.isNotBlank()) {
            categoryMembershipOverlayStore.save(signedInStorageAccount, updated)
        }
    }

    private fun checkGroupSession(owner: String, endpoint: String) {
        check(signedInEmail == owner && machineGuid == endpoint) { "This session ended while updating the group." }
    }

    private fun currentAccountIdentity(): AccountIdentity? {
        val email = signedInEmail
        val serverConfig = activeServerConfig
        return if (email.isNotBlank() && serverConfig != null) {
            AccountIdentity.forServer(email, serverConfig, useMockServer = false)
        } else null
    }

    private fun updateContactRequests(
        requests: List<ContactRequest>,
        account: AccountIdentity?,
        sessionToken: Any?,
    ) {
        if (sessionToken == null || currentSessionToken !== sessionToken) return
        mutableContactRequests.value = requests
        if (account != null && currentSessionToken === sessionToken) {
            mutableAuthoritativeContactRequests.value = AuthoritativeRequestSnapshot(
                items = requests,
                revision = authoritativeSnapshotSequence.incrementAndGet(),
                account = account,
                sessionToken = sessionToken,
            )
        }
    }

    private fun updateGroupInvitations(
        invitations: List<GroupInvitation>,
        account: AccountIdentity?,
        sessionToken: Any?,
    ) {
        if (sessionToken == null || currentSessionToken !== sessionToken) return
        handledGroupInvitations.retainAll(invitations.map(GroupInvitation::id).toSet())
        val active = invitations.filterNot { it.id in handledGroupInvitations }
        mutableGroupInvitations.value = active
        if (account != null && currentSessionToken === sessionToken) {
            mutableAuthoritativeGroupInvitations.value = AuthoritativeRequestSnapshot(
                items = active,
                revision = authoritativeSnapshotSequence.incrementAndGet(),
                account = account,
                sessionToken = sessionToken,
            )
        }
    }

    override suspend fun refreshContactRequests() = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        val account = signedInIdentity ?: currentAccountIdentity()
        val sessionToken = currentSessionToken
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in to load contact requests." }
        val memberships = fetchMessengerMemberships(addressBookServer, addressBookTicket, owner)
        check(machineGuid == endpoint && signedInEmail == owner) { "This session ended while loading requests." }
        updateContactRequests(memberships.requests, account, sessionToken)
    }

    override suspend fun refreshBlockedContacts() = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        val account = signedInIdentity ?: currentAccountIdentity()
        val sessionToken = currentSessionToken
        check(owner.isNotBlank() && addressBookTicket.isNotBlank()) { "Sign in to load blocked contacts." }
        val memberships = fetchMessengerMemberships(addressBookServer, addressBookTicket, owner)
        check(machineGuid == endpoint && signedInEmail == owner) { "This session ended while loading blocked contacts." }
        mutableContacts.update { contacts ->
            mergeBlockedContactUpdate(contacts, memberships.blockedContacts).map { it.withGroupPresence(owner) }
        }
        updateContactRequests(memberships.requests, account, sessionToken)
        mutableContacts.value.filter(Contact::isBlocked).forEach { contact ->
            closeSwitchboards(contact.id)
            typingJobs.remove(contact.id)?.cancel()
            contactDisplayPictureJobs.remove(contact.id)?.cancel()
        }
        val blockedIds = memberships.blockedContacts.map(Contact::id).toSet()
        mutableTyping.update { it - blockedIds }
    }

    override suspend fun respondToContactRequest(requestId: String, accept: Boolean, block: Boolean): Unit = rosterMutationMutex.withLock {
        val owner = signedInEmail
        val endpoint = machineGuid
        val account = signedInIdentity ?: currentAccountIdentity()
        val sessionToken = currentSessionToken
        val host = addressBookServer
        val ticket = addressBookTicket
        check(owner.isNotBlank() && ticket.isNotBlank()) { "Sign in before responding to a contact request." }
        require(!accept || !block) { "An accepted contact cannot be blocked." }
        fun checkSession() {
            check(machineGuid == endpoint && signedInEmail == owner) { "This session ended while responding to the request." }
        }
        // Another signed-in client may already have answered or the sender may have withdrawn it.
        val memberships = fetchMessengerMemberships(host, ticket, owner)
        checkSession()
        updateContactRequests(memberships.requests, account, sessionToken)
        val request = memberships.requests.firstOrNull { it.id == requestId.lowercase() }
            ?: throw LiveMsnpException("This contact request has already been handled or withdrawn.")
        val email = request.id
        require(email != owner.lowercase()) { "You cannot respond to a request from yourself." }
        suspend fun membership(role: String, remove: Boolean = false, id: String? = null) {
            checkSession()
            changeMembership(host, ticket, email, role, remove, id)
            checkSession()
        }
        suspend fun publish(list: Int, remove: Boolean = false) {
            checkSession()
            val response = requestNotification(if (remove)
                Msnp18Protocol.removeFromContactList(nextTransactionId(), email, list)
            else Msnp18Protocol.addToContactList(nextTransactionId(), email, list))
            checkSession()
            if (response.verb != (if (remove) "RML" else "ADL") || response.parameters.firstOrNull() != "OK")
                throw response.toProtocolError()
        }
        if (accept) inFlightContactAdds.add(email)
        try {
            if (accept) {
                val existing = mutableContacts.value.firstOrNull { it.id == email && it.isForwardListContact }
                val guid = existing?.let { contactStorageIds[email] }
                    ?: acceptAddressBookContact(host, ticket, email, currentDisplayName)
                checkSession()
                restoreAddressBookContact(host, ticket, guid)
                checkSession()
                contactStorageIds[email] = guid
                membership("Allow")
                publish(Msnp18Protocol.ALLOW_LIST)
                publish(Msnp18Protocol.FORWARD_LIST)
                deletedContactIds.remove(email)
                updateContact(email) { old ->
                    (old ?: Contact(email, request.displayName, email, Presence.Offline))
                        .copy(isForwardListContact = true, isBlocked = false)
                }
            } else if (block) {
                membership("Allow", remove = true)
                membership("Block")
                publish(Msnp18Protocol.ALLOW_LIST, remove = true)
                publish(Msnp18Protocol.BLOCK_LIST)
                updateContact(email) { old ->
                    (old ?: Contact(email, request.displayName, email, Presence.Offline, isForwardListContact = false))
                        .copy(isBlocked = true)
                }
            }
            membership("Reverse")
            // Clear Pending last: failed saves remain answerable instead of losing the invitation.
            membership("Pending", remove = true, id = request.membershipId)
            mutableContactRequests.update { it.filterNot { item -> item.id == email } }
            mutableContacts.value.firstOrNull { it.id == email }?.let {
                subscribedContacts = subscribedContacts + (email to it)
            }
        } catch (error: TimeoutCancellationException) {
            throw LiveMsnpException("The connection timed out while responding. Refresh requests before trying again.", error)
        } catch (error: CancellationException) { throw error }
        finally {
            inFlightContactAdds.remove(email)
            if (machineGuid == endpoint && signedInEmail == owner) {
                addressBookRefreshRequests?.trySend(Unit)
                if (accept && mutableContacts.value.firstOrNull { it.id == email }?.isForwardListContact == true) {
                    scope.launch { runCatching { refreshContactPicture(email) } }
                }
            }
        }
    }

    private suspend fun changeContactBlocking(contactId: String, blocked: Boolean) {
        if (signedInEmail.isEmpty()) return
        val owner = signedInEmail
        val endpoint = machineGuid
        val email = contactEmail(contactId)
        val id = email.lowercase()
        val current = mutableContacts.value.firstOrNull { it.id == id }
        if (current == null && (!blocked || isGroup(id))) return
        if (current?.isBlocked == blocked) return

        if (current?.isGroup == true) {
            check(circleAuthenticated) { "Sign in before changing group blocking." }
            val response = requestNotification(
                MsnpCircles.changeBlocking(nextTransactionId(), current, blocked),
            )
            check(machineGuid == endpoint && signedInEmail == owner) { "This session ended while changing the contact." }
            if (response.verb != "ADL" || response.parameters.firstOrNull() != "OK") throw response.toProtocolError()
            if (blocked) {
                typingJobs.remove(id)?.cancel()
                mutableTyping.update { it - id }
                circleSegments.discardGroup(id)
            }
            updateContact(email) { group -> group?.copy(
                isBlocked = blocked,
                unreadCount = if (blocked) 0 else group.unreadCount,
                isMarkedUnread = !blocked && group.isMarkedUnread,
            ) }
            mutableContacts.value.firstOrNull { it.id == id }?.let {
                subscribedContacts = subscribedContacts + (id to it)
            }
            return
        }

        val commands = if (blocked) {
            listOf(
                Msnp18Protocol.removeFromContactList(
                    nextTransactionId(),
                    email,
                    Msnp18Protocol.ALLOW_LIST,
                ),
                Msnp18Protocol.addToContactList(
                    nextTransactionId(),
                    email,
                    Msnp18Protocol.BLOCK_LIST,
                ),
            )
        } else {
            listOf(
                Msnp18Protocol.removeFromContactList(
                    nextTransactionId(),
                    email,
                    Msnp18Protocol.BLOCK_LIST,
                ),
                Msnp18Protocol.addToContactList(
                    nextTransactionId(),
                    email,
                    Msnp18Protocol.ALLOW_LIST,
                ),
            )
        }
        commands.forEach { command ->
            val response = requestNotification(command)
            check(machineGuid == endpoint && signedInEmail == owner) { "This session ended while changing the contact." }
            if (response.verb.firstOrNull()?.isDigit() == true) throw response.toProtocolError()
            if (response.verb != command.verb ||
                !response.parameters.firstOrNull().equals("OK", ignoreCase = true)
            ) {
                throw LiveMsnpException("The notification server rejected the contact-list change.")
            }
        }
        if (blocked) {
            closeSwitchboards(id)
            typingJobs.remove(id)?.cancel()
            mutableTyping.value = mutableTyping.value - id
        }
        updateContact(email) { contact ->
            (contact ?: Contact(id, null, email, Presence.Offline, isForwardListContact = false)).copy(
                presence = if (blocked) Presence.Offline else contact?.presence ?: Presence.Offline,
                unreadCount = if (blocked) 0 else contact?.unreadCount ?: 0,
                isMarkedUnread = !blocked && contact?.isMarkedUnread == true,
                isBlocked = blocked,
                clientCapabilities = if (blocked) 0L else contact?.clientCapabilities ?: 0L,
                extendedCapabilities = if (blocked) 0L else contact?.extendedCapabilities ?: 0L,
            )
        }
    }

    override fun markRead(contactId: String) {
        mutableContacts.update { contacts ->
            contacts.map { contact ->
                if (contact.id == contactId) contact.copy(unreadCount = 0, isMarkedUnread = false) else contact
            }
        }
    }

    override fun markUnread(contactId: String) {
        mutableContacts.update { contacts ->
            contacts.map { contact ->
                if (contact.id == contactId) {
                    contact.copy(isMarkedUnread = true)
                } else contact
            }
        }
    }

    override fun clearMessages(contactId: String) {
        winkStore?.clearReceived(signedInStorageAccount, contactId)
        mutableMessages.update { it - contactId }
        markRead(contactId)
    }

    override fun clearMessages() {
        winkStore?.clearReceived(signedInStorageAccount)
        mutableMessages.value = emptyMap()
        mutableContacts.update { contacts -> contacts.map { it.copy(unreadCount = 0, isMarkedUnread = false) } }
    }

    override fun setAppInForeground(isForeground: Boolean) {
        appInForeground = isForeground
        if (isForeground) {
            startContactTilePolling()
        } else {
            contactTilePollJob?.cancel()
            contactTilePollJob = null
        }
    }

    override fun close() {
        resetConnection(
            sendLogout = signedInEmail.isNotEmpty() && !notificationConnection.lossReported.get(),
        )
    }

    override suspend fun logOutSession(sessionId: String) {
        val connection = notificationConnection
        val sessionEndpoint = machineGuid
        val normalizedId = sessionId.lowercase()
        val selectedSession = mutableSessions.value.firstOrNull { it.id.equals(sessionId, ignoreCase = true) } ?: return
        require(!selectedSession.isCurrent) { "Use local logout to end the current session." }
        retirementAttemptedEndpoints.add(normalizedId)
        val logoutMutex = connection.sessionLogoutMutexes.computeIfAbsent(normalizedId) { Mutex() }
        logoutMutex.withLock {
            val session = synchronized(localEndpointLock) {
                check(
                    connection === notificationConnection &&
                        machineGuid == sessionEndpoint &&
                        signedInEmail.isNotEmpty() &&
                        !connection.lossReported.get(),
                ) { "This session has already ended." }
                val liveSession = mutableSessions.value.firstOrNull { it.id.equals(sessionId, ignoreCase = true) }
                val latestNonEmpty = connection.nonEmptyReportedRemoteIds.value
                if (
                    liveSession == null &&
                    normalizedId in connection.confirmedRetiredEndpoints &&
                    latestNonEmpty != null &&
                    normalizedId !in latestNonEmpty
                ) {
                    null
                } else {
                    liveSession ?: selectedSession
                }
            } ?: return
            require(!session.isCurrent) { "Use local logout to end the current session." }
            val response = requestNotification(
                command = Msnp18Protocol.logOutSession(nextTransactionId(), signedInEmail, session.id),
                connection = connection,
            )
            if (response.verb == "217") {
                throw LiveMsnpException(
                    "The server could not deliver remote sign-out (MSNP 217). " +
                        "If all sessions appear offline, change your status to Online and try again.",
                )
            }
            if (response.verb != "UUN" || response.parameters.firstOrNull() != "OK") {
                throw response.toProtocolError()
            }
            val ended = withTimeoutOrNull(10_000) {
                mutableSessions.first { list -> list.none { it.id.equals(session.id, ignoreCase = true) } }
            }
            check(
                connection === notificationConnection &&
                    machineGuid == sessionEndpoint &&
                    signedInEmail.isNotEmpty() &&
                    !connection.lossReported.get(),
            ) { "This session has already ended." }
            check(ended != null) { "${session.deviceName} did not confirm logout. Please try again." }
        }
    }

    override suspend fun logOutOtherSessions() {
        val publication = checkNotNull(accountSessionsReceived) { "This session has already ended." }
        check(withTimeoutOrNull(10_000) { publication.await(); true } == true) {
            "The server did not provide the active sessions. Please try again."
        }
        for (session in mutableSessions.value.filterNot(AccountSession::isCurrent)) {
            logOutSession(session.id)
        }
    }

    override fun startOfflineMessageDelivery(persist: suspend (ChatMessage) -> Boolean) {
        offlineReceiverJob?.cancel()
        val requests = offlineRefreshRequests ?: return
        val host = offlineServer
        val ticket = offlineTicket
        val owner = signedInEmail
        val signedInAt = signedInAtMillis
        if (ticket.isBlank()) return
        offlineReceiverJob = scope.launch {
            val published = mutableSetOf<String>()
            for (request in requests) {
                var announcedOfflineMessages = false
                var retry = true
                while (isActive && retry) {
                    retry = false
                    try {
                        val metadata = offlineMessageService.metadata(host, ticket)
                        debugOfflineMessages("Retrieved metadata for ${metadata.size} queued messages")
                        for (entry in metadata) {
                            if (!isActive || signedInEmail != owner || offlineRefreshRequests !== requests) return@launch
                            var stage = "download"
                            try {
                                val message = MsnpOfflineMessages.parseMessage(
                                    offlineMessageService.message(host, ticket, entry.id), entry,
                                )
                                if (!isActive || offlineRefreshRequests !== requests) return@launch
                                // A failed disk write must leave the server copy available for retry.
                                stage = "storage"
                                val isNew = persist(message)
                                if (!isActive || offlineRefreshRequests !== requests) return@launch
                                if (published.add(entry.id.lowercase(java.util.Locale.ROOT))) {
                                    appendMessage(message)
                                    updateContact(entry.sender) { contact -> contact ?: Contact(
                                        entry.sender, null, entry.sender, Presence.Offline,
                                        isForwardListContact = false,
                                    ) }
                                    if (isNew && mutableContacts.value.firstOrNull { it.id == entry.sender }?.isBlocked != true) {
                                        incrementUnread(entry.sender)
                                        // Invisible sessions also receive live messages through this queue.
                                        // Server timestamps have second precision; only announce older messages.
                                        val receivedWhileSignedOut = message.timestampMillis / 1000 < signedInAt / 1000
                                        if (receivedWhileSignedOut && !announcedOfflineMessages) {
                                            mutableEvents.emit(MessengerEvent.OfflineMessagesReceived)
                                            announcedOfflineMessages = true
                                        }
                                        val account = signedInIdentity
                                        val token = currentSessionToken
                                        if (account != null) {
                                            mutableEvents.emit(
                                                MessengerEvent.IncomingMessage(
                                                    entry.sender,
                                                    message.id,
                                                    isOffline = true,
                                                    account = account,
                                                    sessionToken = token,
                                                ),
                                            )
                                        }
                                    }
                                }
                                stage = "acknowledgement"
                                offlineMessageService.delete(host, ticket, entry.id)
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                debugOfflineMessages("Message $stage failed (${error.javaClass.simpleName}); retrying")
                                retry = true
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        debugOfflineMessages("Metadata retrieval failed (${error.javaClass.simpleName}); retrying")
                        retry = true
                    }
                    if (retry) delay(offlineRetryDelayMillis)
                }
            }
        }
        requests.trySend(Unit)
    }

    private fun debugOfflineMessages(message: String) {
        // Diagnostic counts/stages only: never log credentials, sender identities, or message text.
        if (BuildConfig.DEBUG) runCatching { Log.i("MsnpOffline", message) }
    }

    private suspend fun negotiate(
        config: ServerConfig,
        email: String,
        connection: NotificationConnection,
    ): SsoChallenge {
        var host = config.mainServer
        var port = config.mainPort
        repeat(MAX_NOTIFICATION_REDIRECTS) {
            sendMutex.withLock {
                check(connection === notificationConnection && !connection.lossReported.get()) {
                    "The notification server disconnected."
                }
                notificationServerHost = host
                transport.connect(host, port)
            }

            val versionTransaction = nextTransactionId()
            send(Msnp18Protocol.version(versionTransaction), connection)
            val version = awaitTransaction(versionTransaction, setOf("VER"))
            if (Msnp18Protocol.VERSION !in version.parameters) {
                throw LiveMsnpException("The selected server does not support MSNP18.")
            }

            val clientVersionTransaction = nextTransactionId()
            send(Msnp18Protocol.clientVersion(clientVersionTransaction, email), connection)
            awaitTransaction(clientVersionTransaction, setOf("CVR"))

            val signInTransaction = nextTransactionId()
            send(Msnp18Protocol.beginSso(signInTransaction, email), connection)
            val response = awaitTransaction(signInTransaction, setOf("USR", "XFR"))
            if (response.verb == "XFR") {
                if (!response.parameters.firstOrNull().equals("NS", ignoreCase = true)) {
                    throw LiveMsnpException("The community server returned an unsupported redirect.")
                }
                val endpoint = response.parameters.getOrNull(1)
                    ?: throw LiveMsnpException("The community server returned an invalid redirect.")
                val redirected = endpoint.parseNotificationEndpoint(config.mainPort)
                host = redirected.first
                port = redirected.second
                sendMutex.withLock {
                    if (connection === notificationConnection) {
                        transport.close()
                    }
                }
                return@repeat
            }

            if (!response.parameters.getOrNull(0).equals("SSO", ignoreCase = true) ||
                !response.parameters.getOrNull(1).equals("S", ignoreCase = true)
            ) {
                throw LiveMsnpException("The community server returned an invalid SSO challenge.")
            }
            return SsoChallenge(
                policy = response.parameters.getOrNull(2)
                    ?: throw LiveMsnpException("The SSO policy was missing."),
                nonce = response.parameters.getOrNull(3)
                    ?: throw LiveMsnpException("The SSO nonce was missing."),
            )
        }
        throw LiveMsnpException("The community server redirected too many times.")
    }

    private suspend fun awaitTransaction(
        transactionId: Int,
        expectedVerbs: Set<String>,
    ): MsnpCommand {
        while (true) {
            val command = transport.receive()
            if (command.verb == "CHL" && command.transactionId != transactionId) {
                handleChallenge(command)
                continue
            }
            if (command.transactionId != transactionId) continue
            if (command.verb.firstOrNull()?.isDigit() == true) {
                throw command.toProtocolError()
            }
            if (command.verb in expectedVerbs) return command
        }
    }

    private fun startReceiver() {
        receiverJob?.cancel()
        val connection = notificationConnection
        val sessionEndpoint = machineGuid
        receiverJob = scope.launch {
            while (isActive && signedInEmail.isNotEmpty() && machineGuid == sessionEndpoint) {
                val command = try {
                    transport.receive()
                } catch (error: Exception) {
                    if (isActive && machineGuid == sessionEndpoint) reportConnectionLoss(connection, error, force = true)
                    break
                }
                if (!isActive || machineGuid != sessionEndpoint) break
                val waiter = command.transactionId
                    ?.let(connection.transactions::remove)
                if (waiter != null) {
                    waiter.complete(command)
                    continue
                }
                handleIncoming(command, connection)
            }
            if (isActive && machineGuid == sessionEndpoint) {
                connection.transactions.values.forEach {
                    it.completeExceptionally(
                        IllegalStateException("The notification server disconnected."),
                    )
                }
                connection.transactions.clear()
            }
        }
    }

    private fun startAddressBookRefresh(
        requests: Channel<Unit>,
        host: String,
        ticket: String,
        email: String,
        endpoint: String,
        account: AccountIdentity,
        sessionToken: Any,
    ) {
        subscribedContacts = mutableContacts.value.associateBy(Contact::id)
        addressBookRefreshJob = scope.launch {
            for (request in requests) {
                // Coalesce a burst of NOT/ADL/RML events without polling the address book.
                delay(200)
                while (requests.tryReceive().isSuccess) { /* drain the current burst */ }
                for (attempt in 0..2) {
                    try {
                        rosterMutationMutex.withLock {
                            val currentAddressBookHost = addressBookServer.ifBlank { host }
                            var snapshot = fetchAddressBook(currentAddressBookHost, ticket, email)
                            if (machineGuid != endpoint || signedInEmail != email || currentSessionToken !== sessionToken) return@launch
                            leftGroupIds.retainAll(snapshot.contacts.filter(Contact::isGroup).map(Contact::id).toSet())
                            snapshot = snapshot.copy(contacts = snapshot.contacts.filterNot { it.id in leftGroupIds })
                            snapshot.contacts.filter(Contact::isGroup).forEach { pendingRosterGroups.remove(it.id) }
                            val supplemental = pendingRosterGroups.values.toList().mapNotNull { group ->
                                val members = fetchAddressBookGroupMembers(currentAddressBookHost, ticket, group.email.substringBefore('@'))
                                checkGroupSession(email, endpoint)
                                if (members.none { !it.isPending && it.email.equals(email, true) }) {
                                    pendingRosterGroups.remove(group.id)
                                    null
                                } else group.copy(members = members)
                            }
                            snapshot = snapshot.copy(contacts = snapshot.contacts + supplemental)
                            val previousIds = mutableContacts.value.map(Contact::id).toSet()
                            snapshot.contacts.flatMap(Contact::members).forEach { member ->
                                member.storageId?.let { contactStorageIds[member.email.lowercase()] = it }
                            }
                            contactStorageIds.putAll(snapshot.contactStorageIds)
                            deletedContactIds.removeAll(snapshot.contacts.filter { it.isForwardListContact && !it.isGroup }.map(Contact::id).toSet())
                            if (snapshot.favoriteCategoryGuid != null) {
                                favoriteCategoryGuid = snapshot.favoriteCategoryGuid
                            }
                            mutableCategories.value = snapshot.categories
                            val validCatIds = snapshot.categories.map(ContactCategory::id).toSet()
                            val snapshotWithOverlay = snapshot.copy(
                                contacts = snapshot.contacts.map { contact ->
                                    val overlay = localCategoryOverlay[contact.id].orEmpty().filter {
                                        it == FAVORITES_CATEGORY_ID || it in validCatIds
                                    }.toSet()
                                    if (overlay.isEmpty()) contact else contact.copy(categoryIds = contact.categoryIds + overlay)
                                },
                            )
                            mutableContacts.update { mergeAddressBookUpdate(it, snapshotWithOverlay, email) }
                            if (!snapshot.failedBlockedLookup) updateContactRequests(snapshot.contactRequests, account, sessionToken)
                            updateGroupInvitations(snapshot.groupInvitations, account, sessionToken)
                            val refreshed = mutableContacts.value
                            val updatedIds = refreshed.map(Contact::id).toSet()
                            (previousIds - updatedIds).forEach { id ->
                                closeSwitchboards(id)
                                typingJobs.remove(id)?.cancel()
                                mutableTyping.update { it - id }
                            }
                            val changed = refreshed.filter {
                                val old = subscribedContacts[it.id]
                                (it.isForwardListContact || it.isBlocked) &&
                                    mutableContactRequests.value.none { request -> request.id == it.id } &&
                                    (old == null || old.isBlocked != it.isBlocked || old.isForwardListContact != it.isForwardListContact)
                            }
                            val circles = changed.filter(Contact::isGroup)
                            if (circles.isNotEmpty() && !circleAuthenticated) {
                                val response = requestNotification(MsnpCircles.authenticate(nextTransactionId(),
                                    checkNotNull(snapshot.circleTicket) { "The group authentication ticket is missing." }))
                                check(response.verb == "USR" && response.parameters.firstOrNull() == "OK")
                                circleAuthenticated = true
                            }
                            circles.chunked(MAX_CONTACTS_PER_ADL).forEach { batch ->
                                val response = requestNotification(MsnpCircles.subscribe(nextTransactionId(), batch))
                                check(response.verb == "ADL" && response.parameters.firstOrNull() == "OK")
                            }
                            changed.filterNot(Contact::isGroup).chunked(MAX_CONTACTS_PER_ADL).forEach { batch ->
                                val response = requestNotification(Msnp18Protocol.initialContactMemberships(nextTransactionId(),
                                    batch.map { it.email to ((if (it.isForwardListContact) 1 else 0) or (if (it.isBlocked) 4 else 2)) }))
                                check(response.verb == "ADL" && response.parameters.firstOrNull() == "OK")
                            }
                            subscribedContacts = refreshed.associateBy(Contact::id)
                            check(!snapshot.failedBlockedLookup && snapshot.failedMemberLookups.isEmpty()) {
                                "Some address-book details could not be refreshed."
                            }
                        }
                        break
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (attempt < 2) delay(1_000L * (attempt + 1))
                    }
                }
            }
        }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && signedInEmail.isNotEmpty()) {
                delay(NOTIFICATION_HEARTBEAT_MILLIS)
                runCatching { send(Msnp18Protocol.ping()) }.getOrElse { break }
            }
        }
    }

    private suspend fun handleIncoming(command: MsnpCommand, connection: NotificationConnection) {
        if (command.verb.firstOrNull()?.isDigit() == true) {
            val delivery = command.transactionId?.let(circleDeliveries::remove)
            if (delivery != null) mutableMessages.update { conversations ->
                val messages = conversations[delivery.first] ?: return@update conversations
                conversations + (delivery.first to messages.map { message ->
                    if (message.id == delivery.second) message.copy(isSending = false,
                        deliveryError = command.toProtocolError().message) else message
                })
            }
            return
        }
        if (handleCirclePresence(command)) return
        when (command.verb) {
            "UBN" -> {
                if (remoteLogoutRequest(command, signedInEmail, machineGuid)) {
                    endRemoteSession("You were logged out from another session.")
                }
            }
            "OUT" -> if (command.parameters.firstOrNull() == "SSD") {
                reportConnectionLoss(connection, LiveMsnpException("The server is restarting."), force = true)
            } else {
                endRemoteSession("The server ended this session. Please sign in again.")
            }
            "NOT" -> if (command.payload?.let(::isAddressBookNotification) == true) {
                if (isRoamingProfileEnabled()) notifyOwnDisplayPictureChanged()
                addressBookRefreshRequests?.trySend(Unit)
                // Escargot publishes before its one-second membership database flush. A bounded
                // follow-up catches newly invited/created groups omitted by the first snapshot.
                addressBookFollowupJob?.cancel()
                val endpoint = machineGuid
                addressBookFollowupJob = scope.launch {
                    delay(1_500)
                    if (machineGuid == endpoint) addressBookRefreshRequests?.trySend(Unit)
                }
            }
            "ADL", "RML" -> if (command.payload != null) addressBookRefreshRequests?.trySend(Unit)
            "SDG" -> receiveCircleMessage(command)
            "NFY" -> receiveCirclePublication(command)
            "ILN", "NLN" -> updateContactPresence(command)
            "FLN" -> setContactOffline(command.parameters.firstOrNull())
            "UBX" -> updateContactPersonalMessage(command, connection)
            "MSG" -> if (command.isInitialDataNotification()) {
                if (initialPresenceSync) {
                    // Contacts absent from the completed presence burst are now known offline.
                    knownContactPresences.clear()
                    knownContactPresences.putAll(mutableContacts.value.associate { it.id to it.presence })
                    initialPresenceSync = false
                }
                initialContactPictureRefreshSignal?.complete(Unit)
                offlineRefreshRequests?.trySend(Unit)
            } else if (command.payload?.let(MsnpOfflineMessages::notification) != null) {
                offlineRefreshRequests?.trySend(Unit)
            }
            "RNG" -> scope.launch { acceptIncomingSwitchboard(command) }
            "CHL" -> handleChallenge(command, connection)
        }
    }

    private suspend fun handleChallenge(command: MsnpCommand, connection: NotificationConnection = notificationConnection) {
        val challenge = command.parameters.firstOrNull()?.takeIf(String::isNotBlank) ?: return
        try {
            send(Msnp18Protocol.challengeResponse(nextTransactionId(), challenge), connection)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (signedInEmail.isBlank()) throw error
            reportConnectionLoss(connection, error, force = true)
        }
    }

    private fun isGroup(id: String): Boolean = mutableContacts.value.any { it.id == id.lowercase() && it.isGroup }

    private suspend fun sendCircleMessages(message: ChatMessage, commands: List<MsnpCommand>) {
        for (command in commands) {
            val transaction = checkNotNull(command.transactionId)
            circleDeliveries[transaction] = message.contactId to message.id
            try {
                send(command)
            } catch (error: Exception) {
                circleDeliveries.remove(transaction)
                throw error
            }
            scope.launch {
                delay(NOTIFICATION_TRANSACTION_TIMEOUT_MILLIS)
                circleDeliveries.remove(transaction)
            }
        }
    }

    private fun checkGroupAvailable(id: String) {
        val contact = mutableContacts.value.firstOrNull { it.id == id.lowercase() }
        if (contact?.isGroup == true) check(contact.presence.isOnline && !contact.isBlocked) {
            "${contact.displayName} is currently offline. You can send a message when more group members are online."
        }
        // A removed circle must never fall through to a private switchboard.
        if (id.startsWith("00000000-0000-0000-0009-")) check(contact?.isGroup == true) {
            "You are no longer a member of this group."
        }
    }

    private fun receiveCircleMessage(command: MsnpCommand) {
        val rawEnvelope = parseCircleEnvelope(command.payload ?: return) ?: return
        val id = rawEnvelope.groupId ?: return
        val group = mutableContacts.value.firstOrNull { it.id == id && it.isGroup } ?: return
        if (group.isBlocked) return
        val envelope = circleSegments.accept(rawEnvelope) ?: return
        val sender = envelope.senderEmail ?: return
        val mine = sender.equals(signedInEmail, true)
        val senderEndpoint = normalizeEndpointId(envelope.routing["from"].orEmpty().substringAfter(";epid=", ""))
        if (mine && senderEndpoint != null && senderEndpoint == normalizeEndpointId(machineGuid)) return
        val type = envelope.headers["message-type"]
        if (type == "Control" && envelope.headers["message-subtype"] == "Typing") {
            if (mine) return
            mutableTyping.update { it + (id to true) }
            typingJobs.remove(id)?.cancel()
            typingJobs[id] = scope.launch {
                delay(TYPING_DISPLAY_MILLIS)
                mutableTyping.update { it + (id to false) }
            }
            return
        }
        val contentType = envelope.headers["content-type"].orEmpty().substringBefore(';').trim()
        if (type.equals("Wink", true) || contentType.equals(Msnp18Protocol.NUDGE_CONTENT_TYPE, true)) {
            val offer = parseSwitchboardMime(
                "Content-Type: ${Msnp18Protocol.NUDGE_CONTENT_TYPE}\r\n\r\n".toByteArray() + envelope.body,
            ) as? SwitchboardMimeMessage.WinkOffer ?: return
            if (!offer.metadata.creator.equals(sender, true) || group.joinedMembers.none { it.email.equals(sender, true) }) return
            receiveCircleWink(group, sender, offer.metadata)
            return
        }
        val isInk = type.equals("Ink", ignoreCase = true) ||
            contentType.equals(Msnp18Protocol.INK_ISF_CONTENT_TYPE, ignoreCase = true) ||
            contentType.equals(Msnp18Protocol.INK_GIF_CONTENT_TYPE, ignoreCase = true)
        if (type != "Text" && type != "Nudge" && !isInk) return
        val inkDrawing = if (isInk) {
            MsnInkCodec.decodeMimeBody(contentType, envelope.body) ?: return
        } else {
            null
        }
        val senderName = group.members.firstOrNull { it.email == sender }?.displayName
            ?: mutableContacts.value.firstOrNull { it.email.equals(sender, true) }?.displayName ?: sender
        val nudge = type == "Nudge"
        val allowNudgeAlert = nudge && !mine && nudgeLimiter.allowReceivedAlert(id, sender)
        if (nudge && mine) nudgeLimiter.observeOwnNudge(id)
        val message = ChatMessage(
            id = messageIds.incrementAndGet(), contactId = id,
            author = if (nudge) MessageAuthor.System else if (mine) MessageAuthor.Me else MessageAuthor.Contact,
            text = when {
                nudge -> if (mine) "You sent a nudge." else "$senderName sent a nudge!"
                isInk -> "Handwriting"
                else -> String(envelope.body, StandardCharsets.UTF_8)
            },
            timestampMillis = System.currentTimeMillis(), isNudge = nudge,
            senderEmail = sender, senderName = senderName,
            nativeStyle = if (nudge || isInk) NativeTextStyle() else
                NativeTextStyle.fromFormatHeader(envelope.headers["x-mms-im-format"]),
            inkDrawing = inkDrawing,
            autoPlayEmotionSound = !mine && !nudge && !isInk &&
                org.aralozkaya.msngr.protocol.MsnEmotionSound.parse(String(envelope.body, StandardCharsets.UTF_8)) != null,
        )
        appendMessage(message)
        typingJobs.remove(id)?.cancel()
        mutableTyping.update { it + (id to false) }
        if (mine) {
            onRepliedFromOtherSession(id)
        } else {
            incrementUnread(id)
            if (!nudge || allowNudgeAlert) {
                if (nudge) emitIncomingNudgeEvent(id)
                else emitIncomingMessageEvent(id, message.id)
            }
        }
    }

    private fun receiveCircleWink(group: Contact, sender: String, metadata: MsnDisplayPicture) {
        if (!winkLimiter.allowReceivedAlert(group.id, sender)) return
        val key = "${group.id}\n$sender\n${metadata.sha1d}"
        val id = messageIds.incrementAndGet()
        val pending = PendingWink(id)
        if (pendingWinks.putIfAbsent(key, pending) != null) return
        val mine = sender.equals(signedInEmail, true)
        val name = winkName(metadata)
        appendMessage(ChatMessage(id, group.id, if (mine) MessageAuthor.Me else MessageAuthor.Contact,
            "Wink: $name", System.currentTimeMillis(),
            senderEmail = sender, senderName = group.members.firstOrNull { it.email.equals(sender, true) }?.displayName ?: sender,
            wink = org.aralozkaya.msngr.protocol.WinkReference(metadata, name), isWinkPending = true))
        if (mine) {
            onRepliedFromOtherSession(group.id)
        } else {
            incrementUnread(group.id)
            emitIncomingMessageEvent(group.id, id)
        }
        mutableTyping.update { it + (group.id to false) }
        startWinkTimeout(key, group.id, pending)
        val account = signedInStorageAccount
        scope.launch {
            try {
                val cached = winkStore?.bytes(account, metadata)
                if (cached != null) completeWinkTransfer(sender, metadata, cached)
                else {
                    // The announcement belongs to the circle; MSNObject bytes use the sender's
                    // existing point-to-point transport without creating a private wink message.
                    val session = switchboardFor(sender)
                    check(account == signedInStorageAccount) { "The selected account changed. Try again." }
                    session.retryWink(metadata)
                }
            } catch (error: Exception) {
                if (pendingWinks.remove(key, pending) && account == signedInStorageAccount)
                    updateWink(group.id, id, error.message ?: "Wink download failed.")
            }
        }
    }

    private fun winkName(metadata: MsnDisplayPicture): String = runCatching {
        MsnBase64.decode(metadata.friendly)?.toString(Charsets.UTF_16LE)?.trimEnd('\u0000')?.trim()
    }.getOrNull()?.takeIf { it.isNotBlank() && it.length <= 120 && !it.equals("Unused", ignoreCase = true) } ?: "Wink"

    /** One object download can satisfy offers in several conversations with the same sender. */
    private fun completeWinkTransfer(sender: String, metadata: MsnDisplayPicture, bytes: ByteArray) {
        val suffix = "\n${sender.lowercase()}\n${metadata.sha1d}"
        val waiting = pendingWinks.entries.filter { it.key.endsWith(suffix) }
            .filter { pendingWinks.remove(it.key, it.value) }
        if (waiting.isEmpty()) return
        val account = signedInStorageAccount
        scope.launch {
            var parsedPackage: org.aralozkaya.msngr.protocol.WinkPackage? = null
            val validationError = runCatching {
                check(metadata.matches(bytes)) { "Wink data does not match its metadata." }
                parsedPackage = requireNotNull(org.aralozkaya.msngr.protocol.MsnWinkPackage.parse(bytes)) { "Unsupported or invalid wink package." }
            }.exceptionOrNull()
            for ((key, pending) in waiting) {
                if (account != signedInStorageAccount) return@launch
                val contactId = key.substringBefore('\n')
                val currentReference = mutableMessages.value[contactId]?.firstOrNull { it.id == pending.messageId }?.wink ?: continue
                val resolvedName = winkStore?.knownName(account, metadata)
                    ?: parsedPackage?.name?.takeIf(String::isNotBlank)
                    ?: currentReference.name.takeUnless { it.equals("Unused", ignoreCase = true) }
                    ?: "Wink"
                val reference = currentReference.copy(name = resolvedName)
                val error = validationError ?: runCatching {
                    winkStore?.receive(account, contactId, reference, bytes)
                }.exceptionOrNull()
                if (account == signedInStorageAccount) updateWink(
                    contactId = contactId,
                    id = pending.messageId,
                    error = error?.let { "Wink could not be opened: ${it.message ?: "invalid package"}" },
                    resolvedName = if (error == null) resolvedName else null,
                )
            }
        }
    }

    private fun receiveCirclePublication(command: MsnpCommand) {
        val envelope = parseCircleEnvelope(command.payload ?: return) ?: return
        val id = envelope.groupId ?: return
        if (!isGroup(id)) {
            addressBookRefreshRequests?.trySend(Unit)
            return
        }
        if (command.parameters.firstOrNull() == "DEL" && envelope.headers["uri"] == "/circle") {
            mutableContacts.update { it.filterNot { group -> group.id == id } }
            addressBookRefreshRequests?.trySend(Unit)
            return
        }
        val publication = parseCirclePublication(envelope.body)
        val removed = if (command.parameters.firstOrNull() == "DEL") {
            envelope.headers["uri"]?.substringAfter("/user(1:", "")?.substringBefore(')')?.lowercase()
        } else null
        updateContact(id) { group -> group?.copy(
            nickname = publication?.name ?: group.nickname,
            members = when {
                !removed.isNullOrEmpty() -> group.members.map {
                    if (it.email == removed) it.copy(presence = Presence.Offline, clientCapabilities = 0L, extendedCapabilities = 0L) else it
                }
                publication?.roster != null -> {
                    val online = publication.roster.toSet()
                    val known = group.members.associateBy(GroupMember::email)
                    (known.keys + online).map { email ->
                        val member = known[email] ?: GroupMember(email,
                            mutableContacts.value.firstOrNull { it.email.equals(email, true) }?.displayName ?: email)
                        member.copy(isPending = member.isPending && email !in online, presence = if (email in online) {
                            if (member.presence.isOnline) member.presence else Presence.Online
                        } else Presence.Offline,
                            clientCapabilities = if (email in online && member.presence.isOnline) member.clientCapabilities else 0L,
                            extendedCapabilities = if (email in online && member.presence.isOnline) member.extendedCapabilities else 0L)
                    }
                }
                else -> group.members
            },
        ) }
    }

    private fun hasSeparateIlnNetworkId(command: MsnpCommand): Boolean {
        if (command.verb != "ILN") return false
        if (command.parameters.getOrNull(2)?.toIntOrNull() == null) return false
        if (command.parameters.size >= 6) return true
        val rawIdentity = command.parameters.getOrNull(1).orEmpty()
        if (rawIdentity.identityNetworkId() != null) {
            return parseClientCapabilitiesPairOrNull(command.parameters.getOrNull(3)) == null
        }
        return true
    }

    /** Circle member presence must never create a direct contact or overwrite its status. */
    private fun handleCirclePresence(command: MsnpCommand): Boolean {
        val raw = when (command.verb) {
            "NLN", "ILN" -> command.parameters.getOrNull(1)
            "FLN", "UBX" -> command.parameters.firstOrNull()
            else -> null
        } ?: return false
        if (";via=9:" !in raw) return false
        val id = raw.substringAfter(";via=9:").substringBefore(';').lowercase()
        val email = raw.substringBefore(';').substringAfter(':').lowercase()
        if (!isGroup(id)) return true
        val status = when (command.verb) {
            "NLN", "ILN" -> Presence.fromMsnpCode(command.parameters.firstOrNull().orEmpty())
            "FLN" -> Presence.Offline
            else -> null
        }
        val hasNetworkId = hasSeparateIlnNetworkId(command)
        val networkId = raw.identityNetworkId()
            ?: if (hasNetworkId) command.parameters.getOrNull(2)?.toIntOrNull() else null
        val nicknameIndex = if (hasNetworkId) 3 else 2
        val name = if (command.verb == "NLN" || command.verb == "ILN")
            command.parameters.getOrNull(nicknameIndex)?.decodeMsnpValue() else null
        val parsedCaps = if (status?.isOnline == true) {
            parseClientCapabilitiesPair(command.parameters.getOrNull(nicknameIndex + 1))
        } else null
        val endpointCaps = if (command.verb == "UBX") command.payload?.let(::parseEndpointCapabilities) else null
        updateContact(id) { group -> group?.copy(members = group.members.toMutableList().apply {
            val index = indexOfFirst { it.email == email }
            val previous = getOrNull(index) ?: GroupMember(email)
            val member = previous.copy(
                isPending = previous.isPending && status?.isOnline != true,
                displayName = name ?: previous.displayName,
                presence = status ?: previous.presence,
                networkId = networkId ?: previous.networkId,
                clientCapabilities = when {
                    parsedCaps != null -> parsedCaps.base
                    status == Presence.Offline -> 0L
                    previous.presence.isOnline && endpointCaps != null ->
                        mergeEndpointBaseCapabilities(previous.clientCapabilities, endpointCaps.base)
                    else -> previous.clientCapabilities
                },
                extendedCapabilities = when {
                    parsedCaps != null -> parsedCaps.extended
                    status == Presence.Offline -> 0L
                    previous.presence.isOnline && endpointCaps != null -> endpointCaps.extended
                    else -> previous.extendedCapabilities
                },
            )
            if (index < 0) add(member) else set(index, member)
        }) }
        return true
    }

    private suspend fun updateContactPresence(command: MsnpCommand) {
        val rawPresence = command.parameters.getOrNull(0).orEmpty()
        val parsedPresence = Presence.fromMsnpCodeOrNull(rawPresence)
        val presence = parsedPresence ?: Presence.Offline
        val rawIdentity = command.parameters.getOrNull(1).orEmpty()
        val email = rawIdentity.normalizedIdentity()
        if (email.isEmpty()) return
        if (email.equals(signedInEmail, ignoreCase = true)) {
            if (parsedPresence != null) {
                applyOwnPresenceFromServer(parsedPresence)
            }
            val sourceHint = normalizeEndpointId(command.parameters.getOrNull(1).orEmpty().substringAfter(';', ""))
            if (sourceHint == machineGuid) return
            val hasNetworkId = hasSeparateIlnNetworkId(command)
            val raw = command.parameters.getOrNull(if (hasNetworkId) 5 else 4)
            val picture = MsnDisplayPicture.parse(raw)
            if (raw == "0" || picture?.creator?.normalizedIdentity()?.equals(email, true) == true) {
                if (sourceHint == null && picture != null && picture.sha1d == lastAdvertisedDisplayPictureHash) {
                    ownPresencePicture = raw
                    ownPresenceSourceHint = null
                    ignoredOwnPresencePicture = raw
                    ownPresencePicturePending = false
                    ownPresencePictureReceived?.complete(Unit)
                    return
                }
                ownPresencePicturePending = true
                val token = picture?.sha1d ?: "0"
                val previous = ownPresencePicture?.let { MsnDisplayPicture.parse(it)?.sha1d ?: it }
                val changed = previous != token || ownPresenceSourceHint != sourceHint
                if (changed) {
                    ownPresencePicture = raw
                    ownPresenceSourceHint = sourceHint
                    ignoredOwnPresencePicture = null
                    downloadedOwnPicture = null
                }
                ownPresencePictureReceived?.complete(Unit)
                if (changed && isRoamingProfileEnabled()) notifyOwnDisplayPictureChanged()
            }
            return
        }
        val previousContact = mutableContacts.value.firstOrNull { it.id == email.lowercase() }
        if (previousContact?.isBlocked == true) return
        val hasNetworkId = hasSeparateIlnNetworkId(command)
        val networkId = rawIdentity.identityNetworkId()
            ?: (if (hasNetworkId) command.parameters.getOrNull(2)?.toIntOrNull() else null)
            ?: MSNP_WINDOWS_LIVE_NETWORK_ID
        val nicknameIndex = if (hasNetworkId) 3 else 2
        val capabilitiesIndex = nicknameIndex + 1
        val capabilities = if (presence.isOnline) {
            parseClientCapabilitiesPair(command.parameters.getOrNull(capabilitiesIndex))
        } else {
            ParsedClientCapabilities()
        }
        val nickname = command.parameters.getOrNull(nicknameIndex)
            ?.decodeMsnpValue()
            ?.takeIf(String::isNotBlank)
        updateContact(email) { existing ->
            (existing ?: Contact(
                id = email.lowercase(),
                nickname = nickname,
                email = email,
                presence = presence,
                // Presence may arrive for an address-book-only entry or during an in-flight add.
                isForwardListContact = false,
            )).copy(
                nickname = nickname ?: existing?.nickname,
                presence = presence,
                clientCapabilities = capabilities.base,
                extendedCapabilities = capabilities.extended,
                networkId = networkId,
            )
        }
        if (presence.isOnline) {
            updateContactDisplayPicture(
                email = email,
                rawObject = command.parameters.getOrNull(capabilitiesIndex + 1),
            )
        } else {
            contactDisplayPictureJobs.remove(email.lowercase())?.cancel()
        }
        // The roster is rebuilt on reconnect, so compare with the last observed server presence,
        // not its temporary offline defaults. ILN can also reveal a sign-in during the outage.
        val previousPresence = knownContactPresences.put(email.lowercase(), presence)
        if (previousPresence != null && previousPresence != presence &&
            (!initialPresenceSync || restoringContactPresence) &&
            (command.verb != "ILN" || restoringContactPresence)
        ) {
            mutableEvents.tryEmit(MessengerEvent.PresenceChanged(email.lowercase(), presence, previousPresence))
        }
    }

    private suspend fun updateContactDisplayPicture(
        email: String,
        rawObject: String?,
        force: Boolean = false,
    ) {
        val id = email.lowercase()
        val isContact = mutableContacts.value.firstOrNull { it.id == id }?.isForwardListContact == true ||
            id in inFlightContactAdds
        if (!isContact) return
        val picture = MsnDisplayPicture.parse(rawObject)
        if (picture == null) {
            if (rawObject?.trim() == NO_DISPLAY_PICTURE_OBJECT) {
                removeContactDisplayPicture(email)
            } else {
                // Initial presence bursts can omit or temporarily advertise invalid picture
                // metadata. Keep the last validated avatar until an explicit "0" arrives.
                synchronized(contactDisplayPictureStateLock) {
                    contactDisplayPictureJobs.remove(id)?.cancel()
                    contactDisplayPictures.remove(id)
                }
            }
            return
        }
        if (!picture.creator.normalizedIdentity().equals(email, ignoreCase = true)) return
        pictureTrace("ANNOUNCED size=${picture.size} direct=${picture.downloadUrl != null}")
        val (previous, displayedHash, hasDisplayedAvatar) =
            synchronized(contactDisplayPictureStateLock) {
                // A forced retry must not reintroduce an announcement invalidated by a clear.
                if (force && contactDisplayPictures[id]?.sha1d != picture.sha1d) return
                removedContactTileHashes.remove(id)
                Triple(
                    contactDisplayPictures.put(id, picture),
                    displayedContactDisplayPictureHashes[id],
                    mutableContacts.value.resolveContact(id)?.avatarUri != null,
                )
            }
        if (!force && displayedHash == picture.sha1d && hasDisplayedAvatar) {
            contactDisplayPictureJobs.remove(id)?.cancel()
            return
        }
        if (previous?.sha1d == picture.sha1d &&
            contactDisplayPictureJobs[id]?.isActive == true
        ) {
            return
        }
        val directUrl = picture.downloadUrl
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val bytes = directUrl?.let { url ->
                    displayPictureRequestSemaphore.withPermit {
                        if (contactDisplayPictures[id]?.sha1d != picture.sha1d) {
                            return@withPermit null
                        }
                        runCatching {
                            fetchDisplayPicture(url, MAX_DISPLAY_PICTURE_BYTES)
                        }.getOrNull()
                    }
                }
                if (bytes != null && picture.matches(bytes)) {
                    val accepted = synchronized(contactDisplayPictureStateLock) {
                        if (contactDisplayPictures[id]?.sha1d != picture.sha1d) {
                            false
                        } else {
                            displayedContactDisplayPictureHashes[id] = picture.sha1d
                            contactTileHashes[id] = bytes.sha256Hex()
                            updateContactAvatar(email, bytes.toImageDataUri())
                            true
                        }
                    }
                    if (!accepted) return@launch
                    cacheContactDisplayPicture(email, picture, bytes)
                } else {
                    val endpointReady = awaitContactEndpoint(id)
                    pictureTrace("P2P endpointReady=$endpointReady")
                    requestContactDisplayPicture(email, picture)
                }
            } finally {
                contactDisplayPictureJobs.remove(id, job)
            }
        }
        synchronized(contactDisplayPictureStateLock) {
            if (contactDisplayPictures[id] !== picture) {
                job.cancel()
                return
            }
            contactDisplayPictureJobs.put(id, job)?.cancel()
        }
        job.start()
    }

    private suspend fun removeContactDisplayPicture(email: String) {
        val id = email.lowercase()
        synchronized(contactDisplayPictureStateLock) {
            contactTileClearTokens[id] = Any()
            contactDisplayPictureJobs.remove(id)?.cancel()
            contactDisplayPictures.remove(id)
            displayedContactDisplayPictureHashes.remove(id)
            val removedHash = contactTileHashes.remove(id)
            if (removedHash != null) {
                removedContactTileHashes[id] = removedHash
            } else {
                removedContactTileHashes.remove(id)
            }
            contactTileThumbnailHashes.remove(id)
            updateContactAvatar(email, null)
        }

        val account = signedInStorageAccount.takeIf(String::isNotBlank) ?: return
        contactDisplayPictureCacheMutex.withLock {
            runCatching {
                contactDisplayPictureCache.remove(account, email)
            }
        }
    }

    private suspend fun requestContactDisplayPicture(
        email: String,
        picture: MsnDisplayPicture,
    ) {
        if (contactDisplayPictures[email.lowercase()]?.sha1d != picture.sha1d) return
        val startedAt = monotonicMillis()
        pictureTrace("P2P request-start")
        runCatching { switchboardFor(email).requestDisplayPicture(picture) }
            .onSuccess {
                pictureTrace(
                    "P2P request-sent elapsed=${monotonicMillis() - startedAt}ms",
                )
            }
            .onFailure {
                pictureTrace(
                    "P2P request-failed elapsed=${monotonicMillis() - startedAt}ms",
                )
            }
    }

    private suspend fun awaitContactEndpoint(contactId: String): Boolean {
        if (contactEndpointIds[contactId] != null) return true
        val waiter = contactEndpointWaiters.computeIfAbsent(contactId) {
            CompletableDeferred()
        }
        try {
            if (contactEndpointIds[contactId] == null) {
                withTimeoutOrNull(DISPLAY_PICTURE_ENDPOINT_TIMEOUT_MILLIS) {
                    waiter.await()
                }
            }
        } finally {
            contactEndpointWaiters.remove(contactId, waiter)
        }
        return contactEndpointIds[contactId] != null
    }

    private fun setContactOffline(rawIdentity: String?) {
        val email = rawIdentity?.normalizedIdentity().orEmpty()
        if (email.isEmpty()) return
        if (email.equals(signedInEmail, ignoreCase = true)) {
            val endpoint = rawIdentity.orEmpty().substringAfter(';', "").let(::normalizeEndpointId)
            if (endpoint == null || endpoint == machineGuid) {
                applyOwnPresenceFromServer(Presence.Offline)
            }
            return
        }
        val id = email.lowercase()
        val previousPresence = knownContactPresences.put(id, Presence.Offline)
        contactDisplayPictureJobs.remove(id)?.cancel()
        contactEndpointWaiters.remove(id)?.cancel()
        contactDisplayPictures.remove(id)
        closeSwitchboards(id)
        updateContact(email) { existing ->
            existing?.copy(
                presence = Presence.Offline,
                currentMedia = null,
                clientCapabilities = 0L,
                extendedCapabilities = 0L,
            )
        }
        if (previousPresence != null && previousPresence != Presence.Offline &&
            (!initialPresenceSync || restoringContactPresence)
        ) {
            mutableEvents.tryEmit(MessengerEvent.PresenceChanged(id, Presence.Offline, previousPresence))
        }
    }

    private suspend fun updateContactPersonalMessage(
        command: MsnpCommand,
        connection: NotificationConnection = notificationConnection,
    ) {
        val email = command.parameters.firstOrNull()?.normalizedIdentity().orEmpty()
        val payload = command.payload ?: return
        if (email.isEmpty()) return
        if (email.equals(signedInEmail, ignoreCase = true)) {
            val sessionEndpoint = machineGuid
            val toRetire = mutableListOf<String>()
            var publishedSessions = false
            synchronized(localEndpointLock) {
                if (connection !== notificationConnection || machineGuid != sessionEndpoint) return
                val current = mutableSessions.value.firstOrNull(AccountSession::isCurrent) ?: return
                parseAccountSessions(payload, current, mutableSessions.value)?.let { parsed ->
                    var reportedRemoteIds: Set<String>? = null
                    if (payload.isNotEmpty()) {
                        val remoteIds = parsed.filterNot(AccountSession::isCurrent)
                            .map { it.id.lowercase() }
                            .toSet()
                        reportedRemoteIds = remoteIds
                        supersededLocalEndpoints.retainAll(remoteIds)
                        if (signedInStorageAccount.isNotBlank()) {
                            localEndpointStore.retain(
                                signedInStorageAccount,
                                supersededLocalEndpoints + current.id.lowercase(),
                            )
                        }
                        for (staleId in supersededLocalEndpoints) {
                            if (staleId in remoteIds && retirementAttemptedEndpoints.add(staleId)) {
                                toRetire += staleId
                            }
                        }
                    }
                    mutableSessions.value = parsed
                    if (reportedRemoteIds != null) {
                        connection.confirmedRetiredEndpoints.removeAll(reportedRemoteIds)
                        connection.nonEmptyReportedRemoteIds.value = reportedRemoteIds
                    }
                    publishedSessions = true
                }
            }
            if (publishedSessions) {
                accountSessionsReceived?.complete(Unit)
            }
            for (staleId in toRetire) {
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    val mutex = connection.sessionLogoutMutexes.computeIfAbsent(staleId) { Mutex() }
                    if (!mutex.tryLock()) return@launch
                    try {
                        if (
                            connection !== notificationConnection ||
                            machineGuid != sessionEndpoint ||
                            signedInEmail.isEmpty() ||
                            mutableSessions.value.none { !it.isCurrent && it.id.equals(staleId, ignoreCase = true) }
                        ) {
                            return@launch
                        }
                        val response = try {
                            requestNotification(
                                command = Msnp18Protocol.logOutSession(nextTransactionId(), email, staleId),
                                connection = connection,
                                timeoutMillis = staleEndpointRetirementTimeoutMillis,
                                reportTimeoutAsConnectionLoss = false,
                            )
                        } catch (cancelled: CancellationException) {
                            if (cancelled is TimeoutCancellationException) return@launch else throw cancelled
                        } catch (_: Exception) {
                            return@launch
                        }
                        if (response.verb == "UUN" && response.parameters.firstOrNull() == "OK") {
                            connection.backgroundRetirementAcked.update { it + staleId }
                            val retired = withTimeoutOrNull(staleEndpointRetirementDisappearanceTimeoutMillis) {
                                connection.nonEmptyReportedRemoteIds.first { ids ->
                                    ids != null && staleId !in ids
                                }
                            }
                            if (retired != null) {
                                synchronized(localEndpointLock) {
                                    val latestNonEmpty = connection.nonEmptyReportedRemoteIds.value
                                    if (
                                        connection === notificationConnection &&
                                        machineGuid == sessionEndpoint &&
                                        signedInEmail.isNotEmpty() &&
                                        !connection.lossReported.get() &&
                                        latestNonEmpty != null &&
                                        staleId !in latestNonEmpty
                                    ) {
                                        connection.confirmedRetiredEndpoints.add(staleId)
                                    }
                                }
                            }
                        }
                    } finally {
                        mutex.unlock()
                    }
                }
                connection.retirementJobs.add(job)
                job.invokeOnCompletion { connection.retirementJobs.remove(job) }
                if (connection === notificationConnection && !connection.lossReported.get()) {
                    job.start()
                } else {
                    job.cancel()
                    connection.retirementJobs.remove(job)
                }
            }
            val announced = ENDPOINT_DATA_ID.findAll(payload.toString(Charsets.UTF_8))
                .mapNotNull { it.groupValues.getOrNull(1)?.let(::normalizeEndpointId) }
                .filterNot { it.lowercase() in supersededLocalEndpoints }
                .distinctBy { it.lowercase() }
                .toList()
            ownAnnouncedEndpoints = announced
            val firstEndpoint = announced.firstOrNull()
            if (ownPictureSourceEndpoint != firstEndpoint) {
                downloadedOwnPicture = null
                if (ownPictureSourceEndpoint != null && !ownPresencePicturePending && ownPresenceSourceHint == null) ownPresencePicture = null
                closeSwitchboards(email.lowercase())
                pictureSessions.remove(email.lowercase())
            }
            ownPictureSourceEndpoint = firstEndpoint
            ownPresencePicturePending = false
            if (Msnp18Protocol.hasCurrentMediaElement(payload)) {
                val incomingMedia = Msnp18Protocol.parseCurrentMedia(payload)
                sendMutex.withLock {
                    synchronized(mediaStateLock) {
                        currentMedia = incomingMedia
                        mediaStateVersion++
                    }
                    signedInIdentity?.let {
                        mutableEvents.tryEmit(MessengerEvent.OwnCurrentMediaChanged(it, incomingMedia))
                    }
                }
            }
            // PSM is account-wide when roaming is enabled. Retain a change from another place
            // when a later picture update republishes UUX, instead of restoring our stale message.
            if (isRoamingProfileEnabled()) {
                val personalMessage = if (Msnp18Protocol.hasPersonalMessageElement(payload))
                    Msnp18Protocol.parsePersonalMessage(payload) else null
                if (personalMessage != null) {
                    val normalized = normalizePersonalStatus(personalMessage).orEmpty()
                    personalMessageVersion.incrementAndGet()
                    if (normalized != currentPersonalMessage) {
                        storagePersonalStatusConfirmed = false
                    }
                    currentPersonalMessage = normalized
                    receivedLivePersonalMessage = true
                    notifyOwnDisplayPictureChanged(normalized)
                } else {
                    notifyOwnDisplayPictureChanged(null)
                }
            }
            return
        }
        val announcedEndpoints = ENDPOINT_DATA_ID.findAll(String(payload, StandardCharsets.UTF_8))
            .mapNotNull { it.groupValues.getOrNull(1)?.let(::normalizeEndpointId) }
            .distinctBy { it.lowercase() }
            .toList()
        if (announcedEndpoints.isNotEmpty()) {
            val id = email.lowercase()
            val current = contactEndpointIds[id]?.let(::normalizeEndpointId)
            val hasLiveSwitchboard = current != null && (
                switchboards[id]?.isClosed == false ||
                    activeSwitchboards.any { !it.isClosed && it.contactEmail.equals(id, ignoreCase = true) }
                )
            val keepCurrent = current != null && (
                announcedEndpoints.any { it.equals(current, ignoreCase = true) } || hasLiveSwitchboard
                )
            if (!keepCurrent) {
                contactEndpointIds[id] = announcedEndpoints.first()
            }
            pictureTrace("ENDPOINT announced")
            contactEndpointWaiters.remove(id)?.complete(Unit)
        }
        val endpointCapabilities = parseEndpointCapabilities(payload)
        val networkId = command.parameters.firstOrNull()?.identityNetworkId()
            ?: command.parameters.takeIf { it.size >= 3 }?.getOrNull(1)?.toIntOrNull()
        val hasPsm = Msnp18Protocol.hasPersonalMessageElement(payload)
        val hasMedia = Msnp18Protocol.hasCurrentMediaElement(payload)
        val shouldUpdateMedia = hasMedia || hasPsm || payload.isEmpty()
        val incomingMedia = if (shouldUpdateMedia) Msnp18Protocol.parseCurrentMedia(payload) else null
        val personalMessage = Msnp18Protocol.parsePersonalMessage(payload)
        updateContact(email) { existing ->
            existing?.copy(
                statusMessage = personalMessage,
                currentMedia = if (shouldUpdateMedia) incomingMedia else existing.currentMedia,
                networkId = networkId ?: existing.networkId,
                clientCapabilities = if (existing.presence.isOnline && endpointCapabilities != null) {
                    mergeEndpointBaseCapabilities(existing.clientCapabilities, endpointCapabilities.base)
                } else {
                    existing.clientCapabilities
                },
                extendedCapabilities = if (existing.presence.isOnline && endpointCapabilities != null) {
                    endpointCapabilities.extended
                } else {
                    existing.extendedCapabilities
                },
            )
        }
    }

    private fun applyOwnPresenceFromServer(presence: Presence) {
        if (currentPresence == presence) return
        currentPresence = presence
        synchronized(localEndpointLock) {
            mutableSessions.update { list -> list.map { if (it.isCurrent) it.copy(presence = presence) else it } }
        }
        signedInIdentity?.let { mutableEvents.tryEmit(MessengerEvent.OwnPresenceChanged(it, presence)) }
    }

    private fun notifyOwnDisplayPictureChanged(personalMessage: String? = null) {
        signedInIdentity?.let { mutableEvents.tryEmit(MessengerEvent.OwnDisplayPictureChanged(it, personalMessage)) }
    }

    private fun notifyOwnPersonalStatusChanged(statusMessage: String) {
        signedInIdentity?.let { mutableEvents.tryEmit(MessengerEvent.OwnPersonalStatusChanged(it, statusMessage)) }
    }

    private fun isRoamingProfileEnabled(): Boolean = signedInIdentity?.let(useRoamingProfile) ?: true

    private suspend fun persistStoragePersonalStatusLocked(endpoint: String, normalized: String) {
        if (storageServer.isBlank() || storageTicket.isBlank()) return
        if (storagePersonalStatusConfirmed && storagePersonalStatus.orEmpty() == normalized) return
        val profileResourceId = storageProfileResourceId ?: runCatching {
            val versionBefore = personalMessageVersion.get()
            refreshStorageProfileIdentifiers().also { profile ->
                if (personalMessageVersion.get() == versionBefore) {
                    storagePersonalStatus = normalizePersonalStatus(profile.personalStatus)
                    storagePersonalStatusConfirmed = true
                }
            }.profileResourceId
        }.getOrNull()
        if (profileResourceId.isNullOrBlank() || endpoint != machineGuid || signedInEmail.isEmpty()) return
        if (storagePersonalStatusConfirmed && storagePersonalStatus.orEmpty() == normalized) return
        runCatching {
            updateStoragePersonalStatus(storageServer, storageTicket, profileResourceId, normalized)
        }.onSuccess {
            storagePersonalStatus = normalized.ifEmpty { null }
            storagePersonalStatusConfirmed = true
        }.onFailure { error ->
            if (!isUnsupportedStorageUpdateError(error)) throw error
        }
    }

    private fun reconcileFetchedPersonalStatus(rawStatus: String?, versionBefore: Long) {
        if (personalMessageVersion.get() != versionBefore) return
        val fetched = normalizePersonalStatus(rawStatus)
        val previousStorage = storagePersonalStatus
        val wasConfirmed = storagePersonalStatusConfirmed
        storagePersonalStatus = fetched
        storagePersonalStatusConfirmed = true
        when {
            fetched != null && fetched != currentPersonalMessage -> {
                currentPersonalMessage = fetched
                notifyOwnPersonalStatusChanged(fetched)
            }
            fetched == null && wasConfirmed && !previousStorage.isNullOrEmpty() && currentPersonalMessage == previousStorage -> {
                currentPersonalMessage = ""
                notifyOwnPersonalStatusChanged("")
            }
        }
    }

    private fun normalizePersonalStatus(value: String?): String? =
        MsnpStorageService.normalizePersonalStatus(value)

    private fun isUnsupportedStorageUpdateError(error: Throwable): Boolean {
        val message = error.message?.lowercase().orEmpty()
        return "doesnotexist" in message ||
            "does not exist" in message ||
            "unsupported" in message ||
            "notsupported" in message ||
            "not supported" in message ||
            "not implemented" in message ||
            "http 404" in message ||
            "http 501" in message
    }

    private fun updateContact(email: String, transform: (Contact?) -> Contact?) {
        val id = email.lowercase()
        mutableContacts.update { current ->
            val existing = current.firstOrNull { it.id == id }
            val transformed = transform(existing)?.withGroupPresence(signedInEmail) ?: return@update current
            val updated = if (id in deletedContactIds) transformed.copy(isForwardListContact = false) else transformed
            if (existing == null) {
                current + updated
            } else {
                current.map { if (it.id == id) updated else it }
            }
        }
    }

    private fun updateContactAvatar(email: String, avatarUri: String?) {
        mutableContacts.update { contacts -> contacts.map { contact ->
            when {
                !contact.isGroup && contact.email.equals(email, true) -> contact.copy(avatarUri = avatarUri)
                contact.isGroup -> contact.copy(members = contact.members.map { member ->
                    if (member.email.equals(email, true)) member.copy(avatarUri = avatarUri) else member
                })
                else -> contact
            }
        } }
    }

    /**
     * A stored tile can change without a fresh MSNObject announcement. Poll the public
     * user-tile resource so contacts can see changes without another presence event.
     */
    private fun startContactTilePolling() {
        contactTilePollJob?.cancel()
        if (!appInForeground || contactStorageIds.isEmpty() || contactTileHosts.isEmpty()) return
        contactTilePollJob = scope.launch {
            while (isActive && signedInEmail.isNotEmpty()) {
                val onlineContactIds = mutableContacts.value
                    .asSequence()
                    .filter { it.isForwardListContact && it.presence.isOnline && !it.isBlocked }
                    .map(Contact::id)
                    .filter(contactStorageIds::containsKey)
                    .toList()
                coroutineScope {
                    onlineContactIds.forEach { contactId ->
                        launch {
                            displayPictureRequestSemaphore.withPermit {
                                pollContactTile(contactId)
                            }
                        }
                    }
                }
                delay(contactTilePollIntervalMillis)
            }
        }
    }

    private fun scheduleInitialContactPictureRefresh() {
        initialContactPictureRefreshJob?.cancel()
        initialContactPictureRefreshSignal?.cancel()
        val rosterComplete = CompletableDeferred<Unit>()
        initialContactPictureRefreshSignal = rosterComplete
        initialContactPictureRefreshJob = scope.launch {
            withTimeoutOrNull(initialContactPictureRefreshDelayMillis) {
                rosterComplete.await()
            }
            refreshOnlineContactPictures()
        }
    }

    /**
     * Initial MSNP18 presence announcements can precede working display-picture metadata. Once the
     * server finishes that burst, explicitly fetch every online contact's stored tile. If a server
     * has no public tile for a contact, retry the MSNObject path advertised by their presence.
     */
    private suspend fun refreshOnlineContactPictures() = coroutineScope {
        mutableContacts.value
            .filter { it.isForwardListContact && it.presence.isOnline && !it.isBlocked }
            .forEach { contact ->
                launch {
                    displayPictureRequestSemaphore.withPermit {
                        pollContactTile(contact.id, force = true)
                    }
                    if (!hasVerifiedContactPicture(contact.id)) {
                        contactDisplayPictures[contact.id]?.let { picture ->
                            updateContactDisplayPicture(
                                email = contact.email,
                                rawObject = picture.toEncodedValue(),
                                force = true,
                            )
                        }
                    }
                }
            }
    }

    override suspend fun refreshContactPicture(contactId: String) {
        val id = contactId.lowercase()
        val isDirectContact = mutableContacts.value.any { it.id == id && (it.isForwardListContact || it.isGroup) }
        val isGroupMember = mutableContacts.value.any {
            it.isGroup && it.members.any { member -> member.email.equals(id, ignoreCase = true) }
        }
        if (!isDirectContact && !isGroupMember) return
        val contact = mutableContacts.value.resolveContact(contactId) ?: return
        // Public storage is available independently of a contact's MSNP presence.
        displayPictureRequestSemaphore.withPermit {
            pollContactTile(contactId, force = true)
        }
        // A storage thumbnail can be stale or smaller than the announced original.
        if (!hasVerifiedContactPicture(contactId) && contact.presence.isOnline) {
            contactDisplayPictures[contactId]?.let { picture ->
                updateContactDisplayPicture(contact.email, picture.toEncodedValue(), force = true)
            }
        }
    }

    private suspend fun pollContactTile(contactId: String, force: Boolean = false): Boolean {
        val (announcementAtStart, clearAtStart) = synchronized(contactDisplayPictureStateLock) {
            if (!force && hasVerifiedContactPicture(contactId)) return true
            contactDisplayPictures[contactId] to contactTileClearTokens[contactId]
        }
        val accountEmail = signedInEmail.takeIf(String::isNotBlank) ?: return false
        val storageAccount = signedInStorageAccount
        val endpointGuid = machineGuid
        val storageId = contactStorageIds[contactId] ?: return false
        val thumbnailHash = fetchContactTile(storageId, "small")?.sha256Hex()
        if (signedInEmail != accountEmail || machineGuid != endpointGuid) return false
        if (!force && thumbnailHash != null) {
            val unchanged = synchronized(contactDisplayPictureStateLock) {
                if (contactTileClearTokens[contactId] !== clearAtStart) return false
                removedContactTileHashes[contactId] == null &&
                    contactTileThumbnailHashes[contactId] == thumbnailHash
            }
            if (unchanged) return true
        }
        val bytes = fetchContactTile(storageId, "static") ?: return false
        val hash = bytes.sha256Hex()
        val cleared = ClearedUserTile.matches(bytes)
        val accepted = synchronized(contactDisplayPictureStateLock) {
            if (signedInEmail != accountEmail || machineGuid != endpointGuid) return@synchronized false
            // A concurrent clear supersedes all older polls, even without an MSNObject.
            if (contactTileClearTokens[contactId] !== clearAtStart) return@synchronized false
            // An exact MSNObject can finish while an older or smaller HTTP fallback is in flight.
            if (!cleared && hasVerifiedContactPicture(contactId)) return true
            if (cleared && contactDisplayPictures[contactId] !== announcementAtStart) return@synchronized false
            removedContactTileHashes[contactId]?.let { removedHash ->
                if (removedHash == hash) {
                    pictureTrace("STORAGE ignored stale tile after removal")
                    return@synchronized false
                }
                removedContactTileHashes.remove(contactId, removedHash)
            }
            // Only checkpoint thumbnails for accepted pictures. A marker can arrive
            // alongside the next picture's thumbnail, which must remain eligible.
            if (cleared || thumbnailHash == null) contactTileThumbnailHashes.remove(contactId)
            else contactTileThumbnailHashes[contactId] = thumbnailHash
            if (cleared) contactTileClearTokens[contactId] = Any()
            if ((!force || cleared) && contactTileHashes[contactId] == hash) return@synchronized true
            contactTileHashes[contactId] = hash

            val announcedPicture = contactDisplayPictures[contactId]
            if (cleared) {
                contactDisplayPictureJobs.remove(contactId)?.cancel()
                contactDisplayPictures.remove(contactId)
                displayedContactDisplayPictureHashes.remove(contactId)
            } else if (announcedPicture?.matches(bytes) == true) {
                displayedContactDisplayPictureHashes[contactId] = announcedPicture.sha1d
            }
            pictureTrace("STORAGE tile-updated bytes=${bytes.size}")
            updateContactAvatar(contactId, if (cleared) null else bytes.toImageDataUri())
            true
        }
        if (!accepted) return false
        val email = contactEmail(contactId)
        // Retry a failed eviction without downloading the tile again. Leave the thumbnail
        // unchecked on failure so the next poll can retry even for an identical marker.
        repeat(if (cleared) 2 else 1) { attempt ->
            if (attempt > 0) delay(250L)
            contactDisplayPictureCacheMutex.withLock {
                val isCurrent = synchronized(contactDisplayPictureStateLock) {
                    signedInEmail == accountEmail && machineGuid == endpointGuid &&
                        contactTileHashes[contactId] == hash
                }
                if (!isCurrent) return false
                try {
                    if (cleared) contactDisplayPictureCache.remove(storageAccount, email)
                    else contactDisplayPictureCache.store(
                        storageAccount, email, MsnDisplayPicture.create(email, bytes), bytes,
                    )
                    return true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    pictureTrace("STORAGE contact tile cache update failed")
                }
            }
        }
        return false
    }

    /** Called under contactDisplayPictureStateLock; a new MSNObject still permits replacement. */
    private fun hasVerifiedContactPicture(contactId: String): Boolean {
        val displayedHash = displayedContactDisplayPictureHashes[contactId] ?: return false
        val announcedHash = contactDisplayPictures[contactId]?.sha1d
        val uri = mutableContacts.value.resolveContact(contactId)?.avatarUri ?: return false
        return announcedHash == displayedHash ||
            (announcedHash == null && uri.startsWith("data:image/gif;"))
    }

    private suspend fun fetchContactTile(storageId: String, size: String): ByteArray? {
        for (host in contactTileHosts) {
            val urls = MsnpClientConfigService.candidateServiceEndpoints(
                hostOrUrl = host,
                defaultPath = "/storage/usertile/$storageId/$size",
            )
            if (urls.isEmpty()) continue
            val bytes = runCatching {
                MsnpClientConfigService.withServiceEndpointFallback(urls) { url ->
                    fetchDisplayPicture(url, MAX_CONTACT_TILE_BYTES)
                }
            }.getOrNull()
            if (bytes != null) return bytes
        }
        return null
    }

    private suspend fun switchboardForDelivery(email: String): MsnpSwitchboardSession = try {
        switchboardFor(email)
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        if (error is SwitchboardException && error.protocolCode == 217) throw error
        throw MessageNotSubmittedException(error.message, error)
    }

    private suspend fun switchboardFor(email: String): MsnpSwitchboardSession {
        val id = email.lowercase()
        switchboards[id]?.let { return it }
        return switchboardMutexes.computeIfAbsent(id) { Mutex() }.withLock {
            switchboards[id]?.let { return@withLock it }
            val startedAt = monotonicMillis()
            pictureTrace("SWITCHBOARD request-start")
            val connection = notificationConnection
            val invitation = requestSwitchboard(connection)
            pictureTrace(
                "SWITCHBOARD invitation elapsed=${monotonicMillis() - startedAt}ms",
            )
            lateinit var session: MsnpSwitchboardSession
            session = MsnpSwitchboardSession(
                signedInEmail = signedInEmail,
                machineGuid = machineGuid,
                contactEmail = email,
                invitation = invitation,
                transport = switchboardTransportFactory(),
                scope = scope,
                eventSink = { event -> handleSwitchboardEvent(session, event) },
                localPicture = ::localDisplayPictureSnapshot,
                fileDirectory = fileTransferDirectory?.let { { transferArea() } },
                sharedP2pPeers = applicationP2pPeers,
                localPhoto = ::localPhotoObject,
                publishPhoto = ::publishPhotoObject,
                localOriginal = ::localOriginalPhoto,
                publishOriginal = ::publishOriginalPhoto,
                localVoiceClip = { hash -> localVoiceClipSnapshot(session.contactEmail, hash) },
                localWink = { hash -> localWinkSnapshot(session.contactEmail, hash) },
                cachedWink = { metadata -> winkStore?.bytes(signedInStorageAccount, metadata) },
                acceptWink = { winkLimiter.allowReceivedAlert(session.contactEmail, session.contactEmail) },
                remoteEndpointId = contactEndpointIds[id],
                sharedPictureSession = reusablePictureSession(id),
                onPhotoObjectProgress = { sha1d, sent, total ->
                    recordOutgoingPhotoProgress(session.contactEmail, sha1d, sent, total)
                },
                onContactEndpoint = { contact, endpoint ->
                    val contactKey = contact.lowercase()
                    contactEndpointIds[contactKey] = endpoint
                    contactEndpointWaiters.remove(contactKey)?.complete(Unit)
                },
            )
            pictureSessions[id] = session.pictureSession
            activeSwitchboards.add(session)
            connection.pendingSwitchboards.add(session)
            try {
                check(connection === notificationConnection && !connection.lossReported.get()) { "The notification server disconnected." }
                session.connect()
                check(connection.pendingSwitchboards.remove(session) && !session.isClosed) { "The switchboard is closed." }
                pictureTrace(
                    "SWITCHBOARD ready elapsed=${monotonicMillis() - startedAt}ms",
                )
                switchboards[id] = session
                session
            } catch (error: Exception) {
                connection.pendingSwitchboards.remove(session)
                session.close()
                throw error
            }
        }
    }

    private suspend fun requestSwitchboard(connection: NotificationConnection): SwitchboardInvitation {
        val transactionId = nextTransactionId()
        val response = requestNotification(
            Msnp18Protocol.switchboardTransfer(transactionId), connection,
        )
        if (response.verb.firstOrNull()?.isDigit() == true) throw response.toProtocolError()
        if (response.verb != "XFR" ||
            !response.parameters.firstOrNull().equals("SB", ignoreCase = true) ||
            !response.parameters.getOrNull(2).equals("CKI", ignoreCase = true)
        ) {
            throw LiveMsnpException("The notification server returned an invalid switchboard.")
        }
        val endpoint = response.parameters.getOrNull(1)
            ?: throw LiveMsnpException("The switchboard endpoint was missing.")
        val (host, port) = endpoint.parseNotificationEndpoint(switchboardFallbackPort)
        return SwitchboardInvitation(
            host = host,
            port = port,
            authKey = response.parameters.getOrNull(3)
                ?: throw LiveMsnpException("The switchboard authentication key was missing."),
        )
    }

    private suspend fun publishInitialContactList(contacts: List<Contact>) {
        val batches = contacts
            .distinctBy { it.email.lowercase() }
            .chunked(MAX_CONTACTS_PER_ADL)
            .ifEmpty { listOf(emptyList()) }
        batches.forEach { batch ->
            val transactionId = nextTransactionId()
            send(
                Msnp18Protocol.initialContactMemberships(
                    transactionId,
                    batch.map { contact ->
                        val forwardList = if (contact.isForwardListContact) {
                            Msnp18Protocol.FORWARD_LIST
                        } else {
                            0
                        }
                        contact.email to (forwardList or if (contact.isBlocked) {
                            Msnp18Protocol.BLOCK_LIST
                        } else {
                            Msnp18Protocol.ALLOW_LIST
                        })
                    },
                ),
            )
            val response = awaitTransaction(transactionId, setOf("ADL"))
            if (!response.parameters.firstOrNull().equals("OK", ignoreCase = true)) {
                throw LiveMsnpException("The notification server rejected the contact list.")
            }
        }
    }

    private suspend fun requestNotification(
        command: MsnpCommand,
        connection: NotificationConnection = notificationConnection,
        timeoutMillis: Long = NOTIFICATION_TRANSACTION_TIMEOUT_MILLIS,
        reportTimeoutAsConnectionLoss: Boolean = true,
    ): MsnpCommand {
        val transactionId = checkNotNull(command.transactionId)
        val deferred = CompletableDeferred<MsnpCommand>()
        check(connection.transactions.putIfAbsent(transactionId, deferred) == null)
        var timedOutLocally = false
        try {
            if (command.verb == "XFR") {
                check(connection === notificationConnection && !connection.lossReported.get()) { "The notification server disconnected." }
            }
            send(command, connection)
            return withTimeoutOrNull(timeoutMillis) { deferred.await() }
                ?: run {
                    timedOutLocally = true
                    withTimeout(0L) { deferred.await() }
                }
        } catch (error: TimeoutCancellationException) {
            if (timedOutLocally && reportTimeoutAsConnectionLoss) {
                reportConnectionLoss(connection, error, force = true)
            }
            throw error
        } finally {
            connection.transactions.remove(transactionId, deferred)
        }
    }

    private suspend fun acceptIncomingSwitchboard(command: MsnpCommand) {
        val sessionId = command.parameters.getOrNull(0) ?: return
        val endpoint = command.parameters.getOrNull(1) ?: return
        if (!command.parameters.getOrNull(2).equals("CKI", ignoreCase = true)) return
        val authKey = command.parameters.getOrNull(3) ?: return
        val rawInviter = command.parameters.getOrNull(4).orEmpty()
        val inviterEmail = rawInviter.normalizedIdentity()
        if (inviterEmail.isEmpty()) return
        val fromOwnSession = inviterEmail.equals(signedInEmail, ignoreCase = true)
        val inviterEndpoint = normalizeEndpointId(rawInviter.substringAfter(';', ""))
            ?: if (fromOwnSession) sessions.value.firstOrNull { !it.isCurrent }?.id else null
        if (fromOwnSession && inviterEndpoint == machineGuid) return
        if (mutableContacts.value.firstOrNull { it.id == inviterEmail.lowercase() }?.isBlocked == true) return
        val (host, port) = endpoint.parseNotificationEndpoint(switchboardFallbackPort)
        val id = if (fromOwnSession) "" else inviterEmail.lowercase()
        if (!fromOwnSession && !isGroupWinkPeer(id)) ensureSwitchboardContact(id)
        lateinit var session: MsnpSwitchboardSession
        session = MsnpSwitchboardSession(
            signedInEmail = signedInEmail,
            machineGuid = machineGuid,
            contactEmail = id,
            invitation = SwitchboardInvitation(
                host = host,
                port = port,
                authKey = authKey,
                sessionId = sessionId,
                inviterEmail = inviterEmail,
            ),
            transport = switchboardTransportFactory(),
            scope = scope,
            eventSink = { event -> handleSwitchboardEvent(session, event) },
            localPicture = ::localDisplayPictureSnapshot,
            fileDirectory = fileTransferDirectory?.let { { transferArea() } },
            sharedP2pPeers = applicationP2pPeers,
            localPhoto = ::localPhotoObject, publishPhoto = ::publishPhotoObject,
            localOriginal = ::localOriginalPhoto, publishOriginal = ::publishOriginalPhoto,
            localVoiceClip = { hash -> localVoiceClipSnapshot(session.contactEmail, hash) },
            localWink = { hash -> localWinkSnapshot(session.contactEmail, hash) },
            cachedWink = { metadata -> winkStore?.bytes(signedInStorageAccount, metadata) },
            acceptWink = { winkLimiter.allowReceivedAlert(session.contactEmail, session.contactEmail) },
            remoteEndpointId = contactEndpointIds[id],
            sharedPictureSession = reusablePictureSession(id),
            onPhotoObjectProgress = { sha1d, sent, total ->
                recordOutgoingPhotoProgress(session.contactEmail, sha1d, sent, total)
            },
            onContactEndpoint = { contact, endpoint ->
                val contactKey = contact.lowercase()
                contactEndpointIds[contactKey] = endpoint
                contactEndpointWaiters.remove(contactKey)?.complete(Unit)
            },
        )
        activeSwitchboards.add(session)
        runCatching { session.connect() }
            // Native WLM can move an existing P2P bridge to a second switchboard. Keep
            // the old receiver alive for its remaining packets and retain sequence state.
            .onSuccess { if (session.contactEmail.isNotEmpty()) registerIncomingSwitchboard(session) }
            .onFailure { error ->
                pictureTrace("SWITCHBOARD incoming-failed ${error.javaClass.simpleName}")
                session.close()
            }
    }

    private fun registerIncomingSwitchboard(session: MsnpSwitchboardSession) {
        if (session.isClosed) return
        val id = session.contactEmail
        if (mutableContacts.value.firstOrNull { it.id == id }?.isBlocked == true) {
            session.close()
            return
        }
        if (!isGroupWinkPeer(id)) ensureSwitchboardContact(id)
        pictureSessions[id] = session.pictureSession
        switchboards[id] = session
    }

    private fun ensureSwitchboardContact(id: String) {
        updateContact(id) { existing ->
            existing ?: Contact(
                id = id,
                nickname = null,
                email = id,
                presence = Presence.Offline,
                isForwardListContact = false,
                clientCapabilities = 0L,
                extendedCapabilities = 0L,
                networkId = MSNP_WINDOWS_LIVE_NETWORK_ID,
            )
        }
    }

    private fun isGroupWinkPeer(id: String): Boolean =
        sharedWinks.entries.any { (key, shared) ->
            isGroup(key.substringBefore('\n')) && id in shared.recipients &&
                System.nanoTime() - shared.createdAt <= 600_000_000_000L
        } || pendingWinks.keys.any { key ->
            isGroup(key.substringBefore('\n')) && key.substringAfter('\n').substringBefore('\n') == id
        }

    private fun handleSwitchboardEvent(
        session: MsnpSwitchboardSession,
        event: SwitchboardEvent,
    ) {
        if (event is SwitchboardEvent.DisplayPicture && event.senderEmail.equals(signedInEmail, true)) {
            if (MsnDisplayPicture.parse(ownPresencePicture)?.matches(event.bytes) == true) {
                downloadedOwnPicture = event.bytes.copyOf()
                ownPictureDownload?.complete(event.bytes.copyOf())
            }
            return
        }
        if (event is SwitchboardEvent.DisplayPictureDeclined && event.senderEmail.equals(signedInEmail, true)) {
            if (MsnDisplayPicture.parse(ownPresencePicture)?.sha1d == event.picture.sha1d) {
                ownPictureDownload?.complete(byteArrayOf())
            }
            return
        }
        val contactId = when (event) {
            is SwitchboardEvent.FileChanged -> event.senderEmail.lowercase()
            is SwitchboardEvent.PhotosChanged -> event.senderEmail.lowercase()
            is SwitchboardEvent.GameChanged -> event.senderEmail.lowercase()
            else -> session.contactEmail
        }
        if (contactId.isEmpty()) {
            if (event == SwitchboardEvent.Closed) activeSwitchboards.remove(session)
            return
        }
        if (mutableContacts.value.firstOrNull { it.id == contactId }?.isBlocked == true &&
            event != SwitchboardEvent.Closed
        ) {
            session.close()
            return
        }
        if (event is SwitchboardEvent.Text || event is SwitchboardEvent.Ink ||
            event is SwitchboardEvent.WinkOffered || event is SwitchboardEvent.VoiceClipOffered ||
            event is SwitchboardEvent.Nudge || event is SwitchboardEvent.FileChanged ||
            event is SwitchboardEvent.PhotosChanged || event is SwitchboardEvent.GameChanged
        ) ensureSwitchboardContact(contactId)
        when (event) {
            SwitchboardEvent.ContactResolved -> registerIncomingSwitchboard(session)
            is SwitchboardEvent.WinkOffered -> {
                if (isGroup(contactId)) return
                val key = "$contactId\n${event.senderEmail.lowercase()}\n${event.metadata.sha1d}"
                val id = messageIds.incrementAndGet()
                val pending = PendingWink(id)
                if (pendingWinks.putIfAbsent(key, pending) != null) return
                val mine = event.senderEmail.equals(signedInEmail, true)
                val name = winkName(event.metadata)
                appendMessage(ChatMessage(id, contactId, if (mine) MessageAuthor.Me else MessageAuthor.Contact,
                    "Wink: $name", System.currentTimeMillis(), wink = org.aralozkaya.msngr.protocol.WinkReference(event.metadata, name), isWinkPending = true))
                if (mine) onRepliedFromOtherSession(contactId)
                else { incrementUnread(contactId); emitIncomingMessageEvent(contactId, id) }
                mutableTyping.update { it + (contactId to false) }
                startWinkTimeout(key, contactId, pending)
            }
            is SwitchboardEvent.WinkReceived -> {
                completeWinkTransfer(event.senderEmail, event.metadata, event.bytes)
            }
            is SwitchboardEvent.PhotosChanged -> {
                if (!event.senderEmail.equals(contactId, true)) return
                var previous: PhotoShare? = null
                var merged = event.share
                mutablePhotoShares.update { all ->
                    val oldShare = all[contactId]
                    previous = oldShare
                    merged = if (oldShare?.id == event.share.id) event.share.copy(photos = event.share.photos.map { photo ->
                        oldShare.photos.firstOrNull { it.id == photo.id }?.let { old -> photo.copy(
                            originalPath = old.originalPath ?: photo.originalPath, originalPending = old.originalPending,
                            originalError = old.originalError, originalSentToPeer = old.originalSentToPeer || photo.originalSentToPeer,
                            previewSentBytes = maxOf(old.previewSentBytes, photo.previewSentBytes),
                            originalSize = maxOf(old.originalSize, photo.originalSize),
                            originalTransferredBytes = maxOf(old.originalTransferredBytes, photo.originalTransferredBytes))
                        } ?: photo
                    }) else event.share
                    all + (contactId to merged)
                }
                if (previous?.id != event.share.id) {
                    val message = ChatMessage(messageIds.incrementAndGet(), contactId, MessageAuthor.System,
                        if (event.share.outgoing) "Photo sharing invitation sent." else "Photo sharing invitation received.", System.currentTimeMillis())
                    appendMessage(message)
                    if (!event.share.outgoing) { incrementUnread(contactId); emitIncomingMessageEvent(contactId, message.id) }
                } else if (previous.status != merged.status && merged.status in listOf(PhotoShareStatus.Stopped, PhotoShareStatus.Declined, PhotoShareStatus.Failed)) {
                    val text = when (merged.status) {
                        PhotoShareStatus.Stopped -> if (merged.remoteStopped) "The other person stopped sharing photos." else "You stopped sharing photos."
                        PhotoShareStatus.Declined -> "Photo sharing invitation declined."
                        else -> merged.error ?: "Photo sharing failed."
                    }
                    val message = ChatMessage(messageIds.incrementAndGet(), contactId, MessageAuthor.System, text, System.currentTimeMillis())
                    appendMessage(message)
                    if (merged.remoteStopped) {
                        incrementUnread(contactId)
                        emitIncomingMessageEvent(contactId, message.id)
                    }
                }
            }
            is SwitchboardEvent.GameChanged -> {
                if (!event.senderEmail.equals(contactId, true)) return
                var previous: GameSession? = null
                mutableGameSessions.update { all ->
                    previous = all[contactId]
                    all + (contactId to event.session)
                }
                if (previous?.id != event.session.id) {
                    val message = ChatMessage(
                        id = messageIds.incrementAndGet(),
                        contactId = contactId,
                        author = MessageAuthor.System,
                        text = if (event.session.outgoing) {
                            "Game invitation sent: ${event.session.appName}."
                        } else {
                            "Game invitation received: ${event.session.appName}."
                        },
                        timestampMillis = System.currentTimeMillis(),
                    )
                    appendMessage(message)
                    if (!event.session.outgoing) {
                        incrementUnread(contactId)
                        emitIncomingMessageEvent(contactId, message.id)
                    }
                } else if (previous.status != event.session.status && event.session.status in listOf(
                        GameSessionStatus.Stopped,
                        GameSessionStatus.Declined,
                        GameSessionStatus.Failed,
                    )
                ) {
                    val text = when (event.session.status) {
                        GameSessionStatus.Stopped -> if (event.session.remoteStopped) {
                            "The other person closed ${event.session.appName}."
                        } else {
                            "You closed ${event.session.appName}."
                        }
                        GameSessionStatus.Declined -> "${event.session.appName} invitation declined."
                        else -> event.session.error ?: "${event.session.appName} failed."
                    }
                    val message = ChatMessage(
                        id = messageIds.incrementAndGet(),
                        contactId = contactId,
                        author = MessageAuthor.System,
                        text = text,
                        timestampMillis = System.currentTimeMillis(),
                    )
                    appendMessage(message)
                    if (event.session.remoteStopped) {
                        incrementUnread(contactId)
                        emitIncomingMessageEvent(contactId, message.id)
                    }
                }
            }
            is SwitchboardEvent.FileChanged -> {
                if (!event.senderEmail.equals(contactId, true)) return
                if (event.transfer.photoId != null) {
                    val transfer = event.transfer
                    mutablePhotoShares.update { all -> all[contactId]?.let { share -> all + (contactId to share.copy(photos = share.photos.map { photo ->
                        if (!photo.id.equals(transfer.photoId, true)) photo else {
                            val nextOrigSize = when {
                                !transfer.outgoing -> photo.originalSize
                                transfer.active || transfer.status == FileTransferStatus.Complete -> transfer.size
                                photo.originalSentToPeer -> photo.originalSize
                                else -> 0L
                            }
                            val nextOrigTransferred = when {
                                !transfer.outgoing -> photo.originalTransferredBytes
                                transfer.status == FileTransferStatus.Complete -> transfer.size
                                transfer.active -> transfer.transferred
                                photo.originalSentToPeer -> photo.originalSize
                                else -> 0L
                            }
                            photo.copy(
                                originalPath = if (!transfer.outgoing && transfer.status == FileTransferStatus.Complete) transfer.localPath else photo.originalPath,
                                originalPending = !transfer.outgoing && transfer.active,
                                originalError = transfer.error,
                                originalSentToPeer = photo.originalSentToPeer || (transfer.outgoing && transfer.status == FileTransferStatus.Complete),
                                originalSize = nextOrigSize,
                                originalTransferredBytes = nextOrigTransferred,
                            )
                        }
                    })) } ?: all }
                    return
                }
                val existing = mutableMessages.value[contactId].orEmpty().firstOrNull { it.fileTransfer?.id == event.transfer.id }
                if (existing == null) {
                    val message = ChatMessage(messageIds.incrementAndGet(), contactId,
                        if (event.transfer.outgoing) MessageAuthor.Me else MessageAuthor.Contact,
                        "File: ${event.transfer.name}", System.currentTimeMillis(), fileTransfer = event.transfer)
                    appendMessage(message)
                    if (!event.transfer.outgoing) {
                        incrementUnread(contactId)
                        emitIncomingMessageEvent(contactId, message.id)
                    }
                } else mutableMessages.update { all -> all + (contactId to all[contactId].orEmpty().map {
                    if (it.id == existing.id) it.copy(fileTransfer = event.transfer) else it
                }) }
            }
            is SwitchboardEvent.VoiceClipOffered -> {
                if (isGroup(contactId)) return
                val key = "$contactId\n${event.senderEmail.lowercase()}\n${event.metadata.sha1d}"
                val id = messageIds.incrementAndGet()
                if (pendingVoiceClips.putIfAbsent(key, id) != null) return
                val mine = event.senderEmail.equals(signedInEmail, true)
                appendMessage(ChatMessage(id, contactId, if (mine) MessageAuthor.Me else MessageAuthor.Contact,
                    "Voice clip", System.currentTimeMillis(), isVoiceClipPending = true))
                if (mine) {
                    onRepliedFromOtherSession(contactId)
                } else {
                    incrementUnread(contactId)
                    emitIncomingMessageEvent(contactId, id)
                }
                mutableTyping.update { it + (contactId to false) }
                scope.launch {
                    delay(45_000)
                    if (pendingVoiceClips.remove(key, id)) updateVoiceClip(contactId, id, null)
                }
            }
            is SwitchboardEvent.VoiceClipReceived -> {
                val key = "$contactId\n${event.senderEmail.lowercase()}\n${event.metadata.sha1d}"
                val id = pendingVoiceClips.remove(key) ?: return
                updateVoiceClip(contactId, id, MsnVoiceClip.parse(event.bytes))
            }
            is SwitchboardEvent.Ink -> {
                val mine = event.senderEmail.equals(signedInEmail, ignoreCase = true)
                val message = ChatMessage(
                    id = messageIds.incrementAndGet(),
                    contactId = contactId,
                    author = if (mine) MessageAuthor.Me else MessageAuthor.Contact,
                    text = "Handwriting",
                    timestampMillis = System.currentTimeMillis(),
                    inkDrawing = event.drawing,
                )
                appendMessage(message)
                mutableTyping.value = mutableTyping.value + (contactId to false)
                typingJobs.remove(contactId)?.cancel()
                if (mine) onRepliedFromOtherSession(contactId)
                else {
                    incrementUnread(contactId)
                    emitIncomingMessageEvent(contactId, message.id)
                }
            }
            is SwitchboardEvent.Text -> {
                val mine = event.senderEmail.equals(signedInEmail, ignoreCase = true)
                val message = ChatMessage(
                    id = messageIds.incrementAndGet(),
                    contactId = contactId,
                    author = if (mine) MessageAuthor.Me else MessageAuthor.Contact,
                    text = event.text,
                    autoPlayEmotionSound = !mine && org.aralozkaya.msngr.protocol.MsnEmotionSound.parse(event.text) != null,
                    nativeStyle = event.style,
                    timestampMillis = System.currentTimeMillis(),
                )
                appendMessage(message)
                mutableTyping.value = mutableTyping.value + (contactId to false)
                typingJobs.remove(contactId)?.cancel()
                if (mine) onRepliedFromOtherSession(contactId)
                else {
                    incrementUnread(contactId)
                    emitIncomingMessageEvent(contactId, message.id)
                }
            }
            is SwitchboardEvent.Typing -> {
                mutableTyping.value = mutableTyping.value + (contactId to true)
                typingJobs.remove(contactId)?.cancel()
                typingJobs[contactId] = scope.launch {
                    delay(TYPING_DISPLAY_MILLIS)
                    mutableTyping.value = mutableTyping.value + (contactId to false)
                    typingJobs.remove(contactId)
                }
            }
            is SwitchboardEvent.Nudge -> {
                val mine = event.senderEmail.equals(signedInEmail, ignoreCase = true)
                val allowAlert = !mine && nudgeLimiter.allowReceivedAlert(contactId, event.senderEmail)
                if (mine) nudgeLimiter.observeOwnNudge(contactId)
                val message = ChatMessage(
                    id = messageIds.incrementAndGet(),
                    contactId = contactId,
                    author = MessageAuthor.System,
                    text = if (mine) "You sent a nudge." else "You received a nudge!",
                    timestampMillis = System.currentTimeMillis(),
                    isNudge = true,
                )
                appendMessage(message)
                if (mine) {
                    onRepliedFromOtherSession(contactId)
                } else {
                    incrementUnread(contactId)
                    if (allowAlert) {
                        emitIncomingNudgeEvent(contactId)
                    }
                }
            }
            is SwitchboardEvent.DisplayPicture -> {
                val picture = synchronized(contactDisplayPictureStateLock) {
                    val currentPicture = contactDisplayPictures[contactId]
                        ?: return@synchronized null
                    if (!currentPicture.matches(event.bytes)) return@synchronized null
                    pictureTrace("P2P received bytes=${event.bytes.size}")
                    displayedContactDisplayPictureHashes[contactId] = currentPicture.sha1d
                    contactTileHashes[contactId] = event.bytes.sha256Hex()
                    updateContactAvatar(event.senderEmail, event.bytes.toImageDataUri())
                    currentPicture
                } ?: return
                scope.launch {
                    cacheContactDisplayPicture(event.senderEmail, picture, event.bytes)
                }
            }
            is SwitchboardEvent.DisplayPictureDeclined -> Unit
            SwitchboardEvent.Closed -> {
                activeSwitchboards.remove(session)
                switchboards.remove(contactId, session)
                typingJobs.remove(contactId)?.cancel()
                mutableTyping.value = mutableTyping.value + (contactId to false)
            }
        }
    }

    private fun localDisplayPictureSnapshot(): LocalDisplayPicture? {
        return localDisplayPicture
    }

    private fun localWinkSnapshot(peer: String, hash: String): LocalDisplayPicture? =
        sharedWinks.values.firstOrNull {
            it.data.metadata.sha1d == hash && peer.lowercase() in it.recipients &&
                System.nanoTime() - it.createdAt <= 600_000_000_000L
        }?.data

    private fun updateWink(contactId: String, id: Long, error: String?, resolvedName: String? = null) {
        mutableMessages.update { conversations ->
            conversations + (contactId to conversations[contactId].orEmpty().map {
                if (it.id == id) {
                    val currentWink = it.wink
                    val nameChanged = resolvedName != null && currentWink != null && resolvedName != currentWink.name
                    it.copy(
                        text = if (nameChanged) "Wink: $resolvedName" else it.text,
                        wink = if (nameChanged) currentWink.copy(name = resolvedName) else currentWink,
                        isWinkPending = false,
                        winkTransferError = error,
                        autoPlayWink = error == null,
                    )
                } else it
            })
        }
    }

    private fun startWinkTimeout(key: String, contactId: String, pending: PendingWink) {
        scope.launch {
            delay(45_000)
            // Each attempt has its own identity, so an old timeout cannot fail a retry.
            if (pendingWinks.remove(key, pending)) updateWink(contactId, pending.messageId, "Wink download timed out.")
        }
    }

    private fun localVoiceClipSnapshot(peer: String, hash: String): LocalDisplayPicture? =
        sharedVoiceClips["${peer.lowercase()}\n$hash"]?.takeIf {
            System.nanoTime() - it.createdAt <= 600_000_000_000L
        }?.data

    private fun updateVoiceClip(contactId: String, id: Long, clip: VoiceClip?) {
        mutableMessages.update { conversations ->
            val messages = conversations[contactId] ?: return@update conversations
            conversations + (contactId to messages.map {
                if (it.id == id) it.copy(voiceClip = clip, isVoiceClipPending = false,
                    voiceClipTransferError = if (clip == null) "Voice clip could not be downloaded." else null) else it
            })
        }
    }

    private suspend fun cacheContactDisplayPicture(
        contactEmail: String,
        picture: MsnDisplayPicture,
        bytes: ByteArray,
    ) {
        val accountEmail = signedInEmail.takeIf(String::isNotBlank) ?: return
        val storageAccount = signedInStorageAccount
        val contactId = contactEmail.lowercase()
        val hash = bytes.sha256Hex()
        contactDisplayPictureCacheMutex.withLock {
            val isCurrent = synchronized(contactDisplayPictureStateLock) {
                signedInEmail == accountEmail &&
                    signedInStorageAccount == storageAccount &&
                    contactDisplayPictures[contactId]?.sha1d == picture.sha1d &&
                    contactTileHashes[contactId] == hash
            }
            if (!isCurrent) return@withLock
            runCatching {
                contactDisplayPictureCache.store(storageAccount, contactEmail, picture, bytes)
            }
        }
    }

    private fun contactEmail(contactId: String): String = mutableContacts.value
        .firstOrNull { it.id == contactId }
        ?.email
        ?.normalizedIdentity()
        ?: contactId.normalizedIdentity()

    private fun appendMessage(message: ChatMessage) {
        mutableMessages.update { current ->
            current + (message.contactId to (current[message.contactId].orEmpty() + message))
        }
    }

    private fun appendDeliveryFailure(
        contactId: String,
        operation: String,
        error: Throwable,
    ) {
        val reason = error.message?.trim()?.takeIf(String::isNotBlank)
        appendMessage(
            ChatMessage(
                id = messageIds.incrementAndGet(),
                contactId = contactId,
                author = MessageAuthor.System,
                text = if (reason == null) {
                    "$operation could not be sent."
                } else {
                    "$operation could not be sent: $reason"
                },
                timestampMillis = System.currentTimeMillis(),
            ),
        )
    }

    private fun emitIncomingMessageEvent(contactId: String, messageId: Long, isOffline: Boolean = false) {
        val account = signedInIdentity ?: return
        val token = currentSessionToken
        mutableEvents.tryEmit(
            MessengerEvent.IncomingMessage(
                contactId = contactId,
                messageId = messageId,
                isOffline = isOffline,
                account = account,
                sessionToken = token,
            ),
        )
    }

    private fun emitIncomingNudgeEvent(contactId: String) {
        val account = signedInIdentity ?: return
        val token = currentSessionToken
        mutableEvents.tryEmit(
            MessengerEvent.IncomingNudge(
                contactId = contactId,
                account = account,
                sessionToken = token,
            ),
        )
    }

    private fun onRepliedFromOtherSession(contactId: String) {
        markRead(contactId)
        val account = signedInIdentity ?: return
        val token = currentSessionToken
        mutableEvents.tryEmit(
            MessengerEvent.ConversationRepliedElsewhere(
                contactId = contactId,
                account = account,
                sessionToken = token,
            ),
        )
    }

    private fun incrementUnread(contactId: String) {
        mutableContacts.update { contacts ->
            contacts.map { contact ->
                if (contact.id == contactId) contact.copy(unreadCount = contact.unreadCount + 1)
                else contact
            }
        }
    }

    private suspend fun send(command: MsnpCommand, expectedConnection: NotificationConnection? = null) {
        var activeConnection: NotificationConnection? = null
        try {
            sendMutex.withLock {
                val current = notificationConnection
                if (expectedConnection != null && (current !== expectedConnection || current.lossReported.get())) {
                    throw IllegalStateException("The notification server disconnected.")
                }
                activeConnection = current
                transport.send(command)
            }
        } catch (error: Exception) {
            activeConnection?.let { reportConnectionLoss(it, error) }
            throw error
        }
    }

    private fun discardSwitchboard(email: String, session: MsnpSwitchboardSession) {
        switchboards.remove(email.lowercase(), session)
        session.close()
    }

    private fun closeSwitchboards(contactId: String) {
        activeSwitchboards.filter { it.contactEmail.equals(contactId, true) }.forEach { it.closeFileTransfers() }
        pictureSessions.remove(contactId)?.closeFileTransfers()
        applicationP2pPeers.entries.filter { it.key.substringBefore(';').equals(contactId, true) }.forEach {
            if (applicationP2pPeers.remove(it.key, it.value)) it.value.closeFileTransfers()
        }
        switchboards.remove(contactId)?.close()
        activeSwitchboards.filter { it.contactEmail.equals(contactId, ignoreCase = true) }
            .forEach(MsnpSwitchboardSession::close)
    }

    private fun reusablePictureSession(contactId: String): MsnpP2pSession? {
        val session = pictureSessions[contactId] ?: return null
        val endpoint = contactEndpointIds[contactId]
        val destinationEndpoint = session.destination.substringAfter(';', "").trim('{', '}')
        return session.takeIf { destinationEndpoint.equals(endpoint?.trim('{', '}').orEmpty(), ignoreCase = true) }
    }

    private fun reportConnectionLoss(connection: NotificationConnection, error: Throwable, force: Boolean = false) {
        if (
            signedInEmail.isBlank() ||
            error is CancellationException && error !is TimeoutCancellationException
        ) {
            return
        }
        if (!force && !error.isTransportFailure()) return
        if (connection !== notificationConnection || !connection.lossReported.compareAndSet(false, true)) return
        // Queued sends hold the repository's account lock. Unblock their socket
        // reads before reconnect needs that lock, without closing established chats.
        connection.pendingSwitchboards.forEach { session ->
            if (connection.pendingSwitchboards.remove(session)) session.close()
        }
        if (connection === notificationConnection) {
            mutableEvents.tryEmit(MessengerEvent.ConnectionLost(error.message, sessionToken = connection.sessionToken))
        }
    }

    private fun endRemoteSession(reason: String) {
        if (signedInEmail.isBlank()) return
        // Suppress EOF/write failures and close every switchboard before exposing the sign-out.
        notificationConnection.lossReported.set(true)
        resetConnection(sendLogout = false)
        mutableEvents.tryEmit(MessengerEvent.SignedOut(reason))
    }

    private fun Throwable.isTransportFailure(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            if (current is IOException) return true
            val message = current.message.orEmpty().lowercase()
            if (
                "broken pipe" in message ||
                "connection reset" in message ||
                "socket closed" in message ||
                "not connected" in message ||
                "disconnected" in message
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }

    private fun nextTransactionId(): Int = transactionIds.incrementAndGet()

    private fun resetConnection(
        preserveRequests: Boolean = false,
        preserveContactPresence: Boolean = false,
        sendLogout: Boolean = false,
    ) {
        val connection = notificationConnection
        val shouldSendLogout = sendLogout && signedInEmail.isNotEmpty() && !connection.lossReported.get()
        connection.lossReported.set(true)
        synchronized(localEndpointLock) {
            notificationConnection = NotificationConnection()
            supersededLocalEndpoints.clear()
            retirementAttemptedEndpoints.clear()
            mutableSessions.value = emptyList()
        }
        connection.retirementJobs.toList().forEach(Job::cancel)
        connection.retirementJobs.clear()
        if (!preserveContactPresence) {
            knownContactPresences.clear()
            presenceAccountId = ""
        }
        restoringContactPresence = false
        initialPresenceSync = false
        mutableAuthoritativeContactRequests.value = null
        mutableAuthoritativeGroupInvitations.value = null
        if (!preserveRequests) {
            mutableContactRequests.value = emptyList()
            mutableGroupInvitations.value = emptyList()
            requestsAccountId = ""
        }
        offlineReceiverJob?.cancel()
        offlineReceiverJob = null
        offlineRefreshRequests?.close()
        offlineRefreshRequests = null
        offlineServer = ""
        offlineTicket = ""
        addressBookRefreshJob?.cancel()
        addressBookRefreshJob = null
        addressBookFollowupJob?.cancel()
        addressBookFollowupJob = null
        addressBookRefreshRequests?.close()
        addressBookRefreshRequests = null
        addressBookServer = ""
        addressBookTicket = ""
        currentDisplayName = ""
        subscribedContacts = emptyMap()
        pendingRosterGroups.clear()
        leftGroupIds.clear()
        handledGroupInvitations.clear()
        deletedContactIds.clear()
        inFlightContactAdds.clear()
        if (!preserveRequests) {
            mutableCategories.value = emptyList()
            favoriteCategoryGuid = null
            localCategoryOverlay = emptyMap()
        }
        circleAuthenticated = false
        receiverJob?.cancel()
        receiverJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        portalRefreshJob?.cancel()
        portalRefreshJob = null
        activeServerConfig = null
        socialServer = ""
        socialTicket = ""
        mutablePortalState.value = PortalState()
        contactTilePollJob?.cancel()
        contactTilePollJob = null
        initialContactPictureRefreshJob?.cancel()
        initialContactPictureRefreshJob = null
        initialContactPictureRefreshSignal?.cancel()
        initialContactPictureRefreshSignal = null
        connection.transactions.values.forEach { it.cancel() }
        connection.transactions.clear()
        activeSwitchboards.toList().forEach { it.closeFileTransfers(); it.close() }
        activeSwitchboards.clear()
        pictureSessions.values.forEach { it.closeFileTransfers() }
        pictureSessions.clear()
        applicationP2pPeers.values.forEach { it.closeFileTransfers() }
        applicationP2pPeers.clear()
        sharedPhotoObjects.clear()
        sharedOriginals.clear()
        photoProgressTimestamps.clear()
        mutablePhotoShares.value = emptyMap()
        mutableGameSessions.value = emptyMap()
        sharedWinks.clear()
        pendingWinks.clear()
        sharedVoiceClips.clear()
        pendingVoiceClips.clear()
        circleDeliveries.clear()
        circleSegments.clear()
        switchboards.clear()
        switchboardMutexes.clear()
        typingJobs.values.forEach(Job::cancel)
        typingJobs.clear()
        lastTypingSentAt.clear()
        contactDisplayPictureJobs.values.forEach(Job::cancel)
        contactDisplayPictureJobs.clear()
        contactDisplayPictures.clear()
        displayedContactDisplayPictureHashes.clear()
        removedContactTileHashes.clear()
        contactTileClearTokens.clear()
        contactStorageIds.clear()
        contactTileThumbnailHashes.clear()
        contactTileHashes.clear()
        contactEndpointIds.clear()
        contactEndpointWaiters.values.forEach { it.cancel() }
        contactEndpointWaiters.clear()
        signedInEmail = ""
        signedInAtMillis = 0L
        signedInStorageAccount = ""
        signedInIdentity = null
        currentSessionToken = null
        machineGuid = ""
        accountSessionsReceived?.completeExceptionally(LiveMsnpException("This session has already ended."))
        accountSessionsReceived = null
        mutableSessions.value = emptyList()
        currentPresence = Presence.Online
        currentPersonalMessage = ""
        synchronized(mediaStateLock) {
            currentMedia = null
            mediaStateVersion++
        }
        storagePersonalStatus = null
        storagePersonalStatusConfirmed = false
        receivedLivePersonalMessage = false
        storageServer = ""
        storageOwnerCid = "0"
        contactTileHosts = emptyList()
        notificationServerHost = ""
        storageTicket = ""
        storageProfileResourceId = null
        lastUploadedPictureMapping = null
        localDisplayPicture = null
        lastAdvertisedDisplayPictureHash = null
        ownPresencePicture = null
        ownPresencePicturePending = false
        ownPictureSourceEndpoint = null
        ownPresenceSourceHint = null
        ownAnnouncedEndpoints = emptyList()
        ownPresencePictureReceived?.cancel()
        ownPresencePictureReceived = null
        ignoredOwnPresencePicture = null
        downloadedOwnPicture = null
        ownPictureDownload?.cancel()
        ownPictureDownload = null
        mutablePictureStorageIssue.value = null
        switchboardFallbackPort = DEFAULT_SWITCHBOARD_PORT
        if (shouldSendLogout) {
            transport.closeGracefully(Msnp18Protocol.logout())
        } else {
            transport.close()
        }
        mutableContacts.value = emptyList()
        mutableMessages.value = emptyMap()
        mutableTyping.value = emptyMap()
    }

    private fun MsnpCommand.toProtocolError(): Exception = when (verb.toIntOrNull()) {
        911 -> CredentialsRejectedException("The community server rejected these credentials.")
        500, 601, 910, 921 -> LiveMsnpException("The community server is unavailable.")
        else -> LiveMsnpException("The community server returned MSNP error $verb.")
    }

    private fun pictureTrace(message: String) {
        if (BuildConfig.DEBUG) runCatching { Log.i("MsnpPicture", message) }
    }

    private data class SsoChallenge(val policy: String, val nonce: String)

    private data class SignInData(
        val addressBook: AddressBookSnapshot,
        val storage: StorageSignInData,
    )

    private data class StorageSignInData(
        val profile: StorageProfile?,
        val picture: ByteArray?,
        val available: Boolean,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as StorageSignInData

            if (available != other.available) return false
            if (profile != other.profile) return false
            if (!picture.contentEquals(other.picture)) return false

            return true
        }

        override fun hashCode(): Int {
            var result = available.hashCode()
            result = 31 * result + (profile?.hashCode() ?: 0)
            result = 31 * result + (picture?.contentHashCode() ?: 0)
            return result
        }
    }

    private companion object {
        const val MAX_NOTIFICATION_REDIRECTS = 5
        const val MAX_CONTACTS_PER_ADL = 150
        const val DEFAULT_SWITCHBOARD_PORT = 1864
        const val NOTIFICATION_TRANSACTION_TIMEOUT_MILLIS = 15_000L
        const val STALE_ENDPOINT_RETIREMENT_TIMEOUT_MILLIS = 5_000L
        const val TYPING_SEND_INTERVAL_MILLIS = 5_000L
        const val TYPING_DISPLAY_MILLIS = 6_000L
        const val NOTIFICATION_HEARTBEAT_MILLIS = 45_000L
        const val MAX_DISPLAY_PICTURE_BYTES = org.aralozkaya.msngr.protocol.DisplayPictureLimits.MAX_BYTES
        const val MAX_CONTACT_TILE_BYTES = 1024 * 1024
        const val DISPLAY_PICTURE_ENDPOINT_TIMEOUT_MILLIS = 500L
        const val MAX_CONCURRENT_DISPLAY_PICTURE_REQUESTS = 6
        const val CONTACT_TILE_POLL_INTERVAL_MILLIS = 2_000L
        const val INITIAL_CONTACT_PICTURE_REFRESH_DELAY_MILLIS = 5_000L
        const val NO_DISPLAY_PICTURE_OBJECT = "0"
        val ENDPOINT_DATA_ID = Regex(
            "<EndpointData\\s+[^>]*id=\"\\{?([^}\"]+)\\}?\"",
            RegexOption.IGNORE_CASE,
        )
    }
}

private class LiveMsnpException(message: String, cause: Throwable? = null) : Exception(message, cause)

internal data class SsoToken(
    val ticket: String,
    val response: String,
    val contactsTicket: String,
    val storageTicket: String,
    val offlineTicket: String = "",
    val socialTicket: String = "",
)

/** Windows Live ID RST request and MSNP18 RPS proof generation. */
private object MsnpSsoAuthenticator {
    private const val SOAP_ACTION =
        "http://schemas.xmlsoap.org/ws/2004/04/security/trust/RST/Issue"
    private const val MESSENGER_DOMAIN = "messengerclear.live.com"
    private const val CONTACTS_DOMAIN = "contacts.msn.com"
    private const val STORAGE_DOMAIN = "storage.live.com"
    private val secureRandom = SecureRandom()

    suspend fun authenticate(
        host: String,
        email: String,
        password: String,
        policy: String,
        nonce: String,
    ): SsoToken = withContext(Dispatchers.IO) {
        val body = buildRequest(email, password, policy)
        val endpoints = MsnpClientConfigService.candidateServiceEndpoints(host, "/RST.srf")
        if (endpoints.isEmpty()) {
            throw LiveMsnpException("The authentication service host is not configured.")
        }

        try {
            MsnpClientConfigService.withServiceEndpointFallback(endpoints) { endpointUrl ->
                val (status, response, bodyReadFailure) = postSoapEnvelope(endpointUrl, SOAP_ACTION, body, HTTP_TIMEOUT_MILLIS)
                val responseBody = response.orEmpty()
                if (status !in 200..299) {
                    val detail = responseBody.xmlText("faultstring")
                        .ifBlank { "The authentication service rejected these credentials." }
                    if (status == HttpURLConnection.HTTP_UNAUTHORIZED) throw CredentialsRejectedException(detail, bodyReadFailure)
                    throw LiveMsnpException(detail, bodyReadFailure)
                }

                val credentials = parseSsoCredentials(responseBody)
                val credential = credentials[MESSENGER_DOMAIN]
                    ?.takeIf { it.ticket.isNotBlank() && it.secret.isNotBlank() }
                    ?: throw LiveMsnpException(
                        "The authentication service did not return a Messenger credential.",
                    )
                val contactsTicket = credentials[CONTACTS_DOMAIN]
                    ?.ticket
                    ?.takeIf(String::isNotBlank)
                    ?: throw LiveMsnpException(
                        "The authentication service did not return an address-book credential.",
                    )
                val storageTicket = credentials[STORAGE_DOMAIN]
                    ?.ticket
                    ?.takeIf(String::isNotBlank)
                    ?: throw LiveMsnpException(
                        "The authentication service did not return a storage credential.",
                    )
                SsoToken(
                    ticket = credential.ticket,
                    response = createRpsResponse(credential.secret, nonce),
                    contactsTicket = contactsTicket,
                    storageTicket = storageTicket,
                    offlineTicket = credentials["messenger.msn.com"]?.ticket
                        ?.takeIf(String::isNotBlank)
                        ?: throw LiveMsnpException("The authentication service did not return an offline-message credential."),
                    socialTicket = credentials["sup.live.com"]?.ticket
                        ?.takeIf(String::isNotBlank)
                        ?: contactsTicket,
                )
            }
        } catch (error: CredentialsRejectedException) {
            throw error
        } catch (error: LiveMsnpException) {
            throw error
        } catch (error: Exception) {
            throw LiveMsnpException("Could not authenticate with the community service.", error)
        }
    }

    fun buildRequest(email: String, password: String, policy: String): String {
        val requests = listOf(
            Triple(1, MESSENGER_DOMAIN, policy),
            Triple(2, "messenger.msn.com", "?id=507"),
            Triple(3, "contacts.msn.com", "MBI"),
            Triple(4, "messengersecure.live.com", "MBI_SSL"),
            Triple(5, STORAGE_DOMAIN, "MBI"),
            Triple(6, "sup.live.com", "MBI"),
        ).joinToString(separator = "") { (id, domain, policyReference) ->
            """
            <wst:RequestSecurityToken Id="RST$id">
              <wst:RequestType>http://schemas.xmlsoap.org/ws/2004/04/security/trust/Issue</wst:RequestType>
              <wsp:AppliesTo><wsa:EndpointReference><wsa:Address>${domain.escapeXml()}</wsa:Address></wsa:EndpointReference></wsp:AppliesTo>
              <wsse:PolicyReference URI="${policyReference.escapeXml()}"></wsse:PolicyReference>
            </wst:RequestSecurityToken>
            """.trimIndent()
        }
        return """
            <?xml version="1.0" encoding="utf-8"?>
            <Envelope xmlns="http://schemas.xmlsoap.org/soap/envelope/"
              xmlns:wsse="http://schemas.xmlsoap.org/ws/2003/06/secext"
              xmlns:wsp="http://schemas.xmlsoap.org/ws/2002/12/policy"
              xmlns:wsa="http://schemas.xmlsoap.org/ws/2004/03/addressing"
              xmlns:wst="http://schemas.xmlsoap.org/ws/2004/04/trust">
              <Header>
                <ps:AuthInfo xmlns:ps="http://schemas.microsoft.com/Passport/SoapServices/PPCRL" Id="PPAuthInfo">
                  <ps:HostingApp>{7108E71A-9926-4FCB-BCC9-9A9D3F32E423}</ps:HostingApp>
                  <ps:BinaryVersion>4</ps:BinaryVersion><ps:UIVersion>1</ps:UIVersion>
                  <ps:Cookies></ps:Cookies><ps:RequestParams>AQAAAAIAAABsYwQAAAAxMDMz</ps:RequestParams>
                </ps:AuthInfo>
                <wsse:Security><wsse:UsernameToken Id="user">
                  <wsse:Username>${email.escapeXml()}</wsse:Username>
                  <wsse:Password>${password.take(16).escapeXml()}</wsse:Password>
                </wsse:UsernameToken></wsse:Security>
              </Header>
              <Body>
                <ps:RequestMultipleSecurityTokens xmlns:ps="http://schemas.microsoft.com/Passport/SoapServices/PPCRL" Id="RSTS">
                  <wst:RequestSecurityToken Id="RST0">
                    <wst:RequestType>http://schemas.xmlsoap.org/ws/2004/04/security/trust/Issue</wst:RequestType>
                    <wsp:AppliesTo><wsa:EndpointReference><wsa:Address>http://Passport.NET/tb</wsa:Address></wsa:EndpointReference></wsp:AppliesTo>
                  </wst:RequestSecurityToken>
                  $requests
                </ps:RequestMultipleSecurityTokens>
              </Body>
            </Envelope>
        """.trimIndent().trimStart()
    }

    fun parseTickets(xml: String): Map<String, String> =
        parseSsoCredentials(xml).mapValues { it.value.ticket }

    private fun parseSsoCredentials(xml: String): Map<String, MessengerCredential> {
        val document = parseProtocolXml(xml)
        val responses = document.getElementsByTagNameNS("*", "RequestSecurityTokenResponse")
        val credentials = mutableMapOf<String, MessengerCredential>()
        for (index in 0 until responses.length) {
            val response = responses.item(index) as? Element ?: continue
            val address = response.firstText("Address")
            val ticket = response.firstText("BinarySecurityToken")
            val secret = response.firstText("BinarySecret")
            if (address.isNotBlank() && ticket.isNotBlank()) {
                credentials[address] = MessengerCredential(ticket, secret)
            }
        }
        if (credentials.isNotEmpty()) return credentials
        val fault = document.documentElement.firstText("faultstring")
        throw LiveMsnpException(fault.ifBlank {
            "The authentication service returned an invalid response."
        })
    }

    private fun createRpsResponse(encodedSecret: String, nonce: String): String {
        val secret = Base64.decode(encodedSecret, Base64.DEFAULT)
        val hashKey = deriveKey(secret, "SESSION KEY HASH")
        val encryptionKey = deriveKey(secret, "SESSION KEY ENCRYPTION")
        val nonceBytes = nonce.toByteArray(StandardCharsets.UTF_8)
        val paddingLength = 8 - (nonceBytes.size % 8)
        val paddedNonce = nonceBytes + ByteArray(paddingLength) { paddingLength.toByte() }
        val iv = ByteArray(8).also(secureRandom::nextBytes)
        val hash = hmacSha1(hashKey, nonceBytes)
        val cipher = Cipher.getInstance("DESede/CBC/NoPadding").run {
            init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(encryptionKey, "DESede"),
                IvParameterSpec(iv),
            )
            doFinal(paddedNonce)
        }
        val header = ByteBuffer.allocate(7 * Int.SIZE_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(28)
            .putInt(1)
            .putInt(0x6603)
            .putInt(0x8004)
            .putInt(iv.size)
            .putInt(hash.size)
            .putInt(cipher.size)
            .array()
        val response = ByteArrayOutputStream().use {
            it.write(header)
            it.write(iv)
            it.write(hash)
            it.write(cipher)
            it.toByteArray()
        }
        return Base64.encodeToString(response, Base64.NO_WRAP)
    }

    private fun deriveKey(key: ByteArray, data: String): ByteArray {
        val magic = "WS-SecureConversation".toByteArray(StandardCharsets.UTF_8)
        val value = data.toByteArray(StandardCharsets.UTF_8)
        val hash1 = hmacSha1(key, magic + value)
        val hash2 = hmacSha1(key, hash1 + magic + value)
        val hash3 = hmacSha1(key, hash1)
        val hash4 = hmacSha1(key, hash3 + magic + value)
        return hash2 + hash4.copyOf(4)
    }

    private fun hmacSha1(key: ByteArray, value: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA1").run {
            init(SecretKeySpec(key, "HmacSHA1"))
            doFinal(value)
        }

    private data class MessengerCredential(val ticket: String, val secret: String)

    private const val HTTP_TIMEOUT_MILLIS = 10_000
}

private fun String.normalizedHost(): String = trim()
    .removePrefix("https://")
    .removePrefix("http://")
    .substringBefore('/')

private fun String.parseNotificationEndpoint(defaultPort: Int): Pair<String, Int> {
    val value = trim()
    val separator = value.lastIndexOf(':')
    if (separator <= 0) return value to defaultPort
    val parsedPort = value.substring(separator + 1).toIntOrNull() ?: return value to defaultPort
    return value.substring(0, separator) to parsedPort
}

private fun String.identityNetworkId(): Int? {
    val withoutEndpoint = substringBefore(';')
    val prefix = withoutEndpoint.substringBefore(':', missingDelimiterValue = "")
    return prefix.toIntOrNull()
}

private fun String.normalizedIdentity(): String {
    val withoutEndpoint = substringBefore(';')
    val prefix = withoutEndpoint.substringBefore(':', missingDelimiterValue = "")
    return if (prefix.toIntOrNull() != null) withoutEndpoint.substringAfter(':') else withoutEndpoint
}

private fun String.decodeMsnpValue(): String = runCatching {
    URLDecoder.decode(this, StandardCharsets.UTF_8.name())
}.getOrDefault(this)

private fun Element.firstText(localName: String): String =
    getElementsByTagNameNS("*", localName).item(0)?.textContent.orEmpty().trim()

private fun String.xmlText(localName: String): String = runCatching {
    val document = parseProtocolXml(this)
    document.documentElement.firstText(localName)
}.getOrDefault("")

internal fun buildMsnpSsoRequest(
    email: String,
    password: String,
    policy: String,
): String = MsnpSsoAuthenticator.buildRequest(email, password, policy)

internal fun parseMsnpSsoTickets(xml: String): Map<String, String> =
    MsnpSsoAuthenticator.parseTickets(xml)

private suspend fun fetchRemoteDisplayPicture(url: String, maxBytes: Int): ByteArray? =
    withContext(Dispatchers.IO) {
        val parsed = runCatching { URL(url) }.getOrNull() ?: return@withContext null
        if (parsed.protocol !in setOf("http", "https")) return@withContext null
        val connection = (parsed.openConnection() as? HttpURLConnection)
            ?: return@withContext null
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("User-Agent", "MSNMSGR/14.0.8117.0416")
            if (connection.responseCode !in 200..299) return@withContext null
            val declaredLength = connection.contentLengthLong
            if (declaredLength > maxBytes) return@withContext null
            connection.inputStream.use { input ->
                val initialCapacity = declaredLength
                    .takeIf { it in 1..maxBytes.toLong() }
                    ?.toInt()
                    ?: (8 * 1024)
                val output = ByteArrayOutputStream(initialCapacity)
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > maxBytes) return@withContext null
                    output.write(buffer, 0, count)
                }
                output.toByteArray().takeIf(ByteArray::isNotEmpty)
            }
        } finally {
            connection.disconnect()
        }
    }

private fun ByteArray.toImageDataUri(): String {
    val mimeType = when {
        hasPngSignature() -> "image/png"
        size >= 3 && this[0] == 0xFF.toByte() && this[1] == 0xD8.toByte() &&
            this[2] == 0xFF.toByte() -> "image/jpeg"
        size >= 6 && String(this, 0, 6, StandardCharsets.US_ASCII).startsWith("GIF") -> "image/gif"
        else -> "image/*"
    }
    return "data:$mimeType;base64,${MsnBase64.encode(this)}"
}

private fun ByteArray.hasPngSignature(): Boolean = size >= 8 &&
    this[0] == 0x89.toByte() && this[1] == 0x50.toByte() &&
    this[2] == 0x4E.toByte() && this[3] == 0x47.toByte() &&
    this[4] == 0x0D.toByte() && this[5] == 0x0A.toByte() &&
    this[6] == 0x1A.toByte() && this[7] == 0x0A.toByte()

private fun monotonicMillis(): Long = System.nanoTime() / 1_000_000L

private fun String.httpHostOrNull(): String? = trim()
    .removePrefix("https://")
    .removePrefix("http://")
    .substringBefore('/')
    .substringBefore(':')
    .takeIf { host ->
        host.isNotEmpty() && host.all { it.isLetterOrDigit() || it == '.' || it == '-' }
    }

private fun String.serviceOriginOrNull(): String? {
    val trimmed = trim()
    if (trimmed.isEmpty()) return null
    val hasScheme = trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    if (hasScheme) {
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return httpHostOrNull()
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return httpHostOrNull()
        val portSuffix = if (uri.port > 0) ":${uri.port}" else ""
        return "${uri.scheme.lowercase()}://$host$portSuffix"
    }
    if ("://" !in trimmed) {
        val uri = runCatching { java.net.URI("http://${trimmed.trimStart('/')}") }.getOrNull()
        val host = uri?.host?.takeIf { it.isNotBlank() }
        if (host != null && uri.port != 1863) {
            val portSuffix = if (uri.port > 0) ":${uri.port}" else ""
            return "$host$portSuffix"
        }
    }
    return httpHostOrNull()
}

private fun MsnpCommand.isInitialDataNotification(): Boolean = payload
    ?.toString(StandardCharsets.UTF_8)
    ?.contains(INITIAL_DATA_NOTIFICATION_CONTENT_TYPE, ignoreCase = true)
    ?: false

private const val INITIAL_DATA_NOTIFICATION_CONTENT_TYPE =
    "text/x-msmsgsinitialmdatanotification"

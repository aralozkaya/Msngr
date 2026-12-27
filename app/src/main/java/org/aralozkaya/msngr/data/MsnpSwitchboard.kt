package org.aralozkaya.msngr.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.aralozkaya.msngr.MessengerPlusTextCodec
import org.aralozkaya.msngr.NativeTextStyle
import org.aralozkaya.msngr.protocol.InkDrawing
import org.aralozkaya.msngr.protocol.MsnDisplayPicture
import org.aralozkaya.msngr.protocol.MsnInkCodec
import org.aralozkaya.msngr.protocol.MessageNotSubmittedException
import org.aralozkaya.msngr.protocol.Msnp18Protocol
import org.aralozkaya.msngr.protocol.MsnpCommand
import org.aralozkaya.msngr.protocol.MsnpTransport
import org.aralozkaya.msngr.protocol.WriteAwareMsnpTransport
import org.aralozkaya.msngr.trimMessengerPlusWhitespace
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal data class SwitchboardInvitation(
    val host: String,
    val port: Int,
    val authKey: String,
    val sessionId: String? = null,
    val inviterEmail: String? = null,
)

internal sealed interface SwitchboardEvent {
    data class PhotosChanged(val senderEmail: String, val share: PhotoShare) : SwitchboardEvent
    data class GameChanged(val senderEmail: String, val session: GameSession) : SwitchboardEvent
    data class FileChanged(val senderEmail: String, val transfer: FileTransfer) : SwitchboardEvent
    data object ContactResolved : SwitchboardEvent
    data class Text(val senderEmail: String, val text: String, val style: NativeTextStyle = NativeTextStyle()) : SwitchboardEvent
    data class Ink(val senderEmail: String, val drawing: InkDrawing) : SwitchboardEvent
    data class VoiceClipOffered(val senderEmail: String, val metadata: MsnDisplayPicture) : SwitchboardEvent
    data class VoiceClipReceived(val senderEmail: String, val metadata: MsnDisplayPicture, val bytes: ByteArray) : SwitchboardEvent
    data class WinkOffered(val senderEmail: String, val metadata: MsnDisplayPicture) : SwitchboardEvent
    data class WinkReceived(val senderEmail: String, val metadata: MsnDisplayPicture, val bytes: ByteArray) : SwitchboardEvent
    data class Typing(val senderEmail: String) : SwitchboardEvent
    data class Nudge(val senderEmail: String) : SwitchboardEvent
    data class DisplayPicture(val senderEmail: String, val bytes: ByteArray) : SwitchboardEvent
    data class DisplayPictureDeclined(val senderEmail: String, val picture: MsnDisplayPicture) : SwitchboardEvent
    data object Closed : SwitchboardEvent
}

/** A single MSNP18 one-to-one switchboard connection. */
internal class MsnpSwitchboardSession(
    private val signedInEmail: String,
    private val machineGuid: String,
    contactEmail: String,
    private val invitation: SwitchboardInvitation,
    private val transport: MsnpTransport,
    private val scope: CoroutineScope,
    private val eventSink: (SwitchboardEvent) -> Unit,
    private val localPicture: () -> LocalDisplayPicture? = { null },
    private val remoteEndpointId: String? = null,
    private val handshakeTimeoutMillis: Long = DEFAULT_HANDSHAKE_TIMEOUT_MILLIS,
    private val sharedPictureSession: MsnpP2pSession? = null,
    private val localVoiceClip: (String) -> LocalDisplayPicture? = { null },
    private val localWink: (String) -> LocalDisplayPicture? = { null },
    private val cachedWink: (MsnDisplayPicture) -> ByteArray? = { null },
    private val acceptWink: () -> Boolean = { true },
    private val fileDirectory: (() -> java.io.File)? = null,
    private val sharedP2pPeers: ConcurrentHashMap<String, MsnpP2pSession>? = null,
    private val localPhoto: (String, String) -> LocalDisplayPicture? = { _, _ -> null },
    private val publishPhoto: (String, LocalDisplayPicture) -> Unit = { _, _ -> },
    private val localOriginal: (String, String) -> OriginalPhoto? = { _, _ -> null },
    private val publishOriginal: (String, String, OriginalPhoto) -> Unit = { _, _, _ -> },
    private val onPhotoObjectProgress: (String, Long, Long) -> Unit = { _, _, _ -> },
    private val onContactEndpoint: (String, String) -> Unit = { _, _ -> },
    private val onP2pPacketQueued: ((ByteArray) -> Unit)? = null,
) : AutoCloseable {
    // A sibling endpoint can invite us before it calls the conversation's contact.
    @Volatile var contactEmail: String = contactEmail.normalizedSwitchboardIdentity()
        private set
    @Volatile private var latestContactEndpointId: String? = remoteEndpointId?.let(::normalizeEndpointId)
    internal val isClosed: Boolean get() = closed.get()
    private val transactionIds = AtomicInteger(0)
    private val sendMutex = Mutex()
    private val closed = AtomicBoolean(false)
    private val participants = mutableSetOf<String>()
    private data class OutgoingPicturePacket(
        val destination: String,
        val bytes: ByteArray,
        val delivered: CompletableDeferred<Unit>? = null,
        val onDiscarded: (() -> Unit)? = null,
    )
    private class PacketDiscardHook(val onDiscarded: () -> Unit) :
        kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<PacketDiscardHook>
    }
    private val outgoingP2pPackets = Channel<OutgoingPicturePacket>(Channel.UNLIMITED,
        onUndeliveredElement = {
            it.onDiscarded?.invoke()
            it.delivered?.completeExceptionally(UnsentP2pPacketException())
        })
    private val otherPicturePeers = ConcurrentHashMap<String, MsnpP2pSession>()
    private val routedDestinations = ConcurrentHashMap<MsnpP2pSession, String>()
    private data class DeferredBinding(val destination: String, val routeSeq: Long)
    private val deferredBindings = ConcurrentHashMap<MsnpP2pSession, DeferredBinding>()
    private data class WinkRetryTarget(val peer: MsnpP2pSession, val destination: String, val offerRouteSeq: Long)
    private val winkPeers = LinkedHashMap<Pair<String, String>, WinkRetryTarget>()
    private val winkSenderPeers = HashMap<String, WinkRetryTarget>()
    private val pendingOwnMessages = ArrayDeque<MsnpCommand>()
    private data class PendingObjectFetchKey(val peer: MsnpP2pSession, val sha1d: String)
    private data class PendingObjectFetch(
        val peer: MsnpP2pSession,
        val destination: String,
        val reserved: ReservedObjectRequest,
        val state: AtomicInteger = AtomicInteger(0),
    )
    private val pendingObjectFetches = LinkedHashMap<PendingObjectFetchKey, PendingObjectFetch>()
    private val chunkAssembler = SwitchboardChunkAssembler()
    private val pendingMessageAcks = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
    private val pictureSessionLazy = lazy {
        check(this.contactEmail.isNotEmpty()) { "The switchboard has no conversation contact." }
        val create = { sharedPictureSession ?: MsnpP2pSession(
            localEmail = signedInEmail,
            remoteEmail = this.contactEmail,
            sendPacket = { packet ->
                queueP2pPacket(remoteEndpointId?.let { "${this.contactEmail};{$it}" } ?: this.contactEmail, packet)
            },
            localPicture = localPicture,
            fileDirectory = fileDirectory,
            onFileTransfer = { eventSink(SwitchboardEvent.FileChanged(this.contactEmail, it)) },
            onPhotoShare = { eventSink(SwitchboardEvent.PhotosChanged(this.contactEmail, it)) },
            onGameSession = { eventSink(SwitchboardEvent.GameChanged(this.contactEmail, it)) },
            localPhoto = { localPhoto(this.contactEmail, it) }, publishPhoto = { publishPhoto(this.contactEmail, it) },
            localOriginal = { localOriginal(this.contactEmail, it) }, publishOriginal = { id, original -> publishOriginal(this.contactEmail, id, original) },
            onDisplayPicture = { bytes ->
                eventSink(SwitchboardEvent.DisplayPicture(this.contactEmail, bytes))
            },
            localEndpointId = machineGuid,
            remoteEndpointId = remoteEndpointId,
            localVoiceClip = localVoiceClip,
            localWink = localWink,
            onWink = { metadata, bytes -> eventSink(SwitchboardEvent.WinkReceived(this.contactEmail, metadata, bytes)) },
            onVoiceClip = { metadata, bytes -> eventSink(SwitchboardEvent.VoiceClipReceived(this.contactEmail, metadata, bytes)) },
            onPhotoObjectProgress = onPhotoObjectProgress,
            onDisplayPictureDeclined = { picture ->
                eventSink(SwitchboardEvent.DisplayPictureDeclined(this.contactEmail, picture))
            },
            sendPacketActive = { !closed.get() },
        ) }
        val identity = remoteEndpointId?.let { "${this.contactEmail};{${normalizeEndpointId(it)}}" } ?: this.contactEmail
        sharedP2pPeers?.computeIfAbsent(identity) { create() } ?: create()
    }
    internal val pictureSession: MsnpP2pSession get() = pictureSessionLazy.value

    private var initialPrimaryPeer: MsnpP2pSession? = null
    private var initialPrimarySeq: Long = 0L

    init {
        registerInitialPrimaryFallback()
    }

    private fun registerInitialPrimaryFallback() {
        if (initialPrimaryPeer != null || closed.get()) return
        val existingPrimary = sharedPictureSession ?: if (this.contactEmail.isNotEmpty()) {
            val identity = remoteEndpointId?.let { "${this.contactEmail};{${normalizeEndpointId(it)}}" } ?: this.contactEmail
            sharedP2pPeers?.get(identity)
        } else null
        if (existingPrimary != null) {
            initialPrimaryPeer = existingPrimary
            initialPrimarySeq = existingPrimary.registerFallbackPacketSender(
                owner = this,
                destination = existingPrimary.destination,
                sender = { queueP2pPacket(existingPrimary.destination, it) },
                isActive = { !closed.get() },
                observedRoute = true,
            )
        }
    }

    private fun recordWinkRetryTarget(sender: String, sha1d: String, peer: MsnpP2pSession, destination: String) {
        synchronized(winkPeers) {
            val target = WinkRetryTarget(peer, destination, peer.currentRouteSeq())
            val key = sender to sha1d
            winkPeers.remove(key)
            if (winkPeers.size >= MAX_PENDING_OWN_MESSAGES) {
                winkPeers.keys.firstOrNull()?.let(winkPeers::remove)
            }
            winkPeers[key] = target
            winkSenderPeers[sender] = target
        }
    }

    private fun enqueuePendingObjectFetch(
        peer: MsnpP2pSession,
        destination: String,
        metadata: MsnDisplayPicture,
        isVoiceClip: Boolean,
    ) {
        if (isVoiceClip) {
            require(metadata.objectType == 11 &&
                metadata.size in 1..org.aralozkaya.msngr.protocol.MsnVoiceClip.MAX_WAV_BYTES)
        }
        val key = PendingObjectFetchKey(peer, metadata.sha1d)
        val offeredAtNanos = System.nanoTime()
        synchronized(pendingObjectFetches) {
            if (closed.get() || pendingObjectFetches.containsKey(key)) return
            val reserved = peer.reserveObjectRequest(
                metadata,
                createdAtNanos = offeredAtNanos,
                pinUntilReady = true,
            ) ?: return
            pendingObjectFetches[key] = PendingObjectFetch(peer, destination, reserved)
        }
    }

    // Keep non-file primary ownership on the established board while a replacement waits for ANS.
    private fun bindSender(peer: MsnpP2pSession, destination: String = peer.destination) {
        if (senderReady && !closed.get()) {
            peer.bindPacketSender(this, destination, { queueP2pPacket(destination, it) }, { !closed.get() })
        } else if (!closed.get()) {
            val seq = peer.registerFallbackPacketSender(
                owner = this,
                destination = destination,
                sender = { queueP2pPacket(destination, it) },
                isActive = { !closed.get() },
                observedRoute = true,
            )
            deferredBindings[peer] = DeferredBinding(destination, seq)
        }
    }

    private suspend fun <T> withReplySender(peer: MsnpP2pSession, block: suspend () -> T): T =
        if (senderReady) block() else {
            val dest = deferredBindings[peer]?.destination ?: routedDestinations[peer] ?: peer.destination
            peer.withPacketSender({ queueP2pPacket(dest, it) }, block)
        }

    @Volatile private var receiverJob: Job? = null
    @Volatile private var p2pSenderJob: Job? = null
    @Volatile private var objectFetchJob: Job? = null
    private val releasePendingObjectFetchReservations = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
    @Volatile private var senderReady = false

    suspend fun connect() {
        check(!closed.get()) { "The switchboard is closed." }
        registerInitialPrimaryFallback()
        try {
            transport.connect(invitation.host, invitation.port)
            if (closed.get()) {
                // A concurrent close may have run before connect published the socket.
                transport.close()
                throw SwitchboardException("The switchboard is closed.")
            }
            // A queued send holds the account lock. Keep the TCP idle limit even
            // when the entire handshake step has a longer deadline.
            transport.setReadTimeout(handshakeTimeoutMillis.coerceIn(1L, MAX_HANDSHAKE_IDLE_MILLIS).toInt())
            if (invitation.sessionId == null) connectOutgoing() else connectIncoming()
            check(!closed.get()) { "The switchboard is closed." }
            transport.setReadTimeout(0)
        } catch (error: Throwable) {
            close()
            throw error
        }
        p2pSenderJob = scope.launch {
            try {
                for (packet in outgoingP2pPackets) {
                    if (closed.get()) {
                        packet.onDiscarded?.invoke()
                        packet.delivered?.completeExceptionally(UnsentP2pPacketException())
                        continue
                    }
                    try { sendP2pPacket(packet); packet.delivered?.complete(Unit) }
                    catch (error: Exception) { packet.delivered?.completeExceptionally(error); throw error }
                }
            } catch (error: Exception) {
                runCatching { if (org.aralozkaya.msngr.BuildConfig.DEBUG) android.util.Log.i("MsnpP2p", "Switchboard send ended: ${error.javaClass.simpleName}") }
                close()
            }
        }
        if (closed.get()) p2pSenderJob?.cancel()
        senderReady = true
        val boundPeers = deferredBindings.keys.toSet()
        deferredBindings.forEach { (peer, deferred) ->
            if (!closed.get()) {
                peer.promotePacketSender(
                    owner = this,
                    destination = deferred.destination,
                    routeSeq = deferred.routeSeq,
                    sender = { queueP2pPacket(deferred.destination, it) },
                    isActive = { !closed.get() },
                )
            }
        }
        deferredBindings.clear()
        if (contactEmail.isNotEmpty()) {
            val primary = pictureSession
            if (primary !in boundPeers) {
                if (primary === initialPrimaryPeer) {
                    primary.promotePacketSender(
                        owner = this,
                        destination = primary.destination,
                        routeSeq = initialPrimarySeq,
                        sender = { queueP2pPacket(primary.destination, it) },
                        isActive = { !closed.get() },
                    )
                } else {
                    bindSender(primary)
                }
            }
        }
        val trackedFetches: List<PendingObjectFetch>
        val releaseUnsent: (() -> Unit)?
        synchronized(pendingObjectFetches) {
            trackedFetches = pendingObjectFetches.values.toList()
            pendingObjectFetches.clear()
            if (closed.get() || trackedFetches.isEmpty()) {
                trackedFetches.forEach { fetch ->
                    if (fetch.state.compareAndSet(0, 2)) fetch.peer.releaseObjectRequest(fetch.reserved)
                }
                releaseUnsent = null
            } else {
                trackedFetches.forEach { fetch ->
                    fetch.peer.unpinObjectRequest(fetch.reserved)
                }
                val hook: () -> Unit = {
                    for (fetch in trackedFetches) {
                        if (fetch.state.compareAndSet(0, 2)) {
                            fetch.peer.releaseObjectRequest(fetch.reserved)
                        }
                    }
                }
                releasePendingObjectFetchReservations.set(hook)
                releaseUnsent = hook
            }
        }
        receiverJob = scope.launch {
            try {
                while (isActive && !closed.get()) handle(transport.receive())
            } catch (error: Exception) {
                runCatching { if (org.aralozkaya.msngr.BuildConfig.DEBUG) android.util.Log.i("MsnpP2p", "Switchboard receive ended: ${error.javaClass.simpleName}") }
                // A closed switchboard is normal after the remote participant leaves.
            } finally {
                close()
            }
        }
        if (closed.get()) receiverJob?.cancel()
        if (releaseUnsent != null) {
            val job = scope.launch {
                for (fetch in trackedFetches) {
                    if (!isActive || closed.get()) break
                    if (!fetch.state.compareAndSet(0, 1)) continue
                    var sent = false
                    try {
                        fetch.peer.withPacketSender({ queueP2pPacket(fetch.destination, it) }) {
                            kotlinx.coroutines.withContext(PacketDiscardHook { fetch.peer.releaseObjectRequest(fetch.reserved) }) {
                                fetch.peer.sendReservedObjectRequest(fetch.reserved)
                            }
                        }
                        sent = true
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        if (!sent) fetch.peer.releaseObjectRequest(fetch.reserved)
                        throw cancel
                    } catch (_: Exception) {
                        if (!sent) fetch.peer.releaseObjectRequest(fetch.reserved)
                    }
                }
            }
            job.invokeOnCompletion {
                releasePendingObjectFetchReservations.compareAndSet(releaseUnsent, null)
                releaseUnsent()
            }
            objectFetchJob = job
            if (closed.get()) {
                job.cancel()
                releaseUnsent()
            }
        }
    }

    suspend fun sendText(text: String, style: NativeTextStyle = NativeTextStyle()) {
        val encoded = MessengerPlusTextCodec.normalizeProfileMarkupForChat(text)
        val normalized = if (org.aralozkaya.msngr.protocol.MsnEmotionSound.parse(encoded) != null) encoded
            else encoded.trimMessengerPlusWhitespace().text
        if (normalized.isEmpty()) return
        sendPayload(Msnp18Protocol.textPayload(normalized, style), acknowledgement = "A")
    }

    suspend fun sendTyping() {
        sendPayload(Msnp18Protocol.typingPayload(signedInEmail), acknowledgement = "U")
    }

    suspend fun sendNudge() {
        sendPayload(Msnp18Protocol.nudgePayload(), acknowledgement = "N")
    }

    suspend fun sendInk(drawing: InkDrawing, useGif: Boolean = false) {
        val payloads = Msnp18Protocol.inkPayloads(drawing = drawing, useGif = useGif)
        for (payload in payloads) {
            sendPayload(payload, acknowledgement = "A")
        }
    }

    suspend fun requestPhotoOriginal(shareId: String, photo: SharedPhoto): String = requireNotNull(photoPeer(shareId)).requestPhotoOriginal(photo)
    suspend fun startPhotos(items: List<PhotoToShare>, shareId: String? = null): String =
        (shareId?.let { requireNotNull(photoPeer(it)) } ?: pictureSession).startPhotos(items)
    fun hasPhotoShare(id: String): Boolean = applicationPeers().any { it.hasPhotoShare(id) }
    suspend fun acceptPhotos(id: String) { requireNotNull(photoPeer(id)).acceptPhotos(id) }
    suspend fun stopPhotos(id: String) { photoPeer(id)?.stopPhotos(id) }
    suspend fun selectPhoto(id: String, photoId: String) { photoPeer(id)?.selectPhoto(id, photoId) }
    private fun photoPeer(id: String): MsnpP2pSession? =
        applicationPeers().firstOrNull { it.hasPhotoShare(id) }?.also(::bindApplicationPeer)

    suspend fun startGame(entry: GameCatalogEntry): String {
        val targetEndpoint = latestContactEndpointId
        val currentEndpoint = if (pictureSessionLazy.isInitialized()) {
            normalizeEndpointId(pictureSession.destination.substringAfter(';', ""))
        } else {
            remoteEndpointId?.let(::normalizeEndpointId)
        }
        val peer = if (targetEndpoint != null && targetEndpoint != currentEndpoint) {
            p2pPeer(contactEmail, targetEndpoint) ?: pictureSession
        } else {
            pictureSession
        }
        return peer.startGame(entry)
    }
    fun hasGameSession(id: String): Boolean = applicationPeers().any { it.hasGameSession(id) }
    suspend fun acceptGame(id: String) { requireNotNull(gamePeer(id)) { "This game invitation has ended." }.acceptGame(id) }
    suspend fun stopGame(id: String) { gamePeer(id)?.stopGame(id) }
    suspend fun initializeGameChannel(id: String) { gamePeer(id)?.initializeGameChannel(id) }
    suspend fun sendGameData(id: String, payload: String) { gamePeer(id)?.sendGameData(id, payload) }
    private fun gamePeer(id: String): MsnpP2pSession? =
        applicationPeers().firstOrNull { it.hasGameSession(id) }?.also(::bindApplicationPeer)

    suspend fun offerFile(file: java.io.File, name: String): String = pictureSession.offerFile(file, name)
    fun hasFileTransfer(id: String): Boolean = applicationPeers().any { it.hasFileTransfer(id) }
    suspend fun acceptFile(id: String) { requireNotNull(filePeer(id)) { "This file offer has ended." }.acceptFile(id) }
    suspend fun cancelFile(id: String) { filePeer(id)?.cancelFile(id) }
    private fun filePeer(id: String): MsnpP2pSession? =
        applicationPeers().firstOrNull { it.hasFileTransfer(id) }?.also(::bindApplicationPeer)
    private fun applicationPeers(): List<MsnpP2pSession> = initializedPicturePeers() +
        sharedP2pPeers?.values.orEmpty().filter { it.destination.substringBefore(';').equals(contactEmail, true) }
    private fun bindApplicationPeer(peer: MsnpP2pSession) {
        val dest = routedDestinations[peer] ?: peer.destination
        bindSender(peer, dest)
    }
    fun closeFileTransfers() {
        initializedPicturePeers().distinct().forEach { it.closeFileTransfers() }
    }
    private fun initializedPicturePeers(): List<MsnpP2pSession> =
        (if (pictureSessionLazy.isInitialized()) listOf(pictureSession) else emptyList()) + otherPicturePeers.values

    suspend fun sendWink(metadata: MsnDisplayPicture) {
        for (payload in org.aralozkaya.msngr.protocol.MsnWink.payloads(metadata)) sendPayload(payload, "A")
    }

    suspend fun retryWink(metadata: MsnDisplayPicture) {
        check(!closed.get()) { "The conversation is disconnected. Try again." }
        val sender = metadata.creator.normalizedSwitchboardIdentity()
        check(sender == contactEmail) { "The wink sender does not match this conversation." }
        val cached = cachedWink(metadata)
        if (cached != null) {
            eventSink(SwitchboardEvent.WinkReceived(sender, metadata, cached))
        } else {
            val target = synchronized(winkPeers) {
                winkPeers[sender to metadata.sha1d] ?: winkSenderPeers[sender]
            }
            if (target != null) {
                if (target.peer.hasActiveRouteNewerThan(target.offerRouteSeq)) {
                    target.peer.requestDisplayPicture(metadata, retry = true)
                } else {
                    target.peer.withPacketSender({ queueP2pPacket(target.destination, it) }) {
                        target.peer.requestDisplayPicture(metadata, retry = true)
                    }
                }
            } else {
                pictureSession.requestDisplayPicture(metadata, retry = true)
            }
        }
    }

    suspend fun sendVoiceClip(metadata: MsnDisplayPicture) {
        sendPayload(Msnp18Protocol.voiceClipPayload(metadata), acknowledgement = "A")
    }
    suspend fun requestDisplayPicture(picture: MsnDisplayPicture) {
        pictureSession.requestDisplayPicture(picture)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        receiverJob?.cancel()
        receiverJob = null
        objectFetchJob?.cancel()
        objectFetchJob = null
        synchronized(pendingObjectFetches) {
            pendingObjectFetches.values.forEach { fetch ->
                if (fetch.state.compareAndSet(0, 2)) fetch.peer.releaseObjectRequest(fetch.reserved)
            }
            pendingObjectFetches.clear()
            releasePendingObjectFetchReservations.getAndSet(null)?.invoke()
        }
        p2pSenderJob?.cancel()
        p2pSenderJob = null
        outgoingP2pPackets.cancel()
        pendingMessageAcks.values.forEach { it.cancel() }
        pendingMessageAcks.clear()
        transport.close()
        eventSink(SwitchboardEvent.Closed)
    }

    private suspend fun connectOutgoing() {
        val authTransaction = nextTransactionId()
        send(
            Msnp18Protocol.switchboardAuthenticate(
                transactionId = authTransaction,
                identity = switchboardIdentity(),
                authKey = invitation.authKey,
            ),
        )
        await(authTransaction, "USR")

        // WLM 2009/MSNP18 calls its own account first so the user's other endpoints join.
        val selfInviteTransaction = nextTransactionId()
        send(Msnp18Protocol.switchboardInvite(selfInviteTransaction, signedInEmail))
        await(selfInviteTransaction, "CAL")

        if (!contactEmail.equals(signedInEmail, true)) {
            val contactInviteTransaction = nextTransactionId()
            send(Msnp18Protocol.switchboardInvite(contactInviteTransaction, contactEmail))
            await(contactInviteTransaction, "CAL")
        }
        awaitParticipant(contactEmail)
    }

    private suspend fun connectIncoming() {
        val answerTransaction = nextTransactionId()
        send(
            Msnp18Protocol.switchboardAnswer(
                transactionId = answerTransaction,
                identity = switchboardIdentity(),
                authKey = invitation.authKey,
                sessionId = checkNotNull(invitation.sessionId),
            ),
        )
        await(answerTransaction, "ANS")
    }

    private suspend fun sendPayload(payload: ByteArray, acknowledgement: String) {
        if (closed.get()) throw MessageNotSubmittedException("The switchboard is closed.")
        require(payload.size <= MAX_SWITCHBOARD_PAYLOAD_BYTES) {
            "The message is too long for an MSNP switchboard."
        }
        send(
            Msnp18Protocol.switchboardMessage(
                transactionId = nextTransactionId(),
                payload = payload,
                acknowledgement = acknowledgement,
            ),
        )
    }

    private suspend fun <T : Any> handshakeStep(timeoutMessage: String, block: suspend () -> T): T {
        val state = AtomicInteger(0) // 0 = pending, 1 = completed, 2 = timedOut
        val watchdog = scope.launch(Dispatchers.Default) {
            delay(handshakeTimeoutMillis)
            if (state.compareAndSet(0, 2)) {
                transport.close()
            }
        }
        return try {
            val response = withTimeoutOrNull(handshakeTimeoutMillis) { block() }
            if (response != null) {
                if (state.compareAndSet(0, 1)) response
                else throw SwitchboardException(timeoutMessage)
            } else {
                state.compareAndSet(0, 2)
                throw SwitchboardException(timeoutMessage)
            }
        } catch (error: SocketTimeoutException) {
            state.compareAndSet(0, 2)
            throw SwitchboardException(timeoutMessage).apply { initCause(error) }
        } catch (error: Exception) {
            if (state.get() == 2) {
                throw SwitchboardException(timeoutMessage).apply { initCause(error) }
            }
            throw error
        } finally {
            state.compareAndSet(0, 1)
            watchdog.cancel()
        }
    }

    private suspend fun await(transactionId: Int, expectedVerb: String): MsnpCommand =
        handshakeStep(if (expectedVerb == "CAL") "The chat server did not answer the invitation in time."
            else "The chat server did not answer the sign-in request in time.") {
            while (true) {
                val command = transport.receive()
                if (command.transactionId == transactionId) {
                    if (command.verb.firstOrNull()?.isDigit() == true) {
                        throw SwitchboardException("The switchboard returned MSNP error ${command.verb}.", command.verb.toIntOrNull())
                    }
                    if (command.verb == expectedVerb) return@handshakeStep command
                }
                handle(command)
            }
            error("Unreachable")
        }

    private suspend fun awaitParticipant(email: String) = handshakeStep("The contact did not join the chat in time. Try again later.") {
        val normalized = email.normalizedSwitchboardIdentity()
        while (normalized !in participants) handle(transport.receive())
    }

    private suspend fun handle(command: MsnpCommand) {
        when (command.verb) {
            "ACK" -> command.transactionId?.let { transactionId ->
                pendingMessageAcks.remove(transactionId)?.complete(Unit)
            }
            "NAK" -> command.transactionId?.let { transactionId ->
                pendingMessageAcks.remove(transactionId)?.completeExceptionally(
                    SwitchboardException("The switchboard rejected a P2P packet."),
                )
            }
            "IRO" -> command.parameters.getOrNull(2)?.let { addParticipant(it) }
            "JOI" -> command.parameters.firstOrNull()?.let { addParticipant(it) }
            "BYE" -> {
                val departed = command.parameters.firstOrNull()?.normalizedSwitchboardIdentity()
                if (departed == contactEmail.normalizedSwitchboardIdentity()) close()
            }
            "MSG" -> handleMessage(command)
            else -> if (command.verb.firstOrNull()?.isDigit() == true) {
                command.transactionId?.let { transactionId ->
                    pendingMessageAcks.remove(transactionId)?.completeExceptionally(
                        SwitchboardException("The switchboard returned MSNP error ${command.verb}."),
                    )
                }
            }
        }
    }

    private suspend fun handleMessage(command: MsnpCommand, alreadyAssembled: Boolean = false) {
        val rawSender = command.parameters.firstOrNull().orEmpty()
        val sender = rawSender.normalizedSwitchboardIdentity()
        if (sender.isEmpty()) return
        val mine = sender == signedInEmail.normalizedSwitchboardIdentity()
        if (mine && normalizeEndpointId(rawSender.substringAfter(';', "")) == normalizeEndpointId(machineGuid)) return
        val payload = command.payload ?: return
        val reassembledPayload = if (alreadyAssembled) payload else (chunkAssembler.feed(rawSender, payload) ?: return)
        val message = parseSwitchboardMime(reassembledPayload)
        if (!mine) recordContactEndpoint(rawSender)
        if (contactEmail.isEmpty() && !mine) addParticipant(rawSender)
        if (mine && normalizeEndpointId(rawSender.substringAfter(';', "")) == normalizeEndpointId(machineGuid)) return
        if (mine && contactEmail == sender && message !is SwitchboardMimeMessage.P2p) return
        // Keep sibling picture controls routable without treating them as conversation history.
        if (mine && message !is SwitchboardMimeMessage.Text && message !is SwitchboardMimeMessage.Ink &&
            message !is SwitchboardMimeMessage.VoiceClipOffer && message !is SwitchboardMimeMessage.WinkOffer &&
            message != SwitchboardMimeMessage.Nudge &&
            message !is SwitchboardMimeMessage.P2p) return
        if (contactEmail.isEmpty() && message !is SwitchboardMimeMessage.P2p) {
            if (mine) {
                check(pendingOwnMessages.size < MAX_PENDING_OWN_MESSAGES) { "The switchboard has no conversation contact." }
                pendingOwnMessages.addLast(command.copy(payload = reassembledPayload))
                return
            }
            addParticipant(rawSender)
        }
        if (!mine && sender != contactEmail && message !is SwitchboardMimeMessage.P2p) return
        when (message) {
            is SwitchboardMimeMessage.Text -> eventSink(SwitchboardEvent.Text(sender, message.value, message.style))
            is SwitchboardMimeMessage.Ink -> eventSink(SwitchboardEvent.Ink(sender, message.drawing))
            is SwitchboardMimeMessage.VoiceClipOffer -> {
                if (!message.metadata.creator.equals(sender, true)) return
                eventSink(SwitchboardEvent.VoiceClipOffered(sender, message.metadata))
                if (!closed.get()) {
                    val sourceEndpoint = normalizeEndpointId(rawSender.substringAfter(';', ""))
                    if (senderReady) {
                        p2pPeer(sender, sourceEndpoint)?.requestVoiceClip(message.metadata)
                    } else {
                        lookupP2pPeer(sender, sourceEndpoint)?.let { (peer, dest) ->
                            enqueuePendingObjectFetch(peer, dest, message.metadata, isVoiceClip = true)
                        }
                    }
                }
            }
            is SwitchboardMimeMessage.WinkOffer -> {
                if (!message.metadata.creator.equals(sender, true) || !acceptWink()) return
                eventSink(SwitchboardEvent.WinkOffered(sender, message.metadata))
                val cached = cachedWink(message.metadata)
                if (cached != null) eventSink(SwitchboardEvent.WinkReceived(sender, message.metadata, cached))
                else if (!closed.get()) {
                    val sourceEndpoint = normalizeEndpointId(rawSender.substringAfter(';', ""))
                    if (senderReady) {
                        lookupP2pPeer(sender, sourceEndpoint)?.let { (peer, dest) ->
                            bindSender(peer, dest)
                            recordWinkRetryTarget(sender, message.metadata.sha1d, peer, dest)
                            peer.requestDisplayPicture(message.metadata)
                        }
                    } else {
                        val resolved = lookupP2pPeer(sender, sourceEndpoint)
                        if (resolved != null) {
                            val (peer, dest) = resolved
                            recordWinkRetryTarget(sender, message.metadata.sha1d, peer, dest)
                            enqueuePendingObjectFetch(peer, dest, message.metadata, isVoiceClip = false)
                        }
                    }
                }
            }
            SwitchboardMimeMessage.Typing -> if (!mine) eventSink(SwitchboardEvent.Typing(sender))
            SwitchboardMimeMessage.Nudge -> eventSink(SwitchboardEvent.Nudge(sender))
            is SwitchboardMimeMessage.P2p -> {
                val destination = message.destination
                val endpoint = destination?.substringAfter(';', "")?.takeIf(String::isNotBlank)
                if ((destination == null || destination.normalizedSwitchboardIdentity() == signedInEmail.normalizedSwitchboardIdentity()) &&
                    (endpoint == null || normalizeEndpointId(endpoint) == normalizeEndpointId(machineGuid))) {
                    val source = message.source ?: rawSender
                    if (source.normalizedSwitchboardIdentity() != sender) return
                    val sourceEndpoint = normalizeEndpointId(source.substringAfter(';', ""))
                    if (mine && sourceEndpoint == normalizeEndpointId(machineGuid)) return
                    if (!mine && sourceEndpoint != null) recordContactEndpoint("$sender;{$sourceEndpoint}")
                    val (sessionIdHint, callIdHint) = p2pRoutingHint(message.bytes)
                    val peer = existingRoutingPeer(sender, sourceEndpoint, sessionIdHint, callIdHint)
                        ?: p2pPeer(sender, sourceEndpoint)
                        ?: return
                    withReplySender(peer) { peer.handle(message.bytes) }
                }
            }
            SwitchboardMimeMessage.Unsupported -> Unit
        }
    }

    private fun p2pPeer(sender: String, sourceEndpoint: String?): MsnpP2pSession? =
        lookupP2pPeer(sender, sourceEndpoint)?.also { (peer, dest) -> bindSender(peer, dest) }?.first

    private fun lookupP2pPeer(sender: String, sourceEndpoint: String?): Pair<MsnpP2pSession, String>? {
        if (sender == contactEmail.normalizedSwitchboardIdentity() &&
            (sourceEndpoint == null || sourceEndpoint == normalizeEndpointId(pictureSession.destination.substringAfter(';', ""))))
            return pictureSession to pictureSession.destination
        val identity = sourceEndpoint?.let { "$sender;{$it}" } ?: sender
        if (!otherPicturePeers.containsKey(identity) && otherPicturePeers.size >= 16) return null
        val peer = otherPicturePeers.computeIfAbsent(identity) {
            val create = { MsnpP2pSession(signedInEmail, sender,
                sendPacket = { queueP2pPacket(identity, it) },
                localPicture = localPicture,
                fileDirectory = if (sender == contactEmail) fileDirectory else null,
                onFileTransfer = { eventSink(SwitchboardEvent.FileChanged(sender, it)) },
                onPhotoShare = { eventSink(SwitchboardEvent.PhotosChanged(sender, it)) },
                onGameSession = { eventSink(SwitchboardEvent.GameChanged(sender, it)) },
                localPhoto = { localPhoto(sender, it) }, publishPhoto = { publishPhoto(sender, it) },
                localOriginal = { localOriginal(sender, it) }, publishOriginal = { id, original -> publishOriginal(sender, id, original) },
                onDisplayPicture = { eventSink(SwitchboardEvent.DisplayPicture(sender, it)) },
                localEndpointId = machineGuid, remoteEndpointId = sourceEndpoint,
                localVoiceClip = { hash ->
                    if (sender == contactEmail || sender.equals(signedInEmail, true)) localVoiceClip(hash) else null
                },
                localWink = { hash -> if (sender == contactEmail || sender.equals(signedInEmail, true)) localWink(hash) else null },
                onWink = { metadata, bytes -> eventSink(SwitchboardEvent.WinkReceived(sender, metadata, bytes)) },
                onVoiceClip = { metadata, bytes -> eventSink(SwitchboardEvent.VoiceClipReceived(sender, metadata, bytes)) },
                onPhotoObjectProgress = onPhotoObjectProgress,
                onDisplayPictureDeclined = { picture ->
                    eventSink(SwitchboardEvent.DisplayPictureDeclined(sender, picture))
                },
                sendPacketActive = { !closed.get() },
            ) }
            sharedP2pPeers?.computeIfAbsent(identity) { create() } ?: create()
        }
        return peer to identity
    }

    private fun existingRoutingPeer(
        sender: String,
        sourceEndpoint: String?,
        sessionIdHint: Long,
        callIdHint: String?,
    ): MsnpP2pSession? {
        if (sessionIdHint == 0L && callIdHint.isNullOrBlank()) return null
        val identity = sourceEndpoint?.let { "$sender;{$it}" } ?: sender
        val targetDestination = sourceEndpoint?.let { "$sender;{$it}" }
        val exactPeer = when {
            sender == contactEmail.normalizedSwitchboardIdentity() &&
                pictureSessionLazy.isInitialized() &&
                (sourceEndpoint == null || sourceEndpoint == normalizeEndpointId(pictureSession.destination.substringAfter(';', ""))) ->
                pictureSession
            otherPicturePeers.containsKey(identity) -> otherPicturePeers[identity]
            else -> null
        }
        if (exactPeer != null &&
            ((sessionIdHint != 0L && exactPeer.hasActiveSessionId(sessionIdHint)) ||
                (!callIdHint.isNullOrBlank() && exactPeer.hasCallId(callIdHint)))
        ) {
            return exactPeer.also { peer ->
                bindSender(peer, targetDestination ?: peer.destination)
            }
        }
        val candidates = applicationPeers().filter {
            it.destination.substringBefore(';').equals(sender, true)
        }.distinct()
        val matched = candidates.firstOrNull {
            sessionIdHint != 0L && it.hasActiveSessionId(sessionIdHint)
        } ?: candidates.firstOrNull {
            !callIdHint.isNullOrBlank() && it.hasCallId(callIdHint)
        } ?: return null
        return matched.also { peer ->
            val dest = targetDestination ?: peer.destination
            routedDestinations[peer] = dest
            bindSender(peer, dest)
        }
    }

    private fun recordContactEndpoint(rawIdentity: String) {
        val identity = rawIdentity.normalizedSwitchboardIdentity()
        if (identity.isEmpty() || identity == signedInEmail.normalizedSwitchboardIdentity()) return
        val endpoint = normalizeEndpointId(rawIdentity.substringAfter(';', "")) ?: return
        if (contactEmail.isEmpty() || identity == contactEmail) {
            latestContactEndpointId = endpoint
        }
        onContactEndpoint(identity, endpoint)
    }

    private suspend fun addParticipant(rawIdentity: String) {
        val identity = rawIdentity.normalizedSwitchboardIdentity()
        participants += identity
        recordContactEndpoint(rawIdentity)
        if (contactEmail.isEmpty() && identity.isNotEmpty() &&
            identity != signedInEmail.normalizedSwitchboardIdentity()
        ) {
            contactEmail = identity
            if (senderReady) bindSender(pictureSession)
            eventSink(SwitchboardEvent.ContactResolved)
            while (pendingOwnMessages.isNotEmpty()) handleMessage(pendingOwnMessages.removeFirst(), alreadyAssembled = true)
        }
    }

    private suspend fun send(command: MsnpCommand) {
        sendMutex.withLock { transport.send(command) }
    }

    private suspend fun sendP2pPacket(packet: OutgoingPicturePacket) {
        val payload = Msnp18Protocol.p2pPayload(packet.destination, packet.bytes, switchboardIdentity())
        val transactionId = nextTransactionId()
        val acknowledgement = CompletableDeferred<Unit>()
        check(pendingMessageAcks.putIfAbsent(transactionId, acknowledgement) == null)
        var writeStarted = false
        try {
            val command = Msnp18Protocol.switchboardMessage(
                transactionId = transactionId,
                payload = payload,
                acknowledgement = "D",
            )
            sendMutex.withLock {
                if (closed.get()) throw UnsentP2pPacketException()
                if (transport is WriteAwareMsnpTransport) {
                    transport.send(command) { writeStarted = true }
                } else {
                    writeStarted = true
                    transport.send(command)
                }
            }
            withTimeout(P2P_MESSAGE_ACK_TIMEOUT_MILLIS) { acknowledgement.await() }
        } catch (error: UnsentP2pPacketException) {
            packet.onDiscarded?.invoke()
            throw error
        } catch (error: MessageNotSubmittedException) {
            if (!writeStarted) {
                packet.onDiscarded?.invoke()
                throw UnsentP2pPacketException(error)
            }
            throw error
        } catch (error: kotlinx.coroutines.CancellationException) {
            if (!writeStarted) packet.onDiscarded?.invoke()
            if (!writeStarted && closed.get()) throw UnsentP2pPacketException(error)
            throw error
        } catch (error: Exception) {
            if (!writeStarted) packet.onDiscarded?.invoke()
            throw error
        } finally {
            pendingMessageAcks.remove(transactionId, acknowledgement)
        }
    }

    private suspend fun queueP2pPacket(destination: String, bytes: ByteArray) {
        if (closed.get()) throw UnsentP2pPacketException()
        val isFileData = isFileDataP2pPacket(bytes)
        // File producers wait for delivery one chunk at a time. Control replies from the
        // receiver must always enqueue immediately so it can keep reading server ACKs.
        val delivered = if (isFileData) CompletableDeferred<Unit>() else null
        val onDiscarded = currentCoroutineContext()[PacketDiscardHook]?.onDiscarded
        val sent = outgoingP2pPackets.trySend(OutgoingPicturePacket(destination, bytes, delivered, onDiscarded))
        if (sent.isFailure) throw UnsentP2pPacketException(sent.exceptionOrNull())
        onP2pPacketQueued?.invoke(bytes)
        if (delivered != null) {
            val holder = currentCoroutineContext()[DeferredDeliveryHolder]
            if (holder == null || !holder.install { delivered.await() }) {
                delivered.await()
            }
        }
    }

    private fun switchboardIdentity(): String =
        "$signedInEmail;{${machineGuid.trim('{', '}')}}"

    private fun nextTransactionId(): Int = transactionIds.incrementAndGet()

    private companion object {
        const val MAX_HANDSHAKE_IDLE_MILLIS = 10_000L
        const val DEFAULT_HANDSHAKE_TIMEOUT_MILLIS = 20_000L
        const val P2P_MESSAGE_ACK_TIMEOUT_MILLIS = 20_000L
        const val MAX_PENDING_OWN_MESSAGES = 64
    }
}

internal class SwitchboardException(message: String, val protocolCode: Int? = null) : Exception(message)

internal sealed interface SwitchboardMimeMessage {
    data class Text(val value: String, val style: NativeTextStyle = NativeTextStyle()) : SwitchboardMimeMessage
    data class Ink(val drawing: InkDrawing) : SwitchboardMimeMessage
    data class WinkOffer(val metadata: MsnDisplayPicture) : SwitchboardMimeMessage
    data class VoiceClipOffer(val metadata: MsnDisplayPicture) : SwitchboardMimeMessage
    data class P2p(val destination: String?, val bytes: ByteArray, val source: String? = null) : SwitchboardMimeMessage
    data object Typing : SwitchboardMimeMessage
    data object Nudge : SwitchboardMimeMessage
    data object Unsupported : SwitchboardMimeMessage
}

internal fun parseSwitchboardMime(payload: ByteArray): SwitchboardMimeMessage {
    val delimiter = payload.indexOfMimeDelimiter()
    if (delimiter < 0) return SwitchboardMimeMessage.Unsupported
    val headers = payload.mimeHeaders(delimiter)
    val contentType = headers["content-type"]
        ?.substringBefore(';')
        ?.trim()
        ?.lowercase()
        ?: return SwitchboardMimeMessage.Unsupported
    val bodyStart = delimiter + MIME_DELIMITER.size
    val body = payload.copyOfRange(bodyStart, payload.size)

    return when (contentType) {
        "text/plain" -> SwitchboardMimeMessage.Text(String(body, StandardCharsets.UTF_8),
            NativeTextStyle.fromFormatHeader(headers["x-mms-im-format"]))
        Msnp18Protocol.TYPING_CONTENT_TYPE -> SwitchboardMimeMessage.Typing
        Msnp18Protocol.INK_ISF_CONTENT_TYPE,
        Msnp18Protocol.INK_GIF_CONTENT_TYPE -> {
            MsnInkCodec.decodeMimeBody(contentType, body)?.let(SwitchboardMimeMessage::Ink)
                ?: SwitchboardMimeMessage.Unsupported
        }
        Msnp18Protocol.NUDGE_CONTENT_TYPE -> {
            val cast = String(body, StandardCharsets.UTF_8)
            when (cast.field("ID")) {
                "1" -> SwitchboardMimeMessage.Nudge
                "2" -> org.aralozkaya.msngr.protocol.MsnWink.parseOffer(cast.field("Data"))?.let(SwitchboardMimeMessage::WinkOffer) ?: SwitchboardMimeMessage.Unsupported
                "3" -> MsnDisplayPicture.parseObject(cast.field("Data"), 11)?.takeIf {
                    it.size in 60..org.aralozkaya.msngr.protocol.MsnVoiceClip.MAX_WAV_BYTES &&
                        org.aralozkaya.msngr.protocol.MsnBase64.decode(it.sha1d)?.size == 20
                }?.let(SwitchboardMimeMessage::VoiceClipOffer) ?: SwitchboardMimeMessage.Unsupported
                else -> SwitchboardMimeMessage.Unsupported
            }
        }
        Msnp18Protocol.P2P_CONTENT_TYPE -> SwitchboardMimeMessage.P2p(
            destination = headers["p2p-dest"],
            bytes = body,
            source = headers["p2p-src"],
        )
        else -> SwitchboardMimeMessage.Unsupported
    }
}

private fun ByteArray.mimeHeaders(delimiter: Int): Map<String, String> =
    String(this, 0, delimiter, StandardCharsets.UTF_8).lineSequence()
        .mapNotNull { line ->
            val separator = line.indexOf(':')
            if (separator <= 0) null
            else line.substring(0, separator).trim().lowercase() to line.substring(separator + 1).trim()
        }
        .toMap()

private fun ByteArray.indexOfMimeDelimiter(): Int {
    for (index in 0..size - MIME_DELIMITER.size) {
        if (MIME_DELIMITER.indices.all { offset -> this[index + offset] == MIME_DELIMITER[offset] }) {
            return index
        }
    }
    return -1
}

private fun String.normalizedSwitchboardIdentity(): String =
    substringBefore(';').substringAfter(':').trim().lowercase()

private const val MAX_SWITCHBOARD_PAYLOAD_BYTES = 1_664
private val MIME_DELIMITER = "\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)

internal class SwitchboardChunkAssembler {
    private data class PartialChunkedMessage(
        val totalChunks: Int,
        val headerBlock: ByteArray,
        val chunks: Array<ByteArray?>,
    )

    private val pending = LinkedHashMap<Pair<String, String>, PartialChunkedMessage>()

    fun feed(rawSender: String, payload: ByteArray): ByteArray? {
        val delimiter = payload.indexOfMimeDelimiter()
        if (delimiter < 0) return payload
        val headers = payload.mimeHeaders(delimiter)
        val messageId = headers["message-id"]?.trim()?.lowercase()
        val totalChunksText = headers["chunks"]?.trim()
        val chunkIndexText = headers["chunk"]?.trim()
        if (messageId.isNullOrEmpty() || (totalChunksText == null && chunkIndexText == null)) {
            return payload
        }
        val key = rawSender.trim().lowercase() to messageId
        if (payload.size > MAX_ASSEMBLED_BYTES) {
            pending.remove(key)
            return null
        }
        val body = payload.copyOfRange(delimiter + MIME_DELIMITER.size, payload.size)

        if (totalChunksText != null) {
            val totalChunks = totalChunksText.toIntOrNull() ?: return null
            if (totalChunks <= 1) return payload
            if (totalChunks > Msnp18Protocol.MAX_INK_CHUNKS) return null
            val existing = pending[key]
            val state = if (existing != null && existing.totalChunks == totalChunks) {
                existing.copy(headerBlock = payload.copyOfRange(0, delimiter + MIME_DELIMITER.size))
            } else {
                PartialChunkedMessage(
                    totalChunks = totalChunks,
                    headerBlock = payload.copyOfRange(0, delimiter + MIME_DELIMITER.size),
                    chunks = arrayOfNulls(totalChunks),
                )
            }
            state.chunks[0] = body
            pending[key] = state
            while (pending.size > MAX_PARTIAL_CHUNKED_MESSAGES) {
                val eldest = pending.keys.firstOrNull() ?: break
                pending.remove(eldest)
            }
            return tryFinish(key, state)
        }

        val chunkIndex = chunkIndexText?.toIntOrNull() ?: return null
        val state = pending[key] ?: return null
        if (chunkIndex !in 1 until state.totalChunks) return null
        state.chunks[chunkIndex] = body
        return tryFinish(key, state)
    }

    private fun tryFinish(key: Pair<String, String>, state: PartialChunkedMessage): ByteArray? {
        val totalBodySize = state.chunks.sumOf { it?.size ?: 0 }
        if (totalBodySize + state.headerBlock.size > MAX_ASSEMBLED_BYTES) {
            pending.remove(key)
            return null
        }
        if (state.chunks.any { it == null }) return null
        pending.remove(key)
        val result = ByteArray(state.headerBlock.size + totalBodySize)
        System.arraycopy(state.headerBlock, 0, result, 0, state.headerBlock.size)
        var offset = state.headerBlock.size
        for (chunk in state.chunks) {
            val bytes = chunk!!
            System.arraycopy(bytes, 0, result, offset, bytes.size)
            offset += bytes.size
        }
        return result
    }

    private companion object {
        const val MAX_ASSEMBLED_BYTES = MAX_SWITCHBOARD_PAYLOAD_BYTES * Msnp18Protocol.MAX_INK_CHUNKS
        const val MAX_PARTIAL_CHUNKED_MESSAGES = 16
    }
}

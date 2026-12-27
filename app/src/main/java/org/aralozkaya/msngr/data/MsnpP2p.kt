package org.aralozkaya.msngr.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import org.aralozkaya.msngr.protocol.MsnDisplayPicture
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class UnsentP2pPacketException(cause: Throwable? = null) :
    IllegalStateException("The switchboard closed before sending the packet.", cause)

internal data class ReservedObjectRequest(
    val sessionId: Long,
    val callId: String,
    val picture: MsnDisplayPicture,
)

internal class DeferredDeliveryHolder(
    private val deferring: AtomicBoolean = AtomicBoolean(true),
) : AbstractCoroutineContextElement(Key) {
    @Volatile
    private var pendingWaiter: (suspend () -> Unit)? = null

    fun install(waiter: suspend () -> Unit): Boolean {
        if (!deferring.get()) return false
        pendingWaiter = waiter
        return true
    }

    fun takeWaiter(): (suspend () -> Unit)? {
        val waiter = pendingWaiter
        pendingWaiter = null
        return waiter
    }

    suspend fun awaitDelivery() {
        deferring.set(false)
        while (true) {
            val waiter = takeWaiter() ?: return
            waiter()
        }
    }

    companion object Key : CoroutineContext.Key<DeferredDeliveryHolder> {
        val Disabled = DeferredDeliveryHolder(AtomicBoolean(false))
    }
}

/** Minimal MSNSLP/P2Pv1 user-tile transport used by MSNP switchboards. */
internal class MsnpP2pSession(
    private val localEmail: String,
    private val remoteEmail: String,
    @Volatile private var sendPacket: suspend (ByteArray) -> Unit,
    private val localPicture: () -> LocalDisplayPicture?,
    private val onDisplayPicture: (ByteArray) -> Unit,
    localEndpointId: String = "",
    remoteEndpointId: String? = null,
    private val localVoiceClip: (String) -> LocalDisplayPicture? = { null },
    private val onVoiceClip: (MsnDisplayPicture, ByteArray) -> Unit = { _, _ -> },
    private val localWink: (String) -> LocalDisplayPicture? = { null },
    private val onWink: (MsnDisplayPicture, ByteArray) -> Unit = { _, _ -> },
    private val fileDirectory: (() -> java.io.File)? = null,
    private val onFileTransfer: (FileTransfer) -> Unit = {},
    private val onPhotoShare: (PhotoShare) -> Unit = {},
    private val localPhoto: (String) -> LocalDisplayPicture? = { null },
    private val publishPhoto: (LocalDisplayPicture) -> Unit = {},
    private val localOriginal: (String) -> OriginalPhoto? = { null },
    private val publishOriginal: (String, OriginalPhoto) -> Unit = { _, _ -> },
    private val onGameSession: (GameSession) -> Unit = {},
    private val onPhotoObjectProgress: (String, Long, Long) -> Unit = { _, _, _ -> },
    private val onDisplayPictureDeclined: (MsnDisplayPicture) -> Unit = {},
    sendPacketActive: () -> Boolean = { true },
) {
    private val v2 = remoteEndpointId?.takeIf(String::isNotBlank)?.let {
        MsnpP2pV2Session(
            localEmail = localEmail,
            localEndpointId = localEndpointId,
            remoteEmail = remoteEmail,
            remoteEndpointId = it,
            sendPacket = { packet -> dispatchPacket(packet) },
            localPicture = localPicture,
            onDisplayPicture = onDisplayPicture,
            localVoiceClip = localVoiceClip,
            onVoiceClip = onVoiceClip,
            localWink = localWink, onWink = onWink,
            fileDirectory = fileDirectory, onFileTransfer = onFileTransfer, onPhotoShare = onPhotoShare, localPhoto = localPhoto, publishPhoto = publishPhoto, localOriginal = localOriginal, publishOriginal = publishOriginal,
            onGameSession = onGameSession,
            onPhotoObjectProgress = onPhotoObjectProgress,
            onDisplayPictureDeclined = onDisplayPictureDeclined,
        )
    }
    val destination: String get() = v2?.destination ?: remoteEmail

    private class SenderBinding(
        val owner: Any,
        val destination: String,
        val sender: suspend (ByteArray) -> Unit,
        val isActive: () -> Boolean,
        val routeSeq: Long,
        val ready: Boolean,
    )

    private val bindingLock = Any()
    private var nextRouteSeq: Long = 1L
    private var primaryBinding = SenderBinding(
        owner = Any(),
        destination = "",
        sender = sendPacket,
        isActive = sendPacketActive,
        routeSeq = 0L,
        ready = true,
    )
    private val fallbackBindings = LinkedHashMap<Any, SenderBinding>()

    fun bindPacketSender(sender: suspend (ByteArray) -> Unit) =
        bindPacketSender(Any(), "", sender, { true })

    internal fun bindPacketSender(
        owner: Any,
        destination: String,
        sender: suspend (ByteArray) -> Unit,
        isActive: () -> Boolean,
    ) {
        synchronized(bindingLock) {
            fallbackBindings.entries.removeIf { !it.value.isActive() }
            val seq = if (primaryBinding.owner === owner &&
                primaryBinding.destination.equals(destination, ignoreCase = true)
            ) {
                primaryBinding.routeSeq
            } else {
                nextRouteSeq++
            }
            if (primaryBinding.owner !== owner && primaryBinding.isActive()) {
                fallbackBindings[primaryBinding.owner] = primaryBinding
            }
            fallbackBindings.remove(owner)
            primaryBinding = SenderBinding(owner, destination, sender, isActive, seq, ready = true)
            sendPacket = sender
        }
    }

    internal fun registerFallbackPacketSender(
        owner: Any,
        destination: String,
        sender: suspend (ByteArray) -> Unit,
        isActive: () -> Boolean,
        observedRoute: Boolean = true,
    ): Long = synchronized(bindingLock) {
        fallbackBindings.entries.removeIf { !it.value.isActive() }
        val seq = if (observedRoute) nextRouteSeq++ else 0L
        val binding = SenderBinding(owner, destination, sender, isActive, seq, ready = false)
        if (!primaryBinding.isActive()) {
            fallbackBindings.remove(owner)
            primaryBinding = binding
            sendPacket = sender
        } else {
            fallbackBindings[owner] = binding
        }
        seq
    }

    internal fun promotePacketSender(
        owner: Any,
        destination: String,
        routeSeq: Long,
        sender: suspend (ByteArray) -> Unit,
        isActive: () -> Boolean,
    ): Boolean = synchronized(bindingLock) {
        fallbackBindings.entries.removeIf { !it.value.isActive() }
        val binding = SenderBinding(owner, destination, sender, isActive, routeSeq, ready = true)
        if (!primaryBinding.isActive() || primaryBinding.owner === owner || primaryBinding.routeSeq <= routeSeq) {
            if (primaryBinding.owner !== owner && primaryBinding.isActive()) {
                fallbackBindings[primaryBinding.owner] = primaryBinding
            }
            fallbackBindings.remove(owner)
            primaryBinding = binding
            sendPacket = sender
            true
        } else {
            fallbackBindings[owner] = binding
            false
        }
    }

    private class PacketSenderOverride(
        val session: MsnpP2pSession,
        val sender: suspend (ByteArray) -> Unit,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<PacketSenderOverride>
    }

    internal suspend fun <T> withPacketSender(sender: suspend (ByteArray) -> Unit, block: suspend () -> T): T =
        withContext(PacketSenderOverride(this, sender)) { block() }

    internal fun currentRouteSeq(): Long = synchronized(bindingLock) {
        maxOf(primaryBinding.routeSeq, fallbackBindings.values.maxOfOrNull { it.routeSeq } ?: 0L)
    }

    internal fun hasActiveRouteNewerThan(seq: Long): Boolean = synchronized(bindingLock) {
        fallbackBindings.entries.removeIf { !it.value.isActive() }
        (primaryBinding.isActive() && primaryBinding.routeSeq > seq) ||
            fallbackBindings.values.any { it.ready && it.routeSeq > seq }
    }

    private suspend fun dispatchPacket(packet: ByteArray, initialAttemptedOwners: MutableSet<Any>? = null) {
        val override = currentCoroutineContext()[PacketSenderOverride]?.takeIf { it.session === this }
        if (override != null) {
            override.sender(packet)
            return
        }
        val preferNewerFallback = isFileDataP2pPacket(packet)
        val attemptedOwners = initialAttemptedOwners ?: HashSet()
        while (true) {
            val binding = synchronized(bindingLock) {
                fallbackBindings.entries.removeIf { !it.value.isActive() }
                val newerFallback = if (preferNewerFallback) {
                    // File data chunks intentionally stage on a newer connecting replacement (even while
                    // !it.ready) so closing the retiring board cannot drop an in-flight chunk already written
                    // to its socket before server ACK. If the replacement handshake fails, its queue cancels
                    // with UnsentP2pPacketException and this loop retries the chunk on the live primary board.
                    fallbackBindings.values
                        .filter { it.owner !in attemptedOwners && it.routeSeq > primaryBinding.routeSeq }
                        .maxWithOrNull(compareBy<SenderBinding> { it.ready }.thenBy { it.routeSeq })
                } else {
                    null
                }
                if (newerFallback != null) {
                    // Keep primaryBinding intact while a newer replacement is still answering ANS
                    // so non-file packets stay on the established board.
                    newerFallback
                } else if (primaryBinding.isActive() && primaryBinding.owner !in attemptedOwners) {
                    primaryBinding
                } else {
                    val candidate = fallbackBindings.values
                        .filter { it.owner !in attemptedOwners }
                        .maxWithOrNull(compareBy<SenderBinding> { it.ready }.thenBy { it.routeSeq })
                    if (candidate != null) {
                        fallbackBindings.remove(candidate.owner)
                        if (primaryBinding.isActive() && primaryBinding.owner !== candidate.owner &&
                            primaryBinding.owner !in attemptedOwners
                        ) {
                            fallbackBindings[primaryBinding.owner] = primaryBinding
                        }
                        primaryBinding = candidate
                        sendPacket = candidate.sender
                        candidate
                    } else if (attemptedOwners.isEmpty()) {
                        primaryBinding
                    } else {
                        null
                    }
                }
            } ?: throw UnsentP2pPacketException()
            try {
                binding.sender(packet)
                val holder = currentCoroutineContext()[DeferredDeliveryHolder]
                val pendingAwait = holder?.takeWaiter()
                if (holder != null && pendingAwait != null) {
                    val wrapped: suspend () -> Unit = {
                        try {
                            pendingAwait()
                        } catch (error: UnsentP2pPacketException) {
                            attemptedOwners += binding.owner
                            val hasFallback = synchronized(bindingLock) {
                                fallbackBindings.entries.removeIf { !it.value.isActive() }
                                (primaryBinding.isActive() && primaryBinding.owner !in attemptedOwners) ||
                                    fallbackBindings.values.any { it.owner !in attemptedOwners }
                            }
                            if (!hasFallback) throw error
                            withContext(DeferredDeliveryHolder.Disabled) {
                                dispatchPacket(packet, attemptedOwners)
                            }
                        }
                    }
                    if (!holder.install(wrapped)) {
                        wrapped()
                    }
                }
                return
            } catch (error: UnsentP2pPacketException) {
                attemptedOwners += binding.owner
                val hasFallback = synchronized(bindingLock) {
                    fallbackBindings.entries.removeIf { !it.value.isActive() }
                    (primaryBinding.isActive() && primaryBinding.owner !in attemptedOwners) ||
                        fallbackBindings.values.any { it.owner !in attemptedOwners }
                }
                if (!hasFallback) throw error
            }
        }
    }
    private val ids = AtomicInteger(1_000)
    private val incoming = ConcurrentHashMap<Pair<Int, Int>, IncomingP2pMessage>()
    private val v2Incoming = V2MessageAssembler()
    private val pendingCalls = ConcurrentHashMap<Int, PendingObjectRequest>()

    private val photoApplicationLazy = lazy {
        MsnpPhotoSession(localEmail, remoteEmail, fileDirectory, onPhotoShare,
            sendControl = { sendMessage(0, P2P_NO_FLAG, 0, it) },
            sendData = { session, bytes -> sendMessage(session.toInt(), P2P_NO_FLAG, 35, bytes) }, requestObject = { requestDisplayPicture(it) }, publishObject = publishPhoto, publishOriginal = publishOriginal)
    }
    private val photos get() = photoApplicationLazy.value
    suspend fun startPhotos(items: List<PhotoToShare>): String = v2?.startPhotos(items) ?: photos.start(items)
    fun hasPhotoShare(id: String): Boolean = v2?.hasPhotoShare(id) == true || (photoApplicationLazy.isInitialized() && photos.owns(id))
    suspend fun acceptPhotos(id: String) { if (v2?.hasPhotoShare(id) == true) v2.acceptPhotos(id) else { check(photos.owns(id)); photos.accept() } }
    suspend fun stopPhotos(id: String) { if (v2?.hasPhotoShare(id) == true) v2.stopPhotos(id) else if (photos.owns(id)) photos.stop() }
    suspend fun selectPhoto(id: String, photoId: String) { if (v2?.hasPhotoShare(id) == true) v2.selectPhoto(id, photoId) else if (photos.owns(id)) photos.select(photoId) }

    private val gameApplicationLazy = lazy {
        MsnpGameSession(
            source = localEmail,
            destination = remoteEmail,
            publish = onGameSession,
            sendControl = { sendMessage(0, P2P_NO_FLAG, 0, it) },
            sendData = { session, appId, bytes -> sendMessage(session.toInt(), P2P_NO_FLAG, appId, bytes) },
        )
    }
    private val games get() = gameApplicationLazy.value
    suspend fun startGame(entry: GameCatalogEntry): String = v2?.startGame(entry) ?: games.start(entry)
    fun hasGameSession(id: String): Boolean = v2?.hasGameSession(id) == true || (gameApplicationLazy.isInitialized() && games.owns(id))
    fun hasActiveSessionId(sessionId: Long): Boolean = sessionId != 0L && (
        v2?.hasActiveSessionId(sessionId) == true ||
            pendingCalls.containsKey(sessionId.toInt()) ||
            (photoApplicationLazy.isInitialized() && photos.owns(sessionId)) ||
            (gameApplicationLazy.isInitialized() && games.owns(sessionId)) ||
            (fileApplicationLazy.isInitialized() && files.owns(sessionId))
        )
    fun hasCallId(callId: String): Boolean {
        if (v2?.hasCallId(callId) == true) return true
        val normalized = callId.trim('{', '}')
        if (normalized.isEmpty()) return false
        return pendingCalls.values.any { it.callId.trim('{', '}').equals(normalized, ignoreCase = true) } ||
            (photoApplicationLazy.isInitialized() && photos.owns(normalized)) ||
            (gameApplicationLazy.isInitialized() && games.owns(normalized)) ||
            (fileApplicationLazy.isInitialized() && files.owns(normalized))
    }
    suspend fun acceptGame(id: String) { if (v2?.hasGameSession(id) == true) v2.acceptGame(id) else { check(games.owns(id)); games.accept() } }
    suspend fun stopGame(id: String) { if (v2?.hasGameSession(id) == true) v2.stopGame(id) else if (games.owns(id)) games.stop() }
    suspend fun initializeGameChannel(id: String) { if (v2?.hasGameSession(id) == true) v2.initializeGameChannel(id) else if (games.owns(id)) games.initializeChannel() }
    suspend fun sendGameData(id: String, payload: String) { if (v2?.hasGameSession(id) == true) v2.sendGameData(id, payload) else if (games.owns(id)) games.sendGameData(payload) }

    private val fileApplicationLazy = lazy {
        MsnpFileSession(localEmail, remoteEmail, fileDirectory, onFileTransfer,
            sendControl = { sendMessage(0, P2P_NO_FLAG, 0, it) }, sendFile = ::sendFileData, originalPhoto = { id ->
                (if (photoApplicationLazy.isInitialized()) photos.localOriginal(id) else null) ?: localOriginal(id) })
    }
    private val files get() = fileApplicationLazy.value
    suspend fun requestPhotoOriginal(photo: SharedPhoto): String = v2?.requestPhotoOriginal(photo) ?: files.requestOriginal(photo)
    suspend fun offerFile(file: java.io.File, name: String): String = v2?.offerFile(file, name) ?: files.offer(file, name)
    fun hasFileTransfer(id: String): Boolean = v2?.hasFileTransfer(id) == true || (fileApplicationLazy.isInitialized() && files.owns(id))
    suspend fun acceptFile(id: String) { if (v2?.hasFileTransfer(id) == true) v2.acceptFile(id) else files.accept(id) }
    suspend fun cancelFile(id: String) { if (v2?.hasFileTransfer(id) == true) v2.cancelFile(id) else files.cancel(id) }
    fun closeFileTransfers() { if (photoApplicationLazy.isInitialized()) photos.disconnect(); if (gameApplicationLazy.isInitialized()) games.disconnect(); v2?.closeFileTransfers(); if (fileApplicationLazy.isInitialized()) files.close() }

    internal fun reserveObjectRequest(
        picture: MsnDisplayPicture,
        retry: Boolean = false,
        createdAtNanos: Long = System.nanoTime(),
        reservedAtNanos: Long = System.nanoTime(),
        pinUntilReady: Boolean = false,
    ): ReservedObjectRequest? {
        v2?.let { return it.reserveObjectRequest(picture, retry, createdAtNanos, reservedAtNanos, pinUntilReady) }
        return synchronized(pendingCalls) {
            val now = System.nanoTime()
            pendingCalls.entries
                .filter {
                    val anchor = it.value.sentAtNanos ?: it.value.reservedAtNanos
                    (!it.value.pinnedUntilReady && now - anchor >= REQUEST_TIMEOUT_NANOS) ||
                        (retry && it.value.picture.sha1d == picture.sha1d)
                }
                .forEach { pendingCalls.remove(it.key, it.value) }
            if (pendingCalls.values.any {
                    it.picture.sha1d == picture.sha1d &&
                        (it.sentAtNanos == null || now - it.createdAtNanos < REQUEST_TIMEOUT_NANOS)
                }
            ) return@synchronized null
            val activeCount = pendingCalls.values.count {
                it.sentAtNanos == null || now - it.createdAtNanos < REQUEST_TIMEOUT_NANOS
            }
            if (activeCount >= MAX_PENDING_CALLS) return@synchronized null
            if (pendingCalls.size >= MAX_PENDING_CALLS * 2) return@synchronized null
            val sessionId = nextId()
            val callId = MsnpP2pUtil.randomGuid()
            pendingCalls[sessionId] = PendingObjectRequest(
                callId = callId,
                picture = picture,
                createdAtNanos = minOf(createdAtNanos, now),
                reservedAtNanos = minOf(reservedAtNanos, now),
                pinnedUntilReady = pinUntilReady,
            )
            ReservedObjectRequest(sessionId.toLong() and 0xffff_ffffL, callId, picture)
        }
    }

    private fun isObjectRequestActive(reserved: ReservedObjectRequest): Boolean =
        synchronized(pendingCalls) {
            pendingCalls[reserved.sessionId.toInt()]?.callId == reserved.callId
        }

    private fun markObjectRequestSent(reserved: ReservedObjectRequest): Boolean =
        synchronized(pendingCalls) {
            val entry = pendingCalls[reserved.sessionId.toInt()]
            if (entry == null || entry.callId != reserved.callId) return false
            entry.pinnedUntilReady = false
            entry.sentAtNanos = System.nanoTime()
            true
        }

    internal suspend fun sendReservedObjectRequest(reserved: ReservedObjectRequest) {
        v2?.let {
            it.sendReservedObjectRequest(reserved)
            return
        }
        if (!isObjectRequestActive(reserved)) return
        val sessionId = reserved.sessionId.toInt()
        val branch = MsnpP2pUtil.randomGuid()
        val content = MsnpP2pUtil.displayPictureRequestContent(sessionId, reserved.picture)
        val body = sipMessage(
            firstLine = "INVITE MSNMSGR:$remoteEmail MSNSLP/1.0",
            to = remoteEmail,
            from = localEmail,
            branch = branch,
            callId = reserved.callId,
            cseq = 0,
            contentType = MsnpP2pUtil.SESSION_REQUEST_CONTENT_TYPE,
            content = content,
        )
        if (!markObjectRequestSent(reserved)) return
        try {
            sendMessage(
                sessionId = 0,
                flags = P2P_NO_FLAG,
                appId = 0,
                body = body,
            )
        } catch (error: Throwable) {
            releaseObjectRequest(reserved)
            throw error
        }
    }

    internal fun releaseObjectRequest(reserved: ReservedObjectRequest) {
        v2?.let {
            it.releaseObjectRequest(reserved)
            return
        }
        synchronized(pendingCalls) {
            val key = reserved.sessionId.toInt()
            val entry = pendingCalls[key]
            if (entry != null && entry.callId == reserved.callId) {
                pendingCalls.remove(key, entry)
            }
        }
    }

    internal fun unpinObjectRequest(reserved: ReservedObjectRequest) {
        v2?.let {
            it.unpinObjectRequest(reserved)
            return
        }
        synchronized(pendingCalls) {
            val entry = pendingCalls[reserved.sessionId.toInt()]
            if (entry != null && entry.callId == reserved.callId && entry.pinnedUntilReady) {
                entry.pinnedUntilReady = false
                entry.reservedAtNanos = System.nanoTime()
            }
        }
    }

    suspend fun requestDisplayPicture(picture: MsnDisplayPicture, retry: Boolean = false) {
        val reserved = reserveObjectRequest(picture, retry) ?: return
        sendReservedObjectRequest(reserved)
    }

    suspend fun requestVoiceClip(clip: MsnDisplayPicture) {
        require(clip.objectType == 11 && clip.size in 1..org.aralozkaya.msngr.protocol.MsnVoiceClip.MAX_WAV_BYTES)
        requestDisplayPicture(clip)
    }

    suspend fun handle(packetBytes: ByteArray) {
        if (P2pV2Packet.looksLike(packetBytes)) {
            if (v2 != null) {
                v2.handle(packetBytes)
            } else {
                handleV2Fallback(packetBytes)
            }
            return
        }
        val now = System.nanoTime()
        incoming.entries
            .filter { now - it.value.createdAtNanos >= REQUEST_TIMEOUT_NANOS }
            .forEach { incoming.remove(it.key, it.value) }
        val packet = P2pPacket.parse(packetBytes) ?: return
        if (packet.header.flags == P2P_ACK) {
            if (fileApplicationLazy.isInitialized()) files.acknowledged(packet.header.acknowledgementId.toLong() and 0xffff_ffffL)
            return
        }
        if (packet.header.flags and 0x10 != 0) {
            val session = packet.header.sessionId.toLong() and 0xffff_ffffL
            if (fileApplicationLazy.isInitialized() && files.owns(session)) {
                files.receive(session, packet.header.offset, packet.header.totalSize, packet.body)
                if (packet.header.offset + packet.body.size == packet.header.totalSize) sendAcknowledgement(packet.header)
                return
            }
        }
        val key = packet.header.sessionId to packet.header.id
        val message = if (packet.header.offset == 0L) {
            if (incoming.size >= MAX_INCOMING_MESSAGES) return
            val maxSize = if (packet.header.sessionId == 0) MAX_SLP_BYTES else MsnpP2pUtil.objectByteLimit(pendingCalls[packet.header.sessionId]?.picture)
            if (packet.header.totalSize !in 0..maxSize.toLong()) return
            val totalSize = packet.header.totalSize.toInt()
            IncomingP2pMessage(packet.header, ByteArray(totalSize)).also { incoming[key] = it }
        } else {
            incoming[key] ?: return
        }
        if (!message.add(packet)) {
            incoming.remove(key)
            return
        }
        if (!message.complete) return
        incoming.remove(key)
        sendAcknowledgement(message.header)
        when {
            message.header.sessionId == 0 && message.header.flags == P2P_NO_FLAG -> {
                handleSlp(message.body)
            }
            message.header.sessionId != 0 && photoApplicationLazy.isInitialized() && photos.owns(message.header.sessionId.toLong() and 0xffff_ffffL) -> photos.receive(message.body)
            message.header.sessionId != 0 && gameApplicationLazy.isInitialized() && games.owns(message.header.sessionId.toLong() and 0xffff_ffffL) -> games.receive(message.body)
            message.header.flags and P2P_MSN_OBJECT_DATA != 0 && message.header.flags and 0x10 == 0 -> {
                // P2P sessions can migrate to a different switchboard. A newly accepted
                // switchboard therefore may not own the original pending call. The live client
                // validates the completed bytes against the contact's current MSNObject hash.
                val pending = pendingCalls.remove(message.header.sessionId)
                if (pending?.picture?.objectType in listOf(8, 11, 15)) {
                    if (pending!!.picture.matches(message.body)) {
                        if (pending.picture.objectType == 15) photos.receivedObject(pending.picture, message.body)
                        else if (pending.picture.objectType == 8) onWink(pending.picture, message.body)
                        else onVoiceClip(pending.picture, message.body)
                        closeObjectSession(pending.callId, message.header.sessionId)
                    }
                } else if (pending == null || pending.picture.matches(message.body)) {
                    onDisplayPicture(message.body)
                }
            }
        }
    }

    private suspend fun handleV2Fallback(packetBytes: ByteArray) {
        v2Incoming.expire()
        val packet = P2pV2Packet.parse(packetBytes) ?: return
        val ownedFileData = packet.sessionId != 0L && (packet.tfCombination and 6 == 6) &&
            fileApplicationLazy.isInitialized() && files.owns(packet.sessionId)
        if (packet.operationCode and 2 != 0 && !ownedFileData) {
            val sync = packet.messageSize > 0 && packet.operationCode and 1 != 0
            dispatchPacket(
                P2pV2Packet(
                    operationCode = if (sync) 3 else 0,
                    identifier = nextId().toLong() and 0xffff_ffffL,
                    acknowledgementIdentifier = (packet.identifier + packet.messageSize) and 0xffff_ffffL,
                    peerInfo = sync,
                ).encode(),
            )
        }
        if (packet.acknowledgementIdentifier != null && fileApplicationLazy.isInitialized()) {
            files.acknowledged(packet.acknowledgementIdentifier)
        }
        if (packet.body.isEmpty()) return

        val baseTf = packet.tfCombination and 1.inv()
        if (baseTf == 6 && fileApplicationLazy.isInitialized() && files.owns(packet.sessionId)) {
            val offset = files.received(packet.sessionId)
            val actualOffset = if (packet.tfCombination and 1 != 0) 0L else offset
            files.receive(packet.sessionId, actualOffset, offset + packet.body.size + packet.dataRemaining, packet.body)
            if (packet.operationCode and 2 != 0) {
                dispatchPacket(
                    P2pV2Packet(
                        operationCode = 0,
                        identifier = nextId().toLong() and 0xffff_ffffL,
                        acknowledgementIdentifier = (packet.identifier + packet.messageSize) and 0xffff_ffffL,
                    ).encode(),
                )
            }
            return
        }
        val limit = if (packet.sessionId == 0L) MAX_SLP_BYTES else MsnpP2pUtil.objectByteLimit(pendingCalls[packet.sessionId.toInt()]?.picture)
        val message = v2Incoming.add(packet, limit) ?: return
        when {
            packet.sessionId == 0L && baseTf == 0 -> handleSlp(message.body)
            packet.sessionId != 0L && photoApplicationLazy.isInitialized() && photos.owns(packet.sessionId) -> photos.receive(message.body)
            packet.sessionId != 0L && gameApplicationLazy.isInitialized() && games.owns(packet.sessionId) -> games.receive(message.body)
            baseTf and 4 != 0 && (baseTf != 6 || pendingCalls.containsKey(packet.sessionId.toInt())) -> {
                val pending = pendingCalls.remove(packet.sessionId.toInt())
                if (pending?.picture?.objectType in listOf(8, 11, 15)) {
                    if (pending!!.picture.matches(message.body)) {
                        if (pending.picture.objectType == 15) photos.receivedObject(pending.picture, message.body)
                        else if (pending.picture.objectType == 8) onWink(pending.picture, message.body)
                        else onVoiceClip(pending.picture, message.body)
                        closeObjectSession(pending.callId, packet.sessionId.toInt())
                    }
                } else if (pending == null || pending.picture.matches(message.body)) {
                    onDisplayPicture(message.body)
                }
            }
        }
    }

    private suspend fun handleSlp(bytes: ByteArray) {
        val message = SlpMessage.parse(bytes) ?: return
        MsnpP2pUtil.dispatchSlp(
            message = message,
            photos = photoApplicationLazy,
            games = gameApplicationLazy,
            files = fileApplicationLazy,
            pendingCalls = pendingCalls,
            handleInvite = ::handleInvite,
            onObjectDeclined = { if (it.objectType == 3) onDisplayPictureDeclined(it) },
        )
    }

    private suspend fun handleInvite(message: SlpMessage) {
        if (message.contentType.equals(
                MsnpP2pUtil.TRANSPORT_REQUEST_CONTENT_TYPE,
                ignoreCase = true,
            )
        ) {
            sendTransportFallback(message)
            return
        }
        if (message.contentType.equals(
                MsnpP2pUtil.TRANSPORT_RESPONSE_CONTENT_TYPE,
                ignoreCase = true,
            )
        ) {
            sendTransportDecline(message)
            return
        }
        if (!message.contentType.equals(
                MsnpP2pUtil.SESSION_REQUEST_CONTENT_TYPE,
                ignoreCase = true,
            )
        ) return
        val sessionId = message.body.field("SessionID")?.toIntOrNull() ?: return
        val picture = MsnpP2pUtil.matchingLocalPicture(message.body, localPicture(), localVoiceClip, localWink) { hash ->
            (if (photoApplicationLazy.isInitialized()) photos.localObject(hash) else null) ?: localPhoto(hash)
        }
        val accepted = picture != null
        val responseContent = "SessionID: $sessionId\r\n\r\n"
        sendMessage(
            sessionId = 0,
            flags = P2P_NO_FLAG,
            appId = 0,
            body = sipMessage(
                firstLine = if (accepted) "MSNSLP/1.0 200 OK" else "MSNSLP/1.0 603 Decline",
                to = remoteEmail,
                from = localEmail,
                branch = message.branch,
                callId = message.callId,
                cseq = 1,
                contentType = MsnpP2pUtil.SESSION_REQUEST_CONTENT_TYPE,
                content = responseContent,
            ),
        )
        if (!accepted) return
        sendMessage(
            sessionId = sessionId,
            flags = P2P_NO_FLAG,
            appId = 0,
            body = ByteArray(4),
        )
        val progressCallback: ((Int) -> Unit)? = if (picture.metadata.objectType == 15) {
            { sent ->
                if (photoApplicationLazy.isInitialized()) {
                    photos.recordObjectSentProgress(
                        picture.metadata.sha1d,
                        sent.toLong(),
                        picture.bytes.size.toLong(),
                    )
                }
                onPhotoObjectProgress(picture.metadata.sha1d, sent.toLong(), picture.bytes.size.toLong())
            }
        } else {
            null
        }
        sendMessage(
            sessionId = sessionId,
            flags = P2P_MSN_OBJECT_DATA,
            appId = message.body.field("AppID")?.toIntOrNull()
                ?: MsnpP2pUtil.objectAppId(picture.metadata.objectType),
            body = picture.bytes,
            onProgress = progressCallback,
        )
        if (picture.metadata.objectType in listOf(8, 11, 15)) closeObjectSession(message.callId, sessionId)
    }

    private suspend fun closeObjectSession(callId: String, sessionId: Int) {
        sendMessage(0, P2P_NO_FLAG, 0, sipMessage(
            "BYE MSNMSGR:$remoteEmail MSNSLP/1.0", remoteEmail, localEmail,
            MsnpP2pUtil.randomGuid(), callId, 0, "application/x-msnmsgr-sessionclosebody",
            "SessionID: $sessionId\r\n\r\n"))
    }

    private suspend fun sendFileData(session: Long, file: java.io.File, active: () -> Boolean, progress: (Long) -> Unit) {
        val size = file.length()
        val id = nextId()
        val acknowledgement = nextId()
        files.expectAcknowledgement(session, id.toLong() and 0xffff_ffffL)
        var offset = 0L
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(MAX_CHUNK_BYTES)
            while (offset < size) {
                check(active()) { "File transfer was cancelled." }
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), size - offset).toInt())
                check(count > 0) { "The file changed during transfer." }
                val packet = P2pPacket(P2pHeader(session.toInt(), id, offset, size, count,
                    0x01000030, acknowledgement, 0, 0), buffer.copyOf(count), files.applicationId(session))
                offset += count; progress(offset)
                dispatchPacket(packet.encode())
            }
        }
    }

    private suspend fun sendTransportFallback(message: SlpMessage) {
        sendMessage(
            sessionId = 0,
            flags = P2P_NO_FLAG,
            appId = 0,
            body = sipMessage(
                firstLine = "MSNSLP/1.0 200 OK",
                to = remoteEmail,
                from = localEmail,
                branch = message.branch,
                callId = message.callId,
                cseq = 1,
                contentType = MsnpP2pUtil.TRANSPORT_RESPONSE_CONTENT_TYPE,
                content = MsnpP2pUtil.transportResponseContent(message.body),
            ),
        )
    }

    private suspend fun sendTransportDecline(message: SlpMessage) {
        val sessionId = message.body.field("SessionID")?.toLongOrNull()
        val content = if (sessionId != null) "SessionID: $sessionId\r\n\r\n" else "\r\n"
        sendMessage(
            sessionId = 0,
            flags = P2P_NO_FLAG,
            appId = 0,
            body = sipMessage(
                firstLine = "MSNSLP/1.0 603 Decline",
                to = remoteEmail,
                from = localEmail,
                branch = message.branch,
                callId = message.callId,
                cseq = 1,
                contentType = message.contentType,
                content = content,
            ),
        )
    }

    private suspend fun sendMessage(
        sessionId: Int,
        flags: Int,
        appId: Int,
        body: ByteArray,
        onProgress: ((Int) -> Unit)? = null,
    ) {
        val id = nextId()
        val acknowledgementId = nextId()
        if (body.isEmpty()) {
            dispatchPacket(
                P2pPacket(
                    P2pHeader(sessionId, id, 0, 0, 0, flags, acknowledgementId, 0, 0),
                    byteArrayOf(),
                    appId,
                ).encode(),
            )
            return
        }
        var offset = 0
        while (offset < body.size) {
            val length = minOf(MAX_CHUNK_BYTES, body.size - offset)
            val chunk = body.copyOfRange(offset, offset + length)
            dispatchPacket(
                P2pPacket(
                    header = P2pHeader(
                        sessionId = sessionId,
                        id = id,
                        offset = offset.toLong(),
                        totalSize = body.size.toLong(),
                        length = length,
                        flags = flags,
                        acknowledgementId = acknowledgementId,
                        acknowledgementSubId = 0,
                        acknowledgementSize = 0,
                    ),
                    body = chunk,
                    appId = appId,
                ).encode(),
            )
            offset += length
            onProgress?.invoke(offset)
        }
    }

    private suspend fun sendAcknowledgement(header: P2pHeader) {
        dispatchPacket(
            P2pPacket(
                header = P2pHeader(
                    sessionId = header.sessionId,
                    id = nextId(),
                    offset = 0,
                    totalSize = header.totalSize,
                    length = 0,
                    flags = P2P_ACK,
                    acknowledgementId = header.id,
                    acknowledgementSubId = header.acknowledgementId,
                    acknowledgementSize = header.totalSize,
                ),
                body = byteArrayOf(),
                appId = 0,
            ).encode(),
        )
    }

    private fun nextId(): Int = ids.incrementAndGet()


    internal companion object {
        private const val P2P_NO_FLAG = 0
        private const val P2P_ACK = 0x2
        private const val P2P_MSN_OBJECT_DATA = 0x20
        private const val MAX_CHUNK_BYTES = 1_202
        private const val MAX_SLP_BYTES = 16 * 1024
        private const val MAX_PICTURE_BYTES = org.aralozkaya.msngr.protocol.DisplayPictureLimits.MAX_BYTES
        private const val MAX_INCOMING_MESSAGES = 8
        const val MAX_PENDING_CALLS = 8
        private const val REQUEST_TIMEOUT_NANOS = 30_000_000_000L
    }
}

internal fun isFileDataP2pPacket(bytes: ByteArray): Boolean {
    val v2 = P2pV2Packet.parse(bytes)
    return if (v2 != null) {
        v2.sessionId != 0L && v2.tfCombination and 6 == 6
    } else {
        bytes.size >= 48 && ByteBuffer.wrap(bytes, 28, 4)
            .order(ByteOrder.LITTLE_ENDIAN).int and 0x10 != 0
    }
}

internal fun p2pRoutingHint(packetBytes: ByteArray): Pair<Long, String?> {
    if (P2pV2Packet.looksLike(packetBytes)) {
        val packet = P2pV2Packet.parse(packetBytes) ?: return 0L to null
        val callId = if (packet.sessionId == 0L && (packet.tfCombination and 6 == 0) && packet.body.isNotEmpty()) {
            SlpMessage.parse(packet.body)?.callId
        } else {
            null
        }
        return packet.sessionId to callId
    }
    val packet = P2pPacket.parse(packetBytes) ?: return 0L to null
    val sessionId = packet.header.sessionId.toLong() and 0xffff_ffffL
    val callId = if (sessionId == 0L && packet.header.flags == 0 && packet.body.isNotEmpty()) {
        SlpMessage.parse(packet.body)?.callId
    } else {
        null
    }
    return sessionId to callId
}

private data class P2pHeader(
    val sessionId: Int,
    val id: Int,
    val offset: Long,
    val totalSize: Long,
    val length: Int,
    val flags: Int,
    val acknowledgementId: Int,
    val acknowledgementSubId: Int,
    val acknowledgementSize: Long,
)

private data class P2pPacket(
    val header: P2pHeader,
    val body: ByteArray,
    val appId: Int,
) {
    fun encode(): ByteArray = ByteBuffer.allocate(HEADER_BYTES + body.size + FOOTER_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt(header.sessionId)
        .putInt(header.id)
        .putLong(header.offset)
        .putLong(header.totalSize)
        .putInt(header.length)
        .putInt(header.flags)
        .putInt(header.acknowledgementId)
        .putInt(header.acknowledgementSubId)
        .putLong(header.acknowledgementSize)
        .put(body)
        .order(ByteOrder.BIG_ENDIAN)
        .putInt(appId)
        .array()

    companion object {
        private const val HEADER_BYTES = 48
        private const val FOOTER_BYTES = 4

        fun parse(bytes: ByteArray): P2pPacket? = runCatching {
            if (bytes.size < HEADER_BYTES + FOOTER_BYTES) return null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val header = P2pHeader(
                sessionId = buffer.int,
                id = buffer.int,
                offset = buffer.long,
                totalSize = buffer.long,
                length = buffer.int,
                flags = buffer.int,
                acknowledgementId = buffer.int,
                acknowledgementSubId = buffer.int,
                acknowledgementSize = buffer.long,
            )
            if (header.length < 0 || HEADER_BYTES + header.length + FOOTER_BYTES != bytes.size) {
                return null
            }
            val body = ByteArray(header.length).also(buffer::get)
            buffer.order(ByteOrder.BIG_ENDIAN)
            P2pPacket(header, body, buffer.int)
        }.getOrNull()
    }
}

private class IncomingP2pMessage(
    val header: P2pHeader,
    val body: ByteArray,
) {
    val createdAtNanos: Long = System.nanoTime()
    private var received = 0
    val complete: Boolean get() = received == body.size

    fun add(packet: P2pPacket): Boolean {
        if (packet.header.totalSize != body.size.toLong() ||
            packet.header.flags != header.flags
        ) {
            return false
        }
        if (packet.header.offset != received.toLong()) return false
        if (received + packet.body.size > body.size) return false
        packet.body.copyInto(body, received)
        received += packet.body.size
        return true
    }
}

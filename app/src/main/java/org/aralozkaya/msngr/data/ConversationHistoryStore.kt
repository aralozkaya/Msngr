package org.aralozkaya.msngr.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.aralozkaya.msngr.MsnEmoticonRange
import org.aralozkaya.msngr.NativeTextStyle
import org.aralozkaya.msngr.protocol.MsnInkCodec
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import org.aralozkaya.msngr.sha256Hex
import java.util.Locale

data class ConversationHistoryPageState(
    val isInitialPageLoaded: Boolean = false,
    val canLoadOlder: Boolean = false,
)

private val emptyLastMessageTimes = MutableStateFlow<Map<String, Long>>(emptyMap()).asStateFlow()

internal fun ChatMessage.countsTowardLastMessageTime(): Boolean = when (author) {
    MessageAuthor.Me, MessageAuthor.Contact -> true
    MessageAuthor.System -> isNudge ||
        text == "Photo sharing invitation sent." ||
        text == "Photo sharing invitation received." ||
        text.startsWith("Game invitation sent:") ||
        text.startsWith("Game invitation received:")
}

internal fun List<ChatMessage>.latestExchangeTimestampMillis(): Long? {
    var latest: Long? = null
    for (message in this) {
        if (message.countsTowardLastMessageTime()) {
            val timestamp = message.timestampMillis
            if (latest == null || timestamp > latest) latest = timestamp
        }
    }
    return latest
}

interface ConversationHistoryStore {
    /** Messages from the selected account's loaded pages and pending writes. */
    val messages: StateFlow<Map<String, List<ChatMessage>>>
    val pageStates: StateFlow<Map<String, ConversationHistoryPageState>>
    val lastMessageTimes: StateFlow<Map<String, Long>> get() = emptyLastMessageTimes

    fun selectAccount(accountId: String)
    fun deselectAccount()
    fun loadLatest(contactId: String)
    fun loadOlder(contactId: String)
    fun merge(messages: Map<String, List<ChatMessage>>)
    /** Returns true only for a new OIM; throws unless the message was durably saved. */
    fun persistOfflineMessage(message: ChatMessage): Boolean =
        error("This history store cannot persist offline messages.")
    fun clearContact(contactId: String)
    fun clearAll()
}

internal class InMemoryConversationHistoryStore : ConversationHistoryStore {
    private val lock = Any()
    private val accounts = mutableMapOf<String, Map<String, List<ChatMessage>>>()
    private val mutableMessages = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    private val mutablePageStates =
        MutableStateFlow<Map<String, ConversationHistoryPageState>>(emptyMap())
    private val mutableLastMessageTimes = MutableStateFlow<Map<String, Long>>(emptyMap())
    private var selectedAccount: String? = null

    override val messages = mutableMessages.asStateFlow()
    override val pageStates = mutablePageStates.asStateFlow()
    override val lastMessageTimes = mutableLastMessageTimes.asStateFlow()

    override fun selectAccount(accountId: String): Unit = synchronized(lock) {
        val normalizedAccount = accountId.normalizedAccountId()
        if (selectedAccount == normalizedAccount) return
        selectedAccount = normalizedAccount
        mutableMessages.value = accounts[selectedAccount].orEmpty()
        mutablePageStates.value = mutableMessages.value.keys.associateWith {
            ConversationHistoryPageState(isInitialPageLoaded = true)
        }
        mutableLastMessageTimes.value = mutableMessages.value.extractLastMessageTimes()
    }

    override fun deselectAccount() = synchronized(lock) {
        selectedAccount = null
        mutableMessages.value = emptyMap()
        mutablePageStates.value = emptyMap()
        mutableLastMessageTimes.value = emptyMap()
    }

    override fun loadLatest(contactId: String) = synchronized(lock) {
        mutablePageStates.value = mutablePageStates.value +
            (contactId to ConversationHistoryPageState(isInitialPageLoaded = true))
    }

    override fun loadOlder(contactId: String) = Unit

    override fun merge(messages: Map<String, List<ChatMessage>>) {
        if (messages.isEmpty()) return
        synchronized(lock) {
            val account = selectedAccount ?: return
            val merged = mergeConversations(accounts[account].orEmpty(), messages)
            accounts[account] = merged
            mutableMessages.value = merged
            mutablePageStates.value = mutablePageStates.value + messages.keys.associateWith {
                ConversationHistoryPageState(isInitialPageLoaded = true)
            }
            mutableLastMessageTimes.value = merged.extractLastMessageTimes()
        }
    }

    override fun clearContact(contactId: String): Unit = synchronized(lock) {
        val account = selectedAccount ?: return
        accounts[account] = accounts[account].orEmpty() - contactId
        mutableMessages.value = mutableMessages.value - contactId
        mutablePageStates.value = mutablePageStates.value +
            (contactId to ConversationHistoryPageState(isInitialPageLoaded = true))
        mutableLastMessageTimes.value = mutableLastMessageTimes.value - contactId
    }

    override fun persistOfflineMessage(message: ChatMessage): Boolean = synchronized(lock) {
        checkNotNull(selectedAccount)
        if (accounts[selectedAccount].orEmpty()[message.contactId].orEmpty().any { it.id == message.id }) false
        else {
            merge(mapOf(message.contactId to listOf(message)))
            true
        }
    }

    override fun clearAll() = synchronized(lock) {
        val openedContacts = mutablePageStates.value.keys
        accounts.clear()
        mutableMessages.value = emptyMap()
        mutablePageStates.value = openedContacts.associateWith {
            ConversationHistoryPageState(isInitialPageLoaded = true)
        }
        mutableLastMessageTimes.value = emptyMap()
    }

    private fun Map<String, List<ChatMessage>>.extractLastMessageTimes(): Map<String, Long> {
        val result = LinkedHashMap<String, Long>(size)
        for ((contactId, entries) in this) {
            entries.latestExchangeTimestampMillis()?.let { result[contactId] = it }
        }
        return result
    }
}

/**
 * Stores each account/contact history as fixed-size chronological chunk files.
 * Selecting an account reads pages only when it has unsaved messages to retry.
 */
internal class FileConversationHistoryStore(
    private val directory: File,
    private val legacyFile: File? = null,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
    private val listFiles: (File) -> Array<File>? = File::listFiles,
    private val deleteRecursively: (File) -> Boolean = File::deleteRecursively,
) : ConversationHistoryStore {
    private data class LoadedConversation(
        val messages: List<ChatMessage>,
        val oldestChunkIndex: Int,
        val newestChunkIndex: Int,
        val hasSkippedChunks: Boolean = false,
    )

    private data class DirectoryTimestampScan(
        val contactId: String?,
        val latestTimestampMillis: Long?,
        val hadUnreadableChunk: Boolean,
    )

    private data class MergeAcrossPagesResult(
        val conversation: LoadedConversation,
        val latestExchangeTimestampMillis: Long?,
    )

    private val lock = Any()
    private val loaded = mutableMapOf<String, LoadedConversation>()
    private val persistedIndices = mutableMapOf<String, PersistedIndex>()
    private val pendingWrites = mutableMapOf<String, MutableMap<String, Map<Long, ChatMessage>>>()
    private val dirtyLastMessageTimesAccounts = mutableSetOf<String>()
    private val incompleteScanAccounts = mutableSetOf<String>()
    private val unreconciledContactsByAccount = mutableMapOf<String, MutableSet<String>>()
    private var persistedLastMessageTimes: Map<String, Long> = emptyMap()
    private val mutableMessages = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    private val mutablePageStates =
        MutableStateFlow<Map<String, ConversationHistoryPageState>>(emptyMap())
    private val mutableLastMessageTimes = MutableStateFlow<Map<String, Long>>(emptyMap())
    private var selectedAccount: String? = null
    private var storagePrepared = false

    init {
        require(pageSize > 0)
    }

    override val messages: StateFlow<Map<String, List<ChatMessage>>> =
        mutableMessages.asStateFlow()
    override val pageStates: StateFlow<Map<String, ConversationHistoryPageState>> =
        mutablePageStates.asStateFlow()
    override val lastMessageTimes: StateFlow<Map<String, Long>> =
        mutableLastMessageTimes.asStateFlow()

    override fun selectAccount(accountId: String): Unit = synchronized(lock) {
        prepareStorage()
        val normalizedAccount = accountId.normalizedAccountId()
        if (selectedAccount == normalizedAccount) return
        selectedAccount = normalizedAccount
        loaded.clear()
        persistedIndices.clear()
        mutableMessages.value = emptyMap()
        mutablePageStates.value = emptyMap()
        persistedLastMessageTimes = loadAccountLastMessageTimes(normalizedAccount)
        publishLastMessageTimes(normalizedAccount)
        if (normalizedAccount in pendingWrites) merge(emptyMap())
    }

    override fun deselectAccount() = synchronized(lock) {
        selectedAccount = null
        loaded.clear()
        persistedIndices.clear()
        persistedLastMessageTimes = emptyMap()
        mutableMessages.value = emptyMap()
        mutablePageStates.value = emptyMap()
        mutableLastMessageTimes.value = emptyMap()
    }

    override fun loadLatest(contactId: String): Unit = synchronized(lock) {
        val account = selectedAccount ?: return
        val existing = loaded[contactId]
        val conversation = if (existing != null) {
            existing
        } else {
            val read = try {
                readLatestConversation(contactId)
            } catch (_: Exception) {
                val visible = mergeMessageLists(
                    mutableMessages.value[contactId].orEmpty(),
                    pendingWrites[account]?.get(contactId).orEmpty().values.toList(),
                )
                mutableMessages.value = mutableMessages.value + (contactId to visible)
                mutablePageStates.value = mutablePageStates.value +
                    (contactId to ConversationHistoryPageState(isInitialPageLoaded = true, canLoadOlder = false))
                return
            }
            val pending = pendingWrites[account]?.get(contactId).orEmpty().values.toList()
            val withPending = if (pending.isEmpty()) {
                read
            } else {
                read.copy(messages = mergeMessageLists(read.messages, pending))
            }
            loaded[contactId] = withPending
            withPending
        }
        if (contactId !in pendingWrites[account].orEmpty()) {
            val nextTime = computeUpdatedTimestamp(contactId, conversation)
            val needsUpdate = persistedLastMessageTimes[contactId] != nextTime
            val reconciled = hasCompleteLoadedHistory(contactId, conversation) &&
                clearContactUnreconciled(account, contactId)
            if (needsUpdate || reconciled || account in dirtyLastMessageTimesAccounts) {
                if (needsUpdate) {
                    persistedLastMessageTimes = if (nextTime != null) {
                        persistedLastMessageTimes + (contactId to nextTime)
                    } else {
                        persistedLastMessageTimes - contactId
                    }
                }
                persistOrInvalidateLastMessageTimes(account, persistedLastMessageTimes)
                publishLastMessageTimes(account)
            }
        }
        publish(contactId, conversation, isInitialPageLoaded = true)
    }

    override fun loadOlder(contactId: String): Unit = synchronized(lock) {
        val current = loaded[contactId] ?: return
        val olderIndex = try {
            chunkIndices(contactId).lastOrNull { it < current.oldestChunkIndex }
        } catch (_: Exception) {
            mutablePageStates.value = mutablePageStates.value +
                (contactId to ConversationHistoryPageState(isInitialPageLoaded = true, canLoadOlder = false))
            return
        }
            ?: run {
                publish(contactId, current, isInitialPageLoaded = true)
                return
            }
        val olderMessages = try {
            readChunk(contactId, olderIndex)
        } catch (_: Exception) {
            mutablePageStates.value = mutablePageStates.value +
                (contactId to ConversationHistoryPageState(isInitialPageLoaded = true, canLoadOlder = false))
            return
        }
        val updated = current.copy(
            messages = mergeMessageLists(olderMessages ?: emptyList(), current.messages),
            oldestChunkIndex = olderIndex,
            hasSkippedChunks = current.hasSkippedChunks || olderMessages == null,
        )
        loaded[contactId] = updated
        publish(contactId, updated, isInitialPageLoaded = true)
    }

    override fun merge(messages: Map<String, List<ChatMessage>>) = synchronized(lock) {
        val account = selectedAccount ?: return@synchronized
        val pending = pendingWrites.getOrPut(account) { mutableMapOf() }
        val updatedPersisted = persistedLastMessageTimes.toMutableMap()
        var persistedTimesChanged = false
        var indexInvalidated = false
        var pendingMarkerWritten = false
        val markBeforeChunkMutation = {
            if (!pendingMarkerWritten) {
                markLastMessageTimesMutationPending(account)
                pendingMarkerWritten = true
            }
        }
        for (contactId in messages.keys + pending.keys) {
            val incoming = messages[contactId].orEmpty()
            val retry = pending[contactId].orEmpty()
            val current = try {
                loaded[contactId] ?: readLatestConversation(contactId)
            } catch (_: Exception) {
                val unsaved = retry + incoming.associateBy(ChatMessage::id)
                pending[contactId] = unsaved
                val visible = mergeMessageLists(mutableMessages.value[contactId].orEmpty(), unsaved.values.toList())
                mutableMessages.value = mutableMessages.value + (contactId to visible)
                continue
            }
            val currentById = current.messages.associateBy(ChatMessage::id)
            val index = runCatching { readPersistedIndex(contactId) }.getOrElse { PersistedIndex() }
            val latest = current.messages.lastOrNull()
            val writes = retry.toMutableMap()
            for (message in incoming) {
                val existing = currentById[message.id]
                if (message.id in retry) {
                    writes[message.id] = message
                } else if (existing != null) {
                    if (existing != message) writes[message.id] = message
                } else {
                    val persisted = index.versions[message.id]
                    if (persisted == null || runCatching { messageVersion(message) }.getOrNull() != persisted) {
                        writes[message.id] = message
                    }
                }
            }
            if (writes.isEmpty()) {
                val nextTime = computeUpdatedTimestamp(contactId, current, updatedPersisted[contactId])
                if (nextTime != updatedPersisted[contactId]) {
                    if (nextTime != null) updatedPersisted[contactId] = nextTime else updatedPersisted.remove(contactId)
                    persistedTimesChanged = true
                }
                continue
            }

            val replacedIndexedMaxWithIneligible = writes.values.any { message ->
                val previous = currentById[message.id]
                val indexedMax = updatedPersisted[contactId]
                previous != null &&
                    previous.countsTowardLastMessageTime() &&
                    !message.countsTowardLastMessageTime() &&
                    (indexedMax == null || previous.timestampMillis >= indexedMax)
            }
            var saveSucceeded = false
            var chunkMutated = false
            var exactSavedTimestamp: Long? = null
            var hasExactSavedTimestamp = false
            val updated = try {
                val unloadedOlderChunks = chunkIndices(contactId).filter { it < current.oldestChunkIndex }
                val hasCompleteOlderIndex = unloadedOlderChunks.all { it in index.coveredChunks }
                val needsOrderedMerge = writes.values.any { message ->
                    val previous = currentById[message.id]
                    when {
                        message.id in retry -> true
                        previous != null -> previous.timestampMillis != message.timestampMillis
                        !hasCompleteOlderIndex || message.id in index.versions -> true
                        else -> latest != null && CHAT_MESSAGE_COMPARATOR.compare(message, latest) <= 0
                    }
                }
                val saved = if (needsOrderedMerge) {
                    val result = mergeAcrossPages(
                        contactId = contactId,
                        current = current,
                        writes = writes,
                        visibleIds = currentById.keys + retry.keys,
                        onBeforeChunkMutation = markBeforeChunkMutation,
                        onChunkMutated = { chunkMutated = true },
                    )
                    exactSavedTimestamp = result.latestExchangeTimestampMillis
                    hasExactSavedTimestamp = true
                    result.conversation
                } else {
                    val toLocate = writes.keys.filterTo(mutableSetOf()) { it in currentById }
                    val newest = updateAndAppend(
                        contactId = contactId,
                        newest = current.newestChunkIndex,
                        writes = writes,
                        toLocate = toLocate,
                        onBeforeChunkMutation = markBeforeChunkMutation,
                        onChunkMutated = { chunkMutated = true },
                    )
                    val skippedUnreadable = current.hasSkippedChunks ||
                        runCatching { chunkIndices(contactId).any { it > current.newestChunkIndex && it < newest } }
                            .getOrDefault(false)
                    current.copy(
                        messages = mergeMessageLists(current.messages, writes.values.toList()),
                        newestChunkIndex = newest,
                        hasSkippedChunks = skippedUnreadable,
                    )
                }
                pending.remove(contactId)
                saveSucceeded = true
                saved
            } catch (_: Exception) {
                pending[contactId] = writes
                if (chunkMutated) {
                    markContactUnreconciled(account, contactId)
                    indexInvalidated = true
                }
                current.copy(messages = mergeMessageLists(current.messages, writes.values.toList()))
            }
            if (saveSucceeded) {
                val scan = if (replacedIndexedMaxWithIneligible && !hasCompleteLoadedHistory(contactId, updated)) {
                    runCatching {
                        scanContactDirectory(contactDirectory(contactId), contactId.sha256Hex())
                    }.getOrNull()
                } else null
                val nextTime = when {
                    hasExactSavedTimestamp -> exactSavedTimestamp
                    replacedIndexedMaxWithIneligible -> {
                        if (hasCompleteLoadedHistory(contactId, updated)) {
                            updated.messages.latestExchangeTimestampMillis()
                        } else {
                            if (scan == null || scan.hadUnreadableChunk) {
                                markContactUnreconciled(account, contactId)
                                indexInvalidated = true
                            }
                            scan?.latestTimestampMillis ?: updated.messages.latestExchangeTimestampMillis()
                        }
                    }
                    else -> computeUpdatedTimestamp(contactId, updated, updatedPersisted[contactId])
                }
                if (hasExactSavedTimestamp ||
                    hasCompleteLoadedHistory(contactId, updated) ||
                    (replacedIndexedMaxWithIneligible && scan != null && !scan.hadUnreadableChunk)
                ) {
                    if (clearContactUnreconciled(account, contactId)) {
                        dirtyLastMessageTimesAccounts.add(account)
                    }
                }
                if (nextTime != null) {
                    if (updatedPersisted[contactId] != nextTime) {
                        updatedPersisted[contactId] = nextTime
                        persistedTimesChanged = true
                    }
                } else if (contactId in updatedPersisted) {
                    updatedPersisted.remove(contactId)
                    persistedTimesChanged = true
                }
            }
            loaded[contactId] = updated
            publish(contactId, updated, isInitialPageLoaded = true)
        }
        if (pending.isEmpty()) pendingWrites.remove(account)
        if (persistedTimesChanged) {
            persistedLastMessageTimes = updatedPersisted.toMap()
        }
        if (indexInvalidated) {
            invalidateLastMessageTimesIndex(account)
        } else if (persistedTimesChanged || account in dirtyLastMessageTimesAccounts) {
            persistOrInvalidateLastMessageTimes(account, persistedLastMessageTimes)
        } else if (pendingMarkerWritten && !isTimestampMapIncomplete(account)) {
            clearLastMessageTimesMutationPending(account)
        }
        publishLastMessageTimes(account)
    }

    private fun readSavedChunks(contactId: String): List<Pair<Int, List<ChatMessage>>> =
        chunkIndices(contactId).map { index ->
            index to checkNotNull(readChunk(contactId, index)) { "Conversation history could not be read." }
        }

    private fun readSavedMessages(contactId: String): List<ChatMessage> =
        readSavedChunks(contactId).flatMap { it.second }

    private fun updateAndAppend(
        contactId: String,
        newest: Int,
        writes: Map<Long, ChatMessage>,
        toLocate: MutableSet<Long>,
        onBeforeChunkMutation: () -> Unit = {},
        onChunkMutated: () -> Unit = {},
    ): Int {
        if (toLocate.isEmpty()) {
            return appendToLatestChunk(contactId, newest, writes.values.toList(), onBeforeChunkMutation, onChunkMutated)
        }
        val remaining = writes.toMutableMap()
        var unreadablePage = false
        val indices = chunkIndices(contactId)
        val lastIndex = indices.lastOrNull()
        val index = readPersistedIndex(contactId)
        val updatedSealed = mutableListOf<Pair<Int, List<ChatMessage>>>()
        for (chunkIdx in indices.asReversed()) {
            val chunk = readChunk(contactId, chunkIdx)
            if (chunk == null) {
                unreadablePage = true
                continue
            }
            val changedIds = mutableSetOf<Long>()
            val replacement = chunk.map { saved ->
                toLocate.remove(saved.id)
                val next = remaining.remove(saved.id)
                if (next != null && next != saved) changedIds += saved.id
                next ?: saved
            }
            if (replacement != chunk) {
                onBeforeChunkMutation()
                invalidateIndexedChunk(contactId, index, chunkIdx, changedIds)
                writeChunk(contactId, chunkIdx, replacement)
                onChunkMutated()
                if (lastIndex != null && chunkIdx < lastIndex) {
                    updatedSealed += chunkIdx to replacement
                }
            }
            if (toLocate.isEmpty()) break
        }
        check(toLocate.isEmpty() || !unreadablePage) { "Conversation history could not be read." }
        val finalNewest = appendToLatestChunk(
            contactId,
            newest,
            remaining.values.toList(),
            onBeforeChunkMutation,
            onChunkMutated,
        )
        recordSealedChunks(contactId, updatedSealed)
        return finalNewest
    }

    private fun mergeAcrossPages(
        contactId: String,
        current: LoadedConversation,
        writes: Map<Long, ChatMessage>,
        visibleIds: Set<Long>,
        onBeforeChunkMutation: () -> Unit = {},
        onChunkMutated: () -> Unit = {},
    ): MergeAcrossPagesResult {
        val savedChunks = readSavedChunks(contactId)
        val saved = savedChunks.flatMap { it.second }
        val savedById = saved.associateBy(ChatMessage::id)
        val changes = writes.values.filter { savedById[it.id] != it }
        val visibleWrites = writes.values.filter { it.id in visibleIds || it.id !in savedById }
        val visible = mergeMessageLists(current.messages, visibleWrites)
        // Replayed snapshots can contain older pages alongside a normal append.
        val tail = saved.lastOrNull()
        if (changes.all { it.id !in savedById && (tail == null || CHAT_MESSAGE_COMPARATOR.compare(it, tail) > 0) }) {
            val newest = appendToLatestChunk(
                contactId,
                current.newestChunkIndex,
                changes,
                onBeforeChunkMutation,
                onChunkMutated,
            )
            recordSealedChunks(contactId, savedChunks.dropLast(1))
            val latestTime = maxTimestamp(saved.latestExchangeTimestampMillis(), changes.latestExchangeTimestampMillis())
            return MergeAcrossPagesResult(current.copy(messages = visible, newestChunkIndex = newest), latestTime)
        }
        val combined = mergeMessageLists(saved, changes)
        replaceSavedMessages(contactId, combined, onBeforeChunkMutation, onChunkMutated)
        val newest = combined.lastIndex / pageSize
        val oldest = current.oldestChunkIndex.coerceAtMost(newest)
        return MergeAcrossPagesResult(
            LoadedConversation(
                messages = mergeMessageLists(combined.drop(oldest * pageSize), visible),
                oldestChunkIndex = oldest,
                newestChunkIndex = newest,
                hasSkippedChunks = false,
            ),
            combined.latestExchangeTimestampMillis(),
        )
    }

    override fun persistOfflineMessage(message: ChatMessage): Boolean = synchronized(lock) {
        val account = checkNotNull(selectedAccount)
        val contactId = message.contactId
        val previous = readSavedMessages(contactId)
        if (previous.any { it.id == message.id }) return@synchronized false
        val live = loaded[contactId]?.messages.orEmpty().associateBy(ChatMessage::id)
        val combined = mergeMessageLists(
            previous.map { live[it.id] ?: it },
            pendingWrites[account]?.get(contactId).orEmpty().values + message,
        )
        replaceSavedMessages(
            contactId = contactId,
            combined = combined,
            onBeforeChunkMutation = { markLastMessageTimesMutationPending(account) },
        )
        val updated = LoadedConversation(combined, 0, combined.lastIndex / pageSize)
        pendingWrites[account]?.remove(contactId)
        if (pendingWrites[account]?.isEmpty() == true) pendingWrites.remove(account)
        loaded[contactId] = updated
        val reconciled = clearContactUnreconciled(account, contactId)
        val nextTime = combined.latestExchangeTimestampMillis()
        val previousTime = persistedLastMessageTimes[contactId]
        if (nextTime != previousTime || reconciled || account in dirtyLastMessageTimesAccounts) {
            persistedLastMessageTimes = if (nextTime != null) {
                persistedLastMessageTimes + (contactId to nextTime)
            } else {
                persistedLastMessageTimes - contactId
            }
            persistOrInvalidateLastMessageTimes(account, persistedLastMessageTimes)
        } else if (!isTimestampMapIncomplete(account)) {
            clearLastMessageTimesMutationPending(account)
        }
        publishLastMessageTimes(account)
        publish(contactId, updated, isInitialPageLoaded = true)
        true
    }

    private fun replaceSavedMessages(
        contactId: String,
        combined: List<ChatMessage>,
        onBeforeChunkMutation: () -> Unit = {},
        onChunkMutated: () -> Unit = {},
    ) {
        // Swap the complete conversation so an interrupted insertion cannot leave shifted pages half-written.
        val destination = contactDirectory(contactId)
        val staging = File(destination.parentFile, "${destination.name}.offline-pending")
        val backup = File(destination.parentFile, "${destination.name}.offline-backup")
        check(!staging.exists() || staging.deleteRecursively()) { "Could not prepare conversation history storage." }
        check(staging.mkdirs()) { "Could not create conversation history storage." }
        val pages = combined.chunked(pageSize)
        val sealedIndex = PersistedIndex()
        try {
            pages.forEachIndexed { index, messages ->
                writeHistoryChunk(File(staging, "chunk-${index.toString().padStart(8, '0')}.bin"), contactId, messages)
            }
            if (pages.size > 1) {
                for (chunkIndex in 0 until pages.lastIndex) {
                    val page = pages[chunkIndex]
                    val pageVersions = LinkedHashMap<Long, MessageVersion>(page.size)
                    var allHashed = true
                    for (message in page) {
                        val version = runCatching { messageVersion(message) }.getOrNull()
                        if (version == null) {
                            allHashed = false
                            break
                        }
                        pageVersions[message.id] = version
                    }
                    if (allHashed) {
                        sealedIndex.coveredChunks += chunkIndex
                        sealedIndex.versions.putAll(pageVersions)
                    }
                }
                if (sealedIndex.coveredChunks.isNotEmpty()) {
                    writeIndexAtomically(File(staging, INDEX_FILE_NAME), contactId, sealedIndex)
                }
            }
            check(!backup.exists() || backup.deleteRecursively()) { "Could not prepare the history backup." }
            onBeforeChunkMutation()
            if (destination.exists()) {
                check(destination.renameTo(backup)) { "Could not back up conversation history." }
                onChunkMutated()
            }
            if (!staging.renameTo(destination)) {
                if (backup.exists()) check(backup.renameTo(destination)) { "Could not restore conversation history." }
                error("Could not replace conversation history.")
            }
            onChunkMutated()
            persistedIndices[contactId] = sealedIndex
            backup.deleteRecursively()
        } finally { staging.deleteRecursively() }
    }

    override fun clearContact(contactId: String): Unit = synchronized(lock) {
        val account = selectedAccount ?: return
        pendingWrites[account]?.remove(contactId)
        if (pendingWrites[account]?.isEmpty() == true) pendingWrites.remove(account)
        val contactDirectory = contactDirectoryPath(contactId)
        val parent = contactDirectory.parentFile
        val copies = listOf(
            File(parent, "${contactDirectory.name}.offline-backup"),
            File(parent, "${contactDirectory.name}.offline-pending"),
            contactDirectory,
        )
        val anyCopyExists = copies.any(File::exists)
        if (anyCopyExists) {
            markLastMessageTimesMutationPending(account)
        }
        try {
            for (copy in copies) {
                check(!copy.exists() || deleteRecursively(copy)) {
                    "Could not erase this contact's saved history. Please try again."
                }
            }
        } catch (error: Throwable) {
            if (anyCopyExists) {
                loaded.remove(contactId)
                persistedIndices.remove(contactId)
                markContactUnreconciled(account, contactId)
                invalidateLastMessageTimesIndex(account)
            }
            throw error
        }
        loaded.remove(contactId)
        persistedIndices.remove(contactId)
        val reconciled = clearContactUnreconciled(account, contactId)
        val wasPresent = contactId in persistedLastMessageTimes
        if (wasPresent) {
            persistedLastMessageTimes = persistedLastMessageTimes - contactId
        }
        val indexFile = lastMessageTimesFile(account)
        if (wasPresent || reconciled || isTimestampMapIncomplete(account) || account in dirtyLastMessageTimesAccounts ||
            indexFile.exists() || indexFile.backupFile().exists()
        ) {
            persistOrInvalidateLastMessageTimes(
                account = account,
                times = persistedLastMessageTimes,
                requireNoStaleContactId = contactId,
            )
        } else if (anyCopyExists && !isTimestampMapIncomplete(account)) {
            clearLastMessageTimesMutationPending(account)
        }
        publishLastMessageTimes(account)
        mutableMessages.value = mutableMessages.value - contactId
        mutablePageStates.value = mutablePageStates.value +
            (contactId to ConversationHistoryPageState(isInitialPageLoaded = true))
    }

    override fun clearAll() = synchronized(lock) {
        pendingWrites.clear()
        val eraseError = "Could not erase all saved conversations. Please try again."
        legacyFile?.let { legacy ->
            for (file in listOf(legacy.temporaryFile(), legacy.backupFile(), legacy)) {
                check(!file.exists() || file.delete()) { eraseError }
            }
        }
        val migration = File(directory.parentFile, "${directory.name}.migration")
        check(!migration.exists() || deleteRecursively(migration)) { eraseError }
        val accountDirs = if (directory.isDirectory) {
            listFiles(directory)
                ?.filter { it.isDirectory && SHA256_HEX_REGEX.matches(it.name) }
                .orEmpty()
        } else {
            emptyList()
        }
        for (accountDir in accountDirs) {
            markLastMessageTimesMutationPendingInDir(accountDir)
            invalidateLastMessageTimesIndexInDir(accountDir)
        }
        val activeAccount = selectedAccount
        if (activeAccount != null && directory.exists()) {
            val activeAccountDir = File(directory, activeAccount.sha256Hex())
            if (activeAccountDir.isDirectory && accountDirs.none { it == activeAccountDir }) {
                markLastMessageTimesMutationPending(activeAccount)
                invalidateLastMessageTimesIndex(activeAccount)
            }
        }
        try {
            check(!directory.exists() || deleteRecursively(directory)) { eraseError }
        } catch (error: Throwable) {
            loaded.clear()
            persistedIndices.clear()
            if (activeAccount != null) {
                incompleteScanAccounts.add(activeAccount)
                dirtyLastMessageTimesAccounts.remove(activeAccount)
                val activeAccountDir = File(directory, activeAccount.sha256Hex())
                if (activeAccountDir.isDirectory) {
                    markLastMessageTimesMutationPendingInDir(activeAccountDir)
                    invalidateLastMessageTimesIndexInDir(activeAccountDir)
                }
            }
            for (accountDir in accountDirs) {
                if (accountDir.isDirectory) {
                    markLastMessageTimesMutationPendingInDir(accountDir)
                    invalidateLastMessageTimesIndexInDir(accountDir)
                }
            }
            throw error
        }
        val openedContacts = mutablePageStates.value.keys
        loaded.clear()
        persistedIndices.clear()
        dirtyLastMessageTimesAccounts.clear()
        incompleteScanAccounts.clear()
        unreconciledContactsByAccount.clear()
        persistedLastMessageTimes = emptyMap()
        mutableMessages.value = emptyMap()
        mutablePageStates.value = openedContacts.associateWith {
            ConversationHistoryPageState(isInitialPageLoaded = true)
        }
        mutableLastMessageTimes.value = emptyMap()
        storagePrepared = false
        prepareStorage()
    }

    private fun lastMessageTimesFile(account: String): File =
        File(File(directory, account.sha256Hex()), LAST_MESSAGE_TIMES_FILE_NAME)

    private fun lastMessageTimesPendingFile(account: String): File =
        File(File(directory, account.sha256Hex()), LAST_MESSAGE_TIMES_PENDING_FILE_NAME)

    private fun markLastMessageTimesMutationPendingInDir(accountDir: File): Boolean =
        runCatching {
            accountDir.mkdirs()
            FileOutputStream(File(accountDir, LAST_MESSAGE_TIMES_PENDING_FILE_NAME)).use { output ->
                output.fd.sync()
            }
        }.isSuccess

    private fun markLastMessageTimesMutationPending(account: String) {
        val marked = markLastMessageTimesMutationPendingInDir(File(directory, account.sha256Hex()))
        if (!marked) {
            dirtyLastMessageTimesAccounts.add(account)
            invalidateLastMessageTimesIndex(account)
        }
    }

    private fun clearLastMessageTimesMutationPending(account: String) {
        runCatching { lastMessageTimesPendingFile(account).delete() }
    }

    private fun hasCompleteLoadedHistory(contactId: String, conversation: LoadedConversation): Boolean =
        !conversation.hasSkippedChunks &&
            runCatching { chunkIndices(contactId).none { it < conversation.oldestChunkIndex } }.getOrDefault(false)

    private fun computeUpdatedTimestamp(
        contactId: String,
        conversation: LoadedConversation,
        existing: Long? = persistedLastMessageTimes[contactId],
    ): Long? {
        val inLoaded = conversation.messages.latestExchangeTimestampMillis()
        if (hasCompleteLoadedHistory(contactId, conversation)) return inLoaded
        return maxTimestamp(existing, inLoaded)
    }

    private fun isTimestampMapIncomplete(account: String): Boolean =
        account in incompleteScanAccounts || !unreconciledContactsByAccount[account].isNullOrEmpty()

    private fun markContactUnreconciled(account: String, contactId: String) {
        unreconciledContactsByAccount.getOrPut(account) { mutableSetOf() }.add(contactId)
    }

    private fun clearContactUnreconciled(account: String, contactId: String): Boolean {
        val contacts = unreconciledContactsByAccount[account] ?: return false
        val removed = contacts.remove(contactId)
        if (contacts.isEmpty()) unreconciledContactsByAccount.remove(account)
        return removed
    }

    private fun invalidateLastMessageTimesIndexInDir(accountDir: File) {
        val file = File(accountDir, LAST_MESSAGE_TIMES_FILE_NAME)
        runCatching { file.delete() }
        runCatching { file.backupFile().delete() }
    }

    private fun invalidateLastMessageTimesIndex(account: String) {
        invalidateLastMessageTimesIndexInDir(File(directory, account.sha256Hex()))
    }

    private fun ensureNoStaleContactEntry(
        file: File,
        backup: File,
        account: String,
        contactId: String?,
    ) {
        if (contactId == null) return
        check(
            sequenceOf(file, backup).none { candidate ->
                candidate.isFile &&
                    runCatching { readLastMessageTimesFile(candidate, account) }
                        .getOrNull()
                        ?.containsKey(contactId) == true
            },
        ) { "Could not erase this contact's saved history. Please try again." }
    }

    private fun persistOrInvalidateLastMessageTimes(
        account: String,
        times: Map<String, Long>,
        requireNoStaleContactId: String? = null,
    ) {
        val file = lastMessageTimesFile(account)
        val backup = file.backupFile()
        val temporary = file.temporaryFile()
        if (isTimestampMapIncomplete(account)) {
            invalidateLastMessageTimesIndex(account)
            ensureNoStaleContactEntry(file, backup, account, requireNoStaleContactId)
            return
        }
        if (times.isEmpty()) {
            runCatching { temporary.delete() }
            val deletedBackup = !backup.exists() || backup.delete()
            val deletedFile = !file.exists() || file.delete()
            if (deletedBackup && deletedFile) {
                dirtyLastMessageTimesAccounts.remove(account)
                clearLastMessageTimesMutationPending(account)
            } else {
                dirtyLastMessageTimesAccounts.add(account)
                ensureNoStaleContactEntry(file, backup, account, requireNoStaleContactId)
            }
            return
        }
        val written = runCatching {
            writeLastMessageTimesAtomically(file, account, times)
        }.isSuccess
        if (written) {
            dirtyLastMessageTimesAccounts.remove(account)
            clearLastMessageTimesMutationPending(account)
            return
        }
        dirtyLastMessageTimesAccounts.add(account)
        invalidateLastMessageTimesIndex(account)
        ensureNoStaleContactEntry(file, backup, account, requireNoStaleContactId)
    }

    private fun hasPersistedChunks(accountDir: File, contactId: String): Boolean {
        val hash = contactId.sha256Hex()
        return sequenceOf(File(accountDir, hash), File(accountDir, "$hash.offline-backup"))
            .filter(File::isDirectory)
            .any { dir ->
                val entries = listFiles(dir) ?: return@any true
                entries.any { file ->
                    file.isFile && CHUNK_FILE_REGEX.matches(file.name.removeSuffix(".bak"))
                }
            }
    }

    private fun publishLastMessageTimes(account: String) {
        val pendingForAccount = pendingWrites[account]
        if (pendingForAccount.isNullOrEmpty()) {
            mutableLastMessageTimes.value = persistedLastMessageTimes
            return
        }
        val merged = persistedLastMessageTimes.toMutableMap()
        pendingForAccount.forEach { (contactId, unsavedById) ->
            val pendingLatest = unsavedById.values.toList().latestExchangeTimestampMillis() ?: return@forEach
            val existing = merged[contactId]
            if (existing == null || pendingLatest > existing) {
                merged[contactId] = pendingLatest
            }
        }
        mutableLastMessageTimes.value = merged.toMap()
    }

    private fun loadAccountLastMessageTimes(account: String): Map<String, Long> {
        if (isTimestampMapIncomplete(account) ||
            account in dirtyLastMessageTimesAccounts ||
            lastMessageTimesPendingFile(account).exists()
        ) {
            return scanLastMessageTimes(account)
        }
        val file = lastMessageTimesFile(account)
        val indexed = sequenceOf(file, file.backupFile())
            .filter(File::isFile)
            .mapNotNull { candidate -> runCatching { readLastMessageTimesFile(candidate, account) }.getOrNull() }
            .firstOrNull()
        if (indexed != null) {
            val accountDir = File(directory, account.sha256Hex())
            val validated = if (accountDir.isDirectory) {
                indexed.filterKeys { hasPersistedChunks(accountDir, it) }
            } else {
                emptyMap()
            }
            if (validated.size != indexed.size) {
                persistOrInvalidateLastMessageTimes(account, validated)
            }
            return validated
        }
        return scanLastMessageTimes(account)
    }

    private fun scanContactDirectory(dir: File, baseDirName: String): DirectoryTimestampScan {
        val entries = listFiles(dir)
            ?: return DirectoryTimestampScan(null, null, hadUnreadableChunk = true)
        val indices = entries
            .mapNotNull { file ->
                CHUNK_FILE_REGEX.matchEntire(file.name.removeSuffix(".bak"))?.groupValues?.get(1)?.toIntOrNull()
            }
            .distinct()
            .sortedDescending()
        var matchedContactId: String? = null
        var latest: Long? = null
        var hadUnreadableChunk = false
        for (chunkIndex in indices) {
            val chunkFile = File(dir, "chunk-${chunkIndex.toString().padStart(8, '0')}.bin")
            val decoded = sequenceOf(chunkFile, chunkFile.backupFile())
                .filter(File::isFile)
                .mapNotNull { candidate ->
                    runCatching { readChunkFileWithContactId(candidate) }.getOrNull()
                        ?.takeIf { (decodedContactId, _) -> decodedContactId.sha256Hex() == baseDirName }
                }
                .firstOrNull()
            if (decoded == null) {
                hadUnreadableChunk = true
                continue
            }
            matchedContactId = decoded.first
            latest = maxTimestamp(latest, decoded.second.latestExchangeTimestampMillis())
        }
        return DirectoryTimestampScan(matchedContactId, latest, hadUnreadableChunk)
    }

    private fun scanLastMessageTimes(account: String): Map<String, Long> {
        val accountDir = File(directory, account.sha256Hex())
        if (!accountDir.isDirectory) {
            dirtyLastMessageTimesAccounts.remove(account)
            incompleteScanAccounts.remove(account)
            unreconciledContactsByAccount.remove(account)
            return emptyMap()
        }
        val listedEntries = listFiles(accountDir)
        if (listedEntries == null) {
            incompleteScanAccounts.add(account)
            dirtyLastMessageTimesAccounts.remove(account)
            invalidateLastMessageTimesIndex(account)
            return emptyMap()
        }
        val dirs = listedEntries.filter(File::isDirectory)
        val liveDirNames = dirs.filter {
            !it.name.endsWith(".offline-pending") && !it.name.endsWith(".offline-backup")
        }.mapTo(mutableSetOf()) { it.name }
        val candidates = dirs.filter { dir ->
            when {
                dir.name.endsWith(".offline-pending") -> false
                dir.name.endsWith(".offline-backup") -> dir.name.removeSuffix(".offline-backup") !in liveDirNames
                else -> true
            }
        }
        val scanned = LinkedHashMap<String, Long>()
        var anyUnreadableChunk = false
        for (dir in candidates) {
            val baseDirName = dir.name.removeSuffix(".offline-backup")
            if (!SHA256_HEX_REGEX.matches(baseDirName)) continue
            val scan = scanContactDirectory(dir, baseDirName)
            if (scan.hadUnreadableChunk) anyUnreadableChunk = true
            val contactId = scan.contactId ?: continue
            val latest = scan.latestTimestampMillis ?: continue
            val merged = maxTimestamp(scanned[contactId], latest) ?: continue
            scanned[contactId] = merged
        }
        if (anyUnreadableChunk) {
            incompleteScanAccounts.add(account)
            dirtyLastMessageTimesAccounts.remove(account)
            invalidateLastMessageTimesIndex(account)
        } else {
            val wasIncomplete = incompleteScanAccounts.remove(account) or
                (unreconciledContactsByAccount.remove(account) != null)
            val hadPendingMarker = lastMessageTimesPendingFile(account).exists()
            if (scanned.isNotEmpty() || wasIncomplete || hadPendingMarker || account in dirtyLastMessageTimesAccounts) {
                persistOrInvalidateLastMessageTimes(account, scanned)
            }
        }
        return scanned.toMap()
    }

    private fun readLatestConversation(contactId: String): LoadedConversation {
        val indices = chunkIndices(contactId)
        val latestPair = indices.asReversed()
            .firstNotNullOfOrNull { index -> readChunk(contactId, index)?.let { index to it } }
        val latestIndex = latestPair?.first ?: 0
        val hasSkippedChunks = if (latestPair == null) {
            indices.isNotEmpty()
        } else {
            latestPair.first != indices.last()
        }
        return LoadedConversation(
            messages = latestPair?.second.orEmpty(),
            oldestChunkIndex = latestIndex,
            newestChunkIndex = latestIndex,
            hasSkippedChunks = hasSkippedChunks,
        )
    }

    private fun appendToLatestChunk(
        contactId: String,
        currentLatestIndex: Int,
        additions: List<ChatMessage>,
        onBeforeChunkMutation: () -> Unit = {},
        onChunkMutated: () -> Unit = {},
    ): Int {
        if (additions.isEmpty()) return currentLatestIndex
        val lastIndex = chunkIndices(contactId).lastOrNull()
        val existing = lastIndex?.let { readChunk(contactId, it) }
        var chunkIndex = when {
            lastIndex == null -> currentLatestIndex
            existing == null -> lastIndex + 1
            else -> lastIndex
        }
        val combined = mergeMessageLists(existing.orEmpty(), additions)
        val pages = combined.chunked(pageSize)
        onBeforeChunkMutation()
        pages.forEachIndexed { offset, chunk ->
            writeChunk(contactId, chunkIndex + offset, chunk)
            onChunkMutated()
        }
        if (pages.size > 1) {
            recordSealedChunks(
                contactId,
                pages.dropLast(1).mapIndexed { offset, chunk -> (chunkIndex + offset) to chunk },
            )
        }
        chunkIndex += (pages.size - 1).coerceAtLeast(0)
        return chunkIndex
    }

    private fun indexFile(contactId: String): File =
        File(contactDirectory(contactId), INDEX_FILE_NAME)

    private fun readPersistedIndex(contactId: String): PersistedIndex {
        persistedIndices[contactId]?.let { return it }
        val file = indexFile(contactId)
        val loadedIndex = sequenceOf(file, file.backupFile())
            .filter(File::isFile)
            .mapNotNull { candidate -> runCatching { readIndexFile(candidate, contactId) }.getOrNull() }
            .firstOrNull()
            ?: PersistedIndex()
        persistedIndices[contactId] = loadedIndex
        return loadedIndex
    }

    private fun invalidateIndexedChunk(
        contactId: String,
        index: PersistedIndex,
        chunkIndex: Int,
        ids: Set<Long>,
    ) {
        if (chunkIndex !in index.coveredChunks && ids.none { it in index.versions }) return
        val pruned = PersistedIndex(
            coveredChunks = index.coveredChunks.filterTo(mutableSetOf()) { it != chunkIndex },
            versions = index.versions.filterKeys { it !in ids }.toMutableMap(),
        )
        val file = indexFile(contactId)
        if (pruned.coveredChunks.isEmpty() && pruned.versions.isEmpty()) {
            for (candidate in listOf(file, file.backupFile(), file.temporaryFile())) {
                check(!candidate.exists() || candidate.delete()) { "Could not update conversation history index." }
            }
        } else {
            file.parentFile?.mkdirs()
            writeIndexAtomically(file, contactId, pruned)
        }
        index.coveredChunks.remove(chunkIndex)
        ids.forEach(index.versions::remove)
    }

    private fun recordSealedChunks(
        contactId: String,
        chunks: List<Pair<Int, List<ChatMessage>>>,
    ) {
        if (chunks.isEmpty()) return
        runCatching {
            val index = readPersistedIndex(contactId)
            var changed = false
            for ((chunkIndex, messages) in chunks) {
                val chunkVersions = LinkedHashMap<Long, MessageVersion>(messages.size)
                var allHashed = true
                for (message in messages) {
                    val version = runCatching { messageVersion(message) }.getOrNull()
                    if (version == null) {
                        allHashed = false
                        break
                    }
                    chunkVersions[message.id] = version
                }
                if (allHashed) {
                    if (index.coveredChunks.add(chunkIndex)) changed = true
                    for ((id, version) in chunkVersions) {
                        if (index.versions.put(id, version) != version) changed = true
                    }
                }
            }
            val file = indexFile(contactId)
            if (changed || (!file.isFile && !file.backupFile().isFile)) {
                file.parentFile?.mkdirs()
                writeIndexAtomically(file, contactId, index)
            }
        }
    }

    private fun publish(
        contactId: String,
        conversation: LoadedConversation,
        isInitialPageLoaded: Boolean,
    ) {
        mutableMessages.value = mutableMessages.value + (contactId to conversation.messages)
        val canLoadOlder = try {
            chunkIndices(contactId).any { it < conversation.oldestChunkIndex }
        } catch (_: Exception) {
            mutablePageStates.value[contactId]?.canLoadOlder ?: false
        }
        mutablePageStates.value = mutablePageStates.value +
            (contactId to ConversationHistoryPageState(
                isInitialPageLoaded = isInitialPageLoaded,
                canLoadOlder = canLoadOlder,
            ))
    }

    private fun chunkIndices(contactId: String): List<Int> {
        val path = contactDirectory(contactId)
        if (!path.exists()) return emptyList()
        return checkNotNull(path.listFiles()) { "Conversation history could not be read." }
            .mapNotNull { file ->
                CHUNK_FILE_REGEX.matchEntire(file.name.removeSuffix(".bak"))?.groupValues?.get(1)?.toIntOrNull()
            }
            .distinct()
            .sorted()
    }

    private fun readChunk(contactId: String, index: Int): List<ChatMessage>? {
        val file = chunkFile(contactId, index)
        return sequenceOf(file, file.backupFile())
            .filter(File::isFile)
            .mapNotNull { candidate ->
                runCatching { readChunkFile(candidate, contactId) }.getOrNull()
            }
            .firstOrNull()
    }

    private fun writeChunk(contactId: String, index: Int, messages: List<ChatMessage>) {
        val file = chunkFile(contactId, index)
        file.parentFile?.mkdirs()
        writeHistoryChunk(file, contactId, messages)
    }

    private fun chunkFile(contactId: String, index: Int): File =
        File(contactDirectory(contactId), "chunk-${index.toString().padStart(8, '0')}.bin")

    private fun contactDirectoryPath(contactId: String): File {
        val account = checkNotNull(selectedAccount)
        return File(File(directory, account.sha256Hex()), contactId.sha256Hex())
    }

    private fun contactDirectory(contactId: String): File {
        val result = contactDirectoryPath(contactId)
        val backup = File(result.parentFile, "${result.name}.offline-backup")
        if (!result.exists() && backup.exists()) {
            check(backup.isDirectory && backup.renameTo(result)) { "Could not restore interrupted offline message history." }
        }
        return result
    }

    private fun prepareStorage() {
        if (storagePrepared) return
        if (directory.isDirectory) {
            storagePrepared = true
            return
        }
        val legacyCandidates = legacyFile?.let { listOf(it, it.backupFile()) }.orEmpty()
            .filter(File::isFile)
        val migrated = legacyCandidates.any { candidate -> migrateLegacy(candidate) }
        if (!migrated) directory.mkdirs()
        if (migrated) {
            legacyFile?.delete()
            legacyFile?.backupFile()?.delete()
            legacyFile?.temporaryFile()?.delete()
        }
        storagePrepared = directory.isDirectory
    }

    private fun migrateLegacy(source: File): Boolean {
        val staging = File(directory.parentFile, "${directory.name}.migration")
        staging.deleteRecursively()
        staging.mkdirs()
        val succeeded = runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(source))).use { input ->
                require(input.readInt() == LEGACY_FILE_MAGIC) {
                    "Not a Msngr conversation history file."
                }
                require(input.readInt() == LEGACY_FILE_VERSION) {
                    "Unsupported conversation history version."
                }
                repeat(input.readBoundedCount()) {
                    val accountId = input.readSizedString().normalizedAccountId()
                    val accountTimes = LinkedHashMap<String, Long>()
                    repeat(input.readBoundedCount()) {
                        val contactId = input.readSizedString()
                        val messageCount = input.readBoundedCount()
                        val page = ArrayList<ChatMessage>(minOf(pageSize, messageCount))
                        var pendingChunk: Pair<Int, List<ChatMessage>>? = null
                        val sealedIndex = PersistedIndex()
                        var chunkIndex = 0
                        var latestExchangeTime: Long? = null
                        fun sealPending() {
                            val (prevIndex, prevMessages) = pendingChunk ?: return
                            val chunkVersions = LinkedHashMap<Long, MessageVersion>(prevMessages.size)
                            for (previous in prevMessages) {
                                val version = runCatching { messageVersion(previous) }.getOrNull() ?: return
                                chunkVersions[previous.id] = version
                            }
                            sealedIndex.coveredChunks += prevIndex
                            sealedIndex.versions.putAll(chunkVersions)
                        }
                        repeat(messageCount) {
                            val message = input.readChatMessage(contactId)
                            if (message.countsTowardLastMessageTime()) {
                                latestExchangeTime = maxTimestamp(latestExchangeTime, message.timestampMillis)
                            }
                            page += message
                            if (page.size == pageSize) {
                                val completed = page.toList()
                                sealPending()
                                pendingChunk = chunkIndex to completed
                                writeMigrationChunk(
                                    staging,
                                    accountId,
                                    contactId,
                                    chunkIndex++,
                                    completed,
                                )
                                page.clear()
                            }
                        }
                        if (page.isNotEmpty()) {
                            sealPending()
                            writeMigrationChunk(staging, accountId, contactId, chunkIndex, page)
                        }
                        latestExchangeTime?.let { accountTimes[contactId] = it }
                        if (sealedIndex.coveredChunks.isNotEmpty()) {
                            val indexOutFile = File(
                                File(File(staging, accountId.sha256Hex()), contactId.sha256Hex()),
                                INDEX_FILE_NAME,
                            )
                            indexOutFile.parentFile?.mkdirs()
                            DataOutputStream(BufferedOutputStream(FileOutputStream(indexOutFile))).use { output ->
                                writeIndexPayload(output, contactId, sealedIndex)
                            }
                        }
                    }
                    if (accountTimes.isNotEmpty()) {
                        val timesFile = File(File(staging, accountId.sha256Hex()), LAST_MESSAGE_TIMES_FILE_NAME)
                        timesFile.parentFile?.mkdirs()
                        DataOutputStream(BufferedOutputStream(FileOutputStream(timesFile))).use { output ->
                            writeLastMessageTimesPayload(output, accountId, accountTimes)
                        }
                    }
                }
            }
            directory.parentFile?.mkdirs()
            check(staging.renameTo(directory)) { "Could not install migrated history." }
        }.isSuccess
        if (!succeeded) staging.deleteRecursively()
        return succeeded
    }

    private fun writeMigrationChunk(
        root: File,
        accountId: String,
        contactId: String,
        index: Int,
        messages: List<ChatMessage>,
    ) {
        val file = File(
            File(File(root, accountId.sha256Hex()), contactId.sha256Hex()),
            "chunk-${index.toString().padStart(8, '0')}.bin",
        )
        file.parentFile?.mkdirs()
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { output ->
            output.writeInt(CHUNK_MAGIC)
            output.writeInt(CHUNK_VERSION)
            output.writeSizedString(contactId)
            output.writeInt(messages.size)
            messages.forEach(output::writeChatMessage)
        }
    }
}

private fun mergeConversations(
    current: Map<String, List<ChatMessage>>,
    incoming: Map<String, List<ChatMessage>>,
): Map<String, List<ChatMessage>> {
    val merged = current.toMutableMap()
    incoming.forEach { (contactId, newMessages) ->
        if (newMessages.isEmpty()) return@forEach
        val combined = mergeMessageLists(merged[contactId].orEmpty(), newMessages)
        if (combined != merged[contactId]) merged[contactId] = combined
    }
    return merged.toMap()
}

private fun mergeMessageLists(
    current: List<ChatMessage>,
    incoming: List<ChatMessage>,
): List<ChatMessage> {
    if (incoming.isEmpty()) return current
    val messages = current.associateByTo(linkedMapOf(), ChatMessage::id)
    incoming.forEach { messages[it.id] = it }
    return messages.values.sortedWith(CHAT_MESSAGE_COMPARATOR)
}

private fun readChunkFile(file: File, expectedContactId: String): List<ChatMessage> {
    val (contactId, messages) = readChunkFileWithContactId(file)
    require(contactId == expectedContactId) { "History chunk belongs to another contact." }
    return messages
}

private fun readChunkFileWithContactId(file: File): Pair<String, List<ChatMessage>> =
    DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
        require(input.readInt() == CHUNK_MAGIC) { "Not a Msngr history chunk." }
        val version = input.readInt()
        require(version in 1..CHUNK_VERSION) { "Unsupported history chunk version." }
        val contactId = input.readSizedString()
        val messages = List(input.readBoundedCount()) { input.readChatMessage(contactId, version) }
        contactId to messages
    }

private fun DataInputStream.readChatMessage(contactId: String, version: Int = 1): ChatMessage {
    val id = readLong()
    val author = MessageAuthor.valueOf(readSizedString())
    val text = readSizedString()
    val timestampMillis = readLong()
    val isNudge = readBoolean()
    val rangeCount = readInt()
    require(rangeCount in -1..MAX_ENTRY_COUNT)
    val ranges = if (rangeCount < 0) {
        null
    } else {
        List(rangeCount) { MsnEmoticonRange(readInt(), readInt()) }
    }
    return ChatMessage(
        id = id,
        contactId = contactId,
        author = author,
        text = text,
        timestampMillis = timestampMillis,
        isNudge = isNudge,
        renderedEmoticonRanges = ranges,
        deliveryError = if (version >= 2 && readBoolean()) readSizedString() else null,
        senderEmail = if (version >= 3 && readBoolean()) readSizedString() else null,
        senderName = if (version >= 3 && readBoolean()) readSizedString() else null,
        nativeStyle = if (version >= 4) NativeTextStyle.fromFormatHeader(readSizedString())
            .copy(size = readInt()) else NativeTextStyle(),
        inkDrawing = if (version >= 5 && readBoolean()) {
            val byteCount = readInt()
            require(byteCount in 1..MAX_STRING_BYTES)
            val isfBytes = ByteArray(byteCount).also(::readFully)
            MsnInkCodec.decodeIsf(isfBytes)
        } else null,
        voiceClip = if (version >= 6 && readBoolean()) {
            val count = readInt()
            require(count in 1..org.aralozkaya.msngr.protocol.MsnVoiceClip.MAX_WAV_BYTES)
            org.aralozkaya.msngr.protocol.MsnVoiceClip.parse(ByteArray(count).also(::readFully))
                ?: error("Invalid saved voice clip.")
        } else null,
        voiceClipTransferError = if (version >= 6 && readBoolean()) readSizedString() else null,
        wink = if (version >= 7 && readBoolean()) {
            org.aralozkaya.msngr.protocol.WinkReference(
                org.aralozkaya.msngr.protocol.MsnWink.parseOffer(readSizedString()) ?: error("Invalid saved wink."), readSizedString())
        } else null,
        winkTransferError = if (version >= 7 && readBoolean()) readSizedString() else null,
        fileTransfer = if (version >= 8 && readBoolean()) {
            val id = readSizedString()
            val name = readSizedString()
            val size = readLong()
            require(org.aralozkaya.msngr.protocol.MsnFileContext.validName(name) && size in 0..org.aralozkaya.msngr.protocol.MsnFileContext.MAX_FILE_BYTES)
            val outgoing = readBoolean()
            val status = FileTransferStatus.valueOf(readSizedString())
            val count = readLong()
            require(count in 0..size)
            FileTransfer(id, name, size, outgoing, status, count,
                if (readBoolean()) readSizedString() else null,
                if (readBoolean()) readSizedString() else null).interrupted()
        } else null,
    )
}

private fun DataOutputStream.writeChatMessage(message: ChatMessage) {
    writeLong(message.id)
    writeSizedString(message.author.name)
    writeSizedString(message.text)
    writeLong(message.timestampMillis)
    writeBoolean(message.isNudge)
    val ranges = message.renderedEmoticonRanges
    writeInt(ranges?.size ?: -1)
    ranges?.forEach { range ->
        writeInt(range.start)
        writeInt(range.endExclusive)
    }
    // An interrupted app session must not restore a permanently spinning clock.
    val error = if (message.isSending) {
        "Sending was interrupted. Delivery could not be confirmed."
    } else message.deliveryError
    writeBoolean(error != null)
    error?.let(::writeSizedString)
    writeBoolean(message.senderEmail != null)
    message.senderEmail?.let(::writeSizedString)
    writeBoolean(message.senderName != null)
    message.senderName?.let(::writeSizedString)
    writeSizedString(message.nativeStyle.toFormatHeader())
    writeInt(message.nativeStyle.size)
    val isfBytes = message.inkDrawing?.let { drawing ->
        runCatching { MsnInkCodec.encodeIsf(drawing) }.getOrNull()
    }
    writeBoolean(isfBytes != null)
    if (isfBytes != null) {
        require(isfBytes.size <= MAX_STRING_BYTES)
        writeInt(isfBytes.size)
        write(isfBytes)
    }
    val voice = message.voiceClip?.bytes()
    writeBoolean(voice != null)
    if (voice != null) {
        require(voice.size <= org.aralozkaya.msngr.protocol.MsnVoiceClip.MAX_WAV_BYTES)
        writeInt(voice.size)
        write(voice)
    }
    val voiceError = if (message.isVoiceClipPending) "Voice clip download was interrupted." else message.voiceClipTransferError
    writeBoolean(voiceError != null)
    voiceError?.let(::writeSizedString)
    writeBoolean(message.wink != null)
    message.wink?.let { writeSizedString(it.metadata.toXml()); writeSizedString(it.name) }
    val winkError = if (message.isWinkPending) "Wink download was interrupted." else message.winkTransferError
    writeBoolean(winkError != null)
    winkError?.let(::writeSizedString)
    writeBoolean(message.fileTransfer != null)
    message.fileTransfer?.interrupted()?.let { transfer ->
        writeSizedString(transfer.id); writeSizedString(transfer.name); writeLong(transfer.size)
        writeBoolean(transfer.outgoing); writeSizedString(transfer.status.name); writeLong(transfer.transferred)
        writeBoolean(transfer.localPath != null); transfer.localPath?.let(::writeSizedString)
        writeBoolean(transfer.error != null); transfer.error?.let(::writeSizedString)
    }
}

private fun writeHistoryChunk(file: File, contactId: String, messages: List<ChatMessage>) =
    writeAtomically(file) { output ->
        output.writeInt(CHUNK_MAGIC)
        output.writeInt(CHUNK_VERSION)
        output.writeSizedString(contactId)
        output.writeInt(messages.size)
        messages.forEach(output::writeChatMessage)
    }

private fun writeAtomically(file: File, write: (DataOutputStream) -> Unit) {
    val temporary = file.temporaryFile()
    val backup = file.backupFile()
    temporary.delete()
    FileOutputStream(temporary).use { fileOutput ->
        val output = DataOutputStream(BufferedOutputStream(fileOutput))
        write(output)
        output.flush()
        fileOutput.fd.sync()
    }
    if (file.exists() && ((backup.exists() && !backup.delete()) || !file.renameTo(backup))) {
        temporary.delete()
        error("Could not prepare the existing history chunk for replacement.")
    }
    if (!temporary.renameTo(file)) {
        backup.renameTo(file)
        error("Could not replace the history chunk.")
    }
    backup.delete()
}

private data class MessageVersion(val h0: Long, val h1: Long, val h2: Long, val h3: Long)

private class PersistedIndex(
    val coveredChunks: MutableSet<Int> = mutableSetOf(),
    val versions: MutableMap<Long, MessageVersion> = LinkedHashMap(),
)

private fun messageVersion(message: ChatMessage): MessageVersion {
    val digest = MessageDigest.getInstance("SHA-256")
    val stream = object : OutputStream() {
        override fun write(b: Int) = digest.update(b.toByte())
        override fun write(b: ByteArray, off: Int, len: Int) = digest.update(b, off, len)
    }
    DataOutputStream(BufferedOutputStream(stream)).use { output ->
        output.writeChatMessage(message)
        output.flush()
    }
    val hash = digest.digest()
    fun longAt(offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (hash[offset + i].toLong() and 0xFFL)
        }
        return value
    }
    return MessageVersion(longAt(0), longAt(8), longAt(16), longAt(24))
}

private fun readIndexFile(file: File, expectedContactId: String): PersistedIndex =
    DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
        require(input.readInt() == INDEX_MAGIC) { "Not a Msngr history index." }
        require(input.readInt() == INDEX_VERSION) { "Unsupported history index version." }
        val contactId = input.readSizedString()
        require(contactId == expectedContactId) { "History index belongs to another contact." }
        val chunkCount = input.readBoundedCount()
        val coveredChunks = HashSet<Int>(chunkCount)
        repeat(chunkCount) {
            coveredChunks += input.readInt()
        }
        val count = input.readBoundedCount()
        val versions = LinkedHashMap<Long, MessageVersion>(count)
        repeat(count) {
            versions[input.readLong()] = MessageVersion(
                input.readLong(),
                input.readLong(),
                input.readLong(),
                input.readLong(),
            )
        }
        require(input.read() == -1) { "Unexpected trailing bytes in history index." }
        PersistedIndex(coveredChunks, versions)
    }

private fun writeIndexPayload(
    output: DataOutputStream,
    contactId: String,
    index: PersistedIndex,
) {
    output.writeInt(INDEX_MAGIC)
    output.writeInt(INDEX_VERSION)
    output.writeSizedString(contactId)
    val sortedChunks = index.coveredChunks.sorted()
    output.writeInt(sortedChunks.size)
    sortedChunks.forEach(output::writeInt)
    output.writeInt(index.versions.size)
    index.versions.forEach { (id, version) ->
        output.writeLong(id)
        output.writeLong(version.h0)
        output.writeLong(version.h1)
        output.writeLong(version.h2)
        output.writeLong(version.h3)
    }
}

private fun writeIndexAtomically(
    file: File,
    contactId: String,
    index: PersistedIndex,
) = writeAtomically(file) { output ->
    writeIndexPayload(output, contactId, index)
}

private fun readLastMessageTimesFile(file: File, expectedAccount: String): Map<String, Long> =
    DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
        require(input.readInt() == LAST_MESSAGE_TIMES_MAGIC) { "Not a Msngr last message times index." }
        require(input.readInt() == LAST_MESSAGE_TIMES_VERSION) { "Unsupported last message times version." }
        val account = input.readSizedString()
        require(account == expectedAccount) { "Last message times index belongs to another account." }
        val count = input.readBoundedCount()
        val times = LinkedHashMap<String, Long>(count)
        repeat(count) {
            times[input.readSizedString()] = input.readLong()
        }
        require(input.read() == -1) { "Unexpected trailing bytes in last message times index." }
        times
    }

private fun writeLastMessageTimesPayload(
    output: DataOutputStream,
    account: String,
    times: Map<String, Long>,
) {
    output.writeInt(LAST_MESSAGE_TIMES_MAGIC)
    output.writeInt(LAST_MESSAGE_TIMES_VERSION)
    output.writeSizedString(account)
    output.writeInt(times.size)
    times.forEach { (contactId, timestampMillis) ->
        output.writeSizedString(contactId)
        output.writeLong(timestampMillis)
    }
}

private fun writeLastMessageTimesAtomically(
    file: File,
    account: String,
    times: Map<String, Long>,
) {
    file.parentFile?.mkdirs()
    writeAtomically(file) { output ->
        writeLastMessageTimesPayload(output, account, times)
    }
}

private fun DataInputStream.readBoundedCount(): Int =
    readInt().also { require(it in 0..MAX_ENTRY_COUNT) }

private fun DataInputStream.readSizedString(): String {
    val byteCount = readInt()
    require(byteCount in 0..MAX_STRING_BYTES)
    return ByteArray(byteCount).also(::readFully).toString(Charsets.UTF_8)
}

private fun DataOutputStream.writeSizedString(value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    require(bytes.size <= MAX_STRING_BYTES)
    writeInt(bytes.size)
    write(bytes)
}

private fun String.normalizedAccountId(): String = trim().lowercase(Locale.ROOT)

private fun maxTimestamp(a: Long?, b: Long?): Long? = when {
    a == null -> b
    b == null -> a
    else -> maxOf(a, b)
}

private fun File.temporaryFile() = File(parentFile, "$name.tmp")
private fun File.backupFile() = File(parentFile, "$name.bak")

private val CHAT_MESSAGE_COMPARATOR = compareBy(ChatMessage::timestampMillis, ChatMessage::id)
private val CHUNK_FILE_REGEX = Regex("chunk-(\\d{8})\\.bin")
private val SHA256_HEX_REGEX = Regex("[0-9a-f]{64}")
private const val INDEX_FILE_NAME = "chunk-index.idx"
private const val LAST_MESSAGE_TIMES_FILE_NAME = "last-message-times.idx"
private const val LAST_MESSAGE_TIMES_PENDING_FILE_NAME = "last-message-times.pending"
private const val DEFAULT_PAGE_SIZE = 200
private const val CHUNK_MAGIC = 0x4D534743
private const val CHUNK_VERSION = 8
private const val INDEX_MAGIC = 0x4D534749
private const val INDEX_VERSION = 1
private const val LAST_MESSAGE_TIMES_MAGIC = 0x4D534754
private const val LAST_MESSAGE_TIMES_VERSION = 1
private const val LEGACY_FILE_MAGIC = 0x4D534748
private const val LEGACY_FILE_VERSION = 1
private const val MAX_ENTRY_COUNT = 1_000_000
private const val MAX_STRING_BYTES = 16 * 1024 * 1024

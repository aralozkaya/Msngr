package org.aralozkaya.msngr.data

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.aralozkaya.msngr.AccountIdentity
import org.aralozkaya.msngr.MsnEmoticonRange
import org.aralozkaya.msngr.ProviderOptions
import org.aralozkaya.msngr.ServerOverrides
import org.aralozkaya.msngr.ServerPresets
import org.aralozkaya.msngr.createTestTempDir
import org.aralozkaya.msngr.sha256Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream

class ConversationHistoryStoreTest {
    @Test fun fileHistoryRetainsCompletedFilesAndFailsInterruptedOffersOnRestart() {
        withHistoryDirectory("msngr-history-files") { directory ->
            val complete = message(1).copy(fileTransfer = FileTransfer("complete", "photo.png", 42, false,
                FileTransferStatus.Complete, 42, File(directory, "received.bin").absolutePath))
            val pending = message(2).copy(fileTransfer = FileTransfer("pending", "document.pdf", 1000, true,
                FileTransferStatus.Transferring, 100))
            FileConversationHistoryStore(directory).apply {
                selectAccount(ACCOUNT); merge(mapOf(CONTACT to listOf(complete, pending)))
            }
            val restored = FileConversationHistoryStore(directory).apply { selectAccount(ACCOUNT); loadLatest(CONTACT) }
                .messages.value.getValue(CONTACT)
            assertEquals(complete.fileTransfer, restored.first().fileTransfer)
            assertEquals(FileTransferStatus.Failed, restored.last().fileTransfer?.status)
            assertEquals(100L, restored.last().fileTransfer?.transferred)
            assertTrue(restored.last().fileTransfer?.error.orEmpty().contains("interrupted"))
        }
    }
    @Test fun nativeMessageStyleSurvivesRestart() {
        withHistoryDirectory("msngr-history-native-style") { directory ->
            val styled = message(1).copy(nativeStyle = org.aralozkaya.msngr.NativeTextStyle(
                strikeout = true, underline = true, colorRgb = 0x123456, size = 24)
                .withFontStyle(org.aralozkaya.msngr.NativeFontStyle.BlackItalic))
            FileConversationHistoryStore(directory).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(styled)))
            }
            FileConversationHistoryStore(directory).apply {
                selectAccount(ACCOUNT)
                loadLatest(CONTACT)
                assertEquals(styled, messages.value.getValue(CONTACT).single())
            }
        }
    }
    @Test
    fun offlineMessagesOlderThanLoadedPagesAreDurableAndDeduplicatedAcrossRestart() {
        withHistoryDirectory("msngr-history-offline") { directory ->
            val original = (10L..16L).map(::message)
            FileConversationHistoryStore(directory, pageSize = 2).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to original))
            }
            val offline = message(-50).copy(timestampMillis = 1L, senderEmail = CONTACT)
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.loadLatest(CONTACT)
            assertEquals(listOf(16L), store.loadedIds())
            assertTrue(store.persistOfflineMessage(offline))
            assertFalse(store.persistOfflineMessage(offline))
            assertEquals(listOf(offline) + original, store.messages.value.getValue(CONTACT))
            val restarted = FileConversationHistoryStore(directory, pageSize = 2)
            restarted.selectAccount(ACCOUNT)
            restarted.loadLatest(CONTACT)
            assertFalse(restarted.persistOfflineMessage(offline))
            while (restarted.pageState().canLoadOlder) restarted.loadOlder(CONTACT)
            assertEquals(listOf(offline) + original, restarted.messages.value.getValue(CONTACT))
            restarted.selectAccount("another-account")
            assertTrue(restarted.persistOfflineMessage(offline))
        }
    }

    @Test
    fun offlineHistoryReplacementRecoversTheBackupAfterAnInterruptedRename() {
        withHistoryDirectory("msngr-history-offline-recovery") { directory ->
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to listOf(message(10))))
            val contactDirectory = directory.walkTopDown().first { it.isDirectory && it.listFiles().orEmpty().any { child -> child.name.startsWith("chunk-") } }
            assertTrue(contactDirectory.renameTo(File(contactDirectory.parentFile, "${contactDirectory.name}.offline-backup")))
            val restarted = FileConversationHistoryStore(directory, pageSize = 2)
            restarted.selectAccount(ACCOUNT)
            assertTrue(restarted.persistOfflineMessage(message(-1).copy(timestampMillis = 1L)))
            assertEquals(listOf(-1L, 10L), restarted.loadedIds())
        }
    }

    @Test
    fun failedBackupRecoveryKeepsReceivingMessagesAndRetriesForTheOriginalAccount() {
        withHistoryDirectory("msngr-history-pending-recovery") { directory ->
            val store = FileConversationHistoryStore(directory)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to listOf(message(1))))
            val contact = directory.walkTopDown().first { it.name == "chunk-00000000.bin" }.parentFile!!
            val original = File(contact.parentFile, "original")
            val backup = File(contact.parentFile, "${contact.name}.offline-backup")
            assertTrue(contact.renameTo(original))
            backup.writeText("invalid backup")
            store.deselectAccount()
            store.selectAccount(ACCOUNT)

            val other = message(3).copy(contactId = "another-friend")
            store.merge(mapOf(CONTACT to listOf(message(2)), other.contactId to listOf(other)))
            assertEquals(listOf(2L), store.loadedIds())
            assertEquals(listOf(other), store.messages.value[other.contactId])
            store.selectAccount("another-account")
            store.loadLatest(CONTACT)
            assertTrue(store.loadedIds().isEmpty())
            assertTrue(backup.delete())
            assertTrue(original.renameTo(backup))
            store.selectAccount(ACCOUNT)
            assertEquals(listOf(1L, 2L), store.loadedIds())

            val restarted = FileConversationHistoryStore(directory)
            restarted.selectAccount(ACCOUNT)
            restarted.loadLatest(CONTACT)
            assertEquals(listOf(1L, 2L), restarted.loadedIds())
        }
    }

    @Test
    fun appendAfterInterruptedChunkReplacementKeepsThePreviousMessages() {
        withHistoryDirectory("msngr-history-chunk-recovery") { directory ->
            FileConversationHistoryStore(directory).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(message(1))))
            }
            val chunk = directory.walkTopDown().single { it.extension == "bin" }
            assertTrue(chunk.renameTo(File(chunk.parentFile, "${chunk.name}.bak")))
            FileConversationHistoryStore(directory).apply {
                selectAccount(ACCOUNT)
                loadLatest(CONTACT)
                assertEquals(listOf(1L), loadedIds())
                merge(mapOf(CONTACT to listOf(message(2))))
            }
            FileConversationHistoryStore(directory).apply {
                selectAccount(ACCOUNT)
                loadLatest(CONTACT)
                assertEquals(listOf(1L, 2L), loadedIds())
            }
        }
    }

    @Test
    fun newMessagesSurviveAnUnreadableLatestChunkWithoutReplacingIt() {
        withHistoryDirectory("msngr-history-unreadable-tail") { directory ->
            FileConversationHistoryStore(directory, pageSize = 1).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(message(1), message(2))))
            }
            val tail = directory.walkTopDown().single { it.name == "chunk-00000001.bin" }
            val unreadable = tail.readBytes().apply { this[7] = 99 } // Future chunk version
            tail.writeBytes(unreadable)
            FileConversationHistoryStore(directory, pageSize = 1).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(message(3))))
            }
            assertArrayEquals(unreadable, tail.readBytes())
            FileConversationHistoryStore(directory, pageSize = 1).apply {
                selectAccount(ACCOUNT)
                loadLatest(CONTACT)
                assertEquals(listOf(3L), loadedIds())
                while (pageState().canLoadOlder) loadOlder(CONTACT)
                assertEquals(listOf(1L, 3L), loadedIds())
            }
        }
    }

    @Test
    fun clockRollbackInsertsLiveMessagesIntoEarlierPagesWithoutReplayingOldBubbles() {
        withHistoryDirectory("msngr-history-clock-rollback") { directory ->
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to (1L..6L).map(::message)))
            store.deselectAccount()
            store.selectAccount(ACCOUNT)
            store.loadLatest(CONTACT)
            val late = message(9).copy(timestampMillis = message(2).timestampMillis)
            val snapshot = mapOf(CONTACT to listOf(message(1), late, message(7)))
            repeat(2) { store.merge(snapshot) }
            assertFalse(1L in store.loadedIds())
            assertTrue(late in store.messages.value.getValue(CONTACT))

            val reopened = FileConversationHistoryStore(directory, pageSize = 2)
            reopened.selectAccount(ACCOUNT)
            reopened.loadLatest(CONTACT)
            assertEquals(listOf(6L, 7L), reopened.loadedIds())
            reopened.loadOlder(CONTACT)
            assertEquals(listOf(4L, 5L, 6L, 7L), reopened.loadedIds())
            reopened.loadOlder(CONTACT)
            assertEquals(listOf(9L, 3L, 4L, 5L, 6L, 7L), reopened.loadedIds())
            reopened.loadOlder(CONTACT)
            assertEquals(listOf(1L, 2L, 9L, 3L, 4L, 5L, 6L, 7L), reopened.loadedIds())
        }
    }

    @Test
    fun offlineDeliveryPreservesAHistoryPathThatCannotBeListed() {
        withHistoryDirectory("msngr-history-listing-failure") { directory ->
            val store = FileConversationHistoryStore(directory)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to listOf(message(2))))
            val path = directory.walkTopDown().single { it.extension == "bin" }.parentFile!!
            assertTrue(path.renameTo(File(path.parentFile, "saved-pages")))
            path.writeText("unrecognized history")
            assertThrows(IllegalStateException::class.java) { store.persistOfflineMessage(message(1)) }
            assertEquals("unrecognized history", path.readText())
        }
    }

    @Test
    fun offlineDeliveryKeepsTheCurrentSendingStateOfOtherMessages() {
        withHistoryDirectory("msngr-history-live-status") { directory ->
            val store = FileConversationHistoryStore(directory)
            store.selectAccount(ACCOUNT)
            val sending = message(2).copy(isSending = true)
            store.merge(mapOf(CONTACT to listOf(sending)))
            assertTrue(store.persistOfflineMessage(message(1)))
            assertEquals(listOf(message(1), sending), store.messages.value[CONTACT])
        }
    }

    @Test
    fun blockedEarlierPageRetainsLateLiveMessagesUntilTheyCanBeSaved() {
        withHistoryDirectory("msngr-history-late-retry") { directory ->
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to (1L..5L).map(::message)))
            val firstPage = directory.walkTopDown().single { it.name == "chunk-00000000.bin" }
            val original = firstPage.readBytes()
            firstPage.writeText("unreadable")
            val late = message(7).copy(timestampMillis = 500L)
            store.merge(mapOf(CONTACT to listOf(late)))
            assertEquals("unreadable", firstPage.readText())
            assertTrue(late in store.messages.value.getValue(CONTACT))
            store.selectAccount("another-account")
            firstPage.writeBytes(original)
            store.selectAccount(ACCOUNT)

            val reopened = FileConversationHistoryStore(directory, pageSize = 2)
            reopened.selectAccount(ACCOUNT)
            reopened.loadLatest(CONTACT)
            while (reopened.pageState().canLoadOlder) reopened.loadOlder(CONTACT)
            assertEquals(listOf(late) + (1L..5L).map(::message), reopened.messages.value[CONTACT])
        }
    }

    @Test
    fun deliveryUpdateWaitsForItsUnreadablePageWithoutAppendingAnotherCopy() {
        withHistoryDirectory("msngr-history-unreadable-update") { directory ->
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to (1L..4L).map(::message)))
            val first = directory.walkTopDown().single { it.name == "chunk-00000000.bin" }
            val original = first.readBytes()
            first.writeText("unreadable")
            val update = message(2).copy(deliveryError = "Rejected")
            store.merge(mapOf(CONTACT to listOf(update)))
            assertEquals(2, directory.historyChunkCount())
            first.writeBytes(original)
            store.merge(emptyMap())

            val reopened = FileConversationHistoryStore(directory, pageSize = 2)
            reopened.selectAccount(ACCOUNT)
            reopened.loadLatest(CONTACT)
            assertEquals(listOf(3L, 4L), reopened.loadedIds())
            reopened.loadOlder(CONTACT)
            assertEquals(listOf(message(1), update, message(3), message(4)), reopened.messages.value[CONTACT])
        }
    }

    @Test
    fun failedGlobalEraseKeepsTheCurrentHistoryAndCanBeRetried() {
        withHistoryDirectory("msngr-history-erase-failure") { directory ->
            val legacy = File(directory.parentFile, "conversation_history.bin")
            val backup = File(directory.parentFile, "${legacy.name}.bak")
            FileConversationHistoryStore(directory, legacy).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(message(1))))
                // A nonempty directory cannot be deleted as a legacy backup file on any platform.
                assertTrue(backup.mkdir())
                backup.resolve("blocking-file").writeText("fixture")
                val chunk = directory.walkTopDown().single { it.extension == "bin" }
                val blockedWrite = File(chunk.parentFile, "${chunk.name}.tmp")
                assertTrue(blockedWrite.mkdir())
                blockedWrite.resolve("blocking-file").writeText("fixture")
                merge(mapOf(CONTACT to listOf(message(2))))
                assertEquals(listOf(1L, 2L), loadedIds())
                assertThrows(IllegalStateException::class.java) { clearAll() }
                assertTrue(blockedWrite.deleteRecursively())
                deselectAccount()
                selectAccount(ACCOUNT)
                loadLatest(CONTACT)
                assertEquals(listOf(1L), loadedIds())
                assertEquals(1, directory.historyChunkCount())
                assertTrue(backup.deleteRecursively())
                clearAll()
                assertTrue(messages.value.isEmpty())
            }
            FileConversationHistoryStore(directory, legacy).apply {
                selectAccount(ACCOUNT)
                loadLatest(CONTACT)
                assertTrue(loadedIds().isEmpty())
            }
        }
    }

    @Test
    fun erasingHistoryAlsoErasesInterruptedOfflineReplacements() {
        withHistoryDirectory("msngr-history-erase-recovery") { directory ->
            FileConversationHistoryStore(directory).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(message(1))))
                val conversation = directory.walkTopDown().single { it.extension == "bin" }.parentFile!!
                for (suffix in listOf("offline-backup", "offline-pending")) {
                    assertTrue(conversation.copyRecursively(File(conversation.parentFile, "${conversation.name}.$suffix")))
                }
                clearContact(CONTACT)
            }
            FileConversationHistoryStore(directory).apply {
                selectAccount(ACCOUNT)
                loadLatest(CONTACT)
                assertTrue(loadedIds().isEmpty())
                assertEquals(0, directory.historyChunkCount())
            }
        }
    }

    @Test
    fun clearContactErasesAnInvalidBackupAndItsPendingWrites() {
        withHistoryDirectory("msngr-history-erase-invalid-backup") { directory ->
            val store = FileConversationHistoryStore(directory)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to listOf(message(1))))
            val contact = directory.walkTopDown().single { it.extension == "bin" }.parentFile!!
            val backup = File(contact.parentFile, "${contact.name}.offline-backup")
            assertTrue(contact.deleteRecursively())
            backup.writeText("invalid backup")
            store.deselectAccount()
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to listOf(message(2))))
            assertEquals(listOf(2L), store.loadedIds())

            store.clearContact(CONTACT)
            assertFalse(backup.exists())
            store.deselectAccount()
            store.selectAccount(ACCOUNT)
            store.loadLatest(CONTACT)
            assertTrue(store.loadedIds().isEmpty())
            assertEquals(0, directory.historyChunkCount())
        }
    }

    @Test
    fun failedMigrationPreservesTheLegacyFileForRecovery() {
        withHistoryDirectory("msngr-history-invalid-legacy") { directory ->
            val legacy = File(directory.parentFile, "conversation_history.bin")
            legacy.writeText("unrecognized format")
            FileConversationHistoryStore(directory, legacy).selectAccount(ACCOUNT)
            assertEquals("unrecognized format", legacy.readText())
        }
    }

    @Test
    fun identicalLiveSnapshotRetriesAPartialWriteWithoutDuplicatingMessages() {
        withHistoryDirectory("msngr-history-live-retry") { directory ->
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to listOf(message(1))))
            val firstChunk = directory.walkTopDown().single { it.name == "chunk-00000000.bin" }
            val obstruction = File(firstChunk.parentFile, "chunk-00000001.bin.tmp")
            assertTrue(obstruction.mkdir())
            File(obstruction, "occupied").writeText("keep the temporary path unavailable")

            val entries = (1L..6L).map(::message)
            val snapshot = mapOf(CONTACT to entries)
            store.merge(snapshot)
            assertEquals(entries, store.messages.value[CONTACT])
            assertEquals(1, directory.historyChunkCount())
            store.deselectAccount()
            store.selectAccount("another-account")
            assertTrue(store.messages.value.isEmpty())
            store.selectAccount(ACCOUNT)
            assertEquals(entries, store.messages.value[CONTACT])
            assertTrue(obstruction.deleteRecursively())

            store.merge(snapshot)
            val reopened = FileConversationHistoryStore(directory, pageSize = 2)
            reopened.selectAccount(ACCOUNT)
            reopened.loadLatest(CONTACT)
            while (reopened.pageState().canLoadOlder) reopened.loadOlder(CONTACT)
            assertEquals(entries, reopened.messages.value[CONTACT])
            assertEquals(3, directory.historyChunkCount())
        }
    }

    @Test
    fun deliveryUpdateAfterPartialWriteRecoveryStaysInItsOriginalPage() {
        withHistoryDirectory("msngr-history-recovered-update") { directory ->
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to listOf(message(1))))
            val firstChunk = directory.walkTopDown().single { it.extension == "bin" }
            val obstruction = File(firstChunk.parentFile, "chunk-00000002.bin.tmp")
            assertTrue(obstruction.mkdir())
            File(obstruction, "occupied").writeText("prevent the third page from being written")
            val batch = (2L..6L).map(::message)
            store.merge(mapOf(CONTACT to batch))
            assertEquals(2, directory.historyChunkCount())
            store.selectAccount("another-account")
            assertTrue(obstruction.deleteRecursively())
            store.selectAccount(ACCOUNT)
            assertEquals(batch, store.messages.value[CONTACT])
            assertTrue(store.pageState().canLoadOlder)

            val rejected = message(2).copy(deliveryError = "Rejected")
            store.merge(mapOf(CONTACT to listOf(rejected)))
            assertTrue(store.pageState().canLoadOlder)
            assertEquals(3, directory.historyChunkCount())
            val restarted = FileConversationHistoryStore(directory, pageSize = 2)
            restarted.selectAccount(ACCOUNT)
            restarted.loadLatest(CONTACT)
            assertEquals(listOf(5L, 6L), restarted.loadedIds())
            restarted.loadOlder(CONTACT)
            assertEquals(listOf(3L, 4L, 5L, 6L), restarted.loadedIds())
            restarted.loadOlder(CONTACT)
            assertEquals(listOf(message(1), rejected) + (3L..6L).map(::message), restarted.messages.value[CONTACT])
        }
    }

    @Test
    fun offlinePersistencePropagatesDiskFailuresInsteadOfAcknowledgingUnsavedMessages() {
        withHistoryDirectory("msngr-history-offline-failure") { directory ->
            val store = FileConversationHistoryStore(File(directory, "history"))
            store.selectAccount(ACCOUNT)
            File(directory, "history").deleteRecursively()
            File(directory, "history").writeText("not a directory")
            assertTrue(runCatching { store.persistOfflineMessage(message(-1)) }.isFailure)
            assertTrue(store.messages.value.isEmpty())
        }
    }
    @Test
    fun groupSendersSurviveRestartAndSameNamedGroupsKeepSeparateHistories() {
        withHistoryDirectory("msngr-group-history-test") { directory ->
            val first = message(1).copy(contactId = "circle-one@live.com", senderEmail = "alice@example.com", senderName = "Alice")
            val second = message(2).copy(contactId = "circle-two@live.com", senderEmail = "bob@example.com", senderName = "Bob")
            FileConversationHistoryStore(directory).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(first.contactId to listOf(first), second.contactId to listOf(second)))
            }
            FileConversationHistoryStore(directory).apply {
                selectAccount(ACCOUNT)
                loadLatest(first.contactId)
                loadLatest(second.contactId)
                assertEquals(listOf(first), messages.value[first.contactId])
                assertEquals(listOf(second), messages.value[second.contactId])
            }
        }
    }

    @Test
    fun deliveryUpdatesReplaceBubblesAcrossChunksAndSurviveRestart() {
        withHistoryDirectory("msngr-history-delivery-test") { directory ->
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            val pending = (0L..4L).map { message(it).copy(author = MessageAuthor.Me, isSending = true) }
            store.merge(mapOf(CONTACT to pending))
            assertEquals(pending, store.messages.value.getValue(CONTACT))
            val completed = pending.map {
                it.copy(isSending = false, deliveryError = if (it.id == 0L) "Rejected" else null)
            }
            store.merge(mapOf(CONTACT to completed))
            assertEquals(completed, store.messages.value.getValue(CONTACT))

            val restored = FileConversationHistoryStore(directory, pageSize = 2)
            restored.selectAccount(ACCOUNT)
            restored.loadLatest(CONTACT)
            restored.loadOlder(CONTACT)
            restored.loadOlder(CONTACT)
            assertEquals(completed, restored.messages.value.getValue(CONTACT))
            assertEquals(3, directory.historyChunkCount())
        }
    }

    @Test
    fun interruptedSendRestoresWithUnconfirmedDeliveryError() {
        withHistoryDirectory("msngr-history-interrupted-send-test") { directory ->
            FileConversationHistoryStore(directory).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(message(0).copy(isSending = true))))
            }
            FileConversationHistoryStore(directory).apply {
                selectAccount(ACCOUNT)
                loadLatest(CONTACT)
                val restored = messages.value.getValue(CONTACT).single()
                assertFalse(restored.isSending)
                assertTrue(restored.deliveryError.orEmpty().contains("could not be confirmed"))
            }
        }
    }

    @Test
    fun inMemoryHistoryUpdatesDeliveryWithoutDuplicatingMessages() {
        val store = InMemoryConversationHistoryStore()
        store.selectAccount(ACCOUNT)
        val pending = message(0).copy(isSending = true)
        store.merge(mapOf(CONTACT to listOf(pending)))
        val sent = pending.copy(isSending = false)
        store.merge(mapOf(CONTACT to listOf(sent)))
        assertEquals(listOf(sent), store.messages.value.getValue(CONTACT))
    }

    @Test
    fun fileStoreLoadsExactlyOneSplitFileAtATime() {
        withHistoryDirectory("msngr-history-paging-test") { directory ->
            val messages = (0L..7L).map(::message)
            FileConversationHistoryStore(directory, pageSize = 3).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to messages))
            }

            assertEquals(3, directory.historyChunkCount())
            val restored = FileConversationHistoryStore(directory, pageSize = 3)
            restored.selectAccount(ACCOUNT.uppercase())

            assertTrue(restored.messages.value.isEmpty())
            assertTrue(restored.pageStates.value.isEmpty())

            restored.loadLatest(CONTACT)
            assertEquals(listOf(6L, 7L), restored.loadedIds())
            assertTrue(restored.pageState().canLoadOlder)

            restored.loadOlder(CONTACT)
            assertEquals(listOf(3L, 4L, 5L, 6L, 7L), restored.loadedIds())
            assertTrue(restored.pageState().canLoadOlder)

            restored.loadOlder(CONTACT)
            assertEquals((0L..7L).toList(), restored.loadedIds())
            assertFalse(restored.pageState().canLoadOlder)
        }
    }

    @Test
    fun appendingAfterRestartReadsAndRewritesOnlyTheLatestSplit() {
        withHistoryDirectory("msngr-history-append-test") { directory ->
            FileConversationHistoryStore(directory, pageSize = 2).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to (0L..4L).map(::message)))
            }

            FileConversationHistoryStore(directory, pageSize = 2).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(message(0), message(5))))
                assertEquals(listOf(4L, 5L), loadedIds())
                assertTrue(pageState().canLoadOlder)
            }

            FileConversationHistoryStore(directory, pageSize = 2).apply {
                selectAccount(ACCOUNT)
                loadLatest(CONTACT)
                assertEquals(listOf(4L, 5L), loadedIds())
            }
            assertEquals(3, directory.historyChunkCount())
        }
    }

    @Test
    fun splitHistoryKeepsAccountsSeparate() {
        withHistoryDirectory("msngr-history-accounts-test") { directory ->
            FileConversationHistoryStore(directory, pageSize = 2).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(message(1))))
                selectAccount("second@example.com")
                merge(mapOf(CONTACT to listOf(message(2))))
            }

            FileConversationHistoryStore(directory, pageSize = 2).apply {
                selectAccount(ACCOUNT)
                loadLatest(CONTACT)
                assertEquals(listOf(1L), loadedIds())
                selectAccount("SECOND@example.com")
                loadLatest(CONTACT)
                assertEquals(listOf(2L), loadedIds())
            }
        }
    }

    @Test
    fun legacyFileIsStreamedIntoSplitFilesWithoutEagerlyPublishingMessages() {
        withHistoryDirectory("msngr-history-migration-test") { directory ->
            val legacyFile = File(directory.parentFile, "conversation_history.bin")
            writeLegacyHistory(legacyFile, (0L..4L).map(::message))

            val store = FileConversationHistoryStore(
                directory = directory,
                legacyFile = legacyFile,
                pageSize = 2,
            )
            store.selectAccount(ACCOUNT.uppercase())

            assertFalse(legacyFile.exists())
            assertEquals(3, directory.historyChunkCount())
            assertTrue(store.messages.value.isEmpty())
            store.loadLatest(CONTACT)
            assertEquals(listOf(4L), store.loadedIds())
            store.loadOlder(CONTACT)
            assertEquals(listOf(2L, 3L, 4L), store.loadedIds())
            store.loadOlder(CONTACT)
            assertEquals((0L..4L).map(::message), store.messages.value.getValue(CONTACT))
        }
    }

    @Test
    fun clearAllRemovesEveryAccountsSplitHistory() {
        withHistoryDirectory("msngr-history-clear-test") { directory ->
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            listOf(ACCOUNT, "second@example.com").forEachIndexed { index, account ->
                store.selectAccount(account)
                store.merge(mapOf(CONTACT to listOf(message(index.toLong()))))
            }

            store.clearAll()

            assertEquals(0, directory.historyChunkCount())
            val restored = FileConversationHistoryStore(directory, pageSize = 2)
            listOf(ACCOUNT, "second@example.com").forEach { account ->
                restored.selectAccount(account)
                restored.loadLatest(CONTACT)
                assertTrue(restored.messages.value.getValue(CONTACT).isEmpty())
            }
        }
    }

    @Test
    fun clearContactRemovesUnloadedChunksAndPreservesOtherContactsAndAccounts() {
        withHistoryDirectory("msngr-history-clear-contact-test") { directory ->
            val other = "other@example.com"
            val otherMessage = message(20).copy(contactId = other)
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to (0L..6L).map(::message), other to listOf(otherMessage)))
            store.selectAccount("second@example.com")
            store.merge(mapOf(CONTACT to listOf(message(30))))
            store.selectAccount(ACCOUNT)
            store.loadLatest(CONTACT)
            assertTrue(store.pageState().canLoadOlder)

            store.clearContact(CONTACT)
            store.loadOlder(CONTACT)
            assertTrue(store.messages.value[CONTACT].isNullOrEmpty())
            assertTrue(store.pageState().isInitialPageLoaded)
            assertFalse(store.pageState().canLoadOlder)
            assertEquals(2, directory.historyChunkCount())

            val restored = FileConversationHistoryStore(directory, pageSize = 2)
            restored.selectAccount(ACCOUNT)
            restored.loadLatest(CONTACT)
            assertTrue(restored.loadedIds().isEmpty())
            restored.loadLatest(other)
            assertEquals(listOf(otherMessage), restored.messages.value[other])
            restored.selectAccount("second@example.com")
            restored.loadLatest(CONTACT)
            assertEquals(listOf(30L), restored.loadedIds())

            store.merge(mapOf(CONTACT to listOf(message(40))))
            store.loadOlder(CONTACT)
            assertEquals(listOf(40L), store.loadedIds())
            assertFalse(store.pageState().canLoadOlder)
        }
    }

    @Test
    fun clearContactBeforeLoadingAlsoWorksAfterLegacyMigration() {
        withHistoryDirectory("msngr-history-clear-migrated-test") { directory ->
            val legacy = File(directory.parentFile, "conversation_history.bin")
            writeLegacyHistory(legacy, (0L..6L).map(::message))
            val store = FileConversationHistoryStore(directory, legacy, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.clearContact(CONTACT)
            store.clearContact(CONTACT)
            assertEquals(0, directory.historyChunkCount())
            FileConversationHistoryStore(directory, legacy, pageSize = 2).apply {
                selectAccount(ACCOUNT)
                loadLatest(CONTACT)
                assertTrue(loadedIds().isEmpty())
            }
        }
    }

    @Test
    fun inMemoryClearContactPreservesOtherContactsAndAccounts() {
        val store = InMemoryConversationHistoryStore()
        val other = "other@example.com"
        val otherMessage = message(2).copy(contactId = other)
        store.selectAccount("second@example.com")
        store.merge(mapOf(CONTACT to listOf(message(3))))
        store.selectAccount(ACCOUNT)
        store.merge(mapOf(CONTACT to listOf(message(1)), other to listOf(otherMessage)))
        store.clearContact(CONTACT)
        assertTrue(store.messages.value[CONTACT].isNullOrEmpty())
        assertEquals(listOf(otherMessage), store.messages.value[other])
        assertEquals(
            ConversationHistoryPageState(isInitialPageLoaded = true),
            store.pageStates.value[CONTACT],
        )
        store.selectAccount("second@example.com")
        assertEquals(listOf(message(3)), store.messages.value[CONTACT])
        store.selectAccount(ACCOUNT)
        assertTrue(store.messages.value[CONTACT].isNullOrEmpty())
    }

    @Test
    fun replayedSnapshotsAfterRestartSkipReadingEarlierChunks() {
        withHistoryDirectory("msngr-history-replay-index") { directory ->
            FileConversationHistoryStore(directory, pageSize = 2).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to (0L..4L).map(::message)))
            }
            val contactDir = directory.walkTopDown().single { it.name == "chunk-00000000.bin" }.parentFile!!
            val chunk0 = File(contactDir, "chunk-00000000.bin")
            val chunk1 = File(contactDir, "chunk-00000001.bin")
            val original0 = chunk0.readBytes()
            val original1 = chunk1.readBytes()
            chunk0.writeText("unreadable")
            chunk1.writeText("unreadable")

            val restarted = FileConversationHistoryStore(directory, pageSize = 2)
            restarted.selectAccount(ACCOUNT)
            restarted.merge(mapOf(CONTACT to listOf(message(0), message(5))))
            restarted.merge(mapOf(CONTACT to listOf(message(0), message(5), message(6))))
            assertEquals(listOf(4L, 5L, 6L), restarted.loadedIds())
            assertTrue(restarted.pageState().canLoadOlder)
            assertEquals("unreadable", chunk0.readText())
            assertEquals("unreadable", chunk1.readText())

            chunk0.writeBytes(original0)
            chunk1.writeBytes(original1)
            val reopened = FileConversationHistoryStore(directory, pageSize = 2)
            reopened.selectAccount(ACCOUNT)
            reopened.loadLatest(CONTACT)
            while (reopened.pageState().canLoadOlder) reopened.loadOlder(CONTACT)
            assertEquals((0L..6L).map(::message), reopened.messages.value[CONTACT])
        }
    }

    @Test
    fun preIndexHistoryBuildsIndexOnFirstReplayAndSkipsFullScansAfterward() {
        withHistoryDirectory("msngr-history-preindex-upgrade") { directory ->
            FileConversationHistoryStore(directory, pageSize = 2).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to (0L..4L).map(::message)))
            }
            val contactDir = directory.walkTopDown().single { it.name == "chunk-00000000.bin" }.parentFile!!
            File(contactDir, "chunk-index.idx").delete()
            File(contactDir, "chunk-index.idx.bak").delete()

            val restarted = FileConversationHistoryStore(directory, pageSize = 2)
            restarted.selectAccount(ACCOUNT)
            restarted.merge(mapOf(CONTACT to listOf(message(0), message(5))))
            assertEquals(listOf(4L, 5L), restarted.loadedIds())
            assertTrue(restarted.pageState().canLoadOlder)

            val chunk0 = File(contactDir, "chunk-00000000.bin")
            val original0 = chunk0.readBytes()
            chunk0.writeText("unreadable")
            restarted.merge(mapOf(CONTACT to listOf(message(0), message(5), message(6))))
            assertEquals(listOf(4L, 5L, 6L), restarted.loadedIds())
            assertEquals("unreadable", chunk0.readText())

            chunk0.writeBytes(original0)
            val reopened = FileConversationHistoryStore(directory, pageSize = 2)
            reopened.selectAccount(ACCOUNT)
            reopened.loadLatest(CONTACT)
            while (reopened.pageState().canLoadOlder) reopened.loadOlder(CONTACT)
            assertEquals((0L..6L).map(::message), reopened.messages.value[CONTACT])
        }
    }

    @Test
    fun genuineUpdatesToSealedOlderMessagesAfterRestartStillReconcile() {
        withHistoryDirectory("msngr-history-sealed-reconcile") { directory ->
            FileConversationHistoryStore(directory, pageSize = 2).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to (0L..4L).map(::message)))
            }
            val editedContent = message(1).copy(deliveryError = "Rejected")
            val movedTimestamp = message(0).copy(timestampMillis = 99_000L)
            val lateMessage = message(9).copy(timestampMillis = 500L)

            FileConversationHistoryStore(directory, pageSize = 2).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(editedContent, movedTimestamp, lateMessage)))
            }

            val reopened = FileConversationHistoryStore(directory, pageSize = 2)
            reopened.selectAccount(ACCOUNT)
            reopened.loadLatest(CONTACT)
            while (reopened.pageState().canLoadOlder) reopened.loadOlder(CONTACT)
            assertEquals(
                listOf(lateMessage, editedContent, message(2), message(3), message(4), movedTimestamp),
                reopened.messages.value[CONTACT],
            )
        }
    }

    @Test
    fun regularFileHistoryPathDoesNotCrashLoadLatestLoadOlderOrRepository() {
        withHistoryDirectory("msngr-history-regular-file-load") { directory ->
            FileConversationHistoryStore(directory, pageSize = 2).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to (0L..4L).map(::message)))
            }
            val path = directory.walkTopDown().single { it.name == "chunk-00000000.bin" }.parentFile!!
            val savedPages = File(path.parentFile, "saved-pages")
            assertTrue(path.renameTo(savedPages))
            path.writeText("unrecognized history")

            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.loadLatest(CONTACT)
            assertTrue(store.messages.value[CONTACT].orEmpty().isEmpty())
            assertEquals(
                ConversationHistoryPageState(isInitialPageLoaded = true, canLoadOlder = false),
                store.pageState(),
            )
            assertEquals("unrecognized history", path.readText())
            assertThrows(IllegalStateException::class.java) { store.persistOfflineMessage(message(-1)) }

            store.merge(mapOf(CONTACT to listOf(message(5))))
            assertEquals(listOf(5L), store.loadedIds())
            store.loadLatest(CONTACT)
            assertEquals(listOf(5L), store.loadedIds())

            assertTrue(path.delete())
            assertTrue(savedPages.renameTo(path))
            store.loadLatest(CONTACT)
            assertEquals(listOf(4L, 5L), store.loadedIds())
            store.merge(emptyMap())
            assertEquals(listOf(4L, 5L), store.loadedIds())

            val reader = FileConversationHistoryStore(directory, pageSize = 2)
            reader.selectAccount(ACCOUNT)
            reader.loadLatest(CONTACT)
            assertEquals(listOf(4L, 5L), reader.loadedIds())
            assertTrue(reader.pageState().canLoadOlder)
            assertTrue(path.renameTo(savedPages))
            path.writeText("unrecognized history")
            reader.loadOlder(CONTACT)
            assertEquals(listOf(4L, 5L), reader.loadedIds())
            assertEquals(
                ConversationHistoryPageState(isInitialPageLoaded = true, canLoadOlder = false),
                reader.pageState(),
            )
            assertEquals("unrecognized history", path.readText())
            assertTrue(path.delete())
            assertTrue(savedPages.renameTo(path))
        }

        withHistoryDirectory("msngr-history-repo-regular-file") { directory ->
            val request = SignInRequest(
                MockServerData.ACCOUNT_EMAIL,
                MockServerData.ACCOUNT_PASSWORD,
                ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides()),
            )
            val accountId = AccountIdentity.forServer(request.email, request.serverConfig, true).storageId
            FileConversationHistoryStore(directory, pageSize = 1).apply {
                selectAccount(accountId)
                merge(mapOf("selin" to (0L..1L).map { message(it).copy(contactId = "selin") }))
            }
            val accountDir = File(directory, accountId.trim().lowercase(java.util.Locale.ROOT).sha256Hex())
            val contactPath = File(accountDir, CONTACT.sha256Hex())
            contactPath.writeText("unrecognized history")

            val repository = MessengerRepository(
                MockMsnp18Client(signInDelayMillis = 0),
                historyStore = FileConversationHistoryStore(directory, pageSize = 1),
            )
            runBlocking {
                try {
                    repository.signIn(request).getOrThrow()
                    repository.loadConversation(CONTACT)
                    assertEquals(
                        ConversationState(isHistoryLoaded = true, canLoadOlderMessages = false),
                        repository.conversation(CONTACT).first(),
                    )
                    assertEquals("unrecognized history", contactPath.readText())

                    repository.loadConversation("selin")
                    assertTrue(repository.conversation("selin").first().canLoadOlderMessages)
                    val selinPath = File(accountDir, "selin".sha256Hex())
                    val selinBackup = File(accountDir, "selin-saved")
                    assertTrue(selinPath.renameTo(selinBackup))
                    selinPath.writeText("unrecognized history")
                    repository.loadOlderMessages("selin")
                    assertFalse(repository.conversation("selin").first().canLoadOlderMessages)
                    assertEquals("unrecognized history", selinPath.readText())
                } finally {
                    repository.logout()
                }
            }
        }
    }

    @Test
    fun retriedTimestampChangeReordersPageInsteadOfWritingUnsortedChunk() {
        withHistoryDirectory("msngr-history-retry-timestamp") { directory ->
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to listOf(message(1), message(2))))

            val path = directory.walkTopDown().single { it.name == "chunk-00000000.bin" }.parentFile!!
            val savedPages = File(path.parentFile, "saved-pages")
            assertTrue(path.renameTo(savedPages))
            path.writeText("unrecognized history")

            store.deselectAccount()
            store.selectAccount(ACCOUNT)
            val movedFirst = message(1).copy(timestampMillis = 3_000L)
            store.merge(mapOf(CONTACT to listOf(movedFirst)))

            assertTrue(path.delete())
            assertTrue(savedPages.renameTo(path))
            store.deselectAccount()
            store.selectAccount(ACCOUNT)

            val reopened = FileConversationHistoryStore(directory, pageSize = 2)
            reopened.selectAccount(ACCOUNT)
            reopened.loadLatest(CONTACT)
            assertEquals(listOf(message(2), movedFirst), reopened.messages.value[CONTACT])

            val chunk0Tmp = File(path, "chunk-00000000.bin.tmp")
            assertTrue(chunk0Tmp.mkdir())
            File(chunk0Tmp, "occupied").writeText("obstruct")
            val movedSecond = message(2).copy(timestampMillis = 5_000L)
            reopened.merge(mapOf(CONTACT to listOf(movedSecond)))
            assertEquals(listOf(movedFirst, movedSecond), reopened.messages.value[CONTACT])
            assertTrue(chunk0Tmp.deleteRecursively())
            reopened.merge(emptyMap())

            val verified = FileConversationHistoryStore(directory, pageSize = 2)
            verified.selectAccount(ACCOUNT)
            verified.loadLatest(CONTACT)
            assertEquals(listOf(movedFirst, movedSecond), verified.messages.value[CONTACT])
        }
    }

    @Test
    fun timestampMovePastLatestWithoutIndexDoesNotDuplicateOlderMessage() {
        withHistoryDirectory("msngr-history-move-no-index") { directory ->
            FileConversationHistoryStore(directory, pageSize = 2).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to (0L..4L).map(::message)))
            }
            val contactDir = directory.walkTopDown().single { it.name == "chunk-00000000.bin" }.parentFile!!
            File(contactDir, "chunk-index.idx").delete()
            File(contactDir, "chunk-index.idx.bak").delete()

            val moved = message(0).copy(timestampMillis = 99_000L)
            val restarted = FileConversationHistoryStore(directory, pageSize = 2)
            restarted.selectAccount(ACCOUNT)
            restarted.merge(mapOf(CONTACT to listOf(moved)))

            val reopened = FileConversationHistoryStore(directory, pageSize = 2)
            reopened.selectAccount(ACCOUNT)
            reopened.loadLatest(CONTACT)
            while (reopened.pageState().canLoadOlder) reopened.loadOlder(CONTACT)
            assertEquals(
                listOf(message(1), message(2), message(3), message(4), moved),
                reopened.messages.value[CONTACT],
            )

            val chunk0 = File(contactDir, "chunk-00000000.bin")
            val original0 = chunk0.readBytes()
            chunk0.writeText("unreadable")
            val chronological = message(5).copy(timestampMillis = 100_000L)
            val nextStore = FileConversationHistoryStore(directory, pageSize = 2)
            nextStore.selectAccount(ACCOUNT)
            nextStore.merge(mapOf(CONTACT to listOf(message(1), chronological)))
            assertEquals(listOf(moved, chronological), nextStore.messages.value[CONTACT])
            assertEquals("unreadable", chunk0.readText())

            chunk0.writeBytes(original0)
            val finalStore = FileConversationHistoryStore(directory, pageSize = 2)
            finalStore.selectAccount(ACCOUNT)
            finalStore.loadLatest(CONTACT)
            while (finalStore.pageState().canLoadOlder) finalStore.loadOlder(CONTACT)
            assertEquals(
                listOf(message(1), message(2), message(3), message(4), moved, chronological),
                finalStore.messages.value[CONTACT],
            )
        }
    }

    @Test
    fun lastMessageTimesPersistsAcrossRestartWithoutEagerlyLoadingMessages() {
        withHistoryDirectory("msngr-history-last-message-times") { directory ->
            val sent = message(1).copy(
                contactId = "alice@example.com",
                author = MessageAuthor.Me,
                timestampMillis = 1_200L,
            )
            val received = message(2).copy(
                contactId = "bob@example.com",
                author = MessageAuthor.Contact,
                timestampMillis = 2_400L,
            )
            val nudge = ChatMessage(
                id = 3L,
                contactId = "carol@example.com",
                author = MessageAuthor.System,
                text = "You sent a nudge.",
                timestampMillis = 3_600L,
                isNudge = true,
            )
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.merge(
                mapOf(
                    sent.contactId to listOf(sent),
                    received.contactId to listOf(received),
                    nudge.contactId to listOf(nudge),
                ),
            )
            assertEquals(
                mapOf(
                    "alice@example.com" to 1_200L,
                    "bob@example.com" to 2_400L,
                    "carol@example.com" to 3_600L,
                ),
                store.lastMessageTimes.value,
            )

            val restarted = FileConversationHistoryStore(directory, pageSize = 2)
            restarted.selectAccount(ACCOUNT)
            assertTrue(restarted.messages.value.isEmpty())
            assertTrue(restarted.pageStates.value.isEmpty())
            assertEquals(
                mapOf(
                    "alice@example.com" to 1_200L,
                    "bob@example.com" to 2_400L,
                    "carol@example.com" to 3_600L,
                ),
                restarted.lastMessageTimes.value,
            )
        }
    }

    @Test
    fun lastMessageTimesScansExistingChunksWhenIndexFileIsMissing() {
        withHistoryDirectory("msngr-history-last-message-scan") { directory ->
            val alice1 = message(1).copy(contactId = "alice@example.com", timestampMillis = 1_000L)
            val alice2 = message(2).copy(contactId = "alice@example.com", timestampMillis = 5_000L)
            val bob = message(3).copy(contactId = "bob@example.com", timestampMillis = 2_000L)
            FileConversationHistoryStore(directory, pageSize = 1).apply {
                selectAccount(ACCOUNT)
                merge(
                    mapOf(
                        "alice@example.com" to listOf(alice1, alice2),
                        "bob@example.com" to listOf(bob),
                    ),
                )
            }
            val accountDir = File(directory, ACCOUNT.sha256Hex())
            File(accountDir, "last-message-times.idx").delete()
            File(accountDir, "last-message-times.idx.bak").delete()
            val savedPages = File(accountDir, "saved-pages")
            assertTrue(savedPages.mkdirs())
            val aliceDir = File(accountDir, "alice@example.com".sha256Hex())
            assertTrue(File(aliceDir, "chunk-00000000.bin").copyTo(File(savedPages, "chunk-00000000.bin")).exists())

            val restarted = FileConversationHistoryStore(directory, pageSize = 1)
            restarted.selectAccount(ACCOUNT)
            assertTrue(restarted.messages.value.isEmpty())
            assertTrue(restarted.pageStates.value.isEmpty())
            assertEquals(
                mapOf("alice@example.com" to 5_000L, "bob@example.com" to 2_000L),
                restarted.lastMessageTimes.value,
            )
            assertTrue(File(accountDir, "last-message-times.idx").isFile)
        }
    }

    @Test
    fun lastMessageTimesIgnoresDeliveryFailuresAndUpdatesOnOfflineAndClear() {
        withHistoryDirectory("msngr-history-last-message-edge") { directory ->
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            val failure = ChatMessage(
                id = 1L,
                contactId = CONTACT,
                author = MessageAuthor.System,
                text = "Nudge could not be sent.",
                timestampMillis = 9_000L,
            )
            store.merge(mapOf(CONTACT to listOf(failure)))
            assertTrue(store.lastMessageTimes.value.isEmpty())

            val newerSent = message(2).copy(author = MessageAuthor.Me, timestampMillis = 5_000L)
            store.merge(mapOf(CONTACT to listOf(newerSent)))
            assertEquals(mapOf(CONTACT to 5_000L), store.lastMessageTimes.value)

            val olderOffline = message(3).copy(author = MessageAuthor.Contact, timestampMillis = 1_000L)
            assertTrue(store.persistOfflineMessage(olderOffline))
            assertEquals(mapOf(CONTACT to 5_000L), store.lastMessageTimes.value)

            val newerOffline = message(4).copy(author = MessageAuthor.Contact, timestampMillis = 7_500L)
            assertTrue(store.persistOfflineMessage(newerOffline))
            assertEquals(mapOf(CONTACT to 7_500L), store.lastMessageTimes.value)

            val other = "other@example.com"
            store.merge(mapOf(other to listOf(message(5).copy(contactId = other, timestampMillis = 3_000L))))
            store.selectAccount("another@example.com")
            assertTrue(store.lastMessageTimes.value.isEmpty())
            store.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 7_500L, other to 3_000L), store.lastMessageTimes.value)

            store.clearContact(CONTACT)
            assertEquals(mapOf(other to 3_000L), store.lastMessageTimes.value)

            store.clearAll()
            assertTrue(store.lastMessageTimes.value.isEmpty())
            store.deselectAccount()
            assertTrue(store.lastMessageTimes.value.isEmpty())
        }
    }

    @Test
    fun legacyMigrationPopulatesLastMessageTimesWithoutPublishingMessages() {
        withHistoryDirectory("msngr-history-legacy-last-times") { directory ->
            val legacyFile = File(directory.parentFile, "conversation_history.bin")
            val m1 = message(1).copy(timestampMillis = 1_500L)
            val m2 = message(2).copy(timestampMillis = 4_200L)
            val failure = ChatMessage(
                id = 3L,
                contactId = CONTACT,
                author = MessageAuthor.System,
                text = "Nudge could not be sent.",
                timestampMillis = 9_999L,
            )
            writeLegacyHistory(legacyFile, listOf(m1, m2, failure))

            val store = FileConversationHistoryStore(directory, legacyFile, pageSize = 2)
            store.selectAccount(ACCOUNT)
            assertTrue(store.messages.value.isEmpty())
            assertEquals(mapOf(CONTACT to 4_200L), store.lastMessageTimes.value)
        }
    }

    @Test
    fun inMemoryLastMessageTimesTracksAndClearsPerAccount() {
        val store = InMemoryConversationHistoryStore()
        store.selectAccount(ACCOUNT)
        store.merge(
            mapOf(
                CONTACT to listOf(
                    message(1).copy(author = MessageAuthor.Me, timestampMillis = 2_000L),
                    ChatMessage(
                        id = 2L,
                        contactId = CONTACT,
                        author = MessageAuthor.System,
                        text = "Message could not be sent.",
                        timestampMillis = 9_000L,
                    ),
                ),
                "other@example.com" to listOf(
                    message(3).copy(contactId = "other@example.com", author = MessageAuthor.Contact, timestampMillis = 3_500L),
                ),
            ),
        )
        assertEquals(mapOf(CONTACT to 2_000L, "other@example.com" to 3_500L), store.lastMessageTimes.value)

        store.selectAccount("second@example.com")
        assertTrue(store.lastMessageTimes.value.isEmpty())
        store.selectAccount(ACCOUNT)
        assertEquals(mapOf(CONTACT to 2_000L, "other@example.com" to 3_500L), store.lastMessageTimes.value)

        store.clearContact(CONTACT)
        assertEquals(mapOf("other@example.com" to 3_500L), store.lastMessageTimes.value)
        store.clearAll()
        assertTrue(store.lastMessageTimes.value.isEmpty())
        store.deselectAccount()
        assertTrue(store.lastMessageTimes.value.isEmpty())
    }

    @Test
    fun mergeAcrossPagesPreservesNewerQualifyingTimestampOnUnloadedPage() {
        withHistoryDirectory("msngr-history-unloaded-qualifying-time") { directory ->
            val qualifying = message(1).copy(author = MessageAuthor.Contact, timestampMillis = 5_000L)
            val system6000 = ChatMessage(
                id = 2L,
                contactId = CONTACT,
                author = MessageAuthor.System,
                text = "Message could not be sent.",
                timestampMillis = 6_000L,
            )
            val system9000 = ChatMessage(
                id = 3L,
                contactId = CONTACT,
                author = MessageAuthor.System,
                text = "Nudge could not be sent.",
                timestampMillis = 9_000L,
            )
            FileConversationHistoryStore(directory, pageSize = 1).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(qualifying, system6000, system9000)))
                assertEquals(mapOf(CONTACT to 5_000L), lastMessageTimes.value)
            }

            val restarted = FileConversationHistoryStore(directory, pageSize = 1)
            restarted.selectAccount(ACCOUNT)
            restarted.loadLatest(CONTACT)
            assertEquals(mapOf(CONTACT to 5_000L), restarted.lastMessageTimes.value)

            val late = message(4).copy(author = MessageAuthor.Contact, timestampMillis = 1_000L)
            restarted.merge(mapOf(CONTACT to listOf(late)))
            assertEquals(mapOf(CONTACT to 5_000L), restarted.lastMessageTimes.value)

            val system10000 = ChatMessage(
                id = 5L,
                contactId = CONTACT,
                author = MessageAuthor.System,
                text = "Message could not be sent.",
                timestampMillis = 10_000L,
            )
            restarted.merge(mapOf(CONTACT to listOf(system10000)))
            assertEquals(mapOf(CONTACT to 5_000L), restarted.lastMessageTimes.value)

            val reopened = FileConversationHistoryStore(directory, pageSize = 1)
            reopened.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 5_000L), reopened.lastMessageTimes.value)

            val newer = message(6).copy(author = MessageAuthor.Me, timestampMillis = 11_000L)
            reopened.merge(mapOf(CONTACT to listOf(newer)))
            assertEquals(mapOf(CONTACT to 11_000L), reopened.lastMessageTimes.value)
        }
    }

    @Test
    fun failedLastMessageTimesIndexWriteInvalidatesStaleIndexAndRetries() {
        withHistoryDirectory("msngr-history-index-write-recovery") { directory ->
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to listOf(message(1).copy(timestampMillis = 1_000L))))
            val accountDir = File(directory, ACCOUNT.sha256Hex())
            val indexFile = File(accountDir, "last-message-times.idx")
            assertTrue(indexFile.isFile)

            val obstruction = File(accountDir, "last-message-times.idx.tmp")
            assertTrue(obstruction.mkdirs())
            File(obstruction, "occupied").writeText("block index write")

            store.merge(mapOf(CONTACT to listOf(message(2).copy(timestampMillis = 5_000L))))
            assertEquals(mapOf(CONTACT to 5_000L), store.lastMessageTimes.value)
            assertFalse(indexFile.exists())
            assertFalse(File(accountDir, "last-message-times.idx.bak").exists())

            assertTrue(obstruction.deleteRecursively())
            val restarted = FileConversationHistoryStore(directory, pageSize = 2)
            restarted.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 5_000L), restarted.lastMessageTimes.value)
            assertTrue(indexFile.isFile)

            assertTrue(obstruction.mkdirs())
            File(obstruction, "occupied").writeText("block index write again")
            restarted.merge(mapOf(CONTACT to listOf(message(3).copy(timestampMillis = 8_000L))))
            assertEquals(mapOf(CONTACT to 8_000L), restarted.lastMessageTimes.value)
            assertFalse(indexFile.exists())

            assertTrue(obstruction.deleteRecursively())
            restarted.loadLatest(CONTACT)
            assertTrue(indexFile.isFile)

            val verified = FileConversationHistoryStore(directory, pageSize = 2)
            verified.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 8_000L), verified.lastMessageTimes.value)
        }
    }

    @Test
    fun clearContactInvalidatesBlockedIndexAndReloadPrunesDeletedContactDirs() {
        withHistoryDirectory("msngr-history-clear-index-recovery") { directory ->
            val other = "other@example.com"
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.merge(
                mapOf(
                    CONTACT to listOf(message(1).copy(timestampMillis = 2_000L)),
                    other to listOf(message(2).copy(contactId = other, timestampMillis = 4_000L)),
                ),
            )
            val accountDir = File(directory, ACCOUNT.sha256Hex())
            val indexFile = File(accountDir, "last-message-times.idx")
            assertTrue(indexFile.isFile)

            val obstruction = File(accountDir, "last-message-times.idx.tmp")
            assertTrue(obstruction.mkdirs())
            File(obstruction, "occupied").writeText("block clear index write")

            store.clearContact(CONTACT)
            assertEquals(mapOf(other to 4_000L), store.lastMessageTimes.value)
            assertFalse(indexFile.exists())
            assertFalse(File(accountDir, "last-message-times.idx.bak").exists())

            val restartedAfterBlockedClear = FileConversationHistoryStore(directory, pageSize = 2)
            restartedAfterBlockedClear.selectAccount(ACCOUNT)
            assertEquals(mapOf(other to 4_000L), restartedAfterBlockedClear.lastMessageTimes.value)
            assertFalse(indexFile.exists())

            assertTrue(obstruction.deleteRecursively())
            store.clearContact(CONTACT)
            assertTrue(indexFile.isFile)

            store.merge(mapOf(CONTACT to listOf(message(3).copy(timestampMillis = 6_000L))))
            assertEquals(mapOf(CONTACT to 6_000L, other to 4_000L), store.lastMessageTimes.value)
            val contactDir = File(accountDir, CONTACT.sha256Hex())
            assertTrue(contactDir.deleteRecursively())

            val reloadedAfterDowngradeClear = FileConversationHistoryStore(directory, pageSize = 2)
            reloadedAfterDowngradeClear.selectAccount(ACCOUNT)
            assertEquals(mapOf(other to 4_000L), reloadedAfterDowngradeClear.lastMessageTimes.value)
        }
    }

    @Test
    fun replacingIndexedMaxWithIneligibleMessageRecomputesFromOlderChunks() {
        withHistoryDirectory("msngr-history-replace-max-ineligible") { directory ->
            val older = message(1).copy(author = MessageAuthor.Contact, timestampMillis = 1_000L)
            val latest = message(2).copy(author = MessageAuthor.Me, timestampMillis = 5_000L)
            FileConversationHistoryStore(directory, pageSize = 1).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(older, latest)))
                assertEquals(mapOf(CONTACT to 5_000L), lastMessageTimes.value)
            }

            val restarted = FileConversationHistoryStore(directory, pageSize = 1)
            restarted.selectAccount(ACCOUNT)
            restarted.loadLatest(CONTACT)
            val ineligibleReplacement = latest.copy(
                author = MessageAuthor.System,
                text = "Message could not be sent.",
            )
            restarted.merge(mapOf(CONTACT to listOf(ineligibleReplacement)))
            assertEquals(mapOf(CONTACT to 1_000L), restarted.lastMessageTimes.value)

            val reopened = FileConversationHistoryStore(directory, pageSize = 1)
            reopened.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 1_000L), reopened.lastMessageTimes.value)
        }
    }

    @Test
    fun partialChunkSaveFailureInvalidatesTimestampIndexAndRecoversSavedMaxOnRestart() {
        withHistoryDirectory("msngr-history-partial-chunk-save-index") { directory ->
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to listOf(message(1).copy(timestampMillis = 1_000L))))
            val accountDir = File(directory, ACCOUNT.sha256Hex())
            val contactDir = File(accountDir, CONTACT.sha256Hex())
            val indexFile = File(accountDir, "last-message-times.idx")
            assertTrue(indexFile.isFile)

            val obstruction = File(contactDir, "chunk-00000001.bin.tmp")
            assertTrue(obstruction.mkdirs())
            File(obstruction, "occupied").writeText("block second chunk")

            val msg2000 = message(2).copy(timestampMillis = 2_000L)
            val msg3000 = message(3).copy(timestampMillis = 3_000L)
            store.merge(mapOf(CONTACT to listOf(msg2000, msg3000)))
            assertEquals(mapOf(CONTACT to 3_000L), store.lastMessageTimes.value)
            assertFalse(indexFile.exists())

            assertTrue(obstruction.deleteRecursively())
            val restarted = FileConversationHistoryStore(directory, pageSize = 2)
            restarted.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 2_000L), restarted.lastMessageTimes.value)

            store.merge(emptyMap())
            assertEquals(mapOf(CONTACT to 3_000L), store.lastMessageTimes.value)
            assertTrue(indexFile.isFile)

            val verified = FileConversationHistoryStore(directory, pageSize = 2)
            verified.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 3_000L), verified.lastMessageTimes.value)
        }
    }

    @Test
    fun partialLoadLatestSkippingUnreadableNewerChunkPreservesIndexedTimestamp() {
        withHistoryDirectory("msngr-history-partial-load-preserves-time") { directory ->
            val older = message(1).copy(timestampMillis = 1_000L)
            val newer = message(2).copy(timestampMillis = 9_000L)
            FileConversationHistoryStore(directory, pageSize = 1).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(older, newer)))
            }
            val accountDir = File(directory, ACCOUNT.sha256Hex())
            val contactDir = File(accountDir, CONTACT.sha256Hex())
            val chunk1 = File(contactDir, "chunk-00000001.bin")
            val originalChunk1 = chunk1.readBytes()
            chunk1.writeText("corrupted newer chunk")

            val restarted = FileConversationHistoryStore(directory, pageSize = 1)
            restarted.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 9_000L), restarted.lastMessageTimes.value)
            restarted.loadLatest(CONTACT)
            assertEquals(listOf(1L), restarted.loadedIds())
            assertEquals(mapOf(CONTACT to 9_000L), restarted.lastMessageTimes.value)

            chunk1.writeBytes(originalChunk1)
            val staleStore = FileConversationHistoryStore(directory, pageSize = 1)
            staleStore.selectAccount(ACCOUNT)
            val chunk0 = File(contactDir, "chunk-00000000.bin")
            assertTrue(chunk1.delete())
            // Write a complete single-chunk conversation (timestamp 1_000) while index still says 9_000.
            assertTrue(chunk0.isFile)
            staleStore.loadLatest(CONTACT)
            assertEquals(mapOf(CONTACT to 1_000L), staleStore.lastMessageTimes.value)
        }
    }

    @Test
    fun timestampIndexRebuildFallsBackToValidBackupWhenPrimaryChunkBelongsToAnotherContact() {
        withHistoryDirectory("msngr-history-rebuild-wrong-contact-backup") { directory ->
            val alice = "alice@example.com"
            val bob = "bob@example.com"
            val aliceMsg = message(1).copy(contactId = alice, timestampMillis = 5_000L)
            val aliceSystem = ChatMessage(
                id = 2L,
                contactId = alice,
                author = MessageAuthor.System,
                text = "Nudge could not be sent.",
                timestampMillis = 8_000L,
            )
            val bobMsg = message(3).copy(contactId = bob, timestampMillis = 2_000L)
            FileConversationHistoryStore(directory, pageSize = 1).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(alice to listOf(aliceMsg, aliceSystem), bob to listOf(bobMsg)))
            }
            val accountDir = File(directory, ACCOUNT.sha256Hex())
            val aliceDir = File(accountDir, alice.sha256Hex())
            val bobDir = File(accountDir, bob.sha256Hex())
            val aliceChunk0 = File(aliceDir, "chunk-00000000.bin")
            val aliceChunk0Bak = File(aliceDir, "chunk-00000000.bin.bak")
            val bobChunk0 = File(bobDir, "chunk-00000000.bin")
            aliceChunk0.copyTo(aliceChunk0Bak, overwrite = true)
            bobChunk0.copyTo(aliceChunk0, overwrite = true)
            File(accountDir, "last-message-times.idx").delete()
            File(accountDir, "last-message-times.idx.bak").delete()

            val restarted = FileConversationHistoryStore(directory, pageSize = 1)
            restarted.selectAccount(ACCOUNT)
            assertEquals(mapOf(alice to 5_000L, bob to 2_000L), restarted.lastMessageTimes.value)
        }
    }

    @Test
    fun timestampIndexRebuildScansOlderChunksBeyondUnreadableTailAppend() {
        withHistoryDirectory("msngr-history-rebuild-scans-older-chunks") { directory ->
            val msg1 = message(1).copy(timestampMillis = 1_000L)
            val msg2 = message(2).copy(timestampMillis = 9_000L)
            FileConversationHistoryStore(directory, pageSize = 1).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(msg1, msg2)))
            }
            val accountDir = File(directory, ACCOUNT.sha256Hex())
            val contactDir = File(accountDir, CONTACT.sha256Hex())
            val chunk1 = File(contactDir, "chunk-00000001.bin")
            val originalChunk1 = chunk1.readBytes()
            chunk1.writeBytes(originalChunk1.copyOf().apply { this[7] = 99 })

            FileConversationHistoryStore(directory, pageSize = 1).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(message(3).copy(timestampMillis = 5_000L))))
            }

            chunk1.writeBytes(originalChunk1)
            File(accountDir, "last-message-times.idx").delete()
            File(accountDir, "last-message-times.idx.bak").delete()

            val restarted = FileConversationHistoryStore(directory, pageSize = 1)
            restarted.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 9_000L), restarted.lastMessageTimes.value)
        }
    }

    @Test
    fun preMutationMergeAcrossPagesFailurePreservesValidTimestampIndex() {
        withHistoryDirectory("msngr-history-premutation-preserves-index") { directory ->
            val older = message(1).copy(timestampMillis = 1_000L)
            val newer = message(2).copy(timestampMillis = 9_000L)
            val store = FileConversationHistoryStore(directory, pageSize = 1)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to listOf(older, newer)))
            val accountDir = File(directory, ACCOUNT.sha256Hex())
            val contactDir = File(accountDir, CONTACT.sha256Hex())
            val indexFile = File(accountDir, "last-message-times.idx")
            assertTrue(indexFile.isFile)

            val chunk1 = File(contactDir, "chunk-00000001.bin")
            chunk1.writeText("corrupted newer chunk")

            val late = message(3).copy(timestampMillis = 500L)
            store.merge(mapOf(CONTACT to listOf(late)))
            assertTrue(indexFile.isFile)
            assertFalse(File(accountDir, "last-message-times.pending").exists())

            val restarted = FileConversationHistoryStore(directory, pageSize = 1)
            restarted.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 9_000L), restarted.lastMessageTimes.value)
        }
    }

    @Test
    fun incompleteScanStaysInvalidAcrossEmptyMergeUntilReadableChunkRecovers() {
        withHistoryDirectory("msngr-history-incomplete-scan-stays-invalid") { directory ->
            val older = message(1).copy(timestampMillis = 1_000L)
            val newer = message(2).copy(timestampMillis = 9_000L)
            FileConversationHistoryStore(directory, pageSize = 1).apply {
                selectAccount(ACCOUNT)
                merge(mapOf(CONTACT to listOf(older, newer)))
            }
            val accountDir = File(directory, ACCOUNT.sha256Hex())
            val contactDir = File(accountDir, CONTACT.sha256Hex())
            val indexFile = File(accountDir, "last-message-times.idx")
            assertTrue(indexFile.delete())
            File(accountDir, "last-message-times.idx.bak").delete()
            val chunk1 = File(contactDir, "chunk-00000001.bin")
            val originalChunk1 = chunk1.readBytes()
            chunk1.writeText("corrupted newer chunk")

            val restarted = FileConversationHistoryStore(directory, pageSize = 1)
            restarted.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 1_000L), restarted.lastMessageTimes.value)
            assertFalse(indexFile.exists())

            restarted.merge(emptyMap())
            restarted.loadLatest(CONTACT)
            assertFalse(indexFile.exists())

            chunk1.writeBytes(originalChunk1)
            val recovered = FileConversationHistoryStore(directory, pageSize = 1)
            recovered.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 9_000L), recovered.lastMessageTimes.value)
            assertTrue(indexFile.isFile)
        }
    }

    @Test
    fun failedDirectoryListingDuringRebuildKeepsIndexInvalidUntilListingRecovers() {
        withHistoryDirectory("msngr-history-failed-dir-listing-scan") { directory ->
            val alice = "alice@example.com"
            val bob = "bob@example.com"
            FileConversationHistoryStore(directory, pageSize = 1).apply {
                selectAccount(ACCOUNT)
                merge(
                    mapOf(
                        alice to listOf(message(1).copy(contactId = alice, timestampMillis = 5_000L)),
                        bob to listOf(message(2).copy(contactId = bob, timestampMillis = 2_000L)),
                    ),
                )
            }
            val accountDir = File(directory, ACCOUNT.sha256Hex())
            val aliceDir = File(accountDir, alice.sha256Hex())
            val indexFile = File(accountDir, "last-message-times.idx")
            assertTrue(indexFile.delete())
            File(accountDir, "last-message-times.idx.bak").delete()

            val contactListingFailed = FileConversationHistoryStore(
                directory = directory,
                listFiles = { dir -> if (dir == aliceDir) null else dir.listFiles() },
            )
            contactListingFailed.selectAccount(ACCOUNT)
            assertEquals(mapOf(bob to 2_000L), contactListingFailed.lastMessageTimes.value)
            assertFalse(indexFile.exists())
            contactListingFailed.merge(emptyMap())
            assertFalse(indexFile.exists())

            val accountListingFailed = FileConversationHistoryStore(
                directory = directory,
                listFiles = { dir -> if (dir == accountDir) null else dir.listFiles() },
            )
            accountListingFailed.selectAccount(ACCOUNT)
            assertTrue(accountListingFailed.lastMessageTimes.value.isEmpty())
            assertFalse(indexFile.exists())
            accountListingFailed.merge(emptyMap())
            assertFalse(indexFile.exists())

            val recovered = FileConversationHistoryStore(directory)
            recovered.selectAccount(ACCOUNT)
            assertEquals(mapOf(alice to 5_000L, bob to 2_000L), recovered.lastMessageTimes.value)
            assertTrue(indexFile.isFile)
        }
    }

    @Test
    fun interruptedMutationPendingMarkerForcesIndexRebuildOverStaleIndexOnRestart() {
        withHistoryDirectory("msngr-history-pending-marker-recovery") { directory ->
            val store = FileConversationHistoryStore(directory, pageSize = 2)
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to listOf(message(1).copy(timestampMillis = 1_000L))))
            val accountDir = File(directory, ACCOUNT.sha256Hex())
            val indexFile = File(accountDir, "last-message-times.idx")
            val pendingFile = File(accountDir, "last-message-times.pending")
            assertTrue(indexFile.isFile)
            assertFalse(pendingFile.exists())
            val staleIndexBytes = indexFile.readBytes()

            store.merge(mapOf(CONTACT to listOf(message(2).copy(timestampMillis = 5_000L))))
            assertFalse(pendingFile.exists())

            indexFile.writeBytes(staleIndexBytes)
            pendingFile.writeBytes(ByteArray(0))

            val restarted = FileConversationHistoryStore(directory, pageSize = 2)
            restarted.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 5_000L), restarted.lastMessageTimes.value)
            assertFalse(pendingFile.exists())
            assertTrue(indexFile.isFile)

            val verified = FileConversationHistoryStore(directory, pageSize = 2)
            verified.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 5_000L), verified.lastMessageTimes.value)
        }
    }

    @Test
    fun partialClearContactFailureRetainsPendingMarkerAndRebuildsOnRestart() {
        withHistoryDirectory("msngr-history-partial-clear-contact") { directory ->
            val other = "other@example.com"
            val accountDir = File(directory, ACCOUNT.sha256Hex())
            val contactDir = File(accountDir, CONTACT.sha256Hex())
            val indexFile = File(accountDir, "last-message-times.idx")
            val pendingFile = File(accountDir, "last-message-times.pending")
            var failContactDelete = false
            val store = FileConversationHistoryStore(
                directory = directory,
                pageSize = 1,
                deleteRecursively = { target ->
                    if (failContactDelete && target == contactDir) {
                        assertTrue(pendingFile.isFile)
                        assertTrue(File(contactDir, "chunk-00000001.bin").delete())
                        false
                    } else {
                        target.deleteRecursively()
                    }
                },
            )
            store.selectAccount(ACCOUNT)
            store.merge(
                mapOf(
                    CONTACT to listOf(
                        message(1).copy(timestampMillis = 1_000L),
                        message(2).copy(timestampMillis = 9_000L),
                    ),
                    other to listOf(
                        message(3).copy(contactId = other, timestampMillis = 2_000L),
                    ),
                ),
            )
            assertTrue(indexFile.isFile)
            assertFalse(pendingFile.exists())

            failContactDelete = true
            assertThrows(IllegalStateException::class.java) { store.clearContact(CONTACT) }
            assertTrue(pendingFile.isFile)
            assertFalse(indexFile.exists())

            store.merge(mapOf(other to listOf(message(4).copy(contactId = other, timestampMillis = 4_000L))))
            assertTrue(pendingFile.isFile)
            assertFalse(indexFile.exists())

            val restarted = FileConversationHistoryStore(directory, pageSize = 1)
            restarted.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 1_000L, other to 4_000L), restarted.lastMessageTimes.value)
            assertFalse(pendingFile.exists())
            assertTrue(indexFile.isFile)

            failContactDelete = false
            store.clearContact(CONTACT)
            assertEquals(mapOf(other to 4_000L), store.lastMessageTimes.value)
            assertFalse(pendingFile.exists())
            assertTrue(indexFile.isFile)

            val verified = FileConversationHistoryStore(directory, pageSize = 1)
            verified.selectAccount(ACCOUNT)
            assertEquals(mapOf(other to 4_000L), verified.lastMessageTimes.value)
        }
    }

    @Test
    fun partialClearAllFailureInvalidatesIndexAndRebuildsOnRestart() {
        withHistoryDirectory("msngr-history-partial-clear-all") { directory ->
            val other = "other@example.com"
            val accountDir = File(directory, ACCOUNT.sha256Hex())
            val contactDir = File(accountDir, CONTACT.sha256Hex())
            val indexFile = File(accountDir, "last-message-times.idx")
            val pendingFile = File(accountDir, "last-message-times.pending")
            var failDirectoryDelete = false
            val store = FileConversationHistoryStore(
                directory = directory,
                pageSize = 1,
                deleteRecursively = { target ->
                    if (failDirectoryDelete && target == directory) {
                        assertTrue(pendingFile.isFile)
                        assertFalse(indexFile.exists())
                        assertTrue(File(contactDir, "chunk-00000001.bin").delete())
                        false
                    } else {
                        target.deleteRecursively()
                    }
                },
            )
            store.selectAccount(ACCOUNT)
            store.merge(
                mapOf(
                    CONTACT to listOf(
                        message(1).copy(timestampMillis = 1_000L),
                        message(2).copy(timestampMillis = 9_000L),
                    ),
                    other to listOf(
                        message(3).copy(contactId = other, timestampMillis = 2_000L),
                    ),
                ),
            )
            assertTrue(indexFile.isFile)

            failDirectoryDelete = true
            assertThrows(IllegalStateException::class.java) { store.clearAll() }
            assertTrue(pendingFile.isFile)
            assertFalse(indexFile.exists())

            store.merge(mapOf(other to listOf(message(4).copy(contactId = other, timestampMillis = 4_000L))))
            assertTrue(pendingFile.isFile)
            assertFalse(indexFile.exists())

            val restarted = FileConversationHistoryStore(directory, pageSize = 1)
            restarted.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 1_000L, other to 4_000L), restarted.lastMessageTimes.value)
            assertFalse(pendingFile.exists())
            assertTrue(indexFile.isFile)
        }
    }

    @Test
    fun clearAllFailsBeforeDeletingHistoryWhenAccountDirectoryListingFails() {
        withHistoryDirectory("msngr-history-clear-all-list-failure") { directory ->
            val inactiveAccount = "inactive@example.com"
            var failRootListing = false
            var deleteCalled = false
            val store = FileConversationHistoryStore(
                directory = directory,
                pageSize = 1,
                listFiles = { dir ->
                    if (failRootListing && dir == directory) null else dir.listFiles()
                },
                deleteRecursively = { target ->
                    if (target == directory) deleteCalled = true
                    target.deleteRecursively()
                },
            )
            store.selectAccount(inactiveAccount)
            store.merge(mapOf(CONTACT to listOf(message(1).copy(timestampMillis = 9_000L))))
            store.selectAccount(ACCOUNT)
            store.merge(mapOf(CONTACT to listOf(message(2).copy(timestampMillis = 4_000L))))

            failRootListing = true
            assertThrows(IllegalStateException::class.java) { store.clearAll() }
            assertFalse(deleteCalled)

            val restarted = FileConversationHistoryStore(directory, pageSize = 1)
            restarted.selectAccount(ACCOUNT)
            assertEquals(mapOf(CONTACT to 4_000L), restarted.lastMessageTimes.value)
            restarted.selectAccount(inactiveAccount)
            assertEquals(mapOf(CONTACT to 9_000L), restarted.lastMessageTimes.value)
        }
    }

    private fun message(id: Long) = ChatMessage(
        id = id,
        contactId = CONTACT,
        author = if (id % 2L == 0L) MessageAuthor.Me else MessageAuthor.Contact,
        text = "Message $id",
        timestampMillis = id * 1_000L,
        renderedEmoticonRanges = if (id == 0L) listOf(MsnEmoticonRange(0, 1)) else null,
    )

    private fun FileConversationHistoryStore.loadedIds(): List<Long> =
        messages.value.getValue(CONTACT).map(ChatMessage::id)

    private fun FileConversationHistoryStore.pageState(): ConversationHistoryPageState =
        pageStates.value.getValue(CONTACT)

    private fun File.historyChunkCount(): Int = walkTopDown().count { file ->
        file.isFile && file.name.matches(Regex("chunk-\\d{8}\\.bin"))
    }

    private fun withHistoryDirectory(name: String, block: (File) -> Unit) {
        val parent = createTestTempDir(name)
        try {
            block(parent.resolve("conversation_history"))
        } finally {
            parent.deleteRecursively()
        }
    }

    private fun writeLegacyHistory(file: File, messages: List<ChatMessage>) {
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { output ->
            output.writeInt(0x4D534748)
            output.writeInt(1)
            output.writeInt(1)
            output.writeSizedString(ACCOUNT)
            output.writeInt(1)
            output.writeSizedString(CONTACT)
            output.writeInt(messages.size)
            messages.forEach { message ->
                output.writeLong(message.id)
                output.writeSizedString(message.author.name)
                output.writeSizedString(message.text)
                output.writeLong(message.timestampMillis)
                output.writeBoolean(message.isNudge)
                output.writeInt(message.renderedEmoticonRanges?.size ?: -1)
                message.renderedEmoticonRanges?.forEach { range ->
                    output.writeInt(range.start)
                    output.writeInt(range.endExclusive)
                }
            }
        }
    }

    private fun DataOutputStream.writeSizedString(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    private companion object {
        const val ACCOUNT = "owner@example.com"
        const val CONTACT = "friend@example.com"
    }
}

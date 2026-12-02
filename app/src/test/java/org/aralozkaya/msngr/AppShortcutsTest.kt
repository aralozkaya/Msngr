package org.aralozkaya.msngr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppShortcutsTest {
    @Test
    fun recentChatsArePromotedDeduplicatedAndLimitedToThree() {
        val alice = RecentChatShortcut("alice@example.com", "Alice")
        val bob = RecentChatShortcut("bob@example.com", "Bob")
        val carol = RecentChatShortcut("carol@example.com", "Carol")
        val david = RecentChatShortcut("david@example.com", "David")

        val first = updatedRecentChats(emptyList(), alice)
        val promoted = updatedRecentChats(listOf(alice, bob, carol), bob)
        val capped = updatedRecentChats(promoted, david)

        assertEquals(listOf(alice), first)
        assertEquals(listOf(bob, alice, carol), promoted)
        assertEquals(listOf(david, bob, alice), capped)
    }

    @Test
    fun reopeningFirstChatKeepsOrderButAChangedLabelUpdatesIt() {
        val alice = RecentChatShortcut("alice@example.com", "Alice")
        val bob = RecentChatShortcut("bob@example.com", "Bob")
        val current = listOf(alice, bob)

        assertEquals(current, updatedRecentChats(current, alice))
        assertEquals(
            listOf(alice.copy(label = "Alice Cooper"), bob),
            updatedRecentChats(current, alice.copy(label = "Alice Cooper")),
        )
    }

    @Test
    fun pruneLegacyShortcutIconsRemovesLegacyEntriesAndPreservesActiveVersion() {
        val root = createTestTempDir("shortcut-icons")
        try {
            val legacyFile = File(root, "legacy.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val olderVersionDir = File(root, "v2").apply { mkdirs() }
            val olderVersionFile = File(olderVersionDir, "old.png").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            val activeDir = File(root, AppShortcuts.ICON_FORMAT_VERSION).apply { mkdirs() }
            val activeFile = File(activeDir, "current.png").apply { writeBytes(byteArrayOf(7, 8, 9)) }

            pruneLegacyShortcutIcons(root)

            assertFalse(legacyFile.exists())
            assertFalse(olderVersionDir.exists())
            assertFalse(olderVersionFile.exists())
            assertTrue(activeDir.isDirectory)
            assertTrue(activeFile.isFile)
        } finally {
            root.deleteRecursively()
        }
    }
}

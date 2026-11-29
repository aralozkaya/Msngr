package org.aralozkaya.msngr

import org.aralozkaya.msngr.data.Contact
import org.aralozkaya.msngr.enums.Presence
import org.aralozkaya.msngr.pages.ContactSort
import org.aralozkaya.msngr.pages.contactComparator
import org.junit.Assert.assertEquals
import org.junit.Test

class ContactSortTest {
    @Test
    fun statusSortOrdersContactsWithinSameStatusByLatestMessageExchange() {
        val contacts = listOf(
            contact("alice", "Alice", Presence.Online),
            contact("bob", "Bob", Presence.Online),
            contact("charlie", "Charlie", Presence.Online),
            contact("dave", "Dave", Presence.Online),
            contact("erin", "Erin", Presence.Busy),
            contact("frank", "Frank", Presence.Busy),
            contact("grace", "Grace", Presence.Away),
            contact("heidi", "Heidi", Presence.Away),
            contact("ivan", "Ivan", Presence.Offline),
            contact("judy", "Judy", Presence.Offline),
        )
        val lastMessageTimes = mapOf(
            "charlie" to 3_000L,
            "alice" to 1_000L,
            "frank" to 2_500L,
            "heidi" to 4_000L,
            "judy" to 5_000L,
        )

        val sortedIds = contacts.sortedWith(contactComparator(ContactSort.Status, lastMessageTimes)).map(Contact::id)

        assertEquals(
            listOf(
                "charlie", // Online, 3000
                "alice",   // Online, 1000
                "bob",     // Online, none (alphabetical)
                "dave",    // Online, none (alphabetical)
                "frank",   // Busy, 2500
                "erin",    // Busy, none
                "heidi",   // Away, 4000
                "grace",   // Away, none
                "judy",    // Offline, 5000
                "ivan",    // Offline, none
            ),
            sortedIds,
        )
    }

    @Test
    fun statusSortPreservesStatusPriorityOverLastMessageTime() {
        val contacts = listOf(
            contact("offline-newest", "Zara", Presence.Offline),
            contact("away-newer", "Yara", Presence.Away),
            contact("busy-mid", "Xena", Presence.Busy),
            contact("online-none", "Aaron", Presence.Online),
        )
        val lastMessageTimes = mapOf(
            "offline-newest" to 9_000L,
            "away-newer" to 5_000L,
            "busy-mid" to 3_000L,
        )

        val sortedIds = contacts.sortedWith(contactComparator(ContactSort.Status, lastMessageTimes)).map(Contact::id)

        assertEquals(listOf("online-none", "busy-mid", "away-newer", "offline-newest"), sortedIds)
    }

    @Test
    fun statusSortHandlesZeroTimestampAndCaseInsensitiveIdsAndEqualTimestamps() {
        val contacts = listOf(
            contact("NoChat", "Aaron", Presence.Online),
            contact("ZeroChat", "Zoe", Presence.Online),
            contact("TieB", "[b]Beta[/b]", Presence.Online),
            contact("TieA", "[c=4]Alpha[/c]", Presence.Online),
        )
        val lastMessageTimes = mapOf(
            "zerochat" to 0L,
            "TIEB" to 1_500L,
            "tiea" to 1_500L,
        )

        val sortedIds = contacts.sortedWith(contactComparator(ContactSort.Status, lastMessageTimes)).map(Contact::id)

        assertEquals(listOf("TieA", "TieB", "ZeroChat", "NoChat"), sortedIds)
    }

    @Test
    fun nameSortIgnoresStatusAndLastMessageTimes() {
        val contacts = listOf(
            contact("zoe", "Zoe", Presence.Online),
            contact("alice", "[b]Alice[/b]", Presence.Offline),
            contact("bob", "Bob", Presence.Busy),
        )
        val lastMessageTimes = mapOf(
            "zoe" to 9_000L,
            "bob" to 5_000L,
        )

        val sortedIds = contacts.sortedWith(contactComparator(ContactSort.Name, lastMessageTimes)).map(Contact::id)

        assertEquals(listOf("alice", "bob", "zoe"), sortedIds)
    }

    private fun contact(id: String, nickname: String?, presence: Presence) = Contact(
        id = id,
        nickname = nickname,
        email = "$id@example.com",
        presence = presence,
    )
}

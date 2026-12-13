package org.aralozkaya.msngr

import android.os.Build
import android.view.inputmethod.EditorInfo
import androidx.test.filters.SdkSuppress
import android.widget.EditText
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.aralozkaya.msngr.data.Contact
import org.aralozkaya.msngr.enums.Presence
import org.aralozkaya.msngr.pages.ContactsPage
import org.aralozkaya.msngr.pages.components.LoggedInUserProfileCard
import org.aralozkaya.msngr.ui.theme.MsngrTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.O)
class ContactsSectionsInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val pageGeneration = mutableIntStateOf(0)

    @Before
    @After
    fun resetContactListPreferences() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        AccountPreferences.preferences(context, AccountPreferences.CONTACT_LIST).edit().clear().apply()
    }

    private val contacts = listOf(
        Contact("group-a", "Alpha group", "a@live.com", Presence.Offline, isGroup = true),
        Contact("group-z", "Zulu group", "z@live.com", Presence.Online, isGroup = true),
        Contact("friend-a", "Alice", "alice@example.com", Presence.Offline),
        Contact("friend-z", "Zoe", "zoe@example.com", Presence.Online),
    )

    @Test fun sectionsCollapseIndependently() {
        showContacts()
        compose.onNodeWithText("Groups").performClick()
        compose.onNodeWithText("Alpha group").assertDoesNotExist()
        compose.onNodeWithText("Other Contacts").performScrollTo().performClick()
        compose.onNodeWithText("Alice").assertDoesNotExist()
        compose.onNodeWithText("Groups").performClick()
        compose.onNodeWithText("Alpha group").assertIsDisplayed()
        compose.onNodeWithText("Alice").assertDoesNotExist()
        compose.onNodeWithText("Other Contacts").performScrollTo().performClick()
        compose.onNodeWithText("Alice").performScrollTo().assertIsDisplayed()
    }

    @Test fun sharedSortAndOfflineFilterSurvivePageRecreation() {
        showContacts()
        assertAbove("Zulu group", "Alpha group")
        assertAbove("Zoe", "Alice")
        compose.onNodeWithTag("contacts_sort_button").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Close sort options").assertDoesNotExist()
        compose.onNodeWithText("Name").performClick()
        compose.onNodeWithContentDescription("Close sheet").performClick()
        compose.runOnIdle { pageGeneration.intValue++ }
        assertAbove("Alpha group", "Zulu group")
        assertAbove("Alice", "Zoe")
        compose.onNodeWithTag("contacts_sort_button").performScrollTo().performClick()
        compose.onNodeWithTag("hide_offline_contacts").performClick()
        compose.onNodeWithContentDescription("Close sheet").performClick()
        compose.runOnIdle { pageGeneration.intValue++ }
        compose.onNodeWithText("Alpha group").assertDoesNotExist()
        compose.onNodeWithText("Alice").assertDoesNotExist()
        compose.onNodeWithText("Zulu group").assertIsDisplayed()
        compose.onNodeWithText("Zoe").assertIsDisplayed()
    }

    @Test fun sortSheetOpensDirectlyToSingleExpandedAnchor() {
        showContacts()
        compose.onNodeWithTag("contacts_sort_button").performScrollTo().performClick()
        val hideOffline = compose.onNodeWithTag("hide_offline_contacts").assertIsDisplayed()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Expand)).assertDoesNotExist()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse)).assertDoesNotExist()

        val initialTop = hideOffline.fetchSemanticsNode().positionInRoot.y
        hideOffline.performTouchInput { swipeUp() }
        compose.waitForIdle()
        assertEquals(
            "Sort sheet should already be at its single expanded anchor",
            initialTop,
            hideOffline.fetchSemanticsNode().positionInRoot.y,
            1f,
        )

        hideOffline.performTouchInput { swipeDown() }
        compose.waitForIdle()
        hideOffline.assertDoesNotExist()
    }

    @Test fun searchMatchesVisibleNamesAndEmailsAcrossBothSections() {
        showContacts(contacts.map {
            if (it.id == "friend-a") it.copy(nickname = "[b]Alice[/b]") else it
        })
        val search = compose.onNodeWithContentDescription("Search")
        search.performScrollTo().performTextReplacement(" ALI ")
        compose.onNodeWithText("Alice").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Zoe").assertDoesNotExist()
        compose.onNodeWithText("Alpha group").assertDoesNotExist()
        compose.onNodeWithText("No groups match your search.").assertExists()

        search.performScrollTo().performTextReplacement(" Z@LIVE.COM ")
        compose.onNodeWithText("Zulu group").assertIsDisplayed()
        compose.onNodeWithText("Alpha group").assertDoesNotExist()
        compose.onNodeWithText("Alice").assertDoesNotExist()
        compose.onNodeWithText("No contacts found").performScrollTo().assertIsDisplayed()

        search.performScrollTo().performTextReplacement("missing")
        compose.onNodeWithText("No groups match your search.").assertExists()
        compose.onNodeWithText("No contacts found").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("You don't have anyone in your contact list yet.").assertDoesNotExist()
    }

    @Test fun searchRevealsCollapsedSectionsAndClearingRestoresTheList() {
        showContacts()
        val searchBounds = compose.onNodeWithTag("contacts_search_bar").fetchSemanticsNode().boundsInRoot
        val sortBounds = compose.onNodeWithTag("contacts_sort_button").fetchSemanticsNode().boundsInRoot
        assertTrue("Search should be left of Sort", searchBounds.right <= sortBounds.left)
        assertEquals("Search and Sort should be vertically centered", searchBounds.center.y, sortBounds.center.y, 1f)
        compose.onNodeWithText("Groups").performClick()
        compose.onNodeWithText("Other Contacts").performScrollTo().performClick()

        compose.onNodeWithContentDescription("Search").performScrollTo().performTextReplacement("a")
        compose.onNodeWithText("Alpha group").assertIsDisplayed()
        compose.onNodeWithText("Alice").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Clear search").performScrollTo().performClick()
        compose.onNodeWithText("Zulu group").assertIsDisplayed()
        compose.onNodeWithText("Zoe").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Clear search").assertDoesNotExist()
    }

    @Test fun searchPreservesSortAndOfflineFilteringAndExcludesBlockedContacts() {
        showContacts(contacts + listOf(
            Contact("blocked", "Blocked group", "blocked@live.com", Presence.Online, isBlocked = true, isGroup = true),
            Contact("member", "Group member", "member@live.com", Presence.Online, isForwardListContact = false),
        ))
        compose.onNodeWithContentDescription("Search").performScrollTo().performTextReplacement("group")
        compose.onNodeWithText("Blocked group").assertDoesNotExist()
        compose.onNodeWithText("Group member").assertDoesNotExist()
        compose.onNodeWithTag("contacts_sort_button").performClick()
        compose.onNodeWithText("Name").performClick()
        compose.onNodeWithContentDescription("Close sheet").performClick()
        assertAbove("Alpha group", "Zulu group")
        compose.onNodeWithTag("contacts_sort_button").performScrollTo().performClick()
        compose.onNodeWithTag("hide_offline_contacts").performClick()
        compose.onNodeWithContentDescription("Close sheet").performClick()
        compose.onNodeWithText("Alpha group").assertDoesNotExist()
        compose.onNodeWithText("Zulu group").assertIsDisplayed()

        compose.onNodeWithContentDescription("Clear search").performClick()
        compose.onNodeWithText("Alice").assertDoesNotExist()
        compose.onNodeWithText("Zoe").performScrollTo().assertIsDisplayed()
    }

    @Test fun statusSortOrdersSameStatusByLastMessageExchangeAndNameSortIgnoresIt() {
        val onlineContacts = listOf(
            Contact("alice", "Alice", "alice@example.com", Presence.Online),
            Contact("bob", "Bob", "bob@example.com", Presence.Online),
            Contact("zoe", "Zoe", "zoe@example.com", Presence.Online),
        )
        showContacts(
            contacts = onlineContacts,
            lastMessageTimes = mapOf(
                "bob" to 1_000L,
                "zoe" to 5_000L,
            ),
        )
        assertAbove("Zoe", "Bob")
        assertAbove("Bob", "Alice")

        compose.onNodeWithTag("contacts_sort_button").performScrollTo().performClick()
        compose.onNodeWithText("Name").performClick()
        compose.onNodeWithContentDescription("Close sheet").performClick()
        assertAbove("Alice", "Bob")
        assertAbove("Bob", "Zoe")
    }

    @Test fun sectionHeightAnimatesThroughIntermediatePositionsInBothDirections() {
        showContacts()
        val expandedTop = otherContactsTop()
        val childSpacing = groupChildSpacing()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Groups").performClick()
        compose.mainClock.advanceTimeBy(64)
        val collapsingTop = otherContactsTop()
        assertEquals("Child rows should slide together without compressing their spacing", childSpacing, groupChildSpacing(), 1f)
        compose.mainClock.advanceTimeBy(2_000)
        val collapsedTop = otherContactsTop()
        assertTrue("Collapse should move the next section gradually", collapsingTop > collapsedTop && collapsingTop < expandedTop)
        compose.onNodeWithText("Alpha group").assertDoesNotExist()
        compose.onNodeWithText("Groups").performClick()
        compose.mainClock.advanceTimeBy(64)
        val expandingTop = otherContactsTop()
        assertEquals("Expanding rows should retain their spacing", childSpacing, groupChildSpacing(), 1f)
        assertTrue("Expansion should move the next section gradually", expandingTop > collapsedTop && expandingTop < expandedTop)
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithText("Alpha group").assertIsDisplayed()
        compose.mainClock.autoAdvance = true
    }

    @Test fun searchFocusAnimatesItsWidthAndSortLabelInBothDirections() {
        showContacts()
        compose.onNodeWithContentDescription("Search").assertIsNotFocused()
        compose.onNodeWithText("Sort").assertIsDisplayed()
        val search = compose.onNodeWithTag("contacts_search_bar")
        val sort = compose.onNodeWithTag("contacts_sort_button")
        val initialSearchWidth = search.fetchSemanticsNode().boundsInRoot.width
        val initialSortWidth = sort.fetchSemanticsNode().touchBoundsInRoot.width
        compose.mainClock.autoAdvance = false
        onView(withContentDescription("Search")).check { view, error ->
            if (error != null) throw error
            assertTrue("Search should gain focus", (view as EditText).requestFocus())
        }
        compose.mainClock.advanceTimeBy(64)
        val growingSearchWidth = search.fetchSemanticsNode().boundsInRoot.width
        compose.mainClock.advanceTimeBy(2_000)
        val focusedSearchWidth = search.fetchSemanticsNode().boundsInRoot.width
        val compactSortWidth = sort.fetchSemanticsNode().touchBoundsInRoot.width
        assertTrue("Search should grow gradually: $initialSearchWidth -> $growingSearchWidth -> $focusedSearchWidth",
            growingSearchWidth > initialSearchWidth && growingSearchWidth < focusedSearchWidth)
        assertTrue("Sort should become compact", compactSortWidth < initialSortWidth)
        assertEquals("Search should use the space released by Sort",
            initialSearchWidth + initialSortWidth, focusedSearchWidth + compactSortWidth, 1f)
        compose.onNodeWithText("Sort").assertDoesNotExist()
        compose.onNodeWithContentDescription("Sort").assertIsDisplayed()
        sort.assertHasClickAction()
        sort.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        assertSortContainerIsCircular()

        onView(withContentDescription("Search")).check { view, error ->
            if (error != null) throw error
            (view as EditText).clearFocus()
        }
        compose.mainClock.advanceTimeBy(64)
        val shrinkingSearchWidth = search.fetchSemanticsNode().boundsInRoot.width
        compose.mainClock.advanceTimeBy(2_000)
        assertTrue("Search should shrink gradually: $focusedSearchWidth -> $shrinkingSearchWidth -> $initialSearchWidth",
            shrinkingSearchWidth < focusedSearchWidth && shrinkingSearchWidth > initialSearchWidth)
        assertEquals(initialSearchWidth, search.fetchSemanticsNode().boundsInRoot.width, 1f)
        assertEquals(initialSortWidth, sort.fetchSemanticsNode().touchBoundsInRoot.width, 1f)
        compose.onNodeWithText("Sort").assertIsDisplayed()
        compose.mainClock.autoAdvance = true
        sort.performClick()
        compose.onNodeWithText("Name").assertIsDisplayed()
    }

    @Test fun backStopsFocusedSearchAndRestoresTheList() {
        showContacts()
        onView(withContentDescription("Search")).check { view, error ->
            if (error != null) throw error
            (view as EditText).requestFocus()
        }
        compose.onNodeWithContentDescription("Search").performTextReplacement("group")
        compose.onNodeWithText("Alice").assertDoesNotExist()
        pressBack()
        assertSearchStopped()
    }

    @Test fun backStopsSearchAfterTheFieldHasLostFocus() {
        showContacts()
        compose.onNodeWithContentDescription("Search").performTextReplacement("group")
        onView(withContentDescription("Search")).check { view, error ->
            if (error != null) throw error
            (view as EditText).clearFocus()
        }
        compose.onNodeWithContentDescription("Search").assertIsNotFocused()
        pressBack()
        assertSearchStopped()
    }

    @Test fun submittingSearchHidesTheKeyboardAndKeepsTheFilter() {
        showContacts()
        compose.onNodeWithContentDescription("Search").performClick().performTextReplacement("group")
        lateinit var editor: EditText
        onView(withContentDescription("Search")).check { view, error ->
            if (error != null) throw error
            editor = view as EditText
        }
        compose.waitUntil(5_000) { ViewCompat.getRootWindowInsets(editor)?.isVisible(WindowInsetsCompat.Type.ime()) == true }
        compose.runOnIdle { editor.onEditorAction(EditorInfo.IME_ACTION_SEARCH) }
        compose.waitUntil(5_000) { ViewCompat.getRootWindowInsets(editor)?.isVisible(WindowInsetsCompat.Type.ime()) == false }
        compose.runOnIdle { assertEquals("group", editor.text.toString()) }
        compose.onNodeWithText("Alice").assertDoesNotExist()
        compose.onNodeWithText("Alpha group").assertIsDisplayed()
    }

    @Test fun backStopsSearchWhenTheKeyboardIsOpen() {
        showContacts()
        val search = compose.onNodeWithContentDescription("Search")
        search.performClick().performTextReplacement("group")
        lateinit var editor: EditText
        onView(withContentDescription("Search")).check { view, error ->
            if (error != null) throw error
            editor = view as EditText
        }
        compose.waitUntil(5_000) {
            ViewCompat.getRootWindowInsets(editor)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        pressBack()
        compose.waitUntil(5_000) {
            ViewCompat.getRootWindowInsets(editor)?.isVisible(WindowInsetsCompat.Type.ime()) == false
        }
        assertSearchStopped()
    }

    @Test fun loggedInUserCardOmitsEditIconWithoutBreakingLayout() {
        var editClicks = 0
        val username = "Very Long Logged In Username That Ellipsizes"
        val statusMessage = "Personal status message"
        compose.setContent {
            MsngrTheme {
                LoggedInUserProfileCard(
                    profile = UserProfileSnapshot(username, "me@example.com", Presence.Online, statusMessage = statusMessage),
                    onPresenceSelected = {},
                    onEditProfile = { editClicks++ },
                )
            }
        }
        compose.onNodeWithContentDescription("Edit profile", useUnmergedTree = true).assertDoesNotExist()
        val usernameNode = compose.onNodeWithText(username, useUnmergedTree = true).assertIsDisplayed()
        val statusNode = compose.onNodeWithText(statusMessage, useUnmergedTree = true).assertIsDisplayed()
        val presenceNode = compose.onNodeWithText("Available", useUnmergedTree = true).assertIsDisplayed()
        val usernameBounds = usernameNode.fetchSemanticsNode().boundsInRoot
        val statusBounds = statusNode.fetchSemanticsNode().boundsInRoot
        val presenceBounds = presenceNode.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Username (${usernameBounds}) should stay above personal message (${statusBounds})",
            usernameBounds.bottom <= statusBounds.top,
        )
        assertTrue(
            "Personal message (${statusBounds}) should stay above presence button (${presenceBounds})",
            statusBounds.bottom <= presenceBounds.top,
        )
        assertTrue(
            "Username height (${usernameBounds.height}) should stay single-line relative to status (${statusBounds.height})",
            usernameBounds.height < statusBounds.height * 3f,
        )
        compose.onNodeWithText(username).performClick()
        compose.runOnIdle { assertEquals(1, editClicks) }
    }

    private fun assertSearchStopped() {
        compose.onNodeWithContentDescription("Search").assertIsNotFocused()
        compose.onNodeWithContentDescription("Clear search").assertDoesNotExist()
        compose.onNodeWithText("Sort").assertIsDisplayed()
        compose.onNodeWithText("Alpha group").assertIsDisplayed()
        compose.onNodeWithText("Alice").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Zoe").performScrollTo().assertIsDisplayed()
    }

    private fun assertSortContainerIsCircular() {
        // Check the painted container; its touch target can be larger than the circle.
        val pixels = compose.onNodeWithTag("contacts_sort_button").captureToImage().toPixelMap()
        val background = pixels[0, 0].toArgb()
        val colorCounts = mutableMapOf<Int, Int>()
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
            val color = pixels[x, y].toArgb()
            if (color != background) colorCounts[color] = colorCounts.getOrDefault(color, 0) + 1
        }
        val container = colorCounts.maxBy { it.value }.key
        var left = pixels.width
        var right = 0
        var top = pixels.height
        var bottom = 0
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
            if (pixels[x, y].toArgb() == container) {
                left = minOf(left, x)
                right = maxOf(right, x)
                top = minOf(top, y)
                bottom = maxOf(bottom, y)
            }
        }
        assertEquals("Collapsed Sort must have equal painted width and height",
            (right - left + 1).toFloat(), (bottom - top + 1).toFloat(), 2f)
        assertEquals("The circular container should leave its corner unpainted",
            background, pixels[left + 1, top + 1].toArgb())
    }

    private fun otherContactsTop() = compose.onNodeWithText("Other Contacts").fetchSemanticsNode().positionInRoot.y

    private fun groupChildSpacing() = compose.onNodeWithText("Alpha group").fetchSemanticsNode().positionInRoot.y -
        compose.onNodeWithText("Zulu group").fetchSemanticsNode().positionInRoot.y

    private fun assertAbove(first: String, second: String) {
        compose.onNodeWithText(second).performScrollTo()
        val firstTop = compose.onNodeWithText(first).fetchSemanticsNode().positionInRoot.y
        val secondTop = compose.onNodeWithText(second).fetchSemanticsNode().positionInRoot.y
        assertTrue("$first should precede $second", firstTop < secondTop)
    }

    private fun showContacts(
        contacts: List<Contact> = this.contacts,
        lastMessageTimes: Map<String, Long> = emptyMap(),
    ) {
        compose.setContent {
            MsngrTheme {
                key(pageGeneration.intValue) {
                    ContactsPage(PaddingValues(), TopAppBarDefaults.exitUntilCollapsedScrollBehavior(), contacts,
                        UserProfileSnapshot("Me", "me@example.com", Presence.Online), {}, {}, {}, {}, { _, _ -> },
                        lastMessageTimes = lastMessageTimes)
                }
            }
        }
    }
}

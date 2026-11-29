package org.aralozkaya.msngr

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.aralozkaya.msngr.data.Contact
import org.aralozkaya.msngr.data.MessageRequest
import org.aralozkaya.msngr.enums.Presence
import org.aralozkaya.msngr.pages.RequestsPage
import org.aralozkaya.msngr.pages.components.KeyboardSheetScaffold
import org.aralozkaya.msngr.pages.components.SecondaryPageScaffold
import org.aralozkaya.msngr.protocol.Msnp18Protocol
import org.aralozkaya.msngr.ui.theme.MsngrTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessageRequestsUiInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun requestsPageShowsMessageRequestsSectionAndOpensChatOnClick() {
        val opened = mutableListOf<String>()
        val messageRequest = MessageRequest(
            email = "stranger@example.test",
            lastMessagePreview = "Hello from outside your contacts",
            timestampMillis = 1_000L,
            unreadCount = 2,
            conversationId = "stranger-conv",
        )
        compose.setContent {
            MsngrTheme {
                SecondaryPageScaffold("Requests & invitations", {}) { padding, scroll ->
                    RequestsPage(
                        innerPadding = padding,
                        scrollBehavior = scroll,
                        requests = emptyList(),
                        onRespond = { _, _, _ -> Result.success(Unit) },
                        messageRequests = listOf(messageRequest),
                        onOpenMessageRequest = { opened += it },
                    )
                }
            }
        }
        compose.onNodeWithText("Message requests").assertIsDisplayed()
        compose.onNodeWithText("stranger@example.test").assertIsDisplayed()
        compose.onNodeWithText("Hello from outside your contacts").assertIsDisplayed()
        compose.onNodeWithTag("message-request-unread-${messageRequest.id}", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("message-request-${messageRequest.id}").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf("stranger-conv"), opened)
        }
    }

    @Test
    fun nonContactChatUsesBasicFeaturesPlusControlsShowsAddSnackbarAndHydratesOnAdd() {
        val stranger = Contact(
            id = "stranger@example.test",
            nickname = "Should Be Hidden",
            email = "stranger@example.test",
            presence = Presence.Offline,
            isForwardListContact = false,
            clientCapabilities = Msnp18Protocol.CLIENT_ID,
            extendedCapabilities = Msnp18Protocol.EXTENDED_CAPABILITIES.toLong(),
        )
        val contact = mutableStateOf(stranger)
        val draft = mutableStateOf("")
        val addCalls = mutableListOf<String>()
        compose.setContent {
            MsngrTheme {
                KeyboardSheetScaffold {
                    ChatScreen(
                        draft = draft.value,
                        onDraftChange = { draft.value = it },
                        contact = contact.value,
                        messages = emptyList(),
                        isHistoryLoaded = true,
                        canLoadOlderMessages = false,
                        isTyping = false,
                        onBack = {},
                        onSendMessage = { _, _ -> },
                        onRetryMessage = {},
                        onSendTyping = {},
                        onSendNudge = {},
                        onLoadOlderMessages = {},
                        onAddToContactList = { email ->
                            addCalls += email
                            contact.value = stranger.copy(
                                nickname = "Real Stranger",
                                presence = Presence.Online,
                                isForwardListContact = true,
                            )
                            Result.success(Unit)
                        },
                    )
                }
            }
        }

        compose.onNodeWithText("stranger@example.test").assertIsDisplayed()
        compose.onNodeWithText("Should Be Hidden").assertDoesNotExist()
        compose.onNodeWithText("Offline").assertDoesNotExist()
        compose.onNodeWithText("stranger@example.test appears to be offline. Messages you send will be delivered when they sign in.")
            .assertDoesNotExist()

        compose.onNodeWithText("stranger@example.test is not in your contact list.").assertIsDisplayed()
        compose.onNodeWithTag("chat-add-to-contact-list").assertIsDisplayed()

        // Basic + Messenger Plus! + non-plus text formatting controls remain enabled; rich MSNP features stay disabled.
        compose.onNode(hasSetTextAction()).assertIsEnabled()
        compose.onNodeWithContentDescription("Show emoticons").assertIsEnabled()
        compose.onNodeWithContentDescription("Record voice clip").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Send nudge").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Share or start an activity").assertIsNotEnabled()
        compose.onNodeWithTag(EMOTICON_MODE_BUTTON_TAG).performTouchInput { longClick() }
        compose.onNodeWithTag(EMOTICON_MENU_HANDWRITING_ITEM_TAG).assertIsNotEnabled()
        compose.onNodeWithTag("wink_menu_item").assertIsNotEnabled()
        compose.onNodeWithTag("emotion_sound_menu_item").assertIsEnabled()
        Espresso.pressBack()

        // One-tap add without prompting hydrates name, presence, and full capabilities.
        compose.onNodeWithTag("chat-add-to-contact-list").performClick()
        compose.runOnIdle {
            assertEquals(listOf("stranger@example.test"), addCalls)
        }
        compose.onNodeWithText("Real Stranger").assertIsDisplayed()
        val onlineLabel = InstrumentationRegistry.getInstrumentation().targetContext
            .getString(R.string.presence_online)
        compose.onNodeWithText(onlineLabel).assertIsDisplayed()
        compose.onNodeWithTag("chat-non-contact-snackbar").assertDoesNotExist()
        compose.onNodeWithContentDescription("Record voice clip").assertIsEnabled()
        compose.onNodeWithContentDescription("Send nudge").assertIsEnabled()
        compose.onNodeWithContentDescription("Share or start an activity").assertIsEnabled()
    }
}

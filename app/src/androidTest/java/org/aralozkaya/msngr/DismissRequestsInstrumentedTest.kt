@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.aralozkaya.msngr

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.aralozkaya.msngr.data.ContactRequest
import org.aralozkaya.msngr.data.DismissedRequestStore
import org.aralozkaya.msngr.data.DismissedRequestsSnapshot
import org.aralozkaya.msngr.data.GroupInvitation
import org.aralozkaya.msngr.data.InMemoryConversationHistoryStore
import org.aralozkaya.msngr.data.MessageRequest
import org.aralozkaya.msngr.data.MessageRequestStore
import org.aralozkaya.msngr.data.MessengerRepository
import org.aralozkaya.msngr.data.MockMsnp18Client
import org.aralozkaya.msngr.data.SignInRequest
import org.aralozkaya.msngr.data.persistentDismissedRequestStore
import org.aralozkaya.msngr.pages.RequestsPage
import org.aralozkaya.msngr.pages.components.SecondaryPageScaffold
import org.aralozkaya.msngr.ui.theme.MsngrTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DismissRequestsInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val repositoryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val owner = "owner@example.test"
    private val peer = "peer@example.test"
    private val stranger = "stranger@example.test"
    private val groupId = "00000000-0000-0000-0009-123456789abc@live.com"
    private val config = ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides())

    @After
    fun tearDownScope() {
        repositoryScope.cancel()
    }

    @Test
    fun requestsRouteDismissesAllThreeCardTypesWithUndoSnackbarWithoutMutatingServerOrHistory(): Unit = runBlocking {
        val contactReq = ContactRequest(peer, "Pending/1", "Peer")
        val groupInv = GroupInvitation(groupId, "Weekend plans", "friend@example.test", "Alex", "Join us")
        val client = MockMsnp18Client(
            signInDelayMillis = 0L,
            requestFixtures = { listOf(contactReq) },
            groupInvitationFixtures = { listOf(groupInv) },
        )
        val historyStore = InMemoryConversationHistoryStore()
        val repository = MessengerRepository(
            client = client,
            scope = repositoryScope,
            historyStore = historyStore,
            useMockServer = true,
            messageRequestStore = MessageRequestStore(),
            dismissedRequestStore = DismissedRequestStore(),
        )
        val openedChats = mutableListOf<String>()
        repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
        client.deliverIncomingMessage(stranger, "Hello from outside contacts")
        withTimeout(3_000) {
            repository.messageRequests.first { it.any { req -> req.id == stranger } }
            historyStore.messages.first { map ->
                map[stranger].orEmpty().any { it.text == "Hello from outside contacts" }
            }
        }

        try {
            compose.setContent {
                MsngrTheme {
                    RequestsRoute(
                        repository = repository,
                        onBack = {},
                        refreshing = false,
                        refreshError = null,
                        onRefresh = {},
                        onJoined = {},
                        onOpenMessageRequest = { openedChats += it },
                    )
                }
            }

            val undoLabel = compose.activity.getString(R.string.request_dismiss_undo)
            val contactDismissedLabel = compose.activity.getString(R.string.contact_request_dismissed)
            val groupDismissedLabel = compose.activity.getString(R.string.group_invitation_dismissed)
            val messageDismissedLabel = compose.activity.getString(R.string.message_request_dismissed)

            // 1. Contact request dismiss + Undo restoration.
            compose.onNodeWithTag("contact-request-$peer").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("dismiss-request-$peer").performScrollTo().performClick()
            compose.onNodeWithTag("contact-request-$peer").assertDoesNotExist()
            assertEquals(listOf(contactReq), client.contactRequests.value)
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText(contactDismissedLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(undoLabel).performClick()
            compose.onNodeWithTag("contact-request-$peer").performScrollTo().assertIsDisplayed()

            // 2. Group invitation dismiss + Undo restoration.
            compose.onNodeWithTag("group-invitation-$groupId").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("dismiss-group-$groupId").performScrollTo().performClick()
            compose.onNodeWithTag("group-invitation-$groupId").assertDoesNotExist()
            assertEquals(listOf(groupInv), client.groupInvitations.value)
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText(groupDismissedLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(undoLabel).performClick()
            compose.onNodeWithTag("group-invitation-$groupId").performScrollTo().assertIsDisplayed()

            // 3. Message request dismiss (without opening chat or deleting history) + Undo restoration.
            compose.onNodeWithTag("message-request-$stranger").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("dismiss-message-request-$stranger").performScrollTo().performClick()
            compose.onNodeWithTag("message-request-$stranger").assertDoesNotExist()
            assertTrue(openedChats.isEmpty())
            assertTrue(historyStore.messages.value[stranger].orEmpty().any { it.text == "Hello from outside contacts" })
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText(messageDismissedLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(undoLabel).performClick()
            compose.onNodeWithTag("message-request-$stranger").performScrollTo().assertIsDisplayed()

            // 4. Dismiss all three in sequence -> empty state and empty repository inboxes.
            compose.onNodeWithTag("dismiss-request-$peer").performScrollTo().performClick()
            compose.onNodeWithTag("dismiss-group-$groupId").performScrollTo().performClick()
            compose.onNodeWithTag("dismiss-message-request-$stranger").performScrollTo().performClick()
            compose.onNodeWithTag("requests-empty").assertIsDisplayed()
            withTimeout(3_000) {
                repository.contactRequestInbox.first { it.requests.isEmpty() }
                repository.groupInvitationInbox.first { it.invitations.isEmpty() }
                repository.messageRequestInbox.first { it.requests.isEmpty() }
            }
        } finally {
            repository.logout()
        }
    }

    @Test
    fun decideLaterRetainsRequestWithoutDismissingAndBusyStateDisablesCardDismiss() {
        val contactReq = ContactRequest(peer, "Pending/1", "Peer")
        val groupInv = GroupInvitation(groupId, "Weekend plans", "friend@example.test", "Alex")
        val msgReq = MessageRequest(stranger, "Hi", 100L, 1)
        val contactResponse = CompletableDeferred<Result<Unit>>()
        val groupResponse = CompletableDeferred<Result<Unit>>()
        val dismissedContacts = mutableListOf<ContactRequest>()
        val dismissedGroups = mutableListOf<GroupInvitation>()
        val dismissedMessages = mutableListOf<MessageRequest>()
        val requests = mutableStateOf(listOf(contactReq))
        val invitations = mutableStateOf(listOf(groupInv))
        val messageRequests = mutableStateOf(listOf(msgReq))

        compose.setContent {
            MsngrTheme {
                SecondaryPageScaffold(compose.activity.getString(R.string.requests_title), {}) { padding, scroll ->
                    RequestsPage(
                        innerPadding = padding,
                        scrollBehavior = scroll,
                        requests = requests.value,
                        onRespond = { _, _, _ -> contactResponse.await() },
                        invitations = invitations.value,
                        onRespondToGroup = { _, _ -> groupResponse.await() },
                        messageRequests = messageRequests.value,
                        onDismissContactRequest = { dismissedContacts += it },
                        onDismissGroupInvitation = { dismissedGroups += it },
                        onDismissMessageRequest = { dismissedMessages += it },
                    )
                }
            }
        }

        // Accessibility descriptions on dismiss buttons.
        compose.onNodeWithTag("dismiss-request-$peer")
            .assertContentDescriptionEquals(compose.activity.getString(R.string.contact_request_dismiss))
        compose.onNodeWithTag("dismiss-group-$groupId").performScrollTo()
            .assertContentDescriptionEquals(compose.activity.getString(R.string.group_invitation_dismiss))
        compose.onNodeWithTag("dismiss-message-request-$stranger").performScrollTo()
            .assertContentDescriptionEquals(compose.activity.getString(R.string.message_request_dismiss))

        // "Decide later" in decline dialog retains request and triggers no dismiss.
        compose.onNodeWithTag("decline-request-$peer").performScrollTo().performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.contact_request_later)).performClick()
        compose.onNodeWithTag("contact-request-modal").assertDoesNotExist()
        compose.onNodeWithTag("contact-request-$peer").performScrollTo().assertIsDisplayed()
        assertTrue(dismissedContacts.isEmpty())

        // Busy response disables the card's dismiss button until completion.
        compose.onNodeWithTag("accept-request-$peer").performScrollTo().performClick()
        compose.onNodeWithTag("dismiss-request-$peer").assertIsNotEnabled()
        contactResponse.complete(Result.failure(IllegalStateException("retry")))
        compose.onNodeWithTag("dismiss-request-$peer").assertIsEnabled()

        compose.onNodeWithTag("accept-group-$groupId").performScrollTo().performClick()
        compose.onNodeWithTag("dismiss-group-$groupId").assertIsNotEnabled()
        groupResponse.complete(Result.failure(IllegalStateException("retry")))
        compose.onNodeWithTag("dismiss-group-$groupId").assertIsEnabled()

        // Direct callback invocation on each card type.
        compose.onNodeWithTag("dismiss-request-$peer").performScrollTo().performClick()
        compose.onNodeWithTag("dismiss-group-$groupId").performScrollTo().performClick()
        compose.onNodeWithTag("dismiss-message-request-$stranger").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(contactReq), dismissedContacts)
            assertEquals(listOf(groupInv), dismissedGroups)
            assertEquals(listOf(msgReq), dismissedMessages)
        }
    }

    @Test
    fun sharedPreferencesDismissedRequestStorePersistsAcrossReloadsAndClearsWithAccount() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "dismiss_store_test_"
        val context = object : ContextWrapper(target.createDeviceProtectedStorageContext()) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "msngr_session_secure_keyset") {
                    target.applicationContext.getSharedPreferences(name, mode)
                } else {
                    super.getSharedPreferences("$prefix$name", mode)
                }

            override fun getApplicationContext(): Context = this
            override fun createDeviceProtectedStorageContext(): Context = this
        }

        val alice = "alice-dismiss@example.com"
        val bob = "bob-dismiss@example.com"
        val aliceAccount = AccountIdentity.forLogin(alice)
        val bobAccount = AccountIdentity.forLogin(bob)
        val contactReq = ContactRequest(peer, "Pending/persisted")
        val groupInv = GroupInvitation(groupId, "Persisted group", "friend@example.test", message = "Welcome")

        SessionPrefs.logout()
        AccountPreferences.clear(context, aliceAccount)
        AccountPreferences.clear(context, bobAccount)
        context.getSharedPreferences("msngr_session_secure", Context.MODE_PRIVATE).edit().clear().commit()

        try {
            SessionPrefs.completeLogin(
                context,
                alice,
                "password-alice",
                savePassword = true,
                provider = ProviderOptions.ESCARGOT,
                customServers = ServerOverrides(),
                useMockServer = false,
                automaticSignIn = true,
            )
            val store1 = persistentDismissedRequestStore(context)
            store1.selectAccount(aliceAccount.storageId)
            assertTrue(store1.dismissContactRequest(contactReq))
            assertTrue(store1.dismissGroupInvitation(groupInv))

            // Reloaded store sees Alice's persisted dismissals and isolates Bob.
            val store2 = persistentDismissedRequestStore(context)
            store2.selectAccount(aliceAccount.storageId)
            assertEquals(mapOf(peer to "Pending/persisted"), store2.state.value.contactRequests)
            assertTrue(groupId in store2.state.value.groupInvitations)

            store2.selectAccount(bobAccount.storageId)
            assertEquals(DismissedRequestsSnapshot(), store2.state.value)
            assertTrue(store2.dismissContactRequest(contactReq))

            // AccountPreferences.clear removes only Alice's persisted dismissals.
            AccountPreferences.clear(context, aliceAccount)
            assertTrue(
                AccountPreferences.forAccount(context, "msngr_dismissed_requests", aliceAccount)
                    .all.isEmpty(),
            )
            store2.selectAccount(aliceAccount.storageId)
            assertEquals(DismissedRequestsSnapshot(), store2.state.value)
            store2.selectAccount(bobAccount.storageId)
            assertEquals(mapOf(peer to "Pending/persisted"), store2.state.value.contactRequests)

            // Forgetting Bob's remembered credentials clears Bob's dismissed requests too.
            SessionPrefs.logout()
            SessionPrefs.completeLogin(
                context,
                bob,
                "password-bob",
                savePassword = true,
                provider = ProviderOptions.ESCARGOT,
                customServers = ServerOverrides(),
                useMockServer = false,
                automaticSignIn = true,
            )
            SessionPrefs.disableRememberedCredentials(context, account = bobAccount)
            val store3 = persistentDismissedRequestStore(context)
            store3.selectAccount(bobAccount.storageId)
            assertEquals(DismissedRequestsSnapshot(), store3.state.value)

            // Unremembered login clears its dismissed requests upon logout.
            SessionPrefs.completeLogin(
                context,
                alice,
                "password-alice",
                savePassword = false,
                provider = ProviderOptions.ESCARGOT,
                customServers = ServerOverrides(),
                useMockServer = false,
                automaticSignIn = false,
            )
            store3.selectAccount(aliceAccount.storageId)
            assertTrue(store3.dismissContactRequest(contactReq))
            SessionPrefs.logout()
            val store4 = persistentDismissedRequestStore(context)
            store4.selectAccount(aliceAccount.storageId)
            assertEquals(DismissedRequestsSnapshot(), store4.state.value)
        } finally {
            SessionPrefs.logout()
            SessionPrefs.disableRememberedCredentials(context, account = aliceAccount)
            SessionPrefs.disableRememberedCredentials(context, account = bobAccount)
            AccountPreferences.clear(context, aliceAccount)
            AccountPreferences.clear(context, bobAccount)
        }
    }

    @Test
    fun pendingUndoSurvivesStateRestorationAndRestoresDismissedRequest(): Unit = runBlocking {
        val contactReq = ContactRequest(peer, "Pending/1", "Peer")
        val client = MockMsnp18Client(
            signInDelayMillis = 0L,
            requestFixtures = { listOf(contactReq) },
        )
        val repository = MessengerRepository(
            client = client,
            scope = repositoryScope,
            useMockServer = true,
            messageRequestStore = MessageRequestStore(),
            dismissedRequestStore = DismissedRequestStore(),
        )
        repository.signIn(SignInRequest(owner, "mock-only", config)).getOrThrow()
        try {
            val restorationTester = StateRestorationTester(compose)
            restorationTester.setContent {
                MsngrTheme {
                    RequestsRoute(
                        repository = repository,
                        onBack = {},
                        refreshing = false,
                        refreshError = null,
                        onRefresh = {},
                        onJoined = {},
                    )
                }
            }

            val undoLabel = compose.activity.getString(R.string.request_dismiss_undo)
            val contactDismissedLabel = compose.activity.getString(R.string.contact_request_dismissed)

            compose.onNodeWithTag("contact-request-$peer").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("dismiss-request-$peer").performScrollTo().performClick()
            compose.onNodeWithTag("contact-request-$peer").assertDoesNotExist()
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText(contactDismissedLabel).fetchSemanticsNodes().isNotEmpty()
            }

            restorationTester.emulateSavedInstanceStateRestore()

            compose.onNodeWithTag("contact-request-$peer").assertDoesNotExist()
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText(contactDismissedLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(undoLabel).performClick()
            compose.onNodeWithTag("contact-request-$peer").performScrollTo().assertIsDisplayed()
        } finally {
            repository.logout()
        }
    }
}

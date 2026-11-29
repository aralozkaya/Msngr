package org.aralozkaya.msngr

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.aralozkaya.msngr.data.MockMsnp18Client
import org.aralozkaya.msngr.data.SignInRequest
import org.aralozkaya.msngr.notifications.MsngrNotificationManager
import org.aralozkaya.msngr.notifications.NotificationChannels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessageRequestsInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun incomingNonContactMessageNotifiesOnDedicatedChannelShowsBadgeAndOpensChat() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        val repository = context.appContainer.repositoryFor(true)
        repository.logout()
        val profile = repository.signIn(
            SignInRequest(
                "user@example.test",
                "mock-only",
                ServerPresets.resolveForProvider(ProviderOptions.ESCARGOT, ServerOverrides()),
            ),
        ).getOrThrow()
        SessionPrefs.completeLogin(
            context,
            profile.email,
            "mock-only",
            true,
            ProviderOptions.ESCARGOT,
            ServerOverrides(),
            true,
            false,
        )
        val mockField = repository.javaClass.getDeclaredField("client").apply { isAccessible = true }
        val mockClient = mockField.get(repository) as MockMsnp18Client
        val strangerEmail = "stranger@example.test"
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.moveToState(Lifecycle.State.CREATED)
                mockClient.deliverIncomingMessage(strangerEmail, "Hello stranger")
                compose.waitUntil(5_000) {
                    manager.activeNotifications.any { it.id == MsngrNotificationManager.MESSAGE_REQUESTS_NOTIFICATION_ID }
                }
                val notice = manager.activeNotifications
                    .single { it.id == MsngrNotificationManager.MESSAGE_REQUESTS_NOTIFICATION_ID }
                    .notification
                assertEquals(
                    NotificationChannels.MESSAGE_REQUESTS,
                    androidx.core.app.NotificationCompat.getChannelId(notice),
                )
                assertTrue(
                    manager.activeNotifications.none {
                        androidx.core.app.NotificationCompat.getChannelId(it.notification) == NotificationChannels.MESSAGES
                    },
                )

                scenario.moveToState(Lifecycle.State.RESUMED)
                compose.onNodeWithTag("requests-icon-badge", useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithContentDescription("Open menu").performClick()
                compose.onNodeWithTag("requests-menu-badge", useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithText("Requests & invitations").performClick()
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithTag("message-request-$strangerEmail").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("message-request-$strangerEmail").performClick()
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithTag("chat-non-contact-snackbar").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("$strangerEmail is not in your contact list.").assertIsDisplayed()
                compose.onNodeWithTag("chat-add-to-contact-list").performClick()
                compose.waitUntil(5_000) { repository.contactSnapshot(strangerEmail)?.isForwardListContact == true }
                compose.onNodeWithTag("chat-non-contact-snackbar").assertDoesNotExist()
            }
        } finally {
            repository.logout()
            SessionPrefs.logout()
            manager.cancelAll()
        }
    }
}

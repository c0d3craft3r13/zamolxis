package network.zamolxis.app.ui.screens

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import network.zamolxis.app.test.RegisterComponentActivityRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the lock has to keep away from someone holding an unlocked phone.
 *
 * The lock is drawn over the app rather than in place of it, because replacing
 * the content disposes the navigation host and its back stack — unlock would
 * then land on the first-run wizard. Drawing over it is cheap to get wrong: the
 * content stayed in the composition, and while touches were consumed by the
 * overlay, TalkBack, a keyboard and a D-pad still reached the conversation
 * underneath. These tests pin that it does not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppLockContentTest {
    private val registerActivityRule = RegisterComponentActivityRule()
    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain.outerRule(registerActivityRule).around(composeRule)

    @Test
    fun `a locked app offers nothing of its content to the accessibility tree`() {
        composeRule.setContent {
            AppLockContent(locked = true) { Text(PRIVATE_TEXT) }
        }

        // assertDoesNotExist, not assertIsNotDisplayed: the node must be absent
        // from the semantics tree, which is what a screen reader walks. Merely
        // being off-screen or covered would still be read aloud.
        composeRule.onNodeWithText(PRIVATE_TEXT).assertDoesNotExist()
    }

    @Test
    fun `an unlocked app shows its content`() {
        composeRule.setContent {
            AppLockContent(locked = false) { Text(PRIVATE_TEXT) }
        }

        composeRule.onNodeWithText(PRIVATE_TEXT).assertExists()
    }

    @Test
    fun `unlocking brings the same content back`() {
        // The point of drawing over rather than replacing: the content is never
        // disposed, so the navigation host and its back stack survive a lock.
        var locked by mutableStateOf(true)
        composeRule.setContent {
            AppLockContent(locked = locked) { Text(PRIVATE_TEXT) }
        }

        composeRule.onNodeWithText(PRIVATE_TEXT).assertDoesNotExist()

        locked = false
        composeRule.waitForIdle()

        composeRule.onNodeWithText(PRIVATE_TEXT).assertExists()
    }

    private companion object {
        /** Stands in for a conversation on screen when the app was locked. */
        const val PRIVATE_TEXT = "a message nobody else may read"
    }
}

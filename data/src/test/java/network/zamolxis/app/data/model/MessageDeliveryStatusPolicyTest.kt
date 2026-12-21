package network.zamolxis.app.data.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The transition rules both processes judge a delivery-status event by.
 *
 * These used to live as inline conditions in MessagingViewModel, where only the UI
 * process applied them. They are tested here because the `:reticulum` service now
 * writes the same column, and a rule that disagrees between the two lets a late
 * event in one process undo what the other recorded.
 */
class MessageDeliveryStatusPolicyTest {
    @Test
    fun `delivered is final`() {
        for (next in listOf("pending", "sent", "retrying_propagated", "propagated", "failed")) {
            assertFalse(
                "'delivered' must not be overwritten by '$next'",
                MessageDeliveryStatusPolicy.accepts("delivered", next),
            )
        }
    }

    @Test
    fun `terminal success is never degraded to failed`() {
        for (current in listOf("sent", "propagated", "delivered")) {
            assertFalse(
                "'$current' must not degrade to 'failed'",
                MessageDeliveryStatusPolicy.accepts(current, "failed"),
            )
        }
    }

    @Test
    fun `a message handed on does not return to an in-flight state`() {
        // The loophole this closes: propagated -> retrying_propagated used to be
        // allowed, and failed is reachable from retrying_propagated, so a confirmed
        // hand-off could still end up as a failure in two steps.
        assertFalse(MessageDeliveryStatusPolicy.accepts("propagated", "retrying_propagated"))
        assertFalse(MessageDeliveryStatusPolicy.accepts("propagated", "pending"))
        assertFalse(MessageDeliveryStatusPolicy.accepts("delivered", "retrying_propagated"))
    }

    @Test
    fun `sent may still fall back to a propagation retry`() {
        // Deliberately not covered by the rule above: a row is created as "sent", so
        // this is the ordinary fallback path and not a regression. Blocking it would
        // freeze every message whose direct delivery failed.
        assertTrue(MessageDeliveryStatusPolicy.accepts("sent", "retrying_propagated"))
        assertTrue(MessageDeliveryStatusPolicy.accepts("retrying_propagated", "propagated"))
    }

    @Test
    fun `ordinary progress is allowed`() {
        assertTrue(MessageDeliveryStatusPolicy.accepts("pending", "sent"))
        assertTrue(MessageDeliveryStatusPolicy.accepts("pending", "failed"))
        assertTrue(MessageDeliveryStatusPolicy.accepts("sent", "delivered"))
        assertTrue(MessageDeliveryStatusPolicy.accepts("propagated", "delivered"))
        assertTrue(MessageDeliveryStatusPolicy.accepts("failed", "delivered"))
        assertTrue(MessageDeliveryStatusPolicy.accepts("failed", "pending"))
    }

    @Test
    fun `repeating the same status is allowed`() {
        for (status in listOf("pending", "sent", "retrying_propagated", "propagated", "delivered", "failed")) {
            assertTrue(
                "re-applying '$status' must stay idempotent, not be refused",
                MessageDeliveryStatusPolicy.accepts(status, status),
            )
        }
    }

    @Test
    fun `an unmodelled status is never stored`() {
        // A status this app does not know renders as no indicator at all, so writing
        // it would blank a message that had a real status a moment earlier.
        assertFalse(MessageDeliveryStatusPolicy.accepts("sent", "queued"))
        assertFalse(MessageDeliveryStatusPolicy.accepts("pending", ""))
    }

    @Test
    fun `terminal success covers exactly the states that left this device`() {
        assertTrue(MessageDeliveryStatusPolicy.isTerminalSuccess("sent"))
        assertTrue(MessageDeliveryStatusPolicy.isTerminalSuccess("propagated"))
        assertTrue(MessageDeliveryStatusPolicy.isTerminalSuccess("delivered"))
        assertFalse(MessageDeliveryStatusPolicy.isTerminalSuccess("pending"))
        assertFalse(MessageDeliveryStatusPolicy.isTerminalSuccess("retrying_propagated"))
        assertFalse(MessageDeliveryStatusPolicy.isTerminalSuccess("failed"))
    }
}

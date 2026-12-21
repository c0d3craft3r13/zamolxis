package network.zamolxis.app.data.model

/**
 * Which delivery-status transitions a stored outgoing message may take.
 *
 * Two processes write this column: the `:reticulum` service persists every
 * delivery-status event so a proof is not lost while no chat screen is open,
 * and the UI process writes the same events while a conversation is on screen.
 * Both have to judge a transition identically, or a late event in one process
 * can undo what the other recorded — which is why the rules live here, in the
 * module they share, instead of in either caller.
 */
object MessageDeliveryStatusPolicy {
    const val PENDING = "pending"
    const val SENT = "sent"
    const val RETRYING_PROPAGATED = "retrying_propagated"
    const val PROPAGATED = "propagated"
    const val DELIVERED = "delivered"
    const val FAILED = "failed"

    /**
     * Every status this app stores. An event carrying anything else is refused
     * rather than written: an unmodelled value renders as no indicator at all, so
     * storing it would silently blank a message that had a real status before.
     */
    private val KNOWN = setOf(PENDING, SENT, RETRYING_PROPAGATED, PROPAGATED, DELIVERED, FAILED)

    /**
     * States that mean the message left this device successfully. LXMF can fire a
     * spurious failure after one of these, so a later "failed" must not overwrite
     * them.
     */
    private val TERMINAL_SUCCESS = setOf(SENT, PROPAGATED, DELIVERED)

    /**
     * States where something downstream has taken the message: a propagation node
     * accepted it, or the recipient proved delivery. Unlike [SENT], which only says
     * this device handed it to the stack, these are not a stage the same send
     * attempt can fall back from.
     */
    private val HANDED_ON = setOf(PROPAGATED, DELIVERED)

    /** States that mean the send is still in progress. */
    private val IN_FLIGHT = setOf(PENDING, RETRYING_PROPAGATED)

    fun isTerminalSuccess(status: String): Boolean = status in TERMINAL_SUCCESS

    /**
     * Whether [next] may replace [current].
     *
     * - An unknown status is never stored.
     * - `delivered` is final: a later event never moves a message off it. LXMF may
     *   emit failure or sent callbacks after the delivery proof, and a propagation
     *   retry triggered by one of them would otherwise rewrite a confirmed delivery
     *   as `propagated`.
     * - A terminal success is never degraded to `failed` (issue #257).
     * - A message already handed on never returns to an in-flight state. Without
     *   this, `propagated -> retrying_propagated` was allowed and `failed` became
     *   reachable from it in two steps -- the same degradation the rule above
     *   forbids in one. `sent` is deliberately not covered: a row is created as
     *   `sent`, so `sent -> retrying_propagated` is the ordinary fallback path and
     *   not a regression.
     * - Re-applying the same status is allowed: both processes may record the same
     *   event, and the write is idempotent.
     */
    fun accepts(
        current: String,
        next: String,
    ): Boolean =
        when {
            next !in KNOWN -> false
            current == next -> true
            current == DELIVERED -> false
            next == FAILED && isTerminalSuccess(current) -> false
            current in HANDED_ON && (next in IN_FLIGHT || next == SENT) -> false
            else -> true
        }
}

package network.zamolxis.app.data.repository

import android.util.Log
import network.zamolxis.app.data.db.dao.MessageDao
import network.zamolxis.app.data.db.entity.MessageEntity
import network.zamolxis.app.data.model.MessageDeliveryStatusPolicy
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one place a delivery status is written to an outgoing message.
 *
 * Two processes receive the same LXMF delivery events. The `:reticulum` service
 * persists them so a proof is not lost while no chat screen is open; the UI
 * process writes them too while a conversation is on screen, and it is the UI
 * that also marks a manual retry. Each used to read the current status, judge
 * the transition against its own copy of the rules, and then UPDATE
 * unconditionally -- so the slower writer could reinstate a status the other had
 * already moved past, including putting "failed" back on top of a confirmed
 * "delivered".
 *
 * Here the judgement and the write are one compare-and-set: the UPDATE only
 * matches while the row still holds the status that was judged. A write that
 * matches nothing means another writer got there first, so the row is read again
 * and the rules are applied to the new value.
 */
@Singleton
class DeliveryStatusWriter
    @Inject
    constructor(
        private val messageDao: MessageDao,
    ) {
        /**
         * What happened to a status event.
         */
        enum class Outcome {
            /** The row now holds the new status. */
            APPLIED,

            /** The row already held it; nothing to do. */
            UNCHANGED,

            /** The transition is not allowed from the stored status. */
            REFUSED,

            /** No outgoing message with this hash is stored. */
            UNKNOWN_MESSAGE,

            /** Other writers kept winning the race; the caller should try later. */
            CONTENDED,
        }

        /**
         * Record [status] for the outgoing message [messageHash].
         *
         * The message is looked up across identities and written under its own
         * `identityHash` rather than the active one: an event can arrive after the
         * user has switched identity, and writing under the active identity would
         * then miss the row it means to update.
         */
        suspend fun record(
            messageHash: String,
            status: String,
        ): Outcome {
            repeat(MAX_ATTEMPTS) {
                val outcome = attempt(messageHash, status)
                if (outcome != null) return outcome
                Log.d(TAG, "Status of ${messageHash.take(16)}... moved under us; re-reading")
            }
            return Outcome.CONTENDED
        }

        /**
         * One read-judge-write pass. Returns null when the compare-and-set matched
         * nothing, which means another writer advanced the row first and the caller
         * should read it again.
         */
        private suspend fun attempt(
            messageHash: String,
            status: String,
        ): Outcome? {
            val message = messageDao.getOutgoingMessageByIdAcrossIdentities(messageHash)
            return when {
                message == null -> Outcome.UNKNOWN_MESSAGE
                message.status == status -> {
                    // Same status does not mean nothing is left to do: a writer that
                    // stopped between the status and the delivery-method update would
                    // otherwise leave the row claiming a propagation retry while still
                    // naming the direct method and carrying the old error. Re-applying
                    // is cheap and idempotent.
                    markPropagationRetry(message, messageHash, status)
                    Outcome.UNCHANGED
                }

                !MessageDeliveryStatusPolicy.accepts(message.status, status) -> {
                    Log.w(
                        TAG,
                        "Refusing status change from '${message.status}' to '$status' " +
                            "for ${messageHash.take(16)}...",
                    )
                    Outcome.REFUSED
                }

                else -> move(message, messageHash, status)
            }
        }

        /**
         * Write [status] only while the row still holds the status [message] was read
         * with, and carry the delivery-method change a propagation retry implies.
         */
        private suspend fun move(
            message: MessageEntity,
            messageHash: String,
            status: String,
        ): Outcome? {
            val moved =
                messageDao.compareAndSetStatus(
                    messageId = messageHash,
                    identityHash = message.identityHash,
                    expected = message.status,
                    next = status,
                )
            if (moved == 0) return null
            markPropagationRetry(message, messageHash, status)
            return Outcome.APPLIED
        }

        /**
         * A propagation retry changes how the message travels, not only what it is
         * called, so the stored delivery method has to follow. No-op for every other
         * status.
         */
        private suspend fun markPropagationRetry(
            message: MessageEntity,
            messageHash: String,
            status: String,
        ) {
            if (status != MessageDeliveryStatusPolicy.RETRYING_PROPAGATED) return
            messageDao.updateMessageDeliveryDetails(
                messageId = messageHash,
                identityHash = message.identityHash,
                deliveryMethod = PROPAGATED_METHOD,
                errorMessage = null,
            )
        }

        companion object {
            private const val TAG = "DeliveryStatusWriter"

            /**
             * A losing compare-and-set means another writer advanced the row, so the
             * next read sees a newer status. Three passes are enough for two writers
             * handling the same event; more would mean something is writing in a loop.
             */
            private const val MAX_ATTEMPTS = 3

            private const val PROPAGATED_METHOD = "propagated"
        }
    }

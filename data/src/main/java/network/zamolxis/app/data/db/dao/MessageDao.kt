package network.zamolxis.app.data.db.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import network.zamolxis.app.data.db.entity.MessageEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {
    @Query(
        """
        SELECT * FROM messages
        WHERE conversationHash = :peerHash AND identityHash = :identityHash
        ORDER BY COALESCE(receivedAt, timestamp) ASC
        """,
    )
    fun getMessagesForConversation(
        peerHash: String,
        identityHash: String,
    ): Flow<List<MessageEntity>>

    @Query(
        """
        SELECT * FROM messages
        WHERE conversationHash = :peerHash AND identityHash = :identityHash
        ORDER BY COALESCE(receivedAt, timestamp) DESC LIMIT 1
        """,
    )
    suspend fun getLastMessage(
        peerHash: String,
        identityHash: String,
    ): MessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: MessageEntity)

    @Update
    suspend fun updateMessage(message: MessageEntity)

    @Delete
    suspend fun deleteMessage(message: MessageEntity)

    @Query("DELETE FROM messages WHERE conversationHash = :peerHash AND identityHash = :identityHash")
    suspend fun deleteMessagesForConversation(
        peerHash: String,
        identityHash: String,
    )

    @Query(
        """
        UPDATE messages SET isRead = 1
        WHERE conversationHash = :peerHash AND identityHash = :identityHash AND isFromMe = 0
        """,
    )
    suspend fun markMessagesAsRead(
        peerHash: String,
        identityHash: String,
    )

    @Query(
        """
        SELECT COUNT(*) FROM messages
        WHERE conversationHash = :peerHash AND identityHash = :identityHash
        AND isFromMe = 0 AND isRead = 0
        """,
    )
    suspend fun getUnreadCount(
        peerHash: String,
        identityHash: String,
    ): Int

    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE id = :messageId AND identityHash = :identityHash)")
    suspend fun messageExists(
        messageId: String,
        identityHash: String,
    ): Boolean

    @Query("SELECT * FROM messages WHERE id = :messageId AND identityHash = :identityHash LIMIT 1")
    suspend fun getMessageById(
        messageId: String,
        identityHash: String,
    ): MessageEntity?

    @Query(
        "SELECT * FROM messages WHERE id = :messageId AND isFromMe = 1 " +
            "ORDER BY timestamp DESC, identityHash ASC LIMIT 1",
    )
    suspend fun getOutgoingMessageByIdAcrossIdentities(messageId: String): MessageEntity?

    /**
     * Observe a message by ID for real-time updates (e.g., status changes).
     * Returns a Flow that emits whenever the message changes in the database.
     */
    @Query("SELECT * FROM messages WHERE id = :messageId LIMIT 1")
    fun observeMessageById(messageId: String): Flow<MessageEntity?>

    @Query("UPDATE messages SET status = :status WHERE id = :messageId AND identityHash = :identityHash")
    suspend fun updateMessageStatus(
        messageId: String,
        identityHash: String,
        status: String,
    )

    /**
     * Move an outgoing message from [expected] to [next], and report how many rows
     * that moved.
     *
     * Compare-and-set, because two processes write this column: the `:reticulum`
     * service persists every delivery-status event so a proof is not lost while no
     * chat screen is open, and the UI process writes the same events while a
     * conversation is on screen. Each decides whether a transition is allowed from
     * a value it read earlier, so an unconditional UPDATE lets the slower one
     * reinstate a status the other has already moved past -- "failed" landing back
     * on top of a confirmed "delivered". Matching on the status the caller judged
     * makes the write fail instead, and a returned 0 means "read it again".
     */
    @Query(
        """
        UPDATE messages SET status = :next
        WHERE id = :messageId AND identityHash = :identityHash
          AND isFromMe = 1 AND status = :expected
        """,
    )
    suspend fun compareAndSetStatus(
        messageId: String,
        identityHash: String,
        expected: String,
        next: String,
    ): Int

    @Query(
        """
        UPDATE messages
        SET deliveryMethod = :deliveryMethod, errorMessage = :errorMessage
        WHERE id = :messageId AND identityHash = :identityHash
        """,
    )
    suspend fun updateMessageDeliveryDetails(
        messageId: String,
        identityHash: String,
        deliveryMethod: String?,
        errorMessage: String?,
    )

    @Query(
        """
        UPDATE messages SET sentInterface = :sentInterface
        WHERE id = :messageId AND identityHash = :identityHash
        """,
    )
    suspend fun updateSentInterface(
        messageId: String,
        identityHash: String,
        sentInterface: String?,
    )

    /**
     * Overwrite what the post-quantum layer did to one message.
     *
     * Needed by the retry path: a retry decides sealing afresh, so a row written
     * by the first attempt can otherwise keep claiming a protection level the
     * retried send did not use.
     */
    @Query(
        """
        UPDATE messages SET pqStatus = :pqStatus
        WHERE id = :messageId AND identityHash = :identityHash
        """,
    )
    suspend fun updatePqStatus(
        messageId: String,
        identityHash: String,
        pqStatus: String?,
    )

    @Query(
        """
        UPDATE messages
        SET fieldsJson = :fieldsJson
        WHERE id = :messageId AND identityHash = :identityHash
        """,
    )
    suspend fun updateMessageFieldsJson(
        messageId: String,
        identityHash: String,
        fieldsJson: String?,
    )

    @Query(
        """
        UPDATE messages
        SET reactionsJson = :reactionsJson
        WHERE id = :messageId AND identityHash = :identityHash
        """,
    )
    suspend fun updateMessageReactionsJson(
        messageId: String,
        identityHash: String,
        reactionsJson: String?,
    )

    // Paging3 method for infinite scroll

    /**
     * Get messages for conversation with pagination support.
     * Returns messages in DESC order (newest first) for efficient pagination.
     * UI displays with reverseLayout to show newest at bottom.
     * Sorts by receivedAt (local clock) to handle sender clock skew.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversationHash = :peerHash AND identityHash = :identityHash
        ORDER BY COALESCE(receivedAt, timestamp) DESC
        """,
    )
    fun getMessagesForConversationPaged(
        peerHash: String,
        identityHash: String,
    ): PagingSource<Int, MessageEntity>

    /**
     * Get messages sorted by sender's timestamp (for "sort by sent time" preference).
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversationHash = :peerHash AND identityHash = :identityHash
        ORDER BY timestamp DESC
        """,
    )
    fun getMessagesForConversationPagedBySentTime(
        peerHash: String,
        identityHash: String,
    ): PagingSource<Int, MessageEntity>

    /**
     * Get IDs of received (not from me) messages for an identity since a cutoff time.
     * Used to pre-seed duplicate notification prevention cache at startup.
     * Bounded to recent messages to avoid unbounded memory growth.
     *
     * Rows still awaiting an unseal are excluded ([unopenedStatus]). Those are
     * unfinished work, not messages already handled: the service process persists
     * a sealed message as ciphertext because it holds no key material, and the app
     * process has to get another chance at opening it when the stream replays.
     * Seeding them here would freeze them as blank messages forever.
     */
    @Query(
        """
        SELECT id FROM messages
        WHERE identityHash = :identityHash AND isFromMe = 0 AND timestamp >= :since
          AND (pqStatus IS NULL OR pqStatus != :unopenedStatus)
        """,
    )
    suspend fun getReceivedMessageIds(
        identityHash: String,
        since: Long,
        unopenedStatus: String,
    ): List<String>

    /**
     * Get all messages for an identity (sync, for export).
     */
    @Query("SELECT * FROM messages WHERE identityHash = :identityHash ORDER BY COALESCE(receivedAt, timestamp) ASC")
    suspend fun getAllMessagesForIdentity(identityHash: String): List<MessageEntity>

    /**
     * Bulk insert messages (for import).
     * Uses REPLACE to update existing messages.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessages(messages: List<MessageEntity>)

    /**
     * Bulk insert messages for migration, ignoring duplicates.
     * Uses IGNORE to preserve existing messages (prevents LXMF replay from overwriting
     * imported message timestamps and status).
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessagesIgnoreDuplicates(messages: List<MessageEntity>)

    /**
     * Delete a message by ID.
     * Used when updating message ID (primary key cannot be updated directly).
     */
    @Query("DELETE FROM messages WHERE id = :messageId AND identityHash = :identityHash")
    suspend fun deleteMessageById(
        messageId: String,
        identityHash: String,
    )

    /**
     * Get lightweight reply preview data for a message.
     * Returns minimal data needed to display a reply preview (sender, content preview, attachment info).
     * Used when displaying a message that is replying to another message.
     */
    @Query(
        """
        SELECT id, content, isFromMe, fieldsJson, conversationHash
        FROM messages
        WHERE id = :messageId AND identityHash = :identityHash
        LIMIT 1
        """,
    )
    suspend fun getReplyPreviewData(
        messageId: String,
        identityHash: String,
    ): ReplyPreviewEntity?

    /**
     * Find pending file notification messages in a conversation.
     * These are lightweight system messages sent when a file falls back to propagation,
     * notifying the recipient that a file is coming via relay.
     *
     * Returns messages where fieldsJson contains "pending_file_notification" and
     * does NOT contain "superseded":true (not yet dismissed).
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversationHash = :peerHash
        AND identityHash = :identityHash
        AND fieldsJson LIKE '%pending_file_notification%'
        AND fieldsJson NOT LIKE '%"superseded":true%'
        ORDER BY timestamp DESC
        """,
    )
    suspend fun findPendingFileNotifications(
        peerHash: String,
        identityHash: String,
    ): List<MessageEntity>
}

/**
 * Lightweight entity for reply preview data.
 * Contains only the fields needed to display a reply preview, avoiding
 * loading full message data with large attachment payloads.
 */
data class ReplyPreviewEntity(
    val id: String,
    val content: String,
    val isFromMe: Boolean,
    val fieldsJson: String?,
    val conversationHash: String,
)

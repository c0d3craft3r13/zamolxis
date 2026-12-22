package network.zamolxis.app.data.repository

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import network.zamolxis.app.data.db.ZamolxisDatabase
import network.zamolxis.app.data.db.dao.MessageDao
import network.zamolxis.app.data.db.entity.ConversationEntity
import network.zamolxis.app.data.db.entity.LocalIdentityEntity
import network.zamolxis.app.data.db.entity.MessageEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Behaviour of the single writer for delivery statuses, against a real database.
 *
 * A mock would prove nothing here: what makes this class safe against two processes
 * writing the same row is the SQL condition in `compareAndSetStatus`, so the tests
 * exercise it through Room.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DeliveryStatusWriterTest {
    private lateinit var database: ZamolxisDatabase
    private lateinit var messageDao: MessageDao
    private lateinit var writer: DeliveryStatusWriter

    private companion object {
        const val IDENTITY_HASH = "identity_hash_12345678901234567"
        const val OTHER_IDENTITY_HASH = "identity_hash_98765432109876543"
        const val PEER_HASH = "peer_hash_123456789012345678901"
        const val HASH = "message_hash_0123456789abcdef01"
    }

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database =
            Room
                .inMemoryDatabaseBuilder(context, ZamolxisDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        messageDao = database.messageDao()
        writer = DeliveryStatusWriter(messageDao)
        runTest {
            database.localIdentityDao().insert(identity(IDENTITY_HASH, active = true))
            database.localIdentityDao().insert(identity(OTHER_IDENTITY_HASH, active = false))
            database.conversationDao().insertConversation(conversation(IDENTITY_HASH))
            database.conversationDao().insertConversation(conversation(OTHER_IDENTITY_HASH))
        }
    }

    @After
    fun teardown() {
        database.close()
    }

    @Test
    fun `an allowed transition is written`() =
        runTest {
            messageDao.insertMessage(message(status = "sent"))

            val outcome = writer.record(HASH, "delivered")

            assertEquals(DeliveryStatusWriter.Outcome.APPLIED, outcome)
            assertEquals("delivered", stored()?.status)
        }

    @Test
    fun `a refused transition leaves the row alone`() =
        runTest {
            messageDao.insertMessage(message(status = "delivered"))

            val outcome = writer.record(HASH, "failed")

            assertEquals(DeliveryStatusWriter.Outcome.REFUSED, outcome)
            assertEquals("delivered", stored()?.status)
        }

    @Test
    fun `the same status is reported as unchanged`() =
        runTest {
            messageDao.insertMessage(message(status = "delivered"))

            assertEquals(DeliveryStatusWriter.Outcome.UNCHANGED, writer.record(HASH, "delivered"))
            assertEquals("delivered", stored()?.status)
        }

    @Test
    fun `an unknown hash writes nothing`() =
        runTest {
            assertEquals(
                DeliveryStatusWriter.Outcome.UNKNOWN_MESSAGE,
                writer.record("no_such_message_hash_000000000", "delivered"),
            )
        }

    @Test
    fun `a propagation retry also records how the message travels`() =
        runTest {
            messageDao.insertMessage(
                message(status = "sent", deliveryMethod = "direct", errorMessage = "earlier failure"),
            )

            assertEquals(
                DeliveryStatusWriter.Outcome.APPLIED,
                writer.record(HASH, "retrying_propagated"),
            )

            val row = stored()
            assertEquals("retrying_propagated", row?.status)
            assertEquals("propagated", row?.deliveryMethod)
            assertNull("a retry starts clean, the old error must not linger", row?.errorMessage)
        }

    @Test
    fun `a retry interrupted after the status still gets its delivery method`() =
        runTest {
            // The row a writer leaves behind when it stops between the two writes:
            // the status already moved, the method and error did not. Re-applying the
            // same status has to finish the job rather than report nothing to do.
            messageDao.insertMessage(
                message(
                    status = "retrying_propagated",
                    deliveryMethod = "direct",
                    errorMessage = "earlier failure",
                ),
            )

            assertEquals(
                DeliveryStatusWriter.Outcome.UNCHANGED,
                writer.record(HASH, "retrying_propagated"),
            )

            val row = stored()
            assertEquals("propagated", row?.deliveryMethod)
            assertNull(row?.errorMessage)
        }

    @Test
    fun `an incoming message with the same hash is never touched`() =
        runTest {
            // The hash is the message's, not the row's: an inbound message can carry
            // the same one. Only what this device sent has a delivery status.
            messageDao.insertMessage(message(status = "sent", isFromMe = false))

            assertEquals(
                DeliveryStatusWriter.Outcome.UNKNOWN_MESSAGE,
                writer.record(HASH, "delivered"),
            )
            assertEquals("sent", stored()?.status)
        }

    @Test
    fun `a message of an inactive identity is still written`() =
        runTest {
            // The event can arrive after the user switched identity. Writing under the
            // active identity instead of the message's own would miss the row.
            messageDao.insertMessage(
                message(status = "sent", identityHash = OTHER_IDENTITY_HASH),
            )

            assertEquals(DeliveryStatusWriter.Outcome.APPLIED, writer.record(HASH, "delivered"))
            assertEquals(
                "delivered",
                messageDao.getMessageById(HASH, OTHER_IDENTITY_HASH)?.status,
            )
        }

    @Test
    fun `compareAndSetStatus refuses a stale expectation`() =
        runTest {
            // What protects the row when the other process writes between this one's
            // read and its write: the UPDATE matches on the status that was judged.
            messageDao.insertMessage(message(status = "delivered"))

            val moved =
                messageDao.compareAndSetStatus(
                    messageId = HASH,
                    identityHash = IDENTITY_HASH,
                    expected = "sent",
                    next = "failed",
                )

            assertEquals(0, moved)
            assertEquals("delivered", stored()?.status)
        }

    private suspend fun stored(identityHash: String = IDENTITY_HASH) = messageDao.getMessageById(HASH, identityHash)

    private fun identity(
        hash: String,
        active: Boolean,
    ) = LocalIdentityEntity(
        identityHash = hash,
        displayName = "Identity $hash",
        destinationHash = "dest_$hash",
        filePath = "/test/$hash.key",
        keyData = null,
        createdTimestamp = 1_000L,
        lastUsedTimestamp = 1_000L,
        isActive = active,
    )

    private fun conversation(identityHash: String) =
        ConversationEntity(
            peerHash = PEER_HASH,
            identityHash = identityHash,
            peerName = "Test Peer",
            lastMessage = "Hello",
            lastMessageTimestamp = 1_000L,
            unreadCount = 0,
        )

    private fun message(
        status: String,
        isFromMe: Boolean = true,
        identityHash: String = IDENTITY_HASH,
        deliveryMethod: String? = null,
        errorMessage: String? = null,
    ) = MessageEntity(
        id = HASH,
        conversationHash = PEER_HASH,
        identityHash = identityHash,
        content = "Test message content",
        timestamp = 1_000L,
        isFromMe = isFromMe,
        status = status,
        isRead = false,
        deliveryMethod = deliveryMethod,
        errorMessage = errorMessage,
    )
}

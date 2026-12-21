package network.zamolxis.app.service

import io.mockk.Runs
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import network.zamolxis.app.data.db.dao.PeerIconDao
import network.zamolxis.app.data.model.PqProtection
import network.zamolxis.app.data.repository.AnnounceRepository
import network.zamolxis.app.data.repository.ContactRepository
import network.zamolxis.app.data.repository.ConversationRepository
import network.zamolxis.app.data.repository.IdentityRepository
import network.zamolxis.app.data.repository.Message
import network.zamolxis.app.data.repository.PqKeyRepository
import network.zamolxis.app.notifications.NotificationHelper
import network.zamolxis.app.rns.api.RnsCore
import network.zamolxis.app.rns.api.RnsLxmf
import network.zamolxis.app.rns.api.model.AnnounceEvent
import network.zamolxis.app.rns.api.model.Identity
import network.zamolxis.app.rns.api.model.ReceivedMessage
import network.zamolxis.app.rns.api.model.SenderVerification
import network.zamolxis.app.service.group.GroupChatManager
import network.zamolxis.app.service.pq.PqMessageSealer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Covers both service-persisted messages and the collector's fallback writes. */
class MessageCollectorTest {
    private val rnsCore = mockk<RnsCore>()
    private val rnsLxmf = mockk<RnsLxmf>()
    private val conversationRepository = mockk<ConversationRepository>()
    private val announceRepository = mockk<AnnounceRepository>()
    private val contactRepository = mockk<ContactRepository>()
    private val identityRepository = mockk<IdentityRepository>()
    private val notificationHelper = mockk<NotificationHelper>()
    private val peerIconDao = mockk<PeerIconDao>()
    private val pqMessageSealer = mockk<PqMessageSealer>()
    private val pqKeyRepository = mockk<PqKeyRepository>()
    private val groupChatManager = mockk<GroupChatManager>()
    private lateinit var messageCollector: MessageCollector

    private val messages = TestStream<ReceivedMessage>()
    private val announces = TestStream<AnnounceEvent>()
    private val testSourceHash = ByteArray(16) { it.toByte() }
    private val testDestHash = ByteArray(16) { (it + 16).toByte() }
    private val testSourceHashHex = testSourceHash.joinToString("") { "%02x".format(it) }
    private val savedMessages = mutableListOf<Message>()
    private val savedAnnounces = mutableListOf<String>()
    private val notifiedSenders = mutableListOf<String>()
    private val notifiedAnnounces = mutableListOf<String>()
    private val restoredIdentities = mutableListOf<Pair<String, ByteArray>>()

    @Before
    fun setup() {
        every { rnsLxmf.observeMessages() } returns messages.flow
        every { rnsCore.observeAnnounces() } returns announces.flow
        coEvery { groupChatManager.handleIncoming(any(), any(), any(), any()) } just Runs
        coEvery { pqKeyRepository.recordAnnouncedFingerprint(any(), any()) } just Runs
        coEvery { pqMessageSealer.processIncoming(any(), any(), any(), any(), any(), any()) } answers {
            PqMessageSealer.Incoming(content = arg(3), protection = PqProtection.NONE)
        }
        coEvery { notificationHelper.notifyMessageReceived(any(), any(), any(), any(), any()) } answers {
            notifiedSenders += firstArg<String>()
        }
        coEvery { notificationHelper.notifyAnnounceHeard(any(), any(), any(), any(), any()) } answers {
            notifiedAnnounces += firstArg<String>()
        }
        coEvery { peerIconDao.getIcon(any()) } returns null
        coEvery { conversationRepository.getPeerPublicKey(any()) } returns null
        coEvery { conversationRepository.updatePeerPublicKey(any(), any()) } just Runs
        coEvery { conversationRepository.saveMessage(any(), any(), any(), any()) } answers {
            savedMessages += arg<Message>(2)
        }
        coEvery { conversationRepository.getConversation(any()) } returns null
        coEvery { conversationRepository.updatePeerName(any(), any()) } just Runs
        coEvery { conversationRepository.getMessageById(any()) } returns null
        coEvery { conversationRepository.getReceivedMessageIds(since = any()) } returns emptyList()
        coEvery { announceRepository.getAnnounce(any()) } returns null
        coEvery {
            announceRepository.saveAnnounce(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers { savedAnnounces += firstArg<String>() }
        coEvery { contactRepository.getContact(any()) } returns null
        coEvery { rnsCore.restorePeerIdentities(any()) } answers {
            restoredIdentities += firstArg<List<Pair<String, ByteArray>>>()
            Result.success(1)
        }
        coEvery { identityRepository.getActiveIdentitySync() } returns
            mockk {
                every { destinationHash } returns testDestHash.joinToString("") { "%02x".format(it) }
                every { identityHash } returns "test-identity"
            }

        messageCollector =
            MessageCollector(
                rnsCore = rnsCore,
                rnsLxmf = rnsLxmf,
                conversationRepository = conversationRepository,
                announceRepository = announceRepository,
                contactRepository = contactRepository,
                identityRepository = identityRepository,
                notificationHelper = notificationHelper,
                peerIconDao = peerIconDao,
                pqMessageSealer = pqMessageSealer,
                pqKeyRepository = pqKeyRepository,
                groupChatManager = groupChatManager,
            )
    }

    @After
    fun tearDown() {
        messageCollector.stopCollecting()
        clearAllMocks()
    }

    // ========== Lifecycle Tests ==========

    @Test
    fun `stopCollecting prevents message writes and notifications`() =
        runBlocking {
            startAndDeliver(incoming("before_stop"))
            stop()
            messages.events.emit(incoming("after_stop"))

            assertEquals(listOf("before_stop"), savedMessages.map { it.id })
            assertEquals(listOf(testSourceHashHex), notifiedSenders)
            assertEquals(1, messageCollector.messagesCollected.value)
        }

    @Test
    fun `stopCollecting prevents announce writes and notifications`() =
        runBlocking {
            start()
            announces.deliver(announce())
            stop()
            announces.events.emit(announce().copy(destinationHash = testDestHash))

            assertEquals(listOf(testSourceHashHex), savedAnnounces)
            assertEquals(listOf(testSourceHashHex), notifiedAnnounces)
            coVerify(exactly = 1) { conversationRepository.updatePeerName(any(), any()) }
            coVerify(exactly = 1) { conversationRepository.updatePeerPublicKey(any(), any()) }
        }

    @Test
    fun `stopCollecting before start is safe`() {
        messageCollector.stopCollecting()

        assertEquals(0, messages.events.subscriptionCount.value)
        assertEquals(0, announces.events.subscriptionCount.value)
    }

    @Test
    fun `stopCollecting twice is safe`() =
        runBlocking {
            start()
            messageCollector.stopCollecting()
            stop()
            assertEquals(0, messages.events.subscriptionCount.value)
            assertEquals(0, announces.events.subscriptionCount.value)
        }

    @Test
    fun `startCollecting after stop accepts new messages`() =
        runBlocking {
            start()
            stop()
            startAndDeliver(incoming("after_restart"))
            assertEquals("after_restart", savedMessages.single().id)
            assertEquals(listOf(testSourceHashHex), notifiedSenders)
        }

    @Test
    fun `stopCollecting clears populated caches only after both collectors finish`() =
        runBlocking {
            val message = incoming("replay_after_stop")
            stopWithPendingCollector(
                beforeStop = {
                    announces.deliver(announce())
                    messages.deliver(message)
                    assertTrue(messageCollector.getStats().endsWith("Known peers: 1"))
                },
                whileStopping = {
                    assertTrue(messageCollector.getStats().endsWith("Known peers: 1"))
                },
            )

            assertTrue(messageCollector.getStats().endsWith("Known peers: 0"))
            startAndDeliver(message)
            assertEquals(listOf(message.messageHash, message.messageHash), savedMessages.map { it.id })
        }

    @Test
    fun `late completion of the old generation preserves new message deduplication`() =
        runBlocking {
            val previous = incoming("old_generation")
            val message = incoming("new_generation")
            val expectedIds = listOf(previous.messageHash, message.messageHash)
            stopWithPendingCollector(beforeStop = { messages.deliver(previous) }) {
                // Until the old job finishes, even its last message must still be deduplicated.
                startAndDeliver(previous)
                messages.deliver(message)
                assertEquals(expectedIds, savedMessages.map { it.id })
            }

            messages.deliver(message)
            assertEquals(2, messageCollector.messagesCollected.value)
            assertEquals(expectedIds, savedMessages.map { it.id })
            assertEquals(listOf(testSourceHashHex, testSourceHashHex), notifiedSenders)
            coVerify(exactly = 1) { conversationRepository.getMessageById(message.messageHash) }
        }

    @Test
    fun `startCollecting is idempotent`() =
        runBlocking {
            start()
            messageCollector.startCollecting()
            assertEquals(1, messages.events.subscriptionCount.value)
            assertEquals(1, announces.events.subscriptionCount.value)
        }

    // ========== Persistence and de-duplication ==========

    @Test
    fun `processMessage shows notification for broadcast message`() =
        runBlocking {
            startAndDeliver(receivedMessage("persisted_message", SenderVerification.SOURCE_UNKNOWN))
            assertEquals(listOf(testSourceHashHex), notifiedSenders)
            assertTrue(savedMessages.isEmpty())
        }

    @Test
    fun `a row the service could not open is completed rather than treated as a duplicate`() =
        runBlocking {
            val sealedMessage = incoming("sealed_message", "").copy(fieldsJson = """{"81": "deadbeef"}""")
            coEvery { conversationRepository.getMessageById("sealed_message") } returns
                mockk {
                    every { isRead } returns false
                    every { content } returns ""
                    every { pqStatus } returns "UNOPENED"
                }
            coEvery { pqMessageSealer.processIncoming(any(), any(), any(), any(), any(), any()) } returns
                PqMessageSealer.Incoming(content = "opened at last", protection = PqProtection.SEALED)

            startAndDeliver(sealedMessage)
            coVerify { conversationRepository.saveMessage(testSourceHashHex, any(), any(), any()) }
            assertEquals("opened at last", savedMessages.single().content)
        }

    @Test
    fun `processMessage skips in-memory duplicate`() =
        runBlocking {
            val message = incoming("duplicate_message")
            startAndDeliver(message)
            assertEquals(listOf(testSourceHashHex), notifiedSenders)

            messages.deliver(message)
            assertEquals(listOf(testSourceHashHex), notifiedSenders)
            assertEquals(1, savedMessages.size)
        }

    @Test
    fun `pre-seeded message IDs prevent duplicate notifications on restart`() =
        runBlocking {
            coEvery { conversationRepository.getReceivedMessageIds(since = any()) } returns listOf("already_notified_msg")
            startAndDeliver(incoming("already_notified_msg"))
            assertEquals(0, messageCollector.messagesCollected.value)
            assertTrue(notifiedSenders.isEmpty())
        }

    // ========== Peer names and notifications ==========

    @Test
    fun `updatePeerName caches peer name`() {
        messageCollector.updatePeerName("test_peer_hash", "New Name")

        assertTrue(messageCollector.getStats().endsWith("Known peers: 1"))
        coVerify(timeout = 2000) { conversationRepository.updatePeerName("test_peer_hash", "New Name") }
    }

    @Test
    fun `updatePeerName ignores blank names`() {
        messageCollector.updatePeerName("test_peer_hash", "")

        assertTrue(messageCollector.getStats().endsWith("Known peers: 0"))
        coVerify(exactly = 0) { conversationRepository.updatePeerName(any(), any()) }
    }

    @Test
    fun `processMessage uses favorite status from announce for notification`() =
        runBlocking {
            coEvery { announceRepository.getAnnounce(testSourceHashHex) } returns mockk { every { isFavorite } returns true }
            startAndDeliver(incoming("favorite_msg"))
            assertEquals(listOf(testSourceHashHex), notifiedSenders)
            coVerify { notificationHelper.notifyMessageReceived(testSourceHashHex, any(), any(), true, any()) }
        }

    @Test
    fun `processMessage handles announce lookup failure gracefully for notifications`() =
        runBlocking {
            coEvery { announceRepository.getAnnounce(testSourceHashHex) } throws RuntimeException("DB error")
            startAndDeliver(incoming("announce_error_msg"))
            assertEquals(listOf(testSourceHashHex), notifiedSenders)
            coVerify { notificationHelper.notifyMessageReceived(testSourceHashHex, any(), any(), false, any()) }
        }

    @Test
    fun `processMessage uses cached peer name for notification`() =
        runBlocking {
            messageCollector.updatePeerName(testSourceHashHex, "Cached Peer Name")
            startAndDeliver(incoming("cached_name_msg"))
            assertEquals(listOf(testSourceHashHex), notifiedSenders)
            coVerify { notificationHelper.notifyMessageReceived(testSourceHashHex, "Cached Peer Name", any(), any(), any()) }
        }

    @Test
    fun `processMessage truncates long message preview for notification`() =
        runBlocking {
            startAndDeliver(incoming("long_content_msg", "A".repeat(200)))
            assertEquals(listOf(testSourceHashHex), notifiedSenders)
            coVerify { notificationHelper.notifyMessageReceived(testSourceHashHex, any(), "A".repeat(100), any(), any()) }
        }

    // ========== Sender attribution ==========

    @Test
    fun `an unverified message from a saved contact is refused`() =
        runBlocking {
            savedContact(publicKey = ByteArray(32) { it.toByte() })
            startAndDeliver(receivedMessage("unverified_from_contact", SenderVerification.SOURCE_UNKNOWN))
            assertEquals("nothing may reach the user under that contact's name", emptyList<String>(), notifiedSenders)
        }

    @Test
    fun `refusing an unverified contact message puts their key back into the stack`() =
        runBlocking {
            val key = ByteArray(32) { it.toByte() }
            savedContact(publicKey = key)
            startAndDeliver(receivedMessage("unverified_from_contact", SenderVerification.SOURCE_UNKNOWN))
            assertEquals(listOf(testSourceHashHex to key), restoredIdentities)
        }

    @Test
    fun `a verified message from a saved contact is delivered`() =
        runBlocking {
            savedContact(publicKey = ByteArray(32))
            startAndDeliver(receivedMessage("verified_from_contact", SenderVerification.VERIFIED))
            assertEquals(listOf(testSourceHashHex), notifiedSenders)
            assertTrue("a verified sender needs no repair", restoredIdentities.isEmpty())
        }

    @Test
    fun `an unverified message from someone we hold no key for is delivered`() =
        runBlocking {
            startAndDeliver(receivedMessage("unverified_stranger", SenderVerification.SOURCE_UNKNOWN))
            assertEquals(listOf(testSourceHashHex), notifiedSenders)
        }

    @Test
    fun `an unverified message from a contact we hold no key for is delivered`() =
        runBlocking {
            savedContact(publicKey = null)
            startAndDeliver(receivedMessage("unverified_keyless_contact", SenderVerification.SOURCE_UNKNOWN))
            assertEquals(listOf(testSourceHashHex), notifiedSenders)
        }

    @Test
    fun `a contact lookup failure lets the message through`() =
        runBlocking {
            coEvery { contactRepository.getContact(testSourceHashHex) } throws IllegalStateException("db gone")
            startAndDeliver(receivedMessage("unverified_db_down", SenderVerification.SOURCE_UNKNOWN))
            assertEquals(listOf(testSourceHashHex), notifiedSenders)
        }

    private fun savedContact(publicKey: ByteArray?) {
        coEvery { contactRepository.getContact(testSourceHashHex) } returns
            mockk { every { this@mockk.publicKey } returns publicKey }
    }

    private fun receivedMessage(
        hash: String,
        verification: SenderVerification,
    ): ReceivedMessage {
        // This sender's message was already stored by the service.
        coEvery { conversationRepository.getMessageById(hash) } returns
            mockk {
                every { isRead } returns false
                every { pqStatus } returns null
                every { content } returns "hello"
            }
        return incoming(hash).copy(senderVerification = verification)
    }

    private fun incoming(
        hash: String,
        content: String = "hello",
    ) = ReceivedMessage(hash, content, testSourceHash, testDestHash, System.currentTimeMillis())

    private fun announce() =
        AnnounceEvent(
            destinationHash = testSourceHash,
            identity = Identity(testSourceHash, ByteArray(64), null),
            appData = null,
            hops = 1,
            timestamp = System.currentTimeMillis(),
            displayName = "Alice",
        )

    private suspend fun startAndDeliver(message: ReceivedMessage) {
        start()
        messages.deliver(message)
    }

    private suspend fun start() {
        messageCollector.startCollecting()
        awaitSubscriptions(1)
    }

    private suspend fun stop() {
        messageCollector.stopCollecting()
        awaitSubscriptions(0)
    }

    private suspend fun awaitSubscriptions(count: Int) {
        withTimeout(5000) {
            messages.events.subscriptionCount.first { it == count }
            announces.events.subscriptionCount.first { it == count }
        }
    }

    // Hold the real announce coroutine in cancellation cleanup, after it has unsubscribed.
    // Register the completion signal after stop's cache callback and before allowing it to run.
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun stopWithPendingCollector(
        beforeStop: suspend () -> Unit = {},
        whileStopping: suspend () -> Unit,
    ) {
        val parent = CompletableDeferred<Job>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val delayedAnnounces =
            announces.flow
                .onStart { parent.complete(checkNotNull(currentCoroutineContext().job.parent)) }
                .onCompletion { withContext(NonCancellable) { release.await() } }
        every { rnsCore.observeAnnounces() } returns delayedAnnounces andThen announces.flow

        try {
            start()
            beforeStop()
            stop()
            val retiring = withTimeout(5000) { parent.await() }
            assertTrue(retiring.isCancelled && !retiring.isCompleted)
            retiring.invokeOnCompletion { finished.complete(Unit) }
            whileStopping()
        } finally {
            release.complete(Unit)
        }
        withTimeout(5000) { finished.await() }
    }

    private class TestStream<T> {
        val events = MutableSharedFlow<T>()
        private val handled = Channel<Unit>(capacity = 1)

        // SharedFlow.emit alone only guarantees receipt. Acknowledge after the collector returns,
        // including early returns for duplicates and refused messages.
        val flow =
            events.transform<T, T> {
                emit(it)
                handled.send(Unit)
            }

        suspend fun deliver(event: T) {
            withTimeout(5000) {
                events.emit(event)
                handled.receive()
            }
        }
    }
}

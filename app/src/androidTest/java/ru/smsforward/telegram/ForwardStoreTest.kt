package ru.smsforward.telegram

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import ru.smsforward.webproxy.ProxyInput

class ForwardStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val database = "forward-instrumentation.db"
    private lateinit var store: ForwardStore
    private val incoming = IncomingSms("Дача", "Температура +8 °C", 100)

    @Before fun setUp() {
        context.deleteDatabase(database)
        store = ForwardStore(context, database)
        store.reset()
        store.update(Config(token = "123:abcdefghijklmnopqrstuvwxyz", recipient = Recipient(5_000_000_000L, "Test")))
        store.update(store.config().copy(confirmed = true, enabled = true, all = true))
    }

    @After fun tearDown() {
        store.reset()
        store.close()
        context.deleteDatabase(database)
    }

    @Test fun deduplicatesAcrossOpenAndRetainsConfirmedPart() {
        val received = System.currentTimeMillis()
        assertTrue(enqueue(incoming, received))
        assertFalse(enqueue(incoming, received))
        val first = requireNotNull(store.first())
        store.delivered(first, complete = false)
        store.close()
        store = ForwardStore(context, database)
        assertEquals(1, store.first()?.part)
        assertFalse(enqueue(incoming, received + 1))
        assertTrue(enqueue(incoming.copy(timestamp = 101), received + 1))
        assertEquals(2L, store.status().pending)
    }

    @Test fun changingDestinationAtomicallyPurgesQueueAndConfirmation() {
        assertTrue(enqueue(incoming, System.currentTimeMillis()))
        val before = store.config()
        store.update(before.copy(recipient = Recipient(7L, "New")))
        val after = store.config()
        assertEquals(7L, after.recipient?.id)
        assertTrue(after.version > before.version)
        assertFalse(after.enabled)
        assertFalse(after.confirmed)
        assertEquals(0L, store.status().pending)
    }

    @Test fun webProxySurvivesReopeningAndIsClearedWhenTheBotChanges() {
        val before = store.config()
        assertFalse(before.useWebProxy)
        val input = ProxyInput.parse("example.org/carrier", "0123456789abcdef0123456789abcdef")
        val proxy = WebProxy.create(input, 123, "0123456789abcdef0123456789abcdef", null)
        assertTrue(enqueue(incoming, System.currentTimeMillis()))
        store.update(before.copy(webProxy = proxy, useWebProxy = true))
        store.close()
        store = ForwardStore(context, database)

        val configured = store.config()
        assertEquals(proxy, configured.webProxy)
        assertTrue(configured.useWebProxy)
        assertTrue(configured.enabled)
        assertEquals(before.recipient, configured.recipient)
        assertEquals(1L, store.status().pending)

        store.update(configured.copy(token = "456:abcdefghijklmnopqrstuvwxyz"))
        assertNull(store.config().webProxy)
        assertFalse(store.config().useWebProxy)
        assertEquals(0L, store.status().pending)
    }

    @Test fun prunesAtRetentionBoundaryAndPreservesOrder() {
        val now = System.currentTimeMillis()
        assertTrue(enqueue(incoming, now))
        assertTrue(enqueue(incoming.copy(timestamp = 101), now + 1))
        store.trimExpired(now + SmsRules.RETENTION)
        assertEquals(1L, store.status().pending)
        assertEquals(now + 1, store.first()?.received)
        assertEquals(1L, store.status().losses[Failure.EXPIRED])
    }

    @Test fun filterChangeDropsRowsNoLongerAllowed() {
        assertTrue(enqueue(incoming, System.currentTimeMillis()))
        store.update(store.config().copy(all = false, allowed = setOf("service")), filter = true)
        assertEquals(0L, store.status().pending)
    }

    @Test fun bindingSurvivesReopeningAndDoesNotCarryOverToAnotherBot() {
        val link = LinkChallenge("test-nonce", System.currentTimeMillis())
        val previous = store.config()
        store.update(previous.copy(recipient = null, link = link))
        store.close()
        store = ForwardStore(context, database)
        assertEquals(link, store.config().link)
        assertFalse(store.config().enabled)

        store.update(store.config().copy(recipient = previous.recipient))
        assertNull(store.config().link)
        store.update(store.config().copy(verificationPhrase = "Test-123456"))
        store.close()
        store = ForwardStore(context, database)
        assertEquals("Test-123456", store.config().verificationPhrase)
        assertFalse(store.config().confirmed)

        store.update(store.config().copy(token = "456:abcdefghijklmnopqrstuvwxyz"))
        assertNull(store.config().verificationPhrase)
        assertNull(store.config().link)
    }

    @Test fun changingContentRechecksPendingMessagesAndSurvivesReopening() {
        val now = System.currentTimeMillis()
        val code = incoming.copy(body = "Ваш код входа: 123456", timestamp = 101)
        assertEquals(SmsContent.ORDINARY, store.config().smsContent)
        store.update(store.config().copy(smsContent = SmsContent.ALL), filter = true)
        assertTrue(enqueue(incoming, now))
        assertTrue(enqueue(code, now + 1))
        store.update(store.config().copy(smsContent = SmsContent.CODES), filter = true)
        store.close()
        store = ForwardStore(context, database)
        assertEquals(SmsContent.CODES, store.config().smsContent)
        assertEquals(1L, store.status().pending)
        assertEquals(code.body, store.first()?.body)
    }

    @Test fun incompleteWebProxyDraftSurvivesReopeningAndFollowsOnlyTheSameBinding() {
        val before = store.config()
        val draft = WebProxyDraft("https://t.me/webproxy?server=example.org", "123", "partial")
        store.saveWebProxyDraft(before, draft)
        store.close()
        store = ForwardStore(context, database)

        val restored = requireNotNull(store.webProxyDraft())
        assertEquals(draft.address, restored.address)
        assertEquals(draft.apiId, restored.apiId)
        assertEquals(draft.apiHash, restored.apiHash)
        assertNull(store.config().webProxy)
        assertFalse(store.config().useWebProxy)

        store.clearWebProxyDraft()
        assertNull(store.webProxyDraft())
        store.saveWebProxyDraft(before, draft)
        store.update(before.copy(recipient = Recipient(7L, "New")))
        store.saveWebProxyDraft(before, draft)
        assertNull(store.webProxyDraft())
    }

    @Test fun legacyProxyDraftConvertsTheAddressAndSecretIntoOneLink() {
        val secret = "01".repeat(16)
        val previous = WebProxy.create(ProxyInput.parse("example.org/relay", secret), 123, "ab".repeat(16), null)
        val oldDraft = JSONObject().put("address", "example.org/test").put("secret", secret)
            .put("apiId", "123").put("apiHash", "")
        val draft = WebProxyDraft.fromJson(oldDraft, previous)
        val parsed = ProxyInput.parseLink(draft.address)
        assertEquals("example.org", parsed.host)
        assertEquals("test", parsed.path)
        assertEquals(secret, parsed.secret)
        assertEquals(previous.apiHash, draft.apiHash)
        assertFalse(draft.json().has("secret"))
    }

    @Test fun recentSendersAreUniqueAndAnExclusionRemovesQueuedMessages() {
        val received = System.currentTimeMillis()
        repeat(11) { store.rememberSender("Bank$it", received + it) }
        store.rememberSender("BANK1", received + 12)
        val recent = store.recentSenders()
        assertEquals(10, recent.size)
        assertEquals("BANK1", recent.first().name)
        assertFalse(recent.any { it.name == "Bank0" || it.name == "Bank1" })
        assertTrue(enqueue(incoming, received))
        store.update(store.config().copy(excluded = setOf("дача")), filter = true)
        assertNull(store.first())
        assertEquals(setOf("дача"), store.config().excluded)
    }

    @Test fun autoCleanupStartsAt24HoursAndManualCleanupRespects48Hours() {
        val now = System.currentTimeMillis()
        val day = SmsRules.RETENTION
        store.recordSent(SentReceipt(1, now - day), true)
        store.recordSent(SentReceipt(2, now - day + 1), true)
        store.recordSent(SentReceipt(3, now - 2 * day), true)
        store.recordSent(SentReceipt(4, now - 1000), false)
        assertEquals(listOf(1L), store.dueCleanup(now))
        assertEquals(3, store.requestCleanup(now))
        assertEquals(listOf(1L, 2L, 4L), store.dueCleanup(now))
        store.close()
        store = ForwardStore(context, database)
        assertEquals(listOf(1L, 2L, 4L), store.dueCleanup(now))
        store.finishCleanup(listOf(1L, 2L, 4L))
        assertNull(store.nextCleanup())
    }

    @Test fun repeatedManualCleanupCannotBypassServerPauseEvenWithNewMessages() {
        val now = System.currentTimeMillis()
        store.recordSent(SentReceipt(1, now), false)
        assertEquals(1, store.requestCleanup(now))
        assertEquals(listOf(1L), store.dueCleanup(now))
        assertTrue(store.reserveCleanup(now))
        assertFalse(store.reserveCleanup(now + 1000))
        val retryAt = now + 60_000
        store.finishCleanup(listOf(1L), retryAt, Failure.DELETE_FAILED)
        store.close()
        store = ForwardStore(context, database)

        assertEquals(0, store.requestCleanup(now + 1000))
        store.recordSent(SentReceipt(2, now + 2000), false)
        assertEquals(1, store.requestCleanup(now + 2000))
        assertEquals(retryAt, store.nextCleanup())
        assertTrue(store.dueCleanup(retryAt - 1).isEmpty())
        assertEquals(listOf(1L, 2L), store.dueCleanup(retryAt))
    }

    private fun enqueue(sms: IncomingSms, received: Long): Boolean {
        val raw = SmsRules.fingerprintInput(sms, 1, 0, listOf(byteArrayOf(1, 2)))
        return store.enqueue(sms, received, 0, raw)
    }
}

package ru.smsforward.telegram

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue

class TelegramTest {
    private val token = "123:abcdefghijklmnopqrstuvwxyz"
    private val recipient = Recipient(5_000_000_000L, "Test")
    private val success = """{"ok":true,"result":{"message_id":123,"chat":{"id":5000000000}}}"""

    @Test fun successfulRequestRequiresExpectedChat() {
        server(200, success) { api, requests ->
            api.send(token, recipient.id, "Температура +8 °C\n🚀", {}, {})
            val request = requests.remove()
            assertEquals(recipient.id, request.getLong("chat_id"))
            assertEquals("Температура +8 °C\n🚀", request.getString("text"))
            assertFalse(request.has("parse_mode"))
            assertTrue(request.getJSONObject("link_preview_options").getBoolean("is_disabled"))
        }
        error(200, success.replace("5000000000", "7"), Failure.WRONG_CHAT)
        error(200, success.replace("123", "0"), Failure.UNCERTAIN)
    }

    @Test fun classifiesApiFailures() {
        error(200, """{"ok":false}""", Failure.RESPONSE)
        error(400, """{"ok":false,"description":"Bad Request: chat not found"}""", Failure.CHAT)
        error(400, """{"ok":false,"description":"Bad Request: message is too long"}""", Failure.MESSAGE)
        error(401, "{}", Failure.AUTH)
        error(403, "{}", Failure.AUTH)
        error(429, """{"ok":false,"parameters":{"retry_after":73}}""", Failure.RATE, 73)
        error(503, "{}", Failure.NETWORK)
    }

    @Test fun timeoutAfterTransmissionIsUncertain() {
        server(200, success, pause = 500) { api, requests ->
            val error = assertThrows(TelegramException::class.java) {
                api.send(token, recipient.id, "пример", {}, {})
            }
            assertEquals(Failure.UNCERTAIN, error.failure)
            assertEquals("пример", requests.remove().getString("text"))
        }
    }

    @Test fun resumesAtSecondUnconfirmedPart() {
        val parts = listOf("первая", "вторая")
        val config = Config(token = token, recipient = recipient)
        var index = 0
        var complete = false
        val confirmed: (Boolean, SentReceipt) -> Unit = { finished, receipt ->
            assertEquals(123L, receipt.id)
            index++
            complete = finished
        }
        server(200, success) { api, requests ->
            api.sendPart(config, parts, index, {}, {}, confirmed)
            assertEquals("первая", requests.remove().getString("text"))
        }
        server(503, "{}") { api, requests ->
            assertThrows(TelegramException::class.java) { api.sendPart(config, parts, index, {}, {}, confirmed) }
            assertEquals("вторая", requests.remove().getString("text"))
            assertEquals(1, index)
            assertFalse(complete)
        }
        server(200, success) { api, requests ->
            api.sendPart(config, parts, index, {}, {}, confirmed)
            assertEquals("вторая", requests.remove().getString("text"))
            assertEquals(2, index)
            assertTrue(complete)
        }
    }

    @Test fun deletesOnlyTheProvidedIdsInTheConfirmedChat() {
        server(200, """{"ok":true,"result":true}""", method = "deleteMessages") { api, requests ->
            api.deleteMessages(token, recipient.id, listOf(12, 34), {}, {})
            val request = requests.remove()
            assertEquals(recipient.id, request.getLong("chat_id"))
            assertEquals("[12,34]", request.getJSONArray("message_ids").toString())
        }
    }

    @Test fun verifiesPrivateStartAndRejectsForeignOrStaleUpdates() {
        fun update(command: String = "/start ABC", sender: Long = recipient.id, type: String = "private", date: Long = 110): JSONObject =
            JSONObject("""{"message":{"date":$date,"text":"$command","chat":{"id":${recipient.id},"type":"$type"},"from":{"id":$sender,"first_name":"Test"}}}""")
        fun match(update: JSONObject, now: Long = 120_000L) = Telegram.matchStart(update, "ABC", 100_000, 400_000, now)
        assertEquals(recipient, match(update()))
        assertNull(match(update(sender = 1234)))
        assertNull(match(update(command = "/start wrong")))
        assertNull(match(update(type = "group")))
        assertNull(match(update(date = 99)))
        assertNull(match(update(), 400_000))
    }

    @Test fun deepLinkExpiresExactlyFiveMinutesAfterCreation() {
        val link = LinkChallenge("one-time", 123_000)
        assertEquals("https://t.me/ExampleBot?start=one-time", link.url(Bot("ExampleBot", "Test")))
        assertFalse(link.isValid(122_999))
        assertTrue(link.isValid(422_999))
        assertFalse(link.isValid(423_000))
    }

    private fun error(code: Int, body: String, kind: Failure, retry: Long = 0) {
        server(code, body) { api, _ ->
            val error = assertThrows(TelegramException::class.java) { api.send(token, recipient.id, "SMS", {}, {}) }
            assertEquals(kind, error.failure)
            assertEquals(retry, error.retrySeconds)
        }
    }

    private fun server(
        code: Int, body: String, pause: Long = 0, method: String = "sendMessage",
        use: (Telegram, LinkedBlockingQueue<JSONObject>) -> Unit
    ) {
        val requests = LinkedBlockingQueue<JSONObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/bot$token/$method") { request ->
            request.use {
                require(request.requestMethod == "POST")
                requests.add(JSONObject(request.requestBody.bufferedReader(Charsets.UTF_8).readText()))
                if (pause > 0) Thread.sleep(pause)
                val response = body.toByteArray(Charsets.UTF_8)
                request.sendResponseHeaders(code, response.size.toLong())
                request.responseBody.write(response)
            }
        }
        server.start()
        try {
            use(Telegram("http://127.0.0.1:${server.address.port}", if (pause > 0) 150 else 3000), requests)
        } finally {
            server.stop(0)
        }
    }
}

package ru.smsforward.telegram

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal enum class Failure(val label: String) {
    NETWORK("Сбой сети или Telegram"),
    UNCERTAIN("Ответ потерян. Повтор может создать копию"),
    RATE("Telegram ограничил частоту"),
    AUTH("Токен недействителен или бот заблокирован. Перепроверьте бота и привязку"),
    CHAT("Проверьте адресата и повторите привязку"),
    MESSAGE("Telegram отклонил сообщение"),
    WEBHOOK("У бота настроен webhook или другой опрос. Создайте отдельного бота"),
    RESPONSE("Неожиданный ответ Telegram"),
    WEB_UNSUPPORTED("Для WEB-прокси нужен совместимый системный WebView"),
    WEB_NETWORK("Не удалось подключиться к Telegram через WEB-прокси"),
    WEB_API("Проверьте API ID и API hash приложения Telegram"),
    WEB_PEER("Откройте личный чат с ботом и отправьте /start во время проверки WEB-прокси"),
    WRONG_CHAT("Ответ Telegram содержит другой чат. Повторите привязку"),
    PERMISSION("Доступ к SMS отозван. Выдайте разрешение и включите пересылку"),
    KEY("Хранилище недоступно. Отвяжите бота и настройте приложение заново"),
    EXPIRED("Истёк срок хранения"),
    DELETE_EXPIRED("Некоторые сообщения не удалось удалить до истечения 48 часов"),
    DELETE_FAILED("Не удалось удалить сообщения в Telegram"),
    CAPACITY("Очередь переполнена"),
    ATTEMPTS("Исчерпан лимит попыток"),
    MALFORMED("Повреждённое или неоднозначное SMS"),
    CANCELLED("Операция отменена")
}

internal class TelegramException(val failure: Failure, val retrySeconds: Long = 0) : Exception()
internal data class Recipient(val id: Long, val name: String)
internal data class Bot(val username: String, val name: String)
internal data class SentReceipt(val id: Long, val sentAt: Long)

internal class Telegram(
    private val endpoint: String = "https://api.telegram.org",
    private val timeoutMs: Int = 12_000
) {
    fun getMe(token: String, attach: (HttpURLConnection) -> Unit, detach: (HttpURLConnection) -> Unit): Bot {
        val result = call(token, "getMe", JSONObject(), attach, detach) as? JSONObject
            ?: throw TelegramException(Failure.RESPONSE)
        val username = result.optString("username")
        if (!result.optBoolean("is_bot") || !Regex("[A-Za-z0-9_]{5,32}").matches(username)) {
            throw TelegramException(Failure.RESPONSE)
        }
        return Bot(username, result.optString("first_name").ifBlank { username })
    }

    fun getUpdates(
        token: String,
        offset: Long?,
        attach: (HttpURLConnection) -> Unit,
        detach: (HttpURLConnection) -> Unit
    ): JSONArray {
        val payload = JSONObject().put("timeout", 0).put("limit", 100)
            .put("allowed_updates", JSONArray().put("message"))
        if (offset != null) payload.put("offset", offset)
        return call(token, "getUpdates", payload, attach, detach) as? JSONArray
            ?: throw TelegramException(Failure.RESPONSE)
    }

    fun send(
        token: String,
        chatId: Long,
        text: String,
        attach: (HttpURLConnection) -> Unit,
        detach: (HttpURLConnection) -> Unit
    ): SentReceipt {
        val payload = JSONObject().put("chat_id", chatId).put("text", text)
            .put("link_preview_options", JSONObject().put("is_disabled", true))
        val result = call(token, "sendMessage", payload, attach, detach) as? JSONObject
            ?: throw TelegramException(Failure.UNCERTAIN)
        val actual = result.optJSONObject("chat")?.optLong("id", 0) ?: 0L
        if (actual != 0L && actual != chatId) throw TelegramException(Failure.WRONG_CHAT)
        val id = result.optLong("message_id", 0)
        if (actual == 0L || id <= 0) throw TelegramException(Failure.UNCERTAIN)
        return SentReceipt(id, result.optLong("date", 0).takeIf { it > 0 && it <= Int.MAX_VALUE }
            ?.times(1000) ?: System.currentTimeMillis())
    }

    fun sendPart(
        config: Config,
        parts: List<String>,
        index: Int,
        attach: (HttpURLConnection) -> Unit,
        detach: (HttpURLConnection) -> Unit,
        confirmed: (complete: Boolean, receipt: SentReceipt) -> Unit
    ) {
        val recipient = config.recipient ?: throw TelegramException(Failure.CHAT)
        val part = parts.getOrNull(index) ?: throw TelegramException(Failure.MESSAGE)
        val receipt = send(config.token, recipient.id, part, attach, detach)
        confirmed(index == parts.lastIndex, receipt)
    }

    fun deleteMessages(
        token: String, chatId: Long, ids: List<Long>,
        attach: (HttpURLConnection) -> Unit, detach: (HttpURLConnection) -> Unit
    ) {
        val payload = JSONObject().put("chat_id", chatId).put("message_ids", JSONArray(ids))
        if (call(token, "deleteMessages", payload, attach, detach) != true) throw TelegramException(Failure.RESPONSE)
    }

    private fun call(
        token: String,
        method: String,
        payload: JSONObject,
        attach: (HttpURLConnection) -> Unit,
        detach: (HttpURLConnection) -> Unit
    ): Any {
        if (!TOKEN.matches(token)) throw TelegramException(Failure.AUTH)
        val connection = URL("$endpoint/bot$token/$method").openConnection() as HttpURLConnection
        var mayHaveSent = false
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.doOutput = true
            connection.useCaches = false
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            attach(connection)
            connection.outputStream.use {
                mayHaveSent = method == "sendMessage"
                it.write(bytes)
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader(Charsets.UTF_8)?.use {
                val chars = CharArray(4096)
                val body = StringBuilder()
                while (body.length <= 1_000_000) {
                    val read = it.read(chars)
                    if (read < 0) break
                    body.append(chars, 0, read)
                }
                if (body.length > 1_000_000) null else runCatching { JSONObject(body.toString()) }.getOrNull()
            }
            if (status in 200..299 && response?.optBoolean("ok") == true) {
                return response.opt("result") ?: throw TelegramException(
                    if (mayHaveSent) Failure.UNCERTAIN else Failure.RESPONSE
                )
            }
            val code = if (status in 200..299) response?.optInt("error_code", status) ?: status else status
            val description = response?.optString("description").orEmpty().lowercase(java.util.Locale.ROOT)
            throw when (code) {
                400 -> TelegramException(
                    if (listOf("chat not found", "chat_id", "chat was upgraded", "peer_id_invalid")
                            .any(description::contains)) Failure.CHAT else Failure.MESSAGE
                )
                401, 403, 404 -> TelegramException(Failure.AUTH)
                409 -> TelegramException(Failure.WEBHOOK)
                429 -> TelegramException(
                    Failure.RATE,
                    response?.optJSONObject("parameters")?.optLong("retry_after", 60)?.coerceAtLeast(1) ?: 60
                )
                in 500..599 -> TelegramException(Failure.NETWORK)
                else -> TelegramException(
                    if (mayHaveSent && response == null && status in 200..299) Failure.UNCERTAIN
                    else Failure.RESPONSE
                )
            }
        } catch (_: IOException) {
            throw TelegramException(if (mayHaveSent) Failure.UNCERTAIN else Failure.NETWORK)
        } finally {
            connection.disconnect()
            detach(connection)
        }
    }

    companion object {
        val TOKEN = Regex("""[0-9]+:[A-Za-z0-9_-]{20,100}""")

        fun matchStart(update: JSONObject, nonce: String, createdAt: Long, expiresAt: Long, now: Long): Recipient? {
            if (now !in createdAt until expiresAt) return null
            val message = update.optJSONObject("message") ?: return null
            if (message.optString("text") != "/start $nonce") return null
            val date = message.optLong("date", 0)
            if (date !in createdAt / 1000..now / 1000 || date >= (expiresAt + 999) / 1000) return null
            val chat = message.optJSONObject("chat") ?: return null
            val sender = message.optJSONObject("from") ?: return null
            val id = chat.optLong("id", 0)
            if (chat.optString("type") != "private" || id <= 0L || id != sender.optLong("id", 0) ||
                sender.optBoolean("is_bot")
            ) return null
            val name = listOf(sender.optString("first_name"), sender.optString("last_name"))
                .filter { it.isNotBlank() }.joinToString(" ")
            return Recipient(id, name.ifBlank { sender.optString("username").ifBlank { "Telegram" } })
        }
    }
}

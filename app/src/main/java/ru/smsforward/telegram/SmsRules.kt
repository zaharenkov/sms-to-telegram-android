package ru.smsforward.telegram

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class SmsPart(val sender: String?, val body: String?, val timestamp: Long)
internal data class IncomingSms(val sender: String, val body: String, val timestamp: Long)
internal enum class SmsContent { ORDINARY, CODES, ALL }

internal object SmsRules {
    const val RETENTION = 24 * 60 * 60 * 1000L
    const val CAPACITY = 500
    private val phone = Regex("""\+?[0-9().\s-]+""")
    private val phoneFormatting = Regex("""[().\s-]""")
    private val codeText = Regex(
        listOf(
            """одноразов\p{L}*|(?:код|парол\p{L}*)\s+(?:для\s+)?(?:вход\p{L}*|подтвержден\p{L}*|доступ\p{L}*|восстановлен\p{L}*|авторизац\p{L}*|безопасност\p{L}*|операци\p{L}*|перевод\p{L}*)""",
            """никому\s+не\s+(?:сообщайте|передавайте)""",
            """(?:one[\s-]*time|verification|security|login|sign[\s-]*in|authentication|confirmation|transaction|2fa|mfa)\s+(?:code|password|pin)|\botp\b|\bpasscode\b""",
            """(?:ваш\s+код|your\s+code|код\s+из\s+смс)|(?:код|code)\s*[:=]\s*[0-9]{3,}|[0-9]{4,8}\s+(?:to sign in|to log in|to verify|to confirm)"""
        ).joinToString("|"),
        RegexOption.IGNORE_CASE
    )
    private val recoveryText = Regex(
        """(?:восстанов\p{L}*|сброс\p{L}*)\s+(?:парол\p{L}*|доступ\p{L}*)|(?:reset|recover)\s+(?:your\s+)?(?:password|account|access)|(?:reset[_/=-]?password|password[_/=-]?reset|account[_/=-]?recovery)""",
        RegexOption.IGNORE_CASE
    )
    private val headerTime = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm xxx", Locale.ROOT)
    private val footerTime = DateTimeFormatter.ofPattern("dd.MM.yy HH:mm", Locale.ROOT)

    fun normalizedSender(sender: String): String {
        val trimmed = sender.trim()
        return if (phone.matches(trimmed) && trimmed.any { it in '0'..'9' }) trimmed.replace(phoneFormatting, "")
        else trimmed.lowercase(Locale.ROOT)
    }

    fun permits(
        sender: String, body: String, all: Boolean, allowed: Set<String>, content: SmsContent = SmsContent.ORDINARY,
        excluded: Set<String> = emptySet()
    ): Boolean {
        val identity = normalizedSender(sender)
        if (identity.isBlank() || body.isBlank() || identity in excluded || (!all && identity !in allowed)) return false
        return when (content) {
            SmsContent.ORDINARY -> !codeText.containsMatchIn(body) && !recoveryText.containsMatchIn(body)
            SmsContent.CODES -> codeText.containsMatchIn(body)
            SmsContent.ALL -> true
        }
    }

    fun assemble(parts: List<SmsPart>): IncomingSms? {
        val first = parts.firstOrNull() ?: return null
        val sender = first.sender?.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) }
            ?: return null
        if (parts.any { it.sender != sender || it.body.isNullOrEmpty() || it.timestamp <= 0 }) return null
        return IncomingSms(sender, parts.joinToString("") { requireNotNull(it.body) }, first.timestamp)
    }

    fun fingerprintInput(sms: IncomingSms, subscription: Int?, slot: Int?, pdus: List<ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeUTF(sms.sender)
            output.writeLong(sms.timestamp)
            if (subscription != null) {
                output.writeBoolean(true)
                output.writeInt(subscription)
            } else {
                output.writeBoolean(false)
                output.writeInt(slot ?: -1)
            }
            output.writeInt(pdus.size)
            for (pdu in pdus) {
                output.writeInt(pdu.size)
                output.write(pdu)
            }
        }
        return bytes.toByteArray()
    }

    fun header(sender: String, receivedAt: Long, slot: Int?, zone: ZoneId = ZoneId.systemDefault()): String {
        val time = OffsetDateTime.ofInstant(Instant.ofEpochMilli(receivedAt), zone).format(headerTime)
        val sim = if (slot != null) " · SIM ${slot + 1}" else ""
        return "От кого: $sender\nПолучено: $time$sim"
    }

    fun footer(sender: String, receivedAt: Long, slot: Int?, zone: ZoneId = ZoneId.systemDefault()): String {
        val time = Instant.ofEpochMilli(receivedAt).atZone(zone).format(footerTime)
        return "$sender\n$time" + if (slot == null) "" else "\nSIM ${slot + 1}"
    }

    fun split(header: String, body: String, footer: Boolean = false): List<String> {
        val limit = 4096
        val prefix = "$header\n\n"
        if (prefix.length + body.length <= limit) return listOf(if (footer) "$body\n\n$header" else prefix + body)
        val capacity = limit - header.length - "\nЧасть 2147483647/2147483647\n\n".length
        require(capacity >= 2)
        val fragments = mutableListOf<String>()
        var start = 0
        while (start < body.length) {
            var end = start + minOf(capacity, body.length - start)
            if (end < body.length && Character.isHighSurrogate(body[end - 1]) &&
                Character.isLowSurrogate(body[end])
            ) end--
            fragments += body.substring(start, end)
            start = end
        }
        return fragments.mapIndexed { index, fragment ->
            val part = "Часть ${index + 1}/${fragments.size}"
            if (footer) "$fragment\n\n$header\n$part" else "$header\n$part\n\n$fragment"
        }
    }

    fun expired(receivedAt: Long, now: Long): Boolean = receivedAt <= now - RETENTION
}

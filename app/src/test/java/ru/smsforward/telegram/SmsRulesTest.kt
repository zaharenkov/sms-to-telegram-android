package ru.smsforward.telegram

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneOffset

class SmsRulesTest {
    @Test fun exclusionsOverrideBothSenderModesAndFooterFollowsTheText() {
        val denied = setOf("+79990000123")
        assertFalse(SmsRules.permits("+7 (999) 000-01-23", "test", true, emptySet(), SmsContent.ALL, denied))
        assertFalse(SmsRules.permits("+7 (999) 000-01-23", "test", false, denied, SmsContent.ALL, denied))
        val footer = SmsRules.footer("Дача", 0, 0, ZoneOffset.ofHours(3))
        assertEquals("тест\n\nДача\n01.01.70 03:00\nSIM 1", SmsRules.split(footer, "тест", footer = true).single())
        val body = "ё🚀\n".repeat(3000)
        val parts = SmsRules.split(footer, body, footer = true)
        assertTrue(parts.all { it.length <= 4096 })
        assertEquals(body, parts.joinToString("") { it.substringBeforeLast("\n\n$footer") })
    }

    @Test fun contentModesAlsoApplyTheSenderFilter() {
        val sender = "Service"
        val allowed = setOf("service")
        val code = "Ваш код входа: 123456"
        val ordinary = "Температура в доме +8 °C"
        val recovery = "Reset your password: https://example.org/recovery"
        for (content in SmsContent.entries) {
            assertEquals(content != SmsContent.CODES, SmsRules.permits(sender, ordinary, false, allowed, content))
            assertEquals(content != SmsContent.ORDINARY, SmsRules.permits(sender, code, false, allowed, content))
            assertEquals(content == SmsContent.ALL, SmsRules.permits(sender, recovery, false, allowed, content))
            assertFalse(SmsRules.permits(sender, code, false, emptySet(), content))
        }
    }

    @Test fun exactNumberAndWholeSenderName() {
        val allowed = setOf("+79990000123", "дача")
        assertTrue(SmsRules.permits("+7 (999) 000-01-23", "Температура +8 °C", false, allowed))
        assertTrue(SmsRules.permits("ДАЧА", "Температура +8 °C", false, allowed))
        assertFalse(SmsRules.permits("9990000123", "Температура", false, allowed))
        assertFalse(SmsRules.permits("Старая дача", "Температура", false, allowed))
        assertFalse(SmsRules.permits("Дача", "Температура", false, emptySet()))
    }

    @Test fun joinsBeforeFilteringAndRejectsAmbiguousInput() {
        val first = SmsPart("Дача", "Ваш код подт", 123L)
        val second = SmsPart("Дача", "верждения: 434343", 123L)
        val assembled = requireNotNull(SmsRules.assemble(listOf(first, second)))
        assertEquals("Ваш код подтверждения: 434343", assembled.body)
        assertFalse(SmsRules.permits(assembled.sender, assembled.body, true, emptySet()))
        assertNull(SmsRules.assemble(listOf(first, second.copy(sender = "Service"))))
        assertNull(SmsRules.assemble(listOf(first.copy(body = null))))
    }

    @Test fun rejectsEnglishAndRussianAccessMessages() {
        for (text in listOf(
            "Your one-time password is 123456", "Verification code 1234", "Reset your password",
            "https://example.test/account-recovery", "Код для входа 123456",
            "Восстановление пароля по ссылке", "Никому не сообщайте номер из сообщения"
        )) assertFalse(text, SmsRules.permits("Service", text, true, emptySet()))
    }

    @Test fun fingerprintCoversTimestampSimAndOriginalParts() {
        val sms = IncomingSms("Дача", "Температура", 10000)
        val pdus = listOf(byteArrayOf(1, 2), byteArrayOf(3, 4))
        val original = SmsRules.fingerprintInput(sms, 1, 0, pdus)
        assertArrayEquals(original, SmsRules.fingerprintInput(sms, 1, 0, pdus))
        assertFalse(original.contentEquals(SmsRules.fingerprintInput(sms.copy(timestamp = 10001), 1, 0, pdus)))
        assertFalse(original.contentEquals(SmsRules.fingerprintInput(sms, 2, 0, pdus)))
        assertFalse(original.contentEquals(SmsRules.fingerprintInput(sms, 1, 0, pdus.reversed())))
    }

    @Test fun preservesUnicodeAndNewlinesAtMessageBoundary() {
        val header = SmsRules.header("Дача", 0, 1, ZoneOffset.ofHours(3))
        assertTrue(header.contains("+03:00 · SIM 2"))
        val body = "ё🚀\n".repeat(3000)
        val parts = SmsRules.split(header, body)
        assertTrue(parts.size > 2)
        for ((index, part) in parts.withIndex()) {
            assertTrue(part.length <= 4096)
            assertTrue(part.startsWith("$header\nЧасть ${index + 1}/${parts.size}\n\n"))
            assertFalse(Character.isHighSurrogate(part.last()))
        }
        assertEquals(body, parts.joinToString("") { it.substringAfter("\n\n") })
    }

    @Test fun expiresAtExactlyTwentyFourHours() {
        assertFalse(SmsRules.expired(100, 100 + SmsRules.RETENTION - 1))
        assertTrue(SmsRules.expired(100, 100 + SmsRules.RETENTION))
    }
}

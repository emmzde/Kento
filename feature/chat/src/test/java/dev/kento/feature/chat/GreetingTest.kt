package dev.kento.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class GreetingTest {
    private fun at(iso: String, zone: ZoneId = ZoneOffset.UTC) =
        greetingAt(Clock.fixed(Instant.parse(iso), zone))

    @Test fun weekendStartsOnSaturdayAndEndsAtLocalMidnight() {
        assertEquals("Доброй ночи", at("2026-12-11T23:59:59Z"))
        assertEquals("Отличных выходных!", at("2026-12-12T00:00:00Z"))
        assertEquals("Отличных выходных!", at("2026-12-13T23:59:59Z"))
        assertEquals("Доброй ночи", at("2026-12-14T00:00:00Z"))
    }

    @Test fun sameMomentCanBeSundayOrMondayDependingOnThePhoneZone() {
        val instant = "2026-12-13T20:00:00Z"
        assertEquals("Отличных выходных!", at(instant))
        assertEquals("Доброй ночи", at(instant, ZoneId.of("Asia/Baku")))
    }

    @Test fun weekdayGreetingFollowsLocalHour() {
        for (day in 14..18) {
            for ((hour, expected) in listOf("04" to "Доброй ночи", "05" to "Доброе утро", "11" to "Доброе утро",
                "12" to "Добрый день", "17" to "Добрый день", "18" to "Добрый вечер", "22" to "Добрый вечер",
                "23" to "Доброй ночи")) {
                assertEquals(expected, at("2026-12-${day}T$hour:00:00Z"))
            }
        }
    }
}

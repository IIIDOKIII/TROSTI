package ru.trosti.assist

import org.junit.Assert.assertEquals
import org.junit.Test

class BleLineParserTest {
    @Test
    fun parsesSeveralCrLfLinesAndPreservesEmptyLines() {
        val parser = BleLineParser()

        // Проверяю CRLF отдельно: ESP32 и последовательные терминалы часто используют именно его.
        assertEquals(listOf("1", "", "0"), parser.feed("1\r\n\r\n0\r\n".toByteArray()))
    }

    @Test
    fun reassemblesLinesSplitAcrossNotifications() {
        val parser = BleLineParser()

        // Первая notification ещё не содержит `\n`, значит выдумывать готовую строку нельзя.
        assertEquals(emptyList<String>(), parser.feed("r1".toByteArray()))
        // Вторая часть завершает старую строку и заодно приносит ещё одну целую.
        assertEquals(listOf("r12", "1"), parser.feed("2\n1\n".toByteArray()))
    }

    @Test
    fun handlesMultipleSignalsInOneNotification() {
        val parser = BleLineParser()

        // Обратный крайний случай: один BLE-пакет содержит сразу несколько сообщений.
        assertEquals(listOf("1", "0", "1"), parser.feed("1\n0\n1\n".toByteArray()))
    }
}

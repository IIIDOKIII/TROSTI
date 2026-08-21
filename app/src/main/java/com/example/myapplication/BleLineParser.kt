package ru.trosti.assist

/**
 * Собирает произвольные куски BLE-потока в законченные строки.
 *
 * Это важный момент: граница notification вообще не обязана совпадать с границей сообщения.
 * Сегодня ESP32 прислала `1\n` одним пакетом, завтра стек разрежет его на `1` и `\n`, а послезавтра
 * склеит `1\n0\n` вместе. Если парсить каждый callback как отдельную строку, код формально красивый,
 * но на реальном железе будет периодически врать — такой «красоты» нам не надо.
 */
class BleLineParser(private val maxBufferLength: Int = 2048) {
    // Хвост незаконченной строки хранится до следующего feed().
    private val buffer = StringBuilder()

    /** Добавляет очередной фрагмент и возвращает только полностью завершённые строки. */
    fun feed(bytes: ByteArray): List<String> {
        buffer.append(bytes.toString(Charsets.UTF_8))

        val lines = mutableListOf<String>()
        while (true) {
            val newlineIndex = buffer.indexOf("\n")
            if (newlineIndex < 0) break

            val rawLine = buffer.substring(0, newlineIndex)
            buffer.delete(0, newlineIndex + 1)
            // Прошивка или терминал могут использовать CRLF; наружу отдаю единый чистый формат.
            lines += rawLine.trimEnd('\r').trim()
        }

        if (buffer.length > maxBufferLength) {
            // Если устройство внезапно льёт мусор без перевода строки, не даю буферу расти вечно.
            // Оставляю свежий хвост: там ещё может оказаться начало следующего валидного сообщения.
            buffer.delete(0, buffer.length - maxBufferLength)
        }

        return lines
    }

    fun reset() {
        // Старый хвост нельзя переносить через переподключение к новой BLE-сессии.
        buffer.clear()
    }
}

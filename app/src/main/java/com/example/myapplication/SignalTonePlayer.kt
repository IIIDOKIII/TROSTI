package ru.trosti.assist

import android.media.AudioManager
import android.media.ToneGenerator

/**
 * Воспроизводит непрерывный тон, пока ESP32 передаёт `1` и звук разрешён пользователем.
 *
 * Класс специально ничего не знает про BLE и UI. Его задача тупая и надёжная: включить тон,
 * выключить тон и гарантированно освободить системный аудиоресурс.
 */
class SignalTonePlayer {
    private var toneGenerator: ToneGenerator? = null
    private var active = false

    @Synchronized
    fun setActive(shouldBeActive: Boolean) {
        // BLE способен часто повторять одно значение. Не перезапускаю одинаковый тон на каждый пакет.
        if (active == shouldBeActive) return
        active = shouldBeActive

        if (shouldBeActive) {
            val generator = toneGenerator ?: ToneGenerator(AudioManager.STREAM_MUSIC, 35)
                .also { toneGenerator = it }
            // DTMF выбран намеренно: он звучит до явного stopTone(), идёт через media stream
            // в подключённые наушники и стабильно работает на аудиостеке Samsung.
            generator.startTone(ToneGenerator.TONE_DTMF_5)
        } else {
            toneGenerator?.stopTone()
        }
    }

    @Synchronized
    fun release() {
        // Одного stopTone мало: ToneGenerator держит native-ресурсы, их обязательно освобождаю.
        active = false
        toneGenerator?.let { generator ->
            generator.stopTone()
            generator.release()
        }
        toneGenerator = null
    }
}

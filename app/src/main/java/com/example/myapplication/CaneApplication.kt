package ru.trosti.assist

import android.app.Application

/**
 * Корневой владелец BLE-контроллера.
 *
 * Я держу один lazy-экземпляр на весь процесс: Activity можно пересоздавать при повороте экрана,
 * сервис можно перезапускать, но оба должны разговаривать с одной и той же ESP32 через один GATT.
 */
class CaneApplication : Application() {
    // lazy не создаёт Bluetooth-инфраструктуру раньше, чем она действительно понадобится.
    val bleController: BleController by lazy { BleController(this) }
}

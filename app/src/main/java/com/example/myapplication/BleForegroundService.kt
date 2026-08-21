package ru.trosti.assist

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Foreground service удерживает BLE-сеанс, когда экран заблокирован и Activity ушла с переднего
 * плана. Без постоянного уведомления Android имеет полное право задушить процесс ради батареи.
 * Пользователю от этого не легче, поэтому здесь играем строго по правилам платформы.
 */
class BleForegroundService : Service() {
    // Контроллер общий для сервиса и Activity; второй экземпляр создал бы второе GATT-соединение.
    private val bleController: BleController
        get() = (application as CaneApplication).bleController

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val notification = buildNotification()
        // Начиная с Android 10 указываю реальный тип работы. Это не украшение, а часть контракта
        // foreground service, по которому система решает, разрешено ли ему жить в фоне.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        // Сервис может стартовать отдельно от свежей Activity, поэтому сам восстанавливает связь.
        bleController.startAutoReconnect()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // START_STICKY просит систему поднять сервис заново после выгрузки процесса. При таком
        // восстановлении Intent часто null — повторно запускаю безопасный идемпотентный reconnect.
        if (intent == null) bleController.startAutoReconnect()
        return START_STICKY
    }

    // Это started service, внешнее связывание через Binder приложению не требуется.
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        // Здесь уже честно освобождаю GATT и аудио: владельца фоновой работы больше нет.
        bleController.release()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        // Каналы уведомлений появились только в Android 8; на старых версиях этот код лишний.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Работа трости",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Поддерживает Bluetooth-подключение при выключенном экране"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        // Нажатие на уведомление возвращает пользователя в существующий сценарий приложения.
        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Трость работает в фоне")
            .setContentText("Bluetooth-соединение с ESP32 остаётся активным")
            .setContentIntent(pendingIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            // ongoing явно показывает, что это активная фоновая функция, а не случайный спам.
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val NOTIFICATION_CHANNEL_ID = "cane_ble_connection"
        const val NOTIFICATION_ID = 1001
    }
}

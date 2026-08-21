package ru.trosti.assist

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale
import java.util.UUID

/*
 * UUID ниже жёстко связаны с уже прошитой ESP32. Я намеренно не вынес их в настройки:
 * пользователь не должен случайно превратить рабочее приложение в тыкву одной опечаткой.
 * Код микроконтроллера мы не меняем, поэтому мобильная сторона подстраивается под его контракт.
 */
private val STREAM_SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
private val STREAM_CHARACTERISTIC_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")

// Стандартный Bluetooth-дескриптор CCCD: без записи в него уведомления сами не полетят.
private val CLIENT_CONFIGURATION_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

// Адрес сохраняю локально: это основа автоподключения после повторного запуска приложения.
private const val PREFERENCES_NAME = "ble_connection"
private const val REMEMBERED_ADDRESS_KEY = "remembered_address"

// Небольшая пауза не даёт Android молотить подключениями и душить собственный BLE-стек.
private const val RECONNECT_DELAY_MS = 2_500L
private const val BLUETOOTH_RETRY_DELAY_MS = 5_000L

/**
 * Полный жизненный цикл соединения, который видит интерфейс.
 *
 * Я не сваливал всё в один Boolean `isConnected`: физическое подключение к устройству ещё
 * не означает, что сервис найден и подписка на данные готова. DISCOVERING здесь принципиален.
 */
enum class ConnectionPhase {
    IDLE,
    CONNECTING,
    DISCOVERING,
    CONNECTED,
    DISCONNECTED,
    ERROR,
}

/** Короткая модель результата сканирования — только то, что реально нужно экрану. */
data class BleDeviceItem(
    val name: String,
    val address: String,
    val rssi: Int,
    val isLikelyTarget: Boolean,
)

/**
 * Единый снимок состояния приложения.
 *
 * UI получает готовые данные и ничего сам не угадывает. Если начать хранить часть состояния
 * в Activity, часть в сервисе, а часть в Compose, потом этот зоопарк никто нормально не отладит.
 */
data class BleUiState(
    val bluetoothAvailable: Boolean = true,
    val isScanning: Boolean = false,
    val connectionPhase: ConnectionPhase = ConnectionPhase.IDLE,
    val devices: List<BleDeviceItem> = emptyList(),
    val connectedName: String? = null,
    val connectedAddress: String? = null,
    val lastSignal: Int? = null,
    val samplesReceived: Long = 0,
    val signalChanges: Long = 0,
    val audioEnabled: Boolean = true,
    val message: String = "Нажмите «Найти устройство»",
)

/**
 * Единственная точка, которая владеет BLE-соединением, парсером и звуком.
 *
 * Контроллер создан на application context, поэтому не держит Activity и спокойно переживает
 * выключение экрана или пересоздание интерфейса. Вся платформенная асинхронщина сводится в
 * [state], а Compose только подписывается на изменения.
 */
class BleController(context: Context) {
    // Activity сюда не кладём: утечка экрана ради Bluetooth нам совершенно не нужна.
    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? = bluetoothManager?.adapter

    // Повторные подключения и тайм-аут сканирования запускаю в main looper — один поток,
    // предсказуемый порядок событий и никаких случайных гонок между несколькими Timer.
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lineParser = BleLineParser()
    private val tonePlayer = SignalTonePlayer()
    private val preferences = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    // Mutable-версию оставляю внутри класса. Снаружи состояние можно только читать.
    private val _state = MutableStateFlow(BleUiState(bluetoothAvailable = adapter != null))
    val state: StateFlow<BleUiState> = _state.asStateFlow()

    // В каждый момент времени рабочим считаю только один GATT и одну характеристику потока.
    private var bluetoothGatt: BluetoothGatt? = null
    private var streamCharacteristic: BluetoothGattCharacteristic? = null
    private var scanTimeout: Runnable? = null
    private var reconnectRunnable: Runnable? = null
    private var reconnectEnabled = false
    private var targetAddress: String? = preferences.getString(REMEMBERED_ADDRESS_KEY, null)

    /**
     * Android 12 разнёс Bluetooth на отдельные runtime-разрешения. На старых версиях сканирование
     * зачем-то привязано к геолокации — да, выглядит криво, но это требование платформы.
     */
    fun requiredPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )

        else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun hasRequiredPermissions(): Boolean = requiredPermissions().all { permission ->
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun isBluetoothEnabled(): Boolean = runCatching { adapter?.isEnabled == true }.getOrDefault(false)

    // Эти методы обновляют состояние централизованно, чтобы Activity не сочиняла свои ошибки.
    fun reportPermissionDenied() {
        _state.update {
            it.copy(
                isScanning = false,
                connectionPhase = ConnectionPhase.ERROR,
                message = "Без разрешения Bluetooth поиск и подключение невозможны",
            )
        }
    }

    fun reportBluetoothDisabled() {
        _state.update {
            it.copy(
                isScanning = false,
                connectionPhase = ConnectionPhase.ERROR,
                message = "Для работы приложения включите Bluetooth",
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        if (!hasRequiredPermissions()) {
            reportPermissionDenied()
            return
        }
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            _state.update {
                it.copy(
                    isScanning = false,
                    connectionPhase = ConnectionPhase.ERROR,
                    message = "Включите Bluetooth на телефоне",
                )
            }
            return
        }

        // Повторный startScan без stopScan на части телефонов заканчивается молчаливым отказом.
        stopScan(updateMessage = false)
        _state.update {
            it.copy(
                isScanning = true,
                devices = emptyList(),
                connectionPhase = if (it.connectionPhase == ConnectionPhase.CONNECTED) {
                    it.connectionPhase
                } else {
                    ConnectionPhase.IDLE
                },
                message = "Поиск BLE-устройств…",
            )
        }

        // Поиск запускается по кнопке и длится недолго, поэтому здесь уместен LOW_LATENCY.
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        runCatching { scanner.startScan(null, settings, scanCallback) }
            .onFailure { failure -> reportBleError("Не удалось начать поиск: ${failure.localizedMessage}") }

        // Бесконечный активный scan бессмысленно ест батарею, поэтому жёстко ограничиваю его.
        scanTimeout = Runnable { stopScan(updateMessage = true) }.also { timeout ->
            mainHandler.postDelayed(timeout, 12_000)
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        stopScan(updateMessage = true)
    }

    @SuppressLint("MissingPermission")
    private fun stopScan(updateMessage: Boolean) {
        scanTimeout?.let(mainHandler::removeCallbacks)
        scanTimeout = null
        if (_state.value.isScanning && hasRequiredPermissions()) {
            runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        }
        _state.update { current ->
            current.copy(
                isScanning = false,
                message = if (updateMessage) {
                    if (current.devices.isEmpty()) {
                        "Устройства не найдены. Проверьте питание ESP32 и повторите поиск"
                    } else {
                        "Выберите NimBLE-Stream из списка"
                    }
                } else {
                    current.message
                },
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(address: String) {
        // Ручной выбор считается явным решением пользователя — этот MAC можно запомнить.
        connectInternal(address = address, rememberDevice = true, autoConnect = false)
    }

    /**
     * Возобновляет работу с последним успешно настроенным устройством.
     * Вызов идемпотентный: если соединение уже строится или готово, второй процесс не запускаю.
     */
    fun startAutoReconnect() {
        reconnectEnabled = true
        if (targetAddress == null) {
            targetAddress = preferences.getString(REMEMBERED_ADDRESS_KEY, null)
        }
        if (targetAddress == null) return
        if (
            _state.value.connectionPhase == ConnectionPhase.CONNECTED ||
            _state.value.connectionPhase == ConnectionPhase.CONNECTING ||
            _state.value.connectionPhase == ConnectionPhase.DISCOVERING
        ) {
            return
        }
        scheduleReconnect(delayMillis = 0)
    }

    @SuppressLint("MissingPermission")
    private fun connectInternal(address: String, rememberDevice: Boolean, autoConnect: Boolean) {
        if (!hasRequiredPermissions()) {
            reportPermissionDenied()
            return
        }
        // Нормализую адрес один раз. Тащить по коду разные регистры и пробелы — лишний геморрой.
        val normalizedAddress = address.trim().uppercase(Locale.US)
        if (!BluetoothAdapter.checkBluetoothAddress(normalizedAddress)) {
            reportBleError("Некорректный MAC-адрес")
            return
        }

        if (rememberDevice) {
            // В память SharedPreferences запишу адрес позже, только после успешной подписки.
            // Здесь он пока лишь кандидат для текущей попытки подключения.
            targetAddress = normalizedAddress
            reconnectEnabled = true
        }
        cancelReconnect()

        val device = runCatching { adapter?.getRemoteDevice(normalizedAddress) }.getOrNull()
        if (device == null) {
            reportBleError("BLE-устройство $normalizedAddress недоступно")
            return
        }

        // Перед новым подключением обязательно убираю старую сессию. Samsung особенно любит
        // копить полумёртвые GATT-объекты, после чего начинается совершенно ненужный цирк.
        stopScan(updateMessage = false)
        closeGatt()
        lineParser.reset()
        tonePlayer.setActive(false)
        streamCharacteristic = null

        val displayName = runCatching { device.name }.getOrNull().orEmpty().ifBlank { "NimBLE-Stream" }
        _state.update {
            it.copy(
                connectionPhase = ConnectionPhase.CONNECTING,
                connectedName = displayName,
                connectedAddress = normalizedAddress,
                lastSignal = null,
                samplesReceived = 0,
                signalChanges = 0,
                message = if (autoConnect) {
                    "Ожидание автоматического подключения к $normalizedAddress…"
                } else {
                    "Подключение к $normalizedAddress…"
                },
            )
        }

        // autoConnect=false нужен для явного первого подключения, true — для фонового ожидания
        // уже известного устройства. Это разные сценарии, смешивать их в один флаг UI не стоит.
        bluetoothGatt = runCatching {
            device.connectGatt(appContext, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }.getOrElse { failure ->
            reportBleError("Ошибка подключения: ${failure.localizedMessage}")
            null
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        // Ручное отключение действительно ручное: автоподключение не должно тут же полезть назад.
        reconnectEnabled = false
        cancelReconnect()
        tonePlayer.setActive(false)
        streamCharacteristic = null
        lineParser.reset()
        val oldGatt = bluetoothGatt
        bluetoothGatt = null
        runCatching { oldGatt?.disconnect() }
        runCatching { oldGatt?.close() }
        _state.update {
            it.copy(
                connectionPhase = ConnectionPhase.DISCONNECTED,
                lastSignal = null,
                message = "Соединение отключено",
            )
        }
    }

    fun setAudioEnabled(enabled: Boolean) {
        _state.update { it.copy(audioEnabled = enabled) }
        // При включении переключателя сразу синхронизирую звук с текущим сигналом, а не жду
        // следующего BLE-пакета, который может прийти неизвестно когда.
        tonePlayer.setActive(enabled && _state.value.lastSignal == 1)
    }

    /** Освобождает всё, чем владеет контроллер. Вызывать после этого старые GATT нельзя. */
    @SuppressLint("MissingPermission")
    fun release() {
        reconnectEnabled = false
        cancelReconnect()
        stopScan(updateMessage = false)
        tonePlayer.release()
        closeGatt()
    }

    private fun scheduleReconnect(delayMillis: Long = RECONNECT_DELAY_MS) {
        // Сначала снимаю предыдущую задачу: один адрес — одна запланированная попытка.
        cancelReconnect()
        if (!reconnectEnabled || targetAddress == null) return
        reconnectRunnable = Runnable {
            reconnectRunnable = null
            val address = targetAddress ?: return@Runnable
            if (!reconnectEnabled) return@Runnable
            if (
                _state.value.connectionPhase == ConnectionPhase.CONNECTED ||
                _state.value.connectionPhase == ConnectionPhase.CONNECTING ||
                _state.value.connectionPhase == ConnectionPhase.DISCOVERING
            ) {
                return@Runnable
            }
            if (!hasRequiredPermissions() || !isBluetoothEnabled()) {
                // Это временное состояние, а не фатальная ошибка. Ждём, пока пользователь включит
                // Bluetooth или выдаст разрешение, и не закидываем его одинаковыми сообщениями.
                scheduleReconnect(BLUETOOTH_RETRY_DELAY_MS)
                return@Runnable
            }
            connectInternal(address = address, rememberDevice = false, autoConnect = true)
        }.also { runnable -> mainHandler.postDelayed(runnable, delayMillis) }
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let(mainHandler::removeCallbacks)
        reconnectRunnable = null
    }

    /**
     * Сканирование может вернуть результаты по одному или пачкой. Обе ветки свожу в один метод,
     * иначе фильтрация и сортировка быстро разъедутся в двух почти одинаковых реализациях.
     */
    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            addScanResult(result)
        }

        @SuppressLint("MissingPermission")
        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach(::addScanResult)
        }

        override fun onScanFailed(errorCode: Int) {
            reportBleError("Ошибка BLE-сканирования: код $errorCode")
        }
    }

    @SuppressLint("MissingPermission")
    private fun addScanResult(result: ScanResult) {
        val address = runCatching { result.device.address }.getOrNull() ?: return
        val advertisedName = result.scanRecord?.deviceName
        val systemName = runCatching { result.device.name }.getOrNull()
        val name = advertisedName.orEmpty().ifBlank { systemName.orEmpty() }.ifBlank { "Без имени" }
        val advertisedServices = result.scanRecord?.serviceUuids.orEmpty()
        // Имя может отсутствовать или меняться, поэтому проверяю и рекламируемый UUID сервиса.
        val likelyTarget = name.contains("NimBLE", ignoreCase = true) ||
            advertisedServices.any { it.uuid == STREAM_SERVICE_UUID }
        val item = BleDeviceItem(name, address, result.rssi, likelyTarget)

        _state.update { current ->
            // BLE присылает одно устройство много раз с новым RSSI. Заменяю старую запись,
            // целевую ESP32 поднимаю наверх, остальные сортирую по мощности сигнала.
            val updated = (current.devices.filterNot { it.address == address } + item)
                .sortedWith(
                    compareByDescending<BleDeviceItem> { it.isLikelyTarget }
                        .thenByDescending { it.rssi },
                )
                .take(20)
            current.copy(devices = updated, message = "Найдено устройств: ${updated.size}")
        }
    }

    /**
     * Обработчик GATT — самое капризное место во всей схеме.
     *
     * Все callbacks асинхронные и могут приехать уже после закрытия соединения. Поэтому каждый
     * результат соотношу с актуальным [bluetoothGatt], а старым объектам не позволяю портить state.
     */
    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (bluetoothGatt !== gatt) {
                // Запоздалый callback от старой сессии. Обрабатывать его — отличный способ
                // внезапно показать «отключено» поверх уже работающего нового соединения.
                if (newState == BluetoothProfile.STATE_DISCONNECTED) runCatching { gatt.close() }
                return
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    cancelReconnect()
                    bluetoothGatt = gatt
                    _state.update {
                        it.copy(
                            connectionPhase = ConnectionPhase.DISCOVERING,
                            message = "Соединено. Поиск BLE-сервиса…",
                        )
                    }
                    // Физическое соединение готово, но данные ещё читать нельзя: сначала GATT discovery.
                    if (!gatt.discoverServices()) {
                        reportBleError("Не удалось запустить поиск BLE-сервисов")
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    // При разрыве гашу звук немедленно. Оставить пищание после потери связи —
                    // не просто неприятный баг, а неверный сигнал пользователю.
                    tonePlayer.setActive(false)
                    streamCharacteristic = null
                    lineParser.reset()
                    if (bluetoothGatt === gatt) bluetoothGatt = null
                    runCatching { gatt.close() }
                    _state.update {
                        it.copy(
                            connectionPhase = ConnectionPhase.DISCONNECTED,
                            lastSignal = null,
                            message = if (status == BluetoothGatt.GATT_SUCCESS) {
                                "ESP32 отключена"
                            } else {
                                "Связь потеряна (код $status). Попробуйте подключиться снова"
                            },
                        )
                    }
                    // Если отключение было ручным, reconnectEnabled уже false и метод тихо выйдет.
                    scheduleReconnect()
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                reportBleError("Не удалось прочитать BLE-сервисы: код $status")
                return
            }

            // Ищу ровно тот сервис и ту характеристику, которые публикует текущая прошивка ESP32.
            // Подключаться к «чему-нибудь похожему» здесь нельзя — формат данных у него неизвестен.
            val characteristic = gatt.getService(STREAM_SERVICE_UUID)
                ?.getCharacteristic(STREAM_CHARACTERISTIC_UUID)
            if (characteristic == null) {
                reportBleError("Устройство не содержит требуемый сервис 6E400001…")
                runCatching { gatt.disconnect() }
                return
            }

            // Локального setCharacteristicNotification недостаточно: он настраивает только Android.
            // Ниже отдельно записываю CCCD на устройстве, чтобы ESP32 реально начала слать данные.
            val supportsNotifications = characteristic.properties and
                (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
            if (!supportsNotifications || !gatt.setCharacteristicNotification(characteristic, true)) {
                reportBleError("Характеристика ESP32 не поддерживает уведомления")
                return
            }

            val descriptor = characteristic.getDescriptor(CLIENT_CONFIGURATION_UUID)
            if (descriptor == null) {
                reportBleError("У ESP32 отсутствует дескриптор уведомлений")
                return
            }

            streamCharacteristic = characteristic
            // Если доступны обычные notification, выбираю их; indication использую как запасной путь.
            val descriptorValue = if (
                characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
            ) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            }

            // Android 13 добавил безопасную перегрузку writeDescriptor. Старую оставляю только
            // для совместимости с устройствами до API 33, как бы ни хотелось выкинуть deprecated API.
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, descriptorValue) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = descriptorValue
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
            if (!started) reportBleError("Не удалось подписаться на данные ESP32")
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid != CLIENT_CONFIGURATION_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                // Только теперь канал действительно готов. Именно в этот момент фиксирую MAC как
                // рабочий — сохранять адрес после неудачной попытки было бы довольно глупо.
                val connectedAddress = runCatching { gatt.device.address }.getOrNull()
                    ?.uppercase(Locale.US)
                    ?: targetAddress
                if (connectedAddress != null) {
                    targetAddress = connectedAddress
                    preferences.edit().putString(REMEMBERED_ADDRESS_KEY, connectedAddress).apply()
                }
                _state.update {
                    it.copy(
                        connectionPhase = ConnectionPhase.CONNECTED,
                        message = "Подключено — ожидаю сигналы 0/1",
                    )
                }
            } else {
                reportBleError("Подписка на данные не удалась: код $status")
            }
        }

        // Две перегрузки нужны намеренно: старая вызывается на API < 33, новая — на Android 13+.
        // Удаление любой из них тихо сломает получение сигналов на части поддерживаемых телефонов.
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            handleIncoming(characteristic.uuid, characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handleIncoming(characteristic.uuid, value)
        }
    }

    @Synchronized
    private fun handleIncoming(characteristicUuid: UUID, bytes: ByteArray) {
        if (characteristicUuid != STREAM_CHARACTERISTIC_UUID) return
        // BLE notification — всего лишь кусок байтов. В одном callback может оказаться половина
        // строки или сразу несколько строк, поэтому сначала пропускаю поток через накопительный парсер.
        lineParser.feed(bytes).forEach { line ->
            if (line.isBlank()) return@forEach
            when (line) {
                "0", "1" -> {
                    val signal = line.toInt()
                    val previousSignal = _state.value.lastSignal
                    _state.update {
                        it.copy(
                            lastSignal = signal,
                            samplesReceived = it.samplesReceived + 1,
                            signalChanges = it.signalChanges + if (previousSignal != signal) 1 else 0,
                            message = "Получен сигнал $signal",
                        )
                    }
                    // По контракту приложения звук активен только для единицы. Всё остальное,
                    // включая мусор от отладки прошивки, ниже сознательно игнорируется.
                    tonePlayer.setActive(_state.value.audioEnabled && signal == 1)
                }

                // Прошивка может прислать диагностический текст. Не валим соединение из-за мусора:
                // приложению нужны только строго заданные значения 0 и 1.
                else -> Unit
            }
        }
    }

    private fun reportBleError(message: String) {
        // Ошибка связи не должна оставлять активный тон, но и не отменяет разрешённый reconnect.
        tonePlayer.setActive(false)
        _state.update {
            it.copy(
                isScanning = false,
                connectionPhase = ConnectionPhase.ERROR,
                message = message,
            )
        }
        scheduleReconnect()
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        // Ссылку обнуляю до disconnect/close: запоздалый callback сразу станет «чужим» и будет отброшен.
        val oldGatt = bluetoothGatt
        bluetoothGatt = null
        streamCharacteristic = null
        if (oldGatt != null && hasRequiredPermissions()) {
            runCatching { oldGatt.disconnect() }
            runCatching { oldGatt.close() }
        }
    }
}

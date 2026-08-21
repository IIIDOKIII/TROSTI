package ru.trosti.assist

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.myapplication.ui.theme.MyApplicationTheme

/**
 * Тонкая Activity: запрашивает системные разрешения, запускает foreground service и отдаёт
 * состояние в Compose. BLE-логику сюда я принципиально не складывал — экран Android пересоздаёт
 * когда ему вздумается, а соединение с тростью обязано жить дольше одного экземпляра Activity.
 */
class MainActivity : ComponentActivity() {
    private val bleController by lazy { (application as CaneApplication).bleController }

    // Сохраняю действие, ради которого запросили разрешение или включение Bluetooth.
    // После ответа системы продолжу ровно его, без копирования одной логики в несколько callback.
    private var pendingBleAction: (() -> Unit)? = null

    // Набор разрешений зависит от версии Android и вычисляется самим контроллером.
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.values.all { it } && bleController.hasRequiredPermissions()) {
            continueAfterPermissionCheck()
        } else {
            pendingBleAction = null
            bleController.reportPermissionDenied()
        }
    }

    // Самовольно включать Bluetooth современный Android не позволяет — показываем системный диалог.
    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val action = pendingBleAction
        pendingBleAction = null
        if (bleController.isBluetoothEnabled()) {
            action?.invoke()
        } else {
            bleController.reportBluetoothDisabled()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MyApplicationTheme(dynamicColor = false) {
                // Lifecycle-aware подписка перестаёт собирать StateFlow, когда экран неактивен.
                // Сам контроллер при этом продолжает работать внутри процесса и foreground service.
                val state by bleController.state.collectAsStateWithLifecycle()
                CaneApp(
                    state = state,
                    onScan = { runWithBleReady(bleController::startScan) },
                    onStopScan = bleController::stopScan,
                    onConnect = { address -> runWithBleReady { bleController.connect(address) } },
                    onDisconnect = bleController::disconnect,
                    onAudioEnabledChange = bleController::setAudioEnabled,
                )
            }
        }
        // При первом открытии пробуем последний подтверждённый MAC. Если адреса ещё нет, метод
        // просто ничего не делает и пользователь остаётся на обычном сценарии поиска.
        runWithBleReady(bleController::startAutoReconnect)
    }

    /** Выполняет BLE-действие только после прохождения обязательных системных ворот. */
    private fun runWithBleReady(action: () -> Unit) {
        pendingBleAction = action
        if (!bleController.hasRequiredPermissions()) {
            permissionLauncher.launch(bleController.requiredPermissions())
        } else {
            continueAfterPermissionCheck()
        }
    }

    private fun continueAfterPermissionCheck() {
        if (!bleController.isBluetoothEnabled()) {
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        val action = pendingBleAction
        pendingBleAction = null
        // Сервис стартует до BLE-действия, чтобы Android не прибил соединение при блокировке экрана.
        ContextCompat.startForegroundService(this, Intent(this, BleForegroundService::class.java))
        action?.invoke()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CaneApp(
    state: BleUiState,
    onScan: () -> Unit,
    onStopScan: () -> Unit,
    onConnect: (String) -> Unit,
    onDisconnect: () -> Unit,
    onAudioEnabledChange: (Boolean) -> Unit,
) {
    // Палитру фиксирую явно: dynamic colors Samsung могли бы перекрасить интерфейс в системные
    // оттенки и ухудшить различимость зелёного и красного состояний.
    val background = Color(0xFFF4F7F5)
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color(0xFF123C33),
                    titleContentColor = Color.White,
                ),
                title = {
                    Column {
                        Text("Трость", fontWeight = FontWeight.Bold)
                        Text(
                            "BLE-индикатор препятствий",
                            color = Color(0xFFC5DDD5),
                            fontSize = 12.sp,
                        )
                    }
                },
            )
        },
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Экран собран из независимых блоков, но источник правды у всех один — BleUiState.
            ConnectionStatusCard(state, onDisconnect)
            SignalCard(state, onAudioEnabledChange)
            DeviceSection(state, onScan, onStopScan, onConnect)
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun ConnectionStatusCard(state: BleUiState, onDisconnect: () -> Unit) {
    val connected = state.connectionPhase == ConnectionPhase.CONNECTED
    val statusColor = when {
        connected -> Color(0xFF138A5B)
        state.connectionPhase == ConnectionPhase.ERROR -> Color(0xFFB3261E)
        state.connectionPhase == ConnectionPhase.CONNECTING ||
            state.connectionPhase == ConnectionPhase.DISCOVERING || state.isScanning -> Color(0xFFE29618)

        else -> Color(0xFF66736F)
    }
    Card(
        modifier = Modifier.fillMaxWidth().testTag("connection_status"),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).clip(CircleShape).background(statusColor))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = connectionTitle(state),
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                    )
                    if (state.connectedAddress != null) {
                        Text(
                            "${state.connectedName.orEmpty()} · ${state.connectedAddress}",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF66736F),
                        )
                    }
                }
                if (
                    state.connectionPhase == ConnectionPhase.CONNECTED ||
                    state.connectionPhase == ConnectionPhase.CONNECTING ||
                    state.connectionPhase == ConnectionPhase.DISCOVERING
                ) {
                    OutlinedButton(onClick = onDisconnect) { Text("Отключить") }
                }
            }
            // В подключённом состоянии убираю служебную фразу намеренно: по требованию на экране
            // должны остаться сами 0/1, а не подписи «путь свободен» или «препятствие».
            if (!connected) {
                Text(state.message, style = MaterialTheme.typography.bodyMedium, color = Color(0xFF40504B))
            }
        }
    }
}

/** Человекочитаемый заголовок этапа подключения; сами BLE-статусы в UI не протекают. */
private fun connectionTitle(state: BleUiState): String = when {
    state.isScanning -> "Поиск устройства"
    state.connectionPhase == ConnectionPhase.CONNECTING -> "Подключение"
    state.connectionPhase == ConnectionPhase.DISCOVERING -> "Настройка канала"
    state.connectionPhase == ConnectionPhase.CONNECTED -> "ESP32 подключена"
    state.connectionPhase == ConnectionPhase.ERROR -> "Требуется внимание"
    else -> "Нет подключения"
}

@Composable
private fun SignalCard(state: BleUiState, onAudioEnabledChange: (Boolean) -> Unit) {
    // Единица — тревожный сигнал, ноль — спокойный. Текстовую трактовку намеренно не вывожу:
    // крупная цифра буквально показывает то, что пришло с ESP32, без домыслов приложения.
    val alert = state.lastSignal == 1
    val activeColor by animateColorAsState(
        targetValue = if (alert) Color(0xFFE14C3C) else Color(0xFF138A5B),
        label = "signalColor",
    )
    val ringWidth by animateFloatAsState(
        targetValue = if (alert) 18f else 10f,
        label = "signalRing",
    )

    Card(
        modifier = Modifier.fillMaxWidth().testTag("signal_card"),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(24.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(190.dp)) {
                // Дуга и цвет дают дополнительный визуальный канал, но не заменяют исходное 0/1.
                Canvas(Modifier.fillMaxSize()) {
                    drawCircle(color = activeColor.copy(alpha = 0.10f))
                    drawArc(
                        color = activeColor,
                        startAngle = 135f,
                        sweepAngle = 270f,
                        useCenter = false,
                        style = Stroke(width = ringWidth, cap = StrokeCap.Round),
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = state.lastSignal?.toString() ?: "—",
                        fontSize = 64.sp,
                        fontWeight = FontWeight.Black,
                        color = if (state.lastSignal == null) Color(0xFF87938F) else activeColor,
                        modifier = Modifier.testTag("signal_value"),
                    )
                    // Это подпись источника, а не трактовка препятствия; она не меняется от сигнала.
                    Text("сигнал ESP32", color = Color(0xFF66736F), fontSize = 13.sp)
                }
            }
            // Счётчики полезны при испытаниях: видно, идут ли пакеты и меняется ли состояние,
            // даже когда звук выключен или на входе долго держится одно значение.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                Metric("Пакетов", state.samplesReceived.toString())
                Metric("Переключений", state.signalChanges.toString())
            }
            HorizontalDivider(color = Color(0xFFE2E9E6))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Звуковой сигнал", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Воспроизводится как медиа — в подключённых наушниках",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF66736F),
                    )
                }
                Switch(
                    checked = state.audioEnabled,
                    onCheckedChange = onAudioEnabledChange,
                    modifier = Modifier.testTag("audio_switch"),
                )
            }
        }
    }
}

@Composable
private fun Metric(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, fontWeight = FontWeight.Bold, fontSize = 22.sp, color = Color(0xFF123C33))
        Text(label, style = MaterialTheme.typography.bodySmall, color = Color(0xFF66736F))
    }
}

@Composable
private fun DeviceSection(
    state: BleUiState,
    onScan: () -> Unit,
    onStopScan: () -> Unit,
    onConnect: (String) -> Unit,
) {
    // Ручной MAC держу только в локальном состоянии формы. В глобальный state он попадёт после
    // валидации и попытки подключения — незачем загрязнять контроллер каждым введённым символом.
    var manualAddress by remember { mutableStateOf("") }
    Card(
        modifier = Modifier.fillMaxWidth().testTag("device_section"),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(24.dp),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Подключение", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(
                "ESP32 не нужно сопрягать в настройках телефона. Найдите её здесь и выберите из списка.",
                color = Color(0xFF52615D),
            )
            Button(
                onClick = if (state.isScanning) onStopScan else onScan,
                modifier = Modifier.fillMaxWidth().height(52.dp).testTag("scan_button"),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF176B58)),
            ) {
                Text(if (state.isScanning) "Остановить поиск" else "Найти устройство", fontWeight = FontWeight.Bold)
            }

            // Контроллер уже отсортировал цель и убрал дубликаты; экран лишь ограничивает список,
            // чтобы десятки соседских BLE-устройств не растянули страницу до бесконечности.
            state.devices.take(8).forEach { device ->
                DeviceRow(device = device, onConnect = { onConnect(device.address) })
            }

            if (state.devices.isEmpty() && !state.isScanning) {
                Text(
                    "Включите трость и запустите поиск в течение первых секунд после включения.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF66736F),
                )
            }

            HorizontalDivider(color = Color(0xFFE2E9E6))
            // Ввод MAC оставлен как инженерный запасной путь, если реклама BLE не попала в scan.
            Text("Или введите MAC-адрес", fontWeight = FontWeight.SemiBold)
            OutlinedTextField(
                value = manualAddress,
                onValueChange = { manualAddress = it.take(17) },
                modifier = Modifier.fillMaxWidth().testTag("mac_input"),
                label = { Text("Например, AA:BB:CC:DD:EE:FF") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Ascii,
                    capitalization = KeyboardCapitalization.Characters,
                ),
            )
            OutlinedButton(
                onClick = { onConnect(manualAddress) },
                modifier = Modifier.fillMaxWidth().testTag("manual_connect_button"),
                enabled = manualAddress.isNotBlank(),
            ) {
                Text("Подключиться по MAC")
            }
        }
    }
}

@Composable
private fun DeviceRow(device: BleDeviceItem, onConnect: () -> Unit) {
    // Вероятную ESP32 подсвечиваю, но выбор не блокирую: имя BLE бывает пустым, а UUID иногда
    // не помещается в advertising packet. Жёсткий фильтр здесь только мешал бы диагностике.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (device.isLikelyTarget) Color(0xFFE4F3ED) else Color(0xFFF2F5F4))
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(if (device.isLikelyTarget) Color(0xFF176B58) else Color(0xFF76837F)),
            contentAlignment = Alignment.Center,
        ) {
            Text("BT", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(device.name, fontWeight = FontWeight.Bold)
            Text(
                "${device.address} · ${device.rssi} dBm",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF66736F),
            )
        }
        Button(onClick = onConnect, contentPadding = ButtonDefaults.ContentPadding) {
            Text("Выбрать")
        }
    }
}

@Preview(showBackground = true, widthDp = 412, heightDp = 915)
@Composable
private fun CaneAppPreview() {
    // Preview не трогает настоящий Bluetooth: подсовываю детерминированный state для вёрстки.
    MyApplicationTheme(dynamicColor = false) {
        CaneApp(
            state = BleUiState(
                connectionPhase = ConnectionPhase.CONNECTED,
                connectedName = "NimBLE-Stream",
                connectedAddress = "AA:BB:CC:DD:EE:FF",
                lastSignal = 1,
                samplesReceived = 124,
                signalChanges = 9,
                message = "Получен сигнал 1",
            ),
            onScan = {},
            onStopScan = {},
            onConnect = {},
            onDisconnect = {},
            onAudioEnabledChange = {},
        )
    }
}

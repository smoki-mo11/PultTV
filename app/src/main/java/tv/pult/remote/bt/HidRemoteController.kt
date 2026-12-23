package tv.pult.remote.bt

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Телефон как Bluetooth HID-устройство: клавиатура + Consumer Control.
 *
 * Телевизор (в том числе Яндекс ТВ с Алисой, где нет Google TV Remote и ADB
 * выключен по умолчанию) видит телефон как обычный Bluetooth-пульт/клавиатуру
 * и обрабатывает стандартные HID-отчёты через свой Generic.kl.
 *
 * Живёт в Application и переживает пересоздание Activity, пока приложение
 * в режиме Bluetooth-пульта.
 */
class HidRemoteController(context: Context) {

    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val _state = MutableStateFlow<HidState>(HidState.Idle)
    val state: StateFlow<HidState> = _state.asStateFlow()

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sendMutex = Mutex()
    private var discoverableJob: Job? = null
    private var watchdogJob: Job? = null
    private var retryJob: Job? = null
    private var connectWatchJob: Job? = null
    private var connectJob: Job? = null
    private var connectRounds = 0
    private var registerAttempts = 0
    private var attemptSeq = 0
    private var activeAttempt = 0
    private var activeCallback: BluetoothHidDevice.Callback? = null

    private var started = false
    private var registered = false
    private var hidDevice: BluetoothHidDevice? = null

    // Сколько Activity приложения сейчас видно на экране. На Android 15+ система
    // снимает HID-регистрацию, как только процесс перестаёт быть видимым, и не
    // разрешает registerApp() из фона — поэтому регистрируемся только при
    // visibleHosts > 0 и повторяем регистрацию при возврате в приложение.
    private var visibleHosts = 0
    // Вторая попытка идёт с упрощённым дескриптором (без геймпада): на случай,
    // если прошивка не принимает составной дескриптор с тремя коллекциями.
    private var useSimpleDescriptor = false
    private var lastFailReason = REASON_UNKNOWN

    // Краткая диагностика последней попытки — попадает в текст ошибки, чтобы
    // по одному скриншоту было видно, на какой стадии всё остановилось.
    private var diagService = DIAG_SERVICE_NONE
    private var diagRegister = DIAG_NOT_CALLED
    private var diagCallback = DIAG_NO_CALLBACK

    @Volatile
    private var connectedDevice: BluetoothDevice? = null

    val isConnected: Boolean
        get() = connectedDevice != null && hidDevice != null && registered

    /** Геймпад доступен, только если телефон зарегистрирован с полным дескриптором. */
    val supportsGamepad: Boolean
        get() = !useSimpleDescriptor

    // Следим за выключением/включением Bluetooth: после выключения стек
    // сбрасывает регистрацию HID-приложения, и её нужно повторить самим.
    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                        BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> onBluetoothOff()
                        BluetoothAdapter.STATE_ON -> onBluetoothOn()
                    }
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                    Log.d(TAG, "bond state changed -> $bond")
                    // Сопряжение могли завершить в настройках ТВ или телефона:
                    // после него сразу пробуем сами открыть HID-соединение.
                    if (bond == BluetoothDevice.BOND_BONDED && started && registered) {
                        startConnectLoop(reset = true)
                    }
                }
            }
        }
    }

    init {
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                bluetoothReceiver,
                IntentFilter().apply {
                    addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                    addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                },
                ContextCompat.RECEIVER_EXPORTED,
            )
        }
    }

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            val hid = proxy as? BluetoothHidDevice ?: return
            if (!started) {
                runCatching { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) }
                return
            }
            if (visibleHosts == 0) {
                // Приложение успело уйти с экрана, пока подключался профиль.
                runCatching { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) }
                registerFailedOrRetry()
                return
            }
            val attempt = activeAttempt
            val cb = activeCallback
            if (cb == null || hidDevice != null) {
                // Колбэк от старой/дублирующей привязки к профилю.
                runCatching { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) }
                return
            }
            hidDevice = hid

            val simple = useSimpleDescriptor
            diagService = DIAG_SERVICE_CONNECTED
            Log.i(TAG, "service connected: attempt=$attempt simple=$simple")
            val sdp = BluetoothHidDeviceAppSdpSettings(
                APP_NAME,
                APP_DESCRIPTION,
                APP_PROVIDER,
                HID_SUBCLASS,
                if (simple) HID_REPORT_DESCRIPTOR_SIMPLE else HID_REPORT_DESCRIPTOR,
            )

            val accepted = try {
                hid.registerApp(sdp, null, null, ContextCompat.getMainExecutor(appContext), cb)
            } catch (e: Exception) {
                Log.w(TAG, "registerApp failed", e)
                diagRegister = DIAG_ERROR
                false
            }
            if (accepted) {
                diagRegister = DIAG_ACCEPTED
                diagCallback = DIAG_WAITING
            } else if (diagRegister != DIAG_ERROR) {
                diagRegister = DIAG_REJECTED
            }
            Log.i(TAG, "registerApp accepted=$accepted")

            if (!accepted && started && activeAttempt == attempt) {
                Log.w(TAG, "registerApp rejected by stack")
                lastFailReason = REASON_REJECTED
                registerFailedOrRetry()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            Log.w(TAG, "HID profile service disconnected")
            diagService = DIAG_SERVICE_LOST
            hidDevice = null
            connectedDevice = null
            registered = false
            if (started) {
                val enabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
                if (enabled) {
                    lastFailReason = REASON_SERVICE_LOST
                    registerFailedOrRetry()
                } else {
                    _state.value = HidState.BluetoothOff
                }
            }
        }
    }

    // Создаётся на каждую попытку регистрации: колбэки от старой попытки
    // (например, запоздавший unregisterApp) не должны ломать новую.
    // Лениво по той же причине: на Android 8.x класса BluetoothHidDevice ещё нет.
    private fun createCallback(attempt: Int): BluetoothHidDevice.Callback = object : BluetoothHidDevice.Callback() {
        private fun isCurrent(): Boolean = started && attempt == activeAttempt

        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            if (!isCurrent()) return
            Log.i(
                TAG,
                "onAppStatusChanged registered=$registered plugged=${pluggedDevice?.let { deviceName(it) }} simple=$useSimpleDescriptor",
            )
            diagCallback = if (registered) DIAG_SUCCESS else DIAG_REFUSED
            if (!registered) {
                this@HidRemoteController.registered = false
                lastFailReason = REASON_CALLBACK
                registerFailedOrRetry()
                return
            }
            this@HidRemoteController.registered = true
            watchdogJob?.cancel()
            watchdogJob = null
            retryJob?.cancel()
            retryJob = null
            registerAttempts = 0
            if (pluggedDevice != null) {
                connectedDevice = pluggedDevice
                connectWatchJob?.cancel()
                connectWatchJob = null
                cancelConnectLoop()
                _state.value = HidState.Connected(deviceName(pluggedDevice))
            } else {
                if (connectedDevice == null) _state.value = HidState.Ready
                // Телевизор мог быть сопряжён раньше (в настройках ТВ или телефона),
                // поэтому телефон сам инициирует HID-подключение к сопряжённому ТВ.
                startConnectLoop(reset = true)
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            if (!isCurrent() || !registered) return
            Log.d(TAG, "onConnectionStateChanged state=$state device=${deviceName(device)}")
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedDevice = device
                    connectWatchJob?.cancel()
                    connectWatchJob = null
                    cancelConnectLoop()
                    _state.value = HidState.Connected(deviceName(device))
                }

                BluetoothProfile.STATE_CONNECTING -> {
                    connectedDevice = null
                    _state.value = HidState.Connecting(deviceName(device))
                    watchConnecting()
                }

                BluetoothProfile.STATE_DISCONNECTED, BluetoothProfile.STATE_DISCONNECTING -> {
                    val wasConnected = connectedDevice == device
                    if (connectedDevice == device) connectedDevice = null
                    connectWatchJob?.cancel()
                    connectWatchJob = null
                    if (_state.value !is HidState.Error) _state.value = HidState.Ready
                    if (started && registered) startConnectLoop(reset = wasConnected)
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            if (!isCurrent()) return
            val hid = hidDevice ?: return
            try {
                hid.replyReport(device, type, id, ByteArray(bufferSize.coerceAtLeast(0)))
            } catch (_: Exception) {
                // Хост повторит запрос или переподключится.
            }
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            // Телевизор может присылать LED-отчёт клавиатуры — светодиодов у нас нет.
        }

        override fun onSetProtocol(device: BluetoothDevice, protocol: Byte) {
            // Короткие отчёты работают в любом протоколе.
        }

        override fun onInterruptData(device: BluetoothDevice, reportId: Byte, data: ByteArray) = Unit

        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            if (!isCurrent()) return
            connectedDevice = null
            connectWatchJob?.cancel()
            connectWatchJob = null
            if (registered && _state.value !is HidState.Error) {
                _state.value = HidState.Ready
                startConnectLoop(reset = true)
            }
        }
    }

    fun start() {
        if (started) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            _state.value = HidState.Unsupported
            return
        }
        if (!hasConnectPermission() || !hasAdvertisePermission()) {
            _state.value = HidState.PermissionRequired
            return
        }

        val bluetoothAdapter = adapter
        if (bluetoothAdapter == null) {
            _state.value = HidState.Unsupported
            return
        }

        val enabled = try {
            bluetoothAdapter.isEnabled
        } catch (_: Exception) {
            false
        }
        if (!enabled) {
            _state.value = HidState.BluetoothOff
            return
        }

        started = true
        registerAttempts = 0
        useSimpleDescriptor = false
        lastFailReason = REASON_UNKNOWN
        beginRegister()
    }

    fun restart() {
        stop()
        start()
    }

    /**
     * Вызывается из Activity.onStart(): экран приложения стал видимым.
     * На Android 15+ регистрировать HID-приложение можно только на экране,
     * поэтому откладываем/повторяем регистрацию именно здесь.
     */
    fun onHostVisible() {
        visibleHosts += 1
        if (visibleHosts > 1) return
        Log.i(TAG, "host became visible (state=${_state.value})")
        maybeRegisterOnForeground(resetAttempts = true)
    }

    /** Вызывается из Activity.onStop(): этот экран больше не виден. */
    fun onHostHidden() {
        visibleHosts = (visibleHosts - 1).coerceAtLeast(0)
        if (visibleHosts == 0) Log.i(TAG, "host hidden (state=${_state.value})")
    }

    /** Вызывается из Activity.onResume(): экран точно на переднем плане. */
    fun onHostResume() {
        maybeRegisterOnForeground(resetAttempts = true)
    }

    private fun maybeRegisterOnForeground(resetAttempts: Boolean) {
        if (!started || visibleHosts == 0) return
        if (registered) return
        if (_state.value is HidState.Error) return
        if (retryJob?.isActive == true) return
        // Регистрация уже идёт и сторожевой таймер запущен — не мешаем.
        if (watchdogJob?.isActive == true) return
        if (resetAttempts) registerAttempts = 0
        Log.i(TAG, "foreground: starting HID registration (state=${_state.value})")
        beginRegister()
    }

    /**
     * Пробует подключиться к уже сопряжённому телевизору.
     * Нужно, если пару создали в настройках ТВ/телефона до запуска пульта:
     * Android TV сам может не инициировать HID-подключение.
     */
    fun connectNow() {
        if (!started || !registered || connectedDevice != null) return
        if (_state.value is HidState.Connecting) return
        startConnectLoop(reset = true)
    }

    fun stop() {
        started = false
        registerAttempts = 0
        useSimpleDescriptor = false
        lastFailReason = REASON_UNKNOWN
        activeAttempt = ++attemptSeq
        activeCallback = null
        discoverableJob?.cancel()
        discoverableJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        retryJob?.cancel()
        retryJob = null
        connectWatchJob?.cancel()
        connectWatchJob = null
        cancelConnectLoop()
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        closeProxy()
        connectedDevice = null
        _state.value = HidState.Idle
    }

    /**
     * Запрашивает HID-профиль и регистрирует приложение-пульт.
     * Стек Bluetooth иногда не присылает ответ (например, после сопряжения
     * через системные настройки или на некоторых прошивках), поэтому попытка
     * ограничена по времени и повторяется, а затем показывается ошибка
     * вместо бесконечной загрузки.
     */
    private fun beginRegister() {
        if (!started) return
        retryJob?.cancel()
        retryJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        diagService = DIAG_SERVICE_NONE
        diagRegister = DIAG_NOT_CALLED
        diagCallback = DIAG_NO_CALLBACK
        if (visibleHosts == 0) {
            // На Android 15+ registerApp() из фона отклоняется, а система ещё и
            // сама снимает регистрацию у невидимого приложения. Дождёмся
            // onHostVisible()/onHostResume() и не тратим попытки впустую.
            Log.i(TAG, "beginRegister deferred: host is not visible")
            _state.value = HidState.Registering
            return
        }
        registerAttempts += 1
        // Первая попытка — полный дескриптор (пульт + клавиатура + геймпад),
        // следующие — упрощённый (пульт + клавиатура), если прошивка не приняла полный.
        useSimpleDescriptor = registerAttempts > 1
        val attempt = ++attemptSeq
        activeAttempt = attempt
        val cb = createCallback(attempt)
        activeCallback = cb
        Log.i(TAG, "beginRegister attempt=$attempt simple=$useSimpleDescriptor")
        _state.value = HidState.Registering
        watchdogJob = scope.launch {
            delay(REGISTER_TIMEOUT_MS)
            if (started && activeAttempt == attempt && _state.value is HidState.Registering) {
                Log.w(TAG, "registration timeout (attempt $attempt)")
                lastFailReason = REASON_TIMEOUT
                registerFailedOrRetry()
            }
        }
        val requested = try {
            adapter?.getProfileProxy(appContext, serviceListener, BluetoothProfile.HID_DEVICE) ?: false
        } catch (e: Exception) {
            Log.w(TAG, "getProfileProxy failed", e)
            false
        }
        if (!requested) {
            Log.w(TAG, "getProfileProxy returned false")
            lastFailReason = REASON_PROXY
            registerFailedOrRetry()
        }
    }

    private fun registerFailedOrRetry() {
        if (!started) return
        watchdogJob?.cancel()
        watchdogJob = null
        cancelConnectLoop()
        // Инвалидируем колбэки текущей попытки до закрытия прокси.
        activeAttempt = ++attemptSeq
        activeCallback = null
        closeProxy()
        connectedDevice = null
        if (visibleHosts == 0) {
            // Приложение ушло в фон или экран выключился: на Android 15+ система
            // сама сняла HID-регистрацию. Не показываем ошибку и не тратим попытки —
            // зарегистрируемся заново, когда приложение вернётся на экран.
            Log.i(TAG, "registration paused: host hidden (reason=$lastFailReason)")
            registerAttempts = 0
            retryJob?.cancel()
            retryJob = null
            if (_state.value !is HidState.Idle) _state.value = HidState.Idle
            return
        }
        if (registerAttempts < MAX_REGISTER_ATTEMPTS) {
            Log.i(TAG, "registration retry scheduled (reason=$lastFailReason, attempt=$registerAttempts)")
            retryJob?.cancel()
            retryJob = scope.launch {
                delay(RETRY_DELAY_MS)
                if (started) beginRegister()
            }
        } else {
            started = false
            registerAttempts = 0
            val reason = lastFailReason
            val diag = diagSummary()
            Log.w(TAG, "registration failed permanently: reason=$reason ($diag)")
            _state.value = HidState.Error(registerFailedMessage(reason, diag))
        }
    }

    /** Если подключение «зависло» в состоянии Connecting, возвращаем Ready. */
    private fun watchConnecting() {
        connectWatchJob?.cancel()
        val attempt = activeAttempt
        connectWatchJob = scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (started && activeAttempt == attempt && registered &&
                connectedDevice == null && _state.value is HidState.Connecting
            ) {
                Log.w(TAG, "connection timeout, back to Ready")
                _state.value = HidState.Ready
            }
        }
    }

    private fun onBluetoothOff() {
        watchdogJob?.cancel()
        watchdogJob = null
        retryJob?.cancel()
        retryJob = null
        connectWatchJob?.cancel()
        connectWatchJob = null
        cancelConnectLoop()
        discoverableJob?.cancel()
        discoverableJob = null
        activeAttempt = ++attemptSeq
        activeCallback = null
        closeProxy()
        connectedDevice = null
        registered = false
        if (started) {
            _state.value = HidState.BluetoothOff
        } else if (_state.value !is HidState.Idle) {
            _state.value = HidState.Idle
        }
    }

    private fun onBluetoothOn() {
        if (!started) return
        Log.i(TAG, "bluetooth turned on, re-registering")
        registerAttempts = 0
        useSimpleDescriptor = false
        lastFailReason = REASON_UNKNOWN
        beginRegister()
    }

    /** Вызывается после системного диалога «Сделать телефон видимым». */
    fun onDiscoverableResult(granted: Boolean) {
        if (!started) return
        if (connectedDevice != null) return
        if (!granted) {
            discoverableJob?.cancel()
            discoverableJob = null
            if (_state.value is HidState.Discoverable) _state.value = HidState.Ready
            return
        }
        if (!hasAdvertisePermission()) {
            _state.value = HidState.PermissionRequired
            return
        }

        _state.value = HidState.Discoverable
        startConnectLoop(reset = true)
        discoverableJob?.cancel()
        discoverableJob = scope.launch {
            delay(DISCOVERABLE_SECONDS * 1_000L)
            if (_state.value is HidState.Discoverable) _state.value = HidState.Ready
        }
    }

    /**
     * Раз в несколько секунд пробует открыть HID-соединение с сопряжёнными
     * устройствами, кроме телефонов. Android TV часто сам не подключает телефон
     * как пульт, особенно если пару создали вне меню «Добавить аксессуар».
     */
    private fun startConnectLoop(reset: Boolean = false) {
        if (!started || !registered || connectedDevice != null) return
        if (reset) connectRounds = 0
        if (connectJob?.isActive == true) return
        connectJob = scope.launch {
            while (started && registered && connectedDevice == null && connectRounds < MAX_CONNECT_ROUNDS) {
                if (_state.value is HidState.Ready || _state.value is HidState.Discoverable) {
                    val hid = hidDevice
                    val bluetoothAdapter = adapter
                    if (hid == null || bluetoothAdapter == null) break
                    val bonded = try {
                        bluetoothAdapter.bondedDevices
                    } catch (e: Exception) {
                        Log.w(TAG, "bondedDevices failed", e)
                        emptySet()
                    }
                    if (bonded.isNotEmpty()) {
                        connectRounds += 1
                        for (device in bonded) {
                            if (!isLikelyHost(device)) continue
                            val ok = try {
                                hid.connect(device)
                            } catch (e: Exception) {
                                Log.w(TAG, "connect failed", e)
                                false
                            }
                            Log.d(TAG, "connect(${deviceName(device)}) -> $ok (round $connectRounds)")
                        }
                    } else {
                        Log.d(TAG, "no bonded devices yet")
                    }
                }
                delay(CONNECT_RETRY_MS)
            }
            Log.d(TAG, "connect loop finished rounds=$connectRounds")
        }
    }

    private fun cancelConnectLoop() {
        connectJob?.cancel()
        connectJob = null
        connectRounds = 0
    }

    private fun isLikelyHost(device: BluetoothDevice): Boolean {
        val major = try {
            device.bluetoothClass?.majorDeviceClass
        } catch (_: Exception) {
            null
        }
        // Не пытаемся подключать другие телефоны как HID-хосты.
        return major != BluetoothClass.Device.Major.PHONE
    }

    /** Досрочно выключает видимость телефона для сопряжения. */
    fun cancelDiscoverable() {
        discoverableJob?.cancel()
        discoverableJob = null
        stopSystemDiscoverability()
        if (_state.value is HidState.Discoverable) _state.value = HidState.Ready
    }

    /**
     * Отправляет состояние геймпада без задержек и удержаний: стики и кнопки
     * должны обновляться как можно чаще. Вызывать с главного потока.
     */
    fun sendGamepad(state: HidReports.GamepadState): Boolean {
        val device = connectedDevice ?: return false
        val hid = hidDevice ?: return false
        if (!registered || useSimpleDescriptor) return false
        return try {
            hid.sendReport(
                device,
                HidReports.GAMEPAD_REPORT_ID,
                HidReports.gamepad(state),
            )
        } catch (_: Exception) {
            false
        }
    }

    /** Отправляет одну кнопку. onDone вызывается на главном потоке. */
    fun send(command: HidCommand, onDone: ((Boolean) -> Unit)? = null) {
        val device = connectedDevice
        val hid = hidDevice
        if (device == null || hid == null) {
            onDone?.invoke(false)
            return
        }
        scope.launch {
            val ok = sendMutex.withLock { sendLocked(hid, device, command) }
            if (ok && _state.value is HidState.Error) {
                _state.value = HidState.Connected(deviceName(device))
            }
            onDone?.invoke(ok)
        }
    }

    /**
     * Печатает ASCII-текст как HID-клавиатура. Не-ASCII символы должны быть
     * отфильтрованы вызывающей стороной (см. HidReports.charToStroke).
     */
    fun typeText(text: String, submit: Boolean, onDone: ((Boolean) -> Unit)? = null) {
        val device = connectedDevice
        val hid = hidDevice
        if (device == null || hid == null) {
            onDone?.invoke(false)
            return
        }
        val strokes = text.mapNotNull { HidReports.charToStroke(it) }
        if (text.isNotEmpty() && strokes.isEmpty()) {
            onDone?.invoke(false)
            return
        }
        scope.launch {
            val ok = sendMutex.withLock {
                var allOk = true
                for (stroke in strokes) {
                    val sent = tapKeyboard(hid, device, stroke.usage, stroke.modifiers, CHAR_HOLD_MS)
                    if (!sent) {
                        allOk = false
                        break
                    }
                    delay(CHAR_GAP_MS)
                }
                if (allOk && submit) {
                    allOk = tapKeyboard(hid, device, ENTER_USAGE, 0, KEY_HOLD_MS)
                }
                allOk
            }
            onDone?.invoke(ok)
        }
    }

    private suspend fun sendLocked(
        hid: BluetoothHidDevice,
        device: BluetoothDevice,
        command: HidCommand,
    ): Boolean = when (command) {
        is HidCommand.Consumer -> tapConsumer(hid, device, command.usage, KEY_HOLD_MS)
        is HidCommand.Keyboard -> tapKeyboard(hid, device, command.usage, command.modifiers, KEY_HOLD_MS)
        is HidCommand.LongPress -> when (val inner = command.command) {
            is HidCommand.Consumer -> tapConsumer(hid, device, inner.usage, command.holdMs)
            is HidCommand.Keyboard -> tapKeyboard(hid, device, inner.usage, inner.modifiers, command.holdMs)
            is HidCommand.LongPress -> sendLocked(hid, device, inner)
        }
    }

    private suspend fun tapConsumer(
        hid: BluetoothHidDevice,
        device: BluetoothDevice,
        usage: Int,
        holdMs: Long,
    ): Boolean {
        return try {
            val down = hid.sendReport(device, HidReports.CONSUMER_REPORT_ID, HidReports.consumer(usage))
            delay(holdMs)
            val up = hid.sendReport(device, HidReports.CONSUMER_REPORT_ID, HidReports.CONSUMER_RELEASE)
            down && up
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun tapKeyboard(
        hid: BluetoothHidDevice,
        device: BluetoothDevice,
        usage: Int,
        modifiers: Int,
        holdMs: Long,
    ): Boolean {
        return try {
            val down = hid.sendReport(device, HidReports.KEYBOARD_REPORT_ID, HidReports.keyboard(usage, modifiers))
            delay(holdMs)
            val up = hid.sendReport(device, HidReports.KEYBOARD_REPORT_ID, HidReports.KEYBOARD_RELEASE)
            down && up
        } catch (_: Exception) {
            false
        }
    }

    private fun closeProxy() {
        val hid = hidDevice
        val wasRegistered = registered
        // Сначала отцепляем ссылки: колбэк unregisterApp не должен вернуть нас сюда же.
        hidDevice = null
        registered = false
        if (hid != null) {
            // unregisterApp() нужен ВСЕГДА, а не только после успешной регистрации:
            // на Android 15+ при ошибке native-регистрации HidDeviceService оставляет
            // mUserUid занятым, и все следующие registerApp() отклоняются с
            // «another app is registered» до перезапуска Bluetooth.
            val unregistered = runCatching { hid.unregisterApp() }.getOrDefault(false)
            Log.d(TAG, "closeProxy wasRegistered=$wasRegistered unregisterApp=$unregistered")
            runCatching { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) }
        }
    }

    private fun stopSystemDiscoverability() {
        val bluetoothAdapter = adapter ?: return
        if (!hasConnectPermission()) return
        if (trySetScanMode(bluetoothAdapter, withDuration = false)) return
        trySetScanMode(bluetoothAdapter, withDuration = true)
    }

    private fun trySetScanMode(bluetoothAdapter: BluetoothAdapter, withDuration: Boolean): Boolean {
        return try {
            val method = if (withDuration) {
                BluetoothAdapter::class.java.getMethod(
                    "setScanMode",
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                )
            } else {
                BluetoothAdapter::class.java.getMethod(
                    "setScanMode",
                    Int::class.javaPrimitiveType!!,
                )
            }
            if (withDuration) {
                method.invoke(bluetoothAdapter, BluetoothAdapter.SCAN_MODE_CONNECTABLE, 0)
            } else {
                method.invoke(bluetoothAdapter, BluetoothAdapter.SCAN_MODE_CONNECTABLE)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun deviceName(device: BluetoothDevice): String = try {
        device.name ?: device.address
    } catch (_: Exception) {
        try {
            device.address
        } catch (_: Exception) {
            "Bluetooth-телевизор"
        }
    }

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED

    private fun hasAdvertisePermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_ADVERTISE,
            ) == PackageManager.PERMISSION_GRANTED

    private fun diagSummary(): String {
        val callbackText = when (diagCallback) {
            DIAG_SUCCESS -> "получен"
            DIAG_REFUSED -> "отказ"
            DIAG_WAITING -> "не пришёл"
            else -> "не было"
        }
        return "служба: $diagService, запрос: $diagRegister, ответ: $callbackText"
    }

    companion object {
        const val DISCOVERABLE_SECONDS = 120

        private const val APP_NAME = "Пульт для ТВ"
        private const val APP_DESCRIPTION = "Bluetooth-пульт и клавиатура"
        private const val APP_PROVIDER = "PultTV"
        private const val HID_SUBCLASS: Byte = -64 // 0xC0, keyboard + consumer control
        private const val TAG = "PultTV-HID"
        private const val REGISTER_TIMEOUT_MS = 8_000L
        private const val RETRY_DELAY_MS = 1_000L
        private const val MAX_REGISTER_ATTEMPTS = 3
        private const val CONNECT_TIMEOUT_MS = 20_000L
        private const val CONNECT_RETRY_MS = 4_000L
        private const val MAX_CONNECT_ROUNDS = 12
        private const val KEY_HOLD_MS = 35L
        private const val CHAR_HOLD_MS = 16L
        private const val CHAR_GAP_MS = 18L
        private const val ENTER_USAGE = 0x28

        // Причины последней неудачной регистрации (попадают в текст ошибки).
        private const val REASON_UNKNOWN = "unknown"
        private const val REASON_PROXY = "proxy"
        private const val REASON_REJECTED = "rejected"
        private const val REASON_CALLBACK = "callback"
        private const val REASON_TIMEOUT = "timeout"
        private const val REASON_SERVICE_LOST = "service"

        // Этапы последней попытки регистрации — для диагностики по скриншоту.
        private const val DIAG_SERVICE_NONE = "нет"
        private const val DIAG_SERVICE_CONNECTED = "подключена"
        private const val DIAG_SERVICE_LOST = "потеряна"
        private const val DIAG_NOT_CALLED = "не отправлялся"
        private const val DIAG_ACCEPTED = "принят"
        private const val DIAG_REJECTED = "отклонён"
        private const val DIAG_ERROR = "ошибка"
        private const val DIAG_NO_CALLBACK = "не было"
        private const val DIAG_WAITING = "ждём"
        private const val DIAG_SUCCESS = "получен"
        private const val DIAG_REFUSED = "отказ"

        private const val MSG_REGISTER_FAILED =
            "Не удалось зарегистрировать Bluetooth-пульт. Перезапусти Bluetooth на телефоне и попробуй ещё раз. " +
                "Если телефон уже сопряжён с телевизором через настройки Bluetooth, удали пару на ТВ и сопряги заново из меню ТВ «Добавить аксессуар»."

        private fun registerFailedMessage(reason: String, diag: String): String {
            val base = when (reason) {
                REASON_PROXY ->
                    "Не удалось зарегистрировать Bluetooth-пульт: система Bluetooth не дала доступ к профилю HID-пульта. " +
                        "Перезапусти Bluetooth на телефоне и попробуй ещё раз."

                REASON_REJECTED ->
                    "Не удалось зарегистрировать Bluetooth-пульт: система отклонила регистрацию. " +
                        "Держи приложение открытым на экране — на Android 15–16 пульт регистрируется, только пока приложение видно; " +
                        "если открыто другое приложение-пульт, закрой его. Перезапусти Bluetooth и попробуй ещё раз."

                REASON_CALLBACK ->
                    "Не удалось зарегистрировать Bluetooth-пульт: телефон не принял HID-профиль. " +
                        "Перезапусти Bluetooth на телефоне и попробуй ещё раз; если не поможет — похоже, прошивка не поддерживает режим Bluetooth-пульта."

                REASON_TIMEOUT ->
                    "Не удалось зарегистрировать Bluetooth-пульт: Bluetooth-стек телефона не ответил вовремя. " +
                        "Перезапусти Bluetooth на телефоне и попробуй ещё раз; если не поможет — проверь, не занят ли Bluetooth другим пультом или приложением."

                REASON_SERVICE_LOST ->
                    "Не удалось зарегистрировать Bluetooth-пульт: служба Bluetooth недоступна. " +
                        "Перезапусти Bluetooth на телефоне и попробуй ещё раз."

                else -> MSG_REGISTER_FAILED
            }
            return "$base (код: $reason; $diag)"
        }

        /**
         * Упрощённый HID-дескриптор (запасной вариант, если прошивка не принимает
         * составной с геймпадом):
         *   Report ID 1 — загрузочная клавиатура с 6-key rollover;
         *   Report ID 2 — 16-битный Consumer Control.
         */
        private val HID_REPORT_DESCRIPTOR_SIMPLE: ByteArray = descriptor(
            0x05, 0x01,             // Usage Page (Generic Desktop)
            0x09, 0x06,             // Usage (Keyboard)
            0xA1, 0x01,             // Collection (Application)
            0x85, 0x01,             //   Report ID (1)
            0x05, 0x07,             //   Usage Page (Keyboard/Keypad)
            0x19, 0xE0,             //   Usage Minimum (224)
            0x29, 0xE7,             //   Usage Maximum (231)
            0x15, 0x00,             //   Logical Minimum (0)
            0x25, 0x01,             //   Logical Maximum (1)
            0x75, 0x01,             //   Report Size (1)
            0x95, 0x08,             //   Report Count (8)
            0x81, 0x02,             //   Input (Data,Var,Abs)
            0x75, 0x08,             //   Report Size (8)
            0x95, 0x01,             //   Report Count (1)
            0x81, 0x01,             //   Input (Const)
            0x05, 0x08,             //   Usage Page (LEDs)
            0x19, 0x01,             //   Usage Minimum (1)
            0x29, 0x05,             //   Usage Maximum (5)
            0x75, 0x01,             //   Report Size (1)
            0x95, 0x05,             //   Report Count (5)
            0x91, 0x02,             //   Output (Data,Var,Abs)
            0x75, 0x03,             //   Report Size (3)
            0x95, 0x01,             //   Report Count (1)
            0x91, 0x01,             //   Output (Const)
            0x05, 0x07,             //   Usage Page (Keyboard/Keypad)
            0x19, 0x00,             //   Usage Minimum (0)
            0x29, 0x65,             //   Usage Maximum (101)
            0x15, 0x00,             //   Logical Minimum (0)
            0x25, 0x65,             //   Logical Maximum (101)
            0x75, 0x08,             //   Report Size (8)
            0x95, 0x06,             //   Report Count (6)
            0x81, 0x00,             //   Input (Data,Array,Abs)
            0xC0,                   // End Collection
            0x05, 0x0C,             // Usage Page (Consumer)
            0x09, 0x01,             // Usage (Consumer Control)
            0xA1, 0x01,             // Collection (Application)
            0x85, 0x02,             //   Report ID (2)
            0x15, 0x00,             //   Logical Minimum (0)
            0x26, 0xFF, 0x03,       //   Logical Maximum (1023)
            0x19, 0x00,             //   Usage Minimum (0)
            0x2A, 0xFF, 0x03,       //   Usage Maximum (1023)
            0x75, 0x10,             //   Report Size (16)
            0x95, 0x01,             //   Report Count (1)
            0x81, 0x00,             //   Input (Data,Array,Abs)
            0xC0,                   // End Collection
        )

        /**
         * Полный составной HID-дескриптор:
         *   Report ID 1 — загрузочная клавиатура с 6-key rollover;
         *   Report ID 2 — 16-битный Consumer Control;
         *   Report ID 3 — геймпад (16 кнопок, hat, 4 оси).
         */
        private val HID_REPORT_DESCRIPTOR: ByteArray = HID_REPORT_DESCRIPTOR_SIMPLE + descriptor(
            // Report ID 3 — стандартный геймпад: 16 кнопок, hat, 4 оси.
            0x05, 0x01,             // Usage Page (Generic Desktop)
            0x09, 0x05,             // Usage (Game Pad)
            0xA1, 0x01,             // Collection (Application)
            0x85, 0x03,             //   Report ID (3)
            0x05, 0x09,             //   Usage Page (Button)
            0x19, 0x01,             //   Usage Minimum (1)
            0x29, 0x10,             //   Usage Maximum (16)
            0x15, 0x00,             //   Logical Minimum (0)
            0x25, 0x01,             //   Logical Maximum (1)
            0x75, 0x01,             //   Report Size (1)
            0x95, 0x10,             //   Report Count (16)
            0x81, 0x02,             //   Input (Data,Var,Abs)
            0x05, 0x01,             //   Usage Page (Generic Desktop)
            0x09, 0x39,             //   Usage (Hat switch)
            0x15, 0x00,             //   Logical Minimum (0)
            0x25, 0x07,             //   Logical Maximum (7)
            0x35, 0x00,             //   Physical Minimum (0)
            0x46, 0x3B, 0x01,       //   Physical Maximum (315)
            0x65, 0x14,             //   Unit (English Rotation, degrees)
            0x75, 0x04,             //   Report Size (4)
            0x95, 0x01,             //   Report Count (1)
            0x81, 0x42,             //   Input (Data,Var,Abs,Null)
            0x75, 0x04,             //   Report Size (4)
            0x95, 0x01,             //   Report Count (1)
            0x81, 0x03,             //   Input (Const,Var,Abs) — выравнивание
            0x05, 0x01,             //   Usage Page (Generic Desktop)
            0x09, 0x30,             //   Usage (X)
            0x09, 0x31,             //   Usage (Y)
            0x09, 0x32,             //   Usage (Z)
            0x09, 0x35,             //   Usage (Rz)
            0x15, 0x00,             //   Logical Minimum (0)
            0x26, 0xFF, 0x00,       //   Logical Maximum (255)
            0x75, 0x08,             //   Report Size (8)
            0x95, 0x04,             //   Report Count (4)
            0x81, 0x02,             //   Input (Data,Var,Abs)
            0xC0,                   // End Collection
        )

        private fun descriptor(vararg values: Int): ByteArray =
            ByteArray(values.size) { values[it].toByte() }
    }
}

sealed interface HidState {
    data object Idle : HidState
    data object BluetoothOff : HidState
    data object Unsupported : HidState
    data object PermissionRequired : HidState
    data object Registering : HidState
    data object Ready : HidState
    data object Discoverable : HidState
    data class Connecting(val name: String) : HidState
    data class Connected(val name: String) : HidState
    data class Error(val message: String) : HidState
}

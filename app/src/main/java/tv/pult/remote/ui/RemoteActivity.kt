package tv.pult.remote.ui

import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import tv.pult.remote.R
import tv.pult.remote.adb.AdbClient
import tv.pult.remote.adb.AdbGamepadClient
import tv.pult.remote.adb.KeyCode
import tv.pult.remote.atv.AtvNeedPairingException
import tv.pult.remote.atv.AtvNotConnectedException
import tv.pult.remote.atv.AtvPinMismatchException
import tv.pult.remote.atv.AtvRemoteClient
import tv.pult.remote.bt.HidKeyMap
import tv.pult.remote.bt.HidReports
import tv.pult.remote.bt.HidRemoteController
import tv.pult.remote.bt.HidState
import tv.pult.remote.data.AppCatalog
import tv.pult.remote.data.AppIconStore
import tv.pult.remote.data.AppInfo
import tv.pult.remote.data.DeviceStore
import tv.pult.remote.data.Session
import tv.pult.remote.databinding.ActivityRemoteBinding
import tv.pult.remote.net.AgentClient

class RemoteActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRemoteBinding
    private var adb: AdbClient? = null
    private var atv: AtvRemoteClient? = null
    private var atvMode = false
    private var hid: HidRemoteController? = null
    private var btMode = false
    private var hidJob: Job? = null

    // ADB-режим: виртуальный HID-геймпад на ТВ (настоящее устройство ввода).
    private var adbGamepad: AdbGamepadClient? = null

    // Настройки геймпада.
    private lateinit var gamepadPrefs: SharedPreferences
    private var gpVibration = true
    private var gpScalePref = 1f
    private var gpDeadZone = 0.14f
    private var gpOrientation = "landscape"

    // Режим расстановки кнопок: перетаскивание и размер каждой кнопки отдельно.
    private var gpEditMode = false
    private var gpEditSelected: String? = null
    private var gpEditBar: LinearLayout? = null
    private var gpEditTitle: TextView? = null
    private var gpEditSizeLabel: TextView? = null
    private var gpEditMinus: TextView? = null
    private var gpEditPlus: TextView? = null
    private var gpEditDragDownX = 0f
    private var gpEditDragDownY = 0f
    private var gpEditDragStartX = 0f
    private var gpEditDragStartY = 0f
    private var gpEditDragMoved = false
    private val gpEditOriginalForeground = HashMap<Int, Drawable?>()

    private var gamesFullscreen = false
    private var screenFullscreen = false
    private var miniPadScale = 1f
    private var lastGpToastAt = 0L

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (gpEditMode) {
                exitGamepadEdit()
                return
            }
            selectTab(0)
        }
    }

    // Состояние виртуального геймпада (Report ID 3 в Bluetooth HID).
    private var gpButtons = 0
    private var gpHat = HidReports.GAMEPAD_HAT_NEUTRAL
    private var gpDpad = 0
    private var gpLeftX = 128
    private var gpLeftY = 128
    private var gpRightX = 128
    private var gpRightY = 128

    // Режим «без отладки»: протокол Android TV Remote передаёт только коды
    // клавиш, поэтому кнопки геймпада и стики (как крестовина) уходят
    // событиями keyDown/keyUp. Очередь сохраняет порядок нажатий и отпусканий.
    private val atvGpEvents = Channel<Pair<Int, Boolean>>(Channel.UNLIMITED)
    private val atvGpPressed = mutableSetOf<Int>()
    private var atvStateListener: ((AtvRemoteClient.State) -> Unit)? = null
    private var reconnectJob: Job? = null
    private var iconJob: Job? = null
    private val agentLock = Mutex()
    private var lastLostToastAt = 0L
    private lateinit var store: DeviceStore

    private val appAdapter = AppAdapter { app -> launchApp(app) }
    private var appsLoaded = false
    private var isPlaying = false
    private var selectedTab = 0

    private var screenJob: Job? = null
    private var frameBitmap: android.graphics.Bitmap? = null
    private var lastFrameBlack = false
    private var touchDownX = 0f
    private var touchDownY = 0f

    private var padDragX = 0f
    private var padDragY = 0f
    private var padStartTx = 0f
    private var padStartTy = 0f

    @Volatile
    private var capturing = false

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
            if (!text.isNullOrBlank()) {
                binding.etText.setText(text)
                sendText(text)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        PultTheme.apply(this)
        super.onCreate(savedInstanceState)

        val atvClient = Session.atv
        val adbClient = Session.adb
        val hidClient = Session.hid
        if (Session.mode == Session.Mode.BT && hidClient != null) {
            hid = hidClient
            btMode = true
        } else if (Session.mode == Session.Mode.ATV && atvClient != null) {
            atv = atvClient
            atvMode = true
        } else if (adbClient != null) {
            adb = adbClient
        } else {
            Toast.makeText(this, "Нет подключения к приставке", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        store = DeviceStore(this)

        binding = ActivityRemoteBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding.tvTitle.text = Session.tvName

        gamepadPrefs = getSharedPreferences(GAMEPAD_PREFS, MODE_PRIVATE)
        loadGamepadSettings()
        onBackPressedDispatcher.addCallback(this, backCallback)
        setupGamepadInsets()

        binding.btnClose.setOnClickListener { finish() }
        binding.btnPower.setOnClickListener { confirmPower() }

        bindPad()
        bindTabs()
        bindText()
        bindApps()
        bindScreen()
        bindGamepad()

        if (btMode) {
            val controller = hid!!
            binding.tabGames.isVisible = controller.supportsGamepad
            updateGamepadUi()
            binding.connState.text =
                if (controller.isConnected) "Bluetooth подключено" else "Bluetooth: нет связи"
            binding.connState.setTextColor(
                pultColor(this, if (controller.isConnected) R.attr.pultGood else R.attr.pultBad)
            )
            binding.textHint.text =
                "Режим Bluetooth: телефон работает как Bluetooth-клавиатура. Можно печатать латиницу, цифры и символы; русский текст так не передаётся — скажи Алисе голосом на ТВ. «Поиск YouTube» в этом режиме недоступен."
            binding.btnYoutube.isVisible = false
            binding.btnVoice.isVisible = false
            binding.appsModeHint.isVisible = true
            binding.appsModeHint.text =
                "В режиме Bluetooth список приложений недоступен: запуск приложений работает только через ADB или Android TV Remote."
            binding.btnRefresh.isVisible = false
            binding.tabScreen.alpha = 0.4f
            binding.tabApps.alpha = 0.4f
            hidJob = lifecycleScope.launch {
                controller.state.collect { state ->
                    if (!isFinishing && !isDestroyed) onHidState(state)
                }
            }
        } else if (atvMode) {
            val client = atv!!
            client.autoReconnect = true
            binding.tabGames.isVisible = true
            updateGamepadUi()
            lifecycleScope.launch {
                for ((code, down) in atvGpEvents) {
                    val atvClient = atv ?: continue
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            if (down) atvClient.sendKeyDown(code) else atvClient.sendKeyUp(code)
                        }
                    }
                    if (result.isSuccess) connectionOk() else connectionLost()
                }
            }
            binding.textHint.text =
                "Сначала открой на телевизоре поле ввода (например, поиск). Текст отправляется напрямую через Android TV Remote — без агента и отладки. В некоторых приложениях (например, YouTube TV) поле недоступно — используй «Поиск YouTube»."
            binding.appsModeHint.isVisible = true
            binding.appsModeHint.text =
                "Режим без отладки: во вкладке «Приложения» доступны YouTube и Zona. Поиск видео в YouTube — через «Поиск YouTube»."
            binding.btnRefresh.isVisible = false
            binding.tabScreen.alpha = 0.4f
            val listener: (AtvRemoteClient.State) -> Unit = { state ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) onAtvState(state)
                }
            }
            atvStateListener = listener
            client.stateListener = listener
            onAtvState(client.state)
            if (!client.isReady && client.state == AtvRemoteClient.State.DISCONNECTED) {
                startAtvReconnectLoop(client)
            }
        } else {
            binding.connState.text = "ADB подключено"
            binding.connState.setTextColor(pultColor(this, R.attr.pultGood))
            binding.tabGames.isVisible = true
            val client = adbClient!!
            val gamepad = AdbGamepadClient(client, lifecycleScope)
            adbGamepad = gamepad
            lifecycleScope.launch {
                gamepad.state.collect {
                    if (!isFinishing && !isDestroyed) {
                        updateGamepadUi()
                        maybeToastGamepadError()
                    }
                }
            }
            gamepad.start()
        }

        selectTab(0)
        updateAgentStatus()
        ensureAgent()
    }

    private fun onHidState(state: HidState) {
        if (!btMode) return
        updateGamepadUi()
        when (state) {
            is HidState.Connected -> connectionOk()
            is HidState.Idle, is HidState.BluetoothOff, is HidState.Unsupported,
            is HidState.PermissionRequired, is HidState.Error, is HidState.Ready -> {
                if (!(hid?.isConnected == true)) {
                    binding.connState.text = "Bluetooth: нет связи"
                    binding.connState.setTextColor(pultColor(this, R.attr.pultBad))
                }
            }

            else -> Unit
        }
    }

    private fun onAtvState(state: AtvRemoteClient.State) {
        if (!atvMode) return
        if (state != AtvRemoteClient.State.CONNECTED) atvGpPressed.clear()
        updateGamepadUi()
        when (state) {
            AtvRemoteClient.State.CONNECTED -> connectionOk()
            AtvRemoteClient.State.CONNECTING -> {
                binding.connState.text = "Подключение к ТВ…"
                binding.connState.setTextColor(pultColor(this, R.attr.pultTextSecondary))
            }

            AtvRemoteClient.State.NEED_PAIRING, AtvRemoteClient.State.PIN_MISMATCH -> {
                binding.connState.text = "Нужно спарить заново"
                binding.connState.setTextColor(pultColor(this, R.attr.pultBad))
            }

            AtvRemoteClient.State.DISCONNECTED -> {
                binding.connState.text = "Нет связи с ТВ"
                binding.connState.setTextColor(pultColor(this, R.attr.pultBad))
            }
        }
    }

    private fun startAtvReconnectLoop(client: AtvRemoteClient) {
        reconnectJob?.cancel()
        reconnectJob = lifecycleScope.launch {
            while (!client.isReady && !isFinishing && !isDestroyed) {
                val result = withContext(Dispatchers.IO) { runCatching { client.connect() } }
                if (result.isSuccess) break
                val error = result.exceptionOrNull()
                if (error is AtvPinMismatchException || error is AtvNeedPairingException) break
                delay(3000)
            }
        }
    }

    // ---------------------------------------------------------------- пульт

    private fun bindPad() {
        press(binding.btnUp, KeyCode.UP)
        press(binding.btnDown, KeyCode.DOWN)
        press(binding.btnLeft, KeyCode.LEFT)
        press(binding.btnRight, KeyCode.RIGHT)
        press(binding.btnOk, KeyCode.CENTER)
        press(binding.btnBack, KeyCode.BACK)
        press(binding.btnHome, KeyCode.HOME)
        press(binding.btnMenu, KeyCode.MENU)
        press(binding.btnRecents, KeyCode.RECENTS)
        press(binding.btnVolUp, KeyCode.VOL_UP)
        press(binding.btnVolDown, KeyCode.VOL_DOWN)
        press(binding.btnMute, KeyCode.MUTE)
        press(binding.btnPrev, KeyCode.PREVIOUS)
        press(binding.btnNext, KeyCode.NEXT)

        binding.btnPlay.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            isPlaying = !isPlaying
            binding.btnPlay.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            sendKey(KeyCode.PLAY_PAUSE)
        }
        binding.btnKeyboard.setOnClickListener { selectTab(1) }

        // Мини-пульт на вкладке «Экран»: всё, кроме ряда prev/play/next.
        press(binding.btnMiniUp, KeyCode.UP)
        press(binding.btnMiniDown, KeyCode.DOWN)
        press(binding.btnMiniLeft, KeyCode.LEFT)
        press(binding.btnMiniRight, KeyCode.RIGHT)
        press(binding.btnMiniOk, KeyCode.CENTER)
        press(binding.btnMiniBack, KeyCode.BACK)
        press(binding.btnMiniHome, KeyCode.HOME)
        press(binding.btnMiniMenu, KeyCode.MENU)
        press(binding.btnMiniRecents, KeyCode.RECENTS)
        press(binding.btnMiniVolDown, KeyCode.VOL_DOWN)
        press(binding.btnMiniMute, KeyCode.MUTE)
        press(binding.btnMiniVolUp, KeyCode.VOL_UP)
    }

    private fun press(view: View, code: Int) {
        view.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            sendKey(code)
        }
    }

    // ---------------------------------------------------------------- геймпад

    private fun bindGamepad() {
        binding.btnGpExit.setOnClickListener { selectTab(0) }
        binding.btnGpRotate.setOnClickListener { toggleGamepadOrientation() }
        binding.btnGpSettings.setOnClickListener { showGamepadSettings() }

        binding.stickLeft.deadZone = gpDeadZone
        binding.stickRight.deadZone = gpDeadZone
        binding.stickLeft.setOnTouchListener(null)
        binding.stickRight.setOnTouchListener(null)

        bindGamepadButton(binding.btnGpA, HidReports.buttonMask(HidReports.PAD_A))
        bindGamepadButton(binding.btnGpB, HidReports.buttonMask(HidReports.PAD_B))
        bindGamepadButton(binding.btnGpX, HidReports.buttonMask(HidReports.PAD_X))
        bindGamepadButton(binding.btnGpY, HidReports.buttonMask(HidReports.PAD_Y))

        bindGamepadButton(binding.btnGpL1, HidReports.buttonMask(HidReports.PAD_L1))
        bindGamepadButton(binding.btnGpR1, HidReports.buttonMask(HidReports.PAD_R1))
        bindGamepadButton(binding.btnGpL2, HidReports.buttonMask(HidReports.PAD_L2))
        bindGamepadButton(binding.btnGpR2, HidReports.buttonMask(HidReports.PAD_R2))
        bindGamepadButton(binding.btnGpSelect, HidReports.buttonMask(HidReports.PAD_SELECT))
        bindGamepadButton(binding.btnGpStart, HidReports.buttonMask(HidReports.PAD_START))

        bindHat(binding.btnGpUp, HAT_UP)
        bindHat(binding.btnGpRight, HAT_RIGHT)
        bindHat(binding.btnGpDown, HAT_DOWN)
        bindHat(binding.btnGpLeft, HAT_LEFT)

        binding.btnGpBack.setOnClickListener {
            haptic(it)
            sendKey(KeyCode.BACK)
        }
        binding.btnGpHome.setOnClickListener {
            haptic(it)
            sendKey(KeyCode.HOME)
        }
        binding.btnGpMenu.setOnClickListener {
            haptic(it)
            sendKey(KeyCode.MENU)
        }

        binding.stickLeft.onStick = { x, y ->
            gpLeftX = axis(x)
            gpLeftY = axis(-y)
            sendGamepad()
        }
        binding.stickRight.onStick = { x, y ->
            gpRightX = axis(x)
            gpRightY = axis(-y)
            sendGamepad()
        }
        binding.stickLeft.onStickClick = {
            haptic(binding.stickLeft)
            pulseGamepadButton(HidReports.buttonMask(HidReports.PAD_L3))
        }
        binding.stickRight.onStickClick = {
            haptic(binding.stickRight)
            pulseGamepadButton(HidReports.buttonMask(HidReports.PAD_R3))
        }
    }

    private fun haptic(view: View) {
        if (gpVibration) view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    private fun bindGamepadButton(view: View, mask: Int) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    haptic(v)
                    gpButtons = gpButtons or mask
                    sendGamepad()
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    gpButtons = gpButtons and mask.inv()
                    sendGamepad()
                    if (event.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                    true
                }

                else -> true
            }
        }
    }

    private fun bindHat(view: View, flag: Int) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    haptic(v)
                    gpDpad = gpDpad or flag
                    gpHat = hatFromDpad()
                    sendGamepad()
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    gpDpad = gpDpad and flag.inv()
                    gpHat = hatFromDpad()
                    sendGamepad()
                    if (event.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                    true
                }

                else -> true
            }
        }
    }

    private fun hatFromDpad(): Int {
        val up = gpDpad and HAT_UP != 0
        val right = gpDpad and HAT_RIGHT != 0
        val down = gpDpad and HAT_DOWN != 0
        val left = gpDpad and HAT_LEFT != 0
        return when {
            up && right -> 1
            right && down -> 3
            down && left -> 5
            left && up -> 7
            up -> 0
            right -> 2
            down -> 4
            left -> 6
            else -> HidReports.GAMEPAD_HAT_NEUTRAL
        }
    }

    private fun pulseGamepadButton(mask: Int) {
        gpButtons = gpButtons or mask
        sendGamepad()
        binding.root.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            gpButtons = gpButtons and mask.inv()
            sendGamepad()
        }, 90)
    }

    private fun sendGamepad() {
        val state = HidReports.GamepadState(
            buttons = gpButtons,
            hat = gpHat,
            leftX = gpLeftX,
            leftY = gpLeftY,
            rightX = gpRightX,
            rightY = gpRightY,
        )
        if (btMode) {
            val controller = hid ?: return
            if (!controller.isConnected) {
                updateGamepadUi()
                return
            }
            controller.sendGamepad(state)
            return
        }
        if (atvMode) {
            syncAtvGamepad()
            return
        }
        adbGamepad?.send(state)
    }

    private fun syncAtvGamepad() {
        if (!atvMode) return
        val wanted = atvGamepadKeys()
        val previous = atvGpPressed.toSet()
        if (wanted == previous) return
        atvGpPressed.clear()
        atvGpPressed.addAll(wanted)
        for (code in previous - wanted) atvGpEvents.trySend(code to false)
        for (code in wanted - previous) atvGpEvents.trySend(code to true)
    }

    /**
     * Какие коды клавиш геймпада должны быть сейчас нажаты в режиме
     * «без отладки». Кнопки и крестовина идут как KEYCODE_BUTTON_* / DPAD,
     * стики — как крестовина: аналоговых осей в Android TV Remote нет.
     */
    private fun atvGamepadKeys(): Set<Int> {
        val keys = mutableSetOf<Int>()
        for ((mask, code) in ATV_GAMEPAD_BUTTONS) {
            if (gpButtons and mask != 0) keys.add(code)
        }
        val dpad = gpDpad or stickDpadBits()
        if (dpad and HAT_UP != 0) keys.add(KeyCode.UP)
        if (dpad and HAT_RIGHT != 0) keys.add(KeyCode.RIGHT)
        if (dpad and HAT_DOWN != 0) keys.add(KeyCode.DOWN)
        if (dpad and HAT_LEFT != 0) keys.add(KeyCode.LEFT)
        return keys
    }

    private fun stickDpadBits(): Int =
        stickBits(gpLeftX, gpLeftY) or stickBits(gpRightX, gpRightY)

    private fun stickBits(x: Int, y: Int): Int {
        var bits = 0
        if (x < 128 - STICK_DPAD_THRESHOLD) bits = bits or HAT_LEFT
        if (x > 128 + STICK_DPAD_THRESHOLD) bits = bits or HAT_RIGHT
        if (y > 128 + STICK_DPAD_THRESHOLD) bits = bits or HAT_UP
        if (y < 128 - STICK_DPAD_THRESHOLD) bits = bits or HAT_DOWN
        return bits
    }

    private fun releaseGamepad() {
        gpButtons = 0
        gpDpad = 0
        gpHat = HidReports.GAMEPAD_HAT_NEUTRAL
        gpLeftX = 128
        gpLeftY = 128
        gpRightX = 128
        gpRightY = 128
        if (btMode) {
            hid?.sendGamepad(HidReports.GamepadState())
        } else if (atvMode) {
            syncAtvGamepad()
        } else {
            adbGamepad?.send(HidReports.GamepadState())
        }
    }

    private fun updateGamepadUi() {
        val ready = when {
            btMode -> hid?.isConnected == true
            atvMode -> atv?.isReady == true
            else -> adbGamepad?.state?.value == AdbGamepadClient.State.READY
        }
        binding.gpStatusDot.setBackgroundResource(
            if (ready) R.drawable.bg_dot_on else R.drawable.bg_dot_off
        )
    }

    /** Короткое сообщение, если виртуальный геймпад в ADB-режиме не поднялся. */
    private fun maybeToastGamepadError() {
        if (btMode || atvMode) return
        val gamepad = adbGamepad ?: return
        if (gamepad.state.value != AdbGamepadClient.State.ERROR) return
        if (selectedTab != 4) return
        val now = System.currentTimeMillis()
        if (now - lastGpToastAt < 10_000) return
        lastGpToastAt = now
        val reason = gamepad.lastError
        toast(
            if (reason.isNullOrBlank()) {
                "Виртуальный геймпад не включился. Проверь подключение по ADB."
            } else {
                "Виртуальный геймпад не включился: $reason"
            }
        )

    }

    // ---------------------------------------------------------------- настройки геймпада

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun loadGamepadSettings() {
        gpVibration = gamepadPrefs.getBoolean(KEY_GP_VIBRATION, true)
        gpScalePref = gamepadPrefs.getInt(KEY_GP_SCALE, 100).coerceIn(75, 140) / 100f
        gpDeadZone = gamepadPrefs.getInt(KEY_GP_DEADZONE, 14).coerceIn(4, 30) / 100f
        gpOrientation = gamepadPrefs.getString(KEY_GP_ORIENTATION, "landscape") ?: "landscape"
    }

    private fun showGamepadSettings() {
        val pad = dp(20)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(6), pad, 0)
        }

        val vib = SwitchCompat(this).apply {
            text = "Вибрация при нажатии"
            setTextColor(pultColor(context, R.attr.pultTextPrimary))
            textSize = 15f
            isChecked = gpVibration
            setOnCheckedChangeListener { _, checked ->
                gpVibration = checked
                gamepadPrefs.edit().putBoolean(KEY_GP_VIBRATION, checked).apply()
            }
        }
        container.addView(
            vib,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) }
        )

        val scaleLabel = TextView(this).apply {
            setTextColor(pultColor(context, R.attr.pultTextPrimary))
            textSize = 15f
            text = "Размер кнопок: ${(gpScalePref * 100).roundToInt()}%"
        }
        container.addView(scaleLabel)
        val scaleBar = SeekBar(this).apply {
            max = 65
            progress = (gpScalePref * 100).roundToInt().coerceIn(75, 140) - 75
        }
        scaleBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = progress + 75
                gpScalePref = pct / 100f
                scaleLabel.text = "Размер кнопок: $pct%"
                gamepadPrefs.edit().putInt(KEY_GP_SCALE, pct).apply()
                binding.stickLeft.deadZone = gpDeadZone
                binding.stickRight.deadZone = gpDeadZone
                applyGamepadLayout()
            }

            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
        container.addView(scaleBar)

        val sensLabel = TextView(this).apply {
            setTextColor(pultColor(context, R.attr.pultTextPrimary))
            textSize = 15f
        }
        fun sensFromDead(dead: Float): Int =
            ((0.30f - dead) / 0.26f * 100f).roundToInt().coerceIn(0, 100)
        fun deadFromSens(sens: Int): Int = (30 - sens * 26 / 100f).roundToInt().coerceIn(4, 30)
        sensLabel.text = "Чувствительность стиков: ${sensFromDead(gpDeadZone)}%"
        container.addView(
            sensLabel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        )
        val sensBar = SeekBar(this).apply {
            max = 100
            progress = sensFromDead(gpDeadZone)
        }
        sensBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                val deadPct = deadFromSens(progress)
                gpDeadZone = deadPct / 100f
                sensLabel.text = "Чувствительность стиков: $progress%"
                gamepadPrefs.edit().putInt(KEY_GP_DEADZONE, deadPct).apply()
                binding.stickLeft.deadZone = gpDeadZone
                binding.stickRight.deadZone = gpDeadZone
            }

            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
        container.addView(sensBar)

        val hint = TextView(this).apply {
            setTextColor(pultColor(context, R.attr.pultTextSecondary))
            textSize = 12.5f
            text = "Если игра реагирует на стик слишком резко — уменьши чувствительность, если движение не начинается — увеличь."
            setPadding(0, dp(4), 0, dp(4))
        }
        container.addView(hint)

        val editButton = TextView(this).apply {
            text = "Расставить кнопки под себя"
            textSize = 14f
            gravity = android.view.Gravity.CENTER
            setTextColor(pultColor(this@RemoteActivity, R.attr.pultAccent))
            background = ContextCompat.getDrawable(this@RemoteActivity, R.drawable.bg_pill)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            isFocusable = true
        }
        container.addView(
            editButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) }
        )

        val dialog = AlertDialog.Builder(this)
            .setTitle("Настройки геймпада")
            .setView(androidx.core.widget.NestedScrollView(this).apply { addView(container) })
            .setPositiveButton("Готово", null)
            .setNeutralButton("Сбросить") { _, _ ->
                gpVibration = true
                gpScalePref = 1f
                gpDeadZone = 0.14f
                gamepadPrefs.edit()
                    .putBoolean(KEY_GP_VIBRATION, true)
                    .putInt(KEY_GP_SCALE, 100)
                    .putInt(KEY_GP_DEADZONE, 14)
                    .apply()
                clearGamepadLayoutOverrides()
                binding.stickLeft.deadZone = gpDeadZone
                binding.stickRight.deadZone = gpDeadZone
                applyGamepadLayout()
                binding.panelGames.post { if (gpEditMode) highlightGpEditSelection() }
            }
            .create()
        editButton.setOnClickListener {
            dialog.dismiss()
            enterGamepadEdit()
        }
        dialog.show()
    }

    // ---------------------------------------------------------------- полноэкранный режим

    private fun enterGamesFullscreen() {
        if (gamesFullscreen) return
        gamesFullscreen = true
        binding.topBar.isVisible = false
        binding.bottomNav.isVisible = false
        backCallback.isEnabled = true
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        applyRequestedGamepadOrientation()
        binding.panelGames.post { if (selectedTab == 4) applyGamepadLayout() }
    }

    private fun exitGamesFullscreen() {
        if (!gamesFullscreen) return
        gamesFullscreen = false
        binding.topBar.isVisible = true
        binding.bottomNav.isVisible = true
        backCallback.isEnabled = false
        WindowInsetsControllerCompat(window, binding.root).show(WindowInsetsCompat.Type.systemBars())
        WindowCompat.setDecorFitsSystemWindows(window, true)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    private fun applyRequestedGamepadOrientation() {
        requestedOrientation =
            if (gpOrientation == "portrait") ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    private fun toggleGamepadOrientation() {
        gpOrientation = if (gpOrientation == "portrait") "landscape" else "portrait"
        gamepadPrefs.edit().putString(KEY_GP_ORIENTATION, gpOrientation).apply()
        applyRequestedGamepadOrientation()
        binding.panelGames.post { if (selectedTab == 4) applyGamepadLayout() }
    }

    private fun setupGamepadInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.panelGames) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            if (selectedTab == 4) view.post { if (selectedTab == 4) applyGamepadLayout() }
            insets
        }
        binding.panelGames.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (selectedTab == 4 && (r - l != or - ol || b - t != ob - ot)) {
                applyGamepadLayout()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (selectedTab == 3) {
            if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                enterScreenFullscreen()
            } else {
                exitScreenFullscreen()
            }
        }
        if (selectedTab == 4) {
            ViewCompat.requestApplyInsets(binding.panelGames)
            binding.panelGames.post { if (selectedTab == 4) applyGamepadLayout() }
        }
    }

    // ---------------------------------------------------------------- экран: полный экран

    private fun enterScreenFullscreen() {
        if (screenFullscreen || selectedTab != 3) return
        screenFullscreen = true
        binding.topBar.isVisible = false
        binding.bottomNav.isVisible = false
        binding.screenHeader.isVisible = false
        binding.screenControls.isVisible = false
        binding.screenStatus.isVisible = false
        binding.miniPad.isVisible = false
        binding.panelScreen.setPadding(0, 0, 0, 0)
        (binding.screenCard.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.topMargin = 0
            binding.screenCard.layoutParams = lp
        }
        binding.screenCard.setBackgroundColor(Color.BLACK)
        binding.screenImage.setPadding(0, 0, 0, 0)
        binding.screenImage.adjustViewBounds = false
        binding.screenImage.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        binding.screenImage.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
            android.view.Gravity.CENTER,
        )
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun exitScreenFullscreen() {
        if (!screenFullscreen) return
        screenFullscreen = false
        binding.topBar.isVisible = true
        binding.bottomNav.isVisible = true
        binding.screenHeader.isVisible = true
        binding.screenControls.isVisible = true
        binding.screenStatus.isVisible = false
        binding.miniPad.isVisible = binding.swMiniPad.isChecked
        val pad = (16 * resources.displayMetrics.density).toInt()
        binding.panelScreen.setPadding(pad, pad / 2, pad, (10 * resources.displayMetrics.density).toInt())
        (binding.screenCard.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.topMargin = (10 * resources.displayMetrics.density).toInt()
            binding.screenCard.layoutParams = lp
        }
        binding.screenCard.setBackgroundResource(R.drawable.bg_card)
        val imgPad = (4 * resources.displayMetrics.density).toInt()
        binding.screenImage.setPadding(imgPad, imgPad, imgPad, imgPad)
        binding.screenImage.adjustViewBounds = true
        binding.screenImage.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        binding.screenImage.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL,
        )
        binding.screenImage.maxHeight = binding.screenCard.height.coerceAtLeast(0)
        WindowInsetsControllerCompat(window, binding.root).show(WindowInsetsCompat.Type.systemBars())
        WindowCompat.setDecorFitsSystemWindows(window, true)
        binding.miniPad.post { clampMiniPad() }
    }

    private fun sizeView(view: View, width: Int, height: Int = width) {
        val lp = view.layoutParams
        if (lp.width == width && lp.height == height) return
        lp.width = width
        lp.height = height
        view.layoutParams = lp
    }

    /** Раскладывает кнопки геймпада под текущий размер экрана (портрет или ландшафт). */
    private fun applyGamepadLayout() {
        val panel = binding.panelGames
        val w = panel.width - panel.paddingLeft - panel.paddingRight
        val h = panel.height - panel.paddingTop - panel.paddingBottom
        if (w <= 0 || h <= 0) {
            panel.post { if (selectedTab == 4) applyGamepadLayout() }
            return
        }
        val landscape = w >= h
        val orient = if (landscape) "landscape" else "portrait"
        val hFull = h + gpEditBarHeight()
        val scale = gpScalePref.coerceIn(0.75f, 1.4f)
        val base = min(w, h)
        val stickDef = (base * (if (landscape) 0.32f else 0.38f) * scale).roundToInt()
            .coerceIn(dp(92), dp(230))
        val keyWDef = (stickDef * 0.48f).roundToInt().coerceIn(dp(56), dp(112))
        val keyHDef = (keyWDef * 0.5f).roundToInt().coerceIn(dp(30), dp(52))

        val keyViews = gpKeyViews()
        val keySizes = keyViews.mapValues { (name, _) ->
            val factor = gpSize(orient, name)
            val kw = (keyWDef * factor).roundToInt().coerceIn(dp(40), dp(220))
            val kh = (keyHDef * factor).roundToInt().coerceIn(dp(22), dp(110))
            kw to kh
        }
        val stickL = (stickDef * gpSize(orient, "stickL")).roundToInt().coerceIn(dp(64), dp(400))
        val stickR = (stickDef * gpSize(orient, "stickR")).roundToInt().coerceIn(dp(64), dp(400))
        val dpadSize = (stickDef * 0.92f * gpSize(orient, "dpad")).roundToInt()
            .coerceIn(dp(64), dp(400))
        val abxySize = (stickDef * 1.08f * gpSize(orient, "abxy")).roundToInt()
            .coerceIn(dp(64), dp(440))
        val abcSize = (abxySize * 0.32f).roundToInt().coerceIn(dp(32), dp(140))
        val miniSize = (dpadSize * 0.27f).roundToInt().coerceIn(dp(20), dp(110))
        val gap = dp(8)
        val edge = dp(12)
        val tool = dp(38)

        sizeView(binding.btnGpExit, tool, tool)
        sizeView(binding.btnGpRotate, tool, tool)
        sizeView(binding.btnGpSettings, tool, tool)
        sizeView(binding.stickLeft, stickL)
        sizeView(binding.stickRight, stickR)
        sizeView(binding.dpadBox, dpadSize)
        sizeView(binding.abxyBox, abxySize)
        for ((name, view) in keyViews) {
            val (kw, kh) = keySizes.getValue(name)
            sizeView(view, kw, kh)
            (view as? TextView)?.setTextSize(
                TypedValue.COMPLEX_UNIT_SP,
                (kw / resources.displayMetrics.scaledDensity * 0.2f).coerceIn(8f, 22f),
            )
        }
        for (btn in listOf(binding.btnGpA, binding.btnGpB, binding.btnGpX, binding.btnGpY)) {
            sizeView(btn, abcSize)
        }
        for (btn in listOf(binding.btnGpUp, binding.btnGpDown, binding.btnGpLeft, binding.btnGpRight)) {
            sizeView(btn, miniSize)
        }

        val cs = ConstraintSet()
        cs.clone(panel)

        val all = mutableListOf(
            binding.btnGpExit, binding.gpStatusDot, binding.btnGpRotate, binding.btnGpSettings,
            binding.stickLeft, binding.stickRight, binding.dpadBox, binding.abxyBox,
        )
        all.addAll(keyViews.values)
        for (v in all) {
            for (side in intArrayOf(
                ConstraintSet.START, ConstraintSet.END,
                ConstraintSet.LEFT, ConstraintSet.RIGHT,
                ConstraintSet.TOP, ConstraintSet.BOTTOM,
            )) {
                cs.clear(v.id, side)
            }
        }

        fun place(view: View, left: Float, top: Float) {
            val vw = view.layoutParams.width
            val vh = view.layoutParams.height
            val l = left.roundToInt().coerceIn(0, (w - vw).coerceAtLeast(0))
            val t = top.roundToInt().coerceIn(0, (h - vh).coerceAtLeast(0))
            cs.connect(view.id, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START, l)
            cs.connect(view.id, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP, t)
        }

        fun placeEl(name: String, view: View, defLeft: Float, defTop: Float) {
            val custom = gpPos(orient, name)
            if (custom != null) {
                place(
                    view,
                    custom[0] * w - view.layoutParams.width / 2f,
                    custom[1] * hFull - view.layoutParams.height / 2f,
                )
            } else {
                place(view, defLeft, defTop)
            }
        }

        // Инструменты сверху: свернуть, статус, повернуть, настройки.
        place(binding.btnGpExit, edge.toFloat(), edge.toFloat())
        val dotSize = binding.gpStatusDot.layoutParams.height
        place(
            binding.gpStatusDot,
            (edge + tool + dp(6)).toFloat(),
            (edge + (tool - dotSize) / 2f).toFloat(),
        )
        place(binding.btnGpSettings, (w - edge - tool).toFloat(), edge.toFloat())
        place(binding.btnGpRotate, (w - edge - tool * 2 - gap).toFloat(), edge.toFloat())

        // Верхний ряд: L2 L1 ... R1 R2.
        val topY = (edge + tool + dp(4)).toFloat()
        val l2Left = edge.toFloat()
        val l1Left = l2Left + keySizes.getValue("l2").first + gap
        val r2Left = (w - edge - keySizes.getValue("r2").first).toFloat()
        val r1Left = r2Left - gap - keySizes.getValue("r1").first
        placeEl("l2", binding.btnGpL2, l2Left, topY)
        placeEl("l1", binding.btnGpL1, l1Left, topY)
        placeEl("r2", binding.btnGpR2, r2Left, topY)
        placeEl("r1", binding.btnGpR1, r1Left, topY)

        // Стики внизу, над ними крестовина и A/B/X/Y.
        val stickLW = binding.stickLeft.layoutParams.width
        val stickLH = binding.stickLeft.layoutParams.height
        val stickRW = binding.stickRight.layoutParams.width
        val stickRH = binding.stickRight.layoutParams.height
        val dpadW = binding.dpadBox.layoutParams.width
        val dpadH = binding.dpadBox.layoutParams.height
        val abxyW = binding.abxyBox.layoutParams.width
        val abxyH = binding.abxyBox.layoutParams.height
        val stickLX = edge.toFloat()
        val stickRX = (w - edge - stickRW).toFloat()
        val stickLY = (h - edge - stickLH).toFloat()
        val stickRY = (h - edge - stickRH).toFloat()
        placeEl("stickL", binding.stickLeft, stickLX, stickLY)
        placeEl(
            "dpad",
            binding.dpadBox,
            stickLX + (stickLW - dpadW) / 2f,
            stickLY - dp(4) - dpadH,
        )
        placeEl("stickR", binding.stickRight, stickRX, stickRY)
        placeEl(
            "abxy",
            binding.abxyBox,
            stickRX + (stickRW - abxyW) / 2f,
            stickRY - dp(4) - abxyH,
        )

        if (landscape) {
            // Системные кнопки по центру верхнего ряда.
            val names = listOf("back", "home", "menu")
            val total = names.sumOf { keySizes.getValue(it).first } + gap * (names.size - 1)
            var x = (w - total) / 2f
            for (name in names) {
                placeEl(name, keyViews.getValue(name), x, topY)
                x += keySizes.getValue(name).first + gap
            }
            // Select / Start по центру внизу.
            val pairTotal = keySizes.getValue("select").first +
                keySizes.getValue("start").first + gap
            var sx = (w - pairTotal) / 2f
            val pairY = (h - edge - max(
                keySizes.getValue("select").second,
                keySizes.getValue("start").second,
            )).toFloat()
            placeEl("select", binding.btnGpSelect, sx, pairY)
            sx += keySizes.getValue("select").first + gap
            placeEl("start", binding.btnGpStart, sx, pairY)
        } else {
            // Портрет: вторая строка по центру — Назад Домой Меню Select Start.
            val names = listOf("back", "home", "menu", "select", "start")
            val total = names.sumOf { keySizes.getValue(it).first } + gap * (names.size - 1)
            var x = (w - total) / 2f
            val rowY = topY + keySizes.values.maxOf { it.second } + dp(6)
            for (name in names) {
                placeEl(name, keyViews.getValue(name), x, rowY)
                x += keySizes.getValue(name).first + gap
            }
        }

        cs.applyTo(panel)
    }

    private fun gpKeyViews(): LinkedHashMap<String, View> = linkedMapOf(
        "l2" to binding.btnGpL2,
        "l1" to binding.btnGpL1,
        "r1" to binding.btnGpR1,
        "r2" to binding.btnGpR2,
        "back" to binding.btnGpBack,
        "home" to binding.btnGpHome,
        "menu" to binding.btnGpMenu,
        "select" to binding.btnGpSelect,
        "start" to binding.btnGpStart,
    )

    // ------------------------------------------------------- расстановка кнопок

    private fun gpEditTargets(): LinkedHashMap<String, View> = linkedMapOf(
        "l2" to binding.btnGpL2,
        "l1" to binding.btnGpL1,
        "r1" to binding.btnGpR1,
        "r2" to binding.btnGpR2,
        "back" to binding.btnGpBack,
        "home" to binding.btnGpHome,
        "menu" to binding.btnGpMenu,
        "select" to binding.btnGpSelect,
        "start" to binding.btnGpStart,
        "dpad" to binding.dpadBox,
        "abxy" to binding.abxyBox,
        "stickL" to binding.stickLeft,
        "stickR" to binding.stickRight,
    )

    private fun gpEditGroupChildren(): List<Pair<String, View>> = listOf(
        "dpad" to binding.btnGpUp,
        "dpad" to binding.btnGpDown,
        "dpad" to binding.btnGpLeft,
        "dpad" to binding.btnGpRight,
        "abxy" to binding.btnGpA,
        "abxy" to binding.btnGpB,
        "abxy" to binding.btnGpX,
        "abxy" to binding.btnGpY,
    )

    private fun gpPosKey(orient: String, name: String, axis: Char) = "pos_${orient}_${name}_$axis"

    private fun gpSizeKey(orient: String, name: String) = "size_${orient}_$name"

    private fun gpPos(orient: String, name: String): FloatArray? {
        if (!gamepadPrefs.contains(gpPosKey(orient, name, 'x'))) return null
        val x = gamepadPrefs.getFloat(gpPosKey(orient, name, 'x'), 0.5f)
        val y = gamepadPrefs.getFloat(gpPosKey(orient, name, 'y'), 0.5f)
        return floatArrayOf(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
    }

    private fun gpSize(orient: String, name: String): Float =
        gamepadPrefs.getInt(gpSizeKey(orient, name), 100).coerceIn(50, 200) / 100f

    private fun gpOrientNow(): String {
        val panel = binding.panelGames
        val w = panel.width - panel.paddingLeft - panel.paddingRight
        val h = panel.height - panel.paddingTop - panel.paddingBottom
        return if (w >= h) "landscape" else "portrait"
    }

    private fun gpEditBarHeight(): Int {
        if (!gpEditMode) return 0
        val bar = gpEditBar ?: return 0
        return if (bar.isVisible) bar.height else 0
    }

    private fun enterGamepadEdit() {
        if (gpEditMode || selectedTab != 4) return
        gpEditMode = true
        gpEditSelected = null
        gpEditOriginalForeground.clear()
        for ((_, view) in gpEditTargets()) {
            gpEditOriginalForeground[view.id] = view.foreground
        }
        ensureGpEditBar().isVisible = true
        for ((name, view) in gpEditTargets()) {
            attachGpEditTouch(view, name, view)
        }
        for ((name, child) in gpEditGroupChildren()) {
            val target = gpEditTargets()[name] ?: continue
            attachGpEditTouch(child, name, target)
        }
        highlightGpEditSelection()
        updateGpEditBar()
        applyGamepadLayout()
        binding.panelGames.post { if (gpEditMode) highlightGpEditSelection() }
        toast("Перетаскивай кнопки. Нажми на кнопку и меняй размер «−» и «+».")
    }

    private fun attachGpEditTouch(touchView: View, name: String, dragView: View) {
        touchView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    selectGpElement(name)
                    gpEditDragDownX = event.rawX
                    gpEditDragDownY = event.rawY
                    gpEditDragStartX = dragView.translationX
                    gpEditDragStartY = dragView.translationY
                    gpEditDragMoved = false
                    dragView.elevation = dp(10).toFloat()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - gpEditDragDownX
                    val dy = event.rawY - gpEditDragDownY
                    if (!gpEditDragMoved && (abs(dx) > dp(4) || abs(dy) > dp(4))) {
                        gpEditDragMoved = true
                    }
                    if (gpEditDragMoved) {
                        dragView.translationX = gpEditDragStartX + dx
                        dragView.translationY = gpEditDragStartY + dy
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragView.elevation = 0f
                    if (gpEditDragMoved) commitGpEditPosition(name, dragView)
                    true
                }

                else -> true
            }
        }
    }

    private fun selectGpElement(name: String) {
        gpEditSelected = name
        highlightGpEditSelection()
        updateGpEditBar()
    }

    private fun highlightGpEditSelection() {
        val selected = gpEditSelected
        for ((name, view) in gpEditTargets()) {
            view.foreground = gpEditOutline(name == selected)
        }
    }

    private fun gpEditOutline(selected: Boolean): GradientDrawable {
        val accent = pultColor(this, R.attr.pultAccent)
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(Color.TRANSPARENT)
            if (selected) {
                setStroke(dp(3), accent)
            } else {
                setStroke(dp(1), 0x66FFFFFF, dp(3).toFloat(), dp(4).toFloat())
            }
        }
    }

    private fun commitGpEditPosition(name: String, view: View) {
        val panel = binding.panelGames
        val w = (panel.width - panel.paddingLeft - panel.paddingRight).toFloat()
        val h = (panel.height - panel.paddingTop - panel.paddingBottom).toFloat()
        if (w > 0f && h > 0f) {
            val orient = gpOrientNow()
            val hFull = h + gpEditBarHeight()
            val cx = view.left + view.translationX + view.width / 2f - panel.paddingLeft
            val cy = view.top + view.translationY + view.height / 2f - panel.paddingTop
            gamepadPrefs.edit()
                .putFloat(gpPosKey(orient, name, 'x'), (cx / w).coerceIn(0f, 1f))
                .putFloat(gpPosKey(orient, name, 'y'), (cy / hFull).coerceIn(0f, 1f))
                .apply()
        }
        view.translationX = 0f
        view.translationY = 0f
        applyGamepadLayout()
        binding.panelGames.post { if (gpEditMode) highlightGpEditSelection() }
    }

    private fun changeGpEditSize(delta: Int) {
        val name = gpEditSelected ?: return
        val orient = gpOrientNow()
        val current = (gpSize(orient, name) * 100).roundToInt()
        val next = (current + delta).coerceIn(50, 200)
        if (next == current) return
        gamepadPrefs.edit().putInt(gpSizeKey(orient, name), next).apply()
        updateGpEditBar()
        applyGamepadLayout()
        binding.panelGames.post { if (gpEditMode) highlightGpEditSelection() }
    }

    private fun resetGpEditElement() {
        val name = gpEditSelected ?: return
        val orient = gpOrientNow()
        gamepadPrefs.edit()
            .remove(gpPosKey(orient, name, 'x'))
            .remove(gpPosKey(orient, name, 'y'))
            .remove(gpSizeKey(orient, name))
            .apply()
        updateGpEditBar()
        applyGamepadLayout()
        binding.panelGames.post { if (gpEditMode) highlightGpEditSelection() }
    }

    private fun clearGamepadLayoutOverrides() {
        val editor = gamepadPrefs.edit()
        for (key in gamepadPrefs.all.keys.toList()) {
            if (key.startsWith("pos_") || key.startsWith("size_")) editor.remove(key)
        }
        editor.apply()
    }

    private fun exitGamepadEdit() {
        if (!gpEditMode) return
        gpEditMode = false
        gpEditSelected = null
        gpEditBar?.isVisible = false
        for ((_, view) in gpEditTargets()) {
            view.foreground = gpEditOriginalForeground[view.id]
            view.translationX = 0f
            view.translationY = 0f
            view.elevation = 0f
        }
        gpEditOriginalForeground.clear()
        bindGamepad()
        applyGamepadLayout()
    }

    private fun gpElementTitle(name: String): String = when (name) {
        "l1" -> "L1"
        "l2" -> "L2"
        "r1" -> "R1"
        "r2" -> "R2"
        "select" -> "Select"
        "start" -> "Start"
        "back" -> "Назад"
        "home" -> "Домой"
        "menu" -> "Меню"
        "dpad" -> "Крестовина"
        "abxy" -> "Кнопки A/B/X/Y"
        "stickL" -> "Левый стик"
        "stickR" -> "Правый стик"
        else -> name
    }

    private fun ensureGpEditBar(): LinearLayout {
        gpEditBar?.let { return it }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@RemoteActivity, R.drawable.bg_hint_card)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            visibility = View.GONE
            elevation = dp(12).toFloat()
        }

        val title = TextView(this).apply {
            setTextColor(pultColor(this@RemoteActivity, R.attr.pultTextPrimary))
            textSize = 13f
            text = "Нажми на кнопку и перетащи её"
            maxLines = 1
        }
        val sizeLabel = TextView(this).apply {
            setTextColor(pultColor(this@RemoteActivity, R.attr.pultAccent))
            textSize = 13f
            gravity = android.view.Gravity.END
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(
                title,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                sizeLabel,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        bar.addView(
            topRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val minus = gpEditButton("−")
        val reset = gpEditButton("Сброс кнопки")
        val plus = gpEditButton("+")
        val done = gpEditButton("Готово", accent = true)
        minus.setOnClickListener { changeGpEditSize(-10) }
        plus.setOnClickListener { changeGpEditSize(10) }
        reset.setOnClickListener { resetGpEditElement() }
        done.setOnClickListener { exitGamepadEdit() }

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        fun addBarButton(view: TextView, weight: Float = 0f) {
            val lp = if (weight > 0f) {
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
            } else {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            lp.marginStart = dp(4)
            lp.marginEnd = dp(4)
            bottomRow.addView(view, lp)
        }
        addBarButton(minus)
        addBarButton(reset, 1f)
        addBarButton(plus)
        addBarButton(done, 1f)
        bar.addView(
            bottomRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) },
        )

        gpEditTitle = title
        gpEditSizeLabel = sizeLabel
        gpEditMinus = minus
        gpEditPlus = plus

        binding.root.addView(
            bar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        gpEditBar = bar
        return bar
    }

    private fun gpEditButton(label: String, accent: Boolean = false): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        gravity = android.view.Gravity.CENTER
        setTextColor(
            pultColor(
                this@RemoteActivity,
                if (accent) R.attr.pultAccent else R.attr.pultTextPrimary,
            )
        )
        background = ContextCompat.getDrawable(this@RemoteActivity, R.drawable.bg_pill)
        setPadding(dp(12), dp(7), dp(12), dp(7))
        isClickable = true
        isFocusable = true
    }

    private fun updateGpEditBar() {
        val name = gpEditSelected
        val orient = gpOrientNow()
        gpEditTitle?.text = if (name == null) {
            "Нажми на кнопку и перетащи её"
        } else {
            gpElementTitle(name)
        }
        gpEditSizeLabel?.text = if (name == null) "" else {
            "${(gpSize(orient, name) * 100).roundToInt()}%"
        }
        gpEditMinus?.isEnabled = name != null
        gpEditPlus?.isEnabled = name != null
    }

    private fun axis(value: Float): Int =
        ((value.coerceIn(-1f, 1f) + 1f) * 127.5f).roundToInt().coerceIn(0, 255)

    private fun sendKey(code: Int) {
        if (btMode) {
            val controller = hid
            val command = HidKeyMap.commandFor(code)
            if (controller == null || command == null) {
                toast("Кнопка недоступна в режиме Bluetooth")
                return
            }
            controller.send(command) { ok ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (ok) connectionOk() else connectionLost()
                }
            }
            return
        }
        lifecycleScope.launch {
            val result = if (atvMode) {
                val client = atv
                withContext(Dispatchers.IO) {
                    if (client == null) {
                        Result.failure(AtvNotConnectedException())
                    } else {
                        runCatching { client.sendKey(code) }
                    }
                }
            } else {
                val client = adb
                if (client == null) Result.failure(IllegalStateException("Нет ADB")) else runCatching { client.key(code) }
            }
            result.onSuccess { connectionOk() }.onFailure { connectionLost() }
        }
    }

    private fun connectionOk() {
        if (btMode) {
            binding.connState.text = "Bluetooth подключено"
            binding.connState.setTextColor(pultColor(this, R.attr.pultGood))
        } else if (atvMode) {
            if (atv?.state == AtvRemoteClient.State.CONNECTED || atv?.isReady == true) {
                binding.connState.text = "Подключено без отладки"
                binding.connState.setTextColor(pultColor(this, R.attr.pultGood))
            }
        } else {
            binding.connState.text = "ADB подключено"
            binding.connState.setTextColor(pultColor(this, R.attr.pultGood))
        }
    }

    private fun connectionLost() {
        if (btMode) {
            binding.connState.text = "Bluetooth: нет связи"
            binding.connState.setTextColor(pultColor(this, R.attr.pultBad))
            val now = System.currentTimeMillis()
            if (now - lastLostToastAt > 4000) {
                lastLostToastAt = now
                toast("Связь с телевизором по Bluetooth потеряна. Проверь Bluetooth на телефоне и нажми кнопку ещё раз.")
            }
            return
        }
        if (atvMode) {
            val state = atv?.state
            if (state == AtvRemoteClient.State.CONNECTING) {
                binding.connState.text = "Подключение к ТВ…"
                binding.connState.setTextColor(pultColor(this, R.attr.pultTextSecondary))
            } else if (state == AtvRemoteClient.State.NEED_PAIRING || state == AtvRemoteClient.State.PIN_MISMATCH) {
                binding.connState.text = "Нужно спарить заново"
                binding.connState.setTextColor(pultColor(this, R.attr.pultBad))
            } else {
                binding.connState.text = "Нет связи с ТВ"
                binding.connState.setTextColor(pultColor(this, R.attr.pultBad))
            }
            val now = System.currentTimeMillis()
            if (now - lastLostToastAt > 4000) {
                lastLostToastAt = now
                toast("Связь с телевизором потеряна. Приложение попробует переподключиться.")
            }
        } else {
            binding.connState.text = "Нет связи с ТВ"
            binding.connState.setTextColor(pultColor(this, R.attr.pultBad))
            toast("Связь с приставкой потеряна. Вернись и подключись заново.")
        }
    }

    private fun confirmPower() {
        val message = when {
            btMode ->
                "Отправить команду сна? По Bluetooth выключенный телевизор включить нельзя: после сна включи его штатным пультом или кнопкой на корпусе — телефон переподключится сам."
            atvMode ->
                "Отправить команду включения/сна? Если телевизор уснёт, соединение отключится; после включения телефон переподключится сам."
            else ->
                "Отправить команду включения/сна? Если приставка уснёт, ADB-соединение отключится."
        }
        AlertDialog.Builder(this)
            .setTitle("Питание")
            .setMessage(message)
            .setPositiveButton("Отправить") { _, _ -> sendKey(KeyCode.POWER) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ---------------------------------------------------------------- вкладки

    private fun bindTabs() {
        binding.tabPad.setOnClickListener { selectTab(0) }
        binding.tabText.setOnClickListener { selectTab(1) }
        binding.tabApps.setOnClickListener { selectTab(2) }
        binding.tabScreen.setOnClickListener {
            when {
                btMode -> toast(SCREEN_BT_UNAVAILABLE)
                atvMode -> toast(SCREEN_ATV_UNAVAILABLE)
                else -> selectTab(3)
            }
        }
        binding.tabGames.setOnClickListener { selectTab(4) }
    }

    private fun selectTab(index: Int) {
        if (index == 2 && btMode) {
            toast(APPS_BT_UNAVAILABLE)
            return
        }
        if (index == 3 && (atvMode || btMode)) {
            toast(if (btMode) SCREEN_BT_UNAVAILABLE else SCREEN_ATV_UNAVAILABLE)
            return
        }
        if (selectedTab == 4 && index != 4) {
            exitGamepadEdit()
            releaseGamepad()
            exitGamesFullscreen()
        }
        if (selectedTab == 3 && index != 3) {
            exitScreenFullscreen()
        }
        selectedTab = index
        binding.panelPad.isVisible = index == 0
        binding.panelText.isVisible = index == 1
        binding.panelApps.isVisible = index == 2
        binding.panelScreen.isVisible = index == 3
        binding.panelGames.isVisible = index == 4

        styleTab(binding.tabPad, binding.tabPadIcon, binding.tabPadLabel, index == 0)
        styleTab(binding.tabText, binding.tabTextIcon, binding.tabTextLabel, index == 1)
        styleTab(binding.tabApps, binding.tabAppsIcon, binding.tabAppsLabel, index == 2)
        styleTab(binding.tabScreen, binding.tabScreenIcon, binding.tabScreenLabel, index == 3)
        styleTab(binding.tabGames, binding.tabGamesIcon, binding.tabGamesLabel, index == 4)

        if (index == 2 && !appsLoaded) loadApps()
        if (index == 3) {
            startScreenLoop()
            if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                enterScreenFullscreen()
            } else {
                exitScreenFullscreen()
            }
        } else {
            stopScreenLoop()
        }
        if (index == 4) {
            enterGamesFullscreen()
            updateGamepadUi()
            maybeToastGamepadError()
            sendGamepad()
        }
    }

    private fun styleTab(container: View, icon: android.widget.ImageView, label: android.widget.TextView, selected: Boolean) {
        container.setBackgroundResource(
            if (selected) R.drawable.bg_tab_selected else R.drawable.bg_tab_unselected
        )
        val color = pultColor(this, if (selected) R.attr.pultAccent else R.attr.pultTextSecondary)
        icon.setColorFilter(color)
        label.setTextColor(color)
    }

    // ---------------------------------------------------------------- текст

    private fun bindText() {
        binding.btnSend.setOnClickListener { sendText(binding.etText.text.toString()) }
        binding.btnEnter.setOnClickListener { sendKey(KeyCode.ENTER) }
        binding.btnDel.setOnClickListener { sendKey(KeyCode.DEL) }
        binding.btnYoutube.setOnClickListener { openYoutubeSearch() }
        binding.btnPaste.setOnClickListener { pasteFromClipboard() }
        binding.btnVoice.setOnClickListener { startVoice() }
    }

    private fun sendText(raw: String) {
        val text = raw.replace("\n", " ").trim()
        if (text.isEmpty()) {
            binding.textStatus.text = "Сначала введи текст"
            return
        }
        val submit = binding.switchEnter.isChecked
        if (btMode) {
            sendTextBt(text, submit)
            return
        }
        if (atvMode) {
            sendTextAtv(text, submit)
            return
        }
        val client = adb
        if (client == null) {
            connectionLost()
            return
        }
        val ascii = text.all { it.code in 32..126 }

        lifecycleScope.launch {
            binding.textStatus.text = "Отправляю…"
            var sent = false
            var failure: AgentClient.Result? = null

            if (ascii) {
                sent = runCatching { client.inputText(text) }.isSuccess
            }

            if (!sent) {
                var agent = Session.agent
                if (agent == null || !agent.connected.value) {
                    if (agentConnectNow()) agent = Session.agent
                }
                if (agent != null && agent.connected.value) {
                    val result = agent.sendText(text)
                    sent = result.ok
                    if (!result.ok) failure = result
                }
            }

            if (sent && submit) {
                runCatching { client.key(KeyCode.ENTER) }
            }

            updateAgentStatus()

            when {
                sent -> binding.textStatus.text =
                    if (submit) "Отправлено + Enter ✓" else "Отправлено ✓"

                failure?.pkg?.startsWith("com.google.android.youtube") == true ->
                    offerYoutubeSearch(text)

                failure?.message == "no_service" ->
                    binding.textStatus.text =
                        "На приставке выключена служба ввода: открой «Пульт для ТВ» на телевизоре и включи её."

                failure?.message == "too_long" ->
                    binding.textStatus.text =
                        "Слишком длинный текст: максимум ${AgentClient.MAX_TEXT_CHARS} символов."

                failure?.message in setOf("no_connection", "connection_lost", "closed") ->
                    binding.textStatus.text =
                        "ТВ-агент отключился. Вернись на главный экран и подключись к приставке заново."

                failure != null ->
                    binding.textStatus.text =
                        "Поле ввода не найдено. Открой на телевизоре поле (поиск, ввод) и отправь снова."

                !ascii ->
                    binding.textStatus.text =
                        "Русский текст не ушёл: на приставке должно быть запущено «Пульт для ТВ» и включена служба ввода."

                else -> binding.textStatus.text = "Не удалось отправить. Проверь соединение."
            }
        }
    }

    private fun sendTextBt(text: String, submit: Boolean) {
        val controller = hid
        if (controller == null || !controller.isConnected) {
            binding.textStatus.text = "Нет связи по Bluetooth. Вернись на главный экран и подключись заново."
            connectionLost()
            return
        }
        val ascii = text.all { it.code in 32..126 || it == '\n' }
        if (!ascii) {
            binding.textStatus.text =
                "В режиме Bluetooth печатается только латиница, цифры и символы. Русский текст так передать нельзя — используй голосовой ввод Алисы на ТВ или режим ADB / без отладки."
            return
        }
        binding.textStatus.text = "Печатаю на телевизоре…"
        controller.typeText(text, submit) { ok ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                binding.textStatus.text = when {
                    ok && submit -> "Отправлено + Enter ✓"
                    ok -> "Отправлено ✓"
                    else -> "Не удалось отправить. Проверь связь по Bluetooth."
                }
                if (ok) connectionOk() else connectionLost()
            }
        }
    }

    private fun sendTextAtv(text: String, submit: Boolean) {
        val client = atv
        lifecycleScope.launch {
            binding.textStatus.text = "Отправляю…"
            val result = withContext(Dispatchers.IO) {
                if (client == null) {
                    Result.failure(AtvNotConnectedException())
                } else {
                    runCatching {
                        client.sendText(text)
                        if (submit) client.sendKey(KeyCode.ENTER)
                    }
                }
            }
            val error = result.exceptionOrNull()
            binding.textStatus.text = when {
                result.isSuccess -> if (submit) "Отправлено + Enter ✓" else "Отправлено ✓"
                error is AtvNotConnectedException ->
                    "Нет связи с ТВ. Подключение восстановится автоматически — попробуй ещё раз."

                error?.message?.contains("Слишком длинный") == true -> error.message.orEmpty()
                else -> "Не удалось отправить: ${error?.message ?: "ошибка связи"}"
            }
            if (error is AtvNotConnectedException) connectionLost()
        }
    }

    /** В YouTube нельзя вставить текст — предлагаем открыть результаты поиска по запросу. */
    private fun offerYoutubeSearch(text: String) {
        val client = adb ?: return
        binding.textStatus.text = "В YouTube поле недоступно — открываю поиск по запросу."
        AlertDialog.Builder(this)
            .setTitle("Поиск в YouTube")
            .setMessage("В YouTube нельзя вставить текст извне. Найти «$text» в YouTube?")
            .setPositiveButton("Найти") { _, _ ->
                lifecycleScope.launch {
                    binding.textStatus.text = "Открываю поиск YouTube…"
                    val result = runCatching { client.youtubeSearch(text) }
                    binding.textStatus.text = if (result.isSuccess) {
                        "Поиск «$text» открыт на телевизоре"
                    } else {
                        "Не удалось открыть YouTube. Проверь соединение."
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun openYoutubeSearch() {
        val query = binding.etText.text.toString().replace("\n", " ").trim()
        if (query.isEmpty()) {
            binding.textStatus.text = "Напиши, что искать в YouTube"
            return
        }
        if (btMode) {
            binding.textStatus.text =
                "В режиме Bluetooth «Поиск YouTube» недоступен: запуск приложений работает только через ADB или Android TV Remote."
            return
        }
        if (atvMode) {
            val remote = atv
            lifecycleScope.launch {
                binding.textStatus.text = "Открываю поиск YouTube…"
                val result = withContext(Dispatchers.IO) {
                    if (remote == null) {
                        Result.failure(AtvNotConnectedException())
                    } else {
                        runCatching {
                            remote.launchAppLink(
                                AppCatalog.youtubeSearchLink(query),
                                "com.google.android.youtube.tv",
                            )
                        }
                    }
                }
                binding.textStatus.text = if (result.isSuccess) {
                    "Поиск открыт на телевизоре"
                } else {
                    "Не удалось открыть YouTube. Проверь соединение."
                }
                if (result.exceptionOrNull() is AtvNotConnectedException) connectionLost()
            }
            return
        }
        val client = adb ?: return
        lifecycleScope.launch {
            binding.textStatus.text = "Открываю поиск YouTube…"
            val result = runCatching { client.youtubeSearch(query) }
            binding.textStatus.text = if (result.isSuccess) {
                "Поиск открыт на телевизоре"
            } else {
                "Не удалось открыть YouTube. Проверь соединение."
            }
        }
    }

    private fun pasteFromClipboard() {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = manager.primaryClip
        if (clip == null || clip.itemCount == 0) {
            toast("Буфер обмена пуст")
            return
        }
        val text = clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
        if (text.isBlank()) {
            toast("В буфере нет текста")
            return
        }
        binding.etText.setText(text)
    }

    private fun startVoice() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Говори — отправлю на телевизор")
        }
        try {
            voiceLauncher.launch(intent)
        } catch (e: ActivityNotFoundException) {
            toast("На телефоне нет распознавания речи")
        }
    }

    private fun updateAgentStatus() {
        if (btMode) {
            binding.agentStatus.text =
                "Режим Bluetooth (HID): телефон — Bluetooth-пульт и клавиатура. Русский текст не поддерживается."
            binding.agentStatus.setTextColor(pultColor(this, R.attr.pultGood))
            return
        }
        if (atvMode) {
            binding.agentStatus.text = "Режим без отладки: текст уходит на ТВ напрямую (Android TV Remote)"
            binding.agentStatus.setTextColor(pultColor(this, R.attr.pultGood))
            return
        }
        val connected = Session.agent?.connected?.value == true
        binding.agentStatus.text = if (connected) {
            "ТВ-агент: подключён — русский текст и иконки работают"
        } else {
            "ТВ-агент: не найден (нужен для русского текста и иконок)"
        }
        binding.agentStatus.setTextColor(
            pultColor(this, if (connected) R.attr.pultGood else R.attr.pultTextSecondary)
        )
    }

    private fun ensureAgent() {
        if (atvMode || btMode) return
        lifecycleScope.launch {
            if (Session.agent?.connected?.value == true) {
                updateAgentStatus()
                return@launch
            }
            agentConnectNow()
            updateAgentStatus()
        }
    }

    private suspend fun agentConnectNow(): Boolean = ensureAgentConnected() != null

    /**
     * Одно подключение к ТВ-агенту на всех: и для текста, и для загрузки иконок.
     * Мьютекс не даёт двум корутинам одновременно переподключиться и «убить»
     * соединение друг друга.
     */
    private suspend fun ensureAgentConnected(): AgentClient? = agentLock.withLock {
        val existing = Session.agent
        if (existing != null && existing.connected.value) return@withLock existing
        val adbClient = Session.adb ?: return@withLock null
        withContext(Dispatchers.IO) {
            val candidate = AgentClient(adbClient)
            if (candidate.connect(timeoutMs = 2500)) {
                existing?.close()
                Session.agent = candidate
                candidate
            } else {
                candidate.close()
                null
            }
        }
    }

    // ---------------------------------------------------------------- приложения

    private fun bindApps() {
        binding.appsList.layoutManager = GridLayoutManager(this, 3)
        binding.appsList.adapter = appAdapter
        binding.btnRefresh.setOnClickListener { loadApps(force = true) }
        binding.etFilter.doAfterTextChanged { text -> appAdapter.filter(text?.toString().orEmpty()) }
    }

    private fun loadApps(force: Boolean = false) {
        if (appsLoaded && !force) return
        if (btMode) return
        if (atvMode) {
            appsLoaded = true
            binding.appsProgress.isVisible = false
            binding.appsEmpty.isVisible = false
            appAdapter.submit(AppCatalog.atvCatalog)
            return
        }
        val client = adb ?: return
        binding.appsProgress.isVisible = true
        binding.appsEmpty.isVisible = false
        lifecycleScope.launch {
            val packages = runCatching { client.listApps() }.getOrDefault(emptyList())
            val items = withContext(Dispatchers.Default) {
                packages.map {
                    AppInfo(it, AppCatalog.nameFor(it), AppCatalog.atvLinkFor(it))
                }
            }
            appsLoaded = true
            binding.appsProgress.isVisible = false
            appAdapter.submit(items)
            binding.appsEmpty.isVisible = items.isEmpty()
            if (items.isEmpty()) {
                binding.appsEmpty.text = "Не удалось получить список. Нажми «Обновить»."
            } else {
                loadIcons(items, refresh = force)
            }
        }
    }

    /**
     * Подгружает реальные иконки приложений через ТВ-агент.
     * Сначала показывает то, что уже есть в кэше, затем докачивает недостающие.
     * Без агента (или со старым агентом на ТВ) остаются буквы-заглушки.
     */
    private fun loadIcons(items: List<AppInfo>, refresh: Boolean) {
        iconJob?.cancel()
        if (atvMode || btMode || items.isEmpty()) return
        val context = applicationContext
        iconJob = lifecycleScope.launch {
            val cached = withContext(Dispatchers.IO) {
                items.mapNotNull { app ->
                    AppIconStore.load(context, app.pkg)?.let { app.pkg to it }
                }
            }
            val loadedFromCache = HashSet<String>()
            cached.forEach { (pkg, bitmap) ->
                loadedFromCache.add(pkg)
                appAdapter.setIcon(pkg, bitmap)
            }

            val missing = items.filter { refresh || it.pkg !in loadedFromCache }
            if (missing.isEmpty()) {
                binding.appsModeHint.isVisible = false
                return@launch
            }

            val agent = ensureAgentConnected()
            updateAgentStatus()
            if (agent == null) {
                binding.appsModeHint.isVisible = true
                binding.appsModeHint.text =
                    "Реальные иконки появятся, когда на телевизоре будет запущен «Пульт для ТВ» (ТВ-агент). Затем нажми «Обновить»."
                return@launch
            }
            if (!agent.supportsIcons) {
                binding.appsModeHint.isVisible = true
                binding.appsModeHint.text =
                    "Чтобы видеть реальные иконки, обнови «Пульт для ТВ» на телевизоре до версии 1.9 и запусти его."
                return@launch
            }

            binding.appsModeHint.isVisible = false
            var failures = 0
            var loadedAny = false
            for (app in missing) {
                if (!isActive) break
                val bytes = withContext(Dispatchers.IO) {
                    agent.requestIcon(app.pkg, timeoutMs = 2500)
                }
                if (bytes == null) {
                    failures++
                    if (failures >= 3) break
                    continue
                }
                failures = 0
                val bitmap = withContext(Dispatchers.IO) {
                    AppIconStore.save(context, app.pkg, bytes)
                }
                if (bitmap != null) {
                    appAdapter.setIcon(app.pkg, bitmap)
                    loadedAny = true
                }
            }
            if (isActive && !loadedAny && failures > 0) {
                binding.appsModeHint.isVisible = true
                binding.appsModeHint.text =
                    "Не удалось получить иконки. Проверь, что «Пульт для ТВ» на телевизоре запущен, и нажми «Обновить»."
            }
        }
    }

    private fun launchApp(app: AppInfo) {
        if (btMode) {
            toast(APPS_BT_UNAVAILABLE)
            return
        }
        if (atvMode) {
            launchAppAtv(app)
            return
        }
        val client = adb ?: return
        lifecycleScope.launch {
            runCatching { client.launchPackage(app.pkg) }
                .onSuccess { toast("Запускаю: ${app.name}") }
                .onFailure { toast("Не удалось запустить ${app.name}") }
        }
    }

    private fun launchAppAtv(app: AppInfo) {
        val client = atv ?: return
        val link = app.atvLink
        if (link == null) {
            offerPlayStore(app)
            return
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { client.launchAppLink(link, app.pkg) }
            }
            result.onSuccess { toast("Запускаю: ${app.name}") }
                .onFailure { error ->
                    if (error is AtvNotConnectedException) connectionLost()
                    toast("Не удалось запустить ${app.name}")
                }
        }
    }

    /** Для приложений без прямой ссылки открываем их страницу в Play Маркете. */
    private fun offerPlayStore(app: AppInfo) {
        AlertDialog.Builder(this)
            .setTitle(app.name)
            .setMessage("Без отладки это приложение нельзя открыть напрямую. Можно открыть его страницу в Play Маркете и нажать «Открыть» на телевизоре.")
            .setPositiveButton("Открыть Play Маркет") { _, _ ->
                val client = atv ?: return@setPositiveButton
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            client.launchAppLink(AppCatalog.playStoreLink(app.pkg), "com.android.vending")
                        }
                    }
                    if (result.isFailure) {
                        if (result.exceptionOrNull() is AtvNotConnectedException) connectionLost()
                        toast("Не удалось открыть Play Маркет")
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ---------------------------------------------------------------- экран

    private fun bindScreen() {
        binding.btnShot.setOnClickListener { lifecycleScope.launch { captureFrame() } }
        binding.swAuto.setOnCheckedChangeListener { _, _ ->
            if (selectedTab == 3) startScreenLoop()
        }

        val uiPrefs = getSharedPreferences(PultTheme.PREFS, Context.MODE_PRIVATE)
        binding.swMiniPad.isChecked = uiPrefs.getBoolean("mini_pad", false)
        binding.swMiniPad.setOnCheckedChangeListener { _, checked ->
            uiPrefs.edit().putBoolean("mini_pad", checked).apply()
            updateMiniPad(checked)
            if (checked) {
                toast("Мини-пульт включён. Перетаскивай его за полоску сверху.")
            }
        }
        miniPadScale = uiPrefs.getFloat(PultTheme.KEY_MINI_PAD_SCALE, 1f)
            .coerceIn(MIN_MINI_SCALE, MAX_MINI_SCALE)
        binding.btnMiniMinus.setOnClickListener { changeMiniPadScale(-0.1f) }
        binding.btnMiniPlus.setOnClickListener { changeMiniPadScale(0.1f) }
        applyMiniPadScale()
        updateMiniPad(binding.swMiniPad.isChecked)
        bindMiniPadDrag()

        // Экран прижат к верху карточки, чтобы мини-пульт помещался под ним и не закрывал картинку.
        binding.screenCard.addOnLayoutChangeListener { card, _, _, _, _, _, _, _, _ ->
            val max = card.height.coerceAtLeast(0)
            if (binding.screenImage.maxHeight != max) binding.screenImage.maxHeight = max
            clampMiniPad()
        }
        val slop = 18 * resources.displayMetrics.density
        binding.screenImage.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDownX = event.x
                    touchDownY = event.y
                }

                MotionEvent.ACTION_UP -> {
                    val dx = event.x - touchDownX
                    val dy = event.y - touchDownY
                    if (dx * dx + dy * dy > slop * slop) {
                        handleScreenSwipe(view, touchDownX, touchDownY, event.x, event.y)
                    } else {
                        handleScreenTap(view, event.x, event.y)
                    }
                }
            }
            true
        }
    }

    private fun startScreenLoop() {
        stopScreenLoop()
        if (atvMode || btMode) return
        if (!binding.swAuto.isChecked) return
        screenJob = lifecycleScope.launch {
            while (isActive) {
                captureFrame()
                // защищённое видео даёт почти пустой PNG — не гоняем кадры впустую
                delay(if (lastFrameBlack) 1500 else 500)
            }
        }
    }

    private fun stopScreenLoop() {
        screenJob?.cancel()
        screenJob = null
    }

    private fun updateMiniPad(show: Boolean) {
        val pad = binding.miniPad
        if (show && !pad.isVisible && !screenFullscreen) {
            // при включении возвращаем пульт в правый нижний угол
            pad.translationX = 0f
            pad.translationY = 0f
        }
        pad.isVisible = show && !screenFullscreen
    }

    private fun applyMiniPadScale() {
        val pad = binding.miniPad
        pad.scaleX = miniPadScale
        pad.scaleY = miniPadScale
    }

    private fun changeMiniPadScale(delta: Float) {
        val next = ((miniPadScale + delta) * 10f).roundToInt() / 10f
        val clamped = next.coerceIn(MIN_MINI_SCALE, MAX_MINI_SCALE)
        if (clamped == miniPadScale) return
        miniPadScale = clamped
        getSharedPreferences(PultTheme.PREFS, Context.MODE_PRIVATE)
            .edit().putFloat(PultTheme.KEY_MINI_PAD_SCALE, clamped).apply()
        applyMiniPadScale()
        clampMiniPad()
        binding.miniPad.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    /** Не даём пульту уехать за пределы карточки экрана. */
    private fun clampMiniPad() {
        val pad = binding.miniPad
        if (screenFullscreen) return
        val parent = pad.parent as? View ?: return
        if (parent.width == 0 || parent.height == 0) return
        val margin = (8 * resources.displayMetrics.density).toInt()
        val padW = (pad.width * miniPadScale).toInt()
        val padH = (pad.height * miniPadScale).toInt()
        val minTx = -(parent.width - padW - margin * 2).coerceAtLeast(0).toFloat()
        val minTy = -(parent.height - padH - margin * 2).coerceAtLeast(0).toFloat()
        pad.translationX = pad.translationX.coerceIn(minTx, 0f)
        pad.translationY = pad.translationY.coerceIn(minTy, 0f)
    }

    private fun bindMiniPadDrag() {
        val pad = binding.miniPad
        binding.miniHandle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    padDragX = event.rawX
                    padDragY = event.rawY
                    padStartTx = pad.translationX
                    padStartTy = pad.translationY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    pad.translationX = padStartTx + (event.rawX - padDragX)
                    pad.translationY = padStartTy + (event.rawY - padDragY)
                    clampMiniPad()
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    pad.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    true
                }

                else -> false
            }
        }
        pad.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // Масштабируем от правого нижнего угла, чтобы пульт рос вверх и влево.
            pad.pivotX = pad.width.toFloat()
            pad.pivotY = pad.height.toFloat()
            clampMiniPad()
        }
    }

    private suspend fun captureFrame() {
        if (capturing || atvMode || btMode) return
        val client = adb ?: return
        capturing = true
        try {
            if (frameBitmap == null) binding.screenProgress.isVisible = true
            val bytes = runCatching { client.screenshotPng() }.getOrNull()
            val bitmap = bytes?.let {
                withContext(Dispatchers.Default) {
                    android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size)
                }
            }
            if (bitmap != null) {
                frameBitmap = bitmap
                binding.screenImage.setImageBitmap(bitmap)
                // Чёрный кадр (видео с DRM-защитой) сжимается в крошечный PNG.
                lastFrameBlack = (bytes?.size ?: Int.MAX_VALUE) < BLACK_FRAME_BYTES
                binding.screenHint.isVisible = lastFrameBlack && !screenFullscreen
                binding.screenStatus.text = ""
                binding.screenStatus.isVisible = false
            } else {
                binding.screenStatus.text =
                    "Не удалось получить кадр. Проверь, что приставка не спит, и нажми «Обновить»."
                binding.screenStatus.isVisible = !screenFullscreen
            }
        } finally {
            capturing = false
            binding.screenProgress.isVisible = false
        }
    }

    /** Переводит точку касания на картинке в координаты экрана телевизора. */
    private fun toTvPoint(view: View, x: Float, y: Float): Pair<Int, Int>? {
        val bitmap = frameBitmap ?: return null
        val viewWidth = view.width.toFloat()
        val viewHeight = view.height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return null

        val scale = min(viewWidth / bitmap.width, viewHeight / bitmap.height)
        val left = (viewWidth - bitmap.width * scale) / 2f
        val top = (viewHeight - bitmap.height * scale) / 2f
        val touchX = ((x - left) / scale).toInt()
        val touchY = ((y - top) / scale).toInt()
        if (touchX !in 0 until bitmap.width || touchY !in 0 until bitmap.height) return null
        return touchX to touchY
    }

    private fun handleScreenTap(view: View, x: Float, y: Float) {
        if (atvMode) return
        val client = adb ?: return
        val point = toTvPoint(view, x, y) ?: return
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        lifecycleScope.launch {
            runCatching { client.shell("input tap ${point.first} ${point.second}") }
                .onFailure { connectionLost() }
        }
    }

    private fun handleScreenSwipe(view: View, fromX: Float, fromY: Float, toX: Float, toY: Float) {
        if (atvMode) return
        val client = adb ?: return
        val start = toTvPoint(view, fromX, fromY) ?: return
        val end = toTvPoint(view, toX, toY) ?: return
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        lifecycleScope.launch {
            runCatching {
                client.shell("input swipe ${start.first} ${start.second} ${end.first} ${end.second} 250")
            }.onFailure { connectionLost() }
        }
    }

    override fun onPause() {
        super.onPause()
        releaseGamepad()
        stopScreenLoop()
    }

    override fun onStart() {
        super.onStart()
        if (btMode) hid?.onHostVisible()
    }

    override fun onStop() {
        if (btMode) hid?.onHostHidden()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (btMode) {
            val controller = hid
            if (controller != null) {
                if (controller.state.value is HidState.Error) {
                    // Регистрация сорвалась в фоне (Android 15+ снимает HID-пульт
                    // у невидимого приложения) — экран снова перед нами, пробуем заново.
                    controller.restart()
                } else {
                    controller.onHostResume()
                }
            }
        }
        if (selectedTab == 3 && !atvMode && !btMode) startScreenLoop()
    }

    override fun onDestroy() {
        adbGamepad?.stop()
        adbGamepad = null
        releaseGamepad()
        reconnectJob?.cancel()
        if (atvMode) {
            val client = atv
            val listener = atvStateListener
            if (client != null && listener != null && client.stateListener === listener) {
                client.stateListener = null
            }
        }
        super.onDestroy()
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val MIN_MINI_SCALE = 0.7f
        const val MAX_MINI_SCALE = 1.5f

        const val SCREEN_ATV_UNAVAILABLE =
            "Экран недоступен без отладки: скриншоты и тапы работают только в режиме ADB."

        const val SCREEN_BT_UNAVAILABLE =
            "Экран недоступен в режиме Bluetooth: скриншоты и тапы работают только в режиме ADB."

        const val APPS_BT_UNAVAILABLE =
            "Запуск приложений недоступен в режиме Bluetooth. Он работает через ADB или Android TV Remote."

        const val GAMEPAD_PREFS = "gamepad"

        const val KEY_GP_VIBRATION = "vibration"
        const val KEY_GP_SCALE = "scale"
        const val KEY_GP_DEADZONE = "deadzone"
        const val KEY_GP_ORIENTATION = "orientation"

        const val HAT_UP = 1
        const val HAT_RIGHT = 2
        const val HAT_DOWN = 4
        const val HAT_LEFT = 8

        /** Отклонение стика от центра (в единицах 0..255), после которого он нажимает крестовину. */
        const val STICK_DPAD_THRESHOLD = 48

        val ATV_GAMEPAD_BUTTONS: List<Pair<Int, Int>> = listOf(
            HidReports.buttonMask(HidReports.PAD_A) to KeyCode.BUTTON_A,
            HidReports.buttonMask(HidReports.PAD_B) to KeyCode.BUTTON_B,
            HidReports.buttonMask(HidReports.PAD_X) to KeyCode.BUTTON_X,
            HidReports.buttonMask(HidReports.PAD_Y) to KeyCode.BUTTON_Y,
            HidReports.buttonMask(HidReports.PAD_L1) to KeyCode.BUTTON_L1,
            HidReports.buttonMask(HidReports.PAD_R1) to KeyCode.BUTTON_R1,
            HidReports.buttonMask(HidReports.PAD_L2) to KeyCode.BUTTON_L2,
            HidReports.buttonMask(HidReports.PAD_R2) to KeyCode.BUTTON_R2,
            HidReports.buttonMask(HidReports.PAD_L3) to KeyCode.BUTTON_THUMBL,
            HidReports.buttonMask(HidReports.PAD_R3) to KeyCode.BUTTON_THUMBR,
            HidReports.buttonMask(HidReports.PAD_START) to KeyCode.BUTTON_START,
            HidReports.buttonMask(HidReports.PAD_SELECT) to KeyCode.BUTTON_SELECT,
        )

        /** PNG чёрного кадра 1920×1080 весит ~20–25 КБ; обычный интерфейс — сотни КБ. */
        const val BLACK_FRAME_BYTES = 80_000
    }
}
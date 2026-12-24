package tv.pult.remote.ui

import android.Manifest
import android.app.Activity
import android.app.UiModeManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.pult.remote.PultApp
import tv.pult.remote.R
import tv.pult.remote.adb.AdbClient
import tv.pult.remote.adb.AdbKeyStore
import tv.pult.remote.atv.AtvBadCodeException
import tv.pult.remote.atv.AtvCertStore
import tv.pult.remote.atv.AtvNeedPairingException
import tv.pult.remote.atv.AtvPinMismatchException
import tv.pult.remote.atv.AtvRemoteClient
import tv.pult.remote.bt.HidRemoteController
import tv.pult.remote.bt.HidState
import tv.pult.remote.data.DeviceStore
import tv.pult.remote.data.Session
import tv.pult.remote.databinding.ActivityMainBinding
import tv.pult.remote.net.AgentClient
import tv.pult.remote.net.TvDiscovery

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: DeviceStore
    private lateinit var atvStore: AtvCertStore
    private var busy = false

    private var pendingAtvClient: AtvRemoteClient? = null
    private var pendingAtvIp: String = ""
    private var pendingAtvTvName: String = ""

    private var hid: HidRemoteController? = null
    private var hidJob: Job? = null
    private var btDialog: AlertDialog? = null
    private var btFlowActive = false
    private var btAutoConnect = false
    private var pendingDiscoverableAfterReady = false
    private var uiVisible = false
    private var errorWhileHidden = false

    private val btPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (hasBtPermissions()) {
            if (isBtEnabled()) startBtPairingFlow() else requestBtEnable()
        } else {
            setStatus("Нужны разрешения Bluetooth", false)
            binding.hint.text =
                "Без разрешения на Bluetooth пульт по Bluetooth работать не может. Разреши доступ к Bluetooth в настройках приложения."
        }
    }

    private val btEnableLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        if (isBtEnabled()) {
            startBtPairingFlow()
        } else {
            setStatus("Bluetooth выключен", false)
            binding.hint.text = "Включи Bluetooth на телефоне и нажми «Bluetooth-пульт (Яндекс ТВ)» ещё раз."
        }
    }

    private val btDiscoverableLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        hid?.onDiscoverableResult(result.resultCode != Activity.RESULT_CANCELED)
    }

    private sealed class AtvResult {
        class Connected(val client: AtvRemoteClient) : AtvResult()
        class NeedsPairing(val client: AtvRemoteClient, val reason: String?) : AtvResult()
        class Failed(val client: AtvRemoteClient?, val message: String) : AtvResult()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        PultTheme.apply(this)
        super.onCreate(savedInstanceState)

        if (isTelevision() && !intent.getBooleanExtra("phone_ui", false)) {
            startActivity(Intent(this, TvActivity::class.java))
            finish()
            return
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        store = DeviceStore(this)
        atvStore = AtvCertStore(this)
        // На Android 8.x класса BluetoothHidDevice ещё нет — не создаём контроллер.
        hid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            (application as PultApp).hid
        } else {
            null
        }
        bindHidState()

        binding.etIp.setText(store.ip.orEmpty())
        binding.etPort.setText(store.port.toString())

        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()
        binding.tvVersion.text = "Версия ${versionName ?: "—"}"

        binding.btnSecurity.setOnClickListener { showSecurity() }
        binding.btnTheme.setOnClickListener { showThemePicker() }
        binding.btnConnect.setOnClickListener { connect() }
        binding.btnScan.setOnClickListener { scan() }
        binding.btnAtv.setOnClickListener { connectAtv() }
        binding.btnBt.setOnClickListener { connectBt() }
        binding.btnOpenRemote.setOnClickListener { openRemote() }
        binding.linkHelp.setOnClickListener { showHelp() }
        binding.linkAtvHelp.setOnClickListener { showAtvHelp() }
        binding.linkBtHelp.setOnClickListener { showBtHelp() }

        val atv = Session.atv
        val hidClient = Session.hid
        when {
            Session.mode == Session.Mode.BT && hidClient != null -> {
                showConnected(Session.tvName, "Подключено по Bluetooth")
                binding.hint.text = if (hidClient.isConnected) {
                    "Готово. Пульт работает по Bluetooth."
                } else {
                    "Bluetooth-пульт переподключается… Если связи нет — нажми «Bluetooth-пульт (Яндекс ТВ)»."
                }
            }

            Session.mode == Session.Mode.ATV && atv != null -> {
                showConnected(Session.tvName, "Подключено без отладки")
                if (atv.isReady) {
                    binding.hint.text = "Готово. Работает без отладки — пульт, текст и запуск приложений."
                } else if (atv.state == AtvRemoteClient.State.DISCONNECTED) {
                    binding.hint.text = "Переподключаюсь к телевизору…"
                    reconnectAtv(atv, auto = true)
                } else if (atv.state == AtvRemoteClient.State.NEED_PAIRING ||
                    atv.state == AtvRemoteClient.State.PIN_MISMATCH
                ) {
                    setStatus("Нужно спарить заново", false)
                    binding.hint.text = "Телевизор больше не узнаёт телефон. Нажми «Подключить без отладки» и введи новый код с экрана ТВ."
                } else {
                    binding.hint.text = "Переподключаюсь к телевизору…"
                }
            }

            Session.adb != null -> showConnected(Session.tvName, "Подключено")

            else -> {
                setStatus("Не подключено", null)
                val saved = store.ip
                when {
                    store.mode == "bt" -> autoStartBt()
                    !saved.isNullOrBlank() -> if (store.mode == "atv") connectAtv(auto = true) else connect(auto = true)
                    else -> scan()
                }
            }
        }
    }

    private fun isTelevision(): Boolean {
        val manager = getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        return manager.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    private fun parseIp(): String? {
        val ip = binding.etIp.text.toString().trim().replace(" ", "")
        if (!Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(ip)) {
            toast("Введи IP-адрес приставки, например 192.168.0.50")
            return null
        }
        return ip
    }

    private fun setBusy(value: Boolean, status: String? = null) {
        busy = value
        binding.progress.isVisible = value
        binding.btnConnect.isEnabled = !value
        binding.btnScan.isEnabled = !value
        binding.btnAtv.isEnabled = !value
        binding.btnBt.isEnabled = !value
        if (status != null) setStatus(status, null)
    }

    // ------------------------------------------------------------------ ADB

    private fun connect(auto: Boolean = false) {
        if (busy) return
        val ip = parseIp() ?: return
        val port = binding.etPort.text.toString().toIntOrNull()?.takeIf { it in 1..65535 } ?: 5555
        store.ip = ip
        store.port = port

        setBusy(true, "Подключение…")
        binding.hint.text = "Подключаюсь к $ip:$port…"

        val hintJob = lifecycleScope.launch {
            delay(1700)
            if (busy) {
                binding.hint.text =
                    "Если на телевизоре появился запрос «Разрешить отладку», подтверди его с пульта."
            }
        }

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val client = AdbClient(ip, port, AdbKeyStore.get(this@MainActivity))
                    client.connect()
                    val model = runCatching { client.model() }.getOrDefault("")
                    client to model
                }
            }
            hintJob.cancel()
            setBusy(false)

            result.onSuccess { pair ->
                val client = pair.first
                val model = pair.second
                stopHid()
                Session.atv?.close()
                Session.atv = null
                Session.adb?.close()
                Session.adb = client
                Session.mode = Session.Mode.ADB
                Session.tvIp = ip
                Session.tvName = model.ifBlank { "Телевизор $ip" }
                store.name = Session.tvName
                store.mode = "adb"
                showConnected(Session.tvName, "Подключено")
                binding.hint.text = "Готово. Открывай пульт и печатай текст с телефона."
                connectAgent()
                if (!auto) {
                    toast("Подключено: ${Session.tvName}")
                    openRemote()
                }
            }.onFailure { error ->
                if (auto) setStatus("Не подключено", null) else setStatus("Не удалось подключиться", false)
                binding.hint.text = friendlyError(error, ip)
            }
        }
    }

    private fun connectAgent() {
        val adbClient = Session.adb ?: return
        lifecycleScope.launch {
            val agent = withContext(Dispatchers.IO) {
                val candidate = AgentClient(adbClient)
                if (candidate.connect()) candidate else {
                    candidate.close()
                    null
                }
            }
            if (agent != null) {
                Session.agent?.close()
                Session.agent = agent
            }
        }
    }

    // ------------------------------------------------------------------ без отладки (Android TV Remote)

    private fun connectAtv(auto: Boolean = false) {
        if (busy) return
        val ip = parseIp() ?: return
        if (auto && atvStore.pinFor(ip) == null) {
            setStatus("Не подключено", null)
            binding.hint.text = "Нажми «Подключить без отладки» и введи код с экрана телевизора."
            return
        }
        store.ip = ip
        setBusy(true, if (auto) "Подключение…" else "Подключение без отладки…")
        binding.hint.text = "Подключаюсь к $ip без отладки…"

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { tryConnectAtv(ip) }
            when (val r = result) {
                is AtvResult.Connected -> {
                    r.client.autoReconnect = true
                    val name = r.client.deviceModel?.takeIf { it.isNotBlank() }
                        ?: store.name?.takeIf { it.isNotBlank() }
                        ?: "Телевизор $ip"
                    activateAtv(r.client, ip, name)
                    finishAtvFlow()
                    binding.hint.text = "Готово. Работает без отладки — пульт, текст и запуск приложений."
                    if (!auto) {
                        toast("Подключено: ${Session.tvName}")
                        openRemote()
                    }
                }

                is AtvResult.NeedsPairing -> {
                    if (auto) {
                        r.client.close()
                        finishAtvFlow()
                        setStatus("Не подключено", null)
                        binding.hint.text =
                            r.reason ?: "Нужно спарить телефон с телевизором. Нажми «Подключить без отладки»."
                    } else {
                        startAtvPairing(ip, r.client, r.reason)
                    }
                }

                is AtvResult.Failed -> {
                    r.client?.close()
                    finishAtvFlow()
                    if (auto) setStatus("Не подключено", null) else setStatus("Не удалось подключиться", false)
                    binding.hint.text = r.message
                }
            }
        }
    }

    private fun tryConnectAtv(ip: String): AtvResult {
        val client = try {
            AtvRemoteClient(ip, atvStore.identity(), atvStore, ATV_CLIENT_NAME)
        } catch (e: Exception) {
            return AtvResult.Failed(null, "Не удалось подготовить ключ шифрования: ${e.message ?: "ошибка"}")
        }
        if (!client.isPaired) return AtvResult.NeedsPairing(client, null)
        return try {
            client.connect()
            AtvResult.Connected(client)
        } catch (e: AtvPinMismatchException) {
            AtvResult.NeedsPairing(client, e.message)
        } catch (e: AtvNeedPairingException) {
            AtvResult.NeedsPairing(client, e.message)
        } catch (e: Exception) {
            client.close()
            AtvResult.Failed(null, e.message ?: "Не удалось подключиться к $ip.")
        }
    }

    private fun reconnectAtv(client: AtvRemoteClient, auto: Boolean) {
        if (busy) return
        setBusy(true, "Подключение…")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { client.connect() } }
            setBusy(false)
            result.onSuccess {
                client.autoReconnect = true
                showConnected(Session.tvName, "Подключено без отладки")
                binding.hint.text = "Готово. Работает без отладки — пульт, текст и запуск приложений."
            }.onFailure { error ->
                if (error is AtvPinMismatchException || error is AtvNeedPairingException) {
                    setStatus("Нужно спарить заново", false)
                    binding.hint.text = "Телевизор больше не узнаёт телефон. Нажми «Подключить без отладки» и введи новый код с экрана ТВ."
                } else if (auto) {
                    setStatus("Не подключено", null)
                    binding.hint.text = "Не удалось подключиться к телевизору. Проверь Wi-Fi и нажми «Подключить без отладки»."
                } else {
                    setStatus("Не удалось подключиться", false)
                    binding.hint.text = error.message ?: "Не удалось подключиться к телевизору."
                }
            }
        }
    }

    private fun startAtvPairing(ip: String, client: AtvRemoteClient, reason: String?) {
        binding.progress.isVisible = true
        binding.hint.text = "Запрашиваю окно спаривания на телевизоре…"
        setStatus("Спаривание…", null)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { client.pairingStart() } }
            result.onSuccess { tvName ->
                pendingAtvClient = client
                pendingAtvIp = ip
                pendingAtvTvName = tvName
                binding.progress.isVisible = false
                binding.hint.text = "На телевизоре появилось окно с кодом. Введи код в приложении."
                setStatus("Ожидаю код с ТВ", null)
                askPairingCode(tvName, reason)
            }.onFailure { error ->
                client.close()
                finishAtvFlow()
                setStatus("Не удалось подключиться", false)
                binding.hint.text = error.message ?: "Не удалось начать спаривание."
            }
        }
    }

    private fun askPairingCode(tvName: String, error: String? = null) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            filters = arrayOf(InputFilter.LengthFilter(6))
            hint = "6 цифр или букв A–F"
            setSingleLine(true)
            setTextColor(pultColor(context, R.attr.pultTextPrimary))
            setHintTextColor(pultColor(context, R.attr.pultTextSecondary))
        }
        val container = FrameLayout(this).apply {
            val pad = (22 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 3, pad, 0)
            addView(input)
        }
        val message = buildString {
            append("На телевизоре появилось окно «Запрос на подключение устройства»")
            if (tvName.isNotBlank()) append(" (").append(tvName).append(")")
            append(". Введи код из него.")
            if (!error.isNullOrBlank()) append("\n\n").append(error)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Код с экрана телевизора")
            .setMessage(message)
            .setView(container)
            .setPositiveButton("Подключить", null)
            .setNegativeButton("Отмена") { _, _ -> cancelAtvPairing() }
            .setOnCancelListener { cancelAtvPairing() }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val code = input.text.toString().trim()
                if (!Regex("""^[0-9A-Fa-f]{6}$""").matches(code)) {
                    input.error = "Нужно 6 цифр или букв A–F"
                    return@setOnClickListener
                }
                dialog.dismiss()
                finishAtvPairing(code)
            }
            input.requestFocus()
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        }
        dialog.show()
    }

    private fun finishAtvPairing(code: String) {
        val client = pendingAtvClient ?: return
        val ip = pendingAtvIp
        val tvName = pendingAtvTvName
        binding.progress.isVisible = true
        binding.btnAtv.isEnabled = false
        setStatus("Проверяю код…", null)

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    client.pairingFinish(code)
                    client.connect()
                }
            }
            result.onSuccess {
                pendingAtvClient = null
                client.autoReconnect = true
                val name = client.deviceModel?.takeIf { it.isNotBlank() }
                    ?: tvName.takeIf { it.isNotBlank() }
                    ?: "Телевизор $ip"
                activateAtv(client, ip, name)
                finishAtvFlow()
                binding.hint.text = "Готово. Работает без отладки — пульт, текст и запуск приложений."
                toast("Подключено: ${Session.tvName}")
                openRemote()
            }.onFailure { error ->
                binding.progress.isVisible = false
                if (error is AtvBadCodeException) {
                    if (client.hasActivePairing) {
                        setStatus("Код не подошёл", false)
                        askPairingCode(tvName, error.message)
                    } else {
                        pendingAtvClient = null
                        client.close()
                        finishAtvFlow()
                        setStatus("Код не подошёл", false)
                        binding.hint.text = "Код не подошёл. Нажми «Подключить без отладки» ещё раз."
                    }
                } else {
                    pendingAtvClient = null
                    client.close()
                    finishAtvFlow()
                    setStatus("Не удалось подключиться", false)
                    binding.hint.text = error.message ?: "Не удалось завершить спаривание."
                }
            }
        }
    }

    private fun cancelAtvPairing() {
        val client = pendingAtvClient
        pendingAtvClient = null
        if (client != null) {
            runCatching { client.pairingCancel() }
            client.close()
        }
        finishAtvFlow()
        setStatus("Не подключено", null)
        binding.hint.text = "Спаривание отменено. Нажми «Подключить без отладки», чтобы попробовать снова."
    }

    private fun finishAtvFlow() {
        pendingAtvClient = null
        setBusy(false)
    }

    private fun activateAtv(client: AtvRemoteClient, ip: String, name: String) {
        stopHid()
        Session.adb?.close()
        Session.adb = null
        Session.agent?.close()
        Session.agent = null
        if (Session.atv !== client) Session.atv?.close()
        Session.atv = client
        Session.mode = Session.Mode.ATV
        Session.tvIp = ip
        Session.tvName = name
        store.ip = ip
        store.name = name
        store.mode = "atv"
        showConnected(name, "Подключено без отладки")
    }

    // ------------------------------------------------------------------ Bluetooth HID (Яндекс ТВ и др.)

    private fun bindHidState() {
        val controller = hid ?: return
        hidJob?.cancel()
        hidJob = lifecycleScope.launch {
            controller.state.collect { state -> onHidState(state) }
        }
    }

    private fun connectBt() {
        if (busy) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            setStatus("Bluetooth-пульт не поддерживается", false)
            binding.hint.text =
                "Bluetooth-пульт работает на Android 9 и новее. На этом телефоне используй ADB или подключение без отладки."
            return
        }
        if (!hasBtPermissions()) {
            setStatus("Нужно разрешение Bluetooth", null)
            binding.hint.text =
                "Разреши приложению доступ к Bluetooth — это нужно, чтобы телефон стал Bluetooth-пультом."
            btPermissionLauncher.launch(btPermissions())
            return
        }
        if (!isBtEnabled()) {
            requestBtEnable()
            return
        }

        val controller = hid ?: return
        when (controller.state.value) {
            is HidState.Connected -> {
                activateBt(controller, Session.tvName.takeIf { Session.mode == Session.Mode.BT && it.isNotBlank() } ?: store.name ?: "Телевизор", auto = false)
            }

            is HidState.Ready, is HidState.Discoverable -> {
                btAutoConnect = false
                btFlowActive = true
                binding.progress.isVisible = false
                showBtPairDialog()
                if (controller.state.value is HidState.Ready) requestDiscoverable()
                controller.connectNow()
            }

            is HidState.Connecting -> {
                btFlowActive = true
                binding.progress.isVisible = false
                showBtPairDialog()
            }

            is HidState.Registering -> {
                btAutoConnect = false
                btFlowActive = true
                pendingDiscoverableAfterReady = true
                binding.progress.isVisible = true
                setStatus("Bluetooth: подготовка…", null)
                binding.hint.text = "Регистрирую телефон как Bluetooth-пульт…"
                showBtPairDialog()
            }

            else -> {
                btAutoConnect = false
                btFlowActive = true
                pendingDiscoverableAfterReady = true
                binding.progress.isVisible = true
                setStatus("Bluetooth: подготовка…", null)
                binding.hint.text = "Регистрирую телефон как Bluetooth-пульт…"
                showBtPairDialog()
                if (controller.state.value is HidState.Error) controller.restart() else controller.start()
            }
        }
    }

    private fun autoStartBt() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (!hasBtPermissions() || !isBtEnabled()) {
            binding.hint.text =
                "Bluetooth-пульт: нажми «Bluetooth-пульт (Яндекс ТВ)», чтобы включить Bluetooth и подключиться."
            return
        }
        val controller = hid ?: return
        btAutoConnect = true
        btFlowActive = true
        pendingDiscoverableAfterReady = true
        binding.progress.isVisible = true
        setStatus("Подключение по Bluetooth…", null)
        binding.hint.text = "Ищу телевизор по Bluetooth…"
        if (controller.state.value is HidState.Error) controller.restart() else controller.start()
        controller.connectNow()
    }

    private fun startBtPairingFlow() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val controller = hid ?: return
        btAutoConnect = false
        btFlowActive = true
        binding.progress.isVisible = true
        setStatus("Bluetooth: подготовка…", null)
        binding.hint.text = "Регистрирую телефон как Bluetooth-пульт…"
        showBtPairDialog()
        when (controller.state.value) {
            is HidState.Ready, is HidState.Discoverable -> {
                binding.progress.isVisible = false
                requestDiscoverable()
            }

            is HidState.Connecting -> binding.progress.isVisible = false

            is HidState.Registering -> pendingDiscoverableAfterReady = true

            else -> {
                pendingDiscoverableAfterReady = true
                if (controller.state.value is HidState.Error) controller.restart() else controller.start()
            }
        }
    }

    private fun requestBtEnable() {
        setStatus("Bluetooth выключен", null)
        binding.hint.text = "Включи Bluetooth на телефоне."
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
        runCatching { btEnableLauncher.launch(intent) }.onFailure {
            binding.hint.text = "Не удалось открыть запрос на включение Bluetooth. Включи его в настройках телефона."
        }
    }

    private fun requestDiscoverable() {
        val controller = hid ?: return
        if (controller.state.value is HidState.Connected) return
        if (controller.state.value !is HidState.Discoverable) {
            // Видимость включается системным диалогом; после ответа придёт onDiscoverableResult.
            pendingDiscoverableAfterReady = false
        }
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
            putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, HidRemoteController.DISCOVERABLE_SECONDS)
        }
        runCatching { btDiscoverableLauncher.launch(intent) }.onFailure {
            binding.hint.text =
                "Не удалось включить видимость Bluetooth. Открой настройки Bluetooth и сделай телефон видимым вручную."
        }
    }

    private fun showBtPairDialog() {
        btDialog?.dismiss()
        val text = """
            Этот режим нужен для Яндекс ТВ с Алисой (и других телевизоров без ADB и Google TV Remote): телефон работает как обычный Bluetooth-пульт и клавиатура. Он же работает на Mi Box и других Android TV — как запасной способ, если ADB или «без отладки» не подходят.

            1. На телевизоре (Яндекс ТВ, Mi Box или другой Android TV) открой: Настройки → Пульты и аксессуары → Добавить аксессуар. На старых прошивках: Настройки → Bluetooth → Поиск устройств.
            2. Нажми «Сделать телефон видимым».
            3. Выбери в списке на ТВ «Пульт для ТВ» (или имя телефона) и подтверди сопряжение.

            Важно: сначала запусти этот режим и дождись надписи «Телефон виден по Bluetooth», и только потом сопрягай на телевизоре. Не сопрягай через настройки Bluetooth на телефоне — иначе ТВ не узнает в телефоне пульт. Держи приложение открытым на экране: на Android 15–16 пульт работает, только пока приложение видно (после сворачивания он восстановится сам при возврате).

            Если телефон уже сопряжён с ТВ (например, как телефон или аудиоустройство), приложение само попробует подключиться. Если не выходит — удали пару на ТВ и на телефоне и сопряги заново из меню ТВ «Добавить аксессуар».

            Работают кнопки пульта, громкость, цифры и латинский текст. После подключения появится вкладка «Игры» — телефон можно использовать как Bluetooth-геймпад. Русский текст, запуск приложений и экран по Bluetooth недоступны.
        """.trimIndent()

        btDialog = AlertDialog.Builder(this)
            .setTitle("Подключение по Bluetooth")
            .setMessage(text)
            .setPositiveButton("Сделать телефон видимым") { _, _ ->
                hid?.connectNow()
                when (hid?.state?.value) {
                    is HidState.Connected -> Unit
                    is HidState.Ready, is HidState.Discoverable -> requestDiscoverable()
                    is HidState.Connecting -> {
                        pendingDiscoverableAfterReady = true
                        binding.hint.text = "Сделаю телефон видимым сразу после подключения…"
                    }
                    else -> {
                        pendingDiscoverableAfterReady = true
                        binding.hint.text = "Сделаю телефон видимым, как только Bluetooth-пульт будет готов…"
                    }
                }
            }
            .setNegativeButton("Закрыть", null)
            .setOnDismissListener { btDialog = null }
            .show()
    }

    private fun onHidState(state: HidState) {
        when (state) {
            is HidState.Idle -> Unit

            is HidState.BluetoothOff -> {
                binding.progress.isVisible = false
                if (btFlowActive) {
                    setStatus("Bluetooth выключен", false)
                    binding.hint.text = "Включи Bluetooth на телефоне и попробуй ещё раз."
                }
            }

            is HidState.Unsupported -> {
                binding.progress.isVisible = false
                btFlowActive = false
                btAutoConnect = false
                btDialog?.dismiss()
                btDialog = null
                binding.btnOpenRemote.isEnabled = Session.adb != null || Session.atv != null
                setStatus("Bluetooth-пульт не поддерживается", false)
                binding.hint.text =
                    "Телефон не поддерживает режим Bluetooth HID (нужен Android 9+ и поддержка HID Device прошивкой). Используй ADB или подключение без отладки."
            }

            is HidState.PermissionRequired -> {
                binding.progress.isVisible = false
                btFlowActive = false
                setStatus("Нужны разрешения Bluetooth", false)
                binding.hint.text = "Разреши приложению доступ к Bluetooth в настройках."
            }

            is HidState.Registering -> {
                if (btFlowActive) {
                    binding.progress.isVisible = true
                    setStatus("Bluetooth: подготовка…", null)
                    binding.hint.text = "Регистрирую телефон как Bluetooth-пульт…"
                }
            }

            is HidState.Ready -> {
                if (btFlowActive) {
                    binding.progress.isVisible = false
                    setStatus("Bluetooth готов", null)
                    binding.hint.text =
                        "На телевизоре открой: Настройки → Пульты и аксессуары → Добавить аксессуар (или Настройки → Bluetooth → Поиск устройств). Если телефон уже был сопряжён с ТВ, приложение пробует подключиться само; если не выходит — удали пару на ТВ и на телефоне и сопряги заново из этого меню."
                    if (pendingDiscoverableAfterReady) {
                        pendingDiscoverableAfterReady = false
                        requestDiscoverable()
                    }
                    hid?.connectNow()
                } else if (Session.mode == Session.Mode.BT && Session.hid === hid) {
                    binding.progress.isVisible = false
                    setStatus("Bluetooth: нет связи", false)
                    binding.hint.text =
                        "Связь с телевизором по Bluetooth потеряна. Переподключаюсь… Если не получится — нажми «Bluetooth-пульт (Яндекс ТВ)» и сделай телефон видимым заново."
                    hid?.connectNow()
                }
            }

            is HidState.Discoverable -> {
                if (btFlowActive) {
                    binding.progress.isVisible = false
                    setStatus("Телефон виден по Bluetooth", null)
                    binding.hint.text =
                        "На телевизоре: Настройки → Пульты и аксессуары → Добавить аксессуар → выбери «Пульт для ТВ» (или имя телефона) и подтверди сопряжение."
                }
            }

            is HidState.Connecting -> {
                if (btFlowActive || Session.mode == Session.Mode.BT) {
                    binding.progress.isVisible = true
                    setStatus("Bluetooth: подключение…", null)
                    binding.hint.text = "Телевизор «${state.name}» подключается…"
                }
            }

            is HidState.Connected -> {
                binding.progress.isVisible = false
                btDialog?.dismiss()
                btDialog = null
                val already = Session.mode == Session.Mode.BT && Session.hid === hid
                val auto = btAutoConnect
                btFlowActive = false
                pendingDiscoverableAfterReady = false
                if (!already) {
                    activateBt(hid, state.name, auto)
                    if (!auto) toast("Подключено: ${state.name}")
                } else {
                    showConnected(Session.tvName, "Подключено по Bluetooth")
                }
                btAutoConnect = false
                binding.hint.text = "Готово. Пульт работает по Bluetooth: кнопки, громкость и латинский текст."
            }

            is HidState.Error -> {
                binding.progress.isVisible = false
                btFlowActive = false
                btAutoConnect = false
                pendingDiscoverableAfterReady = false
                if (!uiVisible) errorWhileHidden = true
                btDialog?.dismiss()
                btDialog = null
                setStatus("Bluetooth: ошибка", false)
                binding.hint.text = state.message
            }
        }
    }

    private fun activateBt(controller: HidRemoteController?, name: String, auto: Boolean) {
        val client = controller ?: return
        requestBtStopDiscovery()
        Session.adb?.close()
        Session.adb = null
        Session.agent?.close()
        Session.agent = null
        Session.atv?.close()
        Session.atv = null
        Session.hid = client
        Session.mode = Session.Mode.BT
        Session.tvIp = ""
        Session.tvName = name
        store.mode = "bt"
        store.name = name
        showConnected(name, "Подключено по Bluetooth")
        if (!auto) openRemote()
    }

    private fun requestBtStopDiscovery() {
        runCatching { hid?.cancelDiscoverable() }
    }

    private fun stopHid() {
        val controller = hid
        if (controller != null && controller.state.value !is HidState.Idle) {
            runCatching { controller.stop() }
        }
        if (Session.hid === controller) Session.hid = null
    }

    private fun hasBtPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return btPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun btPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE,
            )
        } else {
            emptyArray()
        }

    private fun isBtEnabled(): Boolean {
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter ?: return false
        return try {
            adapter.isEnabled
        } catch (_: SecurityException) {
            false
        }
    }

    // ------------------------------------------------------------------ общее

    private fun showConnected(name: String, statusText: String) {
        setStatus(statusText, true)
        binding.tvName.text = name
        binding.tvName.isVisible = true
        binding.btnOpenRemote.isEnabled = true
    }

    private fun scan() {
        if (busy) return
        setBusy(true, "Ищу устройства в сети…")
        binding.hint.text = "Сканирую сеть: ищу все приставки и ТВ — с отладкой (ADB), без отладки (Android TV Remote) и Chromecast."

        lifecycleScope.launch {
            val found = TvDiscovery(this@MainActivity).find()
            setBusy(false)
            if (found.isEmpty()) {
                setStatus("Не найдено", false)
                binding.hint.text =
                    "Ничего не нашлось. Проверь, что телефон и приставка в одной Wi-Fi сети. Для режима без отладки телевизор должен быть включён, а приставка — подключена к Wi-Fi или кабелю. Если на телефоне включён VPN — выключи его или разреши ему локальную сеть."
            } else {
                setStatus("Найдено устройств: ${found.size}", null)
                binding.hint.text = "Выбери устройство из списка — подключусь к нему."
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Найдено устройств: ${found.size}. К чему подключиться?")
                    .setItems(found.map { it.title }.toTypedArray()) { _, which ->
                        pickDevice(found[which])
                    }
                    .setNegativeButton("Отмена", null)
                    .show()
            }
        }
    }

    private fun pickDevice(device: TvDiscovery.Device) {
        binding.etIp.setText(device.ip)
        binding.etPort.setText(device.port.toString())
        binding.hint.text = device.name?.let { "Нашёл: $it" } ?: "Нашёл устройство ${device.ip}"
        if (device.adb) connect() else connectAtv()
    }

    private fun openRemote() {
        val btReady = Session.mode == Session.Mode.BT && Session.hid != null
        if (Session.adb == null && Session.atv == null && !btReady) {
            toast("Сначала подключись к телевизору")
            return
        }
        startActivity(Intent(this, RemoteActivity::class.java))
    }

    private fun showSecurity() {
        val text = """
            Что защищено:
            • PultTV не открывает портов на телефоне.
            • Агент на ТВ слушает только 127.0.0.1 внутри телевизора — снаружи к нему не подключиться, только через уже разрешённый ADB.
            • Режим «без отладки»: соединение зашифровано (TLS), сертификат ТВ запоминается и проверяется при каждом подключении.
            • Ключи доступа лежат только в приватной памяти телефона, резервные копии отключены.
            • Приложение не отправляет данные в интернет и не просит лишних разрешений.

            Про ADB (отладку по сети):
            • Порт 5555 на ТВ открыт для всей Wi-Fi сети и работает без шифрования — это системная отладка Android, а не PultTV.
            • Подключиться может только тот, кому на экране ТВ нажали «Разрешить отладку». Если нажать «Всегда разрешать», этот телефон будет подключаться без спроса.
            • Выключай «Отладку по сети» на ТВ, когда не пользуешься экраном и списком приложений.
            • Не используй ADB в чужом или гостевом Wi-Fi. Для постоянного пульта лучше «Подключить без отладки».
            • Если «Отладка по сети» не нужна совсем — выключи её в настройках разработчика на ТВ, порт закроется.
        """.trimIndent()
        AlertDialog.Builder(this)
            .setTitle("Безопасность")
            .setMessage(text)
            .setPositiveButton("Понятно", null)
            .setNeutralButton("Сбросить ключи доступа") { _, _ -> confirmResetKeys() }
            .show()
    }

    private fun confirmResetKeys() {
        AlertDialog.Builder(this)
            .setTitle("Сбросить ключи доступа?")
            .setMessage(
                "Будут удалены ключ ADB и сопряжение «без отладки» на этом телефоне. " +
                    "При следующем подключении телевизор снова запросит разрешение (или код)."
            )
            .setPositiveButton("Сбросить") { _, _ -> resetAccessKeys() }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun resetAccessKeys() {
        stopHid()
        Session.agent?.close()
        Session.agent = null
        Session.adb?.close()
        Session.adb = null
        Session.atv?.close()
        Session.atv = null
        Session.tvIp = ""
        Session.tvName = "Телевизор"
        AdbKeyStore.reset(this)
        atvStore.resetIdentity()
        atvStore.clearAllPins()
        store.ip = null
        store.name = null
        store.mode = "adb"
        binding.etIp.setText("")
        binding.tvName.isVisible = false
        binding.btnOpenRemote.isEnabled = false
        setStatus("Не подключено", null)
        binding.hint.text = "Ключи доступа удалены. При следующем подключении ТВ снова запросит разрешение."
        toast("Ключи доступа сброшены")
    }

    private fun showThemePicker() {
        val current = PultTheme.current(this)
        val labels = PultTheme.options.map { it.title }.toTypedArray()
        val checked = PultTheme.options.indexOfFirst { it.id == current }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Тема оформления")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val id = PultTheme.options[which].id
                dialog.dismiss()
                if (id != PultTheme.current(this)) {
                    PultTheme.save(this, id)
                    recreate()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun setStatus(text: String, connected: Boolean?) {
        binding.tvStatus.text = text
        binding.statusDot.setBackgroundResource(
            if (connected == true) R.drawable.bg_dot_on else R.drawable.bg_dot_off
        )
        binding.tvStatus.setTextColor(
            pultColor(
                this,
                when (connected) {
                    true -> R.attr.pultGood
                    false -> R.attr.pultBad
                    null -> R.attr.pultTextPrimary
                }
            )
        )
    }

    private fun friendlyError(error: Throwable, ip: String): String {
        val message = (error.message ?: "").lowercase()
        return when {
            message.contains("auth") || message.contains("unauthorized") ->
                "Приставка не дала доступ. На телевизоре должен появиться запрос «Разрешить отладку» — подтверди его и нажми «Подключить» ещё раз."

            message.contains("timed out") || message.contains("timeout") ->
                "Приставка не ответила за 45 секунд. Проверь IP ($ip) и что включена «Отладка по сети»."

            message.contains("refused") || message.contains("failed to connect") || message.contains("не удалось") ->
                "Не удалось подключиться к $ip. Проверь адрес, Wi-Fi и «Отладку по сети» на приставке."

            else -> "Ошибка подключения: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    private fun showHelp() {
        val text = """
            1. На приставке открой: Настройки → Устройство → О системе.
            2. Найди пункт «Сборка» и нажми на него 7 раз — включится режим разработчика.
            3. Вернись в Настройки → Устройство → Настройки разработчика.
            4. Включи «Отладку по USB» и «Отладку по сети» (ADB over network).
            5. Узнай IP приставки: Настройки → Сеть → твоя Wi-Fi сеть.
               Или не ищи вручную: нажми в приложении «Найти приставку в сети» — поиск просканирует сеть и покажет все приставки и ТВ (с отладкой, без отладки и Chromecast). Если на телефоне включён VPN — выключи его или разреши локальную сеть.
            6. Введи этот IP в приложении и нажми «Подключить».
            7. На телевизоре появится запрос — выбери «Разрешить» / «OK».

            На Mi Box S / Mi TV Stick пункты называются так же.
            Если не находишь — ищи слова «Сборка», «Отладка», «ADB».

            Отладка нужна для экрана телевизора и полного списка приложений.
            Без неё тоже можно: кнопка «Подключить без отладки».

            Вкладка «Игры» по ADB создаёт на телевизоре виртуальный HID-геймпад: он виден играм как настоящий джойстик (стики, крестовина, A/B/X/Y, L/R, Start/Select). Включи её перед запуском игры — например, Magic Rampage. На телевизоре игру с геймпадом удобнее открывать в её TV-версии.

            В настройках геймпада (шестерёнка) можно нажать «Расставить кнопки под себя»: тогда любую кнопку или стик можно перетащить в удобное место и отдельно увеличить или уменьшить. Раскладка запоминается отдельно для ландшафта и портрета, а кнопкой «Сброс кнопки» или «Сбросить» всё возвращается как было.
        """.trimIndent()

        AlertDialog.Builder(this)
            .setTitle("Как включить отладку")
            .setMessage(text)
            .setPositiveButton("Понятно", null)
            .setNeutralButton("Про русский текст") { _, _ -> showAgentHelp() }
            .show()
    }

    private fun showAtvHelp() {
        val text = """
            Режим без отладки работает через встроенный Android TV Remote. На телевизоре ничего включать и устанавливать не нужно.

            1. Телефон и телевизор — в одной Wi-Fi сети.
            2. Введи IP телевизора (Настройки → Сеть) и нажми «Подключить без отладки».
            3. На экране ТВ появится окно «Запрос на подключение устройства» с 6-символьным кодом.
            4. Введи код в приложении — телефон запомнит телевизор.

            Работает без отладки:
            • кнопки пульта, громкость, питание;
            • отправка текста в активное поле, включая русский;
            • «Поиск YouTube», запуск YouTube и Zona;
            • вкладка «Игры»: кнопки геймпада (A/B/X/Y, L/R, Start/Select) и крестовина уходят на ТВ как кнопки Android-геймпада; стики работают как крестовина. Подходит для игр, которые поддерживают управление с геймпада или клавиатуры. Игры, которым нужен «настоящий» джойстик (например, Magic Rampage), запускай в режиме ADB — там вкладка «Игры» создаёт на ТВ виртуальный HID-геймпад;
            • автопереподключение при обрыве связи.

            Недоступно без отладки:
            • экран телевизора и тапы по нему;
            • полный список установленных приложений (без отладки доступны YouTube и Zona, а для остальных можно открыть страницу в Play Маркете);
            • аналоговые стики (оси) и вибрация: протокол Android TV Remote передаёт только нажатия кнопок.

            Безопасность: соединение шифруется, телефон запоминает сертификат телевизора и не подключается к подменённому устройству. Данные никуда не отправляются.
        """.trimIndent()

        AlertDialog.Builder(this)
            .setTitle("Подключение без отладки")
            .setMessage(text)
            .setPositiveButton("Понятно", null)
            .show()
    }

    private fun showBtHelp() {
        val text = """
            Яндекс ТВ с Алисой (и телевизоры на Яндекс ТВ / YaOS) не поддерживают Android TV Remote и обычно не имеют включённой отладки ADB. Поэтому ADB и «Подключить без отладки» с ними не работают.

            На Mi Box и других Android TV этот способ тоже работает — как запасной вариант, если ADB или «без отладки» не подходят.

            Что делать: подключить телефон по Bluetooth.
            1. Включи Bluetooth на телефоне.
            2. Нажми в приложении «Bluetooth-пульт (Яндекс ТВ)» и разреши доступ к Bluetooth.
            3. На телевизоре открой: Настройки → Пульты и аксессуары → Добавить аксессуар. На старых прошивках: Настройки → Bluetooth → Поиск устройств.
            4. Нажми «Сделать телефон видимым» и выбери телефон в списке на ТВ.

            Сначала запусти этот режим и дождись надписи «Телефон виден по Bluetooth», и только потом сопрягай на телевизоре. Не сопрягай через настройки Bluetooth на телефоне: иначе ТВ не узнает в телефоне пульт. Держи приложение открытым на экране: на Android 15–16 пульт работает, только пока приложение видно; после сворачивания он восстановится сам, когда вернёшься в приложение.

            Если телефон уже сопряжён с ТВ (например, как телефон или аудиоустройство), приложение само попробует подключиться. Если не выходит — удали пару на ТВ и на телефоне и сопряги заново из меню ТВ «Добавить аксессуар».

            Телевизор увидит телефон как обычный Bluetooth-пульт и клавиатуру. Работают кнопки, громкость, цифры и латинский текст. После подключения появится вкладка «Игры»: телефон также работает как стандартный Bluetooth-геймпад (A/B/X/Y, L/R, стики, D-pad) в играх, которые поддерживают контроллер. Русский текст, запуск приложений и экран по Bluetooth недоступны. Выключенный телевизор включить по Bluetooth нельзя — нужен штатный пульт или кнопка на корпусе.

            Если Bluetooth-геймпад не подключается, а есть ADB-режим — вкладка «Игры» в ADB создаёт на ТВ виртуальный HID-геймпад, которому хватает обычной отладки.

            Если телевизор на Android TV (есть Google Play и YouTube), основной способ — ADB или «Подключить без отладки».
        """.trimIndent()

        AlertDialog.Builder(this)
            .setTitle("Яндекс ТВ и Bluetooth-пульт")
            .setMessage(text)
            .setPositiveButton("Понятно", null)
            .show()
    }

    private fun showAgentHelp() {
        val text = """
            ADB умеет печатать только латиницу. Чтобы вводить русский текст:

            1. Установи это же приложение на приставку (тот же APK).
            2. Открой его на телевизоре — запустится экран «Агент ввода».
            3. Нажми «Включить службу ввода» и включи «Пульт для ТВ» в списке служб.
            4. Вернись в это приложение и подключись к приставке по IP.

            После этого вкладка «Текст» на телефоне будет отправлять любые символы.
            Приложения открываются без агента — только через ADB.
            В режиме без отладки агент не нужен: русский текст отправляется напрямую.
        """.trimIndent()

        AlertDialog.Builder(this)
            .setTitle("Русский текст")
            .setMessage(text)
            .setPositiveButton("Ок", null)
            .show()
    }

    override fun onStart() {
        super.onStart()
        uiVisible = true
        hid?.onHostVisible()
    }

    override fun onStop() {
        uiVisible = false
        hid?.onHostHidden()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val controller = hid ?: return
        controller.onHostResume()
        if (errorWhileHidden && controller.state.value is HidState.Error) {
            errorWhileHidden = false
            val relevant = btFlowActive || btAutoConnect ||
                Session.mode == Session.Mode.BT || store.mode == "bt"
            if (relevant) {
                // Регистрация сорвалась, пока приложение было в фоне (на Android 15+
                // система снимает HID-пульт у невидимого приложения). Экран снова
                // перед нами — пробуем зарегистрироваться заново.
                btFlowActive = true
                btAutoConnect = true
                pendingDiscoverableAfterReady = true
                binding.progress.isVisible = true
                setStatus("Bluetooth: подготовка…", null)
                binding.hint.text = "Регистрирую телефон как Bluetooth-пульт…"
                controller.restart()
            }
        }
        errorWhileHidden = false
    }

    override fun onDestroy() {
        btDialog?.dismiss()
        btDialog = null
        super.onDestroy()
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val ATV_CLIENT_NAME = "PultTV"
    }
}

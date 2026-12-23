package tv.pult.remote.atv

import java.io.IOException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

open class AtvException(message: String) : Exception(message)
class AtvConnectException(message: String) : AtvException(message)
class AtvPairingException(message: String) : AtvException(message)
class AtvBadCodeException(message: String) : AtvException(message)
class AtvNeedPairingException(message: String) : AtvException(message)
class AtvPinMismatchException(message: String) : AtvException(message)
class AtvNotConnectedException(message: String = "Нет связи с телевизором") : AtvException(message)

/**
 * Клиент Android TV Remote v2: спаривание по 6-значному коду на порту 6467
 * и управление ТВ на порту 6466 (кнопки, текст, запуск по ссылке).
 *
 * Работает без отладки и без приложения-агента на ТВ. Все методы, кроме close()
 * и pairingCancel(), могут блокировать сеть — вызывать из фонового потока.
 */
class AtvRemoteClient(
    val host: String,
    private val identity: ClientIdentity,
    private val pinStore: AtvPinStore,
    private val clientName: String = "PultTV",
) {

    enum class State { DISCONNECTED, CONNECTING, CONNECTED, NEED_PAIRING, PIN_MISMATCH }

    @Volatile
    var state: State = State.DISCONNECTED
        private set

    @Volatile
    var deviceModel: String? = null
        private set

    @Volatile
    var deviceVendor: String? = null
        private set

    @Volatile
    var currentApp: String? = null
        private set

    @Volatile
    var isOn: Boolean = false
        private set

    /** Переподключаться ли автоматически при обрыве связи. */
    @Volatile
    var autoReconnect: Boolean = false

    @Volatile
    var stateListener: ((State) -> Unit)? = null

    @Volatile
    var appListener: ((String) -> Unit)? = null

    val isReady: Boolean
        get() {
            val conn = active ?: return false
            return conn.ready && !conn.socket.isClosed
        }

    val isPaired: Boolean
        get() = pinStore.pinFor(host) != null

    val hasActivePairing: Boolean
        get() = synchronized(pairingLock) { pairingSocket != null }

    private class Connection(val socket: SSLSocket, val frames: FrameIO) {
        val started = CountDownLatch(1)

        @Volatile
        var ready = false

        @Volatile
        var closedByUser = false
    }

    @Volatile
    private var active: Connection? = null

    @Volatile
    private var reconnectThread: Thread? = null

    private val connectLock = Any()
    private val lifecycleLock = Any()

    @Volatile
    private var imeCounter = 0

    @Volatile
    private var fieldCounter = 0

    @Volatile
    private var hasImeCounter = false

    @Volatile
    private var hasFieldCounter = false

    @Volatile
    private var activeFeatures = AtvProtocol.WANTED_FEATURES

    // ------------------------------------------------------------------ спаривание

    private val pairingLock = Any()

    @Volatile
    private var pairingSocket: SSLSocket? = null

    @Volatile
    private var pairingFrames: FrameIO? = null

    @Volatile
    private var pairingCert: X509Certificate? = null

    /**
     * Начинает спаривание: на экране ТВ должно появиться окно с кодом.
     * Возвращает имя телевизора из его сертификата (или "Телевизор <ip>").
     */
    fun pairingStart(): String {
        synchronized(pairingLock) { closePairingLocked() }

        val socket: SSLSocket
        try {
            val context = AtvTls.pairingContext(identity)
            socket = AtvTls.open(host, AtvProtocol.PAIR_PORT, context, SOCKET_TIMEOUT_MS, PAIR_READ_TIMEOUT_MS)
        } catch (e: Exception) {
            throw AtvConnectException(
                "Не удалось подключиться к телевизору ($host:${AtvProtocol.PAIR_PORT}). " +
                    "Проверь, что ТВ включён и в той же Wi-Fi сети."
            )
        }

        try {
            val frames = FrameIO(socket.inputStream, socket.outputStream)
            frames.write(AtvProtocol.pairingRequest(clientName))

            var gotAck = false
            var gotOptions = false
            while (true) {
                val raw = frames.read() ?: throw AtvPairingException("Телевизор закрыл соединение. Попробуй ещё раз.")
                val msg = try {
                    ProtoMsg.parse(raw)
                } catch (e: ProtoFormatException) {
                    throw AtvPairingException("Неожиданный ответ телевизора. Попробуй ещё раз.")
                }
                if (!AtvProtocol.isStatusOk(msg)) {
                    throw AtvPairingException("Телевизор отклонил подключение. Попробуй ещё раз.")
                }
                when {
                    msg.has(11) -> {
                        gotAck = true
                        frames.write(AtvProtocol.pairingOptions())
                    }

                    msg.has(20) -> {
                        if (!gotAck) throw AtvPairingException("Неожиданный ответ телевизора.")
                        gotOptions = true
                        frames.write(AtvProtocol.pairingConfiguration())
                    }

                    msg.has(31) -> {
                        if (!gotOptions) throw AtvPairingException("Неожиданный ответ телевизора.")
                        break
                    }

                    else -> throw AtvPairingException("Неожиданный ответ телевизора.")
                }
            }

            val cert = AtvTls.serverCertificate(socket)
                ?: throw AtvPairingException("Телевизор не прислал сертификат.")
            val name = runCatching { AtvTls.certificateName(cert) }.getOrNull()

            synchronized(pairingLock) {
                closePairingLocked()
                pairingSocket = socket
                pairingFrames = frames
                pairingCert = cert
            }
            return name ?: "Телевизор $host"
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw when (e) {
                is AtvException -> e
                is SocketTimeoutException -> AtvPairingException("Телевизор не ответил. Попробуй ещё раз.")
                else -> AtvPairingException("Не удалось начать спаривание: ${e.message ?: "ошибка связи"}")
            }
        }
    }

    /**
     * Завершает спаривание введённым кодом. Проверяет код локально по хешу
     * (как требует протокол), отправляет секрет и сохраняет отпечаток сертификата ТВ.
     * Если код введён с ошибкой, соединение спаривания остаётся открытым — можно повторить.
     */
    fun pairingFinish(rawCode: String) {
        val code = rawCode.trim().uppercase()
        if (!CODE_REGEX.matches(code)) {
            throw AtvBadCodeException("Код должен состоять из 6 цифр или букв A–F.")
        }
        val socket = pairingSocket
        val frames = pairingFrames
        val cert = pairingCert
        if (socket == null || frames == null || cert == null) {
            throw AtvPairingException("Спаривание не запущено. Нажми «Подключить без отладки» ещё раз.")
        }

        var keepSession = false
        try {
            val hash = AtvProtocol.pairingHash(identity, cert, code)
            val prefix = code.substring(0, 2).toInt(16)
            if ((hash[0].toInt() and 0xFF) != prefix) {
                keepSession = true
                throw AtvBadCodeException("Код не подошёл. Проверь код на экране телевизора.")
            }
            frames.write(AtvProtocol.pairingSecret(hash))

            while (true) {
                val raw = frames.read() ?: throw AtvPairingException("Телевизор отменил спаривание. Попробуй ещё раз.")
                val msg = try {
                    ProtoMsg.parse(raw)
                } catch (e: ProtoFormatException) {
                    throw AtvPairingException("Неожиданный ответ телевизора.")
                }
                val status = msg.int(2, 0)
                if (status == STATUS_BAD_SECRET) {
                    throw AtvBadCodeException("Телевизор не принял код. Попробуй ещё раз.")
                }
                if (status != STATUS_OK) {
                    throw AtvPairingException("Телевизор отклонил спаривание. Попробуй ещё раз.")
                }
                if (msg.has(41)) break // secret_ack
            }

            pinStore.savePin(host, AtvTls.pinOf(cert))
            synchronized(pairingLock) {
                if (pairingSocket === socket) closePairingLocked()
            }
        } catch (e: Exception) {
            if (!keepSession) closePairingIfSame(socket)
            throw when (e) {
                is AtvException -> e
                is SocketTimeoutException -> AtvPairingException("Телевизор не ответил. Попробуй ещё раз.")
                else -> AtvPairingException("Не удалось завершить спаривание: ${e.message ?: "ошибка связи"}")
            }
        }
    }

    /** Отменяет текущее спаривание (окно на ТВ закроется). */
    fun pairingCancel() {
        synchronized(pairingLock) { closePairingLocked() }
    }

    private fun closePairingIfSame(socket: SSLSocket) {
        synchronized(pairingLock) {
            if (pairingSocket === socket) closePairingLocked()
        }
    }

    private fun closePairingLocked() {
        runCatching { pairingSocket?.close() }
        pairingSocket = null
        pairingFrames = null
        pairingCert = null
    }

    // ------------------------------------------------------------------ подключение

    /**
     * Подключается к ТВ на порт 6466 и ждёт готовности (remote_start).
     * Бросает AtvNeedPairingException / AtvPinMismatchException / AtvConnectException.
     */
    fun connect(timeoutMs: Long = CONNECT_TIMEOUT_MS) {
        synchronized(connectLock) { connectLocked(timeoutMs, fromReconnect = false) }
    }

    private fun connectLocked(timeoutMs: Long, fromReconnect: Boolean) {
        val pin = pinStore.pinFor(host)
        if (pin == null) {
            setState(State.NEED_PAIRING)
            throw AtvNeedPairingException("Телевизор ещё не спарен. Нажми «Подключить без отладки».")
        }

        closeActive(user = true)
        setState(State.CONNECTING)

        val socket: SSLSocket
        try {
            val context = AtvTls.pinnedContext(identity, pin)
            socket = AtvTls.open(host, AtvProtocol.REMOTE_PORT, context, SOCKET_TIMEOUT_MS, 0)
        } catch (e: Exception) {
            if (isPinMismatch(e)) {
                setState(State.PIN_MISMATCH)
                throw AtvPinMismatchException(
                    "Сертификат телевизора изменился (или ТВ сброшен). Нужно спарить телефон заново."
                )
            }
            if (e is SSLException || e is CertificateException) {
                setState(State.NEED_PAIRING)
                throw AtvNeedPairingException("Телевизор не узнал телефон. Нужно спарить заново.")
            }
            if (!fromReconnect) setState(State.DISCONNECTED)
            throw AtvConnectException(
                "Не удалось подключиться к телевизору ($host:${AtvProtocol.REMOTE_PORT}). " +
                    "Проверь, что ТВ включён и в той же Wi-Fi сети."
            )
        }

        val frames = FrameIO(socket.inputStream, socket.outputStream)
        val conn = Connection(socket, frames)
        active = conn
        val reader = Thread({ readLoop(conn) }, "atv-remote-reader")
        reader.isDaemon = true
        reader.start()

        val deadline = System.currentTimeMillis() + timeoutMs
        var started = false
        while (System.currentTimeMillis() < deadline) {
            if (conn.started.await(50, TimeUnit.MILLISECONDS)) {
                started = true
                break
            }
            if (active !== conn || socket.isClosed) break
        }
        if (!started || active !== conn) {
            closeConnection(conn)
            if (!fromReconnect) setState(State.DISCONNECTED)
            throw AtvConnectException("Телевизор не ответил. Попробуй ещё раз.")
        }
    }

    /** Закрывает соединение и отключает автопереподключение. */
    fun close() {
        autoReconnect = false
        reconnectThread?.interrupt()
        reconnectThread = null
        pairingCancel()
        closeActive(user = true)
        setState(State.DISCONNECTED)
    }

    private fun closeActive(user: Boolean) {
        val conn = synchronized(lifecycleLock) {
            val current = active
            active = null
            if (current != null) {
                current.closedByUser = user || current.closedByUser
                current.ready = false
            }
            current
        }
        if (conn != null) {
            runCatching { conn.socket.close() }
            conn.started.countDown()
        }
    }

    private fun closeConnection(conn: Connection) {
        val cleared = synchronized(lifecycleLock) {
            conn.closedByUser = true
            conn.ready = false
            if (active === conn) {
                active = null
                true
            } else {
                false
            }
        }
        if (cleared) {
            runCatching { conn.socket.close() }
        }
    }

    // ------------------------------------------------------------------ чтение и команды

    private fun readLoop(conn: Connection) {
        try {
            while (true) {
                val raw = conn.frames.read() ?: break
                val incoming = try {
                    AtvProtocol.parseRemote(raw)
                } catch (e: ProtoFormatException) {
                    continue
                }
                handleIncoming(conn, incoming)
            }
        } catch (t: Throwable) {
            // обрыв связи или ошибка записи — обрабатываем ниже
        }

        conn.ready = false
        val wasCurrent = synchronized(lifecycleLock) {
            if (active === conn) {
                active = null
                true
            } else {
                false
            }
        }
        runCatching { conn.socket.close() }
        conn.started.countDown()

        if (wasCurrent && !conn.closedByUser) {
            if (autoReconnect) {
                setState(State.CONNECTING)
                scheduleReconnect()
            } else {
                setState(State.DISCONNECTED)
            }
        }
    }

    private fun handleIncoming(conn: Connection, incoming: AtvProtocol.Incoming) {
        when (incoming) {
            is AtvProtocol.Incoming.Configure -> {
                activeFeatures = AtvProtocol.WANTED_FEATURES and incoming.supportedFeatures
                incoming.model?.let { deviceModel = it }
                incoming.vendor?.let { deviceVendor = it }
                conn.frames.write(AtvProtocol.remoteConfigure(activeFeatures))
            }

            is AtvProtocol.Incoming.SetActive -> {
                conn.frames.write(AtvProtocol.remoteSetActive(activeFeatures))
            }

            is AtvProtocol.Incoming.Ping -> {
                conn.frames.write(AtvProtocol.remotePingResponse(incoming.value))
            }

            is AtvProtocol.Incoming.Started -> {
                isOn = incoming.started
                conn.ready = true
                conn.started.countDown()
                setState(State.CONNECTED)
            }

            is AtvProtocol.Incoming.ImeKeyInject -> {
                imeCounter = incoming.imeCounter
                fieldCounter = incoming.fieldCounter
                hasImeCounter = incoming.imeCounter != 0
                hasFieldCounter = incoming.fieldCounter != 0
                val app = incoming.appPackage
                if (!app.isNullOrBlank()) {
                    currentApp = app
                    runCatching { appListener?.invoke(app) }
                }
            }

            is AtvProtocol.Incoming.ImeShowRequest -> {
                val counter = incoming.counterField ?: return
                fieldCounter = counter
                hasFieldCounter = true
            }

            is AtvProtocol.Incoming.ImeBatchEdit -> {
                if (!hasImeCounter) imeCounter = incoming.imeCounter
                if (!hasFieldCounter) fieldCounter = incoming.fieldCounter
            }

            is AtvProtocol.Incoming.RemoteError -> Unit
            else -> Unit
        }
    }

    private fun scheduleReconnect() {
        if (!autoReconnect) return
        val existing = reconnectThread
        if (existing != null && existing.isAlive) return
        val thread = Thread({
            var delay = RECONNECT_MIN_DELAY_MS
            while (autoReconnect) {
                if (isReady) return@Thread
                try {
                    Thread.sleep(delay)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (!autoReconnect || isReady) return@Thread
                try {
                    synchronized(connectLock) { connectLocked(RECONNECT_TIMEOUT_MS, fromReconnect = true) }
                    return@Thread
                } catch (e: AtvPinMismatchException) {
                    return@Thread
                } catch (e: AtvNeedPairingException) {
                    return@Thread
                } catch (e: Throwable) {
                    delay = (delay * 2).coerceAtMost(RECONNECT_MAX_DELAY_MS)
                }
            }
        }, "atv-reconnect")
        thread.isDaemon = true
        reconnectThread = thread
        thread.start()
    }

    private fun sendCommand(payload: ByteArray) {
        val conn = active
        if (conn == null || !conn.ready || conn.socket.isClosed) {
            throw AtvNotConnectedException()
        }
        try {
            conn.frames.write(payload)
        } catch (e: IOException) {
            runCatching { conn.socket.close() }
            throw AtvNotConnectedException()
        }
    }

    fun sendKey(keyCode: Int) {
        sendCommand(AtvProtocol.remoteKeyInject(keyCode, AtvProtocol.DIRECTION_SHORT))
    }

    /** Нажатие с удержанием: кнопка остаётся нажатой на ТВ до [sendKeyUp]. */
    fun sendKeyDown(keyCode: Int) {
        sendCommand(AtvProtocol.remoteKeyInject(keyCode, AtvProtocol.DIRECTION_START_LONG))
    }

    /** Отпускание кнопки, нажатой через [sendKeyDown]. */
    fun sendKeyUp(keyCode: Int) {
        sendCommand(AtvProtocol.remoteKeyInject(keyCode, AtvProtocol.DIRECTION_END_LONG))
    }

    fun sendText(text: String) {
        if (text.isEmpty()) throw AtvException("Пустой текст")
        if (text.length > AtvProtocol.MAX_TEXT_CHARS) {
            throw AtvException("Слишком длинный текст: максимум ${AtvProtocol.MAX_TEXT_CHARS} символов.")
        }
        sendCommand(AtvProtocol.remoteImeBatchEdit(imeCounter, fieldCounter, text))
    }

    fun launchAppLink(link: String, packageName: String? = null) {
        val clean = link.trim()
        val cleanPkg = packageName?.trim()?.takeIf { it.isNotEmpty() }
        if (clean.isEmpty() || clean.length > AtvProtocol.MAX_LINK_CHARS) {
            throw AtvException("Некорректная ссылка для запуска")
        }
        if (cleanPkg != null && (cleanPkg.length > 200 || !cleanPkg.matches(Regex("[A-Za-z0-9._]+")))) {
            throw AtvException("Некорректный пакет приложения")
        }
        sendCommand(AtvProtocol.remoteAppLinkLaunch(clean, cleanPkg))
    }

    private fun setState(newState: State) {
        if (state != newState) {
            state = newState
            runCatching { stateListener?.invoke(newState) }
        }
    }

    private fun isPinMismatch(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 8) {
            val message = current.message.orEmpty()
            if (message.contains("pin_mismatch")) return true
            current = current.cause
            depth++
        }
        return false
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val RECONNECT_TIMEOUT_MS = 8_000L
        const val SOCKET_TIMEOUT_MS = 6_000
        const val PAIR_READ_TIMEOUT_MS = 15_000
        const val RECONNECT_MIN_DELAY_MS = 1_000L
        const val RECONNECT_MAX_DELAY_MS = 15_000L
        const val STATUS_OK = 200
        const val STATUS_BAD_SECRET = 402
        val CODE_REGEX = Regex("""^[0-9A-Fa-f]{6}$""")
    }
}

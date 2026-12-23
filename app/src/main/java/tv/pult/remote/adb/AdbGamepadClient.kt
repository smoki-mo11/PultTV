package tv.pult.remote.adb

import dadb.AdbStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.pult.remote.bt.HidReports
import java.io.IOException

/**
 * Виртуальный HID-геймпад для режима ADB.
 *
 * На телевизоре через `adb shell` запускается helper из этого же APK
 * ([tv.pult.remote.uhid.UhidGamepad]): он создаёт в `/dev/uhid` настоящее
 * игровое устройство, которое видят игры. Телефон отправляет ему по
 * stdin готовые 7-байтовые HID-отчёты, а читает из stdout `READY` / `PING`.
 *
 * Если поток оборвался, клиент сам перезапускает helper, пока его не
 * остановят через [stop].
 */
class AdbGamepadClient(
    private val adb: AdbClient,
    private val scope: CoroutineScope,
) {
    enum class State { STOPPED, STARTING, READY, ERROR }

    private val _state = MutableStateFlow(State.STOPPED)
    val state: StateFlow<State> = _state

    /** Последняя причина, по которой геймпад не поднялся (для сообщения пользователю). */
    @Volatile
    var lastError: String? = null
        private set

    private val reports = Channel<ByteArray>(Channel.CONFLATED)
    private var job: Job? = null

    @Volatile
    private var stream: AdbStream? = null

    @Volatile
    private var wanted = false

    fun start() {
        if (wanted && job?.isActive == true) return
        wanted = true
        _state.value = State.STARTING
        job = scope.launch(Dispatchers.IO) { runLoop() }
    }

    fun stop() {
        wanted = false
        job?.cancel()
        job = null
        val s = stream
        stream = null
        runCatching { s?.close() }
        _state.value = State.STOPPED
    }

    /** Отправляет состояние геймпада. Хранится только последнее — промежуточные не нужны. */
    fun send(state: HidReports.GamepadState) {
        if (wanted) reports.trySend(HidReports.gamepad(state))
    }

    private suspend fun runLoop() {
        var failures = 0
        while (wanted && currentCoroutineContext().isActive) {
            _state.value = State.STARTING
            val failure: Throwable? = try {
                runSession()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                t
            }
            stream = null
            if (!wanted) break
            lastError = failure?.message?.take(160) ?: "поток закрыт"
            _state.value = State.ERROR
            failures++
            delay(minOf(RETRY_DELAY_MS * failures, MAX_RETRY_DELAY_MS))
        }
        if (!wanted) _state.value = State.STOPPED
    }

    private suspend fun runSession() {
        withContext(Dispatchers.IO) {
            val apk = adb.apkPath()
            val command = "CLASSPATH='$apk' app_process /system/bin $HELPER_CLASS 2>/dev/null"
            val s = adb.openShell(command)
            stream = s
            try {
                // Если helper не ответил за отведённое время, закрываем поток — процесс завершится.
                val ready = CompletableDeferred<Unit>()
                val watchdog = scope.launch {
                    delay(READY_TIMEOUT_MS)
                    if (!ready.isCompleted) runCatching { s.close() }
                }
                val hello = try {
                    s.source.readUtf8Line()
                } finally {
                    ready.complete(Unit)
                    watchdog.cancel()
                }
                if (hello == null || !hello.startsWith("READY")) {
                    throw IOException(
                        hello?.removePrefix("ERROR ")?.take(120) ?: "виртуальный геймпад не запустился"
                    )
                }
                s.sink.write(HidReports.gamepad(HidReports.GamepadState()))
                s.sink.flush()
                _state.value = State.READY
                lastError = null

                coroutineScope {
                    val reader = launch {
                        while (true) {
                            s.source.readUtf8Line() ?: throw IOException("виртуальный геймпад отключился")
                        }
                    }
                    try {
                        for (report in reports) {
                            s.sink.write(report)
                            s.sink.flush()
                        }
                    } finally {
                        reader.cancel()
                        runCatching { s.close() }
                    }
                }
            } finally {
                if (stream === s) stream = null
                runCatching { s.close() }
            }
        }
    }

    private companion object {
        const val HELPER_CLASS = "tv.pult.remote.uhid.UhidGamepad"
        const val READY_TIMEOUT_MS = 12_000L
        const val RETRY_DELAY_MS = 1_500L
        const val MAX_RETRY_DELAY_MS = 6_000L
    }
}

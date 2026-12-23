package tv.pult.remote.net

import android.util.Base64
import dadb.AdbStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import tv.pult.remote.adb.AdbClient
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Клиент к агенту ввода на приставке.
 *
 * Агент на ТВ слушает только localhost (127.0.0.1:8765), поэтому наружу
 * в Wi-Fi он не доступен. Телефон открывает к нему поток через уже
 * авторизованное ADB-подключение (`tcp:8765` на стороне приставки) и
 * говорит по WebSocket прямо поверх этого потока. Отдельный порт на
 * телефоне не открывается.
 */
class AgentClient(private val adb: AdbClient) {

    /** Результат вставки текста на телевизоре. */
    data class Result(
        val ok: Boolean,
        val message: String? = null,
        val pkg: String? = null,
    )

    private class Conn(val stream: AdbStream) {
        @Volatile
        var open = false

        @Volatile
        var closing = false

        val writeLock = Any()
    }

    val connected = MutableStateFlow(false)

    @Volatile
    private var conn: Conn? = null

    @Volatile
    private var pending: CompletableDeferred<Result>? = null

    /** Версия протокола ТВ-агента из приветственного сообщения. */
    @Volatile
    var serverVersion: Int = 1
        private set

    /** Иконки умеет только агент версии 2 и новее. */
    val supportsIcons: Boolean
        get() = serverVersion >= 2

    private val iconLock = Any()
    private val iconWaiters = HashMap<String, CompletableDeferred<ByteArray?>>()

    @Volatile
    private var helloLatch: CountDownLatch? = null

    @Volatile
    var lastError: String? = null
        private set

    fun connect(timeoutMs: Long = 2500): Boolean {
        close()
        serverVersion = 1
        val hello = CountDownLatch(1)
        helloLatch = hello
        val stream = try {
            adb.openTcp(DEFAULT_PORT)
        } catch (e: Exception) {
            lastError = e.message
            return false
        }

        val keyBytes = ByteArray(16).also { random.nextBytes(it) }
        val key = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
        val request = buildString {
            append("GET / HTTP/1.1\r\n")
            append("Host: 127.0.0.1:").append(DEFAULT_PORT).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(key).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("\r\n")
        }

        val c = Conn(stream)
        conn = c
        val ready = CountDownLatch(1)
        Thread({ readLoop(c, key, ready) }, "pult-agent-reader").apply {
            isDaemon = true
            start()
        }

        try {
            synchronized(c.writeLock) {
                stream.sink.writeUtf8(request)
                stream.sink.flush()
            }
        } catch (e: Exception) {
            lastError = e.message
            dropConnection(c, "connection_lost")
            return false
        }

        val opened = try {
            ready.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!opened || !c.open) {
            if (lastError == null) lastError = "timeout"
            dropConnection(c, "connection_lost")
            return false
        }
        // Ждём короткое приветствие агента, чтобы узнать версию протокола.
        runCatching { hello.await(400, TimeUnit.MILLISECONDS) }
        connected.value = true
        return true
    }

    private fun dropConnection(c: Conn, reason: String) {
        c.closing = true
        runCatching { c.stream.close() }
        failIconWaiters()
        if (conn === c) {
            conn = null
            connected.value = false
            val waiter = pending
            pending = null
            waiter?.complete(Result(false, reason))
        }
    }

    /**
     * Отправляет текст и ждёт подтверждения от агента.
     * Если ответ не пришёл вовремя, считаем отправку успешной: телевизор
     * мог просто не успеть ответить, а повторная отправка вставит текст дважды.
     */
    suspend fun sendText(text: String, timeoutMs: Long = 2500): Result {
        if (text.length > MAX_TEXT_CHARS) return Result(false, "too_long")
        val c = conn
        if (c == null || !c.open) return Result(false, "no_connection")
        val waiter = CompletableDeferred<Result>()
        pending = waiter
        return try {
            val payload = JSONObject().put("t", "text").put("text", text).toString()
                .toByteArray(Charsets.UTF_8)
            sendFrame(c, OPCODE_TEXT, payload)
            withTimeoutOrNull(timeoutMs) { waiter.await() } ?: Result(true)
        } catch (e: Exception) {
            Result(false, e.message)
        } finally {
            if (pending === waiter) pending = null
        }
    }

    /**
     * Просит у ТВ-агента реальную иконку приложения в PNG.
     * Возвращает null, если агент старый, приложение не найдено или связь пропала.
     */
    suspend fun requestIcon(pkg: String, timeoutMs: Long = 3000): ByteArray? {
        if (!supportsIcons) return null
        val c = conn
        if (c == null || !c.open) return null
        val waiter = CompletableDeferred<ByteArray?>()
        synchronized(iconLock) { iconWaiters[pkg] = waiter }
        return try {
            val payload = JSONObject().put("t", "icon").put("pkg", pkg).toString()
                .toByteArray(Charsets.UTF_8)
            sendFrame(c, OPCODE_TEXT, payload)
            withTimeoutOrNull(timeoutMs) { waiter.await() }
        } catch (e: Exception) {
            null
        } finally {
            synchronized(iconLock) {
                if (iconWaiters[pkg] === waiter) iconWaiters.remove(pkg)
            }
        }
    }

    private fun completeIcon(pkg: String, bytes: ByteArray?) {
        val waiter = synchronized(iconLock) { iconWaiters.remove(pkg) }
        waiter?.complete(bytes)
    }

    private fun failIconWaiters() {
        val waiters = synchronized(iconLock) {
            val list = iconWaiters.values.toList()
            iconWaiters.clear()
            list
        }
        waiters.forEach { it.complete(null) }
    }

    fun close() {
        val c = conn
        conn = null
        connected.value = false
        if (c != null) {
            c.closing = true
            runCatching { c.stream.close() }
        }
        failIconWaiters()
        val waiter = pending
        pending = null
        waiter?.complete(Result(false, "closed"))
    }

    private fun readLoop(c: Conn, key: String, ready: CountDownLatch) {
        try {
            verifyHandshake(c.stream, key)
            c.open = true
            if (!c.closing) {
                connected.value = true
                ready.countDown()
            }
            val source = c.stream.source
            while (!c.closing) {
                val b0 = source.readByte().toInt() and 0xFF
                val b1 = source.readByte().toInt() and 0xFF
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var length = (b1 and 0x7F).toLong()
                if (length == 126L) {
                    length = source.readShort().toLong() and 0xFFFFL
                } else if (length == 127L) {
                    length = source.readLong()
                }
                if (length < 0 || length > MAX_FRAME_BYTES) throw IOException("frame too large")
                if (masked) throw IOException("masked server frame")
                val payload = if (length > 0) source.readByteArray(length) else ByteArray(0)
                when (opcode) {
                    OPCODE_TEXT -> handleMessage(String(payload, Charsets.UTF_8))
                    OPCODE_CLOSE -> break
                    OPCODE_PING -> runCatching { sendFrame(c, OPCODE_PONG, payload) }
                    OPCODE_PONG -> Unit
                    else -> Unit
                }
            }
        } catch (t: Throwable) {
            lastError = t.message
        } finally {
            c.open = false
            ready.countDown()
            dropConnection(c, "connection_lost")
        }
    }

    private fun verifyHandshake(stream: AdbStream, key: String) {
        val source = stream.source
        val status = source.readUtf8Line() ?: throw IOException("empty handshake")
        if (!status.startsWith("HTTP/1.1 101")) throw IOException("bad handshake")
        var accept: String? = null
        while (true) {
            val line = source.readUtf8Line() ?: throw IOException("incomplete handshake")
            if (line.isEmpty()) break
            if (line.lowercase().startsWith("sec-websocket-accept:")) {
                accept = line.substringAfter(':').trim()
            }
        }
        val expected = Base64.encodeToString(
            MessageDigest.getInstance("SHA-1")
                .digest((key + WS_GUID).toByteArray(Charsets.US_ASCII)),
            Base64.NO_WRAP
        )
        if (accept != expected) throw IOException("bad handshake accept")
    }

    private fun handleMessage(message: String) {
        if (message.isBlank()) return
        runCatching {
            val json = JSONObject(message)
            when (json.optString("t")) {
                "hello" -> {
                    serverVersion = json.optInt("v", 1)
                    helloLatch?.countDown()
                }

                "ok" -> {
                    val waiter = pending
                    pending = null
                    waiter?.complete(Result(true))
                }

                "err" -> {
                    val waiter = pending
                    pending = null
                    waiter?.complete(
                        Result(
                            ok = false,
                            message = json.optString("msg").ifBlank { null },
                            pkg = json.optString("pkg").ifBlank { null },
                        )
                    )
                }

                "icon" -> {
                    val pkg = json.optString("pkg")
                    val encoded = json.optString("png")
                    val bytes = if (encoded.isEmpty()) null else runCatching {
                        Base64.decode(encoded, Base64.DEFAULT)
                    }.getOrNull()
                    completeIcon(pkg, bytes)
                }

                "icon_missing" -> completeIcon(json.optString("pkg"), null)

                // Старый агент на незнакомый запрос отвечает pong — не ждём таймаут.
                "pong" -> failIconWaiters()
            }
        }
    }

    private fun sendFrame(c: Conn, opcode: Int, payload: ByteArray) {
        if (c.closing || !c.open) throw IOException("closed")
        synchronized(c.writeLock) {
            val sink = c.stream.sink
            sink.writeByte(0x80 or opcode)
            val length = payload.size
            when {
                length < 126 -> sink.writeByte(0x80 or length)
                length <= 0xFFFF -> {
                    sink.writeByte(0x80 or 126)
                    sink.writeShort(length)
                }

                else -> {
                    sink.writeByte(0x80 or 127)
                    sink.writeLong(length.toLong())
                }
            }
            val mask = ByteArray(4).also { random.nextBytes(it) }
            sink.write(mask)
            val masked = ByteArray(length) { i -> (payload[i].toInt() xor mask[i and 3].toInt()).toByte() }
            sink.write(masked)
            sink.flush()
        }
    }

    companion object {
        const val DEFAULT_PORT = 8765
        const val MAX_TEXT_CHARS = 8000
        private const val MAX_FRAME_BYTES = 512 * 1024L
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private val random = SecureRandom()
    }
}

package tv.pult.remote.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.java_websocket.WebSocket
import org.java_websocket.drafts.Draft
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.extensions.IExtension
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors

data class AgentState(
    val running: Boolean = false,
    val port: Int = TvAgent.DEFAULT_PORT,
    val connections: Int = 0,
    val lastText: String = "",
    val serviceEnabled: Boolean = false,
    val error: String? = null,
)

/**
 * Агент на приставке: принимает текст с телефона по WebSocket
 * и вставляет его в активное поле через службу доступности.
 *
 * Сервер слушает только 127.0.0.1 — из локальной сети он недоступен.
 * Телефон подключается к нему через уже авторизованный ADB-канал.
 */
object TvAgent {

    const val DEFAULT_PORT = 8765
    const val MAX_TEXT_CHARS = 8000

    private var server: AgentServer? = null
    private val _state = MutableStateFlow(AgentState())
    val state: StateFlow<AgentState> = _state

    @Volatile
    private var injector: ((String) -> String?)? = null

    @Volatile
    private var appContext: Context? = null

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    fun setInjector(value: ((String) -> String?)?) {
        injector = value
    }

    /**
     * Рисует реальную иконку установленного на ТВ приложения в PNG 128×128.
     * Вызывается из фонового потока агента; при ошибке возвращает null.
     */
    internal fun iconPng(pkg: String): ByteArray? {
        val context = appContext ?: return null
        return runCatching {
            val pm = context.packageManager
            val original = pm.getApplicationIcon(pkg)
            val drawable = original.constantState?.newDrawable()?.mutate() ?: original
            val size = ICON_SIZE_PX
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        }.getOrNull()
    }

    /** null — вставили, иначе код ошибки: "no_field", "failed", "no_service". */
    fun inject(text: String): String? {
        val target = injector ?: return "no_service"
        return target.invoke(text)
    }

    /** Пакет приложения, открытого на ТВ при последней попытке вставки. */
    fun activePackage(): String? = TvAccessibilityService.lastRootPackage

    @Synchronized
    fun start() {
        if (server != null) return
        val instance = AgentServer(DEFAULT_PORT)
        try {
            instance.start()
        } catch (e: Exception) {
            _state.update { it.copy(running = false, error = e.message) }
            return
        }
        server = instance
        _state.update {
            it.copy(
                running = true,
                port = DEFAULT_PORT,
                connections = 0,
                error = null,
            )
        }
    }

    @Synchronized
    fun stop() {
        val instance = server ?: return
        server = null
        runCatching { instance.stop(250) }
        _state.update { it.copy(running = false, connections = 0) }
    }

    fun isRunning(): Boolean = server != null

    fun setServiceEnabled(enabled: Boolean) {
        _state.update { it.copy(serviceEnabled = enabled) }
        if (enabled) start()
    }

    internal fun connectionsChanged(count: Int) {
        _state.update { it.copy(connections = count) }
    }

    internal fun textReceived(text: String) {
        _state.update { it.copy(lastText = text) }
    }

    internal fun serverFailed(message: String?) {
        server = null
        _state.update { it.copy(running = false, error = message) }
    }
}

private const val AGENT_MAX_FRAME_BYTES = 512 * 1024
private const val ICON_SIZE_PX = 128
private val ICON_PKG_REGEX = Regex("""^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$""")

class AgentServer(port: Int) : WebSocketServer(
    InetSocketAddress(InetAddress.getByName("127.0.0.1"), port),
    1,
    listOf<Draft>(Draft_6455(emptyList<IExtension>(), AGENT_MAX_FRAME_BYTES)),
) {

    private val iconExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "pult-agent-icons").apply { isDaemon = true }
    }

    override fun onOpen(conn: WebSocket?, handshake: ClientHandshake?) {
        if (conn == null) return
        // На ТВ одновременно нужен только один телефон: старые «зависшие»
        // подключения закрываем, чтобы переподключение после обрыва работало сразу.
        for (other in connections) {
            if (other !== conn) runCatching { other.close(1000, "replaced") }
        }
        conn.send("""{"t":"hello","v":2}""")
        TvAgent.connectionsChanged(connections.size)
    }

    override fun onClose(conn: WebSocket?, code: Int, reason: String?, remote: Boolean) {
        TvAgent.connectionsChanged(connections.size)
    }

    override fun onMessage(conn: WebSocket?, message: String?) {
        if (conn == null || message.isNullOrBlank()) return
        runCatching {
            val json = JSONObject(message)
            when (json.optString("t")) {
                "text" -> {
                    val text = json.optString("text")
                    if (text.length > TvAgent.MAX_TEXT_CHARS) {
                        conn.send("""{"t":"err","msg":"too_long"}""")
                        return
                    }
                    val error = TvAgent.inject(text)
                    if (error == null) {
                        TvAgent.textReceived(text)
                        conn.send("""{"t":"ok"}""")
                    } else {
                        val reply = JSONObject().put("t", "err").put("msg", error)
                        TvAgent.activePackage()?.let { reply.put("pkg", it) }
                        conn.send(reply.toString())
                    }
                }

                "icon" -> handleIconRequest(conn, json.optString("pkg"))

                else -> conn.send("""{"t":"pong"}""")
            }
        }.onFailure {
            runCatching { conn.send("""{"t":"err","msg":"bad"}""") }
        }
    }

    private fun handleIconRequest(conn: WebSocket, pkg: String) {
        if (!ICON_PKG_REGEX.matches(pkg)) {
            runCatching {
                conn.send(JSONObject().put("t", "icon_missing").put("pkg", pkg).toString())
            }
            return
        }
        iconExecutor.execute {
            val png = TvAgent.iconPng(pkg)
            val reply = if (png == null) {
                JSONObject().put("t", "icon_missing").put("pkg", pkg)
            } else {
                JSONObject()
                    .put("t", "icon")
                    .put("pkg", pkg)
                    .put("png", Base64.encodeToString(png, Base64.NO_WRAP))
            }
            runCatching { conn.send(reply.toString()) }
        }
    }

    override fun onError(conn: WebSocket?, ex: Exception?) {
        if (conn == null) TvAgent.serverFailed(ex?.message)
    }

    override fun onStart() {
        connectionLostTimeout = 15
        setMaxPendingConnections(4)
    }
}

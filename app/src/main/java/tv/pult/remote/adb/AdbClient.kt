package tv.pult.remote.adb

import dadb.AdbKeyPair
import dadb.AdbStream
import dadb.Dadb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URLEncoder

/**
 * Тонкая обёртка над ADB: подключение, shell-команды, кнопки и ввод текста.
 * Все операции сериализуются мьютексом, чтобы кнопки можно было жать быстро.
 * При обрыве связи (приставка уснула, Wi-Fi моргнул) выполняется одна
 * автоматическая попытка переподключения.
 */
class AdbClient(
    val host: String,
    val port: Int,
    private val keyPair: AdbKeyPair,
) {
    @Volatile
    private var dadb: Dadb? = null
    private val mutex = Mutex()

    private fun openLocked() {
        runCatching { dadb?.close() }
        dadb = null
        dadb = Dadb.create(
            host = host,
            port = port,
            keyPair = keyPair,
            connectTimeout = CONNECT_TIMEOUT,
            socketTimeout = SOCKET_TIMEOUT,
        )
    }

    suspend fun connect() = withContext(Dispatchers.IO) {
        mutex.withLock {
            openLocked()
            try {
                execute("echo pult_ok")
            } catch (t: Throwable) {
                runCatching { dadb?.close() }
                dadb = null
                throw t
            }
        }
    }

    /** Выполняет команду без захвата мьютекса. */
    private fun execute(command: String): String {
        val client = dadb ?: throw IOException("Нет соединения с приставкой")
        return try {
            client.shell(command).allOutput
        } catch (primary: IOException) {
            // очень старые прошивки без shell_v2 — пробуем «сырой» shell
            runCatching {
                client.open("shell:$command").use { stream -> stream.source.readUtf8() }
            }.getOrElse { throw primary }
        }
    }

    suspend fun shell(command: String): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                execute(command)
            } catch (first: IOException) {
                // переподключаемся и пробуем ещё раз
                runCatching { openLocked() }.getOrElse { throw first }
                execute(command)
            }
        }
    }

    suspend fun key(code: Int) {
        shell("input keyevent $code")
    }

    /** Ввод ASCII-текста. Для кириллицы используем ТВ-агент. */
    suspend fun inputText(text: String) {
        shell("input text ${shellQuote(text)}")
    }

    suspend fun model(): String = shell("getprop ro.product.model").trim()

    /**
     * Открывает интерактивный «сырой» shell-поток (без pty): stdin и stdout
     * идут напрямую в запущенную команду, поэтому через него можно гонять
     * бинарные данные в обе стороны. Нужен для виртуального uhid-геймпада.
     */
    fun openShell(command: String): AdbStream {
        val client = dadb ?: throw IOException("Нет соединения с приставкой")
        return client.open("shell:$command")
    }

    /** Путь к установленному на ТВ APK PultTV (в нём же лежит uhid-helper). */
    suspend fun apkPath(): String {
        val output = shell("pm path $SELF_PACKAGE")
        val path = output.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("package:") }
            ?.removePrefix("package:")
            ?.trim()
        if (path.isNullOrEmpty() || !path.startsWith("/") || path.contains('\'')) {
            throw IOException("Не удалось найти APK PultTV на ТВ")
        }
        return path
    }

    /**
     * Открывает поток к TCP-порту на самом ТВ (localhost устройства) через ADB.
     * Используется для защищённого туннеля к агенту ввода: сам агент наружу не смотрит.
     */
    fun openTcp(port: Int): AdbStream {
        if (port !in 1..65535) throw IOException("Некорректный порт")
        val client = dadb ?: throw IOException("Нет соединения с приставкой")
        return client.open("tcp:$port")
    }

    /**
     * Кадр экрана телевизора в PNG.
     * Картинка передаётся в base64: так бинарные данные гарантированно
     * не пострадают при передаче через shell.
     */
    suspend fun screenshotPng(): ByteArray? {
        val encoded = runCatching { shell("screencap -p | base64") }.getOrNull()?.trim()
        if (encoded.isNullOrEmpty()) return null
        val compact = encoded.replace("\n", "").replace("\r", "").replace(" ", "")
        val bytes = runCatching { java.util.Base64.getDecoder().decode(compact) }.getOrNull() ?: return null
        if (bytes.size < 8 || bytes[0] != 0x89.toByte() || bytes[1] != 0x50.toByte()) return null
        return bytes
    }

    suspend fun youtubeSearch(query: String) {
        val url = "https://www.youtube.com/results?search_query=" + URLEncoder.encode(query, "UTF-8")
        // На ТВ ссылку youtube.com перехватывают браузеры и VK — адресуем прямо YouTube.
        for (pkg in YOUTUBE_PACKAGES) {
            val output = runCatching {
                shell("am start -a android.intent.action.VIEW -d ${shellQuote(url)} -p ${shellQuote(pkg)}")
            }.getOrDefault("")
            if (!output.contains("Error")) return
        }
        shell("am start -a android.intent.action.VIEW -d ${shellQuote(url)}")
    }

    suspend fun launchPackage(pkg: String) {
        if (!PACKAGE_NAME.matches(pkg)) return
        val resolved = runCatching {
            shell(
                "cmd package resolve-activity --brief -a android.intent.action.MAIN " +
                    "-c android.intent.category.LEANBACK_LAUNCHER ${shellQuote(pkg)}"
            )
        }.getOrDefault("")
        val component = resolved.lineSequence()
            .map { it.trim() }
            .lastOrNull { COMPONENT_NAME.matches(it) }
        if (component != null) {
            shell("am start -n ${shellQuote(component)}")
        } else {
            shell("monkey -p ${shellQuote(pkg)} -c android.intent.category.LEANBACK_LAUNCHER 1")
        }
    }

    /** Список приложений, которые есть в лончере ТВ. */
    suspend fun listApps(): List<String> {
        val leanback = runCatching {
            shell("cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER")
        }.getOrDefault("")
        val launcher = runCatching {
            shell("cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER")
        }.getOrDefault("")

        val packages = linkedSetOf<String>()
        for (block in listOf(leanback, launcher)) {
            for (raw in block.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("priority") || line.startsWith("Activity #")) continue
                if (line.startsWith("packageName=")) {
                    packages.add(line.removePrefix("packageName=").trim())
                    continue
                }
                val slash = line.indexOf('/')
                if (slash > 1) {
                    val pkg = line.substring(0, slash)
                    if (pkg.contains('.') && !pkg.contains('=')) packages.add(pkg)
                }
            }
        }
        return packages.toList().sorted()
    }

    fun close() {
        runCatching { dadb?.close() }
        dadb = null
    }

    private companion object {
        const val CONNECT_TIMEOUT = 8_000
        const val SOCKET_TIMEOUT = 45_000
        const val SELF_PACKAGE = "tv.pult.remote"
        val YOUTUBE_PACKAGES = listOf("com.google.android.youtube.tv", "com.google.android.youtube")
        val PACKAGE_NAME = Regex("""^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$""")
        val COMPONENT_NAME = Regex("""^[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+$""")

        /** Безопасное экранирование для shell (mksh): строка в одинарных кавычках. */
        fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    }
}

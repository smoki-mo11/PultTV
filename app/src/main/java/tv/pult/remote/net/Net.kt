package tv.pult.remote.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.zip.CRC32

object Net {

    const val ADB_PORT = 5555
    const val ATV_PORT = 6466

    /** Интерфейсы, через которые не сканируем: мобильный интернет, VPN, туннели. */
    private val skipPrefixes = listOf(
        "rmnet", "ccmni", "pdp", "tun", "ppp", "dummy", "clat", "v4-", "ip6tnl", "sit", "lo", "p2p",
    )

    private fun usableInterface(name: String): Boolean {
        val lower = name.lowercase()
        return skipPrefixes.none { lower.startsWith(it) }
    }

    /** Все локальные IPv4-адреса телефона в Wi-Fi/Ethernet сети (обычно один). */
    fun localIpv4List(): List<String> {
        val preferred = mutableListOf<String>()
        val others = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                if (!usableInterface(nif.name)) continue
                val lower = nif.name.lowercase()
                val isWifiOrEth = lower.startsWith("wlan") || lower.startsWith("eth") ||
                    lower.startsWith("ap") || lower.startsWith("swlan") || lower.startsWith("wifi")
                val addresses = nif.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address !is Inet4Address) continue
                    if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                    if (!address.isSiteLocalAddress) continue
                    val ip = address.hostAddress ?: continue
                    val list = if (isWifiOrEth) preferred else others
                    if (ip !in list) list += ip
                }
            }
        } catch (e: Exception) {
            // ignore
        }
        return preferred + others
    }

    fun localIpv4(): String? = localIpv4List().firstOrNull()

    private fun openSocket(ip: String, port: Int, connectTimeoutMs: Int): Socket? {
        return try {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(ip, port), connectTimeoutMs)
                socket
            } catch (e: Exception) {
                runCatching { socket.close() }
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    fun isPortOpen(ip: String, port: Int, timeoutMs: Int = 250): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Проверяет, что на порту действительно ADB: отправляет минимальный пакет CNXN
     * и ждёт ответ CNXN или AUTH. Отсекает ложные «открытые порты» (VPN, прокси).
     */
    private fun verifyAdb(ip: String, port: Int, timeoutMs: Int): Boolean {
        val payload = "host::\u0000".toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply { update(payload) }
        val command = 0x4e584e43 // CNXN
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command)
            .putInt(0x01000001)
            .putInt(4096)
            .putInt(payload.size)
            .putInt(crc.value.toInt())
            .putInt(command.inv())
            .array()
        val socket = openSocket(ip, port, 400) ?: return false
        return try {
            socket.use { s ->
                s.soTimeout = timeoutMs
                val out = s.getOutputStream()
                out.write(header)
                out.write(payload)
                out.flush()
                val reply = ByteArray(24)
                val input = s.getInputStream()
                var read = 0
                while (read < 24) {
                    val n = input.read(reply, read, 24 - read)
                    if (n < 0) return false
                    read += n
                }
                val replyCommand = ByteBuffer.wrap(reply, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
                replyCommand == 0x4e584e43 || replyCommand == 0x48545541 // CNXN или AUTH
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Проверяет, что на порту действительно TLS-сервер Android TV Remote: отправляет
     * ClientHello и ждёт TLS-ответ (ServerHello или Alert). Обычный TCP-прокси так не ответит.
     */
    private fun verifyTls(ip: String, port: Int, timeoutMs: Int): Boolean {
        val socket = openSocket(ip, port, 400) ?: return false
        return try {
            socket.use { s ->
                s.soTimeout = timeoutMs
                val out = s.getOutputStream()
                out.write(tlsClientHello())
                out.flush()
                val input = s.getInputStream()
                val head = ByteArray(3)
                var read = 0
                while (read < 3) {
                    val n = input.read(head, read, 3 - read)
                    if (n < 0) return false
                    read += n
                }
                val type = head[0].toInt() and 0xff
                (type == 0x15 || type == 0x16) &&
                    (head[1].toInt() and 0xff) == 0x03 &&
                    (head[2].toInt() and 0xff) in 0..4
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun tlsClientHello(): ByteArray {
        val random = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val suites = intArrayOf(0x1301, 0x1302, 0xc02f, 0xc030, 0x009c, 0x009d)
        val body = ByteArrayOutputStream()
        body.write(0x03)
        body.write(0x03)
        body.write(random)
        body.write(0x00) // session id length
        val suitesLen = suites.size * 2
        body.write((suitesLen shr 8) and 0xff)
        body.write(suitesLen and 0xff)
        for (suite in suites) {
            body.write((suite shr 8) and 0xff)
            body.write(suite and 0xff)
        }
        body.write(0x01) // compression methods length
        body.write(0x00) // null compression
        val handshake = body.toByteArray()
        val record = ByteArrayOutputStream()
        record.write(0x16) // handshake
        record.write(0x03) // TLS 1.x record version
        record.write(0x01)
        val recordLen = handshake.size + 4
        record.write((recordLen shr 8) and 0xff)
        record.write(recordLen and 0xff)
        record.write(0x01) // ClientHello
        record.write((handshake.size shr 16) and 0xff)
        record.write((handshake.size shr 8) and 0xff)
        record.write(handshake.size and 0xff)
        record.write(handshake)
        return record.toByteArray()
    }

    /** Проверяет несколько портов на одном адресе параллельно. */
    private suspend fun openPorts(ip: String, ports: List<Int>, timeoutMs: Int): List<Int> =
        coroutineScope {
            ports.map { port ->
                async(Dispatchers.IO) { if (isPortOpen(ip, port, timeoutMs)) port else null }
            }.awaitAll().filterNotNull()
        }

    private fun subnetPrefixes(): List<String> {
        val prefixes = linkedSetOf<String>()
        for (ip in localIpv4List()) {
            val prefix = ip.substringBeforeLast('.', "")
            if (prefix.isNotEmpty()) prefixes += prefix
        }
        return prefixes.toList()
    }

    /** Сканирует /24 всех локальных подсетей телефона. */
    suspend fun scanPort(port: Int, timeoutMs: Int = 250): List<String> = coroutineScope {
        val locals = localIpv4List()
        val prefixes = subnetPrefixes()
        if (prefixes.isEmpty()) return@coroutineScope emptyList()
        val gate = Semaphore(96)
        val jobs = prefixes.flatMap { prefix ->
            (1..254).map { last ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        val ip = "$prefix.$last"
                        if (ip in locals) null else if (isPortOpen(ip, port, timeoutMs)) ip else null
                    }
                }
            }
        }
        jobs.awaitAll()
            .filterNotNull()
            .sortedBy { it.substringAfterLast('.').toIntOrNull() ?: 0 }
    }

    /**
     * Сканирует /24 всех локальных подсетей телефона и возвращает адреса,
     * у которых открыт хотя бы один из портов. Значение — список открытых портов.
     */
    suspend fun scanHosts(ports: List<Int>, timeoutMs: Int = 250): Map<String, List<Int>> = coroutineScope {
        val locals = localIpv4List()
        val prefixes = subnetPrefixes()
        if (prefixes.isEmpty()) return@coroutineScope emptyMap()
        val gate = Semaphore(48)
        val jobs = prefixes.flatMap { prefix ->
            (1..254).map { last ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        val ip = "$prefix.$last"
                        if (ip in locals) {
                            null
                        } else {
                            val open = openPorts(ip, ports, timeoutMs)
                            if (open.isEmpty()) null else ip to open
                        }
                    }
                }
            }
        }
        jobs.awaitAll()
            .filterNotNull()
            .sortedBy { it.first.substringAfterLast('.').toIntOrNull() ?: 0 }
            .toMap()
    }

    /**
     * Сканирует сеть и подтверждает каждый открытый порт протоколом устройства
     * (ADB — пакетом CNXN, Android TV Remote — TLS). Это защищает от ложных
     * срабатываний, когда активный VPN принимает все соединения на себя.
     */
    suspend fun scanVerified(
        ports: List<Int> = listOf(ADB_PORT, ATV_PORT),
        timeoutMs: Int = 320,
    ): Map<String, List<Int>> {
        val raw = scanHosts(ports, timeoutMs)
        if (raw.isEmpty()) return emptyMap()
        val gate = Semaphore(64)
        val checks = coroutineScope {
            raw.flatMap { (ip, openPorts) ->
                openPorts.map { port ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            val ok = when (port) {
                                ADB_PORT -> verifyAdb(ip, port, VERIFY_TIMEOUT_MS)
                                ATV_PORT -> verifyTls(ip, port, VERIFY_TIMEOUT_MS)
                                else -> true
                            }
                            if (ok) ip to port else null
                        }
                    }
                }
            }.awaitAll().filterNotNull()
        }
        return checks.groupBy({ it.first }, { it.second })
            .entries
            .sortedBy { entry -> entry.key.split('.').fold(0L) { acc, part -> acc * 256 + (part.toIntOrNull() ?: 0) } }
            .associate { it.key to it.value }
    }

    private const val VERIFY_TIMEOUT_MS = 800
}

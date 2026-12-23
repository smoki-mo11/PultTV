package tv.pult.remote.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Поиск приставок и телевизоров в локальной сети.
 *
 * 1. Перебираем все адреса во всех локальных подсетях телефона (/24) и проверяем порты:
 *    ADB (5555) и Android TV Remote (6466).
 * 2. Параллельно слушаем mDNS: Android TV Remote, ADB и Chromecast (его обычно
 *    анонсирует любая приставка с Android TV, даже без отладки). Из mDNS берём имя
 *    устройства и добавляем найденные устройства, даже если порты не ответили.
 */
class TvDiscovery(private val context: Context) {

    data class Device(
        val ip: String,
        val port: Int,
        val name: String?,
        val adb: Boolean = false,
        val atv: Boolean = false,
        val cast: Boolean = false,
    ) {
        val title: String
            get() {
                val base = "${name ?: "Устройство"} — $ip"
                val modes = listOfNotNull(
                    if (adb) "ADB" else null,
                    if (atv) "без отладки" else null,
                    if (cast) "Chromecast" else null,
                ).joinToString(" + ")
                return if (modes.isEmpty()) base else "$base ($modes)"
            }
    }

    private data class MdnsInfo(
        var name: String? = null,
        var friendly: String? = null,
        var adb: Boolean = false,
        var atv: Boolean = false,
        var cast: Boolean = false,
    )

    suspend fun find(): List<Device> = coroutineScope {
        val scanJob = async(Dispatchers.IO) { Net.scanVerified(listOf(Net.ADB_PORT, Net.ATV_PORT)) }
        val mdnsJob = async(Dispatchers.IO) { mdnsInfo(MDNS_TIMEOUT_MS) }

        val hosts = scanJob.await()
        val mdns = mdnsJob.await()

        val ips = linkedSetOf<String>()
        ips += hosts.keys
        ips += mdns.keys
        ips.removeAll(Net.localIpv4List().toSet())

        ips.map { ip ->
            val ports = hosts[ip].orEmpty()
            val info = mdns[ip]
            val adb = 5555 in ports || info?.adb == true
            val atv = 6466 in ports || info?.atv == true
            val name = info?.friendly?.takeIf { it.isNotBlank() }
                ?: info?.name?.takeIf { it.isNotBlank() }
            Device(
                ip = ip,
                port = if (adb) 5555 else 6466,
                name = name,
                adb = adb,
                atv = atv,
                cast = info?.cast == true,
            )
        }.sortedBy { it.ip.split('.').fold(0L) { acc, part -> acc * 256 + (part.toIntOrNull() ?: 0) } }
    }

    /** Имена и признаки устройств из mDNS: ATV Remote, ADB и Chromecast. */
    private fun mdnsInfo(timeoutMs: Long): Map<String, MdnsInfo> {
        val result = ConcurrentHashMap<String, MdnsInfo>()
        val manager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
            ?: return emptyMap()
        val pending = ConcurrentLinkedQueue<Pair<String, NsdServiceInfo>>()
        val seen = ConcurrentHashMap.newKeySet<String>()
        val listeners = mutableListOf<NsdManager.DiscoveryListener>()

        fun listen(type: String) {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit

                override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit

                override fun onDiscoveryStarted(serviceType: String?) = Unit

                override fun onDiscoveryStopped(serviceType: String?) = Unit

                override fun onServiceLost(info: NsdServiceInfo?) = Unit

                override fun onServiceFound(info: NsdServiceInfo?) {
                    val service = info ?: return
                    val key = "$type|${service.serviceName}"
                    if (seen.add(key)) pending.add(type to service)
                }
            }
            listeners += listener
            runCatching { manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
        }

        listen(SERVICE_ATV)
        listen(SERVICE_ADB)
        listen(SERVICE_CAST)

        try {
            Thread.sleep(timeoutMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        for (listener in listeners) {
            runCatching { manager.stopServiceDiscovery(listener) }
        }

        // NsdManager не любит параллельные resolveService — разрешаем по очереди.
        val deadline = SystemClock.elapsedRealtime() + RESOLVE_TOTAL_MS
        while (pending.isNotEmpty() && SystemClock.elapsedRealtime() < deadline) {
            val (type, service) = pending.poll() ?: break
            val resolved = resolve(manager, service, RESOLVE_ONE_MS) ?: continue
            val host = resolved.host
            if (host !is Inet4Address) continue
            val ip = host.hostAddress ?: continue
            val info = result.getOrPut(ip) { MdnsInfo() }
            when (type) {
                SERVICE_ATV -> {
                    info.atv = true
                    if (info.name.isNullOrBlank()) info.name = resolved.serviceName
                }

                SERVICE_ADB -> {
                    info.adb = true
                    if (info.name.isNullOrBlank()) info.name = resolved.serviceName
                }

                SERVICE_CAST -> {
                    info.cast = true
                    val fn = attribute(resolved, "fn")
                    if (!fn.isNullOrBlank()) info.friendly = fn
                    else if (info.friendly.isNullOrBlank()) info.friendly = resolved.serviceName
                }
            }
        }
        return result
    }

    private fun resolve(manager: NsdManager, service: NsdServiceInfo, timeoutMs: Long): NsdServiceInfo? {
        val latch = CountDownLatch(1)
        val holder = AtomicReference<NsdServiceInfo?>(null)
        val started = runCatching {
            manager.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    latch.countDown()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo?) {
                    holder.set(serviceInfo)
                    latch.countDown()
                }
            })
        }.isSuccess
        if (!started) return null
        return try {
            if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) holder.get() else null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    private fun attribute(info: NsdServiceInfo, key: String): String? {
        val bytes = info.attributes?.entries
            ?.firstOrNull { it.key.equals(key, ignoreCase = true) }
            ?.value ?: return null
        return runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()
    }

    private companion object {
        const val SERVICE_ATV = "_androidtvremote2._tcp"
        const val SERVICE_ADB = "_adb._tcp"
        const val SERVICE_CAST = "_googlecast._tcp"
        const val MDNS_TIMEOUT_MS = 3_000L
        const val RESOLVE_TOTAL_MS = 2_500L
        const val RESOLVE_ONE_MS = 800L
    }
}

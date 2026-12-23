package tv.pult.remote.atv

import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * TLS для Android TV Remote v2.
 *
 * Телевизор использует самоподписанный сертификат, поэтому обычная проверка цепочки
 * не работает. Вместо неё:
 *  - при первом спаривании (порт 6467) принимаем сертификат ТВ и запоминаем его SHA-256;
 *  - при каждом подключении к пульту (порт 6466) сверяем сертификат ТВ с сохранённым
 *    отпечатком (pin). Если сертификат подменили или ТВ сбросили — соединение отклоняется.
 */
object AtvTls {

    fun pairingContext(identity: ClientIdentity): SSLContext = build(identity, null, allowAny = true)

    fun pinnedContext(identity: ClientIdentity, pin: ByteArray): SSLContext = build(identity, pin, allowAny = false)

    private fun build(identity: ClientIdentity, expectedPin: ByteArray?, allowAny: Boolean): SSLContext {
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("no_cert")
                if (allowAny) return
                if (expectedPin == null || !MessageDigest.isEqual(pinOf(leaf), expectedPin)) {
                    throw CertificateException("pin_mismatch")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(arrayOf(identity.keyManager()), arrayOf(trust), SecureRandom())
        return context
    }

    fun open(
        host: String,
        port: Int,
        context: SSLContext,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): SSLSocket {
        val raw = Socket()
        try {
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(host, port), connectTimeoutMs)
            // Таймаут на время TLS-рукопожатия, чтобы оно не могло зависнуть навсегда.
            raw.soTimeout = connectTimeoutMs
            val ssl = context.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            ssl.startHandshake()
            ssl.soTimeout = readTimeoutMs
            return ssl
        } catch (t: Throwable) {
            runCatching { raw.close() }
            throw t
        }
    }

    fun pinOf(cert: X509Certificate): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded)

    fun serverCertificate(ssl: SSLSocket): X509Certificate? =
        ssl.session.peerCertificates.firstOrNull() as? X509Certificate

    /**
     * Имя телевизора из его сертификата.
     * Примеры subject: CN=atvremote/darcy/darcy/SHIELD Android TV/XX:XX:... ,
     * dnQualifier=fugu/fugu/Nexus Player/CN=atvremote/XX:XX:...
     */
    fun certificateName(cert: X509Certificate): String? {
        val dn = runCatching { cert.subjectX500Principal.name }.getOrNull() ?: return null
        val attrs = HashMap<String, String>()
        val current = StringBuilder()
        fun flush() {
            val part = current.toString()
            current.setLength(0)
            val eq = part.indexOf('=')
            if (eq > 0) {
                attrs[part.substring(0, eq).trim().lowercase()] = unescape(part.substring(eq + 1).trim())
            }
        }
        var i = 0
        while (i < dn.length) {
            val c = dn[i]
            if (c == '\\' && i + 1 < dn.length) {
                current.append(c).append(dn[i + 1])
                i += 2
                continue
            }
            if (c == ',' || c == '+') {
                flush()
                i++
                continue
            }
            current.append(c)
            i++
        }
        flush()

        // В Java/Android атрибут dnQualifier может называться по OID 2.5.4.46.
        val dnQualifier = attrs["dnqualifier"] ?: attrs["2.5.4.46"]
        if (!dnQualifier.isNullOrBlank()) {
            return dnQualifier.split('/').lastOrNull()?.trim()?.ifBlank { null }
        }
        val cn = attrs["cn"] ?: return null
        val parts = cn.split('/')
        return if (parts.size > 1) {
            parts[parts.size - 2].trim().ifBlank { null }
        } else {
            cn.trim().ifBlank { null }
        }
    }

    private fun unescape(value: String): String {
        if (value.indexOf('\\') < 0) return value
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                out.append(value[i + 1])
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }
}

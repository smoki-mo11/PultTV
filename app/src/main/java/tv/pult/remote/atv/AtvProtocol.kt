package tv.pult.remote.atv

import java.math.BigInteger
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.security.cert.X509Certificate

/**
 * Сообщения протокола Android TV Remote v2 (тот же, что использует приложение Google TV).
 *
 * Соединение всегда TLS. На порту 6467 происходит спаривание (6-значный код на ТВ),
 * на порту 6466 — управление: кнопки, текст через IME, запуск приложений по ссылке.
 * Protobuf-схемы: polo.proto (спаривание) и remotemessage.proto (пульт).
 */
object AtvProtocol {

    const val PAIR_PORT = 6467
    const val REMOTE_PORT = 6466

    /** Ограничение на размер одного protobuf-кадра. Реальные сообщения — сотни байт. */
    const val MAX_FRAME_BYTES = 64 * 1024

    const val MAX_TEXT_CHARS = 4000
    const val MAX_LINK_CHARS = 2000

    // Feature-биты из RemoteConfigure.
    const val FEATURE_PING = 1 shl 0
    const val FEATURE_KEY = 1 shl 1
    const val FEATURE_IME = 1 shl 2
    const val FEATURE_POWER = 1 shl 5
    const val FEATURE_VOLUME = 1 shl 6
    const val FEATURE_APP_LINK = 1 shl 9

    /** Запрашиваемые возможности. Голос (VOICE) не запрашиваем — он не используется. */
    const val WANTED_FEATURES = FEATURE_PING or FEATURE_KEY or FEATURE_IME or
        FEATURE_POWER or FEATURE_VOLUME or FEATURE_APP_LINK

    const val DIRECTION_START_LONG = 1
    const val DIRECTION_END_LONG = 2
    const val DIRECTION_SHORT = 3

    private const val STATUS_OK = 200
    private const val STATUS_BAD_SECRET = 402

    private const val ENCODING_HEXADECIMAL = 3
    private const val ROLE_INPUT = 1
    private const val CODE_LENGTH = 6

    // ------------------------------------------------------------------ спаривание

    fun pairingRequest(clientName: String): ByteArray = outer(
        10,
        ProtoWriter()
            .string(1, "atvremote")
            .string(2, clientName)
            .toByteArray()
    )

    fun pairingOptions(): ByteArray = outer(
        20,
        ProtoWriter()
            .bytes(1, ProtoWriter().uint(1, ENCODING_HEXADECIMAL).uint(2, CODE_LENGTH).toByteArray())
            .uint(3, ROLE_INPUT)
            .toByteArray()
    )

    fun pairingConfiguration(): ByteArray = outer(
        30,
        ProtoWriter()
            .bytes(1, ProtoWriter().uint(1, ENCODING_HEXADECIMAL).uint(2, CODE_LENGTH).toByteArray())
            .uint(2, ROLE_INPUT)
            .toByteArray()
    )

    fun pairingSecret(secret: ByteArray): ByteArray = outer(
        40,
        ProtoWriter().bytes(1, secret).toByteArray()
    )

    private fun outer(payloadField: Int, payload: ByteArray): ByteArray = ProtoWriter()
        .rawVarint(1, 2) // protocol_version
        .rawVarint(2, STATUS_OK.toLong())
        .bytes(payloadField, payload)
        .toByteArray()

    internal fun isStatusOk(msg: ProtoMsg): Boolean = msg.int(2, 0) == STATUS_OK

    internal fun isBadSecret(msg: ProtoMsg): Boolean = msg.int(2, 0) == STATUS_BAD_SECRET

    /**
     * Хеш для подтверждения кода спаривания:
     * SHA-256(modulus клиента || exponent клиента || modulus ТВ || exponent ТВ || байты кода[2..5]).
     * Первый байт хеша должен совпадать с первыми двумя hex-символами кода.
     */
    fun pairingHash(identity: ClientIdentity, serverCert: X509Certificate, code: String): ByteArray {
        val clientPub = identity.certificate.publicKey as? RSAPublicKey
            ?: throw IllegalStateException("Ключ клиента не RSA")
        val serverPub = serverCert.publicKey as? RSAPublicKey
            ?: throw IllegalStateException("Ключ телевизора не RSA")
        val md = MessageDigest.getInstance("SHA-256")
        md.update(unsignedBytes(clientPub.modulus))
        md.update(unsignedBytes(clientPub.publicExponent))
        md.update(unsignedBytes(serverPub.modulus))
        md.update(unsignedBytes(serverPub.publicExponent))
        md.update(hexToBytes(code.substring(2)))
        return md.digest()
    }

    private fun unsignedBytes(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        var start = 0
        while (start < raw.size - 1 && raw[start] == 0.toByte()) start++
        return if (start == 0) raw else raw.copyOfRange(start, raw.size)
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "hex length" }
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    // ------------------------------------------------------------------ пульт

    fun remoteConfigure(activeFeatures: Int): ByteArray {
        val deviceInfo = ProtoWriter()
            .uint(3, 1)
            .string(4, "1")
            .string(5, "atvremote")
            .string(6, "1.0.0")
            .toByteArray()
        val body = ProtoWriter()
            .uint(1, activeFeatures)
            .bytes(2, deviceInfo)
            .toByteArray()
        return ProtoWriter().bytes(1, body).toByteArray()
    }

    fun remoteSetActive(activeFeatures: Int): ByteArray {
        val body = ProtoWriter().uint(1, activeFeatures).toByteArray()
        return ProtoWriter().bytes(2, body).toByteArray()
    }

    fun remoteKeyInject(keyCode: Int, direction: Int = DIRECTION_SHORT): ByteArray {
        val body = ProtoWriter().uint(1, keyCode).uint(2, direction).toByteArray()
        return ProtoWriter().bytes(10, body).toByteArray()
    }

    fun remotePingResponse(value: Int): ByteArray {
        val body = ProtoWriter().uint(1, value).toByteArray()
        return ProtoWriter().bytes(9, body).toByteArray()
    }

    fun remoteImeBatchEdit(imeCounter: Int, fieldCounter: Int, text: String): ByteArray {
        val length = text.length
        val textFieldStatus = ProtoWriter()
            .uint(1, length)
            .uint(2, length)
            .string(3, text)
            .toByteArray()
        val editInfo = ProtoWriter()
            .uint(1, 1) // insert
            .bytes(2, textFieldStatus)
            .toByteArray()
        val body = ProtoWriter()
            .uint(1, imeCounter)
            .uint(2, fieldCounter)
            .bytes(3, editInfo)
            .toByteArray()
        return ProtoWriter().bytes(21, body).toByteArray()
    }

    /**
     * Запуск приложения/ссылки через Android TV Remote.
     * Поля: 1 — ссылка, 2 — пакет приложения, 3 — разрешить переход
     * в Play Маркет, если приложение на ТВ не найдено.
     */
    fun remoteAppLinkLaunch(link: String, packageName: String? = null): ByteArray {
        val body = ProtoWriter()
            .string(1, link)
            .apply { if (packageName != null) string(2, packageName) }
            .bool(3, true)
            .toByteArray()
        return ProtoWriter().bytes(90, body).toByteArray()
    }

    sealed class Incoming {
        data class Configure(
            val supportedFeatures: Int,
            val model: String?,
            val vendor: String?,
            val appVersion: String?,
        ) : Incoming()

        data class SetActive(val active: Int) : Incoming()
        data class Started(val started: Boolean) : Incoming()
        data class Ping(val value: Int) : Incoming()
        data class ImeKeyInject(val imeCounter: Int, val fieldCounter: Int, val appPackage: String?) : Incoming()
        data class ImeShowRequest(val counterField: Int?) : Incoming()
        data class ImeBatchEdit(val imeCounter: Int, val fieldCounter: Int) : Incoming()
        data class VolumeLevel(val level: Int, val max: Int, val muted: Boolean) : Incoming()
        data class RemoteError(val text: String) : Incoming()
        data object VoiceBegin : Incoming()
        data object Other : Incoming()
    }

    fun parseRemote(payload: ByteArray): Incoming {
        val msg = ProtoMsg.parse(payload)

        msg.msg(1)?.let { cfg ->
            val info = cfg.msg(2)
            return Incoming.Configure(
                supportedFeatures = cfg.int(1),
                model = info?.string(1)?.takeIf { it.isNotEmpty() },
                vendor = info?.string(2)?.takeIf { it.isNotEmpty() },
                appVersion = info?.string(6)?.takeIf { it.isNotEmpty() },
            )
        }
        if (msg.has(2)) return Incoming.SetActive(msg.msg(2)?.int(1) ?: 0)
        if (msg.has(8)) return Incoming.Ping(msg.msg(8)?.int(1) ?: 0)
        if (msg.has(20)) {
            val inject = msg.msg(20)
            val app = inject?.msg(1)
            val field = inject?.msg(2)
            return Incoming.ImeKeyInject(
                imeCounter = app?.int(1) ?: 0,
                fieldCounter = field?.int(1) ?: 0,
                appPackage = app?.string(12)?.takeIf { it.isNotEmpty() },
            )
        }
        if (msg.has(21)) {
            val batch = msg.msg(21)
            return Incoming.ImeBatchEdit(batch?.int(1) ?: 0, batch?.int(2) ?: 0)
        }
        if (msg.has(22)) {
            val field = msg.msg(22)?.msg(2)
            return Incoming.ImeShowRequest(field?.int(1))
        }
        if (msg.has(30)) return Incoming.VoiceBegin
        if (msg.has(40)) return Incoming.Started(msg.msg(40)?.bool(1) ?: false)
        if (msg.has(50)) {
            val v = msg.msg(50)
            return Incoming.VolumeLevel(v?.int(7) ?: 0, v?.int(6) ?: 0, v?.bool(8) ?: false)
        }
        if (msg.has(3)) {
            val e = msg.msg(3)
            return Incoming.RemoteError("value=${e?.bool(1)} field=${e?.has(2)}")
        }
        return Incoming.Other
    }
}

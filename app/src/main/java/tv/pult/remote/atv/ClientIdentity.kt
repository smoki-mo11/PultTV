package tv.pult.remote.atv

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.X509KeyManager

/**
 * Долгоживущая личность клиента для Android TV Remote: RSA-ключ и самоподписанный
 * X.509-сертификат. Телевизор запоминает этот сертификат при спаривании и потом
 * узнаёт по нему телефон. Ключ генерируется один раз на устройстве и хранится
 * только в приватной папке приложения (noBackupFilesDir), никуда не передаётся.
 */
class ClientIdentity private constructor(
    val privateKey: PrivateKey,
    val certificate: X509Certificate,
) {

    internal fun keyManager(): X509KeyManager = object : X509KeyManager {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            arrayOf(ALIAS)

        override fun chooseClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String = ALIAS

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String? = null

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == ALIAS) arrayOf(certificate) else null

        override fun getPrivateKey(alias: String?): PrivateKey? =
            if (alias == ALIAS) privateKey else null
    }

    /** Сериализация для приватного хранилища: PKCS#8 ключ и DER сертификата. */
    fun toStorage(): Pair<ByteArray, ByteArray> = privateKey.encoded to certificate.encoded

    companion object {
        private const val ALIAS = "atv-client"
        private const val KEY_SIZE = 2048
        private const val VALIDITY_DAYS = 3650L
        private const val OID_SHA256_WITH_RSA = "1.2.840.113549.1.1.11"

        fun generate(commonName: String = "PultTV"): ClientIdentity {
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(KEY_SIZE, SecureRandom())
            val pair = generator.generateKeyPair()
            val cert = createSelfSigned(
                privateKey = pair.private,
                publicKeyEncoded = pair.public.encoded,
                commonName = commonName,
            )
            return ClientIdentity(pair.private, cert)
        }

        fun fromStorage(keyDer: ByteArray, certDer: ByteArray): ClientIdentity {
            val key = KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(keyDer))
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
            // Проверяем, что ключ и сертификат — одна пара.
            val certPub = cert.publicKey as? RSAPublicKey
                ?: throw IllegalStateException("Сертификат не RSA")
            val privRsa = key as? RSAKey
                ?: throw IllegalStateException("Ключ не RSA")
            if (certPub.modulus != privRsa.modulus) {
                throw IllegalStateException("Ключ не подходит к сертификату")
            }
            return ClientIdentity(key, cert)
        }

        /**
         * Собираем минимальный самоподписанный X.509 v3 сертификат вручную (DER):
         * так не нужны тяжёлые зависимости вроде BouncyCastle.
         */
        private fun createSelfSigned(
            privateKey: PrivateKey,
            publicKeyEncoded: ByteArray,
            commonName: String,
        ): X509Certificate {
            require(commonName.all { it.code in 32..126 }) { "commonName must be ASCII" }
            val now = System.currentTimeMillis()
            val format = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val notBefore = format.format(Date(now - 24 * 60 * 60 * 1000L))
            val notAfter = format.format(Date(now + VALIDITY_DAYS * 24 * 60 * 60 * 1000L))

            val algorithm = Der.seq(Der.oid(OID_SHA256_WITH_RSA), Der.nullValue())
            val name = Der.seq(
                Der.set(
                    Der.seq(
                        Der.oid("2.5.4.3"),
                        Der.tlv(0x13, commonName.toByteArray(Charsets.US_ASCII))
                    )
                )
            )
            val validity = Der.seq(
                Der.tlv(0x17, notBefore.toByteArray(Charsets.US_ASCII)),
                Der.tlv(0x17, notAfter.toByteArray(Charsets.US_ASCII)),
            )
            val serial = BigInteger(72, SecureRandom()).add(BigInteger.ONE)
            val version = Der.tlv(0xA0, Der.integer(BigInteger.valueOf(2)))

            val basicConstraints = Der.seq(Der.tlv(0x01, byteArrayOf(0xFF.toByte())))
            val extension = Der.seq(
                Der.oid("2.5.29.19"),
                Der.tlv(0x01, byteArrayOf(0xFF.toByte())),
                Der.tlv(0x04, basicConstraints),
            )
            val extensions = Der.tlv(0xA3, Der.seq(extension))

            val tbs = Der.seq(
                version,
                Der.integer(serial),
                algorithm,
                name,
                validity,
                name,
                publicKeyEncoded,
                extensions,
            )
            val signature = Signature.getInstance("SHA256withRSA").run {
                initSign(privateKey)
                update(tbs)
                sign()
            }
            val certDer = Der.seq(
                tbs,
                algorithm,
                Der.tlv(0x03, byteArrayOf(0) + signature),
            )
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
            cert.verify(cert.publicKey)
            return cert
        }
    }

    private object Der {
        fun tlv(tag: Int, content: ByteArray): ByteArray {
            val len = length(content.size)
            val out = ByteArray(1 + len.size + content.size)
            out[0] = tag.toByte()
            System.arraycopy(len, 0, out, 1, len.size)
            System.arraycopy(content, 0, out, 1 + len.size, content.size)
            return out
        }

        private fun length(n: Int): ByteArray {
            if (n < 0x80) return byteArrayOf(n.toByte())
            var v = n
            val reversed = ArrayList<Byte>()
            while (v > 0) {
                reversed.add((v and 0xFF).toByte())
                v = v ushr 8
            }
            val out = ByteArray(1 + reversed.size)
            out[0] = (0x80 or reversed.size).toByte()
            for (i in reversed.indices) out[1 + i] = reversed[reversed.size - 1 - i]
            return out
        }

        fun concat(parts: Array<out ByteArray>): ByteArray {
            val out = ByteArrayOutputStream()
            for (p in parts) out.write(p)
            return out.toByteArray()
        }

        fun seq(vararg parts: ByteArray): ByteArray = tlv(0x30, concat(parts))

        fun set(vararg parts: ByteArray): ByteArray = tlv(0x31, concat(parts))

        fun integer(value: BigInteger): ByteArray = tlv(0x02, value.toByteArray())

        fun nullValue(): ByteArray = byteArrayOf(0x05, 0x00)

        fun oid(dotted: String): ByteArray {
            val arcs = dotted.split('.').map { it.toInt() }
            val out = ByteArrayOutputStream()
            out.write(40 * arcs[0] + arcs[1])
            for (i in 2 until arcs.size) {
                var v = arcs[i]
                val bytes = ArrayList<Int>()
                bytes.add(v and 0x7F)
                v = v ushr 7
                while (v > 0) {
                    bytes.add(0, (v and 0x7F) or 0x80)
                    v = v ushr 7
                }
                for (b in bytes) out.write(b)
            }
            return tlv(0x06, out.toByteArray())
        }
    }
}

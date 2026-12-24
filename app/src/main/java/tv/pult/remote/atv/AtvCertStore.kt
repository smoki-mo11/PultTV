package tv.pult.remote.atv

import android.content.Context
import android.util.Base64
import java.io.File
import java.nio.ByteBuffer

/**
 * Приватное хранилище ATV-подключения.
 *
 * - Ключ и самоподписанный сертификат телефона лежат одним файлом в noBackupFilesDir
 *   (не попадает в резервные копии и доступен только приложению).
 * - Отпечатки сертификатов телевизоров — в приватных SharedPreferences.
 */
class AtvCertStore(context: Context) : AtvPinStore {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("pult_atv", Context.MODE_PRIVATE)
    private val identityFile = File(appContext.noBackupFilesDir, "atv_identity.bin")

    @Synchronized
    fun identity(): ClientIdentity {
        val existing = runCatching { loadIdentity() }.getOrNull()
        if (existing != null) return existing
        val generated = ClientIdentity.generate("PultTV")
        saveIdentity(generated)
        return generated
    }

    @Synchronized
    fun resetIdentity() {
        runCatching { identityFile.delete() }
    }

    private fun loadIdentity(): ClientIdentity? {
        if (!identityFile.isFile) return null
        if (identityFile.length() > MAX_IDENTITY_FILE) return null
        val data = identityFile.readBytes()
        if (data.size < 12) return null
        val buffer = ByteBuffer.wrap(data)
        val magic = ByteArray(4)
        buffer.get(magic)
        if (!magic.contentEquals(MAGIC)) return null
        val keyLen = buffer.int
        val certLen = buffer.int
        if (keyLen <= 0 || certLen <= 0 || keyLen + certLen != buffer.remaining()) return null
        val keyDer = ByteArray(keyLen)
        val certDer = ByteArray(certLen)
        buffer.get(keyDer)
        buffer.get(certDer)
        return ClientIdentity.fromStorage(keyDer, certDer)
    }

    private fun saveIdentity(identity: ClientIdentity) {
        val (keyDer, certDer) = identity.toStorage()
        val data = ByteBuffer.allocate(12 + keyDer.size + certDer.size)
            .put(MAGIC)
            .putInt(keyDer.size)
            .putInt(certDer.size)
            .put(keyDer)
            .put(certDer)
            .array()
        val tmp = File(identityFile.parentFile, identityFile.name + ".tmp")
        tmp.writeBytes(data)
        if (!tmp.renameTo(identityFile)) {
            identityFile.writeBytes(data)
            tmp.delete()
        }
    }

    override fun pinFor(host: String): ByteArray? {
        val stored = prefs.getString(pinKey(host), null) ?: return null
        return runCatching { Base64.decode(stored, Base64.NO_WRAP) }
            .getOrNull()
            ?.takeIf { it.size == 32 }
    }

    override fun savePin(host: String, pin: ByteArray) {
        require(pin.size == 32) { "bad pin size" }
        prefs.edit().putString(pinKey(host), Base64.encodeToString(pin, Base64.NO_WRAP)).apply()
    }

    override fun clearPin(host: String) {
        prefs.edit().remove(pinKey(host)).apply()
    }

    @Synchronized
    fun clearAllPins() {
        prefs.edit().clear().apply()
    }

    private fun pinKey(host: String): String = "pin_" + host

    private companion object {
        val MAGIC = byteArrayOf('P'.code.toByte(), 'T'.code.toByte(), 'V'.code.toByte(), 1)
        const val MAX_IDENTITY_FILE = 32 * 1024
    }
}

package tv.pult.remote.adb

import android.content.Context
import dadb.AdbKeyPair
import java.io.File

/**
 * Хранит RSA-ключ, которым телефон авторизуется на приставке.
 * Ключ создаётся один раз; при первом подключении ТВ покажет запрос на разрешение.
 */
object AdbKeyStore {

    @Synchronized
    fun get(context: Context): AdbKeyPair {
        val dir = File(context.noBackupFilesDir, "adb")
        if (!dir.exists()) dir.mkdirs()
        val privateKey = File(dir, "adbkey")
        val publicKey = File(dir, "adbkey.pub")
        if (!privateKey.exists() || privateKey.length() == 0L || !publicKey.exists()) {
            privateKey.delete()
            publicKey.delete()
            AdbKeyPair.generate(privateKey, publicKey)
        }
        return AdbKeyPair.read(privateKey, publicKey)
    }

    @Synchronized
    fun reset(context: Context) {
        val dir = File(context.noBackupFilesDir, "adb")
        File(dir, "adbkey").delete()
        File(dir, "adbkey.pub").delete()
    }
}

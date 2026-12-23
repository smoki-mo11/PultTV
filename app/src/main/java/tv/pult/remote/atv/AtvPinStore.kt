package tv.pult.remote.atv

/** Хранилище привязки к телевизору: отпечаток его сертификата (TOFU после спаривания). */
interface AtvPinStore {
    fun pinFor(host: String): ByteArray?
    fun savePin(host: String, pin: ByteArray)
    fun clearPin(host: String)
}

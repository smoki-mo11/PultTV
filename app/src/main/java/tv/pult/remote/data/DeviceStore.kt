package tv.pult.remote.data

import android.content.Context

class DeviceStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("pult", Context.MODE_PRIVATE)

    var ip: String?
        get() = prefs.getString("ip", null)
        set(value) = prefs.edit().putString("ip", value).apply()

    var port: Int
        get() = prefs.getInt("port", 5555)
        set(value) = prefs.edit().putInt("port", value).apply()

    var name: String?
        get() = prefs.getString("name", null)
        set(value) = prefs.edit().putString("name", value).apply()

    /** Режим последнего успешного подключения: "adb", "atv" или "bt". */
    var mode: String
        get() = prefs.getString("mode", "adb") ?: "adb"
        set(value) = prefs.edit().putString("mode", value).apply()
}

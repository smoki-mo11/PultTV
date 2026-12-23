package tv.pult.remote

import android.app.Application
import tv.pult.remote.bt.HidRemoteController
import tv.pult.remote.tv.TvAgent

/**
 * Держит Bluetooth HID-пульт и контекст ТВ-агента на уровне процесса:
 * связь не рвётся при смене экранов, а агент может отдавать иконки приложений.
 */
class PultApp : Application() {
    val hid: HidRemoteController by lazy { HidRemoteController(this) }

    override fun onCreate() {
        super.onCreate()
        TvAgent.attach(this)
    }
}

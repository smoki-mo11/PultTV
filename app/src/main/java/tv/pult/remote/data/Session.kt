package tv.pult.remote.data

import tv.pult.remote.adb.AdbClient
import tv.pult.remote.atv.AtvRemoteClient
import tv.pult.remote.bt.HidRemoteController
import tv.pult.remote.net.AgentClient

object Session {

    enum class Mode { ADB, ATV, BT }

    @Volatile var adb: AdbClient? = null
    @Volatile var agent: AgentClient? = null
    @Volatile var atv: AtvRemoteClient? = null
    @Volatile var hid: HidRemoteController? = null
    @Volatile var mode: Mode = Mode.ADB
    @Volatile var tvName: String = "Телевизор"
    @Volatile var tvIp: String = ""

    val atvMode: Boolean
        get() = mode == Mode.ATV && atv != null

    val btMode: Boolean
        get() = mode == Mode.BT && hid != null
}

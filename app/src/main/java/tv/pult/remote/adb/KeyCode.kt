package tv.pult.remote.adb

object KeyCode {
    const val UP = 19
    const val DOWN = 20
    const val LEFT = 21
    const val RIGHT = 22
    const val CENTER = 23

    const val BACK = 4
    const val HOME = 3
    const val MENU = 82
    const val RECENTS = 187

    const val POWER = 26
    const val VOL_UP = 24
    const val VOL_DOWN = 25
    const val MUTE = 164

    const val PLAY_PAUSE = 85
    const val NEXT = 87
    const val PREVIOUS = 88

    const val ENTER = 66
    const val DEL = 67
    const val SEARCH = 84

    // Кнопки геймпада (Android KeyEvent). Используются в режиме «без отладки»
    // (Android TV Remote) и в ADB: протокол ATV Remote умеет передавать только
    // коды клавиш, без аналоговых осей.
    const val BUTTON_A = 96
    const val BUTTON_B = 97
    const val BUTTON_X = 99
    const val BUTTON_Y = 100
    const val BUTTON_L1 = 102
    const val BUTTON_R1 = 103
    const val BUTTON_L2 = 104
    const val BUTTON_R2 = 105
    const val BUTTON_THUMBL = 106
    const val BUTTON_THUMBR = 107
    const val BUTTON_START = 108
    const val BUTTON_SELECT = 109
}

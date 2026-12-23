package tv.pult.remote.bt

import tv.pult.remote.adb.KeyCode

/** Команда для Bluetooth HID-пульта: потребительский usage или клавиша клавиатуры. */
sealed interface HidCommand {
    /** 16-битный usage из HID Consumer Page (0x0C). */
    data class Consumer(val usage: Int) : HidCommand

    /** 8-битный usage из HID Keyboard/Keypad Page (0x07) с модификаторами. */
    data class Keyboard(val usage: Int, val modifiers: Int = 0) : HidCommand

    /** Удержание кнопки: например, долгое Home открывает недавние приложения. */
    data class LongPress(val command: HidCommand, val holdMs: Long) : HidCommand
}

/**
 * Соответствие Android keycode (как в ADB/ATV) стандартным HID usage.
 * Телевизор применяет обычный Generic.kl, поэтому usages только стандартные.
 */
object HidKeyMap {

    fun commandFor(keyCode: Int): HidCommand? = when (keyCode) {
        KeyCode.UP -> HidCommand.Consumer(0x42)
        KeyCode.DOWN -> HidCommand.Consumer(0x43)
        KeyCode.LEFT -> HidCommand.Consumer(0x44)
        KeyCode.RIGHT -> HidCommand.Consumer(0x45)
        KeyCode.CENTER -> HidCommand.Consumer(0x41)

        KeyCode.BACK -> HidCommand.Consumer(0x224)
        KeyCode.HOME -> HidCommand.Consumer(0x223)
        KeyCode.MENU -> HidCommand.Consumer(0x40)

        // Отдельного стандартного consumer-usage для недавних приложений нет,
        // зато долгое удержание Home открывает их на Android TV.
        KeyCode.RECENTS -> HidCommand.LongPress(HidCommand.Consumer(0x223), 900L)

        KeyCode.POWER -> HidCommand.Consumer(0x30)
        KeyCode.VOL_UP -> HidCommand.Consumer(0xE9)
        KeyCode.VOL_DOWN -> HidCommand.Consumer(0xEA)
        KeyCode.MUTE -> HidCommand.Consumer(0xE2)

        KeyCode.PLAY_PAUSE -> HidCommand.Consumer(0xCD)
        KeyCode.NEXT -> HidCommand.Consumer(0xB5)
        KeyCode.PREVIOUS -> HidCommand.Consumer(0xB6)

        KeyCode.ENTER -> HidCommand.Keyboard(0x28)
        KeyCode.DEL -> HidCommand.Keyboard(0x2A)
        KeyCode.SEARCH -> HidCommand.Consumer(0x221)

        else -> null
    }
}

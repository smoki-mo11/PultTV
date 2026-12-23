package tv.pult.remote.bt

/**
 * Кодировщики HID-отчётов для режима Bluetooth-пульта.
 *
 * Report ID 1 — загрузочная клавиатура (8 байт: модификаторы, резерв и до 6 usage-кодов).
 * Report ID 2 — Consumer Control (2 байта, 16-битный usage little-endian).
 * Report ID 3 — геймпад (2 байта кнопок, hat + 4 аналоговых оси, всего 7 байт).
 */
object HidReports {

    const val KEYBOARD_REPORT_ID = 1
    const val CONSUMER_REPORT_ID = 2
    const val GAMEPAD_REPORT_ID = 3

    const val GAMEPAD_HAT_NEUTRAL = 8

    // Номера кнопок стандартного HID-геймпада (Usage Page Button, 1..16).
    const val PAD_A = 1
    const val PAD_B = 2
    const val PAD_X = 4
    const val PAD_Y = 5
    const val PAD_L1 = 7
    const val PAD_R1 = 8
    const val PAD_L2 = 9
    const val PAD_R2 = 10
    const val PAD_L3 = 11
    const val PAD_R3 = 12
    const val PAD_START = 13
    const val PAD_SELECT = 14

    fun buttonMask(button: Int): Int = 1 shl (button - 1)

    /** Logical Maximum из коллекции клавиатуры в HID-дескрипторе. */
    const val KEYBOARD_USAGE_MAX = 0x65

    /** Logical Maximum из коллекции Consumer Control в HID-дескрипторе. */
    const val CONSUMER_USAGE_MAX = 0x3FF

    const val MOD_LEFT_CTRL = 0x01
    const val MOD_LEFT_SHIFT = 0x02
    const val MOD_LEFT_ALT = 0x04
    const val MOD_LEFT_GUI = 0x08
    const val MOD_RIGHT_CTRL = 0x10
    const val MOD_RIGHT_SHIFT = 0x20
    const val MOD_RIGHT_ALT = 0x40
    const val MOD_RIGHT_GUI = 0x80

    val KEYBOARD_RELEASE: ByteArray = ByteArray(8)
    val CONSUMER_RELEASE: ByteArray = byteArrayOf(0, 0)

    data class KeyStroke(val usage: Int, val modifiers: Int = 0)

    fun keyboard(usage: Int, modifiers: Int = 0): ByteArray {
        require(usage in 0x00..KEYBOARD_USAGE_MAX) {
            "Keyboard usage must be in 0..$KEYBOARD_USAGE_MAX: $usage"
        }
        return byteArrayOf(
            modifiers.toByte(),
            0,
            usage.toByte(),
            0,
            0,
            0,
            0,
            0,
        )
    }

    fun consumer(usage: Int): ByteArray {
        require(usage in 0x0000..CONSUMER_USAGE_MAX) {
            "Consumer usage must be in 0..$CONSUMER_USAGE_MAX: $usage"
        }
        return byteArrayOf(
            (usage and 0xFF).toByte(),
            ((usage shr 8) and 0xFF).toByte(),
        )
    }

    /**
     * Состояние виртуального геймпада.
     *
     * [buttons] — битовая маска кнопок (бит 0 = A, бит 1 = B, ...).
     * [hat] — 0..7 по часовой стрелке от «вверх», 8 — нейтраль.
     * Оси — 0..255, 128 — центр.
     */
    data class GamepadState(
        val buttons: Int = 0,
        val hat: Int = GAMEPAD_HAT_NEUTRAL,
        val leftX: Int = 128,
        val leftY: Int = 128,
        val rightX: Int = 128,
        val rightY: Int = 128,
    )

    fun gamepad(state: GamepadState): ByteArray = byteArrayOf(
        (state.buttons and 0xFF).toByte(),
        ((state.buttons shr 8) and 0xFF).toByte(),
        (state.hat and 0x0F).toByte(),
        state.leftX.coerceIn(0, 255).toByte(),
        state.leftY.coerceIn(0, 255).toByte(),
        state.rightX.coerceIn(0, 255).toByte(),
        state.rightY.coerceIn(0, 255).toByte(),
    )

    /**
     * Переводит печатный ASCII-символ в HID usage + модификатор Shift.
     * Для не-ASCII (в том числе кириллицы) возвращает null: HID-клавиатура
     * передаёт скан-коды, а не буквы, поэтому русский текст так не набрать.
     */
    fun charToStroke(ch: Char): KeyStroke? {
        if (ch in 'a'..'z') return KeyStroke(0x04 + (ch - 'a'))
        if (ch in 'A'..'Z') return KeyStroke(0x04 + (ch - 'A'), MOD_LEFT_SHIFT)
        if (ch in '1'..'9') return KeyStroke(0x1E + (ch - '1'))
        return when (ch) {
            '0' -> KeyStroke(0x27)
            ' ' -> KeyStroke(0x2C)
            '\n' -> KeyStroke(0x28)
            '\t' -> KeyStroke(0x2B)
            '-' -> KeyStroke(0x2D)
            '=' -> KeyStroke(0x2E)
            '[' -> KeyStroke(0x2F)
            ']' -> KeyStroke(0x30)
            '\\' -> KeyStroke(0x31)
            ';' -> KeyStroke(0x33)
            '\'' -> KeyStroke(0x34)
            '`' -> KeyStroke(0x35)
            ',' -> KeyStroke(0x36)
            '.' -> KeyStroke(0x37)
            '/' -> KeyStroke(0x38)
            '!' -> KeyStroke(0x1E, MOD_LEFT_SHIFT)
            '@' -> KeyStroke(0x1F, MOD_LEFT_SHIFT)
            '#' -> KeyStroke(0x20, MOD_LEFT_SHIFT)
            '$' -> KeyStroke(0x21, MOD_LEFT_SHIFT)
            '%' -> KeyStroke(0x22, MOD_LEFT_SHIFT)
            '^' -> KeyStroke(0x23, MOD_LEFT_SHIFT)
            '&' -> KeyStroke(0x24, MOD_LEFT_SHIFT)
            '*' -> KeyStroke(0x25, MOD_LEFT_SHIFT)
            '(' -> KeyStroke(0x26, MOD_LEFT_SHIFT)
            ')' -> KeyStroke(0x27, MOD_LEFT_SHIFT)
            '_' -> KeyStroke(0x2D, MOD_LEFT_SHIFT)
            '+' -> KeyStroke(0x2E, MOD_LEFT_SHIFT)
            '{' -> KeyStroke(0x2F, MOD_LEFT_SHIFT)
            '}' -> KeyStroke(0x30, MOD_LEFT_SHIFT)
            '|' -> KeyStroke(0x31, MOD_LEFT_SHIFT)
            ':' -> KeyStroke(0x33, MOD_LEFT_SHIFT)
            '"' -> KeyStroke(0x34, MOD_LEFT_SHIFT)
            '~' -> KeyStroke(0x35, MOD_LEFT_SHIFT)
            '<' -> KeyStroke(0x36, MOD_LEFT_SHIFT)
            '>' -> KeyStroke(0x37, MOD_LEFT_SHIFT)
            '?' -> KeyStroke(0x38, MOD_LEFT_SHIFT)
            else -> null
        }
    }
}

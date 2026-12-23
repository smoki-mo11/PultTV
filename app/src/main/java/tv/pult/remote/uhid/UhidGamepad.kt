package tv.pult.remote.uhid

import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Arrays
import kotlin.concurrent.thread

/**
 * Виртуальный HID-геймпад на телевизоре через `/dev/uhid`.
 *
 * Запускается на ТВ из уже установленного APK PultTV командой
 * `CLASSPATH=<base.apk> app_process /system/bin tv.pult.remote.uhid.UhidGamepad`
 * (через `adb shell`). Создаёт в ядре настоящее игровое устройство (Game Pad),
 * которое видят игры (в том числе те, которым нужен «совместимый геймпад»).
 *
 * Протокол с телефоном — через stdin/stdout adb-потока:
 *  - stdin: готовые 7-байтовые HID-отчёты (2 байта кнопок, hat, 4 оси);
 *  - stdout: строка `READY` после создания устройства и периодические `PING`.
 * Когда stdin закрывается (телефон отключился), устройство удаляется.
 *
 * Класс не зависит от Android UI: используется только java.*.
 */
object UhidGamepad {

    // enum uhid_event_type из include/uapi/linux/uhid.h (ядро 4.x)
    private const val UHID_DESTROY = 1
    private const val UHID_GET_REPORT = 9
    private const val UHID_GET_REPORT_REPLY = 10
    private const val UHID_CREATE2 = 11
    private const val UHID_INPUT2 = 12
    private const val UHID_SET_REPORT = 13
    private const val UHID_SET_REPORT_REPLY = 14

    // sizeof(struct uhid_event) для ядра 4.x: 4 + sizeof(uhid_create2_req) = 4376.
    private const val EVENT_SIZE = 4376
    private const val OFF_RD_SIZE = 4 + 128 + 64 + 64          // 260
    private const val OFF_BUS = OFF_RD_SIZE + 2                // 262
    private const val OFF_VENDOR = OFF_BUS + 2                 // 264
    private const val OFF_PRODUCT = OFF_VENDOR + 4             // 268
    private const val OFF_VERSION = OFF_PRODUCT + 4            // 272
    private const val OFF_COUNTRY = OFF_VERSION + 4            // 276
    private const val OFF_RD_DATA = OFF_COUNTRY + 4            // 280
    private const val OFF_REPLY_DATA = 4 + 4 + 2 + 2           // 12
    private const val OFF_INPUT_DATA = 4 + 2                   // 6

    private const val REPORT_SIZE = 7
    private const val DEVICE_NAME = "PultTV Gamepad"
    private const val DEVICE_PHYS = "pult/uhid"
    private const val DEVICE_UNIQ = "pulttv-adb-1"
    private const val BUS_USB = 0x03
    private const val VENDOR_ID = 0x5055   // «PU»: свой id, чтобы Android взял Generic.kl
    private const val PRODUCT_ID = 0x0001
    private const val VERSION_ID = 0x0100
    private const val PING_INTERVAL_MS = 5_000L

    /**
     * HID Report Descriptor: Game Pad, 16 кнопок (2 байта), hat (4 бита + 4 бита
     * выравнивания), 4 оси X/Y/Z/Rz по 0..255. Итоговый отчёт — 7 байт, как в
     * [tv.pult.remote.bt.HidReports.gamepad].
     */
    private val REPORT_DESCRIPTOR: ByteArray = intArrayOf(
        0x05, 0x01,             // Usage Page (Generic Desktop)
        0x09, 0x05,             // Usage (Game Pad)
        0xA1, 0x01,             // Collection (Application)
        0x05, 0x09,             //   Usage Page (Button)
        0x19, 0x01,             //   Usage Minimum (1)
        0x29, 0x10,             //   Usage Maximum (16)
        0x15, 0x00,             //   Logical Minimum (0)
        0x25, 0x01,             //   Logical Maximum (1)
        0x75, 0x01,             //   Report Size (1)
        0x95, 0x10,             //   Report Count (16)
        0x81, 0x02,             //   Input (Data,Var,Abs)
        0x05, 0x01,             //   Usage Page (Generic Desktop)
        0x09, 0x39,             //   Usage (Hat switch)
        0x15, 0x00,             //   Logical Minimum (0)
        0x25, 0x07,             //   Logical Maximum (7)
        0x35, 0x00,             //   Physical Minimum (0)
        0x46, 0x3B, 0x01,       //   Physical Maximum (315)
        0x65, 0x14,             //   Unit (English Rotation, degrees)
        0x75, 0x04,             //   Report Size (4)
        0x95, 0x01,             //   Report Count (1)
        0x81, 0x42,             //   Input (Data,Var,Abs,Null)
        0x75, 0x04,             //   Report Size (4)
        0x95, 0x01,             //   Report Count (1)
        0x81, 0x03,             //   Input (Const,Var,Abs) — выравнивание до байта
        0x05, 0x01,             //   Usage Page (Generic Desktop)
        0x09, 0x30,             //   Usage (X)
        0x09, 0x31,             //   Usage (Y)
        0x09, 0x32,             //   Usage (Z)
        0x09, 0x35,             //   Usage (Rz)
        0x15, 0x00,             //   Logical Minimum (0)
        0x26, 0xFF, 0x00,       //   Logical Maximum (255)
        0x75, 0x08,             //   Report Size (8)
        0x95, 0x04,             //   Report Count (4)
        0x81, 0x02,             //   Input (Data,Var,Abs)
        0xC0,                   // End Collection
    ).let { values -> ByteArray(values.size) { values[it].toByte() } }

    @JvmStatic
    fun main(args: Array<String>) {
        val device = try {
            RandomAccessFile("/dev/uhid", "rw")
        } catch (t: Throwable) {
            fail("не открывается /dev/uhid: ${t.message}")
            return
        }
        try {
            device.write(createEvent())
        } catch (t: Throwable) {
            runCatching { device.close() }
            fail("не удалось создать геймпад: ${t.message}")
            return
        }

        // Читаем события ядра (START/OPEN/CLOSE/STOP, запросы GET_REPORT),
        // чтобы очередь uhid не переполнялась и устройство корректно работало.
        thread(isDaemon = true, name = "uhid-events") {
            runCatching { readEvents(device) }
        }
        // Heartbeat: телефон по нему понимает, что helper жив, а adb-поток
        // не считается «молчащим» и не рвётся по таймауту.
        thread(isDaemon = true, name = "uhid-ping") {
            while (true) {
                Thread.sleep(PING_INTERVAL_MS)
                say("PING")
            }
        }

        say("READY")

        val input: InputStream = System.`in`
        val report = ByteArray(REPORT_SIZE)
        val event = ByteArray(EVENT_SIZE)
        putInt(event, 0, UHID_INPUT2)
        putShort(event, 4, REPORT_SIZE)
        try {
            while (readFully(input, report)) {
                System.arraycopy(report, 0, event, OFF_INPUT_DATA, REPORT_SIZE)
                device.write(event)
            }
        } catch (_: Throwable) {
            // Поток закрылся или /dev/uhid недоступен — ниже удалим устройство.
        } finally {
            runCatching {
                val destroy = ByteArray(EVENT_SIZE)
                putInt(destroy, 0, UHID_DESTROY)
                device.write(destroy)
            }
            runCatching { device.close() }
        }
    }

    private fun createEvent(): ByteArray {
        val event = ByteArray(EVENT_SIZE)
        putInt(event, 0, UHID_CREATE2)
        putCString(event, 4, 128, DEVICE_NAME)
        putCString(event, 4 + 128, 64, DEVICE_PHYS)
        putCString(event, 4 + 128 + 64, 64, DEVICE_UNIQ)
        putShort(event, OFF_RD_SIZE, REPORT_DESCRIPTOR.size)
        putShort(event, OFF_BUS, BUS_USB)
        putInt(event, OFF_VENDOR, VENDOR_ID)
        putInt(event, OFF_PRODUCT, PRODUCT_ID)
        putInt(event, OFF_VERSION, VERSION_ID)
        putInt(event, OFF_COUNTRY, 0)
        System.arraycopy(REPORT_DESCRIPTOR, 0, event, OFF_RD_DATA, REPORT_DESCRIPTOR.size)
        return event
    }

    /** Отвечает на запросы отчётов, которые может присылать ядро. */
    private fun readEvents(device: RandomAccessFile) {
        val event = ByteArray(EVENT_SIZE)
        while (true) {
            if (!readFully(device, event)) return
            when (val type = getInt(event, 0)) {
                UHID_GET_REPORT -> {
                    val reply = ByteArray(EVENT_SIZE)
                    putInt(reply, 0, UHID_GET_REPORT_REPLY)
                    putInt(reply, 4, getInt(event, 4))
                    putShort(reply, 8, -EIO)
                    putShort(reply, 10, 0)
                    runCatching { device.write(reply) }.getOrElse { return }
                }

                UHID_SET_REPORT -> {
                    val reply = ByteArray(EVENT_SIZE)
                    putInt(reply, 0, UHID_SET_REPORT_REPLY)
                    putInt(reply, 4, getInt(event, 4))
                    putShort(reply, 8, -EIO)
                    runCatching { device.write(reply) }.getOrElse { return }
                }

                else -> {
                    // START / OPEN / CLOSE / STOP / OUTPUT и пр. — ничего не делаем.
                    if (type < 0) return
                }
            }
        }
    }

    private fun say(line: String) {
        synchronized(System.out) {
            System.out.print(line)
            System.out.print('\n')
            System.out.flush()
        }
    }

    private fun fail(message: String) {
        say("ERROR $message")
        System.exit(1)
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read < 0) return false
            offset += read
        }
        return true
    }

    private fun readFully(device: RandomAccessFile, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = device.read(buffer, offset, buffer.size - offset)
            if (read < 0) return false
            offset += read
        }
        return true
    }

    private fun putShort(buffer: ByteArray, offset: Int, value: Int) {
        buffer[offset] = (value and 0xFF).toByte()
        buffer[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun putInt(buffer: ByteArray, offset: Int, value: Int) {
        buffer[offset] = (value and 0xFF).toByte()
        buffer[offset + 1] = ((value shr 8) and 0xFF).toByte()
        buffer[offset + 2] = ((value shr 16) and 0xFF).toByte()
        buffer[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun getInt(buffer: ByteArray, offset: Int): Int =
        (buffer[offset].toInt() and 0xFF) or
            ((buffer[offset + 1].toInt() and 0xFF) shl 8) or
            ((buffer[offset + 2].toInt() and 0xFF) shl 16) or
            ((buffer[offset + 3].toInt() and 0xFF) shl 24)

    private fun putCString(buffer: ByteArray, offset: Int, maxLength: Int, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val length = minOf(bytes.size, maxLength - 1)
        System.arraycopy(bytes, 0, buffer, offset, length)
        Arrays.fill(buffer, offset + length, offset + maxLength, 0)
    }

    private const val EIO = 5
}

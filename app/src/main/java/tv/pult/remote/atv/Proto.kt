package tv.pult.remote.atv

import java.io.ByteArrayOutputStream

/**
 * Минимальный protobuf-писатель: только varint и length-delimited поля.
 * Нужен, чтобы не тащить в APK полноценный protobuf + сгенерированный код
 * ради десятка небольших сообщений протокола Android TV Remote v2.
 */
internal class ProtoWriter {

    private val out = ByteArrayOutputStream()

    /** Varint-поле (int32/uint32/enum). Нулевые значения в proto3 не пишутся. */
    fun uint(field: Int, value: Int): ProtoWriter {
        if (value != 0) rawVarint(field, value.toLong() and 0xFFFFFFFFL)
        return this
    }

    fun bool(field: Int, value: Boolean): ProtoWriter {
        if (value) rawVarint(field, 1L)
        return this
    }

    /** Всегда пишет поле, даже если значение 0 (для proto2 required/явных значений). */
    fun rawVarint(field: Int, value: Long): ProtoWriter {
        writeVarint(((field shl 3) or WIRE_VARINT).toLong())
        writeVarint(value)
        return this
    }

    fun string(field: Int, value: String): ProtoWriter {
        if (value.isNotEmpty()) bytes(field, value.toByteArray(Charsets.UTF_8))
        return this
    }

    fun bytes(field: Int, value: ByteArray): ProtoWriter {
        writeVarint(((field shl 3) or WIRE_LEN).toLong())
        writeVarint(value.size.toLong())
        out.write(value)
        return this
    }

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun writeVarint(value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
    }

    private companion object {
        const val WIRE_VARINT = 0
        const val WIRE_LEN = 2
    }
}

internal class ProtoFormatException(message: String) : Exception(message)

/** Разобранное protobuf-сообщение: номер поля → значения. */
internal class ProtoMsg private constructor(private val fields: Map<Int, List<Any>>) {

    fun has(field: Int): Boolean = fields.containsKey(field)

    fun long(field: Int, default: Long = 0L): Long =
        (fields[field]?.lastOrNull() as? Long) ?: default

    fun int(field: Int, default: Int = 0): Int = long(field, default.toLong()).toInt()

    fun bool(field: Int): Boolean = long(field, 0L) != 0L

    fun bytes(field: Int): ByteArray? =
        fields[field]?.lastOrNull() as? ByteArray

    fun string(field: Int): String? =
        (fields[field]?.lastOrNull() as? ByteArray)?.toString(Charsets.UTF_8)

    fun msg(field: Int): ProtoMsg? =
        (fields[field]?.lastOrNull() as? ByteArray)?.let { parse(it) }

    companion object {
        private const val MAX_FIELDS = 256

        fun parse(data: ByteArray): ProtoMsg {
            val fields = LinkedHashMap<Int, MutableList<Any>>()
            var count = 0
            val reader = ProtoReader(data)
            while (true) {
                val tag = reader.readTag()
                if (tag == 0) break
                if (++count > MAX_FIELDS) throw ProtoFormatException("too many fields")
                val field = tag ushr 3
                val wire = tag and 7
                when (wire) {
                    0 -> fields.getOrPut(field) { ArrayList(1) }.add(reader.readVarint())
                    2 -> fields.getOrPut(field) { ArrayList(1) }.add(reader.readBytes())
                    1 -> reader.skipFixed(8)
                    5 -> reader.skipFixed(4)
                    else -> throw ProtoFormatException("unsupported wire type $wire")
                }
            }
            return ProtoMsg(fields)
        }
    }
}

internal class ProtoReader(private val data: ByteArray) {

    private var pos = 0
    private val end = data.size

    /** Возвращает тег (field << 3 | wire) или 0 в конце данных. */
    fun readTag(): Int {
        if (pos >= end) return 0
        val v = readVarint()
        val field = v ushr 3
        if (field == 0L || field > 0x1FFFFFFFL) throw ProtoFormatException("bad field number")
        return v.toInt()
    }

    fun readVarint(): Long {
        var result = 0L
        var shift = 0
        while (shift < 64) {
            if (pos >= end) throw ProtoFormatException("truncated varint")
            val b = data[pos++].toInt() and 0xFF
            if (shift == 63 && (b and 0xFE) != 0) throw ProtoFormatException("varint overflow")
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        throw ProtoFormatException("varint too long")
    }

    fun readBytes(): ByteArray {
        val len = readVarint()
        if (len < 0 || len > (end - pos).toLong()) throw ProtoFormatException("bad length")
        val n = len.toInt()
        val out = data.copyOfRange(pos, pos + n)
        pos += n
        return out
    }

    fun skipFixed(n: Int) {
        if (n > end - pos) throw ProtoFormatException("truncated fixed field")
        pos += n
    }
}

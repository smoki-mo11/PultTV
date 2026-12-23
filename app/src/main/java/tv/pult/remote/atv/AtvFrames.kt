package tv.pult.remote.atv

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Кадрирование протокола: каждое protobuf-сообщение предваряется varint-длиной.
 * Размер кадра ограничен, чтобы поток от ТВ не мог занять всю память.
 */
internal class FrameIO(input: InputStream, output: OutputStream) {

    private val inp = BufferedInputStream(input, 8192)
    private val out = BufferedOutputStream(output, 8192)

    @Synchronized
    fun write(payload: ByteArray) {
        if (payload.size > AtvProtocol.MAX_FRAME_BYTES) throw IOException("frame too large")
        var v = payload.size.toLong()
        while (v >= 0x80L) {
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
        out.write(payload)
        out.flush()
    }

    /** Читает один кадр; null — корректный конец потока до начала кадра. */
    fun read(): ByteArray? {
        var length = 0L
        var shift = 0
        while (true) {
            val b = inp.read()
            if (b < 0) {
                if (shift == 0) return null
                throw EOFException("truncated frame length")
            }
            if (shift > 28) throw IOException("frame length too long")
            length = length or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        if (length <= 0L || length > AtvProtocol.MAX_FRAME_BYTES.toLong()) {
            throw IOException("bad frame length")
        }
        val size = length.toInt()
        val buf = ByteArray(size)
        var off = 0
        while (off < size) {
            val read = inp.read(buf, off, size - off)
            if (read < 0) throw EOFException("truncated frame")
            off += read
        }
        return buf
    }
}

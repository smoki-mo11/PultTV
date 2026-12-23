package tv.pult.remote.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/**
 * Локальный кэш реальных иконок приложений с телевизора.
 *
 * Иконки приходят от ТВ-агента в PNG (128×128) и лежат в приватной папке
 * приложения. Так вкладка «Приложения» открывается сразу, а при обновлении
 * списка иконки не скачиваются заново.
 */
object AppIconStore {

    private const val DIR_NAME = "app_icons"
    private val PACKAGE_NAME = Regex("""^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$""")

    private fun fileFor(context: Context, pkg: String): File? {
        if (!PACKAGE_NAME.matches(pkg)) return null
        val dir = File(context.filesDir, DIR_NAME)
        return File(dir, "$pkg.png")
    }

    fun has(context: Context, pkg: String): Boolean =
        fileFor(context, pkg)?.let { it.isFile && it.length() > 0L } == true

    fun load(context: Context, pkg: String): Bitmap? {
        val file = fileFor(context, pkg) ?: return null
        if (!file.isFile || file.length() == 0L) return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }

    /** Декодирует PNG, сохраняет в кэш и возвращает готовый Bitmap. */
    fun save(context: Context, pkg: String, png: ByteArray): Bitmap? {
        val file = fileFor(context, pkg) ?: return null
        if (png.size < 8) return null
        val bitmap = runCatching { BitmapFactory.decodeByteArray(png, 0, png.size) }.getOrNull()
            ?: return null
        runCatching {
            file.parentFile?.mkdirs()
            file.writeBytes(png)
        }
        return bitmap
    }
}

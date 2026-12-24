package tv.pult.remote.ui

import android.content.Context
import android.util.TypedValue
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import tv.pult.remote.R

/** Читает цвет из текущей темы по атрибуту (R.attr.pult*). */
@ColorInt
internal fun pultColor(context: Context, @AttrRes attr: Int): Int {
    val tv = TypedValue()
    if (!context.theme.resolveAttribute(attr, tv, true)) return 0
    return if (tv.resourceId != 0) ContextCompat.getColor(context, tv.resourceId) else tv.data
}

/** Палитры и сохранение выбранной темы. */
internal object PultTheme {
    const val PREFS = "pult_ui"
    const val KEY_THEME = "theme"
    const val KEY_MINI_PAD_SCALE = "mini_pad_scale"

    const val DARK = "dark"
    const val LIGHT = "light"
    const val ORANGE = "orange"
    const val BURGUNDY = "burgundy"

    data class Option(val id: String, val title: String, val bg: Int, val accent: Int)

    val options = listOf(
        Option(DARK, "Тёмная", 0xFF0A0D13.toInt(), 0xFF4F8CFF.toInt()),
        Option(LIGHT, "Светлая", 0xFFF5F7FB.toInt(), 0xFF2F7DF6.toInt()),
        Option(ORANGE, "Оранжевая", 0xFFFFF6EC.toInt(), 0xFFFF7A00.toInt()),
        Option(BURGUNDY, "Бургунди", 0xFF170A10.toInt(), 0xFFD8A44A.toInt()),
    )

    fun current(context: Context): String {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_THEME, DARK)
        return if (options.any { it.id == saved }) saved!! else DARK
    }

    fun save(context: Context, id: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_THEME, id).apply()
    }

    fun styleRes(id: String): Int = when (id) {
        LIGHT -> R.style.Theme_Pult_Light
        ORANGE -> R.style.Theme_Pult_Orange
        BURGUNDY -> R.style.Theme_Pult_Burgundy
        else -> R.style.Theme_Pult
    }

    /** Вызывать в Activity до super.onCreate()/setContentView(). */
    fun apply(context: Context) {
        context.setTheme(styleRes(current(context)))
    }
}

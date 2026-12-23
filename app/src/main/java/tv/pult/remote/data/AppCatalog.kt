package tv.pult.remote.data

import tv.pult.remote.R

data class AppInfo(
    val pkg: String,
    val name: String,
    /** Ссылка для запуска без отладки (Android TV Remote app-link). null — напрямую не запустить. */
    val atvLink: String? = null,
    /** Встроенная иконка для фиксированного списка без отладки. */
    val iconRes: Int? = null,
)

object AppCatalog {

    private val known = mapOf(
        "com.google.android.youtube.tv" to "YouTube",
        "com.google.android.youtube" to "YouTube",
        "com.google.android.apps.youtube.music" to "YouTube Music",
        "com.google.android.youtube.tvmusic" to "YouTube Music",
        "com.netflix.ninja" to "Netflix",
        "mobi.zona" to "Zona",
        "ru.kinopoisk" to "Кинопоиск",
        "com.google.android.videos" to "Google TV",
        "com.google.android.apps.tv.launcherx" to "Google TV",
        "com.google.android.tvlauncher" to "Google TV",
        "com.spotify.tv.android" to "Spotify",
        "com.amazon.amazonvideo.livingroom" to "Prime Video",
        "tv.twitch.android.app" to "Twitch",
        "ru.ivi.client" to "IVI",
        "ru.more.tv" to "more.tv",
        "ru.start.androidmobile" to "START",
        "ru.wink.tv" to "Wink",
        "com.megogo.tv" to "MEGOGO",
        "ru.rutube.app" to "Rutube",
        "live.vkplay.app" to "VK Play",
        "ru.vk.store" to "VK Store",
        "com.google.android.play.games" to "Play Игры",
        "com.android.vending" to "Play Маркет",
        "com.google.android.apps.mediashell" to "Google TV",
        "com.google.android.tv.remote.service" to "Пульт ТВ",
        "com.xiaomi.mitv.tvhome" to "Mi TV",
        "com.xiaomi.tv.gallery" to "Галерея",
        "com.android.chrome" to "Chrome",
        "com.google.android.apps.messaging" to "Сообщения",
        "com.tcl.browser" to "Браузер",
        "com.esaba.downloader" to "Downloader",
        "ru.rt.video.app.tv" to "Rutube",
    )

    private val noise = setOf(
        "com", "ru", "org", "net", "tv", "android", "app", "apps", "mobile",
        "client", "google", "mi", "xiaomi", "mitv", "androidtv", "ninja",
    )

    /** Проверенные ссылки запуска для режима без отладки (Android TV Remote). */
    private val atvLinks = mapOf(
        "com.google.android.youtube.tv" to "vnd.youtube://",
        "com.google.android.youtube" to "vnd.youtube://",
        "mobi.zona" to "https://mobi.zona/home_screen",
        "com.android.vending" to "https://play.google.com/store/apps",
    )

    /**
     * Фиксированный список для режима без отладки: получить список установленных
     * приложений с ТВ без ADB нельзя. Запуск идёт через app-link с пакетом приложения.
     */
    val atvCatalog: List<AppInfo> = listOf(
        AppInfo(
            "com.google.android.youtube.tv",
            "YouTube",
            "vnd.youtube://",
            R.drawable.ic_app_youtube,
        ),
        AppInfo(
            "mobi.zona",
            "Zona",
            "https://mobi.zona/home_screen",
            R.drawable.ic_app_zona,
        ),
    )

    fun nameFor(pkg: String): String = known[pkg] ?: prettify(pkg)

    fun atvLinkFor(pkg: String): String? = atvLinks[pkg]

    /** Страница приложения в Play Маркете (открывается на ТВ в Play Маркете). */
    fun playStoreLink(pkg: String): String =
        "https://play.google.com/store/apps/details?id=${pkg.filter { it.isLetterOrDigit() || it == '.' || it == '_' }}"

    /** Поиск в YouTube по запросу (открывает результаты сразу на ТВ). */
    fun youtubeSearchLink(query: String): String {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        return "vnd.youtube://results?search_query=$encoded"
    }

    private fun prettify(pkg: String): String {
        val parts = pkg.split('.').filter { it.isNotBlank() }
        var words = parts.dropLast(1).filterNot { it.lowercase() in noise }
        if (words.isEmpty()) words = parts.takeLast(1)
        val text = words.joinToString(" ") { part ->
            part.replaceFirstChar { ch -> ch.uppercase() }
        }
        return text.take(26).ifBlank { pkg.take(26) }
    }
}

package com.ling.iwaraflow

import androidx.core.content.edit
import android.content.Context
import android.app.Application
import android.content.res.Resources
import android.content.res.Configuration
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

/** Shared locale for the interface and translated content. */
object AppLanguage {
    val codes = listOf("zh-CN", "en", "ja", "ko")
    val names = listOf("简体中文", "English", "日本語", "한국어")
    private const val KEY = "ui_language"
    @Volatile private var app: Application? = null
    @Volatile private var localized: Resources? = null
    @Volatile var current: String = "zh-CN"
        private set

    fun initialize(context: Context) {
        app = context.applicationContext as Application
        val stored = context.getSharedPreferences(AppPrefs.FILE, Context.MODE_PRIVATE).getString(KEY, "zh-CN")
        val system = if (Build.VERSION.SDK_INT >= 33)
            context.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales?.toLanguageTags() else null
        select(system?.takeIf { it.isNotBlank() } ?: stored.orEmpty())
    }

    fun select(code: String) {
        current = codes.firstOrNull { it == code || it.substringBefore('-') == code.substringBefore('-') } ?: "zh-CN"
        val context = app ?: return
        context.getSharedPreferences(AppPrefs.FILE, Context.MODE_PRIVATE).edit { putString(KEY, current) }
        localized = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocale(Locale.forLanguageTag(current))
        }).resources
        if (Build.VERSION.SDK_INT >= 33) {
            val manager = context.getSystemService(android.app.LocaleManager::class.java)
            val locales = android.os.LocaleList.forLanguageTags(current)
            if (manager?.applicationLocales != locales) manager?.applicationLocales = locales
        } else AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(current))
    }

    internal fun resources() = localized
}

/** All callers refer to a resource ID; the source fallback also supports pure JVM model tests. */
object UiText {
    /** Fixed Iwara handle and reaction notation, also used on frequently rebound cards. */
    fun handle(name: String) = "@$name"
    fun heart(liked: Boolean, count: String) = (if (liked) "♥ " else "♡ ") + count

    fun text(id: Int, source: String, vararg args: Any?): String {
        val template = AppLanguage.resources()?.getString(id) ?: source
        return if (args.isEmpty()) template else String.format(Locale.forLanguageTag(AppLanguage.current),
            template.replace(Regex("%(?!\\d+\\\$s)"), "%%"), *args)
    }
}

package io.github.parsainnerd.filemanager

import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.parsainnerd.filemanager.core.SortKey
import io.github.parsainnerd.filemanager.core.SortOrder
import java.util.Locale

/** Default for folders and search. */
val BY_NAME = SortOrder(SortKey.NAME, true, true)

/** Default for Recent, categories and trash until the user picks an order. */
val NEWEST_FIRST = SortOrder(SortKey.DATE, false, true)

enum class ThemeMode(val labelRes: Int) {
    SYSTEM(R.string.theme_system),
    LIGHT(R.string.theme_light),
    DARK(R.string.theme_dark),
}

enum class AppLanguage(val tag: String?, val labelRes: Int) {
    SYSTEM(null, R.string.settings_lang_system),
    ENGLISH("en", R.string.settings_lang_english),
    PERSIAN("fa", R.string.settings_lang_persian),
}

/** Resolves the effective [Locale] for the chosen [AppLanguage]. */
fun resolveLocale(context: Context, language: AppLanguage = Prefs.language): Locale =
    when (language) {
        AppLanguage.SYSTEM -> {
            val sys = context.applicationContext.resources.configuration
            sys.locales.get(0) ?: Locale.getDefault()
        }
        AppLanguage.ENGLISH -> Locale.ENGLISH
        AppLanguage.PERSIAN -> Locale.forLanguageTag("fa")
    }

/** Whether the effective app language is Persian. */
fun isPersianLocale(locale: Locale): Boolean =
    locale.language.equals("fa", ignoreCase = true)

/** Returns a configuration copy with the effective locale and layout direction. */
fun localizedConfiguration(base: Context, language: AppLanguage = Prefs.language): Configuration {
    val locale = resolveLocale(base, language)
    val config = Configuration(base.resources.configuration)
    config.setLocale(locale)
    config.setLayoutDirection(locale)
    return config
}

/** Wraps [base] so [Context.getString] and resources match [language]. */
fun localizedContext(base: Context, language: AppLanguage = Prefs.language): Context =
    base.createConfigurationContext(localizedConfiguration(base, language))

/** View choices, remembered in SharedPreferences. */
object Prefs {
    private var store: SharedPreferences? = null
    private var uiModes: UiModeManager? = null

    var language by mutableStateOf(AppLanguage.SYSTEM)
        private set

    var theme by mutableStateOf(ThemeMode.SYSTEM)
        private set

    /** The order the user picked, or null if never picked. */
    var sort by mutableStateOf<SortOrder?>(null)
        private set

    /** Names of the categories/folders shown as a grid. */
    var grids by mutableStateOf<Set<String>>(emptySet())
        private set

    /** Global default view mode (true = grid, false = list). */
    var globalGrid by mutableStateOf(false)
        private set

    /** Whether the user tapped "Not now" on the first-run welcome page. */
    var welcomeDismissed by mutableStateOf(false)
        private set

    /** Whether folder lists and search show names starting with ".". */
    var showHidden by mutableStateOf(false)
        private set

    /** Trash items older than this many days are deleted; 0 means never. */
    var trashDays by mutableStateOf(0)
        private set

    fun attach(context: Context) {
        val saved = context.applicationContext.getSharedPreferences("view", Context.MODE_PRIVATE)
        store = saved
        uiModes = context.applicationContext.getSystemService(UiModeManager::class.java)
        language = AppLanguage.values().firstOrNull { it.name == saved.getString("language", null) }
            ?: AppLanguage.SYSTEM
        theme = ThemeMode.values().firstOrNull { it.name == saved.getString("theme", null) }
            ?: ThemeMode.SYSTEM
        grids = saved.getStringSet("grids", null)?.toSet() ?: emptySet()
        globalGrid = saved.getBoolean("globalGrid", false)
        welcomeDismissed = saved.getBoolean("welcomeDismissed", false)
        showHidden = saved.getBoolean("showHidden", false)
        trashDays = saved.getInt("trashDays", 0)
        val key = SortKey.values().firstOrNull { it.name == saved.getString("sortKey", null) }
        sort = key?.let {
            SortOrder(
                it,
                saved.getBoolean("ascending", true),
                saved.getBoolean("foldersFirst", true),
            )
        }
    }

    fun chooseLanguage(choice: AppLanguage) {
        language = choice
        store?.edit()?.putString("language", choice.name)?.apply()
    }

    fun chooseTheme(mode: ThemeMode) {
        theme = mode
        store?.edit()?.putString("theme", mode.name)?.apply()
        // Android 12+ can also show the launch screen in the chosen theme.
        if (Build.VERSION.SDK_INT >= 31) {
            uiModes?.setApplicationNightMode(
                when (mode) {
                    ThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
                    ThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
                    ThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
                },
            )
        }
    }

    fun choose(order: SortOrder) {
        sort = order
        store?.edit()
            ?.putString("sortKey", order.key.name)
            ?.putBoolean("ascending", order.ascending)
            ?.putBoolean("foldersFirst", order.foldersFirst)
            ?.apply()
    }

    fun chooseTrashDays(days: Int) {
        trashDays = days
        store?.edit()?.putInt("trashDays", days)?.apply()
    }

    fun toggleHidden() {
        showHidden = !showHidden
        store?.edit()?.putBoolean("showHidden", showHidden)?.apply()
    }

    fun isGrid(name: String): Boolean = name in grids

    fun toggleGrid(name: String) {
        val next = if (name in grids) grids - name else grids + name
        grids = next
        globalGrid = name in next
        store?.edit()
            ?.putStringSet("grids", next)
            ?.putBoolean("globalGrid", globalGrid)
            ?.apply()
    }

    fun dismissWelcome() {
        welcomeDismissed = true
        store?.edit()?.putBoolean("welcomeDismissed", true)?.apply()
    }
}

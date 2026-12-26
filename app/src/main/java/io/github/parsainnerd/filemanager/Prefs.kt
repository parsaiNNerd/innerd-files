package io.github.parsainnerd.filemanager

import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.parsainnerd.filemanager.core.SortKey
import io.github.parsainnerd.filemanager.core.SortOrder

/** Default for folders and search. */
val BY_NAME = SortOrder(SortKey.NAME, true, true)

/** Default for Recent, categories and trash until the user picks an order. */
val NEWEST_FIRST = SortOrder(SortKey.DATE, false, true)

enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    LIGHT("Light"),
    DARK("Dark"),
}

/** View choices, remembered in SharedPreferences. */
object Prefs {
    private var store: SharedPreferences? = null
    private var uiModes: UiModeManager? = null

    var theme by mutableStateOf(ThemeMode.SYSTEM)
        private set

    /** The order the user picked, or null if never picked. */
    var sort by mutableStateOf<SortOrder?>(null)
        private set

    /** Names of the categories shown as a grid. */
    var grids by mutableStateOf<Set<String>>(emptySet())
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
        theme = ThemeMode.values().firstOrNull { it.name == saved.getString("theme", null) }
            ?: ThemeMode.SYSTEM
        grids = saved.getStringSet("grids", null)?.toSet() ?: emptySet()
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

    fun toggleGrid(name: String) {
        grids = if (name in grids) grids - name else grids + name
        store?.edit()?.putStringSet("grids", grids)?.apply()
    }
}

package io.github.parsainnerd.filemanager

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.parsainnerd.filemanager.core.SortKey
import io.github.parsainnerd.filemanager.core.SortOrder

/** Default for folders and search. */
val BY_NAME = SortOrder(SortKey.NAME, true, true)

/** Default for Recent, categories and trash until the user picks an order. */
val NEWEST_FIRST = SortOrder(SortKey.DATE, false, true)

/** View choices, remembered in SharedPreferences. */
object Prefs {
    private var store: SharedPreferences? = null

    /** The order the user picked, or null if never picked. */
    var sort by mutableStateOf<SortOrder?>(null)
        private set

    /** Names of the categories shown as a grid. */
    var grids by mutableStateOf<Set<String>>(emptySet())
        private set

    /** Whether folder lists and search show names starting with ".". */
    var showHidden by mutableStateOf(false)
        private set

    fun attach(context: Context) {
        val saved = context.applicationContext.getSharedPreferences("view", Context.MODE_PRIVATE)
        store = saved
        grids = saved.getStringSet("grids", null)?.toSet() ?: emptySet()
        showHidden = saved.getBoolean("showHidden", false)
        val key = SortKey.values().firstOrNull { it.name == saved.getString("sortKey", null) }
        sort = key?.let {
            SortOrder(
                it,
                saved.getBoolean("ascending", true),
                saved.getBoolean("foldersFirst", true),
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

    fun toggleHidden() {
        showHidden = !showHidden
        store?.edit()?.putBoolean("showHidden", showHidden)?.apply()
    }

    fun toggleGrid(name: String) {
        grids = if (name in grids) grids - name else grids + name
        store?.edit()?.putStringSet("grids", grids)?.apply()
    }
}

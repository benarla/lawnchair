/*
 * Fork addition: widget page (left of the home screen) – persisted layout.
 */
package app.lawnchair.widgetpage

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One widget on the widget page. [span] is 1 (half width) or 2 (full width). */
data class WidgetPageItem(val appWidgetId: Int, var span: Int, var heightDp: Int)

object WidgetPageStore {

    /** Value stored in the "feed provider" preference to select the widget page. */
    const val PROVIDER_KEY = "app.lawnchair.widgetpage"

    private const val PREFS_NAME = "lawnchair_widget_page"
    private const val KEY_ITEMS = "items"

    fun load(context: Context): MutableList<WidgetPageItem> {
        val raw = prefs(context).getString(KEY_ITEMS, null) ?: return mutableListOf()
        return runCatching {
            val array = JSONArray(raw)
            MutableList(array.length()) { i ->
                val o = array.getJSONObject(i)
                WidgetPageItem(
                    appWidgetId = o.getInt("id"),
                    span = o.optInt("span", 2).coerceIn(1, 2),
                    heightDp = o.optInt("h", 160),
                )
            }
        }.getOrElse { mutableListOf() }
    }

    fun save(context: Context, items: List<WidgetPageItem>) {
        val array = JSONArray()
        items.forEach {
            array.put(
                JSONObject()
                    .put("id", it.appWidgetId)
                    .put("span", it.span)
                    .put("h", it.heightDp),
            )
        }
        prefs(context).edit().putString(KEY_ITEMS, array.toString()).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}

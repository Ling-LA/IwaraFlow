package com.ling.iwaraflow

import androidx.core.content.edit
import android.content.Context
import org.json.JSONArray

internal class ManualSearchTerms(context: Context) {
    private val prefs = context.getSharedPreferences("manual_search_terms", Context.MODE_PRIVATE)
    fun get(term: String): List<String> = runCatching {
        val rows = JSONArray(prefs.getString(SearchQuery.normalize(term), "[]"))
        (0 until minOf(rows.length(), 10)).map(rows::getString)
    }.getOrDefault(emptyList())
    fun set(term: String, words: List<String>) {
        val key = SearchQuery.normalize(term)
        val clean = words.map(String::trim).filter { it.isNotEmpty() && it.length <= 80 && !it.contains('\n') }
            .distinctBy(SearchQuery::normalize).take(10)
        prefs.edit {
            if (prefs.all.size >= 100 && !prefs.contains(key)) prefs.all.keys.firstOrNull()?.let { remove(it) }
            putString(key, JSONArray(clean).toString())
        }
    }
    fun merge(query: SearchQuery): SearchQuery = SearchQuery(query.groups.map { group ->
        (group + get(group.first())).distinctBy(SearchQuery::normalize)
    })
}

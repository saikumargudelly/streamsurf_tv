package dev.veyra.tv.browser.storage

import org.json.JSONObject

/**
 * Data model representing a visited web page history entry.
 */
data class HistoryItem(
    val id: String = java.util.UUID.randomUUID().toString(),
    val url: String,
    val title: String,
    val visitedAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("url", url)
        put("title", title)
        put("visitedAt", visitedAt)
    }

    companion object {
        fun fromJson(json: JSONObject): HistoryItem = HistoryItem(
            id = json.optString("id", java.util.UUID.randomUUID().toString()),
            url = json.optString("url", ""),
            title = json.optString("title", "Untitled"),
            visitedAt = json.optLong("visitedAt", System.currentTimeMillis())
        )
    }
}

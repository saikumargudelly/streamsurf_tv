package dev.veyra.tv.browser.storage

import org.json.JSONObject

/**
 * Data model representing an open browser tab.
 */
data class TabSession(
    val id: String = java.util.UUID.randomUUID().toString(),
    val url: String,
    val title: String,
    val isActive: Boolean = false,
    val lastAccessed: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("url", url)
        put("title", title)
        put("isActive", isActive)
        put("lastAccessed", lastAccessed)
    }

    companion object {
        fun fromJson(json: JSONObject): TabSession = TabSession(
            id = json.optString("id", java.util.UUID.randomUUID().toString()),
            url = json.optString("url", "https://www.youtube.com/tv"),
            title = json.optString("title", "New Tab"),
            isActive = json.optBoolean("isActive", false),
            lastAccessed = json.optLong("lastAccessed", System.currentTimeMillis())
        )
    }
}

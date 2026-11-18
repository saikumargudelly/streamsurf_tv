package dev.veyra.tv.browser.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.concurrent.Executors

/**
 * Thread-safe two-level cache (LruCache in memory + disk storage) for website favicons.
 * Ensures zero-latency offline thumbnail rendering for non-OTT bookmarks and recent items.
 */
object FaviconCache {

    private const val MAX_MEMORY_ITEMS = 60
    private const val DISK_SUBDIR = "favicons"
    private val diskExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FaviconCache-Disk").also { it.isDaemon = true }
    }

    private val memoryCache = object : LruCache<String, Bitmap>(MAX_MEMORY_ITEMS) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return 1 // Item count based caching
        }
    }

    fun normalizeKey(urlOrHost: String?): String {
        if (urlOrHost.isNullOrBlank()) return ""
        val trimmed = urlOrHost.trim().lowercase()
        val host = try {
            val normalized = if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
                "https://$trimmed"
            } else {
                trimmed
            }
            URI(normalized).host ?: trimmed
        } catch (_: Exception) {
            trimmed
        }
        return host.removePrefix("www.").replace(Regex("[^a-zA-Z0-9.-]"), "_")
    }

    /**
     * Retrieve favicon from memory cache, falling back to disk cache.
     */
    fun get(context: Context, urlOrHost: String?): Bitmap? {
        val key = normalizeKey(urlOrHost)
        if (key.isBlank()) return null

        synchronized(memoryCache) {
            val cached = memoryCache.get(key)
            if (cached != null && !cached.isRecycled) {
                return cached
            }
        }

        // Check persistent disk cache
        return try {
            val file = File(getDiskCacheDir(context), "$key.png")
            if (file.exists() && file.length() > 0) {
                val bitmap = BitmapFactory.decodeFile(file.absolutePath)
                if (bitmap != null) {
                    synchronized(memoryCache) {
                        memoryCache.put(key, bitmap)
                    }
                    bitmap
                } else null
            } else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Store favicon in memory cache and asynchronously persist to disk.
     */
    fun put(context: Context, urlOrHost: String?, bitmap: Bitmap?) {
        if (bitmap == null || bitmap.isRecycled) return
        val key = normalizeKey(urlOrHost)
        if (key.isBlank()) return

        synchronized(memoryCache) {
            memoryCache.put(key, bitmap)
        }

        val appContext = context.applicationContext
        diskExecutor.execute {
            try {
                val dir = getDiskCacheDir(appContext)
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, "$key.png")
                FileOutputStream(file).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.flush()
                }
            } catch (_: Exception) {
                // Silently ignore disk write issues
            }
        }
    }

    private fun getDiskCacheDir(context: Context): File {
        return File(context.applicationContext.cacheDir, DISK_SUBDIR)
    }
}

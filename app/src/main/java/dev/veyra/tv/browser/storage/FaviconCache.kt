package dev.veyra.tv.browser.storage

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Thread-safe two-level cache (LruCache in memory + disk storage) for website favicons.
 * Decodes disk favicons asynchronously with inSampleSize downsampling to avoid main-thread stalls.
 */
object FaviconCache {

    private const val TARGET_PX = 64
    private const val DEFAULT_MAX_BYTES_KB = 2 * 1024 // 2 MB
    private const val DISK_SUBDIR = "favicons"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val diskExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FaviconCache-Disk").also { it.isDaemon = true }
    }
    private val inFlightDiskLoads = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var memoryCache: LruCache<String, Bitmap>? = null

    private fun getMemoryCache(context: Context): LruCache<String, Bitmap> {
        memoryCache?.let { return it }
        synchronized(this) {
            memoryCache?.let { return it }
            val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val maxCacheKb = if (am?.isLowRamDevice == true) {
                ((Runtime.getRuntime().maxMemory() / 1024L) / 16L).toInt().coerceIn(512, DEFAULT_MAX_BYTES_KB)
            } else {
                DEFAULT_MAX_BYTES_KB
            }
            return object : LruCache<String, Bitmap>(maxCacheKb) {
                override fun sizeOf(key: String, value: Bitmap): Int {
                    return (value.allocationByteCount / 1024).coerceAtLeast(1)
                }
            }.also { memoryCache = it }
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
     * Retrieve favicon from memory cache; on miss, decode asynchronously from disk.
     */
    fun get(context: Context, urlOrHost: String?, onLoaded: ((Bitmap) -> Unit)? = null): Bitmap? {
        val key = normalizeKey(urlOrHost)
        if (key.isBlank()) return null
        val cache = getMemoryCache(context)

        synchronized(cache) {
            val cached = cache.get(key)
            if (cached != null && !cached.isRecycled) {
                return cached
            }
        }

        val appContext = context.applicationContext
        if (inFlightDiskLoads.add(key)) {
            diskExecutor.execute {
                try {
                    val file = File(getDiskCacheDir(appContext), "$key.png")
                    if (file.exists() && file.length() > 0) {
                        val bitmap = decodeSampledBitmap(file.absolutePath, TARGET_PX, TARGET_PX)
                        if (bitmap != null) {
                            synchronized(cache) {
                                cache.put(key, bitmap)
                            }
                            if (onLoaded != null) {
                                mainHandler.post { onLoaded(bitmap) }
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    inFlightDiskLoads.remove(key)
                }
            }
        }
        return null
    }

    /**
     * Store favicon in memory cache and asynchronously persist to disk.
     */
    fun put(context: Context, urlOrHost: String?, bitmap: Bitmap?) {
        if (bitmap == null || bitmap.isRecycled) return
        val key = normalizeKey(urlOrHost)
        if (key.isBlank()) return
        val cache = getMemoryCache(context)

        synchronized(cache) {
            cache.put(key, bitmap)
        }

        val appContext = context.applicationContext
        diskExecutor.execute {
            try {
                val dir = getDiskCacheDir(appContext)
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, "$key.png")
                val toSave = if (bitmap.width > TARGET_PX || bitmap.height > TARGET_PX) {
                    Bitmap.createScaledBitmap(bitmap, TARGET_PX, TARGET_PX, true)
                } else {
                    bitmap
                }
                FileOutputStream(file).use { out ->
                    toSave.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.flush()
                }
            } catch (_: Exception) {
                // Silently ignore disk write issues
            }
        }
    }

    private fun decodeSampledBitmap(path: String, reqWidth: Int, reqHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var inSampleSize = 1
        while ((bounds.outHeight / inSampleSize) > reqHeight && (bounds.outWidth / inSampleSize) > reqWidth) {
            inSampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
        }
        return BitmapFactory.decodeFile(path, opts)
    }

    fun evictMemoryCache() {
        val cache = memoryCache ?: return
        synchronized(cache) {
            cache.evictAll()
        }
    }

    private fun getDiskCacheDir(context: Context): File {
        return File(context.applicationContext.filesDir, DISK_SUBDIR)
    }
}

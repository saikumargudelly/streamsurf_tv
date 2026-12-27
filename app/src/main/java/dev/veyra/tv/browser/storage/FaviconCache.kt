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
import kotlin.math.roundToInt

/**
 * Thread-safe two-level cache (LruCache in memory + disk storage) for website favicons.
 * Decodes disk favicons asynchronously with inSampleSize downsampling to avoid main-thread stalls.
 */
object FaviconCache {

    private const val MAX_DISPLAY_DP = 22f
    private const val DEFAULT_MAX_BYTES_KB = 2 * 1024 // 2 MB
    private const val DISK_SUBDIR = "favicons"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val diskExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FaviconCache-Disk").also { it.isDaemon = true }
    }
    private val inFlightDiskLoads = ConcurrentHashMap.newKeySet<String>()
    private val atSourceCapKeys = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var memoryCache: LruCache<String, Bitmap>? = null

    fun defaultTargetPx(context: Context): Int {
        val density = context.resources.displayMetrics.density
        return (MAX_DISPLAY_DP * density + 0.5f).toInt().coerceAtLeast(16)
    }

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

                override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
                    onCacheEntryRemoved(atSourceCapKeys, key, newValue == null)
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
     * Retrieve favicon from memory cache; on miss, decode asynchronously from disk sized to [reqPx].
     */
    fun get(
        context: Context,
        urlOrHost: String?,
        reqPx: Int = defaultTargetPx(context),
        onLoaded: ((Bitmap) -> Unit)? = null
    ): Bitmap? {
        val key = normalizeKey(urlOrHost)
        if (key.isBlank()) return null
        val maxPx = defaultTargetPx(context)
        val targetPx = reqPx.coerceIn(12, maxPx)
        val cache = getMemoryCache(context)

        var existing: Bitmap? = null
        synchronized(cache) {
            val cached = cache.get(key)
            if (cached != null && !cached.isRecycled) {
                if (cached.width >= targetPx || cached.height >= targetPx || atSourceCapKeys.contains(key)) {
                    return cached
                }
                existing = cached
            }
        }

        val appContext = context.applicationContext
        if (inFlightDiskLoads.add(key)) {
            diskExecutor.execute {
                try {
                    val file = File(getDiskCacheDir(appContext), "$key.png")
                    if (file.exists() && file.length() > 0) {
                        val decodedResult = decodeSizedBitmap(file.absolutePath, targetPx)
                        if (decodedResult != null) {
                            val (bitmap, hitSourceCap) = decodedResult
                            if (hitSourceCap) {
                                atSourceCapKeys.add(key)
                            } else {
                                atSourceCapKeys.remove(key)
                            }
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
        return existing
    }

    /**
     * Store favicon in memory cache (capped to displayed size) and asynchronously persist to disk.
     */
    fun put(context: Context, urlOrHost: String?, bitmap: Bitmap?) {
        if (bitmap == null || bitmap.isRecycled) return
        val key = normalizeKey(urlOrHost)
        if (key.isBlank()) return
        val maxPx = defaultTargetPx(context)
        val cache = getMemoryCache(context)
        val (targetW, targetH) = computeScaledDimensions(bitmap.width, bitmap.height, maxPx)
        val sized = if (targetW != bitmap.width || targetH != bitmap.height) {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        } else {
            bitmap
        }

        atSourceCapKeys.add(key)
        synchronized(cache) {
            cache.put(key, sized)
        }

        val appContext = context.applicationContext
        diskExecutor.execute {
            try {
                val dir = getDiskCacheDir(appContext)
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, "$key.png")
                FileOutputStream(file).use { out ->
                    sized.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.flush()
                }
            } catch (_: Exception) {
                // Silently ignore disk write issues
            }
        }
    }

    private fun decodeSizedBitmap(path: String, targetPx: Int): Pair<Bitmap, Boolean>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        val maxDim = maxOf(srcW, srcH)
        if (maxDim <= targetPx) {
            val bmp = BitmapFactory.decodeFile(path) ?: return null
            return bmp to true
        }

        var inSampleSize = 1
        while ((srcW / (inSampleSize * 2)) >= targetPx && (srcH / (inSampleSize * 2)) >= targetPx) {
            inSampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            this.inScaled = true
            this.inDensity = maxDim
            this.inTargetDensity = targetPx * inSampleSize
        }
        val bmp = BitmapFactory.decodeFile(path, opts) ?: return null
        return bmp to false
    }

    internal fun computeScaledDimensions(srcW: Int, srcH: Int, maxPx: Int): Pair<Int, Int> {
        if (srcW <= 0 || srcH <= 0 || maxPx <= 0) return 1 to 1
        if (srcW <= maxPx && srcH <= maxPx) return srcW to srcH
        val scale = maxPx.toFloat() / maxOf(srcW, srcH).toFloat()
        val targetW = (srcW * scale).roundToInt().coerceIn(1, maxPx)
        val targetH = (srcH * scale).roundToInt().coerceIn(1, maxPx)
        return targetW to targetH
    }

    internal fun onCacheEntryRemoved(
        sourceCapKeys: MutableSet<String>,
        key: String,
        newValueIsNull: Boolean
    ) {
        if (newValueIsNull) {
            sourceCapKeys.remove(key)
        }
    }

    fun evictMemoryCache() {
        atSourceCapKeys.clear()
        val cache = memoryCache ?: return
        synchronized(cache) {
            cache.evictAll()
        }
    }

    private fun getDiskCacheDir(context: Context): File {
        return File(context.applicationContext.filesDir, DISK_SUBDIR)
    }
}

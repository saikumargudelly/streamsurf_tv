package dev.veyra.tv.browser.storage

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.webkit.WebView
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Thread-safe memory + disk cache for program and video background artwork.
 * Stores clean, high-resolution thumbnails locally for instantaneous rendering.
 */
object HeroThumbnailCache {

    private const val DEFAULT_MAX_CACHE_KB = 2 * 1024 // 2 MB (~8 520x236 RGB_565 tab thumbnails)
    private const val DISK_SUBDIR = "hero_thumbnails"
    const val MAX_WIDTH = 520
    const val MAX_HEIGHT = 236

    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HeroThumb-Worker").also { it.isDaemon = true }
    }

    @Volatile
    private var memoryCache: LruCache<String, Bitmap>? = null

    fun clear(context: Context) {
        try {
            memoryCache?.evictAll()
        } catch (_: Throwable) {}
        try {
            val dir = java.io.File(context.applicationContext.filesDir, DISK_SUBDIR)
            if (dir.exists()) dir.deleteRecursively()
        } catch (_: Throwable) {}
    }

    private fun getMemoryCache(context: Context): LruCache<String, Bitmap> {
        memoryCache?.let { return it }
        synchronized(this) {
            memoryCache?.let { return it }
            val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val maxCacheKb = if (am?.isLowRamDevice == true) {
                ((Runtime.getRuntime().maxMemory() / 1024L) / 16L).toInt().coerceIn(2048, DEFAULT_MAX_CACHE_KB)
            } else {
                DEFAULT_MAX_CACHE_KB
            }
            return object : LruCache<String, Bitmap>(maxCacheKb) {
                override fun sizeOf(key: String, value: Bitmap): Int {
                    return (value.allocationByteCount / 1024).coerceAtLeast(1)
                }
            }.also { memoryCache = it }
        }
    }

    fun hashKey(url: String): String {
        return try {
            val md = MessageDigest.getInstance("MD5")
            val bytes = md.digest(url.trim().lowercase().toByteArray())
            bytes.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            url.trim().hashCode().toString()
        }
    }

    private val inFlightDiskLoads = ConcurrentHashMap.newKeySet<String>()

    fun hasCached(context: Context, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val key = hashKey(url)
        memoryCache?.let { cache ->
            synchronized(cache) {
                val cached = cache.get(key)
                if (cached != null && !cached.isRecycled) return true
            }
        }
        val file = File(getDiskDir(context.applicationContext), "$key.png")
        return file.exists() && file.length() > 0L
    }

    /**
     * Retrieve clean, high-resolution program thumbnail from memory cache.
     * On memory cache miss, loads asynchronously from disk on workerExecutor without blocking the Main thread.
     */
    fun get(context: Context, url: String?, onLoaded: ((Bitmap) -> Unit)? = null): Bitmap? {
        if (url.isNullOrBlank()) return null
        val key = hashKey(url)

        val cache = getMemoryCache(context)

        synchronized(cache) {
            val cached = cache.get(key)
            if (cached != null && !cached.isRecycled) {
                return cached
            }
        }

        val appContext = context.applicationContext
        if (inFlightDiskLoads.add(key)) {
            workerExecutor.execute {
                try {
                    val file = File(getDiskDir(appContext), "$key.png")
                    if (file.exists() && file.length() > 0) {
                        val bitmap = ContinueWatchingThumbCache.decodeSampledRgb565(file.absolutePath, MAX_WIDTH, MAX_HEIGHT)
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
     * Store high-resolution thumbnail in memory cache and asynchronously persist to disk.
     * Never recycles the caller-supplied [bitmap].
     */
    fun put(context: Context, url: String?, bitmap: Bitmap?, cacheInMemory: Boolean = true) {
        if (url.isNullOrBlank() || bitmap == null || bitmap.isRecycled) return
        val key = hashKey(url)
        val bounded = scaleToHighRes(bitmap)
        val ownsBounded = bounded !== bitmap

        if (cacheInMemory) {
            val cache = getMemoryCache(context)
            synchronized(cache) {
                cache.put(key, bounded)
            }
        }

        val appContext = context.applicationContext
        workerExecutor.execute {
            try {
                writeToDisk(appContext, key, bounded)
            } catch (_: Exception) {
                // Silently ignore disk write issues
            } finally {
                if (shouldRecycleAfterPersist(cacheInMemory, ownsBounded) && !bounded.isRecycled) {
                    bounded.recycle()
                }
            }
        }
    }

    internal fun shouldRecycleAfterPersist(cacheInMemory: Boolean, ownsScaledBitmap: Boolean): Boolean =
        !cacheInMemory && ownsScaledBitmap

    private fun writeToDisk(appContext: Context, key: String, bitmap: Bitmap) {
        val dir = getDiskDir(appContext)
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, "$key.png")
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
            out.flush()
        }
    }

    /**
     * Scales bitmap to high resolution (max 960x540) while preserving aspect ratio.
     * Never recycles [src].
     */
    private fun scaleToHighRes(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= MAX_WIDTH && h <= MAX_HEIGHT) return src

        val ratio = w.toFloat() / h.toFloat()
        val targetW: Int
        val targetH: Int
        if (ratio > (MAX_WIDTH.toFloat() / MAX_HEIGHT.toFloat())) {
            targetW = MAX_WIDTH
            targetH = (MAX_WIDTH / ratio).toInt()
        } else {
            targetH = MAX_HEIGHT
            targetW = (MAX_HEIGHT * ratio).toInt()
        }
        return Bitmap.createScaledBitmap(src, targetW.coerceAtLeast(1), targetH.coerceAtLeast(1), true)
    }

    /**
     * Downloads an image from an HTTP/HTTPS URL at clean, high resolution, caches it locally,
     * and notifies onDone on the main UI thread.
     */
    fun fetchAndCache(context: Context, pageUrl: String, imageUrl: String, onDone: (() -> Unit)? = null) {
        if (pageUrl.isBlank() || imageUrl.isBlank()) return
        val appContext = context.applicationContext
        workerExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                val url = URL(imageUrl)
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 4000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                    if (pageUrl.startsWith("http", ignoreCase = true)) {
                        setRequestProperty("Referer", pageUrl)
                    }
                }
                if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                    val bytes = conn.inputStream.use { it.readBytes() }
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        var inSampleSize = 1
                        while ((bounds.outWidth / inSampleSize) > MAX_WIDTH * 2 &&
                            (bounds.outHeight / inSampleSize) > MAX_HEIGHT * 2
                        ) {
                            inSampleSize *= 2
                        }
                        val options = BitmapFactory.Options().apply {
                            this.inSampleSize = inSampleSize
                            this.inPreferredConfig = Bitmap.Config.RGB_565
                        }
                        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                        if (raw != null) {
                            val cleanHiRes = scaleToHighRes(raw)
                            try {
                                writeToDisk(appContext, hashKey(pageUrl), cleanHiRes)
                            } finally {
                                if (cleanHiRes !== raw && !raw.isRecycled) raw.recycle()
                                if (!cleanHiRes.isRecycled) cleanHiRes.recycle()
                            }
                            if (onDone != null) {
                                mainHandler.post(onDone)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Silently ignore network failures
            } finally {
                conn?.disconnect()
            }
        }
    }

    /**
     * Fallback: capture clean, high-resolution snapshot directly from active WebView if visible.
     */
    fun captureFromWebView(context: Context, pageUrl: String, webView: WebView, onDone: (() -> Unit)? = null) {
        if (pageUrl.isBlank() || webView.width <= 0 || webView.height <= 0) return
        val appContext = context.applicationContext
        try {
            val targetW = webView.width.coerceAtMost(MAX_WIDTH)
            val targetH = (targetW * webView.height) / webView.width
            val bitmap = Bitmap.createBitmap(targetW, targetH.coerceAtLeast(1), Bitmap.Config.RGB_565)
            val canvas = Canvas(bitmap)
            canvas.scale(targetW.toFloat() / webView.width, targetH.toFloat() / webView.height)
            webView.draw(canvas)

            workerExecutor.execute {
                put(appContext, pageUrl, bitmap)
                if (onDone != null) {
                    mainHandler.post(onDone)
                }
            }
        } catch (_: Throwable) {
            // Ignore capture failures (e.g. destroyed view)
        }
    }

    fun evictMemoryCache() {
        val cache = memoryCache ?: return
        synchronized(cache) {
            cache.evictAll()
        }
    }

    private fun getDiskDir(context: Context): File = File(context.applicationContext.filesDir, DISK_SUBDIR)
}

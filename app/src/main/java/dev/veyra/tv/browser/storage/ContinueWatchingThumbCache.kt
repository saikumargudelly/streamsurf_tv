package dev.veyra.tv.browser.storage

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.PixelCopy
import android.view.View
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Lightweight 320x180 RGB_565 thumbnail cache for Continue Watching cards.
 * Stores JPEG quality 80 files in filesDir/cw_thumbs/ so they survive cache clears and force-stops.
 */
object ContinueWatchingThumbCache {

    private const val THUMB_WIDTH = 320
    private const val THUMB_HEIGHT = 180
    private const val SUBDIR = "cw_thumbs"
    private const val MAX_CACHE_KB = 1536 // ~1.5 MB (~13 RGB_565 320x180 bitmaps)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CwThumb-IO").also { it.isDaemon = true }
    }
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    private val memoryCache = object : LruCache<String, Bitmap>(MAX_CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    private val YT_ID_REGEX = Regex(
        "(?:youtube\\.com/(?:watch\\?.*v=|embed/|shorts/|tv#.*?v=)|youtu\\.be/)([a-zA-Z0-9_-]{11})",
        RegexOption.IGNORE_CASE
    )

    fun extractYouTubeThumbnailUrl(pageUrl: String): String? {
        val match = YT_ID_REGEX.find(pageUrl) ?: return null
        val videoId = match.groupValues.getOrNull(1)?.takeIf { it.length == 11 } ?: return null
        return "https://i.ytimg.com/vi/$videoId/mqdefault.jpg"
    }

    fun hashUrl(url: String): String {
        return try {
            val md = MessageDigest.getInstance("MD5")
            md.digest(url.trim().lowercase().toByteArray()).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            url.trim().hashCode().toString()
        }
    }

    private fun getThumbFile(context: Context, url: String): File {
        val dir = File(context.applicationContext.filesDir, SUBDIR)
        return File(dir, "${hashUrl(url)}.jpg")
    }

    fun loadThumbnail(
        context: Context,
        item: BrowserPreferences.ContinueWatchingItem,
        onLoaded: (Bitmap) -> Unit
    ): Bitmap? {
        val key = hashUrl(item.url)
        synchronized(memoryCache) {
            val cached = memoryCache.get(key)
            if (cached != null && !cached.isRecycled) return cached
        }

        val appCtx = context.applicationContext
        if (!inFlight.add(key)) return null

        ioExecutor.execute {
            try {
                val localFile = item.localThumbPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0 }
                    ?: getThumbFile(appCtx, item.url).takeIf { it.exists() && it.length() > 0 }

                var bmp = localFile?.let { decodeSampledRgb565(it.absolutePath, THUMB_WIDTH * 2, THUMB_HEIGHT * 2) }

                if (bmp == null && !item.thumbnailUrl.isNullOrBlank()) {
                    val downloaded = downloadAndSave(appCtx, item.url, item.thumbnailUrl)
                    if (downloaded != null) {
                        bmp = downloaded
                    }
                }

                if (bmp != null && !bmp.isRecycled) {
                    synchronized(memoryCache) { memoryCache.put(key, bmp) }
                    val finalBmp = bmp
                    mainHandler.post { onLoaded(finalBmp) }
                }
            } catch (_: Exception) {
            } finally {
                inFlight.remove(key)
            }
        }
        return null
    }

    fun prefetchRemoteThumbnail(context: Context, pageUrl: String, remoteUrl: String) {
        if (ContinueWatchingValidator.sanitizeHttpUrl(remoteUrl) == null) return
        val appCtx = context.applicationContext
        val key = hashUrl(pageUrl)
        val outFile = getThumbFile(appCtx, pageUrl)
        if (outFile.exists() && outFile.length() > 0) return

        ioExecutor.execute {
            try {
                val bmp = downloadAndSave(appCtx, pageUrl, remoteUrl)
                if (bmp != null && !bmp.isRecycled) {
                    synchronized(memoryCache) { memoryCache.put(key, bmp) }
                }
            } catch (_: Exception) {}
        }
    }

    fun capturePixelCopyFallback(
        activity: Activity,
        targetView: View,
        pageUrl: String,
        relX: Float = 0f,
        relY: Float = 0f,
        relW: Float = 0f,
        relH: Float = 0f,
        onSaved: ((String) -> Unit)? = null
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (targetView.width <= 0 || targetView.height <= 0 || activity.isFinishing || activity.isDestroyed) return

        val appCtx = activity.applicationContext
        val key = hashUrl(pageUrl)
        val existing = getThumbFile(appCtx, pageUrl)
        if (existing.exists() && existing.length() > 0) return

        val location = IntArray(2)
        targetView.getLocationInWindow(location)
        val baseLeft = location[0]
        val baseTop = location[1]
        val baseW = targetView.width
        val baseH = targetView.height
        val srcRect = if (relW > 0.1f && relH > 0.1f) {
            val l = baseLeft + (baseW * relX).toInt()
            val t = baseTop + (baseH * relY).toInt()
            val w = (baseW * relW).toInt()
            val h = (baseH * relH).toInt()
            Rect(l, t, l + w, t + h)
        } else {
            Rect(baseLeft, baseTop, baseLeft + baseW, baseTop + baseH)
        }
        if (srcRect.width() <= 0 || srcRect.height() <= 0) return

        val bitmap = Bitmap.createBitmap(THUMB_WIDTH, THUMB_HEIGHT, Bitmap.Config.RGB_565)
        try {
            PixelCopy.request(
                activity.window,
                srcRect,
                bitmap,
                { result ->
                    if (result != PixelCopy.SUCCESS) {
                        bitmap.recycle()
                        return@request
                    }
                    ioExecutor.execute {
                        try {
                            if (isLikelyBlackFrame(bitmap)) {
                                bitmap.recycle()
                                return@execute
                            }
                            val dir = File(appCtx.filesDir, SUBDIR)
                            if (!dir.exists()) dir.mkdirs()
                            val file = File(dir, "$key.jpg")
                            FileOutputStream(file).use { out ->
                                bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
                                out.flush()
                            }
                            synchronized(memoryCache) { memoryCache.put(key, bitmap) }
                            BrowserPreferences.updateContinueWatchingLocalThumb(appCtx, pageUrl, file.absolutePath)
                            onSaved?.let { cb -> mainHandler.post { cb(file.absolutePath) } }
                        } catch (_: Exception) {
                            bitmap.recycle()
                        }
                    }
                },
                mainHandler
            )
        } catch (_: Exception) {
            bitmap.recycle()
        }
    }

    private fun isLikelyBlackFrame(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return true
        var nonBlackSamples = 0
        for (yStep in 1..4) {
            val y = (h * yStep) / 5
            for (xStep in 1..4) {
                val x = (w * xStep) / 5
                val px = bitmap.getPixel(x, y)
                val lum = (Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114) / 1000
                if (lum > 18) nonBlackSamples++
            }
        }
        return nonBlackSamples < 2
    }

    private fun downloadAndSave(context: Context, pageUrl: String, remoteUrl: String): Bitmap? {
        return try {
            val bytes = ContinueWatchingValidator.fetchPublicImageBytes(
                initialUrl = remoteUrl,
                maxBytes = ContinueWatchingValidator.MAX_IMAGE_BYTES,
                maxRedirects = ContinueWatchingValidator.MAX_REDIRECTS,
                openRequest = { safeUrl ->
                    val conn = (URL(safeUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5000
                        readTimeout = 5000
                        instanceFollowRedirects = false
                        setRequestProperty("User-Agent", "Mozilla/5.0")
                    }
                    ContinueWatchingValidator.HttpImageResponse(
                        statusCode = conn.responseCode,
                        location = conn.getHeaderField("Location"),
                        contentType = conn.contentType,
                        readBodyBounded = { maxBytes ->
                            conn.inputStream.use { input ->
                                val bos = ByteArrayOutputStream()
                                val buf = ByteArray(8192)
                                var total = 0
                                while (true) {
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    total += read
                                    if (total > maxBytes) return@use null
                                    bos.write(buf, 0, read)
                                }
                                bos.toByteArray()
                            }
                        },
                        disconnect = { conn.disconnect() }
                    )
                }
            ) ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var inSampleSize = 1
            while ((bounds.outWidth / inSampleSize) > THUMB_WIDTH * 2 &&
                (bounds.outHeight / inSampleSize) > THUMB_HEIGHT * 2
            ) {
                inSampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
                this.inPreferredConfig = Bitmap.Config.RGB_565
            }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            val scaled = if (decoded.width > THUMB_WIDTH || decoded.height > THUMB_HEIGHT) {
                Bitmap.createScaledBitmap(decoded, THUMB_WIDTH, THUMB_HEIGHT, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }
            val dir = File(context.filesDir, SUBDIR)
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "${hashUrl(pageUrl)}.jpg")
            FileOutputStream(file).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
                out.flush()
            }
            BrowserPreferences.updateContinueWatchingLocalThumb(context, pageUrl, file.absolutePath)
            scaled
        } catch (_: Exception) {
            null
        }
    }

    fun evictMemoryCache() {
        synchronized(memoryCache) {
            memoryCache.evictAll()
        }
    }

    internal fun decodeSampledRgb565(path: String, maxWidth: Int, maxHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var inSampleSize = 1
        while ((bounds.outWidth / inSampleSize) > maxWidth &&
            (bounds.outHeight / inSampleSize) > maxHeight
        ) {
            inSampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            this.inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(path, opts)
    }
}

package dev.veyra.tv.browser.ui.ott

import androidx.annotation.DrawableRes
import dev.veyra.tv.browser.R
import java.net.URI

/**
 * Supported OTT streaming platforms.
 * Disney+ Hotstar and JioHotstar are unified into a single Hotstar identity per the Indian market merger.
 */
enum class OttPlatform(
    val id: String,
    val displayName: String,
    @DrawableRes val iconResId: Int,
    val defaultUrl: String,
    val domains: List<String>,
    val nativePackages: List<String> = emptyList()
) {
    YOUTUBE(
        id = "youtube",
        displayName = "YouTube",
        iconResId = R.drawable.ic_ott_youtube,
        defaultUrl = "https://www.youtube.com/tv",
        domains = listOf("youtube.com", "youtu.be"),
        nativePackages = listOf("com.google.android.youtube.tv")
    ),
    PRIME_VIDEO(
        id = "prime_video",
        displayName = "Prime Video",
        iconResId = R.drawable.ic_ott_prime,
        defaultUrl = "https://www.primevideo.com",
        domains = listOf(
            "primevideo.com",
            "amazon.com/primevideo",
            "amazon.in/primevideo",
            "amazon.co.uk/primevideo",
            "amazon.com/gp/video",
            "amazon.in/gp/video",
            "amazonprime.com"
        ),
        nativePackages = listOf(
            "com.amazon.amazonvideo.livingroom",
            "com.amazon.avod.thirdpartyclient",
            "com.amazon.firebat"
        )
    ),
    HOTSTAR(
        id = "hotstar",
        displayName = "Hotstar",
        iconResId = R.drawable.ic_ott_hotstar,
        defaultUrl = "https://www.hotstar.com",
        domains = listOf(
            "hotstar.com",
            "hotstar.in",
            "jiohotstar.com",
            "jiohotstar.in",
            "disneyplus.com"
        ),
        nativePackages = listOf(
            "in.startv.hotstar",
            "in.startv.hotstar.dplus.tv",
            "com.disney.disneyplus"
        )
    ),
    NETFLIX(
        id = "netflix",
        displayName = "Netflix",
        iconResId = R.drawable.ic_ott_netflix,
        defaultUrl = "https://www.netflix.com",
        domains = listOf("netflix.com"),
        nativePackages = listOf(
            "com.netflix.ninja",
            "com.netflix.mediaclient"
        )
    ),
    SONYLIV(
        id = "sonyliv",
        displayName = "Sony LIV",
        iconResId = R.drawable.ic_ott_sonyliv,
        defaultUrl = "https://www.sonyliv.com",
        domains = listOf("sonyliv.com"),
        nativePackages = listOf(
            "com.sonyliv",
            "com.sony.dtv.sonyliv"
        )
    ),
    ZEE5(
        id = "zee5",
        displayName = "ZEE5",
        iconResId = R.drawable.ic_ott_zee5,
        defaultUrl = "https://www.zee5.com",
        domains = listOf("zee5.com"),
        nativePackages = listOf(
            "com.graymatrix.did",
            "com.zee5.aosp"
        )
    ),
    JIOCINEMA(
        id = "jiocinema",
        displayName = "JioCinema",
        iconResId = R.drawable.ic_ott_jiocinema,
        defaultUrl = "https://www.jiocinema.com",
        domains = listOf("jiocinema.com"),
        nativePackages = listOf(
            "com.jio.media.stb.ondemand",
            "com.jio.media.jiocinema"
        )
    ),
    APPLE_TV(
        id = "apple_tv",
        displayName = "Apple TV",
        iconResId = R.drawable.ic_ott_appletv,
        defaultUrl = "https://tv.apple.com",
        domains = listOf(
            "tv.apple.com",
            "apple.com/tv",
            "apple.com/apple-tv-plus"
        ),
        nativePackages = listOf(
            "com.apple.atve.androidtv.appletv",
            "com.apple.atve.amazon.appletv"
        )
    )
}

/**
 * Centralized registry mapping URLs and domains to official OTT platforms and brand assets.
 */
object OttPlatformRegistry {

    /** Cached list of all platforms to avoid repeated enum array allocation. */
    private val ALL_PLATFORMS: List<OttPlatform> = OttPlatform.entries

    /**
     * Per-host lookup cache: maps normalized host → OttPlatform? wrapped in Optional.
     * Eliminates URI allocation and O(platforms × domains) iteration on every bookmark tile or hero card render.
     * Bounded by the unique OTT hosts visited (typically ≤ 20 in practice).
     */
    private class CachedResult(val platform: OttPlatform?)
    private val hostCache = java.util.concurrent.ConcurrentHashMap<String, CachedResult>(16)

    fun findByUrl(url: String?): OttPlatform? {
        if (url.isNullOrBlank()) return null
        val lowerUrl = url.lowercase().trim()

        val uri = try {
            val normalized = if (!lowerUrl.startsWith("http://") && !lowerUrl.startsWith("https://")) {
                "https://$lowerUrl"
            } else {
                lowerUrl
            }
            URI(normalized)
        } catch (_: Exception) {
            null
        }

        val rawHost = uri?.host ?: lowerUrl.substringBefore("/").substringBefore("?")
        val host = rawHost.removePrefix("www.").removePrefix("m.")
        val path = uri?.path ?: ""

        // Fast-path: return cached result (hit or miss) without iterating platforms
        hostCache[host]?.let { return it.platform }

        for (platform in ALL_PLATFORMS) {
            for (d in platform.domains) {
                if (d.contains("/")) {
                    val domainHost = d.substringBefore("/")
                    val domainPath = "/" + d.substringAfter("/")
                    val hostMatches = host == domainHost || host.endsWith(".$domainHost")
                    val pathMatches = path.startsWith(domainPath) || (path.isEmpty() && lowerUrl.contains(d))
                    if (hostMatches && pathMatches) {
                        hostCache[host] = CachedResult(platform)
                        return platform
                    }
                } else {
                    if (host == d || host.endsWith(".$d")) {
                        hostCache[host] = CachedResult(platform)
                        return platform
                    }
                }
            }
        }
        hostCache[host] = CachedResult(null)
        return null
    }

    @DrawableRes
    fun getIconRes(url: String?, @DrawableRes fallbackRes: Int = R.drawable.ic_ref_globe): Int {
        return findByUrl(url)?.iconResId ?: fallbackRes
    }

    fun getAllPlatforms(): List<OttPlatform> = ALL_PLATFORMS
}

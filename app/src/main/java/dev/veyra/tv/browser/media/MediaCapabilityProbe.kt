package dev.veyra.tv.browser.media

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.view.Display
import android.view.WindowManager

/**
 * Per-codec hardware capability snapshot for a video MIME type.
 */
data class VideoCodecProfile(
    val mimeType: String,
    val codecName: String = "",
    val hasHardware: Boolean = false,
    val isSoftwareOnly: Boolean = false,
    val supportsSecurePlayback: Boolean = false,
    val maxWidth: Int = 0,
    val maxHeight: Int = 0,
    val maxFpsAt4k: Int = 0,
    val maxBitrateBps: Long = 0L,
    val maxSupportedInstances: Int = 0,
    val supports8Bit: Boolean = false,
    val supports10Bit: Boolean = false,
    val supportsHdr10: Boolean = false,
    val supportsHdr10Plus: Boolean = false,
    val supportsHi10p: Boolean = false,
    val dvProfiles: Set<Int> = emptySet(),
    val secureMaxWidth: Int = 0,
    val secureMaxHeight: Int = 0
) {
    val supports4k: Boolean
        get() = hasHardware && maxOf(maxWidth, maxHeight) >= 3840 && minOf(maxWidth, maxHeight) >= 2160

    val supports8k: Boolean
        get() = hasHardware && maxOf(maxWidth, maxHeight) >= 7680 && minOf(maxWidth, maxHeight) >= 4320
}

/**
 * Hardware/software availability snapshot for an audio MIME type.
 */
data class AudioCodecProfile(
    val mimeType: String,
    val supported: Boolean = false,
    val hasHardware: Boolean = false,
    val codecName: String = ""
)

/**
 * Immutable snapshot of the TV panel's physical 4K/HDR mode, hardware 4K video/audio decoders,
 * and memory characteristics.
 */
data class DeviceMediaCapability(
    val physicalWidth: Int,
    val physicalHeight: Int,
    val maxRefreshRateFps: Float,
    val supportedHdrTypes: Set<Int>,
    val hwVp94k: Boolean,
    val hwHevc4k: Boolean,
    val hwAv14k: Boolean,
    val isLowRamDevice: Boolean,
    val totalMemBytes: Long,
    val videoProfiles: Map<String, VideoCodecProfile> = emptyMap(),
    val audioProfiles: Map<String, AudioCodecProfile> = emptyMap()
) {
    val isPhysical4k: Boolean
        get() = maxOf(physicalWidth, physicalHeight) >= 3840 &&
            minOf(physicalWidth, physicalHeight) >= 2160

    val isPhysical8k: Boolean
        get() = maxOf(physicalWidth, physicalHeight) >= 7680 &&
            minOf(physicalWidth, physicalHeight) >= 4320

    val hasAnyHw4kCodec: Boolean
        get() = hwVp94k || hwHevc4k || hwAv14k

    fun videoProfile(mimeType: String): VideoCodecProfile? = videoProfiles[mimeType]

    fun audioProfile(mimeType: String): AudioCodecProfile? = audioProfiles[mimeType]

    fun formatCapabilityBadge(): String {
        val resLabel = if (isPhysical8k) {
            val fps = maxRefreshRateFps.toInt()
            if (fps > 0) "8K$fps" else "8K"
        } else if (isPhysical4k) {
            val fps = maxRefreshRateFps.toInt()
            if (fps > 0) "4K$fps" else "4K"
        } else {
            val h = minOf(physicalWidth, physicalHeight)
            if (h > 0) "${h}p" else "Unknown"
        }

        val hdrLabels = buildList {
            if (supportedHdrTypes.contains(Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION)) add("DV")
            if (supportedHdrTypes.contains(Display.HdrCapabilities.HDR_TYPE_HDR10)) add("HDR10")
            if (supportedHdrTypes.contains(Display.HdrCapabilities.HDR_TYPE_HLG)) add("HLG")
        }

        val hevcP = videoProfiles[MediaCapabilityProbe.MIME_HEVC]
        val vp9P = videoProfiles[MediaCapabilityProbe.MIME_VP9]
        val av1P = videoProfiles[MediaCapabilityProbe.MIME_AV1]

        val codecLabels = buildList {
            if (hwHevc4k) add(if (hevcP?.supports10Bit == true) "HEVC10" else "HEVC")
            if (hwVp94k) add(if (vp9P?.supports10Bit == true) "VP9-P2" else "VP9")
            if (hwAv14k) add(if (av1P?.supports10Bit == true) "AV1-10" else "AV1")
        }

        return buildList {
            add(resLabel)
            if (hdrLabels.isNotEmpty()) add(hdrLabels.joinToString("/"))
            if (codecLabels.isNotEmpty()) add("${codecLabels.joinToString("/")} HW") else add("No 4K HW")
        }.joinToString(" · ")
    }

    fun formatDetailedSummary(): String {
        val sb = StringBuilder()
        sb.append("Panel: ${physicalWidth}x${physicalHeight}@${maxRefreshRateFps.toInt()} HDR=${supportedHdrTypes} LowRAM=$isLowRamDevice\n")
        for ((_, p) in videoProfiles) {
            sb.append(
                "  VIDEO ${p.mimeType}: hw=${p.hasHardware} secure=${p.supportsSecurePlayback} " +
                    "max=${p.maxWidth}x${p.maxHeight}@${p.maxFpsAt4k}fps " +
                    "bitrate=${p.maxBitrateBps / 1_000_000}Mbps inst=${p.maxSupportedInstances} " +
                    "8b=${p.supports8Bit} 10b=${p.supports10Bit} hdr10=${p.supportsHdr10} hdr10+=${p.supportsHdr10Plus} " +
                    "hi10p=${p.supportsHi10p} dv=${p.dvProfiles} name=${p.codecName}\n"
            )
        }
        for ((_, a) in audioProfiles) {
            sb.append("  AUDIO ${a.mimeType}: supported=${a.supported} hw=${a.hasHardware} name=${a.codecName}\n")
        }
        return sb.toString()
    }
}

/**
 * Cached physical display + hardware 4K/HDR/audio codec probe (minSdk = 25 safe).
 * Uses [Display.getSupportedModes] instead of `displayMetrics` override size.
 * Never assumes a specific SoC or vendor decoder name.
 */
object MediaCapabilityProbe {

    private const val UHD_WIDTH = 3840
    private const val UHD_HEIGHT = 2160

    const val MIME_AVC = "video/avc"
    const val MIME_HEVC = "video/hevc"
    const val MIME_VP9 = "video/x-vnd.on2.vp9"
    const val MIME_AV1 = "video/av01"
    const val MIME_DV = "video/dolby-vision"
    const val MIME_VVC = "video/vvc"
    const val MIME_VP8 = "video/x-vnd.on2.vp8"
    const val MIME_MPEG2 = "video/mpeg2"
    const val MIME_MPEG4 = "video/mp4v-es"

    val VIDEO_MIMES = listOf(
        MIME_AVC, MIME_HEVC, MIME_VP9, MIME_AV1, MIME_DV, MIME_VVC,
        MIME_VP8, MIME_MPEG2, MIME_MPEG4
    )

    val AUDIO_MIMES = listOf(
        "audio/eac3",
        "audio/eac3-joc",
        "audio/ac3",
        "audio/ac4",
        "audio/vnd.dts",
        "audio/vnd.dts.hd",
        "audio/truehd",
        "audio/opus",
        "audio/flac",
        "audio/mp4a-latm"
    )

    @Volatile
    private var cached: DeviceMediaCapability? = null

    fun getCapability(context: Context): DeviceMediaCapability {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val result = probe(context)
            cached = result
            return result
        }
    }

    private fun probe(context: Context): DeviceMediaCapability {
        val display = resolveDisplay(context)
        var physW = 0
        var physH = 0
        var maxFps = 0f
        val hdrTypes = LinkedHashSet<Int>()

        if (display != null) {
            try {
                for (mode in display.supportedModes) {
                    val w = mode.physicalWidth
                    val h = mode.physicalHeight
                    val pixels = w.toLong() * h.toLong()
                    val bestPixels = physW.toLong() * physH.toLong()
                    if (pixels > bestPixels || (pixels == bestPixels && mode.refreshRate > maxFps)) {
                        physW = w
                        physH = h
                        maxFps = mode.refreshRate
                    }
                }
            } catch (_: Throwable) {}

            try {
                display.hdrCapabilities?.supportedHdrTypes?.forEach { hdrTypes.add(it) }
            } catch (_: Throwable) {}
        }

        val codecInfos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (_: Throwable) {
            emptyArray()
        }

        val videoProfiles = LinkedHashMap<String, VideoCodecProfile>()
        for (mime in VIDEO_MIMES) {
            videoProfiles[mime] = probeVideoMime(codecInfos, mime)
        }

        val audioProfiles = LinkedHashMap<String, AudioCodecProfile>()
        for (mime in AUDIO_MIMES) {
            audioProfiles[mime] = probeAudioMime(codecInfos, mime)
        }

        val hwVp9 = videoProfiles[MIME_VP9]?.supports4k == true
        val hwHevc = videoProfiles[MIME_HEVC]?.supports4k == true
        val hwAv1 = videoProfiles[MIME_AV1]?.supports4k == true

        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = am?.isLowRamDevice == true
        val memInfo = ActivityManager.MemoryInfo()
        val totalMem = try {
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem
        } catch (_: Throwable) {
            0L
        }

        return DeviceMediaCapability(
            physicalWidth = physW,
            physicalHeight = physH,
            maxRefreshRateFps = maxFps,
            supportedHdrTypes = hdrTypes,
            hwVp94k = hwVp9,
            hwHevc4k = hwHevc,
            hwAv14k = hwAv1,
            isLowRamDevice = isLowRam,
            totalMemBytes = totalMem,
            videoProfiles = videoProfiles,
            audioProfiles = audioProfiles
        )
    }

    private fun isHardwareDecoder(info: MediaCodecInfo): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated && !info.isSoftwareOnly
        } else {
            val lowerName = info.name.lowercase()
            !lowerName.startsWith("omx.google.") && !lowerName.startsWith("c2.android.")
        }
    }

    private fun probeVideoMime(codecInfos: Array<MediaCodecInfo>, mimeType: String): VideoCodecProfile {
        var bestName = ""
        var hasHw = false
        var sawSwOnly = false
        var supportsSecure = false
        var maxW = 0
        var maxH = 0
        var maxFps4k = 0
        var maxBitrate = 0L
        var maxInstances = 0
        var supports8b = false
        var supports10b = false
        var supportsHdr10 = false
        var supportsHdr10Plus = false
        var supportsHi10p = false
        val dvProfiles = LinkedHashSet<Int>()
        var secMaxW = 0
        var secMaxH = 0

        for (info in codecInfos) {
            if (info.isEncoder) continue
            if (info.supportedTypes.none { it.equals(mimeType, ignoreCase = true) }) continue

            val hw = isHardwareDecoder(info)
            if (!hw) {
                sawSwOnly = true
                continue
            }

            val caps = try {
                info.getCapabilitiesForType(mimeType)
            } catch (_: Throwable) {
                continue
            }
            val videoCaps = caps.videoCapabilities ?: continue

            hasHw = true
            if (bestName.isEmpty()) bestName = info.name

            val isSecure = try {
                caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
            } catch (_: Throwable) {
                false
            }

            val w = videoCaps.supportedWidths?.upper ?: 0
            val h = videoCaps.supportedHeights?.upper ?: 0
            if (isSecure) {
                supportsSecure = true
                if (w.toLong() * h.toLong() > secMaxW.toLong() * secMaxH.toLong()) {
                    secMaxW = w
                    secMaxH = h
                }
            } else {
                if (w.toLong() * h.toLong() > maxW.toLong() * maxH.toLong()) {
                    maxW = w
                    maxH = h
                    bestName = info.name
                }
            }

            val br = videoCaps.bitrateRange?.upper?.toLong() ?: 0L
            if (br > maxBitrate) maxBitrate = br

            val inst = try {
                caps.maxSupportedInstances
            } catch (_: Throwable) {
                0
            }
            if (inst > maxInstances) maxInstances = inst

            val fps4k = probeMax4kFps(videoCaps)
            if (fps4k > maxFps4k) maxFps4k = fps4k

            val pls = caps.profileLevels ?: emptyArray()
            for (pl in pls) {
                val p = pl.profile
                when (mimeType) {
                    MIME_AVC -> {
                        supports8b = true
                        if (p == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10) supportsHi10p = true
                    }
                    MIME_HEVC -> {
                        if (p == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain) supports8b = true
                        if (p == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10) supports10b = true
                        if (p == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10) {
                            supports10b = true
                            supportsHdr10 = true
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                            p == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                        ) {
                            supports10b = true
                            supportsHdr10 = true
                            supportsHdr10Plus = true
                        }
                    }
                    MIME_VP9 -> {
                        if (p == MediaCodecInfo.CodecProfileLevel.VP9Profile0) supports8b = true
                        if (p == MediaCodecInfo.CodecProfileLevel.VP9Profile2) supports10b = true
                        if (p == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR) {
                            supports10b = true
                            supportsHdr10 = true
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                            p == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR10Plus
                        ) {
                            supports10b = true
                            supportsHdr10 = true
                            supportsHdr10Plus = true
                        }
                    }
                    MIME_AV1 -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            if (p == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8) supports8b = true
                            if (p == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10) supports10b = true
                            if (p == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10) {
                                supports10b = true
                                supportsHdr10 = true
                            }
                            if (p == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus) {
                                supports10b = true
                                supportsHdr10 = true
                                supportsHdr10Plus = true
                            }
                        }
                    }
                    MIME_DV -> {
                        if (p == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn) dvProfiles.add(5)
                        if (p == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtb) dvProfiles.add(7)
                        if (p == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt) dvProfiles.add(8)
                        if (p == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvavSe) dvProfiles.add(9)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                            p == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvav110
                        ) {
                            dvProfiles.add(10)
                        }
                    }
                }
            }
        }

        if (maxW == 0 && maxH == 0 && secMaxW > 0) {
            maxW = secMaxW
            maxH = secMaxH
        }

        return VideoCodecProfile(
            mimeType = mimeType,
            codecName = bestName,
            hasHardware = hasHw,
            isSoftwareOnly = !hasHw && sawSwOnly,
            supportsSecurePlayback = supportsSecure,
            maxWidth = maxW,
            maxHeight = maxH,
            maxFpsAt4k = maxFps4k,
            maxBitrateBps = maxBitrate,
            maxSupportedInstances = maxInstances,
            supports8Bit = supports8b,
            supports10Bit = supports10b,
            supportsHdr10 = supportsHdr10,
            supportsHdr10Plus = supportsHdr10Plus,
            supportsHi10p = supportsHi10p,
            dvProfiles = dvProfiles,
            secureMaxWidth = secMaxW,
            secureMaxHeight = secMaxH
        )
    }

    private fun probeMax4kFps(videoCaps: MediaCodecInfo.VideoCapabilities): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val perfPoints = videoCaps.supportedPerformancePoints
            if (!perfPoints.isNullOrEmpty()) {
                val candidates = listOf(120, 60, 50, 30, 25, 24)
                for (fps in candidates) {
                    val target = MediaCodecInfo.VideoCapabilities.PerformancePoint(UHD_WIDTH, UHD_HEIGHT, fps)
                    if (perfPoints.any { it.covers(target) }) return fps
                }
            }
        }
        return try {
            if (videoCaps.isSizeSupported(UHD_WIDTH, UHD_HEIGHT)) {
                videoCaps.getSupportedFrameRatesFor(UHD_WIDTH, UHD_HEIGHT)?.upper?.toInt() ?: 0
            } else {
                0
            }
        } catch (_: Throwable) {
            0
        }
    }

    private fun probeAudioMime(codecInfos: Array<MediaCodecInfo>, mimeType: String): AudioCodecProfile {
        var foundSw = false
        var swName = ""
        for (info in codecInfos) {
            if (info.isEncoder) continue
            if (info.supportedTypes.none { it.equals(mimeType, ignoreCase = true) }) continue
            if (isHardwareDecoder(info)) {
                return AudioCodecProfile(mimeType = mimeType, supported = true, hasHardware = true, codecName = info.name)
            }
            foundSw = true
            if (swName.isEmpty()) swName = info.name
        }
        return AudioCodecProfile(mimeType = mimeType, supported = foundSw, hasHardware = false, codecName = swName)
    }

    @Suppress("DEPRECATION")
    private fun resolveDisplay(context: Context): Display? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && context is Activity) {
                context.display
            } else {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                wm?.defaultDisplay
            }
        } catch (_: Throwable) {
            null
        }
    }
}

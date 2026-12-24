package dev.veyra.tv.browser.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import java.net.URI
import dev.veyra.tv.browser.R
import dev.veyra.tv.browser.media.ExternalMediaLauncher
import dev.veyra.tv.browser.media.MediaPlayerHelper

/**
 * Lean, opt-in native Media3 SurfaceView player for direct non-DRM 4K HDR streams.
 * Designed for 2 GB RAM Android TV devices:
 * - Raw SurfaceView (zero-copy hardware decode, no TextureView GL overhead)
 * - Conservative DefaultLoadControl buffer caps
 * - Redacted URL/header logging only
 * - Minimal D-pad overlay with External Player fallback on error
 */
@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "VeyraPlayer"
        const val EXTRA_STREAM_URL = "stream_url"
        const val EXTRA_TITLE = "stream_title"
        const val EXTRA_REFERER = "stream_referer"
        const val EXTRA_USER_AGENT = "stream_user_agent"
        const val EXTRA_MIME_TYPE = "stream_mime_type"
        const val EXTRA_AUDIO_FALLBACK_URL = "audio_fallback_url"
        const val EXTRA_START_POSITION_MS = "start_position_ms"
        const val EXTRA_DURATION_MS = "duration_ms"
        const val EXTRA_FINAL_POSITION_MS = "final_position_ms"

        private const val OVERLAY_HIDE_DELAY_MS = 4000L
        private const val PROGRESS_UPDATE_MS = 500L
        private const val SEEK_STEP_MS = 10_000L
        private const val SEEK_DEBOUNCE_MS = 180L

        fun createIntent(
            context: Context,
            streamUrl: String,
            title: String? = null,
            referer: String? = null,
            userAgent: String? = null,
            mimeType: String? = null,
            audioFallbackUrl: String? = null,
            startPositionMs: Long = 0L,
            durationMs: Long = 0L
        ): Intent = Intent(context, PlayerActivity::class.java).apply {
            putExtra(EXTRA_STREAM_URL, streamUrl)
            if (!title.isNullOrBlank()) putExtra(EXTRA_TITLE, title)
            if (!referer.isNullOrBlank()) putExtra(EXTRA_REFERER, referer)
            if (!userAgent.isNullOrBlank()) putExtra(EXTRA_USER_AGENT, userAgent)
            if (!mimeType.isNullOrBlank()) putExtra(EXTRA_MIME_TYPE, mimeType)
            if (!audioFallbackUrl.isNullOrBlank()) putExtra(EXTRA_AUDIO_FALLBACK_URL, audioFallbackUrl)
            if (startPositionMs > 0L) putExtra(EXTRA_START_POSITION_MS, startPositionMs)
            if (durationMs > 0L) putExtra(EXTRA_DURATION_MS, durationMs)
        }
    }

    private lateinit var surfaceView: SurfaceView
    private lateinit var bufferingView: ProgressBar
    private lateinit var statusPill: TextView
    private lateinit var overlay: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var stateLabel: TextView
    private lateinit var timeLabel: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var trackPicker: LinearLayout
    private lateinit var trackSummary: TextView
    private lateinit var errorOverlay: LinearLayout
    private lateinit var errorMessage: TextView
    private lateinit var errorExternalBtn: Button
    private lateinit var errorCloseBtn: Button

    private var player: ExoPlayer? = null
    private var validatedUrl: String? = null
    private var mimeHint: String? = null
    private var lastSeekAtMs: Long = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val hideOverlayRunnable = Runnable {
        if (errorOverlay.visibility != View.VISIBLE && trackPicker.visibility != View.VISIBLE) {
            overlay.visibility = View.GONE
            statusPill.visibility = View.GONE
        }
    }
    private val progressUpdateRunnable = object : Runnable {
        override fun run() {
            updateProgressUi()
            if (player?.isPlaying == true || overlay.visibility == View.VISIBLE) {
                handler.postDelayed(this, PROGRESS_UPDATE_MS)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)

        surfaceView = findViewById(R.id.playerSurfaceView)
        bufferingView = findViewById(R.id.playerBuffering)
        statusPill = findViewById(R.id.playerStatusPill)
        overlay = findViewById(R.id.playerOverlay)
        titleView = findViewById(R.id.playerTitle)
        stateLabel = findViewById(R.id.playerStateLabel)
        timeLabel = findViewById(R.id.playerTimeLabel)
        progressBar = findViewById(R.id.playerProgressBar)
        trackPicker = findViewById(R.id.playerTrackPicker)
        trackSummary = findViewById(R.id.playerTrackSummary)
        errorOverlay = findViewById(R.id.playerErrorOverlay)
        errorMessage = findViewById(R.id.playerErrorMessage)
        errorExternalBtn = findViewById(R.id.playerErrorExternalBtn)
        errorCloseBtn = findViewById(R.id.playerErrorCloseBtn)

        val rawUrl = intent.getStringExtra(EXTRA_STREAM_URL)
        val safeUrl = MediaPlayerHelper.validateStreamUrl(rawUrl)
        if (safeUrl == null) {
            Log.w(TAG, "Rejected invalid stream URL scheme")
            showError("Unsupported or invalid stream URL.")
            errorExternalBtn.visibility = View.GONE
            return
        }
        validatedUrl = safeUrl
        mimeHint = intent.getStringExtra(EXTRA_MIME_TYPE)
            ?.takeIf { it.isNotBlank() }
            ?: MediaPlayerHelper.resolveMimeTypeHint(safeUrl)

        titleView.text = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }
            ?: MediaPlayerHelper.redactUrlForLog(safeUrl)

        errorExternalBtn.setOnClickListener {
            ExternalMediaLauncher.openInExternalPlayer(this, safeUrl, mimeHint)
            finish()
        }
        errorCloseBtn.setOnClickListener { finish() }

        initPlayer(safeUrl)
        showOverlayTemporarily()
    }

    private fun initPlayer(streamUrl: String) {
        val headers = HashMap<String, String>(3)
        intent.getStringExtra(EXTRA_REFERER)?.takeIf { it.isNotBlank() }?.let { ref ->
            headers["Referer"] = ref
            try {
                val u = URI(ref)
                val scheme = u.scheme
                val host = u.host
                if (!scheme.isNullOrBlank() && !host.isNullOrBlank()) {
                    val port = if (u.port > 0) ":${u.port}" else ""
                    headers["Origin"] = "$scheme://$host$port"
                }
            } catch (_: Throwable) {
                // ignore malformed referer
            }
        }
        try {
            val cookie = CookieManager.getInstance().getCookie(streamUrl)
            if (!cookie.isNullOrBlank()) {
                headers["Cookie"] = cookie
            }
        } catch (_: Throwable) {
            // CookieManager may be unavailable in rare environments
        }

        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(15_000)
            .apply {
                intent.getStringExtra(EXTRA_USER_AGENT)?.takeIf { it.isNotBlank() }?.let {
                    setUserAgent(it)
                }
                if (headers.isNotEmpty()) {
                    setDefaultRequestProperties(headers)
                }
            }

        // Conservative buffers for 2 GB RAM TVs so 4K segments don't spike heap
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 30_000,
                /* bufferForPlaybackMs = */ 2_000,
                /* bufferForPlaybackAfterRebufferMs = */ 4_000
            )
            .setTargetBufferBytes(24 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        // Prefer platform hardware decoders; no software extension bloat
        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            .setEnableDecoderFallback(true)

        val exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setLoadControl(loadControl)
            .build()

        exoPlayer.setVideoSurfaceView(surfaceView)
        exoPlayer.addListener(playerListener)

        val mediaItemBuilder = MediaItem.Builder().setUri(streamUrl)
        mimeHint?.let { mediaItemBuilder.setMimeType(it) }
        val mediaItem = mediaItemBuilder.build()

        val audioFallback = MediaPlayerHelper.validateStreamUrl(
            intent.getStringExtra(EXTRA_AUDIO_FALLBACK_URL)
        )
        val isHls = mimeHint == "application/vnd.apple.mpegurl" || mimeHint == "application/x-mpegURL"

        val mediaSource = when {
            isHls && audioFallback != null -> {
                val videoSource = HlsMediaSource.Factory(httpFactory).createMediaSource(mediaItem)
                val audioItem = MediaItem.Builder()
                    .setUri(audioFallback)
                    .setMimeType("application/vnd.apple.mpegurl")
                    .build()
                val audioSource = HlsMediaSource.Factory(httpFactory).createMediaSource(audioItem)
                Log.i(TAG, "Using MergingMediaSource (video+audio): ${MediaPlayerHelper.redactUrlForLog(audioFallback)}")
                MergingMediaSource(videoSource, audioSource)
            }
            isHls -> {
                Log.i(TAG, "Using HlsMediaSource (master/single)")
                HlsMediaSource.Factory(httpFactory).createMediaSource(mediaItem)
            }
            mimeHint == "application/dash+xml" ->
                DashMediaSource.Factory(httpFactory).createMediaSource(mediaItem)
            else ->
                DefaultMediaSourceFactory(httpFactory).createMediaSource(mediaItem)
        }

        val startPos = MediaPlayerHelper.clampStartPositionMs(
            intent.getLongExtra(EXTRA_START_POSITION_MS, 0L),
            intent.getLongExtra(EXTRA_DURATION_MS, 0L)
        )
        Log.i(
            TAG,
            "Starting playback: ${MediaPlayerHelper.redactUrlForLog(streamUrl)} mime=${mimeHint ?: "auto"} startMs=$startPos"
        )
        exoPlayer.setMediaSource(mediaSource)
        if (startPos > 0L) exoPlayer.seekTo(startPos)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
        player = exoPlayer
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            bufferingView.visibility = if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            stateLabel.text = when (playbackState) {
                Player.STATE_BUFFERING -> "BUFFERING"
                Player.STATE_ENDED -> "ENDED"
                Player.STATE_READY -> if (player?.isPlaying == true) "PLAYING" else "PAUSED"
                else -> "IDLE"
            }
            if (playbackState == Player.STATE_READY) {
                updateStatusPill(player?.currentTracks)
                handler.removeCallbacks(progressUpdateRunnable)
                handler.post(progressUpdateRunnable)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            stateLabel.text = if (isPlaying) "PLAYING" else "PAUSED"
            if (isPlaying) {
                handler.removeCallbacks(progressUpdateRunnable)
                handler.post(progressUpdateRunnable)
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            updateStatusPill(tracks)
            if (trackPicker.visibility == View.VISIBLE) {
                trackSummary.text = buildTrackSummary(tracks)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val cause = error.cause
            val httpCode = (cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            val redacted = MediaPlayerHelper.redactUrlForLog(validatedUrl)
            if (httpCode != null) {
                Log.e(TAG, "Playback error code=${error.errorCodeName} http=$httpCode url=$redacted")
                bufferingView.visibility = View.GONE
                val msg = MediaPlayerHelper.formatHttpStatusError(httpCode)
                showError("Could not play stream ($msg).\nTry opening in an external player.")
                return
            }
            Log.e(TAG, "Playback error code=${error.errorCodeName} url=$redacted")
            bufferingView.visibility = View.GONE
            val detail = error.message?.take(120) ?: error.errorCodeName
            showError("Could not play stream ($detail).\nTry opening in an external player.")
        }
    }

    private fun updateStatusPill(tracks: Tracks?) {
        if (tracks == null) return
        var vFormat: Format? = null
        var aFormat: Format? = null
        for (group in tracks.groups) {
            if (!group.isSelected) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSelected(i)) continue
                val f = group.getTrackFormat(i)
                if (group.type == C.TRACK_TYPE_VIDEO && vFormat == null) vFormat = f
                if (group.type == C.TRACK_TYPE_AUDIO && aFormat == null) aFormat = f
            }
        }
        val colorInfo = vFormat?.colorInfo
        val isHdr = colorInfo != null &&
            (colorInfo.colorTransfer == C.COLOR_TRANSFER_ST2084 ||
                colorInfo.colorTransfer == C.COLOR_TRANSFER_HLG)
        val isDv = vFormat?.sampleMimeType?.contains("dolby-vision", ignoreCase = true) == true ||
            vFormat?.codecs?.startsWith("dv", ignoreCase = true) == true

        statusPill.text = MediaPlayerHelper.formatStatusPill(
            width = vFormat?.width ?: 0,
            height = vFormat?.height ?: 0,
            videoMime = vFormat?.sampleMimeType,
            videoCodecs = vFormat?.codecs,
            audioMime = aFormat?.sampleMimeType,
            audioChannels = aFormat?.channelCount ?: 0,
            isHdr = isHdr,
            isDolbyVision = isDv
        )
    }

    private fun buildTrackSummary(tracks: Tracks?): String {
        if (tracks == null) return "No track info available."
        val videos = ArrayList<String>()
        val audios = ArrayList<String>()
        for (group in tracks.groups) {
            for (i in 0 until group.length) {
                val f = group.getTrackFormat(i)
                val mark = if (group.isTrackSelected(i)) "● " else "○ "
                when (group.type) {
                    C.TRACK_TYPE_VIDEO -> {
                        val res = MediaPlayerHelper.formatResolutionLabel(f.width, f.height)
                        val codec = MediaPlayerHelper.formatVideoCodecLabel(f.sampleMimeType, f.codecs)
                        videos.add("$mark${res.ifEmpty { "?" }} ${codec.ifEmpty { "" }}".trim())
                    }
                    C.TRACK_TYPE_AUDIO -> {
                        val codec = MediaPlayerHelper.formatAudioCodecLabel(f.sampleMimeType, f.channelCount)
                        val lang = f.language?.uppercase() ?: "UND"
                        audios.add("$mark${codec.ifEmpty { "Audio" }} ($lang)")
                    }
                }
            }
        }
        val sb = StringBuilder()
        sb.append("Video:\n")
        if (videos.isEmpty()) sb.append("  None\n") else videos.take(6).forEach { sb.append("  $it\n") }
        sb.append("\nAudio:\n")
        if (audios.isEmpty()) sb.append("  None\n") else audios.take(6).forEach { sb.append("  $it\n") }
        return sb.toString().trimEnd()
    }

    private fun updateProgressUi() {
        val p = player ?: return
        val pos = p.currentPosition.coerceAtLeast(0L)
        val dur = p.duration.coerceAtLeast(0L)
        timeLabel.text = if (dur > 0L) {
            "${MediaPlayerHelper.formatTimeMs(pos)} / ${MediaPlayerHelper.formatTimeMs(dur)}"
        } else {
            MediaPlayerHelper.formatTimeMs(pos)
        }
        progressBar.progress = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
    }

    private fun showOverlayTemporarily() {
        overlay.visibility = View.VISIBLE
        statusPill.visibility = View.VISIBLE
        updateProgressUi()
        handler.removeCallbacks(hideOverlayRunnable)
        handler.postDelayed(hideOverlayRunnable, OVERLAY_HIDE_DELAY_MS)
        handler.removeCallbacks(progressUpdateRunnable)
        handler.post(progressUpdateRunnable)
    }

    private fun showError(msg: String) {
        errorMessage.text = msg
        errorOverlay.visibility = View.VISIBLE
        overlay.visibility = View.GONE
        trackPicker.visibility = View.GONE
        errorExternalBtn.requestFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    when {
                        trackPicker.visibility == View.VISIBLE -> {
                            trackPicker.visibility = View.GONE
                            showOverlayTemporarily()
                            return true
                        }
                        overlay.visibility == View.VISIBLE && errorOverlay.visibility != View.VISIBLE -> {
                            overlay.visibility = View.GONE
                            statusPill.visibility = View.GONE
                            return true
                        }
                    }
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (errorOverlay.visibility != View.VISIBLE && trackPicker.visibility != View.VISIBLE) {
                        val p = player
                        if (p != null) {
                            if (p.isPlaying) p.pause() else p.play()
                            showOverlayTemporarily()
                            return true
                        }
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (errorOverlay.visibility != View.VISIBLE && trackPicker.visibility != View.VISIBLE) {
                        val now = System.currentTimeMillis()
                        if (now - lastSeekAtMs >= SEEK_DEBOUNCE_MS) {
                            lastSeekAtMs = now
                            val p = player
                            if (p != null && p.isCurrentMediaItemSeekable) {
                                val delta = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) SEEK_STEP_MS else -SEEK_STEP_MS
                                val target = (p.currentPosition + delta).coerceIn(0L, p.duration.coerceAtLeast(0L))
                                p.seekTo(target)
                            }
                        }
                        showOverlayTemporarily()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (errorOverlay.visibility != View.VISIBLE) {
                        if (trackPicker.visibility == View.VISIBLE) {
                            trackPicker.visibility = View.GONE
                            showOverlayTemporarily()
                        } else if (overlay.visibility != View.VISIBLE) {
                            showOverlayTemporarily()
                        } else {
                            trackSummary.text = buildTrackSummary(player?.currentTracks)
                            trackPicker.visibility = View.VISIBLE
                            handler.removeCallbacks(hideOverlayRunnable)
                        }
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun finish() {
        val p = player
        if (p != null) {
            val data = Intent().apply {
                putExtra(EXTRA_FINAL_POSITION_MS, p.currentPosition.coerceAtLeast(0L))
                putExtra(EXTRA_DURATION_MS, p.duration.coerceAtLeast(0L))
            }
            setResult(RESULT_OK, data)
        }
        super.finish()
    }

    override fun onPause() {
        super.onPause()
        player?.pause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player?.let {
            it.removeListener(playerListener)
            it.release()
        }
        player = null
        super.onDestroy()
    }
}

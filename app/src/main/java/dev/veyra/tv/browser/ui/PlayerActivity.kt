package dev.veyra.tv.browser.ui

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.webkit.CookieManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import dev.veyra.tv.browser.R
import dev.veyra.tv.browser.media.ExternalMediaLauncher
import dev.veyra.tv.browser.media.MediaCapabilityProbe
import dev.veyra.tv.browser.media.MediaPlayerHelper
import dev.veyra.tv.browser.navigation.UrlHandler
import dev.veyra.tv.browser.storage.BrowserPreferences
import java.net.URI

/**
 * Lean, opt-in native Media3 SurfaceView player ("Pro OSD") for direct non-DRM 4K HDR streams.
 * Designed for 2 GB RAM Android TV devices:
 * - Raw SurfaceView (zero-copy hardware decode, no media3-ui or Compose bloat)
 * - Conservative DefaultLoadControl buffer caps
 * - Lightweight platform MediaSession for TV remote media keys
 * - Redacted URL/header logging only
 * - Periodic Continue Watching persistence + External Player fallback
 */
@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    companion object {
        @Volatile
        var activeInstance: java.lang.ref.WeakReference<PlayerActivity>? = null
        private const val TAG = "VeyraPlayer"
        const val EXTRA_STREAM_URL = "stream_url"
        const val EXTRA_PAGE_URL = "page_url"
        const val EXTRA_TITLE = "stream_title"
        const val EXTRA_REFERER = "stream_referer"
        const val EXTRA_USER_AGENT = "stream_user_agent"
        const val EXTRA_MIME_TYPE = "stream_mime_type"
        const val EXTRA_AUDIO_FALLBACK_URL = "audio_fallback_url"
        const val EXTRA_SUBTITLE_URLS = "subtitle_urls"
        const val EXTRA_START_POSITION_MS = "start_position_ms"
        const val EXTRA_DURATION_MS = "duration_ms"
        const val EXTRA_FINAL_POSITION_MS = "final_position_ms"

        private const val HANDOFF_SETTLE_DELAY_MS = 500L
        private const val HANDOFF_SETTLE_DELAY_MP4_MS = 750L
        private const val OVERLAY_HIDE_DELAY_MS = 6000L
        private const val PROGRESS_UPDATE_MS = 500L
        private const val CW_SAVE_INTERVAL_MS = 10_000L
        private const val SEEK_STEP_MS = 10_000L
        private const val SEEK_STEP_ACCEL_MS = 30_000L
        private const val SEEK_DEBOUNCE_MS = 160L

        fun createIntent(
            context: Context,
            streamUrl: String,
            title: String? = null,
            referer: String? = null,
            userAgent: String? = null,
            mimeType: String? = null,
            audioFallbackUrl: String? = null,
            subtitleUrls: List<String> = emptyList(),
            pageUrl: String? = null,
            startPositionMs: Long = 0L,
            durationMs: Long = 0L
        ): Intent = Intent(context, PlayerActivity::class.java).apply {
            putExtra(EXTRA_STREAM_URL, streamUrl)
            if (!pageUrl.isNullOrBlank()) putExtra(EXTRA_PAGE_URL, pageUrl)
            if (!title.isNullOrBlank()) putExtra(EXTRA_TITLE, title)
            if (!referer.isNullOrBlank()) putExtra(EXTRA_REFERER, referer)
            if (!userAgent.isNullOrBlank()) putExtra(EXTRA_USER_AGENT, userAgent)
            if (!mimeType.isNullOrBlank()) putExtra(EXTRA_MIME_TYPE, mimeType)
            if (!audioFallbackUrl.isNullOrBlank()) putExtra(EXTRA_AUDIO_FALLBACK_URL, audioFallbackUrl)
            if (subtitleUrls.isNotEmpty()) putStringArrayListExtra(EXTRA_SUBTITLE_URLS, ArrayList(subtitleUrls))
            if (startPositionMs > 0L) putExtra(EXTRA_START_POSITION_MS, startPositionMs)
            if (durationMs > 0L) putExtra(EXTRA_DURATION_MS, durationMs)
        }
    }

    private enum class PickerMode { NONE, QUALITY, AUDIO, SUBTITLES, SPEED, ASPECT }

    private lateinit var playerRoot: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var subtitleText: TextView
    private lateinit var bufferingView: ProgressBar
    private lateinit var topScrim: LinearLayout
    private lateinit var metaChips: LinearLayout
    private lateinit var overlay: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var stateLabel: TextView
    private lateinit var seekBarRow: LinearLayout
    private lateinit var seekBar: SeekBar
    private lateinit var timeLabel: TextView
    private lateinit var remainingLabel: TextView
    private lateinit var btnPlayPause: ImageButton
    private lateinit var btnRewind: ImageButton
    private lateinit var btnForward: ImageButton
    private lateinit var btnSubtitles: ImageButton
    private lateinit var btnQuality: ImageButton
    private lateinit var btnAudio: ImageButton
    private lateinit var btnSpeed: ImageButton
    private lateinit var btnAspect: ImageButton
    private lateinit var labelSubtitles: TextView
    private lateinit var labelQuality: TextView
    private lateinit var labelAudio: TextView
    private lateinit var labelSpeed: TextView
    private lateinit var labelAspect: TextView
    private lateinit var trackPicker: LinearLayout
    private lateinit var trackPickerTitle: TextView
    private lateinit var trackList: LinearLayout
    private lateinit var errorOverlay: LinearLayout
    private lateinit var errorMessage: TextView
    private lateinit var errorRetryBtn: Button
    private lateinit var errorCloseBtn: Button
    private val focusInterpolator = DecelerateInterpolator(1.6f)

    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var validatedUrl: String? = null
    private var pageUrlForCw: String? = null
    private var displayTitle: String = ""
    private var mimeHint: String? = null
    private var lastSeekAtMs: Long = 0L
    private var isPrepared: Boolean = false
    private var currentSpeed: Float = 1.0f
    private var isScrubbing: Boolean = false
    private var pickerMode: PickerMode = PickerMode.NONE
    private var lastAppliedFrameRate: Float = 0f
    private var lastCwSavedAtMs: Long = 0L
    private var resultSet: Boolean = false
    private var aspectMode: MediaPlayerHelper.AspectMode = MediaPlayerHelper.AspectMode.FIT
    private var currentVideoWidth: Int = 0
    private var currentVideoHeight: Int = 0
    private var currentPixelRatio: Float = 1f
    private var lastSurfaceW: Int = 0
    private var lastSurfaceH: Int = 0
    private var effectiveRefererHost: String = "none"
    private var lastRateLimitRetryAfterMs: Long = -1L
    private var heroFrameCaptured: Boolean = false
    private var userManualQualityOverride: Boolean = false
    private var decoderRecoveryAttempted: Boolean = false
    private var preferSaferAutoTrack: Boolean = false
    private val excludedAutoFamilies = HashSet<MediaPlayerHelper.VideoFamilyKey>()
    private var currentAutoOverride: MediaPlayerHelper.AutoVideoSelection? = null
    private var lastKnownPositionMs: Long = 0L
    private var cursorView: android.widget.ImageView? = null
    private var pointerX: Float = -1f
    private var pointerY: Float = -1f

    private val handler = Handler(Looper.getMainLooper())
    private var pendingPrepareRunnable: Runnable? = null
    private val hideOverlayRunnable = Runnable {
        if (errorOverlay.visibility != View.VISIBLE && trackPicker.visibility != View.VISIBLE) {
            overlay.visibility = View.GONE
            topScrim.visibility = View.GONE
        }
        cursorView?.visibility = View.GONE
    }
    private val progressUpdateRunnable = object : Runnable {
        override fun run() {
            if (overlay.visibility == View.VISIBLE) {
                updateProgressUi()
            }
            maybeSaveContinueWatching(force = false)
            if (player?.isPlaying == true || overlay.visibility == View.VISIBLE) {
                handler.postDelayed(this, if (overlay.visibility == View.VISIBLE) PROGRESS_UPDATE_MS else 2000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)

        bindViews()

        val rawUrl = intent.getStringExtra(EXTRA_STREAM_URL)
        val safeUrl = MediaPlayerHelper.validateStreamUrl(rawUrl)
        if (safeUrl == null) {
            Log.w(TAG, "Rejected invalid stream URL scheme")
            showError("Unsupported or invalid stream URL.")
            return
        }
        validatedUrl = safeUrl
        pageUrlForCw = intent.getStringExtra(EXTRA_PAGE_URL)?.takeIf { it.isNotBlank() }
            ?: intent.getStringExtra(EXTRA_REFERER)?.takeIf { it.isNotBlank() }
            ?: safeUrl
        mimeHint = intent.getStringExtra(EXTRA_MIME_TYPE)
            ?.takeIf { it.isNotBlank() }
            ?: MediaPlayerHelper.resolveMimeTypeHint(safeUrl)

        displayTitle = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }
            ?: MediaPlayerHelper.redactUrlForLog(safeUrl)
        titleView.text = displayTitle

        setupButtons(safeUrl)
        initMediaSession()
        initPlayer(safeUrl)
        showOverlayTemporarily()
    }

    private fun bindViews() {
        playerRoot = findViewById(R.id.playerRoot)
        surfaceView = findViewById(R.id.playerSurfaceView)
        subtitleText = findViewById(R.id.playerSubtitleText)
        bufferingView = findViewById(R.id.playerBuffering)
        topScrim = findViewById(R.id.playerTopScrim)
        metaChips = findViewById(R.id.playerMetaChips)
        overlay = findViewById(R.id.playerOverlay)
        titleView = findViewById(R.id.playerTitle)
        stateLabel = findViewById(R.id.playerStateLabel)
        seekBarRow = findViewById(R.id.playerSeekBarRow)
        seekBar = findViewById(R.id.playerSeekBar)
        timeLabel = findViewById(R.id.playerTimeLabel)
        remainingLabel = findViewById(R.id.playerRemainingLabel)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnRewind = findViewById(R.id.btnRewind)
        btnForward = findViewById(R.id.btnForward)
        btnSubtitles = findViewById(R.id.btnSubtitles)
        btnQuality = findViewById(R.id.btnQuality)
        btnAudio = findViewById(R.id.btnAudio)
        btnSpeed = findViewById(R.id.btnSpeed)
        btnAspect = findViewById(R.id.btnAspect)
        labelSubtitles = findViewById(R.id.labelSubtitles)
        labelQuality = findViewById(R.id.labelQuality)
        labelAudio = findViewById(R.id.labelAudio)
        labelSpeed = findViewById(R.id.labelSpeed)
        labelAspect = findViewById(R.id.labelAspect)
        trackPicker = findViewById(R.id.playerTrackPicker)
        trackPickerTitle = findViewById(R.id.playerTrackPickerTitle)
        trackList = findViewById(R.id.playerTrackList)
        errorOverlay = findViewById(R.id.playerErrorOverlay)
        errorMessage = findViewById(R.id.playerErrorMessage)
        errorRetryBtn = findViewById(R.id.playerErrorRetryBtn)
        errorCloseBtn = findViewById(R.id.playerErrorCloseBtn)

        playerRoot.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applySurfaceAspectSize()
        }

        val sizePx = (28f * resources.displayMetrics.density).toInt()
        cursorView = android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_tv_pointer)
            scaleType = android.widget.ImageView.ScaleType.FIT_START
            visibility = View.GONE
            isFocusable = false
            isClickable = false
            translationZ = 40f
        }.also { iv ->
            playerRoot.addView(iv, FrameLayout.LayoutParams(sizePx, sizePx))
        }
    }

    private fun attachFocusAnimation(view: View, focusScale: Float = 1.08f, label: TextView? = null) {
        view.setOnFocusChangeListener { v, hasFocus ->
            v.animate()
                .scaleX(if (hasFocus) focusScale else 1.0f)
                .scaleY(if (hasFocus) focusScale else 1.0f)
                .translationZ(if (hasFocus) 8f else 0f)
                .setDuration(120L)
                .setInterpolator(focusInterpolator)
                .start()
            label?.animate()
                ?.alpha(if (hasFocus) 1.0f else 0.75f)
                ?.setDuration(120L)
                ?.start()
        }
    }

    private fun setupButtons(safeUrl: String) {
        listOf(btnPlayPause, btnRewind, btnForward).forEach {
            attachFocusAnimation(it, focusScale = 1.12f)
        }
        attachFocusAnimation(btnSubtitles, focusScale = 1.08f, label = labelSubtitles)
        attachFocusAnimation(btnQuality, focusScale = 1.08f, label = labelQuality)
        attachFocusAnimation(btnAudio, focusScale = 1.08f, label = labelAudio)
        attachFocusAnimation(btnSpeed, focusScale = 1.08f, label = labelSpeed)
        attachFocusAnimation(btnAspect, focusScale = 1.08f, label = labelAspect)
        listOf(errorRetryBtn, errorCloseBtn).forEach {
            attachFocusAnimation(it, focusScale = 1.06f)
        }

        seekBar.setOnFocusChangeListener { _, hasFocus ->
            seekBarRow.isSelected = hasFocus
            seekBarRow.animate()
                .scaleX(if (hasFocus) 1.01f else 1.0f)
                .scaleY(if (hasFocus) 1.04f else 1.0f)
                .setDuration(100L)
                .start()
        }

        btnPlayPause.setOnClickListener {
            togglePlayPause()
            showOverlayTemporarily()
        }
        btnRewind.setOnClickListener {
            seekBy(-SEEK_STEP_MS)
            showOverlayTemporarily()
        }
        btnForward.setOnClickListener {
            seekBy(SEEK_STEP_MS)
            showOverlayTemporarily()
        }
        btnSubtitles.setOnClickListener {
            openPicker(PickerMode.SUBTITLES)
        }
        btnQuality.setOnClickListener {
            openPicker(PickerMode.QUALITY)
        }
        btnAudio.setOnClickListener {
            openPicker(PickerMode.AUDIO)
        }
        btnSpeed.setOnClickListener {
            openPicker(PickerMode.SPEED)
        }
        btnAspect.setOnClickListener {
            openPicker(PickerMode.ASPECT)
        }
        errorRetryBtn.setOnClickListener {
            lastRateLimitRetryAfterMs = -1L
            isScrubbing = false
            errorOverlay.visibility = View.GONE
            val resumePos = (player?.currentPosition?.takeIf { it > 0L } ?: lastKnownPositionMs).coerceAtLeast(0L)
            recreatePlayerAtPosition(resumePos)
            showOverlayTemporarily()
        }
        errorCloseBtn.setOnClickListener { finish() }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val dur = player?.duration?.coerceAtLeast(0L) ?: 0L
                if (dur > 0L) {
                    val target = (dur * progress) / 1000L
                    timeLabel.text = "${MediaPlayerHelper.formatTimeMs(target)} / ${MediaPlayerHelper.formatTimeMs(dur)}"
                    remainingLabel.text = "-${MediaPlayerHelper.formatTimeMs((dur - target).coerceAtLeast(0L))}"
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                isScrubbing = true
                handler.removeCallbacks(hideOverlayRunnable)
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                isScrubbing = false
                val p = player
                val dur = p?.duration?.coerceAtLeast(0L) ?: 0L
                if (p != null && dur > 0L && sb != null && p.isCurrentMediaItemSeekable) {
                    p.seekTo((dur * sb.progress) / 1000L)
                }
                showOverlayTemporarily()
            }
        })
    }

    private fun initMediaSession() {
        try {
            val session = MediaSession(this, "VeyraPlayerSession")
            session.setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    player?.play()
                    showOverlayTemporarily()
                }

                override fun onPause() {
                    player?.pause()
                    showOverlayTemporarily()
                }

                override fun onFastForward() {
                    seekBy(SEEK_STEP_MS)
                    showOverlayTemporarily()
                }

                override fun onRewind() {
                    seekBy(-SEEK_STEP_MS)
                    showOverlayTemporarily()
                }

                override fun onSeekTo(pos: Long) {
                    player?.seekTo(pos.coerceAtLeast(0L))
                    showOverlayTemporarily()
                }
            })
            session.isActive = true
            mediaSession = session
        } catch (_: Throwable) {
            mediaSession = null
        }
    }

    private fun updateMediaSessionState() {
        val session = mediaSession ?: return
        val p = player ?: return
        val state = when (p.playbackState) {
            Player.STATE_BUFFERING -> PlaybackState.STATE_BUFFERING
            Player.STATE_ENDED -> PlaybackState.STATE_STOPPED
            Player.STATE_READY -> if (p.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_NONE
        }
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_FAST_FORWARD or
            PlaybackState.ACTION_REWIND or
            PlaybackState.ACTION_SEEK_TO
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(state, p.currentPosition.coerceAtLeast(0L), currentSpeed)
                .build()
        )
    }

    private fun initPlayer(streamUrl: String, startPositionOverrideMs: Long = -1L) {
        val captured = ExternalMediaLauncher.getCapturedHeaders(streamUrl)
        val headers = HashMap<String, String>(6)
        val effectiveReferer = captured?.referer?.takeIf { it.isNotBlank() }
            ?: intent.getStringExtra(EXTRA_REFERER)?.takeIf { it.isNotBlank() }
        effectiveRefererHost = ExternalMediaLauncher.extractRefererHost(effectiveReferer)
        if (!effectiveReferer.isNullOrBlank()) {
            headers["Referer"] = effectiveReferer
        }
        val effectiveOrigin = captured?.origin?.takeIf { it.isNotBlank() }
            ?: effectiveReferer?.let { ref ->
                try {
                    val u = URI(ref)
                    val scheme = u.scheme
                    val host = u.host
                    if (!scheme.isNullOrBlank() && !host.isNullOrBlank()) {
                        val port = if (u.port > 0) ":${u.port}" else ""
                        "$scheme://$host$port"
                    } else null
                } catch (_: Throwable) {
                    null
                }
            }
        if (!effectiveOrigin.isNullOrBlank()) {
            headers["Origin"] = effectiveOrigin
        }
        captured?.acceptLanguage?.takeIf { it.isNotBlank() }?.let {
            headers["Accept-Language"] = it
        }
        headers["Accept"] = "*/*"
        headers["Accept-Encoding"] = "identity"
        try {
            val cookie = CookieManager.getInstance().getCookie(streamUrl)
            if (!cookie.isNullOrBlank()) {
                headers["Cookie"] = cookie
            }
        } catch (_: Throwable) {
            // CookieManager may be unavailable in rare environments
        }

        val effectiveUserAgent = captured?.userAgent?.takeIf { it.isNotBlank() }
            ?: intent.getStringExtra(EXTRA_USER_AGENT)?.takeIf { it.isNotBlank() }
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(15_000)
            .apply {
                effectiveUserAgent?.let { setUserAgent(it) }
                if (headers.isNotEmpty()) {
                    setDefaultRequestProperties(headers)
                }
            }

        // Scale buffer budget based on live free RAM so 4K doesn't starve on 24 MB while staying safe on tight TVs
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val memInfo = android.app.ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val availMb = memInfo.availMem / (1024 * 1024)
        val highRamHeadroom = availMb >= 250L
        val targetBufferMb = if (highRamHeadroom) 48 else 24
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ if (highRamHeadroom) 20_000 else 15_000,
                /* maxBufferMs = */ if (highRamHeadroom) 45_000 else 30_000,
                /* bufferForPlaybackMs = */ 2_000,
                /* bufferForPlaybackAfterRebufferMs = */ 4_000
            )
            .setTargetBufferBytes(targetBufferMb * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        Log.i(TAG, "LoadControl budget=${targetBufferMb}MB availMb=$availMb")

        // Prefer platform hardware decoders; no software extension bloat
        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            .setEnableDecoderFallback(true)

        val trackSelector = DefaultTrackSelector(
            this,
            AdaptiveTrackSelection.Factory(
                /* minDurationForQualityIncreaseMs = */ 6_000,
                /* maxDurationForQualityDecreaseMs = */ 25_000,
                /* minDurationToRetainAfterDiscardMs = */ 25_000,
                /* bandwidthFraction = */ 0.85f
            )
        )
        val exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            .build()

        exoPlayer.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        exoPlayer.setVideoSurfaceView(surfaceView)
        exoPlayer.addListener(playerListener)

        val subtitleConfigs = buildSubtitleConfigurations()
        val mediaItemBuilder = MediaItem.Builder().setUri(streamUrl)
        mimeHint?.let { mediaItemBuilder.setMimeType(it) }
        if (subtitleConfigs.isNotEmpty()) {
            mediaItemBuilder.setSubtitleConfigurations(subtitleConfigs)
        }
        val mediaItem = mediaItemBuilder.build()

        val audioFallback = MediaPlayerHelper.validateStreamUrl(
            intent.getStringExtra(EXTRA_AUDIO_FALLBACK_URL)
        )
        val isHls = mimeHint == "application/vnd.apple.mpegurl" || mimeHint == "application/x-mpegURL"

        val errorPolicy = RateLimitLoadErrorHandlingPolicy()
        val hlsFactory = HlsMediaSource.Factory(httpFactory).setLoadErrorHandlingPolicy(errorPolicy)
        val baseSources = ArrayList<MediaSource>(2 + subtitleConfigs.size)
        when {
            isHls && audioFallback != null -> {
                val audioItem = MediaItem.Builder()
                    .setUri(audioFallback)
                    .setMimeType("application/vnd.apple.mpegurl")
                    .build()
                Log.i(TAG, "Using MergingMediaSource (video+audio): host=${UrlHandler.extractHostForLog(audioFallback)}")
                baseSources.add(hlsFactory.createMediaSource(mediaItem))
                baseSources.add(hlsFactory.createMediaSource(audioItem))
            }
            isHls -> {
                Log.i(TAG, "Using HlsMediaSource (master/single)")
                baseSources.add(hlsFactory.createMediaSource(mediaItem))
            }
            mimeHint == "application/dash+xml" ->
                baseSources.add(
                    DashMediaSource.Factory(httpFactory)
                        .setLoadErrorHandlingPolicy(errorPolicy)
                        .createMediaSource(mediaItem)
                )
            else ->
                baseSources.add(
                    DefaultMediaSourceFactory(httpFactory)
                        .setLoadErrorHandlingPolicy(errorPolicy)
                        .createMediaSource(mediaItem)
                )
        }
        // Explicitly merge at most 1 side-loaded SubtitleConfiguration track at launch to avoid extra startup requests.
        if ((isHls || mimeHint == "application/dash+xml") && subtitleConfigs.isNotEmpty()) {
            val subFactory = SingleSampleMediaSource.Factory(httpFactory)
                .setLoadErrorHandlingPolicy(errorPolicy)
            baseSources.add(subFactory.createMediaSource(subtitleConfigs[0], C.TIME_UNSET))
        }
        val mediaSource: MediaSource = if (baseSources.size == 1) {
            baseSources[0]
        } else {
            MergingMediaSource(*baseSources.toTypedArray())
        }

        val startPos = if (startPositionOverrideMs >= 0L) {
            startPositionOverrideMs
        } else {
            MediaPlayerHelper.clampStartPositionMs(
                intent.getLongExtra(EXTRA_START_POSITION_MS, 0L),
                intent.getLongExtra(EXTRA_DURATION_MS, 0L)
            )
        }
        lastKnownPositionMs = startPos
        val settleDelayMs = if (mimeHint == "video/mp4") HANDOFF_SETTLE_DELAY_MP4_MS else HANDOFF_SETTLE_DELAY_MS
        Log.i(
            TAG,
            "Starting playback (settle=${settleDelayMs}ms refererHost=$effectiveRefererHost mime=${mimeHint ?: "auto"} subs=${subtitleConfigs.size} startMs=$startPos)"
        )
        exoPlayer.setMediaSource(mediaSource)
        if (startPos > 0L) exoPlayer.seekTo(startPos)
        exoPlayer.playWhenReady = true
        // Non-blocking settle delay so WebView's prior sockets close cleanly before ExoPlayer connects.
        val prepareRunnable = Runnable {
            pendingPrepareRunnable = null
            if (!isFinishing && !isDestroyed && player === exoPlayer && !isPrepared) {
                isPrepared = true
                exoPlayer.prepare()
            }
        }
        pendingPrepareRunnable = prepareRunnable
        handler.postDelayed(prepareRunnable, settleDelayMs)
        player = exoPlayer
    }

    private fun buildSubtitleConfigurations(): List<MediaItem.SubtitleConfiguration> {
        val rawUrls = intent.getStringArrayListExtra(EXTRA_SUBTITLE_URLS) ?: return emptyList()
        for (url in rawUrls) {
            val safe = MediaPlayerHelper.validateStreamUrl(url) ?: continue
            val mime = ExternalMediaLauncher.resolveSubtitleMimeType(safe) ?: continue
            return listOf(
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(safe))
                    .setMimeType(mime)
                    .setLabel("Subtitle 1")
                    .setSelectionFlags(0)
                    .build()
            )
        }
        return emptyList()
    }

    private inner class RateLimitLoadErrorHandlingPolicy :
        DefaultLoadErrorHandlingPolicy(MediaPlayerHelper.MAX_RATE_LIMIT_RETRIES) {

        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val httpEx = loadErrorInfo.exception as? HttpDataSource.InvalidResponseCodeException
                ?: return super.getRetryDelayMsFor(loadErrorInfo)
            val isRateLimited = httpEx.responseCode == 429 ||
                (httpEx.responseCode == 503 && MediaPlayerHelper.parseRetryAfterMs(httpEx.headerFields) >= 0L)
            if (!isRateLimited) return super.getRetryDelayMsFor(loadErrorInfo)

            val retryAfterMs = MediaPlayerHelper.parseRetryAfterMs(httpEx.headerFields)
            lastRateLimitRetryAfterMs = retryAfterMs
            val jitterMs = (System.nanoTime() and 0x1FFL).coerceAtMost(400L)
            val delayMs = MediaPlayerHelper.computeRateLimitBackoffMs(
                errorCount = loadErrorInfo.errorCount,
                retryAfterMs = retryAfterMs,
                jitterMs = jitterMs
            )
            val retryAfterLabel = if (retryAfterMs >= 0L) retryAfterMs.toString() else "none"
            if (delayMs < 0L) {
                Log.w(
                    TAG,
                    "HTTP ${httpEx.responseCode} fail-fast after attempt #${loadErrorInfo.errorCount} retryAfterMs=$retryAfterLabel refererHost=$effectiveRefererHost"
                )
                return C.TIME_UNSET
            }
            Log.i(
                TAG,
                "HTTP ${httpEx.responseCode} retry #${loadErrorInfo.errorCount} in ${delayMs}ms retryAfterMs=$retryAfterLabel refererHost=$effectiveRefererHost"
            )
            runOnUiThread {
                stateLabel.text = "RETRYING (${(delayMs + 999L) / 1000L}s)"
            }
            return delayMs
        }

        override fun getFallbackSelectionFor(
            fallbackOptions: LoadErrorHandlingPolicy.FallbackOptions,
            loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo
        ): LoadErrorHandlingPolicy.FallbackSelection? {
            val httpEx = loadErrorInfo.exception as? HttpDataSource.InvalidResponseCodeException
            if (httpEx != null && httpEx.responseCode == 429) {
                // Do not hop tracks on 429; that fires extra playlist/segment requests against the same limit.
                return null
            }
            return super.getFallbackSelectionFor(fallbackOptions, loadErrorInfo)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            bufferingView.visibility = if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            val playing = player?.isPlaying == true
            stateLabel.text = when (playbackState) {
                Player.STATE_BUFFERING -> "BUFFERING"
                Player.STATE_ENDED -> "ENDED"
                Player.STATE_READY -> if (playing) "PLAYING" else "PAUSED"
                else -> "IDLE"
            }
            btnPlayPause.setImageResource(if (playing) R.drawable.ic_player_pause else R.drawable.ic_player_play)
            if (playbackState == Player.STATE_READY) {
                updateStatusPill(player?.currentTracks)
                handler.removeCallbacks(progressUpdateRunnable)
                handler.post(progressUpdateRunnable)
            }
            updateMediaSessionState()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            stateLabel.text = if (isPlaying) "PLAYING" else "PAUSED"
            btnPlayPause.setImageResource(if (isPlaying) R.drawable.ic_player_pause else R.drawable.ic_player_play)
            if (isPlaying) {
                handler.removeCallbacks(progressUpdateRunnable)
                handler.post(progressUpdateRunnable)
            }
            updateMediaSessionState()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                currentVideoWidth = videoSize.width
                currentVideoHeight = videoSize.height
                currentPixelRatio = if (videoSize.pixelWidthHeightRatio.isFinite() && videoSize.pixelWidthHeightRatio > 0f) {
                    videoSize.pixelWidthHeightRatio
                } else {
                    1f
                }
                applySurfaceAspectSize()
                updateStatusPill(player?.currentTracks)
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            applyAutoVideoFamilyConstraint(tracks)
            updateStatusPill(tracks)
            applyContentFrameRate(tracks)
            if (trackPicker.visibility == View.VISIBLE && pickerMode != PickerMode.NONE) {
                populatePicker(pickerMode)
            }
        }

        override fun onCues(cueGroup: CueGroup) {
            val text = cueGroup.cues.mapNotNull { it.text?.toString()?.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            if (text.isEmpty()) {
                subtitleText.visibility = View.GONE
            } else {
                subtitleText.text = text
                subtitleText.visibility = View.VISIBLE
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val cause = error.cause
            val httpCode = (cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            if (httpCode != null) {
                Log.e(TAG, "Playback error code=${error.errorCodeName} http=$httpCode")
                bufferingView.visibility = View.GONE
                val msg = MediaPlayerHelper.formatHttpStatusError(httpCode)
                showError("Could not play stream ($msg).\nTry opening in an external player.")
                return
            }
            val isDecoderErr = error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
            if (isDecoderErr && !decoderRecoveryAttempted) {
                decoderRecoveryAttempted = true
                val failingFamily = getCurrentlySelectedVideoFamily()
                if (failingFamily != null) excludedAutoFamilies.add(failingFamily)
                preferSaferAutoTrack = true
                userManualQualityOverride = false
                currentAutoOverride = null
                val resumePos = (player?.currentPosition?.takeIf { it > 0L } ?: lastKnownPositionMs).coerceAtLeast(0L)
                Log.w(
                    TAG,
                    "Decoder error code=${error.errorCodeName}; attempting single recovery at posMs=$resumePos excluded=${excludedAutoFamilies.size}"
                )
                errorOverlay.visibility = View.GONE
                stateLabel.text = "RECOVERING"
                bufferingView.visibility = View.VISIBLE
                recreatePlayerAtPosition(resumePos)
                return
            }
            Log.e(TAG, "Playback error code=${error.errorCodeName}")
            bufferingView.visibility = View.GONE
            val detail = error.message?.take(120) ?: error.errorCodeName
            showError("Could not play stream ($detail).\nTry opening in an external player.")
        }
    }

    private fun buildVideoFamilyCaps(): MediaPlayerHelper.VideoFamilyCaps {
        return try {
            val cap = MediaCapabilityProbe.getCapability(this)
            val hdr = cap.supportedHdrTypes
            val dvSupported = hdr.contains(android.view.Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION) &&
                (cap.videoProfile(MediaCapabilityProbe.MIME_DV)?.hasHardware == true)
            val hdr10Supported = hdr.contains(android.view.Display.HdrCapabilities.HDR_TYPE_HDR10)
            val hlgSupported = hdr.contains(android.view.Display.HdrCapabilities.HDR_TYPE_HLG)
            MediaPlayerHelper.VideoFamilyCaps(
                hwAvc = cap.videoProfile(MediaCapabilityProbe.MIME_AVC)?.hasHardware ?: true,
                hwHevc = cap.videoProfile(MediaCapabilityProbe.MIME_HEVC)?.hasHardware == true,
                hwVp9 = cap.videoProfile(MediaCapabilityProbe.MIME_VP9)?.hasHardware == true,
                hwAv1 = cap.videoProfile(MediaCapabilityProbe.MIME_AV1)?.hasHardware == true,
                supportsHdr10 = hdr10Supported,
                supportsHlg = hlgSupported,
                supportsDv = dvSupported
            )
        } catch (_: Throwable) {
            MediaPlayerHelper.VideoFamilyCaps()
        }
    }

    private fun getCurrentlySelectedVideoFamily(): MediaPlayerHelper.VideoFamilyKey? {
        val tracks = player?.currentTracks ?: return currentAutoOverride?.family
        for (group in tracks.groups) {
            if (group.type == C.TRACK_TYPE_VIDEO && group.isSelected) {
                for (i in 0 until group.length) {
                    if (group.isTrackSelected(i)) {
                        val f = group.getTrackFormat(i)
                        return MediaPlayerHelper.classifyVideoFamily(
                            f.sampleMimeType,
                            f.codecs,
                            f.colorInfo?.colorTransfer ?: -1
                        )
                    }
                }
            }
        }
        return currentAutoOverride?.family
    }

    private fun applyAutoVideoFamilyConstraint(tracks: Tracks) {
        if (userManualQualityOverride) return
        val p = player ?: return
        val candidates = ArrayList<MediaPlayerHelper.VideoTrackCandidate>()
        val videoGroups = ArrayList<Tracks.Group>()
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            val gIdx = videoGroups.size
            videoGroups.add(group)
            for (i in 0 until group.length) {
                val f = group.getTrackFormat(i)
                candidates.add(
                    MediaPlayerHelper.VideoTrackCandidate(
                        groupIndex = gIdx,
                        trackIndex = i,
                        supported = group.isTrackSupported(i),
                        width = f.width,
                        height = f.height,
                        bitrate = f.bitrate,
                        mimeType = f.sampleMimeType,
                        codecs = f.codecs,
                        colorTransfer = f.colorInfo?.colorTransfer ?: -1,
                        frameRate = f.frameRate,
                        roleFlags = f.roleFlags
                    )
                )
            }
        }
        if (candidates.isEmpty()) return
        val selection = MediaPlayerHelper.selectAutoVideoFamily(
            candidates = candidates,
            caps = buildVideoFamilyCaps(),
            excludedFamilies = excludedAutoFamilies,
            preferSafer = preferSaferAutoTrack
        ) ?: return
        val targetGroup = videoGroups.getOrNull(selection.groupIndex) ?: return
        val existing = p.trackSelectionParameters.overrides[targetGroup.mediaTrackGroup]
        if (currentAutoOverride == selection && existing?.trackIndices == selection.trackIndices) {
            return
        }
        currentAutoOverride = selection
        Log.i(
            TAG,
            "Auto video family=${selection.family.codecFamily}/${selection.family.hdrFamily} rungs=${selection.trackIndices.size} safer=$preferSaferAutoTrack"
        )
        p.trackSelectionParameters = p.trackSelectionParameters
            .buildUpon()
            .setOverrideForType(TrackSelectionOverride(targetGroup.mediaTrackGroup, selection.trackIndices))
            .build()
    }

    private fun recreatePlayerAtPosition(resumePosMs: Long) {
        val url = validatedUrl ?: return
        pendingPrepareRunnable?.let {
            handler.removeCallbacks(it)
            pendingPrepareRunnable = null
        }
        player?.let {
            it.removeListener(playerListener)
            it.release()
        }
        player = null
        isPrepared = false
        currentAutoOverride = null
        initPlayer(url, startPositionOverrideMs = resumePosMs)
    }

    private fun applyContentFrameRate(tracks: Tracks) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        var fps = 0f
        for (group in tracks.groups) {
            if (group.type == C.TRACK_TYPE_VIDEO && group.isSelected) {
                for (i in 0 until group.length) {
                    if (group.isTrackSelected(i)) {
                        val f = group.getTrackFormat(i)
                        if (f.frameRate > 0f) {
                            fps = f.frameRate
                            break
                        }
                    }
                }
            }
        }
        if (fps > 0f && kotlin.math.abs(fps - lastAppliedFrameRate) > 0.1f) {
            try {
                surfaceView.holder.surface?.setFrameRate(
                    fps,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
                )
                lastAppliedFrameRate = fps
            } catch (_: Throwable) {
                // ignore on devices that reject setFrameRate
            }
        }
    }

    private fun resetContentFrameRate() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || lastAppliedFrameRate <= 0f) return
        try {
            surfaceView.holder.surface?.setFrameRate(
                0f,
                Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
            )
        } catch (_: Throwable) {
            // ignore
        }
        lastAppliedFrameRate = 0f
    }

    private fun applySurfaceAspectSize(force: Boolean = false) {
        val parentW = playerRoot.width
        val parentH = playerRoot.height
        if (parentW <= 0 || parentH <= 0) return
        val size = MediaPlayerHelper.computeSurfaceSize(
            parentW = parentW,
            parentH = parentH,
            videoW = currentVideoWidth,
            videoH = currentVideoHeight,
            pixelWidthHeightRatio = currentPixelRatio,
            mode = aspectMode
        )
        if (!force && size.width == lastSurfaceW && size.height == lastSurfaceH) return
        lastSurfaceW = size.width
        lastSurfaceH = size.height
        val lp = (surfaceView.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(size.width, size.height)
        lp.width = size.width
        lp.height = size.height
        lp.gravity = Gravity.CENTER
        surfaceView.layoutParams = lp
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

        val w = if (currentVideoWidth > 0) currentVideoWidth else (vFormat?.width ?: 0)
        val h = if (currentVideoHeight > 0) currentVideoHeight else (vFormat?.height ?: 0)
        val aspect = MediaPlayerHelper.formatAspectLabel(w, h, currentPixelRatio)
        val chips = ArrayList<String>(6)
        if (w > 0 && h > 0) chips.add("${w}×${h}")
        if (aspect.isNotEmpty()) chips.add(aspect)
        chips.add(aspectMode.label.uppercase())
        val vCodec = MediaPlayerHelper.formatVideoCodecLabel(vFormat?.sampleMimeType, vFormat?.codecs)
        if (vCodec.isNotEmpty()) chips.add(vCodec)
        val aCodec = MediaPlayerHelper.formatAudioCodecLabel(aFormat?.sampleMimeType, aFormat?.channelCount ?: 0)
        if (aCodec.isNotEmpty()) chips.add(aCodec)
        chips.add(MediaPlayerHelper.formatDynamicRangeLabel(isHdr, isDv))

        metaChips.removeAllViews()
        val density = resources.displayMetrics.density
        val padH = (8 * density).toInt()
        val padV = (3 * density).toInt()
        val marginEnd = (6 * density).toInt()
        for (chipText in chips) {
            val tv = TextView(this).apply {
                text = chipText
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@PlayerActivity, R.color.accent_primary))
                background = ContextCompat.getDrawable(this@PlayerActivity, R.drawable.bg_player_meta_chip)
                setPadding(padH, padV, padH, padV)
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { this.marginEnd = marginEnd }
            metaChips.addView(tv, lp)
        }
        val resLabel = MediaPlayerHelper.formatResolutionLabel(w, h)
        labelQuality.text = if (userManualQualityOverride && resLabel.isNotEmpty()) resLabel else "Auto"
    }

    private fun openPicker(mode: PickerMode) {
        pickerMode = mode
        trackPickerTitle.text = when (mode) {
            PickerMode.QUALITY -> "Video Quality"
            PickerMode.AUDIO -> "Audio Track"
            PickerMode.SUBTITLES -> "Subtitles"
            PickerMode.SPEED -> "Playback Speed"
            PickerMode.ASPECT -> "Aspect Ratio"
            PickerMode.NONE -> ""
        }
        populatePicker(mode)
        trackPicker.visibility = View.VISIBLE
        handler.removeCallbacks(hideOverlayRunnable)
        var target: View? = null
        for (i in 0 until trackList.childCount) {
            val child = trackList.getChildAt(i)
            if (child.isSelected && child.isFocusable) {
                target = child
                break
            }
        }
        (target ?: if (trackList.childCount > 0) trackList.getChildAt(0) else null)?.requestFocus()
    }

    private fun closePicker() {
        pickerMode = PickerMode.NONE
        trackPicker.visibility = View.GONE
        showOverlayTemporarily()
    }

    private fun addPickerRow(label: String, selected: Boolean, onClick: () -> Unit) {
        val btn = Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(24, 14, 24, 14)
            background = ContextCompat.getDrawable(this@PlayerActivity, R.drawable.bg_player_picker_row)
            setTextColor(ContextCompat.getColorStateList(this@PlayerActivity, R.color.player_button_text))
            isSelected = selected
            isFocusable = true
            isFocusableInTouchMode = false
            if (selected) {
                val check = ContextCompat.getDrawable(this@PlayerActivity, R.drawable.ic_player_check)?.mutate()
                check?.setTintList(ContextCompat.getColorStateList(this@PlayerActivity, R.color.player_icon_tint))
                setCompoundDrawablesWithIntrinsicBounds(null, null, check, null)
                compoundDrawablePadding = 12
            }
            setOnClickListener {
                onClick()
                closePicker()
            }
        }
        attachFocusAnimation(btn, focusScale = 1.03f)
        trackList.addView(
            btn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 6
            }
        )
    }

    private fun populatePicker(mode: PickerMode) {
        trackList.removeAllViews()
        val p = player ?: return
        val tracks = p.currentTracks
        when (mode) {
            PickerMode.SPEED -> {
                for (speed in MediaPlayerHelper.PLAYBACK_SPEEDS) {
                    val selected = kotlin.math.abs(currentSpeed - speed) < 0.01f
                    addPickerRow(MediaPlayerHelper.formatSpeedLabel(speed), selected) {
                        currentSpeed = speed
                        p.setPlaybackSpeed(speed)
                        labelSpeed.text = MediaPlayerHelper.formatSpeedLabel(speed)
                        btnSpeed.isSelected = kotlin.math.abs(speed - 1.0f) >= 0.01f
                        updateMediaSessionState()
                    }
                }
            }
            PickerMode.SUBTITLES -> {
                val textDisabled = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
                addPickerRow("Off", textDisabled) {
                    p.trackSelectionParameters = p.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build()
                    subtitleText.visibility = View.GONE
                    btnSubtitles.isSelected = false
                }
                for (group in tracks.groups) {
                    if (group.type != C.TRACK_TYPE_TEXT) continue
                    for (i in 0 until group.length) {
                        val f = group.getTrackFormat(i)
                        val isExt = f.label?.startsWith("Subtitle ") == true
                        val label = MediaPlayerHelper.formatSubtitleTrackLabel(f.language, f.label, isExt)
                        addPickerRow(label, !textDisabled && group.isTrackSelected(i)) {
                            p.trackSelectionParameters = p.trackSelectionParameters
                                .buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                                .build()
                            btnSubtitles.isSelected = true
                        }
                    }
                }
            }
            PickerMode.QUALITY -> {
                addPickerRow("Auto", !userManualQualityOverride) {
                    userManualQualityOverride = false
                    currentAutoOverride = null
                    p.trackSelectionParameters = p.trackSelectionParameters
                        .buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                        .build()
                    applyAutoVideoFamilyConstraint(p.currentTracks)
                }
                for (group in tracks.groups) {
                    if (group.type != C.TRACK_TYPE_VIDEO) continue
                    for (i in 0 until group.length) {
                        if (!group.isTrackSupported(i)) continue
                        val f = group.getTrackFormat(i)
                        val colorInfo = f.colorInfo
                        val isHdr = colorInfo != null &&
                            (colorInfo.colorTransfer == C.COLOR_TRANSFER_ST2084 ||
                                colorInfo.colorTransfer == C.COLOR_TRANSFER_HLG)
                        val isDv = f.sampleMimeType?.contains("dolby-vision", ignoreCase = true) == true ||
                            f.codecs?.startsWith("dv", ignoreCase = true) == true
                        val label = MediaPlayerHelper.formatVideoTrackLabel(
                            f.width, f.height, f.sampleMimeType, f.codecs, f.frameRate, isHdr, isDv
                        )
                        addPickerRow(label, userManualQualityOverride && group.isTrackSelected(i)) {
                            userManualQualityOverride = true
                            currentAutoOverride = null
                            p.trackSelectionParameters = p.trackSelectionParameters
                                .buildUpon()
                                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                                .build()
                        }
                    }
                }
            }
            PickerMode.AUDIO -> {
                for (group in tracks.groups) {
                    if (group.type != C.TRACK_TYPE_AUDIO) continue
                    for (i in 0 until group.length) {
                        val f = group.getTrackFormat(i)
                        val label = MediaPlayerHelper.formatAudioTrackLabel(
                            f.language, f.sampleMimeType, f.channelCount
                        )
                        addPickerRow(label, group.isTrackSelected(i)) {
                            p.trackSelectionParameters = p.trackSelectionParameters
                                .buildUpon()
                                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                                .build()
                        }
                    }
                }
            }
            PickerMode.ASPECT -> {
                val modes = MediaPlayerHelper.AspectMode.values()
                val density = resources.displayMetrics.density
                val gap = (8 * density).toInt()
                var i = 0
                while (i < modes.size) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        clipChildren = false
                        clipToPadding = false
                    }
                    for (col in 0..1) {
                        val idx = i + col
                        if (idx >= modes.size) break
                        val mode = modes[idx]
                        val selected = aspectMode == mode
                        val btn = Button(this).apply {
                            text = mode.label
                            isAllCaps = false
                            textSize = 14f
                            maxLines = 1
                            gravity = Gravity.START or Gravity.CENTER_VERTICAL
                            setPadding(18, 12, 18, 12)
                            background = ContextCompat.getDrawable(this@PlayerActivity, R.drawable.bg_player_picker_row)
                            setTextColor(ContextCompat.getColorStateList(this@PlayerActivity, R.color.player_button_text))
                            isSelected = selected
                            isFocusable = true
                            isFocusableInTouchMode = false
                            if (selected) {
                                val check = ContextCompat.getDrawable(this@PlayerActivity, R.drawable.ic_player_check)?.mutate()
                                check?.setTintList(ContextCompat.getColorStateList(this@PlayerActivity, R.color.player_icon_tint))
                                setCompoundDrawablesWithIntrinsicBounds(null, null, check, null)
                                compoundDrawablePadding = 8
                            }
                            setOnClickListener {
                                aspectMode = mode
                                val isFill = mode == MediaPlayerHelper.AspectMode.FILL
                                labelAspect.text = mode.label
                                btnAspect.setImageResource(if (isFill) R.drawable.ic_player_zoom else R.drawable.ic_player_fit)
                                btnAspect.isSelected = mode != MediaPlayerHelper.AspectMode.FIT
                                player?.videoScalingMode = if (isFill) {
                                    C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                                } else {
                                    C.VIDEO_SCALING_MODE_SCALE_TO_FIT
                                }
                                applySurfaceAspectSize(force = true)
                                updateStatusPill(player?.currentTracks)
                                closePicker()
                            }
                        }
                        attachFocusAnimation(btn, focusScale = 1.03f)
                        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (col == 0) marginEnd = gap
                        }
                        row.addView(btn, lp)
                    }
                    trackList.addView(
                        row,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = gap }
                    )
                    i += 2
                }
            }
            PickerMode.NONE -> Unit
        }
    }

    private fun togglePlayPause() {
        val p = player ?: return
        if (p.playbackState == Player.STATE_ENDED) {
            p.seekTo(0L)
            p.play()
        } else if (p.isPlaying) {
            p.pause()
        } else {
            p.play()
        }
    }

    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        if (!p.isCurrentMediaItemSeekable) return
        val dur = p.duration.coerceAtLeast(0L)
        val target = (p.currentPosition + deltaMs).coerceIn(0L, if (dur > 0L) dur else Long.MAX_VALUE)
        p.seekTo(target)
        updateProgressUi()
    }

    private fun updateProgressUi() {
        val p = player ?: return
        val pos = p.currentPosition.coerceAtLeast(0L)
        val dur = p.duration.coerceAtLeast(0L)
        val buf = p.bufferedPosition.coerceAtLeast(0L)
        if (!isScrubbing) {
            timeLabel.text = if (dur > 0L) {
                "${MediaPlayerHelper.formatTimeMs(pos)} / ${MediaPlayerHelper.formatTimeMs(dur)}"
            } else {
                MediaPlayerHelper.formatTimeMs(pos)
            }
            remainingLabel.text = if (dur > 0L) {
                "-${MediaPlayerHelper.formatTimeMs((dur - pos).coerceAtLeast(0L))}"
            } else {
                ""
            }
            seekBar.progress = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
        }
        seekBar.secondaryProgress = if (dur > 0L) ((buf * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
    }

    private fun maybeSaveContinueWatching(force: Boolean) {
        val p = player ?: return
        val url = pageUrlForCw ?: return
        val posMs = p.currentPosition.coerceAtLeast(0L)
        if (posMs > 0L) lastKnownPositionMs = posMs
        val durMs = p.duration.coerceAtLeast(0L)
        if (posMs < 2_000L || durMs <= 0L) return
        if (!heroFrameCaptured && p.playbackState == Player.STATE_READY) {
            captureHeroFrameIfNeeded(url)
        }
        val now = System.currentTimeMillis()
        if (!force && now - lastCwSavedAtMs < CW_SAVE_INTERVAL_MS) return
        lastCwSavedAtMs = now
        val domain = UrlHandler.extractDomain(url)
        BrowserPreferences.saveContinueWatchingItem(
            context = this,
            url = url,
            cleanedTitle = displayTitle,
            domain = domain,
            progressSeconds = posMs / 1000L,
            durationSeconds = durMs / 1000L
        )
    }

    private fun captureHeroFrameIfNeeded(pageUrl: String) {
        if (heroFrameCaptured || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (surfaceView.width <= 0 || surfaceView.height <= 0 || !surfaceView.holder.surface.isValid) return
        heroFrameCaptured = true
        if (dev.veyra.tv.browser.storage.HeroThumbnailCache.hasCached(this, pageUrl)) return
        try {
            val outBmp = android.graphics.Bitmap.createBitmap(
                dev.veyra.tv.browser.storage.HeroThumbnailCache.MAX_WIDTH,
                dev.veyra.tv.browser.storage.HeroThumbnailCache.MAX_HEIGHT,
                android.graphics.Bitmap.Config.ARGB_8888
            )
            android.view.PixelCopy.request(
                surfaceView,
                outBmp,
                { copyResult ->
                    if (copyResult == android.view.PixelCopy.SUCCESS && !isBlackFrame(outBmp)) {
                        dev.veyra.tv.browser.storage.HeroThumbnailCache.put(this, pageUrl, outBmp, cacheInMemory = false)
                    } else {
                        outBmp.recycle()
                        heroFrameCaptured = false
                    }
                },
                handler
            )
        } catch (_: Throwable) {
            heroFrameCaptured = false
        }
    }

    private fun isBlackFrame(bmp: android.graphics.Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return true
        var brightPixels = 0
        for (i in 1..3) {
            for (j in 1..3) {
                val px = bmp.getPixel((w * i) / 4, (h * j) / 4)
                val lum = ((px shr 16 and 0xFF) + (px shr 8 and 0xFF) + (px and 0xFF)) / 3
                if (lum > 18) brightPixels++
            }
        }
        return brightPixels < 2
    }

    private fun showOverlayTemporarily() {
        val wasHidden = overlay.visibility != View.VISIBLE
        overlay.visibility = View.VISIBLE
        topScrim.visibility = View.VISIBLE
        updateProgressUi()
        if (wasHidden && currentFocus == null) {
            btnPlayPause.requestFocus()
        }
        handler.removeCallbacks(hideOverlayRunnable)
        handler.postDelayed(hideOverlayRunnable, OVERLAY_HIDE_DELAY_MS)
        handler.removeCallbacks(progressUpdateRunnable)
        handler.post(progressUpdateRunnable)
    }

    private fun showError(msg: String) {
        handler.removeCallbacks(hideOverlayRunnable)
        isScrubbing = false
        val isRateLimited = msg.contains("429")
        errorMessage.text = if (isRateLimited) {
            "This server is limiting requests (HTTP 429). Wait a moment to retry, or return to the browser to try another mirror or HLS stream."
        } else {
            msg
        }
        errorRetryBtn.text = if (isRateLimited && lastRateLimitRetryAfterMs > 0L) {
            "Retry (${(lastRateLimitRetryAfterMs + 999L) / 1000L}s)"
        } else {
            "Retry"
        }
        errorCloseBtn.text = "Return to Browser"
        errorOverlay.visibility = View.VISIBLE
        overlay.visibility = View.GONE
        topScrim.visibility = View.GONE
        trackPicker.visibility = View.GONE
        if (isRateLimited) {
            errorCloseBtn.requestFocus()
        } else {
            errorRetryBtn.requestFocus()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (cursorView?.visibility == View.VISIBLE) {
                val step = (if (event.repeatCount >= 4) 56f else 28f) * resources.displayMetrics.density
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        handleRemotePointer(0f, -step, click = false)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        handleRemotePointer(0f, step, click = false)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        handleRemotePointer(-step, 0f, click = false)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        handleRemotePointer(step, 0f, click = false)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER -> {
                        handleRemotePointer(0f, 0f, click = true)
                        return true
                    }
                    KeyEvent.KEYCODE_BACK -> {
                        cursorView?.visibility = View.GONE
                        return true
                    }
                }
            }
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    when {
                        trackPicker.visibility == View.VISIBLE -> {
                            closePicker()
                            return true
                        }
                        overlay.visibility == View.VISIBLE && errorOverlay.visibility != View.VISIBLE -> {
                            overlay.visibility = View.GONE
                            topScrim.visibility = View.GONE
                            cursorView?.visibility = View.GONE
                            return true
                        }
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    player?.play()
                    showOverlayTemporarily()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    player?.pause()
                    showOverlayTemporarily()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (errorOverlay.visibility != View.VISIBLE && trackPicker.visibility != View.VISIBLE) {
                        togglePlayPause()
                        showOverlayTemporarily()
                        return true
                    }
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    seekBy(SEEK_STEP_MS)
                    showOverlayTemporarily()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    seekBy(-SEEK_STEP_MS)
                    showOverlayTemporarily()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER -> {
                    if (errorOverlay.visibility != View.VISIBLE &&
                        trackPicker.visibility != View.VISIBLE &&
                        overlay.visibility != View.VISIBLE
                    ) {
                        togglePlayPause()
                        showOverlayTemporarily()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (errorOverlay.visibility != View.VISIBLE && trackPicker.visibility != View.VISIBLE) {
                        if (overlay.visibility != View.VISIBLE || currentFocus == seekBar) {
                            val now = System.currentTimeMillis()
                            if (now - lastSeekAtMs >= SEEK_DEBOUNCE_MS) {
                                lastSeekAtMs = now
                                val step = if (event.repeatCount >= 4) SEEK_STEP_ACCEL_MS else SEEK_STEP_MS
                                seekBy(if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) step else -step)
                            }
                            showOverlayTemporarily()
                            return true
                        }
                        showOverlayTemporarily()
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (errorOverlay.visibility != View.VISIBLE && trackPicker.visibility != View.VISIBLE) {
                        if (overlay.visibility != View.VISIBLE) {
                            showOverlayTemporarily()
                            return true
                        }
                        showOverlayTemporarily()
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun finish() {
        maybeSaveContinueWatching(force = true)
        if (!resultSet) {
            val p = player
            if (p != null) {
                val data = Intent().apply {
                    putExtra(EXTRA_FINAL_POSITION_MS, p.currentPosition.coerceAtLeast(0L))
                    putExtra(EXTRA_DURATION_MS, p.duration.coerceAtLeast(0L))
                }
                setResult(RESULT_OK, data)
            }
        }
        super.finish()
    }

    override fun onStart() {
        super.onStart()
        val p = player ?: return
        if (!isPrepared && pendingPrepareRunnable == null) {
            isPrepared = true
            p.prepare()
        }
    }

    override fun onResume() {
        super.onResume()
        activeInstance = java.lang.ref.WeakReference(this)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(hideOverlayRunnable)
        handler.removeCallbacks(progressUpdateRunnable)
        if (activeInstance?.get() === this) activeInstance = null
        maybeSaveContinueWatching(force = true)
        player?.pause()
    }

    /**
     * Handles commands forwarded from [dev.veyra.tv.browser.remote.LanRemoteServer] while
     * [PlayerActivity] is in the foreground.
     */
    fun dispatchRemoteAction(action: String): Boolean {
        if (isFinishing || isDestroyed) return false
        when (action.lowercase(java.util.Locale.ROOT)) {
            "dpad_up", "up" -> dispatchKeyPair(KeyEvent.KEYCODE_DPAD_UP)
            "dpad_down", "down" -> dispatchKeyPair(KeyEvent.KEYCODE_DPAD_DOWN)
            "dpad_left", "left" -> dispatchKeyPair(KeyEvent.KEYCODE_DPAD_LEFT)
            "dpad_right", "right" -> dispatchKeyPair(KeyEvent.KEYCODE_DPAD_RIGHT)
            "dpad_center", "ok", "enter", "center", "select" -> dispatchKeyPair(KeyEvent.KEYCODE_DPAD_CENTER)
            "back" -> dispatchKeyPair(KeyEvent.KEYCODE_BACK)
            "play" -> dispatchKeyPair(KeyEvent.KEYCODE_MEDIA_PLAY)
            "pause" -> dispatchKeyPair(KeyEvent.KEYCODE_MEDIA_PAUSE)
            "play_pause", "playpause" -> dispatchKeyPair(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            "seek_back", "rewind", "rw" -> {
                seekBy(-SEEK_STEP_MS)
                showOverlayTemporarily()
            }
            "seek_fwd", "fast_forward", "ff" -> {
                seekBy(SEEK_STEP_MS)
                showOverlayTemporarily()
            }
            "mute" -> {
                val p = player ?: return true
                p.volume = if (p.volume > 0f) 0f else 1f
                showOverlayTemporarily()
            }
            "vol_up" -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                am?.adjustStreamVolume(
                    android.media.AudioManager.STREAM_MUSIC,
                    android.media.AudioManager.ADJUST_RAISE,
                    android.media.AudioManager.FLAG_SHOW_UI
                )
            }
            "vol_down" -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                am?.adjustStreamVolume(
                    android.media.AudioManager.STREAM_MUSIC,
                    android.media.AudioManager.ADJUST_LOWER,
                    android.media.AudioManager.FLAG_SHOW_UI
                )
            }
            "toolbar" -> {
                if (overlay.visibility == View.VISIBLE) {
                    overlay.visibility = View.GONE
                    topScrim.visibility = View.GONE
                    cursorView?.visibility = View.GONE
                } else {
                    showOverlayTemporarily()
                }
            }
            "mode_pointer" -> {
                handleRemotePointer(0f, 0f, click = false)
            }
            "mode_dpad" -> {
                cursorView?.visibility = View.GONE
                showOverlayTemporarily()
            }
            "fullscreen" -> {
                if (overlay.visibility == View.VISIBLE) {
                    overlay.visibility = View.GONE
                    topScrim.visibility = View.GONE
                    cursorView?.visibility = View.GONE
                } else {
                    showOverlayTemporarily()
                }
            }
            "reload" -> {
                pendingPrepareRunnable?.let {
                    handler.removeCallbacks(it)
                    pendingPrepareRunnable = null
                }
                lastRateLimitRetryAfterMs = -1L
                isScrubbing = false
                errorOverlay.visibility = View.GONE
                player?.let {
                    isPrepared = true
                    it.prepare()
                    it.play()
                }
                showOverlayTemporarily()
            }
            "home", "tabs" -> {
                finish()
                return false
            }
            else -> return false
        }
        return true
    }

    private fun dispatchKeyPair(keyCode: Int) {
        dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    fun handleRemotePointer(dx: Float, dy: Float, click: Boolean) {
        if (isFinishing || isDestroyed) return
        val rootW = playerRoot.width.toFloat()
        val rootH = playerRoot.height.toFloat()
        if (rootW > 0f && rootH > 0f) {
            if (pointerX < 0f || pointerY < 0f) {
                pointerX = rootW / 2f
                pointerY = rootH / 2f
            }
            pointerX = (pointerX + dx).coerceIn(0f, (rootW - 8f).coerceAtLeast(0f))
            pointerY = (pointerY + dy).coerceIn(0f, (rootH - 8f).coerceAtLeast(0f))
            cursorView?.let { cv ->
                cv.translationX = pointerX
                cv.translationY = pointerY
                if (cv.visibility != View.VISIBLE) cv.visibility = View.VISIBLE
            }
        }
        showOverlayTemporarily()
        if (!click) return
        val hit = findClickableAtPoint(pointerX.toInt(), pointerY.toInt())
        when {
            hit === seekBar -> {
                val loc = IntArray(2)
                seekBar.getLocationInWindow(loc)
                val w = seekBar.width.coerceAtLeast(1)
                val frac = ((pointerX - loc[0]) / w.toFloat()).coerceIn(0f, 1f)
                val dur = player?.duration?.coerceAtLeast(0L) ?: 0L
                if (dur > 0L) player?.seekTo((dur * frac).toLong())
            }
            hit != null -> hit.performClick()
            else -> togglePlayPause()
        }
    }

    private fun findClickableAtPoint(x: Int, y: Int): View? {
        val loc = IntArray(2)
        fun hit(v: View?): Boolean {
            if (v == null || v.visibility != View.VISIBLE) return false
            v.getLocationInWindow(loc)
            return x >= loc[0] && x <= loc[0] + v.width && y >= loc[1] && y <= loc[1] + v.height
        }
        if (errorOverlay.visibility == View.VISIBLE) {
            if (hit(errorCloseBtn)) return errorCloseBtn
            if (hit(errorRetryBtn)) return errorRetryBtn
            return null
        }
        if (trackPicker.visibility == View.VISIBLE) {
            for (i in 0 until trackList.childCount) {
                val child = trackList.getChildAt(i)
                if (child is android.view.ViewGroup) {
                    for (j in 0 until child.childCount) {
                        val sub = child.getChildAt(j)
                        if (sub.isClickable && hit(sub)) return sub
                    }
                } else if (child.isClickable && hit(child)) {
                    return child
                }
            }
            return null
        }
        if (overlay.visibility == View.VISIBLE) {
            val controls = arrayOf<View>(
                btnPlayPause, btnRewind, btnForward,
                btnSubtitles, btnQuality, btnAudio, btnSpeed, btnAspect, seekBar
            )
            for (v in controls) {
                if (hit(v)) return v
            }
        }
        return null
    }

    override fun onStop() {
        pendingPrepareRunnable?.let {
            handler.removeCallbacks(it)
            pendingPrepareRunnable = null
        }
        super.onStop()
    }

    fun isPlayingNow(): Boolean = player?.isPlaying == true
    fun isMutedNow(): Boolean = (player?.volume ?: 1f) <= 0f
    fun getDisplayTitleNow(): String = displayTitle
    fun isOverlayOpenNow(): Boolean = overlay.visibility == View.VISIBLE

    override fun onDestroy() {
        if (activeInstance?.get() === this) activeInstance = null
        handler.removeCallbacksAndMessages(null)
        resetContentFrameRate()
        mediaSession?.let {
            it.isActive = false
            it.release()
        }
        mediaSession = null
        player?.let {
            it.removeListener(playerListener)
            it.release()
        }
        player = null
        super.onDestroy()
    }
}

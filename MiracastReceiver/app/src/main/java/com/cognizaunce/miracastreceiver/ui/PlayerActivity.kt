package com.cognizaunce.miracastreceiver.ui

import com.cognizaunce.miracastreceiver.util.VideoContent
import com.cognizaunce.miracastreceiver.util.applyVideoTextureTransform
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.cognizaunce.miracastreceiver.dlna.isImageUri
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.cognizaunce.miracastreceiver.airplay.UxPlaySubtitles
import androidx.media3.ui.AspectRatioFrameLayout
import com.cognizaunce.miracastreceiver.R
import com.cognizaunce.miracastreceiver.cast.CastPlayerBridge
import com.cognizaunce.miracastreceiver.airplay.StreamStats
import com.cognizaunce.miracastreceiver.miracast.RtpReceiver
import com.cognizaunce.miracastreceiver.util.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import timber.log.Timber
import com.cognizaunce.miracastreceiver.service.PlaybackSessions
import java.net.URL

/**
 * Cast player screen
 */
class PlayerActivity : AppCompatActivity() {

    companion object {
        const val ACTION_REPLACED = "com.cognizaunce.miracastreceiver.PLAYBACK_REPLACED"
        const val EXTRA_MEDIA_URI = "media_uri"
        const val EXTRA_MEDIA_TITLE = "media_title"
        const val EXTRA_MEDIA_URIS = "media_uris"
        const val EXTRA_MEDIA_TITLES = "media_titles"
        const val EXTRA_START_INDEX = "start_index"
        const val EXTRA_IS_AIRPLAY_MIRROR = "is_airplay_mirror"

        // Extra parameters for Miracast
        const val EXTRA_SOURCE_TYPE = "SOURCE_TYPE"
        const val EXTRA_DLNA_SESSION_ID = "DLNA_SESSION_ID"
        const val EXTRA_RELEASE_DLNA_MEDIA = "RELEASE_DLNA_MEDIA"
        const val EXTRA_RTP_PORT = "RTP_PORT"
        const val EXTRA_SESSION_ID = "SESSION_ID"

        // Broadcast actions
        const val ACTION_PLAY = "com.cognizaunce.miracastreceiver.ACTION_PLAY"
        const val ACTION_PAUSE = "com.cognizaunce.miracastreceiver.ACTION_PAUSE"
        const val ACTION_STOP = "com.cognizaunce.miracastreceiver.ACTION_STOP"
        const val ACTION_SEEK = "com.cognizaunce.miracastreceiver.ACTION_SEEK"
        const val ACTION_SET_VOLUME = "com.cognizaunce.miracastreceiver.ACTION_SET_VOLUME"
        const val ACTION_SET_PLAYLIST = "com.cognizaunce.miracastreceiver.ACTION_SET_PLAYLIST"
        const val ACTION_SET_SPEED = "com.cognizaunce.miracastreceiver.ACTION_SET_SPEED"
        const val ACTION_SET_QUALITY_URL = "com.cognizaunce.miracastreceiver.ACTION_SET_QUALITY_URL"

        const val EXTRA_SEEK_POSITION = "seek_position"
        const val EXTRA_VOLUME = "volume"
        const val EXTRA_SPEED = "speed"
        const val EXTRA_QUALITY_URI = "quality_uri"

        private val mirrorSurfaces = MirrorSurfaceRegistry<Surface>()
        val mirrorSurface: Surface? get() = mirrorSurfaces.surface
        val airPlaySurface: Surface? get() = mirrorSurfaces.surfaceFor(MirrorSurfaceSource.AIRPLAY)
        val miracastSurface: Surface? get() = mirrorSurfaces.surfaceFor(MirrorSurfaceSource.MIRACAST)

        private fun updatePublishedMirrorSurface(owner: Any, surface: Surface?, source: MirrorSurfaceSource?) {
            if (mirrorSurfaces.publish(owner, surface, source)) mirrorSurfaceListener?.invoke()
        }

        /** Surface recreated: resume AirPlay URL player and mirror decoder output. */
        @Volatile
        var mirrorSurfaceListener: (() -> Unit)? = null

        private const val IMAGE_SLIDE_INTERVAL_MS = 5_000L
        private const val QUALITY_AUTO = -1

        // Kodi-style seeking: rapid presses grow the step
        private const val SEEK_ACCEL_WINDOW_MS = 1_500L
        private const val SEEK_COMMIT_DELAY_MS = 500L
        private val SEEK_STEP_TABLE_MS = longArrayOf(10_000L, 30_000L, 60_000L, 120_000L, 300_000L)

        private const val ACTION_PLAYBACK_STOPPED = "com.cognizaunce.miracastreceiver.ACTION_PLAYBACK_STOPPED"

        private const val ROTATE_BUTTON_HIDE_DELAY_MS = 4_000L
        private val ROTATE_REVEAL_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN
        )
    }

    private lateinit var playerView: PlayerView
    private lateinit var mirrorSurfaceView: SurfaceView
    private lateinit var imageView: ImageView
    private lateinit var tvStatus: TextView
    private lateinit var tvTitle: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var tvError: TextView
    private lateinit var tvStreamInfo: TextView
    private lateinit var tvStats: TextView
    private var videoFrames = 0
    private var droppedVideoFrames = 0
    private var lastMiracastSrc = 0L
    private var lastMiracastDst = 0L
    private var lastStatsAt = 0L
    private val statsHandler = Handler(Looper.getMainLooper())
    private val statsRunnable = object : Runnable {
        override fun run() {
            if (::tvStats.isInitialized) {
                val uibc = com.cognizaunce.miracastreceiver.miracast.UibcBridge.stats()
                val src = com.cognizaunce.miracastreceiver.miracast.MiracastVideoStats.sourceFrames
                val dst = com.cognizaunce.miracastreceiver.miracast.MiracastVideoStats.renderedFrames
                val nowMs = SystemClock.elapsedRealtime()
                val dtSec = if (lastStatsAt == 0L) 1.0 else ((nowMs - lastStatsAt) / 1000.0).coerceAtLeast(0.2)
                val srcFps = ((src - lastMiracastSrc) / dtSec).toInt().coerceAtLeast(0)
                val dstFps = ((dst - lastMiracastDst) / dtSec).toInt().coerceAtLeast(0)
                lastStatsAt = nowMs
                lastMiracastSrc = src
                lastMiracastDst = dst
                val age = com.cognizaunce.miracastreceiver.miracast.MiracastVideoStats.lastFrameAgeMs()
                val miracastActive = age in 0..3000
                val text = buildString {
                    if (miracastActive) {
                        append("fps=").append(srcFps).append("/").append(dstFps)
                        append(" last=").append(age).append("ms")
                    } else {
                        append("fps=").append(videoFrames)
                        append(" drop=").append(droppedVideoFrames)
                        append(" buf=")
                            .append(player?.totalBufferedDuration?.coerceAtLeast(0L) ?: 0L)
                            .append("ms")
                    }
                    if (uibc != null) {
                        append(" | uibc ").append(uibc[0]).append("/s tx ")
                            .append(uibc[1]).append("/s max ").append(uibc[2]).append("ms")
                    }
                    com.cognizaunce.miracastreceiver.miracast.RtpReceiver.active?.let { rtp ->
                        append(" | rtp loss=").append(rtp.packetsLost)
                            .append(" qdrop=").append(rtp.queueDrops)
                    }
                }
                tvStats.text = text
            }
            videoFrames = 0
            droppedVideoFrames = 0
            statsHandler.postDelayed(this, 1000)
        }
    }
    private lateinit var bufferingIndicator: ProgressBar

    private var player: ExoPlayer? = null
    private var castToken: String? = null
    private var castIdleReason: String? = null
    private var castStoppedBySender = false
    private var trackSelector: DefaultTrackSelector? = null
    private var usingSoftwareAvc = false
    private var usingDlnaDataSource = false
    private var mediaUri: String? = null
    private var mediaTitle: String? = null
    private var playlist: List<String> = emptyList()
    private var playlistTitles: List<String> = emptyList()
    private var currentIndex: Int = 0
    private var slideJob: Job? = null
    private var imageLoadJob: Job? = null
    private val imageDecodeLock = Mutex()
    private var progressUpdateJob: Job? = null
    private var qualityHeight: Int = QUALITY_AUTO
    private var isMiracastSession = false
    private var isAirPlayMirrorSession = false
    private var isPlayerVisible = false
    private var decorDefaultPointerIcon: android.view.PointerIcon? = null
    private var contentDefaultPointerIcon: android.view.PointerIcon? = null
    private val uibcBridgeListener: (com.cognizaunce.miracastreceiver.miracast.UibcSender?) -> Unit = {
        runOnUiThread { updatePointerVisibility() }
    }
    private var screenOnSessionActive = false
    private var mirrorAspectJob: Job? = null
    private lateinit var btnRotateOverlay: ImageButton
    private var rotateButtonHideJob: Job? = null

    // Manual rotation turns the picture, not the screen, so it works on TVs
    /** Current angle (0/90/180/270, clockwise). */
    private var rotationDegrees = 0
    private var manualRotationDegrees = 0
    private var autoRotationDegrees = 0
    private var mirrorContent = RectF(0f, 0f, 1f, 1f)
    private var cropCandidate: RectF? = null
    private var cropConfirmations = 0
    private var cropCopyPending = false
    private var lastCropSampleAt = 0L
    private var cropSession = 0
    private var autoRotateToFit = false
    private var lastMouseX = -1f
    private var lastMouseY = -1f
    private var mouseAccX = 0f
    private var mouseAccY = 0f
    private var mouseButtonDown = false
    private var lastLagLogMs = 0L
    /** TextureView for rotated mirroring; hidden at 0° to keep SurfaceView performance. */
    private lateinit var mirrorRotateLayer: FrameLayout
    private lateinit var mirrorRotateTexture: TextureView
    private var mirrorHolderSurface: Surface? = null
    private val mirrorSurfaceToken = Any()
    private var surfacePublisherStopped = false
    private var mirrorTextureSurface: Surface? = null
    /** TextureView for rotated video, in PlayerView's overlay (above video, below controls). */
    private var exoRotateLayer: FrameLayout? = null
    private var exoRotateTexture: TextureView? = null
    private var currentSpeed = 1f
    private var playbackSessionId = -1L

    // Stream info panel
    private val streamInfoTracker = StreamInfoTracker()
    private var streamInfoJob: Job? = null
    private var isStreamInfoVisible = false
    private var bandwidthEstimateBps = 0L

    // Kodi-style seeking state
    private var pendingSeekDeltaMs = 0L
    private var seekAccelerationStep = 0
    private var lastSeekWasForward = true
    private var lastSeekPressAt = 0L
    private var seekCommitJob: Job? = null
    private var isControllerVisible = false
    private var isDialogShowing = false

    private val controlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.hasExtra(PlaybackSessions.EXTRA_SESSION) == true &&
                intent.getLongExtra(PlaybackSessions.EXTRA_SESSION, -1L) != playbackSessionId) return
            if (playbackSessionId != -1L && !PlaybackSessions.isCurrent(playbackSessionId)) return
            if (intent?.action == ACTION_REPLACED) {
                stopPlayback(endCastSession = true)
                finish() // Do not finishAffinity: a new protocol player is taking over.
                return
            }
            if (intent?.action == CastPlayerBridge.ACTION_COMMAND) {
                if (castToken == null || intent.getStringExtra(CastPlayerBridge.TOKEN) != castToken) return
                val value = intent.getDoubleExtra(CastPlayerBridge.VALUE, 0.0)
                when (intent.getStringExtra(CastPlayerBridge.COMMAND)) {
                    "PLAY" -> player?.play()
                    "PAUSE" -> player?.pause()
                    "SEEK" -> player?.seekTo(value.toLong().coerceAtLeast(0))
                    "VOLUME" -> player?.volume = value.toFloat().coerceIn(0f, 1f)
                    "STOP" -> { castStoppedBySender = true; stopPlayback(); exitPlayer() }
                }
                reportCastState()
                return
            }
            // Legacy DLNA/AirPlay commands have no Cast token and must not control
            // a newer Cast load. Global service shutdown uses the scoped bridge too.
            if (castToken != null) return
            when (intent?.action) {
                ACTION_PLAY -> if (isCurrentImage()) startImageSlideShow() else player?.play()
                ACTION_PAUSE -> if (isCurrentImage()) stopImageSlideShow() else player?.pause()
                ACTION_STOP -> {
                    // A late stop from the previous protocol must not close its replacement.
                    when (intent.getStringExtra(EXTRA_SOURCE_TYPE)) {
                        "DLNA" -> if (isMirrorSession()) return
                        "AIRPLAY" -> if (!isAirPlayMirrorSession) return
                        "MIRACAST" -> if (!isMiracastSession) return
                    }
                    stopPlayback()
                    exitPlayer()
                }
                ACTION_SEEK -> {
                    val position = intent.getLongExtra(EXTRA_SEEK_POSITION, 0L)
                    player?.seekTo(position)
                    reportPlaybackPosition()
                }
                ACTION_SET_VOLUME -> {
                    val volume = intent.getIntExtra(EXTRA_VOLUME, 50)
                    player?.volume = volume / 100f
                }
                ACTION_SET_PLAYLIST -> handleIntent(intent)
                ACTION_SET_SPEED -> {
                    val speed = intent.getFloatExtra(EXTRA_SPEED, 1f).coerceIn(0.25f, 4f)
                    player?.setPlaybackSpeed(speed)
                    currentSpeed = speed
                    tvStatus.text = getString(R.string.status_speed, "${speed}x")
                    reportPlaybackPosition()
                }
                ACTION_SET_QUALITY_URL -> {
                    val uri = intent.getStringExtra(EXTRA_QUALITY_URI)
                    if (!uri.isNullOrBlank()) {
                        playMedia(uri)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        autoRotateToFit = com.cognizaunce.miracastreceiver.util.AppSettings.isAutoRotateToFit(this)
        setContentView(R.layout.activity_player)
        // Remember the normal pointer icon; it is replaced with TYPE_NULL only while
        // the current Miracast session has a connected UIBC sender.
        runCatching {
            decorDefaultPointerIcon = window?.decorView?.pointerIcon
            contentDefaultPointerIcon = findViewById<View>(android.R.id.content)?.pointerIcon
        }
        com.cognizaunce.miracastreceiver.miracast.UibcBridge.onSenderChanged = uibcBridgeListener

        initViews()
        statsHandler.removeCallbacks(statsRunnable)
        statsHandler.postDelayed(statsRunnable, 1000)
        initPlayer()
        handleIntent(intent)
        updatePointerVisibility()
        val airPlaySubtitles = findViewById<SubtitleView>(R.id.airplay_subtitles)
        airPlaySubtitles.setUserDefaultStyle()
        airPlaySubtitles.setUserDefaultTextSize()
        lifecycleScope.launch {
            UxPlaySubtitles.cues.collect { cues ->
                val visible = isAirPlayMirrorSession && cues.isNotEmpty()
                airPlaySubtitles.setCues(if (visible) cues else emptyList())
                airPlaySubtitles.visibility = if (visible) View.VISIBLE else View.GONE
            }
        }
        registerControlReceiver()

        Timber.i("PlayerActivity created")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
        updatePointerVisibility()
    }

    private fun initViews() {
        playerView = findViewById(R.id.player_view)
        mirrorSurfaceView = findViewById(R.id.airplay_mirror_surface)
        imageView = findViewById(R.id.image_view)
        tvStatus = findViewById(R.id.tv_status)
        tvTitle = findViewById(R.id.tv_title)
        progressBar = findViewById(R.id.progress_bar)
        tvError = findViewById(R.id.tv_error)
        tvStreamInfo = findViewById(R.id.tv_stream_info)
        tvStats = findViewById(R.id.tv_stats)
        bufferingIndicator = findViewById(R.id.buffering_indicator)
        btnRotateOverlay = findViewById(R.id.btn_rotate_overlay)
        btnRotateOverlay.setOnClickListener {
            rotateClockwise()
            showRotateButton(focus = false)
        }
        mirrorRotateLayer = findViewById(R.id.mirror_rotate_layer)
        mirrorRotateTexture = findViewById(R.id.mirror_rotate_texture)
        mirrorRotateTexture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                mirrorTextureSurface = Surface(st)
                updateMirrorSurfaceTarget()
                applyRotation()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = applyRotation()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                val old = mirrorTextureSurface
                mirrorTextureSurface = null
                updateMirrorSurfaceTarget()
                old?.release()
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
        // Recompute the rotated scale after size/orientation changes
        findViewById<View>(android.R.id.content).addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) applyRotation()
        }
    }

    /**
     * @param lowLatency for live casts (Miracast). Default buffering suits on-demand video
     *   (2.5s to start, 5s after rebuffering); live data arrives in real time,
     *   never fills it, and loops: decode → run dry → spinner.
     */
    private fun initPlayer(lowLatency: Boolean = false, softwareAvc: Boolean = false) {
        val trackParameters = trackSelector?.parameters
        val playbackParameters = player?.playbackParameters
        val volume = player?.volume
        playerView.player = null
        player?.release()
        usingSoftwareAvc = softwareAvc

        // No resolution limit by default ("Auto"). setMaxVideoSizeSd() forced SD,
        // which excluded Miracast's 1080p track; nothing was selectable,
        // loading stopped: "stuck buffering and not loading".
        trackSelector = DefaultTrackSelector(this).apply {
            setParameters(buildUponParameters().clearVideoSizeConstraints())
            trackParameters?.let { setParameters(it) }
        }

        val loadControl = DefaultLoadControl.Builder()
            .apply {
                if (lowLatency) {
                    // maxBufferMs must not be too small: at the limit ExoPlayer stops reading
                    // while RTP keeps coming; the overflow punches holes in the TS
                    // and the decoder goes black.
                    setBufferDurationsMs(
                        /* minBufferMs = */ 1_000,
                        /* maxBufferMs = */ 8_000,
                        /* bufferForPlaybackMs = */ 500,
                        /* bufferForPlaybackAfterRebufferMs = */ 1_000
                    )
                    setPrioritizeTimeOverSizeThresholds(true)
                }
            }
            .build()

        val renderersFactory = DefaultRenderersFactory(this)
        if (softwareAvc) {
            renderersFactory.setEnableDecoderFallback(true)
            renderersFactory.setMediaCodecSelector { mimeType, secure, tunneling ->
                val codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling)
                if (mimeType == MimeTypes.VIDEO_H264) codecs.filter { it.softwareOnly } else codecs
            }
        }
        usingDlnaDataSource = intent.getStringExtra(EXTRA_SOURCE_TYPE) == "DLNA"
        player = ExoPlayer.Builder(this, renderersFactory)
            .apply {
                if (usingDlnaDataSource) {
                    // DLNA HLS segments may redirect from HTTP to an HTTPS CDN.
                    val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
                    setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this@PlayerActivity, http)))
                }
            }
            .setTrackSelector(trackSelector!!)
            .setLoadControl(loadControl)
            .build()
            .apply {
                setVideoFrameMetadataListener { _, _, _, _ -> videoFrames++ }
                addAnalyticsListener(object : AnalyticsListener {
                    override fun onDroppedVideoFrames(
                        eventTime: AnalyticsListener.EventTime,
                        droppedFrames: Int,
                        elapsedMs: Long
                    ) {
                        droppedVideoFrames += droppedFrames
                    }
                })
                playbackParameters?.let { this.playbackParameters = it }
                volume?.let { this.volume = it }
                addListener(object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) {
                        updateScreenOn()
                        reportCastState()
                    }
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        updateBufferingState(playbackState == Player.STATE_BUFFERING)
                        when (playbackState) {
                            Player.STATE_IDLE -> Timber.d("Player state: IDLE")
                            Player.STATE_BUFFERING -> {
                                Timber.d("Player state: BUFFERING")
                                tvStatus.text = getString(R.string.status_buffering)
                            }
                            Player.STATE_READY -> {
                                Timber.d("Player state: READY")
                                tvError.visibility = View.GONE
                                tvStatus.text = getString(R.string.playing)
                                adaptOrientationToVideo()
                                startProgressUpdates()
                            }
                            Player.STATE_ENDED -> {
                                Timber.d("Player state: ENDED")
                                tvStatus.text = getString(R.string.status_finished)
                                reportPlaybackPosition()
                                playNextOrFinish()
                            }
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        // isPlaying is false while buffering too; do not replace
                        // "Buffering..." with "Paused"
                        tvStatus.text = when {
                            isPlaying -> getString(R.string.playing)
                            playbackState == Player.STATE_READY -> getString(R.string.status_paused)
                            else -> return
                        }
                    }

                    override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                        applyRotation()
                    }

                    override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                        if (castToken == null) return
                        val video = tracks.groups.filter { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
                        val audio = tracks.groups.filter { it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO }
                        Timber.i("Cast media tracks: video=%d, audio=%d", video.sumOf { it.length }, audio.sumOf { it.length })
                        tracks.groups.forEach { group ->
                            for (index in 0 until group.length) {
                                val format = group.getTrackFormat(index)
                                Timber.i("Cast track: type=%d, mime=%s, codec=%s, size=%dx%d, selected=%s, supported=%s",
                                    group.type, format.sampleMimeType, format.codecs, format.width, format.height,
                                    group.isTrackSelected(index), group.isTrackSupported(index))
                            }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        Timber.e(error, "Player error")
                        if (isDlnaAvcDecoderError(error)) {
                            if (retryWithSoftwareAvc(this@apply, error)) return
                            updateBufferingState(false)
                            showPlaybackError(getString(R.string.error_dlna_avc_decode))
                            tvError.visibility = View.VISIBLE
                            return
                        }
                        castIdleReason = "ERROR"
                        reportCastState("IDLE")
                        updateBufferingState(false)
                        showPlaybackError(error.message)
                        tvError.visibility = View.VISIBLE
                    }
                })
                // Info panel speed: ExoPlayer's DefaultBandwidthMeter estimate
                addAnalyticsListener(object : AnalyticsListener {
                    override fun onBandwidthEstimate(
                        eventTime: AnalyticsListener.EventTime,
                        totalLoadTimeMs: Int,
                        totalBytesLoaded: Long,
                        bitrateEstimate: Long
                    ) {
                        bandwidthEstimateBps = bitrateEstimate
                    }
                })
            }

        playerView.player = player
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            findViewById<View?>(R.id.status_bar)?.visibility = visibility
            isControllerVisible = visibility == View.VISIBLE
        })
        playerView.setShowNextButton(true)
        playerView.setShowPreviousButton(true)
        setupControllerActions()
    }

    private fun setupControllerActions() {
        playerView.findViewById<View?>(R.id.btn_more)?.setOnClickListener { showMoreMenu() }
        playerView.findViewById<View?>(R.id.btn_rotate)?.setOnClickListener { rotateClockwise() }
        playerView.findViewById<View?>(R.id.exo_ffwd)?.setOnClickListener { handleSeekPress(forward = true) }
        playerView.findViewById<View?>(R.id.exo_rew)?.setOnClickListener { handleSeekPress(forward = false) }
    }

    /** "More" dialog for less-used functions. */
    private fun showMoreMenu() {
        val labels = arrayOf(
            getString(if (isStreamInfoVisible) R.string.menu_stream_info_hide else R.string.menu_stream_info),
            getString(R.string.menu_quality),
            getString(R.string.menu_speed, formatSpeedLabel(currentSpeed)),
            getString(R.string.menu_subtitles),
            getString(R.string.cd_rotate_screen)
        )
        isDialogShowing = true
        AlertDialog.Builder(this)
            .setTitle(R.string.more)
            .setItems(labels) { _, which ->
                // Open the next dialog after this closes, or onDismiss resets isDialogShowing
                tvStatus.post {
                    when (which) {
                        0 -> toggleStreamInfo()
                        1 -> showQualityDialog()
                        2 -> showSpeedDialog()
                        3 -> Toast.makeText(this, if (isAirPlayMirrorSession) R.string.subtitles_follow_sender else R.string.subtitles_auto, Toast.LENGTH_SHORT).show()
                        4 -> rotateClockwise()
                    }
                }
            }
            .setOnDismissListener { isDialogShowing = false }
            .show()
    }

    private fun formatSpeedLabel(speed: Float): String =
        if (speed == 1f) "1.0x" else "${speed}x"

    /**
     * Kodi-style: rapid presses add up with a growing step,
     * then one seek after a pause, to avoid repeated buffering.
     */
    private fun handleSeekPress(forward: Boolean) {
        if (isCurrentImage() || player == null) return
        val now = SystemClock.elapsedRealtime()
        val withinAccelWindow = now - lastSeekPressAt <= SEEK_ACCEL_WINDOW_MS
        seekAccelerationStep = if (withinAccelWindow && forward == lastSeekWasForward) {
            (seekAccelerationStep + 1).coerceAtMost(SEEK_STEP_TABLE_MS.lastIndex)
        } else {
            pendingSeekDeltaMs = 0L
            0
        }
        lastSeekWasForward = forward
        lastSeekPressAt = now

        val step = SEEK_STEP_TABLE_MS[seekAccelerationStep]
        pendingSeekDeltaMs += if (forward) step else -step

        previewPendingSeek()

        seekCommitJob?.cancel()
        seekCommitJob = lifecycleScope.launch {
            delay(SEEK_COMMIT_DELAY_MS)
            commitPendingSeek()
        }
    }

    private fun previewPendingSeek() {
        val currentPlayer = player ?: return
        val duration = currentPlayer.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val target = (currentPlayer.currentPosition + pendingSeekDeltaMs).coerceIn(0L, duration)
        val sign = if (pendingSeekDeltaMs >= 0) "+" else "-"
        val deltaSeconds = kotlin.math.abs(pendingSeekDeltaMs) / 1000
        tvStatus.text = "${sign}${deltaSeconds}s  ${formatTimeMs(target)}"
        playerView.showController()
    }

    private fun commitPendingSeek() {
        val currentPlayer = player ?: return
        if (pendingSeekDeltaMs == 0L) return
        val duration = currentPlayer.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val target = (currentPlayer.currentPosition + pendingSeekDeltaMs).coerceIn(0L, duration)
        currentPlayer.seekTo(target)
        pendingSeekDeltaMs = 0L
        seekAccelerationStep = 0
        reportPlaybackPosition()
    }

    private fun formatTimeMs(ms: Long): String {
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format("%d:%02d", minutes, seconds)
        }
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.source and InputDevice.SOURCE_MOUSE == InputDevice.SOURCE_MOUSE) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> {
                    logDispatchLag(event)
                    if (mouseButtonDown) return true
                    var fdx = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
                    var fdy = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
                    if (fdx == 0f && fdy == 0f) {
                        // Fallback for devices that only report absolute positions.
                        if (lastMouseX >= 0f) {
                            fdx = event.x - lastMouseX
                            fdy = event.y - lastMouseY
                        }
                        lastMouseX = event.x
                        lastMouseY = event.y
                    }
                    // Keep sub-pixel deltas so slow movement is not lost.
                    mouseAccX += fdx
                    mouseAccY += fdy
                    val dx = kotlin.math.round(mouseAccX).toInt()
                    val dy = kotlin.math.round(mouseAccY).toInt()
                    mouseAccX -= dx
                    mouseAccY -= dy
                    if (dx != 0 || dy != 0) {
                        com.cognizaunce.miracastreceiver.miracast.UibcBridge.mouse(dx, dy)
                    }
                }
                MotionEvent.ACTION_SCROLL -> {
                    val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                    if (v != 0f) com.cognizaunce.miracastreceiver.miracast.UibcBridge.wheel(if (v > 0) 1 else -1)
                }
                MotionEvent.ACTION_BUTTON_PRESS -> {
                    mouseButtonDown = true
                    com.cognizaunce.miracastreceiver.miracast.UibcBridge.mouseButton(event.actionButton, true)
                }
                MotionEvent.ACTION_BUTTON_RELEASE -> {
                    mouseButtonDown = false
                    com.cognizaunce.miracastreceiver.miracast.UibcBridge.mouseButton(event.actionButton, false)
                }
            }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Send remote/keyboard keys back to the source (UIBC HIDC)
        if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
            com.cognizaunce.miracastreceiver.miracast.UibcBridge.key(
                event.keyCode, event.action == KeyEvent.ACTION_DOWN
            )
        }
        // Mirror/image mode: OK or up/down shows and focuses the rotate button; OK again rotates
        if (event.action == KeyEvent.ACTION_DOWN && !isDialogShowing && usesRotateOverlay() &&
            event.keyCode in ROTATE_REVEAL_KEYS) {
            val alreadyFocused = btnRotateOverlay.visibility == View.VISIBLE && btnRotateOverlay.isFocused
            showRotateButton(focus = true)
            if (!alreadyFocused) return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && !isDialogShowing) {
            // Mirroring/Miracast has no controls; INFO / MENU is the only way to the info panel
            if (event.keyCode == KeyEvent.KEYCODE_INFO || event.keyCode == KeyEvent.KEYCODE_MENU) {
                toggleStreamInfo()
                return true
            }
            // Back closes the panel first, not playback
            if (event.keyCode == KeyEvent.KEYCODE_BACK && isStreamInfoVisible) {
                hideStreamInfo()
                return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && !isCurrentImage() && !isDialogShowing) {
            val isForwardKey = event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
            val isRewindKey = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND
            if (isForwardKey || isRewindKey) {
                val isHardwareSeekKey = event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND ||
                    event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                val inSeekMode = SystemClock.elapsedRealtime() - lastSeekPressAt <= SEEK_ACCEL_WINDOW_MS
                // Arrow keys seek only when the OSD is hidden or a seek is in progress;
                // otherwise they move focus (like Kodi).
                if (isHardwareSeekKey || inSeekMode || !isControllerVisible) {
                    handleSeekPress(forward = isForwardKey)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleIntent(intent: Intent?) {
        val nextSession = intent?.getLongExtra(PlaybackSessions.EXTRA_SESSION, -1L) ?: -1L
        if (nextSession != -1L && !PlaybackSessions.isCurrent(nextSession)) {
            if (playbackSessionId == -1L) finish()
            return
        }
        playbackSessionId = nextSession
        if (nextSession != -1L) PlaybackSessions.bind(nextSession) {
            stopPlayback(endCastSession = true, releaseDlnaMedia = true)
            player?.clearMediaItems()
            updatePublishedMirrorSurface(mirrorSurfaceToken, null, null)
            mirrorSurfaceView.visibility = View.GONE
            mirrorRotateLayer.visibility = View.GONE
            imageView.visibility = View.GONE
            finish() // A replacement gets a fresh player and Surface publisher.
        }
        findViewById<SubtitleView>(R.id.airplay_subtitles).apply {
            setCues(emptyList())
            visibility = View.GONE
        }
        val nextCastToken = if (intent?.getStringExtra(EXTRA_SOURCE_TYPE) == "CAST")
            intent.getStringExtra(CastPlayerBridge.TOKEN) else null
        if (castToken != null && castToken != nextCastToken) reportCastState("IDLE", "INTERRUPTED", endSession = true)
        if (castToken == null && nextCastToken != null) reportPlaybackStopped()
        // Stop the old media before assigning the new load token: its callbacks must not
        // report IDLE/ERROR against the next Cast LOAD.
        if (castToken != null || nextCastToken != null) {
            castToken = null
            player?.stop()
            player?.clearMediaItems()
        }
        castToken = nextCastToken
        castIdleReason = null
        castStoppedBySender = false
        // New casts start at 0°
        rotationDegrees = 0
        manualRotationDegrees = 0
        autoRotationDegrees = 0
        cropSession++
        mirrorContent = RectF(0f, 0f, 1f, 1f)
        cropCandidate = null
        cropConfirmations = 0
        lastCropSampleAt = 0L
        // Activity may be reused: also clear the old TextureView transform and output.
        mirrorRotateTexture.setTransform(Matrix())
        mirrorRotateLayer.visibility = View.GONE
        exoRotateTexture?.setTransform(Matrix())
        exoRotateTexture?.let { player?.clearVideoTextureView(it) }
        exoRotateLayer?.visibility = View.GONE
        playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        (playerView.videoSurfaceView as? SurfaceView)?.let { player?.setVideoSurfaceView(it) }
        resetImageRotation()
        updateMirrorSurfaceTarget()
        if (intent?.getStringExtra(EXTRA_SOURCE_TYPE) == "MIRACAST") {
            manualRotationDegrees = com.cognizaunce.miracastreceiver.util.AppSettings.getMiracastManualRotation(this)
            startMiracastPlayback(intent.getIntExtra(EXTRA_RTP_PORT, 0), intent.getStringExtra(EXTRA_SESSION_ID))
            updatePointerVisibility()
            return
        }

        if (intent?.getBooleanExtra(EXTRA_IS_AIRPLAY_MIRROR, false) == true) {
            manualRotationDegrees = com.cognizaunce.miracastreceiver.util.AppSettings.getAirPlayManualRotation(this)
            startAirPlayMirrorPlayback()
            updatePointerVisibility()
            return
        }

        val list = intent?.getStringArrayListExtra(EXTRA_MEDIA_URIS)
            ?: intent?.getStringExtra(EXTRA_MEDIA_URI)?.let { arrayListOf(it) }
            ?: arrayListOf()
        val titles = intent?.getStringArrayListExtra(EXTRA_MEDIA_TITLES)
            ?: intent?.getStringExtra(EXTRA_MEDIA_TITLE)?.let { arrayListOf(it) }
            ?: arrayListOf()

        playlist = list.filter { it.isNotBlank() }
        playlistTitles = titles
        currentIndex = intent?.getIntExtra(EXTRA_START_INDEX, 0)?.coerceIn(0, (playlist.size - 1).coerceAtLeast(0)) ?: 0

        if (playlist.isNotEmpty()) {
            playCurrent()
        }
        updatePointerVisibility()
    }

    private fun playCurrent() {
        imageLoadJob?.cancel()
        slideJob?.cancel()
        mediaUri = playlist.getOrNull(currentIndex)
        mediaTitle = playlistTitles.getOrNull(currentIndex) ?: getString(R.string.title_dlna_indexed, currentIndex + 1, playlist.size)
        tvTitle.text = mediaTitle
        val uri = mediaUri ?: return
        if (castToken == null && isImageUri(uri)) {
            showImage(uri)
        } else {
            playMedia(uri)
        }
    }

    private fun startAirPlayMirrorPlayback() {
        Timber.i("Starting AirPlay mirror playback")
        isAirPlayMirrorSession = true
        isMiracastSession = false
        streamInfoTracker.reset()
        screenOnSessionActive = true
        updateScreenOn()
        stopImageSlideShow()
        player?.clearVideoSurface()
        player?.pause()
        playerView.player = null
        playerView.visibility = View.GONE
        mirrorSurfaceView.visibility = View.VISIBLE
        imageView.visibility = View.GONE
        tvTitle.text = getString(R.string.title_iphone_mirror)
        tvStatus.text = getString(R.string.status_receiving_iphone)
        tvError.visibility = View.GONE
        updateBufferingState(false)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

        publishMirrorSurface()
        applyRotation()
        showRotateButton(focus = false)
    }

    /**
     * Publish the mirror SurfaceView's Surface to the decoder. Shared by AirPlay mirroring and Miracast,
     * both shown directly by the decoder, without ExoPlayer.
     *
     * The Surface is destroyed in the background and recreated after, so track it
     * and clear it, or the decoder writes to a dead one (black screen).
     */
    private fun publishMirrorSurface() {
        val waitingText = getString(
            if (isMiracastSession) R.string.status_waiting_windows else R.string.status_waiting_airplay
        )
        val activeText = getString(
            if (isMiracastSession) R.string.status_receiving_windows else R.string.status_receiving_iphone
        )

        fun publish(holder: SurfaceHolder) {
            mirrorHolderSurface = holder.surface.takeIf { it.isValid }
            updateMirrorSurfaceTarget()
            Timber.i("Mirror surface ${if (mirrorSurface == null) "not ready" else "ready"}")
            tvStatus.text = if (mirrorSurface == null) waitingText else activeText
        }

        mirrorSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = publish(holder)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = publish(holder)
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                Timber.i("Mirror surface destroyed")
                mirrorHolderSurface = null
                updateMirrorSurfaceTarget()
            }
        })
        mirrorSurfaceView.post { publish(mirrorSurfaceView.holder) }
        startMirrorAspectFitUpdates()
    }

    private fun startMirrorAspectFitUpdates() {
        mirrorAspectJob?.cancel()
        mirrorAspectJob = lifecycleScope.launch {
            var lastW = 0
            var lastH = 0
            var lastParentW = 0
            var lastParentH = 0
            while (isActive) {
                sampleMirrorContent()
                val videoW = StreamStats.videoWidth
                val videoH = StreamStats.videoHeight
                // Rotation swaps the parent's width/height; refit
                val parent = mirrorSurfaceView.parent as? View
                val parentW = parent?.width ?: 0
                val parentH = parent?.height ?: 0
                // Record the size only after a successful fit: a leftover size is read before layout,
                // while the parent is 0x0, and would block the retry (stretched picture).
                if (videoW > 0 && videoH > 0 &&
                    (videoW != lastW || videoH != lastH || parentW != lastParentW || parentH != lastParentH) &&
                    fitMirrorSurface(videoW, videoH)) {
                    lastW = videoW
                    lastH = videoH
                    lastParentW = parentW
                    lastParentH = parentH
                    applyRotation()
                }
                delay(300)
            }
        }
    }

    /** Fit the mirror Surface to the video ratio; false before layout (caller retries). */
    private fun fitMirrorSurface(videoW: Int, videoH: Int): Boolean {
        val parent = mirrorSurfaceView.parent as? View ?: return false
        val parentW = parent.width
        val parentH = parent.height
        if (parentW <= 0 || parentH <= 0) return false

        val videoAspect = videoW.toFloat() / videoH.toFloat()
        val parentAspect = parentW.toFloat() / parentH.toFloat()
        val (targetW, targetH) = if (videoAspect > parentAspect) {
            parentW to (parentW / videoAspect).toInt()
        } else {
            (parentH * videoAspect).toInt() to parentH
        }

        mirrorSurfaceView.layoutParams = mirrorSurfaceView.layoutParams.apply {
            width = targetW.coerceAtLeast(1)
            height = targetH.coerceAtLeast(1)
        }
        Timber.i("AirPlay mirror aspect-fit: video=${videoW}x$videoH view=${targetW}x$targetH parent=${parentW}x$parentH")
        return true
    }

    /**
     * Miracast display. RTP, TS demuxing and decoding are in
     * [com.cognizaunce.miracastreceiver.miracast.WfdServer]; this only provides the mirror
     * Surface, like AirPlay mirroring.
     *
     * Bypasses ExoPlayer: buffering and clock sync add seconds (10+ in tests);
     * a second screen needs decode on arrival, show at once.
     */
    private fun startMiracastPlayback(rtpPort: Int, sessionId: String?) {
        Timber.i("Starting Miracast display: rtpPort=$rtpPort session=$sessionId")
        isMiracastSession = true
        isAirPlayMirrorSession = false
        streamInfoTracker.reset()
        screenOnSessionActive = true
        updateScreenOn()
        stopImageSlideShow()

        player?.clearVideoSurface()
        player?.pause()
        playerView.player = null
        playerView.visibility = View.GONE
        imageView.visibility = View.GONE
        mirrorSurfaceView.visibility = View.VISIBLE
        tvTitle.text = getString(R.string.title_windows_display)
        tvStatus.text = getString(R.string.status_receiving_windows)
        tvError.visibility = View.GONE
        updateBufferingState(false)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

        publishMirrorSurface()
        applyRotation()
        showRotateButton(focus = false)
    }

    private fun playMedia(uri: String) {
        Timber.i("Playing media: $uri")
        isMiracastSession = false
        isAirPlayMirrorSession = false
        screenOnSessionActive = true
        streamInfoTracker.reset()
        stopImageSlideShow()
        imageView.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        hideRotateButton()
        applyRotation()

        try {
            // The same activity can receive a new intent from another cast protocol.
            val isDlna = intent.getStringExtra(EXTRA_SOURCE_TYPE) == "DLNA"
            if (usingSoftwareAvc || usingDlnaDataSource != isDlna) {
                initPlayer()
                applyRotation()
            }
            tvError.visibility = View.GONE
            updateBufferingState(true)

            // Media type from the URI
            val mediaItem = createMediaItem(uri)

            val items = playlist.mapIndexedNotNull { index, itemUri ->
                if (!isImageUri(itemUri)) {
                    createMediaItem(itemUri).also { if (index == currentIndex) mediaUri = itemUri }
                } else null
            }
            if (playlist.size > 1 && items.isNotEmpty()) {
                val videoIndex = playlist.take(currentIndex + 1).count { !isImageUri(it) } - 1
                player?.setMediaItems(items, videoIndex.coerceAtLeast(0), 0L)
            } else {
                player?.setMediaItem(mediaItem)
            }
            player?.prepare()
            if (castToken != null) {
                player?.seekTo(intent.getLongExtra(CastPlayerBridge.POSITION, 0))
                player?.volume = intent.getFloatExtra(CastPlayerBridge.VOLUME, 1f).coerceIn(0f, 1f)
                player?.playWhenReady = intent.getBooleanExtra(CastPlayerBridge.AUTOPLAY, true)
                reportCastState()
            } else player?.play()
            updateScreenOn()
        } catch (e: Exception) {
            screenOnSessionActive = false
            updateScreenOn()
            castIdleReason = "ERROR"
            reportCastState("IDLE")
            Timber.e(e, "Error playing media")
            showPlaybackError(e.message)
            tvError.visibility = View.VISIBLE
            updateBufferingState(false)
        }
    }

    private fun isDlnaAvcDecoderError(error: PlaybackException): Boolean {
        if (intent.getStringExtra(EXTRA_SOURCE_TYPE) != "DLNA" || error !is ExoPlaybackException) {
            return false
        }
        return error.type == ExoPlaybackException.TYPE_RENDERER &&
            error.rendererFormat?.sampleMimeType == MimeTypes.VIDEO_H264 &&
            (error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED)
    }

    private fun retryWithSoftwareAvc(failedPlayer: ExoPlayer, error: PlaybackException): Boolean {
        if (usingSoftwareAvc || !screenOnSessionActive || failedPlayer.mediaItemCount == 0) return false
        val decoderAvailable = runCatching {
            MediaCodecSelector.DEFAULT.getDecoderInfos(MimeTypes.VIDEO_H264, false, false)
                .any { it.softwareOnly }
        }.onFailure { Timber.w(it, "Could not query AVC software decoders") }.getOrDefault(false)
        if (!decoderAvailable) return false

        val failedIntent = intent
        // Release and rebuild outside the old player's listener callback.
        return playerView.post {
            if (player !== failedPlayer || intent !== failedIntent || failedPlayer.playerError !== error ||
                !screenOnSessionActive || isFinishing || isDestroyed
            ) return@post

            val items = List(failedPlayer.mediaItemCount) { failedPlayer.getMediaItemAt(it) }
            val index = failedPlayer.currentMediaItemIndex
            val position = if (failedPlayer.isCurrentMediaItemSeekable && !failedPlayer.isCurrentMediaItemLive) {
                failedPlayer.currentPosition
            } else C.TIME_UNSET
            val playWhenReady = failedPlayer.playWhenReady
            Timber.i("Retrying DLNA AVC playback with a system software decoder")
            try {
                initPlayer(softwareAvc = true)
                player?.apply {
                    setMediaItems(items, index, position)
                    this.playWhenReady = playWhenReady
                    prepare()
                }
                applyRotation()
            } catch (e: Exception) {
                Timber.e(e, "Could not restart DLNA playback with software AVC")
                updateBufferingState(false)
                showPlaybackError(getString(R.string.error_dlna_avc_decode))
                tvError.visibility = View.VISIBLE
            }
        }
    }

    private fun showPlaybackError(message: String?) {
        tvStatus.text = getString(R.string.status_playback_error)
        tvError.text = getString(R.string.error_playback_detail, message ?: getString(R.string.error_unknown))
    }

    private fun createMediaItem(uri: String): MediaItem {
        castToken?.let { token ->
            return MediaItem.Builder().setMediaId(token).setUri(uri)
                .setMimeType(intent.getStringExtra(CastPlayerBridge.MIME)).build()
        }
        // Detect HLS streams
        val isHls = uri.contains(".m3u8") || uri.contains("/playlist/m3u8")

        return if (isHls) {
            // HLS: set the MIME type
            MediaItem.Builder()
                .setUri(uri)
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .build()
        } else {
            // Others: ExoPlayer detects
            MediaItem.fromUri(uri)
        }
    }

    private fun showImage(uri: String) {
        Timber.i("Showing image: $uri")
        isMiracastSession = false
        isAirPlayMirrorSession = false
        screenOnSessionActive = true
        player?.pause()
        playerView.visibility = View.GONE
        imageView.visibility = View.VISIBLE
        updateScreenOn()
        tvError.visibility = View.GONE
        tvStatus.text = getString(R.string.status_showing_image)
        updateBufferingState(true)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
        applyRotation()
        showRotateButton(focus = false)

        imageLoadJob = lifecycleScope.launch {
            try {
                // BitmapFactory is blocking. Cancel queued loads and never decode
                // multiple full-resolution photos in parallel on low-memory TVs.
                val bitmap = imageDecodeLock.withLock {
                    withContext(Dispatchers.IO) {
                        if (uri.startsWith("http://") || uri.startsWith("https://")) {
                            URL(uri).openConnection().apply {
                                connectTimeout = 5_000
                                readTimeout = 10_000
                            }.getInputStream().use { BitmapFactory.decodeStream(it) }
                        } else {
                            contentResolver.openInputStream(Uri.parse(uri))?.use { BitmapFactory.decodeStream(it) }
                        }
                    }
                }
                updateBufferingState(false)
                if (bitmap != null) {
                    imageView.setImageBitmap(bitmap)
                    adaptOrientationToImage(bitmap.width, bitmap.height)
                    imageView.post { applyRotation() }
                    startImageSlideShow()
                } else {
                    throw IllegalArgumentException(getString(R.string.error_image_decode))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                screenOnSessionActive = false
                updateScreenOn()
                Timber.e(e, "Error showing image")
                updateBufferingState(false)
                tvStatus.text = getString(R.string.status_image_error)
                tvError.text = getString(R.string.error_image_detail, e.message ?: getString(R.string.error_unknown))
                tvError.visibility = View.VISIBLE
            }
        }
    }

    private fun startImageSlideShow() {
        if (playlist.count { isImageUri(it) } <= 1) return
        slideJob?.cancel()
        slideJob = lifecycleScope.launch {
            while (isActive && isCurrentImage()) {
                delay(IMAGE_SLIDE_INTERVAL_MS)
                playNextOrFinish(loopImages = true)
            }
        }
    }

    private fun stopImageSlideShow() {
        slideJob?.cancel()
        slideJob = null
        if (isCurrentImage()) tvStatus.text = getString(R.string.status_slideshow_paused)
    }

    private fun playNextOrFinish(loopImages: Boolean = false) {
        if (playlist.isEmpty()) return
        if (currentIndex < playlist.lastIndex) {
            currentIndex++
            playCurrent()
        } else if (loopImages) {
            currentIndex = 0
            playCurrent()
        } else {
            updateBufferingState(false)
            reportPlaybackStopped()
        }
    }

    private fun isCurrentImage(): Boolean = mediaUri?.let { isImageUri(it) } == true

    private fun updateBufferingState(isBuffering: Boolean) {
        progressBar.visibility = if (isBuffering) View.VISIBLE else View.GONE
        bufferingIndicator.visibility = if (isBuffering) View.VISIBLE else View.GONE
    }

    // ─── Stream info panel ───────────────────────────────────────────────────
    /** Toggle the panel. Mirroring/Miracast has no controls, so INFO / MENU only. */
    private fun toggleStreamInfo() {
        if (isStreamInfoVisible) hideStreamInfo() else showStreamInfo()
    }

    private fun showStreamInfo() {
        isStreamInfoVisible = true
        streamInfoTracker.reset()
        tvStreamInfo.text = buildStreamInfoText()
        tvStreamInfo.visibility = View.VISIBLE
        streamInfoJob?.cancel()
        streamInfoJob = lifecycleScope.launch {
            while (isActive) {
                delay(1000)
                tvStreamInfo.text = buildStreamInfoText()
            }
        }
    }

    private fun hideStreamInfo() {
        isStreamInfoVisible = false
        streamInfoJob?.cancel()
        streamInfoJob = null
        tvStreamInfo.visibility = View.GONE
    }

    private fun buildStreamInfoText(): String = when {
        isAirPlayMirrorSession -> buildAirPlayStreamInfo()
        isMiracastSession -> buildMiracastStreamInfo()
        else -> buildExoPlayerStreamInfo()
    }

    /** DLNA / network playback: resolution, fps, bitrate from the track; speed from the bandwidth estimate. */
    private fun buildExoPlayerStreamInfo(): String {
        val currentPlayer = player
        val format = currentPlayer?.videoFormat
        val videoSize = currentPlayer?.videoSize
        val bitrateBps = listOfNotNull(format?.bitrate, format?.averageBitrate, format?.peakBitrate)
            .firstOrNull { it != Format.NO_VALUE }?.toLong() ?: 0L
        return streamInfoLines(
            resolution = StreamInfoTracker.formatResolution(videoSize?.width ?: 0, videoSize?.height ?: 0),
            codec = StreamInfoTracker.formatCodec(format?.sampleMimeType),
            fps = StreamInfoTracker.formatFps(format?.frameRate ?: 0f),
            bitrate = StreamInfoTracker.formatBitrate(bitrateBps),
            speed = StreamInfoTracker.formatSpeed(bandwidthEstimateBps / 8)
        )
    }

    /** AirPlay mirroring: bitrate is video only; speed includes audio. */
    private fun buildAirPlayStreamInfo(): String {
        val videoBytes = StreamStats.videoBytesTotal
        val totalBytes = videoBytes + StreamStats.audioBytesTotal
        val sample = streamInfoTracker.sample(totalBytes, StreamStats.videoFramesTotal)
        // Video bitrate = total prorated by this sample's video/total bytes
        val videoShare = if (totalBytes > 0) videoBytes.toDouble() / totalBytes else 1.0
        return streamInfoLines(
            resolution = StreamInfoTracker.formatResolution(StreamStats.videoWidth, StreamStats.videoHeight),
            codec = StreamInfoTracker.formatCodec(StreamStats.videoCodec),
            fps = StreamInfoTracker.formatFps(sample.fps.toFloat()),
            bitrate = StreamInfoTracker.formatBitrate((sample.bitrateBps * videoShare).toLong()),
            speed = StreamInfoTracker.formatSpeed(sample.bytesPerSec)
        )
    }

    /**
     * Miracast (no ExoPlayer): resolution from the decoder ([StreamStats], via
     * VideoDecoder), bitrate and speed from [RtpReceiver] totals.
     * No fps yet: no frame counter in the decode path.
     */
    private fun buildMiracastStreamInfo(): String {
        val sample = streamInfoTracker.sample(RtpReceiver.active?.bytesReceived ?: 0L, 0L)
        return streamInfoLines(
            resolution = StreamInfoTracker.formatResolution(StreamStats.videoWidth, StreamStats.videoHeight),
            codec = StreamInfoTracker.formatCodec("video/avc"),
            fps = StreamInfoTracker.formatFps(0f),
            bitrate = StreamInfoTracker.formatBitrate(sample.bitrateBps),
            speed = StreamInfoTracker.formatSpeed(sample.bytesPerSec)
        )
    }

    private fun streamInfoLines(
        resolution: String,
        codec: String,
        fps: String,
        bitrate: String,
        speed: String
    ): String {
        val (displayW, displayH) = currentDisplaySize()
        val rows = listOf(
            getString(R.string.info_source_resolution) to resolution,
            getString(R.string.info_display_resolution) to StreamInfoTracker.formatResolution(displayW, displayH),
            getString(R.string.info_codec) to codec,
            getString(R.string.info_frame_rate) to fps,
            getString(R.string.info_bitrate) to bitrate,
            getString(R.string.info_network_speed) to speed
        )
        // Label lengths vary by language; align values to the longest
        val columns = rows.maxOf { StreamInfoTracker.labelWidth(it.first) } + 2
        return rows.joinToString("\n", prefix = getString(R.string.info_title) + "\n") { (label, value) ->
            StreamInfoTracker.padLabel(label, columns) + value
        }
    }

    /**
     * Rendered size on screen, in pixels.
     * PlayerView fits its content frame to the source ratio, so black bars are excluded;
     * mirroring uses the Surface from [fitMirrorSurface]. Screen size before layout.
     */
    private fun currentDisplaySize(): Pair<Int, Int> {
        val renderView = if (isAirPlayMirrorSession) mirrorSurfaceView else playerView.videoSurfaceView
        val width = renderView?.width ?: 0
        val height = renderView?.height ?: 0
        if (width > 0 && height > 0) return width to height
        val metrics = resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun showQualityDialog() {
        val labels = arrayOf(
            getString(R.string.quality_auto),
            getString(R.string.quality_480),
            getString(R.string.quality_720),
            getString(R.string.quality_1080),
            getString(R.string.quality_original)
        )
        val heights = intArrayOf(QUALITY_AUTO, 480, 720, 1080, Int.MAX_VALUE)
        val checked = heights.indexOf(qualityHeight).takeIf { it >= 0 } ?: 0
        isDialogShowing = true
        AlertDialog.Builder(this)
            .setTitle(R.string.quality_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                qualityHeight = heights[which]
                applyQuality(qualityHeight)
                dialog.dismiss()
            }
            .setOnDismissListener { isDialogShowing = false }
            .show()
    }

    private fun applyQuality(height: Int) {
        val builder = trackSelector?.buildUponParameters() ?: return
        when (height) {
            QUALITY_AUTO -> builder.clearVideoSizeConstraints()
            Int.MAX_VALUE -> builder.setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
            else -> builder.setMaxVideoSize(Int.MAX_VALUE, height)
        }
        trackSelector?.setParameters(builder)
        tvStatus.text = getString(
            R.string.status_quality,
            if (height == QUALITY_AUTO) getString(R.string.quality_auto) else "${height}p"
        )
    }

    private fun showSpeedDialog() {
        val labels = arrayOf("0.5x", "0.75x", "1.0x", "1.25x", "1.5x", "2.0x")
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        isDialogShowing = true
        AlertDialog.Builder(this)
            .setTitle(R.string.speed_title)
            .setItems(labels) { _, which ->
                player?.setPlaybackSpeed(speeds[which])
                currentSpeed = speeds[which]
                tvStatus.text = getString(R.string.status_speed, labels[which])
            }
            .setOnDismissListener { isDialogShowing = false }
            .show()
    }

    private fun adaptOrientationToVideo() {
        // TVs stay landscape; portrait video is centered.
        // Not following video orientation avoids Surface rebuilds (rebuffering/black screen).
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    private fun adaptOrientationToImage(width: Int, height: Int) {
        requestedOrientation = if (width >= height) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
    }

    /**
     * Rotate 90° clockwise per press, back to 0° after a full turn.
     * Picture only, so it works on TVs (which ignore orientation requests).
     */
    private fun rotateClockwise() {
        manualRotationDegrees = (manualRotationDegrees + 90) % 360
        Timber.i("Manual rotation offset -> $manualRotationDegrees°")
        applyRotation()
    }

    /** Apply [rotationDegrees] for the current mode; also called on size changes, so idempotent. */
    private fun applyRotation() {
        autoRotateToFit = com.cognizaunce.miracastreceiver.util.AppSettings.isAutoRotateToFit(this)
        if (autoRotateToFit && (isMirrorSession() || !isCurrentImage())) {
            val content = findViewById<View>(android.R.id.content)
            val size = player?.videoSize
            val w = if (isMirrorSession()) StreamStats.videoWidth.toFloat() * activeMirrorCrop().width()
                else (size?.width ?: 0) * (size?.pixelWidthHeightRatio ?: 1f)
            val h = if (isMirrorSession()) StreamStats.videoHeight * activeMirrorCrop().height() else (size?.height ?: 0).toFloat()
            if (w > 0 && h > 0 && content.width > 0 && content.height > 0) {
                val targetRotation = if ((w > h) != (content.width > content.height)) 90 else 0
                if (autoRotationDegrees != targetRotation) {
                    Timber.i("Auto rotation: video=${w}x$h screen=${content.width}x${content.height} -> $targetRotation")
                    autoRotationDegrees = targetRotation
                }
            }
        } else {
            autoRotationDegrees = 0
        }
        rotationDegrees = (autoRotationDegrees + manualRotationDegrees) % 360
        if (isAirPlayMirrorSession && com.cognizaunce.miracastreceiver.util.AppSettings.setAirPlayRotation(
                this, manualRotationDegrees, rotationDegrees)) {
            Toast.makeText(this, R.string.airplay_resolution_reconnect, Toast.LENGTH_LONG).show()
        }
        if (isMiracastSession && com.cognizaunce.miracastreceiver.util.AppSettings.setMiracastRotation(
                this, manualRotationDegrees, rotationDegrees)) {
            Toast.makeText(this, R.string.miracast_resolution_reconnect, Toast.LENGTH_LONG).show()
        }
        when {
            isMirrorSession() -> applyMirrorRotation()
            isCurrentImage() -> applyImageRotation()
            else -> applyExoRotation()
        }
        // Restore the old mode so its transform does not carry over
        if (!isMirrorSession()) setMirrorRotateLayerVisible(false)
        if (!isCurrentImage() || isMirrorSession()) resetImageRotation()
    }

    private fun applyMirrorRotation() {
        val needsTexture = rotationDegrees != 0 || activeMirrorCrop().width() < 0.99f
        setMirrorRotateLayerVisible(needsTexture)
        if (needsTexture) {
            setTextureRotation(mirrorRotateTexture, StreamStats.videoWidth, StreamStats.videoHeight)
        }
    }

    private fun setMirrorRotateLayerVisible(visible: Boolean) {
        val target = if (visible) View.VISIBLE else View.GONE
        if (mirrorRotateLayer.visibility != target) mirrorRotateLayer.visibility = target
        updateMirrorSurfaceTarget()
    }

    /**
     * Decoder's target Surface: TextureView when rotated (supports transforms),
     * SurfaceView at 0° (hardware layer, smooth 4K on TVs). The decoder switches
     * in place (see VideoDecoder.switchOutputSurface).
     */
    private fun updateMirrorSurfaceTarget() {
        if (surfacePublisherStopped || isFinishing) return
        // A new TextureView needs one drawn frame before its SurfaceTexture is ready; use SurfaceView until then.
        // Never publish null: the decoder would rebuild and wait for the next keyframe,
        // maybe black for long on a static picture.
        val useTexture = isMirrorSession() && (rotationDegrees != 0 || activeMirrorCrop().width() < 0.99f) && mirrorTextureSurface != null
        val source = when {
            isAirPlayMirrorSession -> MirrorSurfaceSource.AIRPLAY
            isMiracastSession -> MirrorSurfaceSource.MIRACAST
            else -> null
        }
        val target = if (source == null) null else if (useTexture) mirrorTextureSurface else mirrorHolderSurface
        if (target !== mirrorSurface) {
            Timber.i("Mirror render target -> ${if (useTexture) "TextureView" else "SurfaceView"} (${if (target == null) "not ready" else "ready"})")
        }
        updatePublishedMirrorSurface(mirrorSurfaceToken, target, source)
    }

    private fun applyExoRotation() {
        val currentPlayer = player ?: return
        // The overlay is inside PlayerView's content frame. Fill the screen first when rotating,
        // or portrait video is shrunk twice.
        val resizeMode = if (rotationDegrees == 0) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
        if (playerView.resizeMode != resizeMode) playerView.resizeMode = resizeMode
        if (rotationDegrees == 0) {
            if (exoRotateLayer?.visibility == View.VISIBLE) {
                exoRotateLayer?.visibility = View.GONE
                exoRotateTexture?.let { currentPlayer.clearVideoTextureView(it) }
                (playerView.videoSurfaceView as? SurfaceView)?.let { currentPlayer.setVideoSurfaceView(it) }
            }
            return
        }
        val texture = exoRotateTexture ?: createExoRotateLayer() ?: return
        if (exoRotateLayer?.visibility != View.VISIBLE) {
            exoRotateLayer?.visibility = View.VISIBLE
            currentPlayer.setVideoTextureView(texture)
        }
        val size = currentPlayer.videoSize
        setTextureRotation(texture, (size.width * size.pixelWidthHeightRatio).toInt(), size.height)
    }

    /** Black TextureView in PlayerView's overlay (above video, below controls) for the rotated picture. */
    private fun createExoRotateLayer(): TextureView? {
        val overlay = playerView.overlayFrameLayout ?: return null
        val texture = TextureView(this)
        val layer = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            visibility = View.GONE
            addView(texture, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        // Recompute after size changes (rotation, first layout)
        texture.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (rotationDegrees != 0) applyRotation() }
        overlay.addView(layer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        exoRotateLayer = layer
        exoRotateTexture = texture
        return texture
    }

    /**
     * TextureView stretches by default. Restore the video's size, rotate around the center,
     * then scale to fit: fitCenter + rotation.
     */
    private fun setTextureRotation(texture: TextureView, videoW: Int, videoH: Int) {
        val viewW = texture.width.toFloat()
        val viewH = texture.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return
        val w = if (videoW > 0) videoW.toFloat() else viewW
        val h = if (videoH > 0) videoH.toFloat() else viewH
        val crop = if (texture === mirrorRotateTexture) activeMirrorCrop() else RectF(0f, 0f, 1f, 1f)
        applyVideoTextureTransform(texture, videoW, videoH, rotationDegrees,
            VideoContent(crop.left, crop.top, crop.right, crop.bottom))
    }

    /** Rotate the ImageView; at 90°/270° rescale to show the whole image. */
    private fun applyImageRotation() {
        val drawable = imageView.drawable
        val viewW = imageView.width.toFloat()
        val viewH = imageView.height.toFloat()
        var scale = 1f
        if (drawable != null && viewW > 0f && viewH > 0f && rotationDegrees % 180 != 0) {
            val iw = drawable.intrinsicWidth.toFloat()
            val ih = drawable.intrinsicHeight.toFloat()
            if (iw > 0f && ih > 0f) {
                val fitNormal = minOf(viewW / iw, viewH / ih)
                val fitRotated = minOf(viewW / ih, viewH / iw)
                scale = fitRotated / fitNormal
            }
        }
        imageView.rotation = rotationDegrees.toFloat()
        imageView.scaleX = scale
        imageView.scaleY = scale
    }

    private fun resetImageRotation() {
        if (imageView.rotation != 0f || imageView.scaleX != 1f) {
            imageView.rotation = 0f
            imageView.scaleX = 1f
            imageView.scaleY = 1f
        }
    }

    private fun isMirrorSession() = isAirPlayMirrorSession || isMiracastSession

    /**
     * Hide the local pointer only for a foreground Miracast session whose UIBC
     * connection is actually active. AirPlay/DLNA/Miracast-without-UIBC keep the
     * normal cursor, and disabling/disconnecting UIBC restores it.
     */
    private fun updatePointerVisibility() {
        if (isDestroyed) return
        val hide = isMiracastSession && isPlayerVisible &&
            com.cognizaunce.miracastreceiver.miracast.UibcBridge.sender?.connected == true
        runCatching {
            val decor = window?.decorView
            val content = findViewById<View>(android.R.id.content)
            if (hide) {
                val nullIcon = android.view.PointerIcon.getSystemIcon(
                    this, android.view.PointerIcon.TYPE_NULL
                )
                decor?.pointerIcon = nullIcon
                content?.pointerIcon = nullIcon
            } else {
                decor?.pointerIcon = decorDefaultPointerIcon
                content?.pointerIcon = contentDefaultPointerIcon
            }
        }
    }

    private fun activeMirrorCrop(): RectF =
        if (isMirrorSession() && (autoRotateToFit || manualRotationDegrees != 0)) mirrorContent else RectF(0f, 0f, 1f, 1f)

    /** PixelCopy reads the Surface buffer before the TextureView's display transform.
     * AirPlay also embeds portrait content in a landscape frame with side bars. */
    private fun sampleMirrorContent() {
        if (Build.VERSION.SDK_INT < 24 || !isMirrorSession() ||
            (!com.cognizaunce.miracastreceiver.util.AppSettings.isAutoRotateToFit(this) && manualRotationDegrees == 0) || cropCopyPending) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastCropSampleAt < 1000) return
        val surface = mirrorSurface?.takeIf { it.isValid } ?: return
        lastCropSampleAt = now
        val session = cropSession
        val bitmap = Bitmap.createBitmap(192, 108, Bitmap.Config.ARGB_8888)
        cropCopyPending = true
        try {
            PixelCopy.request(surface, bitmap, { result ->
                cropCopyPending = false
                try {
                    if (result == PixelCopy.SUCCESS && session == cropSession && !isDestroyed && isMirrorSession()) {
                        detectMirrorContent(bitmap)
                    }
                } finally { bitmap.recycle() }
            }, Handler(Looper.getMainLooper()))
        } catch (_: IllegalArgumentException) {
            cropCopyPending = false
            bitmap.recycle()
        }
    }

    private fun detectMirrorContent(bitmap: Bitmap) {
        fun darkColumn(x: Int): Boolean {
            var lit = 0
            for (y in 0 until bitmap.height) {
                val pixel = bitmap.getPixel(x, y)
                if (maxOf((pixel shr 16) and 255, (pixel shr 8) and 255, pixel and 255) > 24) lit++
            }
            return lit <= 1
        }
        var left = 0
        var right = bitmap.width - 1
        while (left < right && darkColumn(left)) left++
        while (right > left && darkColumn(right)) right--
        val width = right - left + 1
        // Ignore all-black, very narrow or asymmetric frames; keep the last good result.
        if (width < bitmap.width / 5 || kotlin.math.abs(left - (bitmap.width - 1 - right)) > 6) {
            cropCandidate = null
            cropConfirmations = 0
            return
        }
        // Two-column margin; only clear black bars on both sides.
        val candidate = if (left >= 6 && bitmap.width - 1 - right >= 6)
            RectF((left - 2f) / bitmap.width, 0f, (right + 3f) / bitmap.width, 1f)
            else RectF(0f, 0f, 1f, 1f)
        val old = cropCandidate
        cropConfirmations = if (old != null && kotlin.math.abs(old.left - candidate.left) < 0.02f &&
            kotlin.math.abs(old.right - candidate.right) < 0.02f) cropConfirmations + 1 else 1
        cropCandidate = candidate
        if (cropConfirmations >= 3 && (kotlin.math.abs(mirrorContent.left - candidate.left) > 0.02f ||
                kotlin.math.abs(mirrorContent.right - candidate.right) > 0.02f)) {
            mirrorContent = candidate
            android.util.Log.i("MirrorContent", "${if (isAirPlayMirrorSession) "AirPlay" else "Miracast"} content detected: $candidate")
            applyRotation()
        }
    }


    /** Mirroring and images use a floating rotate button; video has one in its controls. */
    private fun usesRotateOverlay() = isMirrorSession() || isCurrentImage()

    /** Show the rotate button, auto-hide when idle. [focus]: remote OK rotates. */
    private fun showRotateButton(focus: Boolean) {
        if (!usesRotateOverlay()) return
        btnRotateOverlay.visibility = View.VISIBLE
        if (focus) btnRotateOverlay.requestFocus()
        rotateButtonHideJob?.cancel()
        rotateButtonHideJob = lifecycleScope.launch {
            delay(ROTATE_BUTTON_HIDE_DELAY_MS)
            btnRotateOverlay.visibility = View.GONE
        }
    }

    private fun hideRotateButton() {
        rotateButtonHideJob?.cancel()
        btnRotateOverlay.visibility = View.GONE
    }

    // Mirror/image mode: tap anywhere for the rotate button
    private fun logDispatchLag(event: MotionEvent) {
        val now = android.os.SystemClock.uptimeMillis()
        val lag = now - event.eventTime
        if (lag > 30 && now - lastLagLogMs > 2000) {
            lastLagLogMs = now
            android.util.Log.w("UibcMouse", "dispatch lag ${lag}ms action=${event.actionMasked}")
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // A touchscreen sink sends absolute touch input to the source; the local
        // UI still receives the event so playback controls keep working.
        if (com.cognizaunce.miracastreceiver.miracast.UibcBridge.sender != null &&
            ev.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
        ) {
            val w = window.decorView.width.coerceAtLeast(1)
            val h = window.decorView.height.coerceAtLeast(1)
            val nx = (ev.x / w * 32767f).toInt().coerceIn(0, 32767)
            val ny = (ev.y / h * 32767f).toInt().coerceIn(0, 32767)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                    com.cognizaunce.miracastreceiver.miracast.UibcBridge.touch(nx, ny, true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    com.cognizaunce.miracastreceiver.miracast.UibcBridge.touch(nx, ny, false)
            }
        }
        // A mouse with a button held is delivered as touch (DOWN/MOVE/UP), not
        // as generic motion. Forward that drag path to UIBC as well.
        if (com.cognizaunce.miracastreceiver.miracast.UibcBridge.sender != null &&
            ev.source and InputDevice.SOURCE_MOUSE == InputDevice.SOURCE_MOUSE
        ) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mouseButtonDown = true
                    com.cognizaunce.miracastreceiver.miracast.UibcBridge.mouseButton(
                        MotionEvent.BUTTON_PRIMARY, true
                    )
                    lastMouseX = ev.x
                    lastMouseY = ev.y
                }
                MotionEvent.ACTION_MOVE -> {
                    logDispatchLag(ev)
                    var fdx = ev.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
                    var fdy = ev.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
                    if (fdx == 0f && fdy == 0f) {
                        if (lastMouseX >= 0f) {
                            fdx = ev.x - lastMouseX
                            fdy = ev.y - lastMouseY
                        }
                        lastMouseX = ev.x
                        lastMouseY = ev.y
                    }
                    mouseAccX += fdx
                    mouseAccY += fdy
                    val dx = kotlin.math.round(mouseAccX).toInt()
                    val dy = kotlin.math.round(mouseAccY).toInt()
                    mouseAccX -= dx
                    mouseAccY -= dy
                    if (dx != 0 || dy != 0) {
                        com.cognizaunce.miracastreceiver.miracast.UibcBridge.mouse(dx, dy)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mouseButtonDown = false
                    com.cognizaunce.miracastreceiver.miracast.UibcBridge.mouseButton(
                        MotionEvent.BUTTON_PRIMARY, false
                    )
                }
            }
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) showRotateButton(focus = false)
        return super.dispatchTouchEvent(ev)
    }

    private fun registerControlReceiver() {
        val filter = IntentFilter().apply {
            addAction(ACTION_REPLACED)
            addAction(ACTION_PLAY)
            addAction(CastPlayerBridge.ACTION_COMMAND)
            addAction(ACTION_PAUSE)
            addAction(ACTION_STOP)
            addAction(ACTION_SEEK)
            addAction(ACTION_SET_VOLUME)
            addAction(ACTION_SET_PLAYLIST)
            addAction(ACTION_SET_SPEED)
            addAction(ACTION_SET_QUALITY_URL)
        }
        // As above: registerReceiver with flags is API 26+
        ContextCompat.registerReceiver(
            this, controlReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStart() {
        super.onStart()
        if (playbackSessionId != -1L && !PlaybackSessions.isCurrent(playbackSessionId)) return
        isPlayerVisible = true
        updatePointerVisibility()
        if (isCurrentImage()) startImageSlideShow() else {
            if (castToken == null) player?.play()
            startProgressUpdates()
        }
        if (isStreamInfoVisible) showStreamInfo()
        updateScreenOn()
    }

    override fun onStop() {
        isPlayerVisible = false
        updatePointerVisibility()
        updateScreenOn()
        super.onStop()
        if (isCurrentImage()) stopImageSlideShow() else player?.pause()
        stopProgressUpdates()
        // Keep isStreamInfoVisible to resume on return
        streamInfoJob?.cancel()
        streamInfoJob = null
        reportPlaybackPosition()
    }

    /** TV screensaver checks the window's keep-screen-on flag, not the decoder or Surface. */
    private fun updateScreenOn() {
        val current = player
        val playing = current != null && current.playerError == null && current.playWhenReady &&
            (current.playbackState == Player.STATE_BUFFERING || current.playbackState == Player.STATE_READY)
        val keepOn = isPlayerVisible && screenOnSessionActive &&
            (isMirrorSession() || isCurrentImage() || playing)
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun stopPlayback(endCastSession: Boolean = false, releaseDlnaMedia: Boolean = false) {
        screenOnSessionActive = false
        imageLoadJob?.cancel()
        stopImageSlideShow()
        stopProgressUpdates()
        mirrorAspectJob?.cancel()
        mirrorAspectJob = null
        updateScreenOn()
        player?.stop()
        reportPlaybackStopped(endCastSession, releaseDlnaMedia)
    }

    private fun startProgressUpdates() {
        stopProgressUpdates()
        progressUpdateJob = lifecycleScope.launch {
            while (isActive) {
                delay(1000)
                reportPlaybackPosition()
            }
        }
    }

    private fun stopProgressUpdates() {
        progressUpdateJob?.cancel()
        progressUpdateJob = null
    }

    private fun reportPlaybackPosition() {
        if (castToken != null) { reportCastState(); return }
        val sessionId = intent.getLongExtra(EXTRA_DLNA_SESSION_ID, -1L)
        if (sessionId == -1L) return
        val currentPlayer = player ?: return
        val position = currentPlayer.currentPosition
        val duration = currentPlayer.duration.takeIf { it > 0 } ?: 0L

        // Broadcast to update DLNA renderer state
        val intent = Intent("com.cognizaunce.miracastreceiver.ACTION_UPDATE_POSITION").apply {
            putExtra("position", position)
            putExtra("duration", duration)
            putExtra("is_playing", currentPlayer.isPlaying)
            putExtra(EXTRA_DLNA_SESSION_ID, sessionId)
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    /**
     * Exit or end on the TV: reset the DLNA renderer state,
     * or Emby thinks it is still playing and cannot stop or switch files.
     */
    private fun reportPlaybackStopped(endCastSession: Boolean = false, releaseDlnaMedia: Boolean = false) {
        if (castToken != null) {
            reportCastState("IDLE", castIdleReason ?: "CANCELLED", endSession = endCastSession)
            return
        }
        val sessionId = intent.getLongExtra(EXTRA_DLNA_SESSION_ID, -1L)
        if (sessionId == -1L) return
        val intent = Intent(ACTION_PLAYBACK_STOPPED).apply {
            putExtra(EXTRA_DLNA_SESSION_ID, sessionId)
            putExtra(EXTRA_RELEASE_DLNA_MEDIA, releaseDlnaMedia)
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    private fun reportCastState(forcedState: String? = null, reason: String? = null, endSession: Boolean = false) {
        val token = castToken ?: return
        val current = player
        if (forcedState == null && current?.currentMediaItem?.mediaId != token) return
        val state = forcedState ?: when {
            current?.playerError != null -> "IDLE"
            current?.playbackState == Player.STATE_ENDED -> "IDLE"
            current?.playbackState == Player.STATE_BUFFERING -> "BUFFERING"
            current?.playbackState == Player.STATE_READY -> if (current.playWhenReady) "PLAYING" else "PAUSED"
            else -> "IDLE"
        }
        if (reason != null) castIdleReason = reason
        else if (current?.playerError != null) castIdleReason = "ERROR"
        else if (current?.playbackState == Player.STATE_ENDED) castIdleReason = "FINISHED"
        sendBroadcast(Intent(CastPlayerBridge.ACTION_STATE).setPackage(packageName).apply {
            putExtra(CastPlayerBridge.TOKEN, token)
            putExtra(CastPlayerBridge.SESSION_ENDED, endSession)
            putExtra("state", state)
            putExtra("position", current?.currentPosition?.coerceAtLeast(0) ?: 0L)
            putExtra("duration", current?.duration?.takeIf { it > 0 } ?: 0L)
            putExtra("idle_reason", if (state == "IDLE") castIdleReason else null)
            putExtra(CastPlayerBridge.VOLUME, current?.volume ?: 1f)
        })
    }

    override fun onDestroy() {
        if (com.cognizaunce.miracastreceiver.miracast.UibcBridge.onSenderChanged === uibcBridgeListener) {
            com.cognizaunce.miracastreceiver.miracast.UibcBridge.onSenderChanged = null
        }
        isPlayerVisible = false
        updatePointerVisibility()
        if (isFinishing && playbackSessionId != -1L) PlaybackSessions.end(playbackSessionId)
        statsHandler.removeCallbacks(statsRunnable)
        surfacePublisherStopped = true
        screenOnSessionActive = false
        isPlayerVisible = false
        cropSession++ // Discard frame captures that return after exit.
        super.onDestroy()
        try {
            unregisterReceiver(controlReceiver)
        } catch (e: Exception) {
            Timber.e(e, "Error unregistering receiver")
        }
        stopImageSlideShow()
        mirrorAspectJob?.cancel()
        mirrorAspectJob = null
        streamInfoJob?.cancel()
        streamInfoJob = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // WfdServer owns the RTP receiver; leave it alone
        updatePublishedMirrorSurface(mirrorSurfaceToken, null, null)
        mirrorTextureSurface?.release()
        mirrorTextureSurface = null
        player?.release()
        player = null
        reportPlaybackStopped(endCastSession = isFinishing && !castStoppedBySender)
        Timber.i("PlayerActivity destroyed")
    }

    /**
     * Single exit from the player: remote Back and "stop casting" on the phone.
     *
     * Switch off: go to the TV home screen. finish() alone may reveal the settings page
     * below it in the task (opened earlier to check the IP),
     * which looks like returning to this app.
     * finishAffinity() ends every page in the task, so the home screen shows.
     * finishAndRemoveTask() closes only the player on some TVs.
     *
     * Switch on: bring settings to the top, then end the player. CLEAR_TOP + SINGLE_TOP
     * reuses the existing page instead of stacking another.
     */
    private fun exitPlayer() {
        if (playbackSessionId != -1L) PlaybackSessions.end(playbackSessionId)
        if (AppSettings.isReturnToAppAfterCast(this)) {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            )
            finish()
        } else {
            finishAffinity()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (isMirrorSession()) {
            sendBroadcast(Intent("com.cognizaunce.miracastreceiver.DISCONNECT_SENDER").apply {
                putExtra(PlaybackSessions.EXTRA_SESSION, playbackSessionId)
                setPackage(packageName)
                putExtra("miracast", isMiracastSession)
            })
        }
        stopPlayback(endCastSession = true, releaseDlnaMedia = true)
        exitPlayer()
    }
}

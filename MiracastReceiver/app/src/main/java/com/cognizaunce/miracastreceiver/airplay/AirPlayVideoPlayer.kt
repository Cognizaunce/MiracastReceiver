package com.cognizaunce.miracastreceiver.airplay

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.content.Context
import android.view.Surface
import com.cognizaunce.miracastreceiver.util.Logger

/** Snapshot of URL-video playback for `GET /playback-info`. */
data class PlaybackInfo(
    val durationSec: Double,
    val positionSec: Double,
    val rate: Double,        // 0.0 = paused, 1.0 = playing
    val readyToPlay: Boolean,
    val bufferedPositionSec: Double? = null,
    val buffering: Boolean = false,
)

/**
 * AirPlayVideoPlayer — plays an AirPlay "video URL" stream (the non-mirroring mode: a sender app
 * like Safari or a TV app says "AirPlay this video" and POSTs a URL via `/play`). We hand the URL to
 * Android's [MediaPlayer] and render to the same streaming [Surface] the mirror decoder uses.
 *
 * Distinct from screen mirroring (H.264 over a data stream): here the TV fetches and plays the media
 * itself, and the sender only drives transport (`/rate`, `/scrub`, `/stop`) + polls `/playback-info`.
 *
 * Methods are `@Synchronized` because RTSP control verbs arrive on the RTSP thread while MediaPlayer
 * callbacks fire on its own thread.
 */
class AirPlayVideoPlayer(
    private val context: Context,
    private val surfaceProvider: () -> Surface?,
    private val onEnded: () -> Unit = {},
    /** Playback could not start or broke (bad URL, 403, unsupported format). Fired once per play(). */
    private val onFailed: (reason: String) -> Unit = {},
    /** First frame is about to play (prepare finished). */
    private val onPlaying: () -> Unit = {},
) {
    private var mp: MediaPlayer? = null
    private var hls: AirPlayHlsPlayer? = null
    @Volatile private var prepared = false
    @Volatile private var startFraction = 0.0
    @Volatile private var startSeconds: Double? = null
    // /rate and /scrub before prepare: start()/seekTo() would fail with -38,
    // so apply them once prepared. iOS sends /rate?value=1 within ms of /play.
    @Volatile private var pendingRate = 1f
    @Volatile private var pendingSeekSec: Double? = null
    // At the end (last frame). iPhone detects it by position==duration, rate=0 in /playback-info;
    // MediaPlayer's final position may differ. If missed, it sends /rate=1,
    // start() replays, and iPhone drops the cast before the main video.
    @Volatile private var completed = false

    /**
     * Starts playing [url] once prepared, from [startPositionSeconds] if given, else from
     * [startPositionFraction] (0..1 of duration).
     */
    @Synchronized
    fun play(url: String, startPositionFraction: Double, startPositionSeconds: Double?, youtubeMlhls: Boolean) {
        release()
        if (MlhlsRelay.isManifestUrl(url)) {
            hls = AirPlayHlsPlayer(context, surfaceProvider, onEnded, onFailed, onPlaying, youtubeMlhls).also {
                it.play(url, startPositionFraction, startPositionSeconds)
            }
            return
        }
        startFraction = startPositionFraction.coerceIn(0.0, 1.0)
        startSeconds = startPositionSeconds?.takeIf { it > 0.0 }
        pendingRate = 1f
        pendingSeekSec = null
        completed = false
        Logger.i("AirPlay video: play url=$url start=$startFraction startSec=$startSeconds")
        val player = MediaPlayer()
        mp = player
        prepared = false
        runCatching {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            surfaceProvider()?.let { player.setSurface(it) }
            player.setOnPreparedListener { onPrepared(it) }
            player.setOnCompletionListener { p ->
                if (p !== mp) return@setOnCompletionListener
                completed = true
                Logger.i("AirPlay video: completed")
                onEnded()
            }
            // Mirroring sizes the Surface to its own stream (portrait phone → narrow strip). Report the real
            // video size to StreamStats so PlayerActivity refits it. Back in mirroring,
            // the decoder reports the mirror size again.
            player.setOnVideoSizeChangedListener { p, w, h ->
                if (p === mp && w > 0 && h > 0) {
                    StreamStats.videoWidth = w
                    StreamStats.videoHeight = h
                    Logger.i("AirPlay video: size ${w}x$h")
                }
            }
            player.setOnErrorListener { p, what, extra ->
                Logger.e("AirPlay video error what=$what extra=$extra url=$url")
                // Only report errors from the CURRENT player (a replaced one may still call back).
                if (p === mp) onFailed("MediaPlayer error what=$what extra=$extra")
                true   // handled — don't also fire onCompletion
            }
            player.setDataSource(url)
            player.prepareAsync()
        }.onFailure {
            Logger.e("AirPlay video: setup failed url=$url", it)
            release()
            onFailed("setup failed: ${it.message}")
        }
    }

    @Synchronized
    private fun onPrepared(player: MediaPlayer) {
        // onPrepared fires on MediaPlayer's own thread and can race release()/a new play(): if the
        // player was released (or replaced) while preparing, mp no longer points at it — bail before
        // touching a dead MediaPlayer (which would throw IllegalStateException).
        if (mp !== player) return
        // The Surface usually doesn't exist at setDataSource() time (the Activity creates it only
        // after CONNECTED) — attach it now that prepare has completed.
        surfaceProvider()?.let { s ->
            runCatching { player.setSurface(s) }
                .onFailure { Logger.e("AirPlay video: setSurface failed (surface still owned by mirror decoder?)", it) }
        } ?: Logger.w("AirPlay video: no Surface at prepare time — video will be invisible")
        val seekMs = pendingSeekSec?.let { (it * 1000).toInt() }
            ?: startSeconds?.let { (it * 1000).toInt() }
            ?: if (startFraction > 0.0) (startFraction * player.duration).toInt() else null
        seekMs?.let { ms -> runCatching { player.seekTo(ms) } }
        prepared = true
        if (pendingRate > 0f) runCatching { player.start() }
        Logger.i("AirPlay video: prepared dur=${runCatching { player.duration }.getOrDefault(0)}ms seek=${seekMs}ms → ${if (pendingRate > 0f) "playing" else "paused"}")
        onPlaying()
    }

    /** rate ≤ 0 pauses, > 0 resumes. */
    @Synchronized
    fun setRate(rate: Float) {
        hls?.let { it.setRate(rate); return }
        val player = mp ?: return
        if (!prepared) { pendingRate = rate; return }
        if (completed && rate > 0f) {
            Logger.d("AirPlay video: /rate=$rate at end of item — ignored (no replay)")
            return
        }
        runCatching {
            if (rate <= 0f) { if (player.isPlaying) player.pause() }
            else { if (!player.isPlaying) player.start() }
        }
    }

    /** Seeks to [positionSec] seconds. */
    @Synchronized
    fun scrub(positionSec: Double) {
        hls?.let { it.scrub(positionSec); return }
        if (mp != null && !prepared) { pendingSeekSec = positionSec; return }
        val player = mp ?: return
        // Seek to before the end = replay/continue; the next /rate=1 really plays
        if (completed && positionSec * 1000 < runCatching { player.duration }.getOrDefault(0) - 500) completed = false
        runCatching { player.seekTo((positionSec * 1000).toInt()) }
    }

    /** Current playback snapshot for `/playback-info`, or null if nothing is loaded. */
    @Synchronized
    fun info(): PlaybackInfo? {
        hls?.let { return it.info() }
        val player = mp ?: return null
        if (!prepared) return PlaybackInfo(0.0, 0.0, 0.0, readyToPlay = false)
        val dur = runCatching { player.duration }.getOrDefault(0)
        if (completed) return PlaybackInfo(dur / 1000.0, dur / 1000.0, 0.0, readyToPlay = true)
        val pos = runCatching { player.currentPosition }.getOrDefault(0)
        val playing = runCatching { player.isPlaying }.getOrDefault(false)
        return PlaybackInfo(dur / 1000.0, pos / 1000.0, if (playing) 1.0 else 0.0, readyToPlay = true)
    }

    /** Re-attach the streaming surface (after the Activity recreates it on foreground). */
    @Synchronized
    fun attachSurface() {
        hls?.let { it.attachSurface(); return }
        surfaceProvider()?.let { runCatching { mp?.setSurface(it) } }
    }

    @Synchronized
    fun release() {
        hls?.release()
        hls = null
        mp?.let { p -> runCatching { p.stop() }; runCatching { p.release() } }
        mp = null
        prepared = false
    }
}


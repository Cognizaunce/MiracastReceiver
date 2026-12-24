package com.cognizaunce.miracastreceiver.miracast

import android.view.Surface
import com.cognizaunce.miracastreceiver.airplay.VideoDecoder
import timber.log.Timber

/**
 * Miracast video: feeds H.264 access units from [TsDemuxer] straight to MediaCodec.
 *
 * Bypasses ExoPlayer: its buffering and clock sync added 10+ s of delay in tests.
 * Same approach as AirPlay mirroring (see
 * [com.cognizaunce.miracastreceiver.airplay.handshake.MirrorStreamServer]): decode on arrival, show at once.
 *
 * SPS/PPS are in-band (repeated before each IDR), so collect both before starting the decoder;
 * earlier frames are dropped, usually 100-200ms.
 *
 * @param surfaceProvider current Surface, or null in the background
 */
class MiracastVideoRenderer(
    private val surfaceProvider: () -> Surface?,
    private val onRecoveryNeeded: () -> Unit = {}
) {

    private data class AccessUnit(val data: ByteArray, val ptsUs: Long)

    private companion object {
        const val MAX_PENDING_UNITS = 120
        const val MAX_PENDING_BYTES = 8 * 1024 * 1024
    }

    private var decoder: VideoDecoder? = null
    private var configuredSurface: Surface? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var awaitingKeyframe = true
    private var droppedBeforeConfig = 0
    private val pendingUnits = ArrayDeque<AccessUnit>()
    private var pendingBytes = 0
    private var inputStalls = 0L
    @Volatile private var released = false
    private var sourceFrames = 0L
    private var statsStartMs = 0L
    private var lastStatsMs = 0L
    private var firstPtsUs = 0L

    /** Stop retries immediately; MediaCodec itself is released by the demux thread. */
    fun requestStop() { released = true }

    /**
     * On data loss: partial frames corrupt the picture and spread through prediction,
     * so drop everything until the next IDR.
     */
    fun onDiscontinuity() {
        clearPendingUnits()
        if (!awaitingKeyframe) {
            awaitingKeyframe = true
            Timber.w("Miracast: data loss detected, waiting for next keyframe")
            onRecoveryNeeded()
        }
    }

    /** [TsDemuxer] callback. */
    fun onAccessUnit(unit: ByteArray, ptsUs: Long) {
        if (released) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (statsStartMs == 0L) { statsStartMs = now; firstPtsUs = ptsUs }
        sourceFrames++
        MiracastVideoStats.onSource()
        MiracastVideoStats.renderedFrames = decoder?.framesReleased ?: 0
        if (now - lastStatsMs >= 2_000) {
            lastStatsMs = now
            Timber.i("Miracast video stats: units=%d, queued=%d, rendered=%d, sourceMs=%d, wallMs=%d, inputStalls=%d, waitKey=%s",
                sourceFrames, decoder?.framesQueued ?: 0, decoder?.framesReleased ?: 0,
                (ptsUs - firstPtsUs) / 1000, now - statsStartMs, inputStalls, awaitingKeyframe)
        }
        captureParameterSets(unit)

        val surface = surfaceProvider()
        if (surface == null || !surface.isValid) {
            releaseDecoder()
            bufferUntilSurfaceReady(unit, ptsUs)
            return
        }

        // Surface changed (manual rotation): try switching in place, no keyframe wait
        val current = decoder
        if (current != null && surface !== configuredSurface && current.switchOutputSurface(surface)) {
            Timber.i("Miracast: surface changed — switched decoder output in place")
            configuredSurface = surface
        }

        // Surface changed (back from background): rebuild or stay black
        if (decoder == null || surface !== configuredSurface) {
            if (!rebuildDecoder(surface)) {
                droppedBeforeConfig++
                if (droppedBeforeConfig % 60 == 0) {
                    Timber.d("Miracast: waiting for SPS/PPS, dropped $droppedBeforeConfig units")
                }
                return
            }
        }

        // Surface ready: feed the stored IDR and its dependent frames in order.
        if (pendingUnits.isNotEmpty()) {
            if (!containsIdr(unit)) {
                for (pending in pendingUnits) decodeAccessUnit(pending.data, pending.ptsUs)
            }
            clearPendingUnits()
        }
        decodeAccessUnit(unit, ptsUs)
    }

    private fun decodeAccessUnit(unit: ByteArray, ptsUs: Long) {
        // A new decoder must start at an IDR
        if (awaitingKeyframe) {
            if (!containsIdr(unit)) return
            awaitingKeyframe = false
            Timber.i("Miracast: keyframe found, decoding started")
        }

        val current = decoder ?: return
        val started = System.nanoTime()
        var stalled = false
        // A brief codec stall must not silently break the H.264 reference chain.
        // Keep the same AU for up to 500ms; RTP reception continues on its own thread.
        while (!released && current.isHealthy) {
            if (current.tryQueueNalUnit(unit, ptsUs)) {
                if (stalled) Timber.i("Miracast: retained AU accepted after %dms (stalls=%d)",
                    (System.nanoTime() - started) / 1_000_000, inputStalls)
                return
            }
            if (!stalled) { inputStalls++; stalled = true }
            if (System.nanoTime() - started >= 500_000_000L) break
        }
        if (!released) {
            Timber.w("Miracast: codec input stalled; waiting for a clean keyframe (stalls=%d)", inputStalls)
            onDiscontinuity()
            releaseDecoder()
        }
    }

    private fun bufferUntilSurfaceReady(unit: ByteArray, ptsUs: Long) {
        // The first IDR may arrive before the player exists, the next one much later.
        if (containsIdr(unit)) {
            clearPendingUnits()
        } else if (pendingUnits.isEmpty()) {
            return
        }
        if (pendingUnits.size >= MAX_PENDING_UNITS || unit.size > MAX_PENDING_BYTES - pendingBytes) {
            clearPendingUnits()
            return
        }
        pendingUnits.addLast(AccessUnit(unit, ptsUs))
        pendingBytes += unit.size
    }

    private fun clearPendingUnits() {
        pendingUnits.clear()
        pendingBytes = 0
    }

    private fun rebuildDecoder(surface: Surface): Boolean {
        val spsBytes = sps ?: return false
        val ppsBytes = pps ?: return false

        releaseDecoder()
        val (width, height) = VideoDecoder.parseSpsResolution(spsBytes) ?: (1920 to 1080)
        decoder = VideoDecoder(surface).also { it.initialize(spsBytes, ppsBytes, width, height) }
        configuredSurface = surface
        awaitingKeyframe = true
        Timber.i("Miracast decoder initialized: ${width}x$height")
        return true
    }

    /** Extract SPS(type 7) / PPS(type 8) with start codes, usable as csd. */
    private fun captureParameterSets(unit: ByteArray) {
        if (sps != null && pps != null) return
        forEachNal(unit) { start, end ->
            val nalType = unit[start].toInt() and 0x1F
            if (nalType == 7 || nalType == 8) {
                val withStartCode = ByteArray(4 + (end - start))
                withStartCode[3] = 1
                System.arraycopy(unit, start, withStartCode, 4, end - start)
                if (nalType == 7 && sps == null) {
                    sps = withStartCode
                    Timber.i("Miracast: SPS captured (${end - start} bytes)")
                } else if (nalType == 8 && pps == null) {
                    pps = withStartCode
                    Timber.i("Miracast: PPS captured (${end - start} bytes)")
                }
            }
        }
    }

    private fun containsIdr(unit: ByteArray): Boolean {
        var found = false
        forEachNal(unit) { start, _ ->
            if ((unit[start].toInt() and 0x1F) == 5) found = true
        }
        return found
    }

    /** Visit each NAL in an Annex B stream (range excludes the start code). */
    private inline fun forEachNal(data: ByteArray, action: (start: Int, end: Int) -> Unit) {
        var i = 0
        var nalStart = -1
        while (i + 3 <= data.size) {
            val isStartCode3 = data[i].toInt() == 0 && data[i + 1].toInt() == 0 &&
                data[i + 2].toInt() == 1
            val isStartCode4 = i + 4 <= data.size && data[i].toInt() == 0 &&
                data[i + 1].toInt() == 0 && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1
            if (isStartCode3 || isStartCode4) {
                if (nalStart >= 0) action(nalStart, i)
                i += if (isStartCode4) 4 else 3
                nalStart = i
            } else {
                i++
            }
        }
        if (nalStart in 0 until data.size) action(nalStart, data.size)
    }

    private fun releaseDecoder() {
        decoder?.release()
        decoder = null
        configuredSurface = null
    }

    fun release() {
        released = true
        releaseDecoder()
        clearPendingUnits()
        sps = null
        pps = null
        awaitingKeyframe = true
    }
}

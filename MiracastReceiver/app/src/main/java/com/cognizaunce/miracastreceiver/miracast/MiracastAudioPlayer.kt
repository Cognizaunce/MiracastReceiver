package com.cognizaunce.miracastreceiver.miracast

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Miracast audio: decodes audio PES from [TsDemuxer] into an AudioTrack.
 *
 * Two WFD formats:
 * - AAC (stream_type 0x0F): ADTS frames; strip the header, feed MediaCodec
 * - LPCM (stream_type 0x83): 4-byte private header + 16-bit big-endian PCM; swap bytes
 *
 * Plays on arrival like video, no PTS sync; audio just must not lag.
 * A bounded queue absorbs bursts; catches up only if PTS shows >600ms backlog
 * (PES count is no measure: duration and burst size vary).
 *
 * Decoder and AudioTrack stay on the playback thread.
 */
class MiracastAudioPlayer {

    private data class AudioPes(val type: TsDemuxer.AudioCodec, val data: ByteArray, val ptsUs: Long)
    private val queue = ArrayBlockingQueue<AudioPes>(QUEUE_CAPACITY)

    @Volatile
    private var running = false

    /** Late PES after release() must not restart the thread */
    @Volatile
    private var released = false
    private var thread: Thread? = null

    /** Data lost: drop partial ADTS, find the next sync word */
    @Volatile
    private var resyncRequested = false

    // Playback thread only
    private var codec: MediaCodec? = null
    private var codecConfig = 0                  // Current decoder's ASC; rebuild if it changes
    private var audioTrack: AudioTrack? = null
    private var trackSampleRate = 0
    private var trackChannels = 0
    private val adts = ByteArrayOutputStream(16 * 1024)
    private var firstPcm = true
    private val droppedPes = AtomicLong()
    @Volatile private var receivedPes = 0L
    @Volatile private var firstSourcePtsUs = 0L
    @Volatile private var latestSourcePtsUs = 0L
    @Volatile private var firstArrivalMs = 0L
    private var decodedFrames = 0L
    private var pcmDurationUs = 0L
    private var inputTimeouts = 0L
    private var lastStatsMs = 0L

    companion object {
        /** AAC frame = 1024 samples, ~21ms at 48kHz; Windows sends 1-2 per PES */
        private const val QUEUE_CAPACITY = 64

        private val SAMPLE_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
        )
    }

    /** [TsDemuxer] callback, on the demux thread: queue only. */
    fun onAudioPes(codecType: TsDemuxer.AudioCodec, data: ByteArray, ptsUs: Long) {
        if (released) return
        if (!running) start()
        receivedPes++
        if (firstArrivalMs == 0L) firstArrivalMs = android.os.SystemClock.elapsedRealtime()
        if (ptsUs > 0) {
            if (firstSourcePtsUs == 0L) firstSourcePtsUs = ptsUs
            latestSourcePtsUs = ptsUs
        }
        val item = AudioPes(codecType, data, ptsUs)
        if (!queue.offer(item)) {
            queue.poll()
            queue.offer(item)
            droppedPes.incrementAndGet()
            resyncRequested = true
        }
    }

    fun onDiscontinuity() {
        resyncRequested = true
    }

    @Synchronized
    private fun start() {
        if (running || released) return
        running = true
        thread = Thread(::runPlayback, "MiracastAudio").apply { start() }
    }

    @Synchronized
    fun release() {
        released = true
        running = false
        thread?.interrupt()
        thread = null
        queue.clear()
    }

    private fun runPlayback() {
        Timber.i("Miracast audio: playback thread started")
        try {
            while (running) {
                var item = try {
                    queue.poll(200, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    null
                } ?: continue

                val stale = AudioBacklogPolicy.dropCount((listOf(item) + queue.toList()).map { it.ptsUs })
                if (stale > 0) {
                    var dropped = 0
                    repeat(stale) {
                        val next = queue.poll() ?: return@repeat
                        item = next
                        dropped++
                    }
                    droppedPes.addAndGet(dropped.toLong())
                    resyncRequested = true
                    Timber.w("Miracast audio: PTS backlog exceeded 600ms, dropped %d PES (total %d)", dropped, droppedPes.get())
                }

                try {
                    when (item.type) {
                        TsDemuxer.AudioCodec.AAC_ADTS -> handleAac(item.data)
                        TsDemuxer.AudioCodec.LPCM -> handleLpcm(item.data)
                    }
                    reportStats()
                } catch (e: Exception) {
                    if (running) Timber.e(e, "Miracast audio: decode error")
                    releaseCodec()                       // Decoder state unreliable after an error; rebuild on the next frame
                    releaseTrack()
                }
            }
        } finally {
            releaseCodec()
            releaseTrack()
            Timber.i("Miracast audio: playback thread stopped, dropped %d PES", droppedPes.get())
        }
    }

    // ─── AAC ────────────────────────────────────────────────────────────────

    /** Append PES, decode each complete ADTS frame (may span PES). */
    private fun handleAac(data: ByteArray) {
        if (resyncRequested) {
            resyncRequested = false
            adts.reset()
        }
        adts.write(data)
        val buf = adts.toByteArray()
        var pos = 0

        while (pos + 7 <= buf.size) {
            // ADTS sync word 0xFFF
            if ((buf[pos].toInt() and 0xFF) != 0xFF || (buf[pos + 1].toInt() and 0xF0) != 0xF0) {
                pos++
                continue
            }
            val b1 = buf[pos + 1].toInt() and 0xFF
            val b2 = buf[pos + 2].toInt() and 0xFF
            val b3 = buf[pos + 3].toInt() and 0xFF
            val b4 = buf[pos + 4].toInt() and 0xFF
            val b5 = buf[pos + 5].toInt() and 0xFF

            val headerLength = if ((b1 and 0x01) != 0) 7 else 9      // protection_absent=0: 2-byte CRC
            val objectType = ((b2 shr 6) and 0x03) + 1               // ADTS profile + 1 = AudioObjectType
            val srIndex = (b2 shr 2) and 0x0F
            val channelConfig = ((b2 and 0x01) shl 2) or ((b3 shr 6) and 0x03)
            val frameLength = ((b3 and 0x03) shl 11) or (b4 shl 3) or ((b5 shr 5) and 0x07)

            if (srIndex >= SAMPLE_RATES.size || channelConfig == 0 || frameLength <= headerLength) {
                pos++                                                // False sync word, keep looking
                continue
            }
            if (pos + frameLength > buf.size) break                  // Incomplete frame, wait for the next PES

            ensureAacDecoder(objectType, srIndex, channelConfig)
            decodeAacFrame(buf, pos + headerLength, frameLength - headerLength)
            pos += frameLength
        }

        adts.reset()
        if (pos < buf.size) adts.write(buf, pos, buf.size - pos)
    }

    private fun ensureAacDecoder(objectType: Int, srIndex: Int, channelConfig: Int) {
        // AudioSpecificConfig: 5-bit objectType + 4-bit sample rate index + 4-bit channel config + 3 zero bits
        val asc = (objectType shl 11) or (srIndex shl 7) or (channelConfig shl 3)
        if (codec != null && asc == codecConfig) return

        releaseCodec()
        val sampleRate = SAMPLE_RATES[srIndex]
        val channels = if (channelConfig == 7) 8 else channelConfig
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            if (objectType == 2) setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf((asc shr 8).toByte(), asc.toByte())))
        }
        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(format, null, null, 0)
            start()
        }
        codecConfig = asc
        ensureTrack(sampleRate, channels)
        Timber.i("Miracast audio: AAC decoder ready, objectType=$objectType ${sampleRate}Hz x$channels")
    }

    private fun decodeAacFrame(buf: ByteArray, offset: Int, length: Int) {
        val mc = codec ?: return
        val started = System.nanoTime()
        while (running) {
            val inIdx = mc.dequeueInputBuffer(10_000)
            val accepted = inIdx >= 0
            if (accepted) {
                val inBuf = mc.getInputBuffer(inIdx)!!
                inBuf.clear()
                inBuf.put(buf, offset, length)
                mc.queueInputBuffer(inIdx, 0, length, 0, 0)
                decodedFrames++
            }
            // Drain PCM even if input is full, then retry the same AAC frame.
            // Previously that frame was discarded before making room in the codec.
            drainAacOutput(mc)
            if (accepted) return
            if (System.nanoTime() - started >= 500_000_000L) {
                inputTimeouts++
                resyncRequested = true
                Timber.w("Miracast audio: decoder input stalled for 500ms")
                return
            }
        }
    }

    private fun drainAacOutput(mc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = mc.dequeueOutputBuffer(info, 0)
            when {
                outIdx >= 0 -> {
                    val outBuf = mc.getOutputBuffer(outIdx)!!
                    val pcm = ByteArray(info.size)
                    outBuf.position(info.offset)
                    outBuf.get(pcm)
                    mc.releaseOutputBuffer(outIdx, false)
                    writePcm(pcm, pcm.size)
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    // HE-AAC etc.: real rate/channels may differ from ADTS; trust the decoder
                    val fmt = mc.outputFormat
                    ensureTrack(
                        fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                        fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    )
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                // INFO_OUTPUT_BUFFERS_CHANGED and other values: keep reading
            }
        }
    }

    // ─── LPCM ───────────────────────────────────────────────────────────────

    /**
     * WFD LPCM PES: 4-byte private header (0xA0, frame count, reserved, quantization/rate/channels),
     * then 16-bit big-endian PCM; AudioTrack wants little-endian.
     */
    private fun handleLpcm(data: ByteArray) {
        var offset = 0
        var sampleRate = 48000
        var channels = 2
        if (data.size >= 4 && (data[0].toInt() and 0xFF) == 0xA0) {
            val info = data[3].toInt() and 0xFF
            sampleRate = if (((info shr 3) and 0x07) == 1) 44100 else 48000
            channels = if ((info and 0x07) == 0) 1 else 2
            offset = 4
        }
        val length = (data.size - offset) and 1.inv()               // Align to 16-bit samples
        if (length <= 0) return

        val pcm = ByteArray(length)
        var i = 0
        while (i < length) {
            pcm[i] = data[offset + i + 1]
            pcm[i + 1] = data[offset + i]
            i += 2
        }
        ensureTrack(sampleRate, channels)
        writePcm(pcm, length)
    }

    // ─── AudioTrack ─────────────────────────────────────────────────────────

    private fun ensureTrack(sampleRate: Int, channels: Int) {
        if (audioTrack != null && sampleRate == trackSampleRate && channels == trackChannels) return
        releaseTrack()

        val channelMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        // Minimum buffer: video shows on arrival, so extra audio buffering lags behind it.
        // The upstream queue absorbs jitter; this only prevents underruns.
        audioTrack = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } else {
            // AudioTrack.Builder is API 23+, minSdk is 21; else the legacy constructor
            @Suppress("DEPRECATION")
            AudioTrack(
                AudioManager.STREAM_MUSIC,
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf,
                AudioTrack.MODE_STREAM
            )
        }.also { it.play() }
        trackSampleRate = sampleRate
        trackChannels = channels
        Timber.i("Miracast audio: AudioTrack ${sampleRate}Hz x$channels, buffer=${minBuf}B " +
            "(~${minBuf * 1000 / (sampleRate * channels * 2)}ms)")
    }

    /** Blocking write paces the playback thread. */
    private fun writePcm(pcm: ByteArray, length: Int) {
        val track = audioTrack ?: return
        if (firstPcm) {
            firstPcm = false
            Timber.i("Miracast audio: first PCM (${length}B) → AudioTrack")
        }
        var offset = 0
        while (offset < length && running) {
            val written = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                track.write(pcm, offset, length - offset, AudioTrack.WRITE_BLOCKING)
            } else {
                @Suppress("DEPRECATION")
                track.write(pcm, offset, length - offset)
            }
            check(written > 0) { "AudioTrack.write failed: $written" }
            offset += written
            pcmDurationUs += written.toLong() * 1_000_000 / (trackSampleRate * trackChannels * 2)
        }
    }

    private fun reportStats() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastStatsMs < 2_000) return
        lastStatsMs = now
        Timber.i("Miracast audio stats: pes=%d, aac=%d, pcmMs=%d, sourceMs=%d, wallMs=%d, q=%d, drops=%d, inputTimeouts=%d",
            receivedPes, decodedFrames, pcmDurationUs / 1000,
            (latestSourcePtsUs - firstSourcePtsUs) / 1000, now - firstArrivalMs,
            queue.size, droppedPes.get(), inputTimeouts)
    }

    private fun releaseCodec() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        codecConfig = 0
    }

    private fun releaseTrack() {
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.release() }
        audioTrack = null
        trackSampleRate = 0
        trackChannels = 0
    }
}

package com.cognizaunce.miracastreceiver.miracast

import android.view.Surface
import kotlinx.coroutines.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import timber.log.Timber
import java.net.DatagramPacket
import java.net.DatagramSocket

/**
 * Miracast RTP receiver.
 *
 * Tested with Windows 11's MSMiracastSource: payload type 33 = MP2T,
 * i.e. **H.264 in an MPEG-2 TS**, not raw fragments. 1328-byte packet =
 * 12-byte RTP header + 7 × 188-byte TS packets.
 *
 * Strips the RTP header and passes TS to [TsDemuxer]; H.264 goes to
 * [MiracastVideoRenderer], audio PES to [MiracastAudioPlayer].
 *
 * Bypasses ExoPlayer, whose buffering adds 10+ s of delay;
 * this leaves only encode + transport + decode time.
 *
 * @param surfaceProvider video output, null in the background
 */
class RtpReceiver(
    private val port: Int,
    private val surfaceProvider: () -> Surface?
) {

    @Volatile private var socket: DatagramSocket? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var isRunning = false

    @Volatile var onVideoRecoveryRequested: (() -> Unit)? = null
    private val renderer = MiracastVideoRenderer(surfaceProvider) { onVideoRecoveryRequested?.invoke() }
    private val audioPlayer = MiracastAudioPlayer()
    private val demuxer = TsDemuxer(
        onAccessUnit = renderer::onAccessUnit,
        onDiscontinuity = renderer::onDiscontinuity,
        // Like video: silent when the player is not in front (no Surface)
        onAudioPes = { codec, data, pts -> if (surfaceProvider() != null) audioPlayer.onAudioPes(codec, data, pts) },
        onAudioDiscontinuity = audioPlayer::onDiscontinuity
    )

    /**
     * Buffer between receive and decode threads.
     *
     * Never decode on the receive thread: a MediaCodec stall overflows the kernel buffer,
     * and lost packets corrupt the picture. Receive and queue only.
     * Bounded; absorbs short stalls. On overflow the consumer finds the gap by RTP sequence;
     * the receive thread must not touch the decoder or partial PES.
     */
    private data class Payload(val sequence: Int, val data: ByteArray, val arrivedMs: Long)
    private val payloadQueue = ArrayBlockingQueue<Payload>(256)
    private val decoderStopped = CountDownLatch(1)
    @Volatile var queueDrops = 0L

    @Volatile
    var packetsLost = 0L
        private set

    // Totals for the info panel (the UI computes rates)
    @Volatile
    var packetsReceived = 0L
        private set

    @Volatile
    var bytesReceived = 0L
        private set

    var onError: ((String) -> Unit)? = null

    companion object {
        /** Current session's receiver, for the info panel. */
        @Volatile
        var active: RtpReceiver? = null
    }

    @Synchronized fun start(publishActive: Boolean = true) {
        if (isRunning) {
            Timber.w("RTP Receiver already running")
            return
        }

        if (publishActive) active = this
        isRunning = true

        scope.launch { runDecoder() }

        scope.launch {
            try {
                val receivingSocket = DatagramSocket(port).apply {
                    // Default buffer is tens of KB; small delays overflow it at 2.5Mbps
                    runCatching { receiveBufferSize = 1024 * 1024 }
                }
                socket = receivingSocket
                if (!isRunning) { receivingSocket.close(); return@launch }
                Timber.i("RTP Receiver listening on UDP $port (expecting MPEG-2 TS, PT=33), " +
                    "recvBuf=${socket?.receiveBufferSize}")

                val buffer = ByteArray(65536)
                val packet = DatagramPacket(buffer, buffer.size)
                var loggedFirst = false

                while (isRunning) {
                    try {
                        packet.length = buffer.size    // receive() shrinks length; reset it
                        receivingSocket.receive(packet)
                        if (packet.length <= 0) continue

                        packetsReceived++
                        bytesReceived += packet.length

                        val payloadOffset = rtpHeaderLength(packet.data, packet.length)
                        if (payloadOffset <= 0 || payloadOffset >= packet.length) continue
                        if ((packet.data[1].toInt() and 0x7f) != 33) continue
                        val padding = if ((packet.data[0].toInt() and 0x20) != 0)
                            packet.data[packet.length - 1].toInt() and 0xff else 0
                        if ((packet.data[0].toInt() and 0x20) != 0 && padding == 0) continue
                        val payloadEnd = packet.length - padding
                        if (payloadEnd <= payloadOffset) continue

                        if (!loggedFirst) {
                            loggedFirst = true
                            val pt = packet.data[1].toInt() and 0x7F
                            Timber.i("First RTP packet: ${packet.length}B payloadType=$pt " +
                                "payload=${packet.length - payloadOffset}B")
                        }

                        val seq = ((packet.data[2].toInt() and 0xFF) shl 8) or
                            (packet.data[3].toInt() and 0xFF)
                        val payload = Payload(seq, packet.data.copyOfRange(payloadOffset, payloadEnd),
                            android.os.SystemClock.elapsedRealtime())
                        if (!payloadQueue.offer(payload)) queueDrops++

                        if (packetsReceived % 1000L == 0L) {
                            Timber.i("RTP stats: $packetsReceived packets, ${bytesReceived / 1024}KB, " +
                                "lost=$packetsLost, queue=${payloadQueue.size}, queueDrops=$queueDrops")
                        }
                    } catch (e: Exception) {
                        if (isRunning) Timber.e(e, "Error receiving RTP packet")
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to start RTP Receiver")
                onError?.invoke("RTP receiver failed to start: ${e.message}")
                isRunning = false
                scope.cancel()
            } finally {
                socket?.close()
            }
        }
    }

    /** Decode thread: demux queued TS; the renderer feeds MediaCodec. */
    private fun runDecoder() {
        val reorder = RtpReorderBuffer(
            onPayload = { demuxer.feed(it, 0, it.size) },
            onGap = { lost ->
                packetsLost += lost
                Timber.w("RTP: confirmed gap=%d, lost=%d, queueDrops=%d", lost, packetsLost, queueDrops)
                // One lost RTP packet may contain audio/null TS only. Let each PID's
                // TS continuity counter decide which stream actually needs recovery.
            })
        try {
            while (scope.isActive && isRunning) {
                try {
                    val payload = payloadQueue.poll(20, TimeUnit.MILLISECONDS)
                    if (payload != null) reorder.offer(payload.sequence, payload.data, payload.arrivedMs)
                    else reorder.drain(android.os.SystemClock.elapsedRealtime())
                } catch (e: Exception) {
                    if (isRunning) Timber.e(e, "Error demuxing TS payload")
                    demuxer.onTransportDiscontinuity()
                }
            }
        } finally {
            try {
                renderer.release()
                audioPlayer.release()
                demuxer.reset()
                Timber.i("RTP decode stopped: lost=%d, queueDrops=%d, lateOrDuplicate=%d",
                    packetsLost, queueDrops, reorder.ignoredPackets)
            } finally { decoderStopped.countDown() }
        }
    }

    /**
     * RTP header length: 12 bytes + CSRC list + optional extension.
     * @return payload offset, -1 if invalid
     */
    private fun rtpHeaderLength(data: ByteArray, length: Int): Int {
        if (length < 12) return -1
        val version = (data[0].toInt() shr 6) and 0x03
        if (version != 2) return -1

        val csrcCount = data[0].toInt() and 0x0F
        val hasExtension = ((data[0].toInt() shr 4) and 0x01) == 1
        var headerLength = 12 + csrcCount * 4

        if (hasExtension) {
            if (length < headerLength + 4) return -1
            val extWords = ((data[headerLength + 2].toInt() and 0xFF) shl 8) or
                (data[headerLength + 3].toInt() and 0xFF)
            headerLength += 4 + extWords * 4
        }
        return if (headerLength < length) headerLength else -1
    }

    @Synchronized fun stop() {
        if (!isRunning) return
        isRunning = false
        renderer.requestStop()
        socket?.close()
        scope.cancel()
        audioPlayer.release()
        if (!decoderStopped.await(1, TimeUnit.SECONDS)) Timber.w("RTP decoder shutdown still pending")
        if (active === this) active = null

        try {
            socket?.close()
            socket = null
        } catch (e: Exception) {
            Timber.e(e, "Error closing RTP socket")
        }
        Timber.i("RTP Receiver stopped: $packetsReceived packets, ${bytesReceived / 1024}KB")
    }

    fun isRunning(): Boolean = isRunning
}

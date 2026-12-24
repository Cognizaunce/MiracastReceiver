package com.cognizaunce.miracastreceiver.miracast

import android.content.Context
import kotlinx.coroutines.*
import timber.log.Timber
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import com.cognizaunce.miracastreceiver.service.PlaybackSessions
import com.cognizaunce.miracastreceiver.service.PlaybackSessionManager.Source

/**
 * Starts Wi-Fi Display (Miracast) sessions.
 *
 * **Not** an RTSP server: in WFD the source listens. Tested (Windows 11
 * MSMiracastSource): after joining the P2P group it waits on its port 7236, and the sink must
 * connect, or both wait ~60s and time out.
 *
 * This class:
 *   1. Finds the source listening on 7236 in the P2P subnet
 *   2. Connects and hands over to [WfdSessionHandler] for M1–M7
 *   3. Receives RTP (MPEG-2 TS) via [RtpReceiver]
 *
 * Requires discovery: wpa_supplicant must broadcast the WFD IE, injected by root
 * (see [WfdRootHelper]); the system rejects setWFDInfo from apps.
 *
 * @param port source's RTSP port (WFD standard 7236)
 * @param rtpPort local UDP port for RTP
 */
class WfdServer(
    private val context: Context,
    private val port: Int = 7236,
    private val rtpPort: Int = 19000,
    private val subnetProvider: (() -> String?)? = null,
    private val sessionRunner: ((Socket) -> Unit)? = null,
    private val uibcEnabled: Boolean = false
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var isRunning = false
    @Volatile private var reconnectAfterMs = 0L

    private val connections = java.util.concurrent.ConcurrentHashMap<String, Socket>()
    private val playbacks = java.util.concurrent.ConcurrentHashMap<Socket, () -> Unit>()
    private val retryAfter = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val rtpPorts = mutableSetOf<Int>()

    // Same callback signature as before; service layer unchanged
    var onConnectionRequested: ((clientName: String, clientAddress: String) -> Unit)? = null
    var onConnectionEstablished: ((sessionId: String) -> Unit)? = null
    var onStreamStarted: ((rtpPort: Int) -> Unit)? = null
    var onStreamStopped: (() -> Unit)? = null
    var onSenderDisconnected: (() -> Unit)? = null

    companion object {
        private const val SCAN_INTERVAL_MS = 3_000L
        private const val CONNECT_TIMEOUT_MS = 400
        private const val SCAN_CHUNK = 32          // Addresses probed at once
        private const val MAX_CONNECTIONS = 8
    }

    fun start() {
        if (isRunning) {
            Timber.w("WFD session starter already running")
            return
        }
        isRunning = true
        Timber.i("WFD session starter running (will dial source:$port, RTP on $rtpPort)")

        scope.launch {
            while (isRunning) {
                try {
                    if (android.os.SystemClock.elapsedRealtime() < reconnectAfterMs) {
                        delay(SCAN_INTERVAL_MS)
                        continue
                    }
                    scanSources()
                } catch (e: Exception) {
                    if (isRunning) Timber.e(e, "WFD session loop error")
                }
                if (isRunning) delay(SCAN_INTERVAL_MS)
            }
        }
    }

    /**
     * Keep discovering new senders while established sessions run independently.
     *
     * Never probe, close and reconnect: the source accepts one connection and takes the probe
     * as the sink, then closes its listener. Reconnecting gets ECONNREFUSED
     * and the source reports "connection failed".
     * So the scan's socket becomes the session.
     */
    private suspend fun scanSources() {
        val prefix = (if (subnetProvider != null) subnetProvider.invoke() else p2pSubnetPrefix()) ?: return

        for (chunkStart in 2..254 step SCAN_CHUNK) {
            if (!isRunning || connections.size >= MAX_CONNECTIONS) return
            val range = chunkStart until minOf(chunkStart + SCAN_CHUNK, 255)
            val connected = coroutineScope {
                range.map { host ->
                    async {
                        val ip = "$prefix$host"
                        if (connections.containsKey(ip) ||
                            android.os.SystemClock.elapsedRealtime() < (retryAfter[ip] ?: 0L)) null
                        else tryConnect(ip)
                    }
                }.awaitAll().filterNotNull()
            }
            for (socket in connected) {
                val ip = socket.inetAddress.hostAddress
                if (ip == null) { socket.close(); continue }
                if (!isRunning || connections.size >= MAX_CONNECTIONS || connections.putIfAbsent(ip, socket) != null) {
                    socket.close()
                    continue
                }
                Timber.i("WFD: connected to source at $ip:$port")
                scope.launch {
                    try {
                        if (isRunning) {
                            if (sessionRunner != null) sessionRunner.invoke(socket) else runSession(socket)
                        }
                    } catch (error: Exception) {
                        if (isRunning) Timber.w(error, "WFD sender session failed: $ip")
                    } finally {
                        runCatching { socket.close() }
                        retryAfter[ip] = android.os.SystemClock.elapsedRealtime() + 5000L
                        connections.remove(ip, socket)
                    }
                }
            }
        }
    }

    private fun tryConnect(ip: String): Socket? {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS)
            socket
        } catch (_: Exception) {
            runCatching { socket.close() }
            null
        }
    }

    /**
     * /24 prefix of the local P2P interface (usually "192.168.49.").
     * Minus the group owner's address = possible source addresses.
     */
    private fun p2pSubnetPrefix(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .firstOrNull { it.name.startsWith("p2p") && it.isUp }
            ?.inetAddresses?.toList()
            ?.firstOrNull { !it.isLoopbackAddress && it.address.size == 4 }
            ?.hostAddress
            ?.substringBeforeLast('.')
            ?.plus(".")
    } catch (e: Exception) {
        Timber.e(e, "Failed to resolve P2P subnet")
        null
    }

    /** Run one source session; discovery continues independently for replacement senders. */
    private fun runSession(socket: Socket) {
        var owner: com.cognizaunce.miracastreceiver.service.PlaybackSessionManager.Session? = null
        val renderingAllowed = java.util.concurrent.atomic.AtomicBoolean(false)
        val transportId = java.util.UUID.randomUUID().toString()
        // Concurrent handshakes must not bind the current sender's UDP port.
        val sessionRtpPort = synchronized(rtpPorts) {
            (rtpPort until rtpPort + MAX_CONNECTIONS * 2 step 2).first { rtpPorts.add(it) }
        }
        val sourceIp = socket.inetAddress.hostAddress ?: "unknown"
        onConnectionRequested?.invoke("Windows PC", sourceIp)

        // Start RTP first: M3 announces the port, packets may come right after M7.
        // Output is the mirror SurfaceView shared with AirPlay;
        // null until the player exists, the decoder waits.
        val receiver = RtpReceiver(sessionRtpPort, {
            if (renderingAllowed.get()) com.cognizaunce.miracastreceiver.ui.PlayerActivity.miracastSurface else null
        }).apply {
            onError = { Timber.e("Miracast RTP error: $it") }
            start(publishActive = false)
        }
        val disconnect = {
            renderingAllowed.set(false)
            receiver.stop()
            // Close just this source. Removing the entire P2P group would also
            // disconnect the replacement that has already joined it.
            runCatching { socket.close() }
            Unit
        }
        playbacks[socket] = disconnect

        try {
            if (!isRunning) return
            val handler = WfdSessionHandler(context, socket, sessionRtpPort, uibcEnabled = uibcEnabled).apply {
                onSessionEstablished = { onConnectionEstablished?.invoke(it) }
                playbackSessionId = -1L // Bound server sessions must obtain ownership before opening a player.
                onStreamStart = { port ->
                    PlaybackSessions.onMain {
                        owner = PlaybackSessions.begin(context, Source.MIRACAST, transportId, disconnect)
                        owner?.let {
                            playbackSessionId = it.id
                            RtpReceiver.active = receiver
                            renderingAllowed.set(true)
                            onStreamStarted?.invoke(port)
                        } ?: close()
                    }
                }
                onStreamStop = { onStreamStopped?.invoke() }
            }
            receiver.onVideoRecoveryRequested = {
                scope.launch {
                    runCatching { handler.requestKeyFrame() }
                        .onFailure { Timber.w(it, "WFD: keyframe request failed") }
                }
            }

            handler.handleSession()          // Block until the session ends
        } finally {
            renderingAllowed.set(false)
            receiver.onVideoRecoveryRequested = null
            receiver.stop()
            playbacks.remove(socket)
            synchronized(rtpPorts) { rtpPorts.remove(sessionRtpPort) }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                owner?.let { PlaybackSessions.end(it.id, disconnect = false) }
            }
        }
    }

    fun stop() {
        isRunning = false
        playbacks.values.toList().forEach { it.invoke() }
        connections.values.toList().forEach { runCatching { it.close() } }
        scope.cancel()
        Timber.i("WFD session starter stopped")
    }

    fun isRunning(): Boolean = isRunning

    fun disconnectSender() {
        reconnectAfterMs = android.os.SystemClock.elapsedRealtime() + 5000
        playbacks.values.toList().forEach { it.invoke() }
        connections.values.toList().forEach { runCatching { it.close() } }
        onSenderDisconnected?.invoke()
    }
}

package com.cognizaunce.miracastreceiver.airplay

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.cognizaunce.miracastreceiver.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * DacpClient — sends playback and volume commands from the TV back to the AirPlay sender
 * (DACP, Digital Audio Control Protocol).
 *
 * The sender includes two RTSP headers during the session:
 *   • `DACP-ID`       — names its DACP service, advertised over mDNS as `iTunes_Ctrl_<DACP-ID>`
 *   • `Active-Remote` — an auth token we must echo on every command
 *
 * mDNS supplies the port; commands are `GET /ctrl-int/1/<command>` with the `Active-Remote` header.
 */
class DacpClient(context: Context) {

    /** One sender. Late mDNS results for a previous one are ignored by identity. */
    private class Sender(val id: String, val token: String, val address: InetAddress?) {
        @Volatile var endpoint: InetSocketAddress? = null
        var resolveAttempts = 0
    }

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    // One thread, so key presses arrive in order.
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "airplay-dacp").apply { isDaemon = true } }
        .asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    private val pending = AtomicInteger()

    @Volatile private var sender: Sender? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    /**
     * Supplies the sender's DACP identity from its RTSP headers; cheap no-op on repeats.
     * Commands go only to [address], the connected sender, never to whoever answers mDNS.
     */
    @Synchronized
    fun configure(dacpId: String?, activeRemote: String?, address: InetAddress?) {
        if (dacpId == null || activeRemote == null) return
        val current = sender
        if (current != null && current.id == dacpId && current.token == activeRemote && current.address == address) return
        if (dacpId.toULongOrNull(16) == null || activeRemote.isEmpty() || !activeRemote.all { it.isLetterOrDigit() }) return
        Logger.i("DACP configured: id=$dacpId")
        sender = Sender(dacpId, activeRemote, address).also(::startDiscovery)
    }

    /** Session over: forget the sender and its token. */
    @Synchronized
    fun clear() {
        sender = null
        stopDiscovery()
    }

    /**
     * Queues a command. False if there is no reachable sender (the key should stay local);
     * otherwise [onResult] reports whether the sender accepted it.
     */
    fun send(command: String, onResult: (Boolean) -> Unit = {}): Boolean {
        val target = sender ?: return false
        val endpoint = target.endpoint ?: return false
        if (pending.get() >= MAX_PENDING) return true   // key held on a slow network
        pending.incrementAndGet()
        scope.launch {
            val status = try {
                sendDacp(endpoint, command, target.token)
            } catch (e: IOException) {
                Logger.w("DACP $command failed: ${e.message}")
                // The port changes when the sender's service restarts.
                rediscover(target)
                -1
            } finally {
                pending.decrementAndGet()
            }
            Logger.i("DACP $command → HTTP $status")
            onResult(status in 200..299)
        }
        return true
    }

    fun stop() {
        clear()
        scope.cancel()
        worker.close()
    }

    @Synchronized
    private fun rediscover(target: Sender) {
        if (sender !== target) return
        target.endpoint = null
        target.resolveAttempts = 0
        startDiscovery(target)
    }

    @Synchronized
    private fun startDiscovery(target: Sender) {
        stopDiscovery()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                if (isDacpService(info.serviceName, target.id)) resolve(target, info)
            }
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Logger.w("DACP discovery start failed: $errorCode")
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = listener
        runCatching { nsdManager.discoverServices(DACP_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { Logger.e("DACP discovery failed to start", it) }
    }

    private fun resolve(target: Sender, info: NsdServiceInfo) {
        if (sender !== target || target.endpoint != null) return
        val listener = object : NsdManager.ResolveListener {
            override fun onServiceResolved(resolved: NsdServiceInfo) = onResolved(target, resolved)
            override fun onResolveFailed(failed: NsdServiceInfo, errorCode: Int) {
                // Android resolves one service at a time and rejects the rest as "already active".
                Logger.w("DACP resolve failed: $errorCode")
                if (++target.resolveAttempts < MAX_RESOLVE_ATTEMPTS) scope.launch {
                    delay(RESOLVE_RETRY_MS)
                    resolve(target, info)
                }
            }
        }
        runCatching { nsdManager.resolveService(info, listener) }
            .onFailure { Logger.e("DACP resolve failed to start", it) }
    }

    @Synchronized
    private fun onResolved(target: Sender, info: NsdServiceInfo) {
        if (sender !== target) return
        // UxPlay does not report the sender's address; only then use the mDNS one.
        val address = target.address ?: info.host ?: return
        target.endpoint = InetSocketAddress(address, info.port)
        Logger.i("DACP resolved: port ${info.port}")
        stopDiscovery()
    }

    @Synchronized
    private fun stopDiscovery() {
        discoveryListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
        discoveryListener = null
    }

    private companion object {
        const val DACP_SERVICE_TYPE = "_dacp._tcp"
        const val MAX_PENDING = 8
        const val MAX_RESOLVE_ATTEMPTS = 10
        const val RESOLVE_RETRY_MS = 500L
    }
}

/** Compares as numbers: senders differ in letter case and leading zeros. */
internal fun isDacpService(serviceName: String?, dacpId: String): Boolean {
    val prefix = "iTunes_Ctrl_"
    if (serviceName == null || !serviceName.startsWith(prefix, ignoreCase = true)) return false
    val advertised = serviceName.substring(prefix.length).toULongOrNull(16)
    return advertised != null && advertised == dacpId.toULongOrNull(16)
}

/** Sends one command and returns the HTTP status. A plain socket keeps scoped IPv6 addresses usable. */
@Throws(IOException::class)
internal fun sendDacp(endpoint: InetSocketAddress, command: String, token: String, timeoutMs: Int = 2_000): Int =
    Socket().use { socket ->
        socket.connect(endpoint, timeoutMs)
        socket.soTimeout = timeoutMs
        val ip = endpoint.address.hostAddress.orEmpty().substringBefore('%')
        val host = if (':' in ip) "[$ip]" else ip
        socket.getOutputStream().apply {
            write(("GET /ctrl-int/1/$command HTTP/1.1\r\nHost: $host:${endpoint.port}\r\n" +
                "Active-Remote: $token\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
            flush()
        }
        val input = socket.getInputStream()
        val status = StringBuilder()
        while (status.length < 128) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) break
            status.append(b.toChar())
        }
        status.split(' ').getOrNull(1)?.trim()?.toIntOrNull() ?: throw IOException("invalid DACP response")
    }

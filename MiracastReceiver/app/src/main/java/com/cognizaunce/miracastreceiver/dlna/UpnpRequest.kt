package com.cognizaunce.miracastreceiver.dlna

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.util.TreeMap

/** One HTTP request to the DLNA server. */
internal class UpnpRequest(val method: String, val path: String, val headers: Map<String, String>, val body: String)

private const val MAX_HEADER_BYTES = 64 * 1024
private const val MAX_BODY_BYTES = 512 * 1024

/**
 * Reads a request with size limits, since anyone on the LAN can connect.
 * Null for an empty or unusable request line; throws if a limit is exceeded.
 */
@Throws(IOException::class)
internal fun readUpnpRequest(input: InputStream): UpnpRequest? {
    var headerBytes = 0
    fun line(): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0 && bytes.size() == 0) return null
            if (b < 0 || b == '\n'.code) return bytes.toString("UTF-8").trimEnd('\r')
            if (++headerBytes > MAX_HEADER_BYTES) throw IOException("DLNA request header too large")
            bytes.write(b)
        }
    }

    val parts = (line() ?: return null).split(" ")
    val headers = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
    while (true) {
        val line = line()
        if (line.isNullOrEmpty()) break
        val index = line.indexOf(':')
        if (index > 0) headers[line.substring(0, index).trim()] = line.substring(index + 1).trim()
    }
    if (parts.size < 2) return null

    val length = headers["Content-Length"]?.toLongOrNull() ?: 0L
    if (length > MAX_BODY_BYTES) throw IOException("DLNA request body too large: $length bytes")
    val body = ByteArray(length.coerceAtLeast(0L).toInt())
    var read = 0
    try {
        while (read < body.size) {
            val n = input.read(body, read, body.size - read)
            if (n < 0) break
            read += n
        }
    } catch (_: SocketTimeoutException) {
        // Some clients declare more than they send; use what arrived.
    }
    return UpnpRequest(parts[0], parts[1], headers, String(body, 0, read, Charsets.UTF_8))
}

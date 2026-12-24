package com.cognizaunce.miracastreceiver.airplay

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread

class DacpClientTest {
    @Test fun matchesTheSendersServiceDespiteCaseAndLeadingZeros() {
        assertTrue(isDacpService("iTunes_Ctrl_56B29BB6CB904862", "56B29BB6CB904862"))
        assertTrue(isDacpService("iTunes_Ctrl_56b29bb6cb904862", "56B29BB6CB904862"))
        assertTrue(isDacpService("iTunes_Ctrl_B29BB6CB904862", "00B29BB6CB904862"))
        assertFalse(isDacpService("iTunes_Ctrl_56B29BB6CB904863", "56B29BB6CB904862"))
        assertFalse(isDacpService("iTunes_Ctrl_not-hex", "not-hex"))
        assertFalse(isDacpService(null, "1"))
    }

    /** Answers one connection and returns the request it received. */
    private fun exchange(reply: String): Pair<CompletableFuture<String>, InetSocketAddress> {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val request = CompletableFuture<String>()
        thread(isDaemon = true) {
            server.use { it.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                request.complete(generateSequence { reader.readLine()?.ifEmpty { null } }.joinToString("\n"))
                socket.getOutputStream().write(reply.toByteArray())
            } }
        }
        return request to InetSocketAddress("127.0.0.1", server.localPort)
    }

    @Test fun sendsTheCommandWithTheSendersToken() {
        val (request, endpoint) = exchange("HTTP/1.1 204 No Content\r\n\r\n")
        assertEquals(204, sendDacp(endpoint, "volumeup", "1986535575"))
        assertEquals("GET /ctrl-int/1/volumeup HTTP/1.1\nHost: 127.0.0.1:${endpoint.port}\n" +
            "Active-Remote: 1986535575\nConnection: close", request.get())
    }

    @Test fun reportsARefusal() {
        val (_, endpoint) = exchange("HTTP/1.1 403 Forbidden\r\n\r\n")
        assertEquals(403, sendDacp(endpoint, "playpause", "1"))
    }

    @Test(expected = IOException::class) fun rejectsAnswersThatAreNotHttp() {
        val (_, endpoint) = exchange("nonsense")
        sendDacp(endpoint, "playpause", "1")
    }
}

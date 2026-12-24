package com.cognizaunce.miracastreceiver.dlna

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException

class UpnpRequestTest {
    private fun read(text: String) = readUpnpRequest(text.byteInputStream())

    @Test fun readsHeadersInAnyCaseAndMultiByteBodies() {
        val body = "<CurrentURI>file:///sdcard/Vidéo ñ.mp4</CurrentURI>"
        val request = read("POST /control/AVTransport HTTP/1.1\r\ncontent-length: ${body.toByteArray().size}\r\nSOAPACTION: \"x#Play\"\r\n\r\n$body")!!
        assertEquals("POST", request.method)
        assertEquals("/control/AVTransport", request.path)
        assertEquals("\"x#Play\"", request.headers["SOAPAction"])
        assertEquals(body, request.body)
    }

    @Test fun readsBodiesThatArriveInPieces() {
        val bytes = "POST /c HTTP/1.1\r\nContent-Length: 5\r\n\r\nhello".toByteArray()
        val slow = object : InputStream() {
            var pos = 0
            override fun read() = if (pos < bytes.size) bytes[pos++].toInt() else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int = read().also { if (it >= 0) b[off] = it.toByte() }.let { if (it < 0) -1 else 1 }
        }
        assertEquals("hello", readUpnpRequest(slow)!!.body)
    }

    @Test fun usesAShortBodyInsteadOfFailing() {
        assertEquals("abc", read("POST /c HTTP/1.1\r\nContent-Length: 10\r\n\r\nabc")!!.body)
        val head = "POST /c HTTP/1.1\r\nContent-Length: 10\r\n\r\n".byteInputStream()
        val stalled = object : InputStream() {
            override fun read() = head.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw SocketTimeoutException()
        }
        assertEquals("", readUpnpRequest(stalled)!!.body)
    }

    @Test fun ignoresEmptyAndInvalidRequests() {
        assertNull(read(""))
        assertNull(read("nonsense\r\n\r\n"))
        assertEquals("", read("GET /device.xml HTTP/1.1\r\nContent-Length: -5\r\n\r\n")!!.body)
    }

    @Test fun rejectsOversizedRequests() {
        for (request in listOf(
            "POST /c HTTP/1.1\r\nContent-Length: 2000000000\r\n\r\n",
            "POST /c HTTP/1.1\r\nContent-Length: 99999999999999\r\n\r\n",
            "GET /" + "a".repeat(100_000),
            "GET / HTTP/1.1\r\n" + "X: y\r\n".repeat(50_000)
        )) assertThrows(IOException::class.java) { read(request) }
    }
}

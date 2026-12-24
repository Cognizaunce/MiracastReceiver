package com.cognizaunce.miracastreceiver.airplay

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class AirPlayInputLimitsTest {
    @Test fun aFloodOfBlankLinesDoesNotOverflowTheStack() {
        val input = "\r\n".repeat(500_000) + "OPTIONS * RTSP/1.0\r\nCSeq: 7\r\n\r\n"
        val request = RtspRequestReader(65536, 65536).read(ByteArrayInputStream(input.toByteArray()))
        assertEquals("7", request?.headers?.get("CSeq"))
        assertNull(RtspRequestReader(65536, 65536).read(ByteArrayInputStream("\r\n".repeat(500_000).toByteArray())))
    }

    @Test fun aVideoUnitThatNeverEndsIsDropped() {
        val stream = ByteArrayOutputStream()
        fun frame(vararg head: Int, size: Int) {
            val rtp = ByteArray(12 + size).also { it[0] = 0x80.toByte() }
            head.forEachIndexed { i, b -> rtp[12 + i] = b.toByte() }
            stream.write(byteArrayOf('$'.code.toByte(), 0, (rtp.size shr 8).toByte(), rtp.size.toByte()))
            stream.write(rtp)
        }
        frame(0x7C, 0x85, size = 60_000)                         // FU-A start
        repeat(200) { frame(0x7C, 0x05, size = 60_000) }         // 12 MB of middles
        frame(0x7C, 0x45, size = 100)                            // its end arrives too late
        frame(0x65, 1, 2, size = 3)                              // a normal unit
        val units = mutableListOf<ByteArray>()
        RtpInterleaved.readLoop(ByteArrayInputStream(stream.toByteArray()), { unit, _ -> units += unit }, {})
        assertArrayEquals(byteArrayOf(0x65, 1, 2), units.single())
    }
}

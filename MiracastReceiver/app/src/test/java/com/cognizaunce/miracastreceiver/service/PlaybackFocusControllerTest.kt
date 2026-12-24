package com.cognizaunce.miracastreceiver.service

import org.junit.Assert.*
import org.junit.Test
import com.cognizaunce.miracastreceiver.service.PlaybackSessionManager.Source

class PlaybackFocusControllerTest {
    private class Fixture {
        val manager = PlaybackSessionManager()
        val requests = mutableListOf<() -> Unit>()
        val stopped = mutableListOf<Source>()
        var abandonCount = 0
        var grant = true
        val focus: PlaybackFocusController = PlaybackFocusController(
            request = { listener ->
                requests += listener
                grant
            },
            abandon = { abandonCount++ },
            onLost = { manager.stop(); focusRelease() }
        )

        private fun focusRelease(): Unit = focus.release()

        fun begin(source: Source): PlaybackSessionManager.Session? {
            val session = manager.begin(source) { stopped += source }
            if (focus.acquire()) return session
            manager.end(session)
            focus.release()
            return null
        }
    }

    @Test fun oldFocusCallbackCannotStopANewAppOwnedRequest() {
        val fixture = Fixture()
        fixture.begin(Source.MIRACAST)
        val oldLoss = fixture.requests.single()
        fixture.focus.release()
        val dlna = fixture.begin(Source.DLNA)

        oldLoss()
        assertEquals(dlna, fixture.manager.active)
        fixture.requests.last().invoke()
        assertNull(fixture.manager.active)
        assertEquals(listOf(Source.MIRACAST, Source.DLNA), fixture.stopped)
    }

    @Test fun currentAppFocusLossStillReleasesPictureAndTransportOnce() {
        val fixture = Fixture()
        val session = fixture.begin(Source.MIRACAST)!!
        var playerStops = 0
        fixture.manager.bind(session) { playerStops++ }
        val loss = fixture.requests.single()

        loss()
        loss()

        assertNull(fixture.manager.active)
        assertEquals(1, playerStops)
        assertEquals(listOf(Source.MIRACAST), fixture.stopped)
        assertEquals(1, fixture.abandonCount)
    }

    @Test fun deniedFocusStillRejectsAppManagedPlayback() {
        val fixture = Fixture().apply { grant = false }
        assertNull(fixture.begin(Source.DLNA))
        assertNull(fixture.manager.active)
        assertEquals(listOf(Source.DLNA), fixture.stopped)
        assertEquals(1, fixture.abandonCount)
    }
}

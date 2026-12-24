package com.cognizaunce.miracastreceiver.airplay

import android.view.KeyEvent.*
import org.junit.Assert.*
import org.junit.Test

class AirPlayRemoteKeysTest {
    private var reachable = true
    private var accepts = true
    private var reportsVolume = true
    private val sent = mutableListOf<String>()
    private val local = mutableListOf<Int>()
    private val delayed = mutableListOf<() -> Unit>()
    private val keys: AirPlayRemoteKeys = AirPlayRemoteKeys(
        send = { command, onResult ->
            if (reachable) {
                sent += command
                if (command.startsWith("volume") && reportsVolume) senderReportsVolume()
                onResult(accepts)
            }
            reachable
        },
        localVolume = { local += it },
        later = { _, block -> delayed += block }
    )

    private fun senderReportsVolume(): Unit = keys.onSenderVolume()
    private fun timePasses() = delayed.toList().also { delayed.clear() }.forEach { it() }
    private fun press(key: Int): Boolean {
        val handled = keys.onKey(key, true, 0)
        assertEquals("press and release go to the same place", handled, keys.onKey(key, false, 0))
        timePasses()
        return handled
    }

    @Test fun volumeGoesToASenderThatObeysIt() {
        assertTrue(press(KEYCODE_VOLUME_UP))
        assertTrue(press(KEYCODE_VOLUME_DOWN))
        assertEquals(listOf("volumeup", "volumedown"), sent)
        assertTrue(local.isEmpty())
    }

    @Test fun volumeFallsBackWhenTheSenderIgnoresIt() {
        reportsVolume = false
        assertTrue(press(KEYCODE_VOLUME_UP))
        assertEquals("the ignored press still takes effect", listOf(KEYCODE_VOLUME_UP), local)
        assertFalse("later presses go straight to the system", press(KEYCODE_VOLUME_UP))
        assertEquals(1, sent.size)
    }

    @Test fun volumeFallsBackWhenTheSenderRefusesIt() {
        accepts = false
        reportsVolume = false
        assertTrue(press(KEYCODE_VOLUME_DOWN))
        assertEquals(listOf(KEYCODE_VOLUME_DOWN), local)
        assertFalse(press(KEYCODE_VOLUME_DOWN))
    }

    @Test fun aSenderAtFullVolumeIsStillInControl() {
        press(KEYCODE_VOLUME_UP)
        reportsVolume = false
        assertTrue(press(KEYCODE_VOLUME_UP))
        assertTrue(local.isEmpty())
    }

    @Test fun keysStayLocalWithoutASender() {
        reachable = false
        assertFalse(press(KEYCODE_VOLUME_UP))
        assertFalse(press(KEYCODE_MEDIA_PLAY_PAUSE))
    }

    @Test fun playbackKeysAreSentOncePerPress() {
        assertTrue(keys.onKey(KEYCODE_MEDIA_NEXT, true, 0))
        assertTrue(keys.onKey(KEYCODE_MEDIA_NEXT, true, 1))
        assertTrue(keys.onKey(KEYCODE_MEDIA_NEXT, false, 0))
        assertEquals(listOf("nextitem"), sent)
    }

    @Test fun releasingFastForwardResumesPlayback() {
        press(KEYCODE_MEDIA_FAST_FORWARD)
        assertEquals(listOf("beginff", "playresume"), sent)
    }

    @Test fun holdingVolumeRepeatsAtAReducedRate() {
        for (repeat in 0..6) assertTrue(keys.onKey(KEYCODE_VOLUME_UP, true, repeat))
        assertEquals(3, sent.size)
    }

    @Test fun otherKeysAreNeverSent() {
        for (key in listOf(KEYCODE_A, KEYCODE_ENTER, KEYCODE_BACK, KEYCODE_DPAD_CENTER, KEYCODE_HOME)) assertFalse(press(key))
        assertTrue(sent.isEmpty())
    }

    @Test fun aNewSenderGetsAFreshStart() {
        reportsVolume = false
        keys.onKey(KEYCODE_VOLUME_UP, true, 0)
        keys.reset()
        timePasses()
        assertTrue("a result from the old session is ignored", local.isEmpty())
        reportsVolume = true
        assertTrue(press(KEYCODE_VOLUME_UP))
    }
}

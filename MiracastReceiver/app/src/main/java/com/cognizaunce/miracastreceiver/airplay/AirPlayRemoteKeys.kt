package com.cognizaunce.miracastreceiver.airplay

import android.view.KeyEvent

/**
 * Sends the TV remote's playback and volume keys to the AirPlay sender.
 *
 * Not every Apple device obeys volume commands, and some accept but ignore them. A volume press
 * counts as working once the sender reports a new volume; otherwise it and later presses
 * change this device's volume, so the keys never go dead.
 *
 * @param send queues a DACP command; false if no sender is reachable
 * @param localVolume applies a volume key to this device
 * @param later runs a block after a delay in ms
 */
internal class AirPlayRemoteKeys(
    private val send: (command: String, onResult: (Boolean) -> Unit) -> Boolean,
    private val localVolume: (keyCode: Int) -> Unit,
    private val later: (delayMs: Long, block: () -> Unit) -> Unit
) {
    /** Keys whose press went to the sender; their release must not reach the system either. */
    private val held = mutableSetOf<Int>()
    private var volumeWorks: Boolean? = null
    private var volumeReports = 0
    private var session = 0

    /** True if the key was handled. */
    @Synchronized
    fun onKey(keyCode: Int, down: Boolean, repeatCount: Int): Boolean {
        val command = COMMANDS[keyCode] ?: return false
        if (!down) {
            if (!held.remove(keyCode)) return false
            if (keyCode in SEEK_KEYS) send("playresume") {}
            return true
        }
        if (repeatCount > 0) {
            if (keyCode !in held) return false
            if (keyCode !in REPEATING_KEYS || repeatCount % 3 != 0) return true
        }
        val handled = if (keyCode in VOLUME_KEYS) sendVolume(keyCode, command) else send(command) {}
        if (handled) held += keyCode else held -= keyCode
        return handled
    }

    private fun sendVolume(keyCode: Int, command: String): Boolean {
        if (volumeWorks == false) return false
        val reports = volumeReports
        val current = session
        return send(command) { accepted ->
            if (!accepted) settle(current, keyCode, works = false)
            else later(VOLUME_REPORT_MS) { settle(current, keyCode, works = null, reportsBefore = reports) }
        }
    }

    @Synchronized
    private fun settle(from: Int, keyCode: Int, works: Boolean?, reportsBefore: Int = 0) {
        if (from != session) return
        // Once confirmed, no report only means the volume is already at its limit.
        val worked = works ?: (volumeWorks == true || volumeReports != reportsBefore)
        if (volumeWorks != true) volumeWorks = worked
        if (!worked) localVolume(keyCode)
    }

    /** The sender set a new AirPlay volume. */
    @Synchronized
    fun onSenderVolume() {
        volumeReports++
    }

    @Synchronized
    fun reset() {
        session++
        held.clear()
        volumeWorks = null
    }

    private companion object {
        const val VOLUME_REPORT_MS = 1_500L
        val COMMANDS = mapOf(
            KeyEvent.KEYCODE_VOLUME_UP to "volumeup",
            KeyEvent.KEYCODE_VOLUME_DOWN to "volumedown",
            KeyEvent.KEYCODE_VOLUME_MUTE to "mutetoggle",
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to "playpause",
            KeyEvent.KEYCODE_MEDIA_PLAY to "play",
            KeyEvent.KEYCODE_MEDIA_PAUSE to "pause",
            KeyEvent.KEYCODE_MEDIA_STOP to "stop",
            KeyEvent.KEYCODE_MEDIA_NEXT to "nextitem",
            KeyEvent.KEYCODE_MEDIA_PREVIOUS to "previtem",
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD to "beginff",
            KeyEvent.KEYCODE_MEDIA_REWIND to "beginrew"
        )
        val VOLUME_KEYS = setOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE)
        val REPEATING_KEYS = setOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN)
        val SEEK_KEYS = setOf(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND)
    }
}

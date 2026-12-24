package com.cognizaunce.miracastreceiver.service

/** Main-thread audio focus policy. */
internal class PlaybackFocusController(
    private val request: (() -> Unit) -> Boolean,
    private val abandon: () -> Unit,
    private val onLost: () -> Unit
) {
    private var generation = 0L
    private var requested = false
    private var held = false

    fun acquire(): Boolean {
        if (held) return true
        val current = ++generation
        requested = true
        val granted = request {
            if (requested && generation == current) onLost()
        }
        if (generation != current) return false
        held = granted
        return granted
    }

    fun release() {
        // Invalidate queued callbacks before abandoning the platform request.
        generation++
        val needsRelease = requested
        requested = false
        held = false
        if (needsRelease) abandon()
    }
}

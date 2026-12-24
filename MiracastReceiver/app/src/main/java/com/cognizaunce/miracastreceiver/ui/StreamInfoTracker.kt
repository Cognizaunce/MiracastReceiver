package com.cognizaunce.miracastreceiver.ui

import android.os.SystemClock

/**
 * Turns each source's running totals into current rates.
 *
 * AirPlay mirroring (StreamStats) and Miracast (RtpReceiver) only add up bytes/frames;
 * the UI diffs them once a second: no collection cost, no time windows.
 */
class StreamInfoTracker {

    /** One sample. All 0 on the first (no baseline). */
    data class Sample(val bitrateBps: Long, val bytesPerSec: Long, val fps: Int)

    private var lastSampleMs = 0L
    private var lastBytes = 0L
    private var lastFrames = 0L

    /** Reset on source change so old totals do not skew the first diff. */
    fun reset() {
        lastSampleMs = 0L
        lastBytes = 0L
        lastFrames = 0L
    }

    /**
     * Sample total bytes and frames.
     * Restarts if [totalBytes] or [totalFrames] drops (counter reset).
     */
    fun sample(totalBytes: Long, totalFrames: Long): Sample {
        val now = SystemClock.elapsedRealtime()
        val elapsedMs = now - lastSampleMs
        val isFirst = lastSampleMs == 0L
        val restarted = totalBytes < lastBytes || totalFrames < lastFrames

        val sample = if (isFirst || restarted || elapsedMs <= 0) {
            Sample(0L, 0L, 0)
        } else {
            val bytes = totalBytes - lastBytes
            val frames = totalFrames - lastFrames
            Sample(
                bitrateBps = bytes * 8 * 1000 / elapsedMs,
                bytesPerSec = bytes * 1000 / elapsedMs,
                fps = (frames * 1000 / elapsedMs).toInt()
            )
        }

        lastSampleMs = now
        lastBytes = totalBytes
        lastFrames = totalFrames
        return sample
    }

    companion object {
        /** Bitrate in kbps / Mbps. */
        fun formatBitrate(bps: Long): String = when {
            bps <= 0 -> "—"
            bps >= 1_000_000 -> String.format("%.1f Mbps", bps / 1_000_000.0)
            else -> "${bps / 1000} kbps"
        }

        /** Speed in KB/s / MB/s. */
        fun formatSpeed(bytesPerSec: Long): String = when {
            bytesPerSec <= 0 -> "—"
            bytesPerSec >= 1024 * 1024 -> String.format("%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
            else -> "${bytesPerSec / 1024} KB/s"
        }

        /** Resolution; placeholder if either side is 0. */
        fun formatResolution(width: Int, height: Int): String =
            if (width > 0 && height > 0) "${width}x$height" else "—"

        fun formatFps(fps: Float): String =
            if (fps > 0f) String.format("%.0f fps", fps) else "—"

        /** MIME type → common name; unknown ones lose the "video/" prefix. */
        fun formatCodec(mimeType: String?): String = when (mimeType?.lowercase()) {
            null, "" -> "—"
            "video/avc" -> "H.264 (AVC)"
            "video/hevc" -> "H.265 (HEVC)"
            "video/av01" -> "AV1"
            "video/x-vnd.on2.vp9" -> "VP9"
            "video/x-vnd.on2.vp8" -> "VP8"
            "video/mpeg2" -> "MPEG-2"
            "video/mp4v-es" -> "MPEG-4"
            "video/3gpp" -> "H.263"
            "video/dolby-vision" -> "Dolby Vision"
            else -> mimeType.removePrefix("video/").uppercase()
        }

        /**
         * Label columns in monospace: CJK characters take 2,
         * combining marks (Thai etc.) 0.
         */
        fun labelWidth(label: String): Int = label.sumOf { c ->
            when {
                Character.getType(c) == Character.NON_SPACING_MARK.toInt() -> 0
                c.code >= 0x2E80 -> 2
                else -> 1
            }.toInt()
        }

        /** Pad a label so monospaced values line up. */
        fun padLabel(label: String, columns: Int = 12): String =
            label + " ".repeat((columns - labelWidth(label)).coerceAtLeast(1))
    }
}

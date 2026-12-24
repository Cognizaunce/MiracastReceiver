package com.cognizaunce.miracastreceiver.discovery

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.cognizaunce.miracastreceiver.util.AppSettings
import com.cognizaunce.miracastreceiver.utils.CodecUtils
import com.cognizaunce.miracastreceiver.utils.NetworkUtils

/**
 * Provides device information
 */
class DeviceInfoProvider(private val context: Context) {

    /**
     * Public device name for AirPlay / DLNA / Google Cast / custom discovery.
     *
     * In-app name first, then the system name (Settings.Global `device_name`),
     * so renaming the TV applies everywhere; else "manufacturer model".
     * Settings.Global.DEVICE_NAME is API 25+, so use the key string.
     */
    fun getDeviceName(): String {
        AppSettings.getReceiverName(context).takeIf { it.isNotBlank() }?.let { return it }
        val systemName = try {
            Settings.Global.getString(context.contentResolver, "device_name")
        } catch (e: Exception) {
            null
        }
        return systemName?.trim()?.takeIf { it.isNotEmpty() }
            ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifEmpty { "Android TV" }
    }

    fun getDeviceId(): String {
        return "${Build.MANUFACTURER}-${Build.MODEL}-${Build.SERIAL}"
            .replace(" ", "-")
            .replace("/", "-")
    }

    fun getDeviceInfo(): Map<String, String> {
        val videoConfig = CodecUtils.getRecommendedVideoConfig()

        return mapOf(
            "name" to getDeviceName(),
            "model" to Build.MODEL,
            "manufacturer" to Build.MANUFACTURER,
            "android_version" to Build.VERSION.RELEASE,
            "sdk" to Build.VERSION.SDK_INT.toString(),
            "ip" to (NetworkUtils.getLocalIpAddress(context) ?: "unknown"),
            "h264" to CodecUtils.isVideoDecoderSupported(CodecUtils.MIME_VIDEO_H264).toString(),
            "h265" to CodecUtils.isVideoDecoderSupported(CodecUtils.MIME_VIDEO_H265).toString(),
            "recommended_codec" to videoConfig.mimeType,
            "max_width" to videoConfig.width.toString(),
            "max_height" to videoConfig.height.toString(),
            "max_fps" to videoConfig.frameRate.toString()
        )
    }
}

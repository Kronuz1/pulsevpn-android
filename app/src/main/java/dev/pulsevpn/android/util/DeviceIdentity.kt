package dev.pulsevpn.android.util

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import dev.pulsevpn.android.data.PulseDb
import dev.pulsevpn.android.model.AppSettings
import java.security.MessageDigest
import java.util.Locale

object DeviceIdentity {
    private const val KEY_DEVICE_HWID = "device_hwid"
    private const val MAX_HWID_LEN = 36
    private const val KNOWN_BAD_ANDROID_ID = "9774d56d682e549c"

    data class DeviceHeaders(
        val hwid: String,
        val deviceOs: String,
        val osVersion: String,
        val deviceModel: String,
        val userAgent: String
    )

    internal fun deriveHwidFromSeed(seed: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest("pulsevpn-android-hwid:$seed".toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(24)
        for (i in 0 until 12) {
            sb.append(String.format(Locale.US, "%02x", digest[i]))
        }
        return sb.toString()
    }

    fun sanitizeCustomHwid(raw: String): String =
        raw.trim()
            .filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' }
            .take(MAX_HWID_LEN)

    internal fun sanitizeHeaderValue(raw: String, maxLen: Int = 64): String =
        raw.trim()
            .filter { it.code in 0x20..0x7E }
            .replace(Regex("\\s+"), " ")
            .take(maxLen)

    internal fun formatDeviceModel(manufacturer: String, model: String): String {
        val mfg = sanitizeHeaderValue(manufacturer, 32)
        val mdl = sanitizeHeaderValue(model, 48)
        return when {
            mdl.isEmpty() -> mfg.ifEmpty { "Android Device" }
            mfg.isEmpty() -> mdl
            mdl.startsWith(mfg, ignoreCase = true) -> mdl
            else -> sanitizeHeaderValue("$mfg $mdl", 64)
        }
    }

    @SuppressLint("HardwareIds")
    fun resolveDefaultHwid(context: Context, db: PulseDb): String {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()?.trim()

        if (!androidId.isNullOrEmpty() && !androidId.equals(KNOWN_BAD_ANDROID_ID, ignoreCase = true)) {
            return deriveHwidFromSeed(androidId)
        }
        db.getAutoState(KEY_DEVICE_HWID)?.takeIf { it.length in 8..MAX_HWID_LEN }?.let { return it }
        val generated = SecurityUtils.secureRandomHex(12)
        db.setAutoState(KEY_DEVICE_HWID, generated)
        return generated
    }

    fun currentDeviceModel(): String = formatDeviceModel(Build.MANUFACTURER.orEmpty(), Build.MODEL.orEmpty())

    fun currentOsVersion(): String = sanitizeHeaderValue(Build.VERSION.RELEASE.orEmpty(), 24).ifEmpty { Build.VERSION.SDK_INT.toString() }

    fun resolveDeviceHeaders(
        context: Context,
        db: PulseDb,
        settings: AppSettings,
        appVersion: String
    ): DeviceHeaders? {
        if (!settings.sendDeviceHwid) return null
        val custom = sanitizeCustomHwid(settings.customHwid)
        val hwid = custom.ifEmpty { resolveDefaultHwid(context, db) }
        val osVer = currentOsVersion()
        val model = currentDeviceModel()
        val ver = sanitizeHeaderValue(appVersion, 24).ifEmpty { "1.4.0" }
        val ua = "PulseVPN-Android/$ver (Android $osVer; $model) sing-box/1.14"
        return DeviceHeaders(
            hwid = hwid,
            deviceOs = "Android",
            osVersion = osVer,
            deviceModel = model,
            userAgent = ua
        )
    }
}

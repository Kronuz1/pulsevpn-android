package dev.pulsevpn.android.util

import dev.pulsevpn.android.data.PulseDb
import dev.pulsevpn.android.engine.RuleSetManager
import dev.pulsevpn.android.engine.UpdateChecker
import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.AutoSelectSettings
import dev.pulsevpn.android.util.SecurityUtils.writeTextAtomically
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SecurityAndHelpersTest {

    @Test
    fun `redactUrl hides query tokens and opaque path secrets`() {
        val redacted = SecurityUtils.redactUrl("https://sub.example.com/sub/abcdef1234567890abcdef?token=mySecret&name=main&uuid=1234")
        assertFalse(redacted.contains("mySecret"))
        assertFalse(redacted.contains("abcdef1234567890abcdef"))
        assertFalse(redacted.contains("1234"))
        assertTrue(redacted.contains("token=***"))
        assertTrue(redacted.contains("uuid=***"))
        assertTrue(redacted.contains("name=main"))
    }

    @Test
    fun `redactText scrubs URLs inside OkHttp error messages`() {
        val msg = "Failed to connect to https://panel.example.com/api/sub?key=supersecret123: timeout"
        val clean = SecurityUtils.redactText(msg)
        assertFalse(clean.contains("supersecret123"))
        assertTrue(clean.contains("key=***"))
    }

    @Test
    fun `secureRandomHex generates distinct hex strings of expected length`() {
        val a = SecurityUtils.secureRandomHex(24)
        val b = SecurityUtils.secureRandomHex(24)
        assertEquals(48, a.length)
        assertNotEquals(a, b)
        assertTrue(a.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun `writeTextAtomically writes and overwrites target cleanly`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "pulsevpn-atomic-${System.nanoTime()}")
        val f = File(dir, "config.json")
        try {
            f.writeTextAtomically("""{"v":1}""")
            assertEquals("""{"v":1}""", f.readText())
            f.writeTextAtomically("""{"v":2}""")
            assertEquals("""{"v":2}""", f.readText())
            assertFalse(File(dir, "config.json.tmp").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `AppSettings sanitized clamps out-of-range values and invalid test URLs`() {
        val bad = AppSettings(
            mixedPort = 0,
            clashApiPort = 1024,
            subAutoUpdateHours = -5,
            autoSelect = AutoSelectSettings(
                poolSize = 10000,
                checkIntervalSecs = 1,
                hysteresisStreak = 99,
                failoverThreshold = 0,
                testUrl = "javascript:alert(1)"
            )
        )
        val safe = bad.sanitized()
        assertEquals(1024, safe.mixedPort)
        assertNotEquals(safe.mixedPort, safe.clashApiPort)
        assertEquals(0, safe.subAutoUpdateHours)
        assertEquals(50, safe.autoSelect.poolSize)
        assertEquals(10, safe.autoSelect.checkIntervalSecs)
        assertEquals(10, safe.autoSelect.hysteresisStreak)
        assertEquals(1, safe.autoSelect.failoverThreshold)
        assertEquals("http://cp.cloudflare.com/generate_204", safe.autoSelect.testUrl)
    }

    @Test
    fun `RuleSetManager validates SRS magic header`() {
        val valid = ByteArray(32).also {
            it[0] = 'S'.code.toByte()
            it[1] = 'R'.code.toByte()
            it[2] = 'S'.code.toByte()
            it[3] = 2
        }
        assertTrue(RuleSetManager.isValidSrsBinary(valid))
        assertFalse(RuleSetManager.isValidSrsBinary("<html>404 Not Found</html>".toByteArray()))
        assertFalse(RuleSetManager.isValidSrsBinary(ByteArray(4)))
    }

    @Test
    fun `UpdateChecker version comparison and trusted URL validation`() {
        assertTrue(UpdateChecker.isNewerVersion("1.5.0", "1.4.0"))
        assertTrue(UpdateChecker.isNewerVersion("1.4.1", "1.4.0"))
        assertFalse(UpdateChecker.isNewerVersion("1.4.0", "1.4.0"))
        assertFalse(UpdateChecker.isNewerVersion("1.3.9", "1.4.0"))

        assertTrue(UpdateChecker.isTrustedReleaseUrl("https://github.com/Kronuz1/pulsevpn-android/releases/download/v1.5.0/app.apk"))
        assertFalse(UpdateChecker.isTrustedReleaseUrl("http://github.com/Kronuz1/pulsevpn-android/releases/download/v1.5.0/app.apk"))
        assertFalse(UpdateChecker.isTrustedReleaseUrl("https://evil.example.com/app.apk"))
    }

    @Test
    fun `PulseDb normalizeSubUrl canonicalizes host case and trailing slash`() {
        assertEquals(
            "https://example.com/sub?id=1",
            PulseDb.normalizeSubUrl("  HTTPS://EXAMPLE.COM/sub?id=1  ")
        )
        assertEquals(
            "https://example.com",
            PulseDb.normalizeSubUrl("https://example.com/")
        )
    }

    @Test
    fun `DeviceIdentity derives deterministic HWID within 36 chars and formats device model`() {
        val h1 = DeviceIdentity.deriveHwidFromSeed("android-id-sample-1234")
        val h2 = DeviceIdentity.deriveHwidFromSeed("android-id-sample-1234")
        val h3 = DeviceIdentity.deriveHwidFromSeed("other-device")
        assertEquals(h1, h2)
        assertNotEquals(h1, h3)
        assertEquals(24, h1.length)
        assertTrue(h1.length <= 36)

        assertEquals("vivo V2361A", DeviceIdentity.formatDeviceModel("vivo", "V2361A"))
        assertEquals("Samsung SM-S918B", DeviceIdentity.formatDeviceModel("samsung", "Samsung SM-S918B"))
        assertEquals("custom_HWID-01.a", DeviceIdentity.sanitizeCustomHwid("  custom_HWID-01.a\r\n!@#  "))
        assertEquals(36, DeviceIdentity.sanitizeCustomHwid("a".repeat(60)).length)
    }
}

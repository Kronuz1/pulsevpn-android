package dev.pulsevpn.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RuAppDetectorTest {

    @Test
    fun `detects Russian banks government and marketplaces`() {
        assertEquals("Банк", RuAppDetector.detectCategory("ru.sberbankmobile", "СберБанк", false))
        assertEquals("Банк", RuAppDetector.detectCategory("com.custom.clone", "Т-Банк Онлайн", false))
        assertEquals("Гос", RuAppDetector.detectCategory("ru.rostel", "Госуслуги", false))
        assertEquals("Маркет", RuAppDetector.detectCategory("ru.ozon.app.android", "Ozon", false))
        assertEquals("Яндекс", RuAppDetector.detectCategory("ru.yandex.taxi", "Яндекс Go", false))
    }

    @Test
    fun `never auto-whitelists VPN or blocked foreign apps`() {
        assertNull(RuAppDetector.detectCategory("com.google.android.youtube", "YouTube", false))
        assertNull(RuAppDetector.detectCategory("com.discord", "Discord", false))
        assertNull(RuAppDetector.detectCategory("org.telegram.messenger", "Telegram", false))
        assertNull(RuAppDetector.detectCategory("ru.fake.vpnclient", "My VPN", false))
    }
}

package com.campus.autologin

import com.campus.autologin.core.CampusLoginEngine
import com.campus.autologin.core.LocalWifiSnapshot
import com.campus.autologin.core.isEffectivelyOnline
import com.campus.autologin.data.AppConfig
import com.campus.autologin.data.LastResultState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CampusCoreLogicTest {

    @Test
    fun quietHours_crossDayAndSameDayBoundaries() {
        val disabled = AppConfig(quietHoursEnabled = false, quietStartMinutes = 23 * 60, quietEndMinutes = 7 * 60)
        assertFalse(disabled.isQuietHoursAt(0))

        val crossDay = AppConfig(quietHoursEnabled = true, quietStartMinutes = 23 * 60, quietEndMinutes = 7 * 60)
        assertFalse(crossDay.isQuietHoursAt(22 * 60 + 59))
        assertTrue(crossDay.isQuietHoursAt(23 * 60))
        assertTrue(crossDay.isQuietHoursAt(0))
        assertTrue(crossDay.isQuietHoursAt(6 * 60 + 59))
        assertFalse(crossDay.isQuietHoursAt(7 * 60))

        val sameDay = AppConfig(quietHoursEnabled = true, quietStartMinutes = 1 * 60, quietEndMinutes = 6 * 60)
        assertFalse(sameDay.isQuietHoursAt(0 * 60 + 59))
        assertTrue(sameDay.isQuietHoursAt(1 * 60))
        assertTrue(sameDay.isQuietHoursAt(5 * 60 + 59))
        assertFalse(sameDay.isQuietHoursAt(6 * 60))

        val identical = AppConfig(quietHoursEnabled = true, quietStartMinutes = 23 * 60, quietEndMinutes = 23 * 60)
        assertFalse(identical.isQuietHoursAt(23 * 60))
    }

    @Test
    fun effectivelyOnline_respectsCaptiveFlagAndGraceWindow() {
        val now = 1_000_000L
        val recentOk = LastResultState(isConnected = true, updatedAtMillis = now - 30_000L)
        val staleOk = LastResultState(isConnected = true, updatedAtMillis = now - 120_000L)

        val noWifi = LocalWifiSnapshot(hasWifi = false, ipv4 = null, isValidated = true, linkSpeedMbps = 0)
        assertFalse(noWifi.isEffectivelyOnline(recentOk, nowMs = now))

        val validated = LocalWifiSnapshot(hasWifi = true, ipv4 = "100.83.1.2", isValidated = true, linkSpeedMbps = 866)
        assertTrue(validated.isEffectivelyOnline(LastResultState(), nowMs = now))

        val unvalidatedPortal = LocalWifiSnapshot(
            hasWifi = true,
            ipv4 = "100.83.1.2",
            isValidated = false,
            linkSpeedMbps = 866,
            isCaptive = false
        )
        assertTrue(unvalidatedPortal.isEffectivelyOnline(recentOk, nowMs = now))
        assertFalse(unvalidatedPortal.isEffectivelyOnline(staleOk, nowMs = now))

        val explicitCaptive = unvalidatedPortal.copy(isCaptive = true)
        assertFalse(explicitCaptive.isEffectivelyOnline(recentOk, nowMs = now))
    }

    @Test
    fun portalDetection_identifiesPortalUrlsAndLoginPages() {
        assertTrue(CampusLoginEngine.looksLikePortalUrl("http://219.148.210.33:9090/?wlanacname=0086&usermac=aa"))
        assertTrue(CampusLoginEngine.looksLikePortalUrl("http://10.0.0.1/web/connect"))
        assertFalse(CampusLoginEngine.looksLikePortalUrl("http://192.168.1.1/index.html"))
        assertFalse(CampusLoginEngine.looksLikePortalUrl(null))

        assertTrue(CampusLoginEngine.looksLikePortalPage("<input name='web-auth-user'/>"))
        assertTrue(CampusLoginEngine.looksLikePortalPage("<form action='/login'><input type='password'/></form>"))
        assertFalse(CampusLoginEngine.looksLikePortalPage("<html><body>Success</body></html>"))
    }

    @Test
    fun randomMac_followsIeeeLocallyAdministeredBit() {
        // Locally administered bit (bit1 of first byte = 1): x2/x6/xA/xE
        assertTrue(CampusLoginEngine.looksLikeRandomMac("da:78:1b:03:9b:69"))
        assertTrue(CampusLoginEngine.looksLikeRandomMac("02:00:00:00:00:00"))
        assertTrue(CampusLoginEngine.looksLikeRandomMac("f6:12:34:56:78:9a"))
        assertTrue(CampusLoginEngine.looksLikeRandomMac("4a:11:22:33:44:55"))
        assertTrue(CampusLoginEngine.looksLikeRandomMac("8e:aa:bb:cc:dd:ee"))
        assertTrue(CampusLoginEngine.looksLikeRandomMac(""))
        assertTrue(CampusLoginEngine.looksLikeRandomMac("00:00:00:00:00:00"))

        // Universally administered (hardware) MACs: bit1 = 0
        assertFalse(CampusLoginEngine.looksLikeRandomMac("dc:a6:32:11:22:33"))
        assertFalse(CampusLoginEngine.looksLikeRandomMac("00:1a:2b:3c:4d:5e"))
        assertFalse(CampusLoginEngine.looksLikeRandomMac("a4:5e:60:aa:bb:cc"))
    }

    @Test
    fun gatewayErrorTranslation_mapsKnownFailureCategories() {
        assertTrue(CampusLoginEngine.translateGatewayError("invalid password").contains("账号或密码有误"))
        assertTrue(CampusLoginEngine.translateGatewayError("max online limit reached").contains("设备数已满"))
        assertTrue(CampusLoginEngine.translateGatewayError("error=109026004").contains("网关拒绝"))
        assertTrue(CampusLoginEngine.translateGatewayError("insufficient balance").contains("欠费"))
        assertTrue(CampusLoginEngine.translateGatewayError("MAC check failed").contains("校验 MAC"))
        assertTrue(CampusLoginEngine.translateGatewayError("forbidden time window").contains("断网时段"))
    }
}

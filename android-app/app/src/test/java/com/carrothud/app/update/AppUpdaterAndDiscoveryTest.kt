package com.carrothud.app.update

import com.carrothud.app.data.ws.CommaDiscoveryListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterAndDiscoveryTest {

    @Test
    fun rejectsTailscaleAndPicksLanSourceIpFromUdpBeacon() {
        assertTrue(CommaDiscoveryListener.isTailscaleCgnat("100.96.185.76"))
        assertFalse(CommaDiscoveryListener.isPrivateLanIp("100.96.185.76"))
        assertTrue(CommaDiscoveryListener.isPrivateLanIp("172.30.1.62"))
        assertTrue(CommaDiscoveryListener.isPrivateLanIp("192.168.43.10"))
        assertTrue(CommaDiscoveryListener.isPrivateLanIp("10.0.0.5"))

        // Crucial real-world case: Comma 4 puts Tailscale IP in JSON body while broadcasting from hotspot LAN IP!
        assertEquals(
            "192.168.43.55",
            CommaDiscoveryListener.pickBestLanIp("100.96.185.76", "192.168.43.55"),
        )
        // Normal LAN JSON IP wins immediately
        assertEquals(
            "172.30.1.62",
            CommaDiscoveryListener.pickBestLanIp("172.30.1.62", "172.30.1.62"),
        )
        // Both Tailscale -> rejected cleanly (returns null, NEVER flips to Tailscale!)
        assertNull(CommaDiscoveryListener.pickBestLanIp("100.96.185.76", "100.96.185.76"))

        // Active subnet scan order excludes self IP and covers 253 peers
        val scan = CommaDiscoveryListener.buildSubnetScanOrder("192.168.143", "192.168.143.1")
        assertEquals(253, scan.size)
        assertFalse(scan.contains("192.168.143.1"))
        assertTrue(scan.contains("192.168.143.2"))
        assertTrue(scan.contains("192.168.143.254"))
    }

    @Test
    fun parsesLocalOtaManifestAndGitHubReleases() {
        val localJson = """
            {"versionCode": 3, "versionName": "1.3.0", "apkUrl": "carrothud-latest.apk", "notes": "핫스팟 연결 안정화"}
        """.trimIndent()
        val parsedLocal = AppUpdater.parseManifest(localJson, "http://172.30.1.2:8090/latest.json")
        assertNotNull(parsedLocal)
        assertEquals(3, parsedLocal!!.versionCode)
        assertEquals("1.3.0", parsedLocal.versionName)
        assertEquals("http://172.30.1.2:8090/carrothud-latest.apk", parsedLocal.apkUrl)
        assertEquals("핫스팟 연결 안정화", parsedLocal.notes)

        val ghJson = """
            {
              "tag_name": "v1.4.2",
              "body": "분할화면 개선",
              "assets": [
                {"name": "notes.txt", "browser_download_url": "https://example.com/notes.txt"},
                {"name": "carrothud.apk", "browser_download_url": "https://example.com/carrothud-v1.4.2.apk"}
              ]
            }
        """.trimIndent()
        val parsedGh = AppUpdater.parseManifest(ghJson, "https://api.github.com/repos/test/repo/releases/latest")
        assertNotNull(parsedGh)
        assertEquals("1.4.2", parsedGh!!.versionName)
        assertEquals("https://example.com/carrothud-v1.4.2.apk", parsedGh.apkUrl)
        assertTrue(AppUpdater.compareSemver("1.4.2", "1.2.0") > 0)
        assertEquals(0, AppUpdater.compareSemver("v1.2.0", "1.2.0"))
    }

    @Test
    fun migratesLegacyDeadOtaUrlsAndRewritesGitHubReleasePages() {
        assertEquals(
            AppUpdater.DEFAULT_OTA_MANIFEST_URL,
            AppUpdater.migrateLegacyUpdateUrl("http://172.30.1.2:8090/latest.json"),
        )
        assertEquals(
            AppUpdater.DEFAULT_OTA_MANIFEST_URL,
            AppUpdater.migrateLegacyUpdateUrl("https://litter.catbox.moe/lbqyct.apk"),
        )
        assertEquals(
            AppUpdater.DEFAULT_OTA_MANIFEST_URL,
            AppUpdater.migrateLegacyUpdateUrl(""),
        )
        assertEquals(
            "https://custom.example.com/ota.json",
            AppUpdater.migrateLegacyUpdateUrl("https://custom.example.com/ota.json"),
        )
        assertEquals(
            "https://api.github.com/repos/aabc88/carrot-hud-3d/releases/latest",
            AppUpdater.normalizeUpdateUrl("https://github.com/aabc88/carrot-hud-3d/releases/latest"),
        )
        assertTrue(AppUpdater.isDirectApkUrl(AppUpdater.PERMANENT_LATEST_APK_URL))
        assertEquals(
            AppUpdater.PERMANENT_LATEST_APK_URL,
            AppUpdater.normalizeUpdateUrl(AppUpdater.PERMANENT_LATEST_APK_URL),
        )
    }
}

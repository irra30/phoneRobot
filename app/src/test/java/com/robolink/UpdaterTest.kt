package com.robolink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdaterTest {
    @Test fun versionCodeFromTag() {
        assertEquals(16, Updater.codeOf("v1.16"))
        assertEquals(7, Updater.codeOf("1.7"))
        assertNull(Updater.codeOf("bad"))
        assertNull(Updater.codeOf("v1.16-beta"))
    }

    @Test fun parsesReleaseWithApk() {
        val json = """{"tag_name":"v1.17","name":"RoboLink 1.17","body":"notes",
            "assets":[{"name":"other.txt","browser_download_url":"https://x/other.txt","size":3},
                      {"name":"RoboLink.apk","browser_download_url":"https://x/RoboLink.apk","size":123}]}"""
        val r = Updater.parseRelease(json)!!
        assertEquals(17, r.code)
        assertEquals("RoboLink 1.17", r.name)
        assertEquals("https://x/RoboLink.apk", r.url)
        assertEquals(123L, r.size)
    }

    @Test fun releaseWithoutApkIsIgnored() {
        assertNull(Updater.parseRelease("""{"tag_name":"v1.18","assets":[{"name":"x.zip","browser_download_url":"u","size":1}]}"""))
        assertNull(Updater.parseRelease("""{"tag_name":"latest","assets":[]}"""))
    }
}

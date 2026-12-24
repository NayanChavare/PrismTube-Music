package com.music.bitchord

import com.music.bitchord.data.AppUpdateChecker
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateAssetSelectionTest {

    private val release = Json.parseToJsonElement(
        """
        {"assets":[
          {"name":"PTMusic-v1.9.1.apk","browser_download_url":"https://x/universal","state":"uploaded","digest":"sha256:${"a".repeat(64)}","size":100},
          {"name":"PTMusic-v1.9.1_arm64-v8a.apk","browser_download_url":"https://x/arm64","state":"uploaded","digest":"sha256:${"b".repeat(64)}","size":70},
          {"name":"PTMusic-v1.9.1_armeabi-v7a.apk","browser_download_url":"https://x/arm","state":"uploaded","digest":"sha256:${"c".repeat(64)}","size":60},
          {"name":"PTMusicTV-v1.9.1.apk","browser_download_url":"https://x/tv","state":"uploaded","digest":"sha256:${"d".repeat(64)}","size":90}
        ]}
        """.trimIndent(),
    ).jsonObject

    @Test
    fun `the device ABI split wins over the universal APK`() {
        val asset = AppUpdateChecker.selectUpdateApk(release, listOf("arm64-v8a", "armeabi-v7a"), "PTMusic-")
        assertEquals("PTMusic-v1.9.1_arm64-v8a.apk", asset?.name)
        assertEquals("https://x/arm64", asset?.url)
        assertEquals("b".repeat(64), asset?.sha256)
        assertEquals(70L, asset?.size)
    }

    @Test
    fun `the universal APK is the fallback when no ABI matches`() {
        val asset = AppUpdateChecker.selectUpdateApk(release, listOf("x86_64"), "PTMusic-")
        assertEquals("PTMusic-v1.9.1.apk", asset?.name)
    }

    @Test
    fun `the TV APK is never selected by the phone prefix`() {
        val asset = AppUpdateChecker.selectUpdateApk(release, listOf("arm64-v8a"), "PTMusic-")
        assertEquals("PTMusic-v1.9.1_arm64-v8a.apk", asset?.name)
        assertNull(AppUpdateChecker.selectUpdateApk(release, emptyList(), "NoSuchPrefix-"))
    }

    @Test
    fun `a different or unreadable package is refused, never thrown`() {
        assertEquals(true, AppUpdateChecker.isExpectedPackage("com.prismtube.music", "com.prismtube.music"))
        // A dev build offered the release APK.
        assertEquals(false, AppUpdateChecker.isExpectedPackage("com.prismtube.music", "com.prismtube.music.dev"))
        assertEquals(false, AppUpdateChecker.isExpectedPackage(null, "com.prismtube.music"))
    }

    @Test
    fun `hotfix releases outrank base releases while betas stay older`() {
        assertTrue(AppUpdateChecker.isNewer("3.5.2.1", "3.5.2"))
        assertTrue(AppUpdateChecker.isNewer("3.5.2.2", "3.5.2.1"))
        assertTrue(AppUpdateChecker.isNewer("3.5.3", "3.5.2.9"))
        assertTrue(AppUpdateChecker.isNewer("v3.5.2-hotfix1", "3.5.2"))
        assertTrue(AppUpdateChecker.isNewer("3.5.2-hotfix2", "3.5.2-hotfix1"))
        assertTrue(AppUpdateChecker.isNewer("3.5.2-hf1", "3.5.2"))
        assertTrue(AppUpdateChecker.isNewer("3.5.2-patch1", "3.5.2"))
        assertTrue(AppUpdateChecker.isNewer("3.5.2-hotfix", "3.5.2"))
        assertTrue(AppUpdateChecker.isNewer("3.5.2", "3.5.2-beta1"))
        assertTrue(AppUpdateChecker.isNewer("3.5.2-beta2", "3.5.2-beta1"))
        assertTrue(AppUpdateChecker.isNewer("3.5.2-hotfix1", "3.5.2-hotfix1-beta1"))
        assertTrue(AppUpdateChecker.isNewer("3.5.2.2", "3.5.2-hotfix1"))
        assertTrue(AppUpdateChecker.isNewer("3.5.2-beta1", "3.5.2-alpha9"))
        assertTrue(AppUpdateChecker.isNewer("3.5.2-beta10", "3.5.2-beta9"))
        assertTrue(AppUpdateChecker.isNewer("3.5.2-rc1", "3.5.2-beta10"))

        assertFalse(AppUpdateChecker.isNewer("3.5.2", "3.5.2"))
        assertFalse(AppUpdateChecker.isNewer("3.5.2", "3.5.2.1"))
        assertFalse(AppUpdateChecker.isNewer("3.5.2-beta1", "3.5.2"))
        assertFalse(AppUpdateChecker.isNewer("3.5.2-beta9", "3.5.2-rc1"))
        assertFalse(AppUpdateChecker.isNewer("3.5.2", "3.5.2-hotfix1"))
    }

    @Test
    fun `version code and signing certificate checks reject downgrades and foreign keys`() {
        assertTrue(AppUpdateChecker.isCompatibleVersionCode(210L, 200L))
        assertTrue(AppUpdateChecker.isCompatibleVersionCode(200L, 200L))
        assertFalse(AppUpdateChecker.isCompatibleVersionCode(199L, 200L))

        val trusted = setOf("a".repeat(64))
        assertTrue(AppUpdateChecker.haveMatchingSigners(trusted, setOf("a".repeat(64))))
        assertTrue(AppUpdateChecker.haveMatchingSigners(trusted, setOf("b".repeat(64), "a".repeat(64))))
        assertFalse(AppUpdateChecker.haveMatchingSigners(trusted, setOf("b".repeat(64))))
        assertFalse(AppUpdateChecker.haveMatchingSigners(emptySet(), trusted))
        assertFalse(AppUpdateChecker.haveMatchingSigners(trusted, emptySet()))
    }

    @Test
    fun `combineReleaseNotes merges every release between installed and latest newest first`() {
        val emptyObj = Json.parseToJsonElement("{}").jsonObject
        val releases = listOf(
            AppUpdateChecker.ReleaseEntry("4.0.0", "Old notes", emptyObj),
            AppUpdateChecker.ReleaseEntry("4.0.1", "Installed notes", emptyObj),
            AppUpdateChecker.ReleaseEntry("4.0.2", "- Hotfix A", emptyObj),
            AppUpdateChecker.ReleaseEntry("4.0.3", "   ", emptyObj),
            AppUpdateChecker.ReleaseEntry("4.1.0", "- Feature B", emptyObj),
            AppUpdateChecker.ReleaseEntry("4.2.0", "Future notes", emptyObj),
        )
        assertEquals(
            "### v4.1.0\n\n- Feature B\n\n---\n\n### v4.0.2\n\n- Hotfix A",
            AppUpdateChecker.combineReleaseNotes(releases, installedVersion = "4.0.1", latestVersion = "4.1.0"),
        )
        assertEquals(
            "- Feature B",
            AppUpdateChecker.combineReleaseNotes(releases, installedVersion = "4.0.3", latestVersion = "4.1.0"),
        )
        assertNull(
            AppUpdateChecker.combineReleaseNotes(releases, installedVersion = "4.1.0", latestVersion = "4.1.0"),
        )
    }
}

package com.nuvio.app.features.updater

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AppUpdaterRepositoryTest {
    @Test
    fun channelsUseTheSameReleaseEndpointsAsTv() {
        assertEquals("releases/latest", AppUpdaterRepository.releasePath(UpdateChannel.STABLE))
        assertEquals("releases?per_page=100", AppUpdaterRepository.releasePath(UpdateChannel.BETA))
        assertEquals("releases?per_page=20", AppUpdaterRepository.releasePath(UpdateChannel.ALL_RELEASES))
    }

    @Test
    fun stableAcceptsReleasesFromAnyBranch() {
        listOf("main", "master", "cmp-rewrite", "1234567").forEach { branch ->
            val response = """{
                "tag_name": "v1.1.0", "target_commitish": "$branch",
                "assets": [{"name": "app.apk", "browser_download_url": "https://example.com/app.apk"}]
            }"""
            assertEquals("v1.1.0", select(response, UpdateChannel.STABLE)?.tag)
        }
    }

    @Test
    fun stableRejectsLegacyBetaNamesEvenIfGithubMarksThemStable() {
        val response = """{
            "tag_name": "1.1.0", "name": "Beta 1.1.0 Hotfix",
            "assets": [{"name": "app.apk", "browser_download_url": "https://example.com/app.apk"}]
        }"""
        assertNull(select(response, UpdateChannel.STABLE))
    }

    @Test
    fun betaSkipsReleasesWithoutAnApkAndSortsByVersion() {
        val response = """[
            {"tag_name": "1.1.0-beta.9", "assets": [
                {"name": "app.apk", "browser_download_url": "https://example.com/beta9.apk"}]},
            {"tag_name": "1.2.0", "assets": [
                {"name": "app.ipa", "browser_download_url": "https://example.com/app.ipa"}]},
            {"tag_name": "1.1.0-beta.10", "assets": [
                {"name": "app.apk", "browser_download_url": "https://example.com/beta10.apk"}]}
        ]"""
        assertEquals("1.1.0-beta.10", select(response, UpdateChannel.BETA)?.tag)
    }

    @Test
    fun betaReceivesFinalPromotion() {
        val response = """[
            {"tag_name": "1.1.0-beta.10", "prerelease": true, "assets": [
                {"name": "app.apk", "browser_download_url": "https://example.com/beta.apk"}]},
            {"tag_name": "1.1.0", "assets": [
                {"name": "app.apk", "browser_download_url": "https://example.com/stable.apk"}]}
        ]"""
        assertEquals("1.1.0", select(response, UpdateChannel.BETA)?.tag)
    }

    @Test
    fun desktopSelectsFirstPublishedReleaseInGithubOrderWithoutChannelOrSemverFiltering() {
        val response = """[
            {"tag_name": "desktop-preview", "name": "Desktop Preview", "prerelease": true, "assets": [
                {"name": "Nuvio.dmg", "browser_download_url": "https://example.com/preview.dmg"}]},
            {"tag_name": "2.0.0", "assets": [
                {"name": "Nuvio.dmg", "browser_download_url": "https://example.com/stable.dmg"}]}
        ]"""

        val update = AppUpdaterRepository.selectUpdate(
            responseBody = response,
            channel = UpdateChannel.ALL_RELEASES,
            supportedAbis = emptyList(),
            selector = AppUpdateAssetSelector(fileExtensions = listOf(".dmg")),
        )

        assertEquals("desktop-preview", update?.tag)
        assertEquals("https://example.com/preview.dmg", update?.assetUrl)
    }

    @Test
    fun apkSelectionPreservesDeviceAbiPreference() {
        val response = """{
            "tag_name": "1.1.0", "assets": [
                {"name": "app-universal.apk", "browser_download_url": "https://example.com/universal.apk"},
                {"name": "app-arm64-v8a.apk", "browser_download_url": "https://example.com/arm64.apk"},
                {"name": "app-x86_64.apk", "browser_download_url": "https://example.com/x86.apk"}
            ]
        }"""
        assertEquals("app-arm64-v8a.apk", select(response, UpdateChannel.STABLE)?.assetName)
        assertEquals(
            "app-universal.apk",
            AppUpdaterRepository.selectUpdate(response, UpdateChannel.STABLE, listOf("armeabi-v7a"))?.assetName,
        )
    }

    @Test
    fun allReleasesFallsBackPastReleasesMissingTargetPlatformAsset() {
        val response = """[
            {"tag_name": "v0.1.41-smb-beta.1", "prerelease": true, "assets": [
                {"name": "Nuvio-0.1.41-smb-beta.1.msi", "browser_download_url": "https://example.com/nuvio.msi"}]},
            {"tag_name": "v0.1.40-smb-beta.1", "prerelease": true, "assets": [
                {"name": "Nuvio-0.1.40-smb-beta.1.dmg", "browser_download_url": "https://example.com/nuvio.dmg"},
                {"name": "Nuvio-full-arm64-v8a-release.apk", "browser_download_url": "https://example.com/nuvio-arm64.apk"}]}
        ]"""

        val dmgUpdate = AppUpdaterRepository.selectUpdate(
            responseBody = response,
            channel = UpdateChannel.ALL_RELEASES,
            supportedAbis = emptyList(),
            selector = AppUpdateAssetSelector(fileExtensions = listOf(".dmg")),
        )
        assertEquals("v0.1.40-smb-beta.1", dmgUpdate?.tag)
        assertEquals("https://example.com/nuvio.dmg", dmgUpdate?.assetUrl)

        val apkUpdate = AppUpdaterRepository.selectUpdate(
            responseBody = response,
            channel = UpdateChannel.ALL_RELEASES,
            supportedAbis = listOf("arm64-v8a"),
            selector = AppUpdateAssetSelector(
                fileExtensions = listOf(".apk"),
                preferredNameFragments = listOf("arm64-v8a"),
                fallbackNameFragments = listOf("universal", "all"),
            ),
        )
        assertEquals("v0.1.40-smb-beta.1", apkUpdate?.tag)
        assertEquals("Nuvio-full-arm64-v8a-release.apk", apkUpdate?.assetName)
    }

    @Test
    fun rejectsExplicitlyMismatchedArchitectureAndMatchesX86WithTokenBoundary() {
        val releasesWithWrongMacArch = """[
            {"tag_name": "v0.1.42-smb-beta.1", "prerelease": true, "assets": [
                {"name": "Nuvio-macOS-arm64-0.1.42-smb-beta.1.dmg", "browser_download_url": "https://example.com/arm64.dmg"}]},
            {"tag_name": "v0.1.41-smb-beta.1", "prerelease": true, "assets": [
                {"name": "Nuvio-macOS-x64-0.1.41-smb-beta.1.dmg", "browser_download_url": "https://example.com/x64.dmg"}]}
        ]"""

        val x64MacUpdate = AppUpdaterRepository.selectUpdate(
            responseBody = releasesWithWrongMacArch,
            channel = UpdateChannel.ALL_RELEASES,
            supportedAbis = emptyList(),
            selector = AppUpdateAssetSelector(
                fileExtensions = listOf(".dmg"),
                preferredNameFragments = listOf("x64", "x86_64", "amd64", "macos", "mac", "darwin"),
                fallbackNameFragments = listOf("universal", "all"),
            ),
        )
        assertEquals("v0.1.41-smb-beta.1", x64MacUpdate?.tag)
        assertEquals("Nuvio-macOS-x64-0.1.41-smb-beta.1.dmg", x64MacUpdate?.assetName)

        // Single arch-neutral DMG still matches on x64
        val neutralDmg = """{"tag_name": "v0.1.42", "assets": [
            {"name": "Nuvio-0.1.42.dmg", "browser_download_url": "https://example.com/neutral.dmg"}]}"""
        val neutralSelected = AppUpdaterRepository.selectUpdate(
            responseBody = neutralDmg,
            channel = UpdateChannel.STABLE,
            supportedAbis = emptyList(),
            selector = AppUpdateAssetSelector(
                fileExtensions = listOf(".dmg"),
                preferredNameFragments = listOf("x64", "x86_64", "amd64", "macos", "mac", "darwin"),
                fallbackNameFragments = listOf("universal", "all"),
            ),
        )
        assertEquals("Nuvio-0.1.42.dmg", neutralSelected?.assetName)

        // "x86" fragment must NEVER match "x86_64" APK
        val x86ApkOnlyX64Present = """{"tag_name": "v0.1.42", "assets": [
            {"name": "Nuvio-full-x86_64-release.apk", "browser_download_url": "https://example.com/x86_64.apk"}]}"""
        assertNull(
            AppUpdaterRepository.selectUpdate(
                responseBody = x86ApkOnlyX64Present,
                channel = UpdateChannel.STABLE,
                supportedAbis = listOf("x86"),
            ),
        )
    }

    private fun select(response: String, channel: UpdateChannel): AppUpdate? =
        AppUpdaterRepository.selectUpdate(response, channel, listOf("arm64-v8a"))
}

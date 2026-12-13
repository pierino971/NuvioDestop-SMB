package com.nuvio.app.features.settings

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class AppBrandingTest {

    @AfterTest
    fun tearDown() {
        AppBrandingRepository.resetForTest()
    }

    @Test
    fun wordBoundaryReplacementRenamesUserFacingTextWhilePreservingTechnicalIdentifiers() {
        assertEquals(
            "MyCinema Library",
            "Nuvio Library".applyAppBranding("MyCinema"),
        )
        assertEquals(
            "MyCinema's unsigned helper",
            "Nuvio's unsigned helper".applyAppBranding("MyCinema"),
        )
        assertEquals(
            "Welcome to MyCinema! Restart MyCinema to apply.",
            "Welcome to Nuvio! Restart Nuvio to apply.".applyAppBranding("MyCinema"),
        )

        // Technical identifiers MUST remain untouched
        assertEquals(
            "Quick Export to NuvioBackups",
            "Quick Export to NuvioBackups".applyAppBranding("MyCinema"),
        )
        assertEquals(
            "nuvio://watch/tt1234567",
            "nuvio://watch/tt1234567".applyAppBranding("MyCinema"),
        )
        assertEquals(
            "NuvioDestop-SMB",
            "NuvioDestop-SMB".applyAppBranding("MyCinema"),
        )
        assertEquals(
            "Open nuvio.tv/link",
            "Open nuvio.tv/link".applyAppBranding("MyCinema"),
        )

        // Special regex replacement characters ($ and \) must be escaped safely
        assertEquals(
            "My\$Cinema\\1 Library",
            "Nuvio Library".applyAppBranding("My\$Cinema\\1"),
        )

        // Default name or blank name is a no-op
        assertEquals("Nuvio Library", "Nuvio Library".applyAppBranding("Nuvio"))
        assertEquals("Nuvio Library", "Nuvio Library".applyAppBranding("   "))
    }

    @Test
    fun resolvesEffectiveWordmarkModeAcrossAllLogoModes() {
        val defaultState = AppBrandingState()
        assertEquals(
            EffectiveBrandWordmarkMode.DEFAULT_LOGO,
            resolveEffectiveWordmarkMode(defaultState),
        )

        val customNameOnly = AppBrandingState(customAppName = "HomeFlix", logoMode = AppBrandingLogoMode.AUTO)
        assertEquals(
            EffectiveBrandWordmarkMode.TEXT_WORDMARK,
            resolveEffectiveWordmarkMode(customNameOnly),
        )

        val customNameAndLogo = AppBrandingState(
            customAppName = "HomeFlix",
            customLogoPath = "/app/branding/custom_logo.png",
            logoMode = AppBrandingLogoMode.AUTO,
        )
        assertEquals(
            EffectiveBrandWordmarkMode.CUSTOM_IMAGE,
            resolveEffectiveWordmarkMode(customNameAndLogo, customLogoAvailable = true),
        )
        assertEquals(
            EffectiveBrandWordmarkMode.TEXT_WORDMARK,
            resolveEffectiveWordmarkMode(customNameAndLogo, customLogoAvailable = false),
        )

        assertEquals(
            EffectiveBrandWordmarkMode.DEFAULT_LOGO,
            resolveEffectiveWordmarkMode(customNameAndLogo.copy(logoMode = AppBrandingLogoMode.DEFAULT_LOGO)),
        )
        assertEquals(
            EffectiveBrandWordmarkMode.TEXT_WORDMARK,
            resolveEffectiveWordmarkMode(defaultState.copy(logoMode = AppBrandingLogoMode.TEXT_WORDMARK)),
        )
        assertEquals(
            EffectiveBrandWordmarkMode.DEFAULT_LOGO,
            resolveEffectiveWordmarkMode(
                defaultState.copy(logoMode = AppBrandingLogoMode.CUSTOM_IMAGE),
                customLogoAvailable = false,
            ),
        )
    }
}

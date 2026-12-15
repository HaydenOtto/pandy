// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which published slicer plugin is an update for the installed one. */
class PluginUpdateTest {
    @Test fun aHigherDottedVersionIsAnUpdate() {
        assertTrue(pluginUpdateAvailable("0.1.4", "v0.1.5"))
        assertTrue(pluginUpdateAvailable("0.1.4", "0.2"))
        assertTrue(pluginUpdateAvailable("0.9.9", "v1.0.0"))
        assertTrue(pluginUpdateAvailable("0.1", "v0.1.1"))
        assertTrue(pluginUpdateAvailable(" 0.1.4 ", "v0.1.10"), "numbers, not text: 10 is after 4")
    }

    @Test fun theSameOrAnOlderOrAnUnreadableVersionIsNot() {
        for ((installed, latest) in listOf("0.1.5" to "v0.1.5", "0.1.5" to "v0.1.5.0", "0.2.0" to "v0.1.9", null to "v0.1.5",
            "0.1.4" to "", "0.1.4" to "latest", "0.1.4-dev" to "v0.1.5", "0.1.4" to "v0.1.5-beta", "" to "v0.1.5", "0.1.5.1" to "v0.1.5"))
            assertFalse(pluginUpdateAvailable(installed, latest), "$installed -> $latest")
    }

    @Test fun theOfferSaysWhatIsKnown() {
        assertEquals("You have 0.1.4; 0.1.5 is available.", pluginVersions("0.1.4", "v0.1.5"))
        assertEquals("0.1.5 is available.", pluginVersions(null, "v0.1.5"))
        assertEquals("You have 0.1.4.", pluginVersions("0.1.4", null))
        assertEquals("Pandy installs the newest slicer published on GitHub.", pluginVersions(null, null))
        assertEquals("Pandy installs the newest slicer published on GitHub.", pluginVersions(" ", "v"), "blank versions say nothing")
    }
}

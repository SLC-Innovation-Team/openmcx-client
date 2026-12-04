//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.openmcx.client.app.OperatingMode
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class OffNetworkUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun offNetworkHasItsOwnScreenAndCanReturnToConnectedWithoutImportingAProfile() {
        var selected: OperatingMode? = null
        compose.setContent {
            OpenMcxTheme {
                McxApp(UiState(operatingMode = OperatingMode.OFF_NETWORK, phase = "off-network"),
                    object : UiActions {
                        override fun setOperatingMode(mode: OperatingMode) { selected = mode }
                    })
            }
        }
        compose.onNodeWithText("Off-network startup").assertIsDisplayed()
        compose.onNodeWithTag(Tags.PTT).assertDoesNotExist()
        compose.onNodeWithText("Import MCX profile").assertDoesNotExist()
        compose.onNodeWithTag(Tags.SETTINGS).performClick()
        compose.onNodeWithTag("operating-mode-on-network").performClick()
        compose.runOnIdle { assertEquals(OperatingMode.ON_NETWORK, selected) }
    }
}

//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.openmcx.client.offnetwork.OffNetworkProfile
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class OffNetworkProfileEngineTest {
    private lateinit var context: Context

    @Before
    fun prepare() {
        context = ApplicationProvider.getApplicationContext()
        Engine.stop()
        clearSandbox()

        // Establish Connected mode without connected provisioning.
        Engine.start(context)
    }

    @After
    fun finish() {
        Engine.stop()
        KeepaliveAlarm.cancel(context)
        clearSandbox()
    }

    private fun clearSandbox() {
        // Robolectric sandbox only: never the files or settings on a phone.
        context.getSharedPreferences("off-network-profile", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("operating-mode", Context.MODE_PRIVATE)
            .edit().clear().commit()
        File(context.filesDir, "provisioning").deleteRecursively()
    }

    private fun demoProfile() = OffNetworkProfile(
        identity = OffNetworkProfile.Identity("alice", "Alice"),
        group = OffNetworkProfile.Group("operations", "Opérations"),
    )

    @Test
    fun startupLoadsTheSavedProfileWithoutConnectedProvisioning() {
        val expected = demoProfile()
        OffNetworkProfileStore(context).write(expected)

        Engine.setOperatingMode(context, OperatingMode.OFF_NETWORK)

        assertEquals(expected, Engine.offNetworkProfileState.value.profile)
        assertNull(Engine.offNetworkProfileState.value.error)
        assertNull(Engine.client)
        assertFalse(File(context.filesDir, "provisioning").exists())
    }

    @Test
    fun savingUpdatesMemoryAndTheProfileSurvivesEngineStopAndStart() {
        Engine.setOperatingMode(context, OperatingMode.OFF_NETWORK)

        assertNull(Engine.offNetworkProfileState.value.profile)
        assertNull(Engine.offNetworkProfileState.value.error)

        val expected = demoProfile()
        Engine.setOffNetworkProfile(context, expected)

        assertEquals(expected, Engine.offNetworkProfileState.value.profile)
        assertEquals(expected, OffNetworkProfileStore(context).read())

        Engine.stop()

        assertNull(Engine.offNetworkProfileState.value.profile)
        assertEquals(expected, OffNetworkProfileStore(context).read())

        Engine.start(context)

        assertEquals(expected, Engine.offNetworkProfileState.value.profile)
        assertNull(Engine.offNetworkProfileState.value.error)
        assertNull(Engine.client)
    }

    @Test
    fun returningToConnectedClearsMemoryAndRetainsTheSavedProfile() {
        Engine.setOperatingMode(context, OperatingMode.OFF_NETWORK)
        val expected = demoProfile()
        Engine.setOffNetworkProfile(context, expected)

        Engine.setOperatingMode(context, OperatingMode.ON_NETWORK)

        assertEquals(OperatingMode.ON_NETWORK, Engine.operatingMode.value)
        assertNull(Engine.offNetworkProfileState.value.profile)
        assertNull(Engine.offNetworkProfileState.value.error)
        assertEquals(expected, OffNetworkProfileStore(context).read())

        Engine.setOperatingMode(context, OperatingMode.OFF_NETWORK)

        assertEquals(expected, Engine.offNetworkProfileState.value.profile)
    }

    @Test
    fun unsupportedProfileDoesNotCrashStartupAndCanBeReplaced() {
        val preferences = context.getSharedPreferences(
            "off-network-profile",
            Context.MODE_PRIVATE,
        )
        val saved = """{"format":"unsupported-format"}"""
        assertTrue(preferences.edit().putString("profile", saved).commit())

        Engine.setOperatingMode(context, OperatingMode.OFF_NETWORK)

        assertEquals(OperatingMode.OFF_NETWORK, Engine.operatingMode.value)
        assertNull(Engine.client)
        assertNull(Engine.offNetworkProfileState.value.profile)
        assertNotNull(Engine.offNetworkProfileState.value.error)
        assertEquals(saved, preferences.getString("profile", null))

        val expected = demoProfile()
        Engine.setOffNetworkProfile(context, expected)

        assertEquals(expected, Engine.offNetworkProfileState.value.profile)
        assertNull(Engine.offNetworkProfileState.value.error)

        Engine.restart(context)

        assertEquals(expected, Engine.offNetworkProfileState.value.profile)
        assertNull(Engine.offNetworkProfileState.value.error)
    }

    @Test
    fun connectedModeRejectsLocalProfileChanges() {
        assertEquals(OperatingMode.ON_NETWORK, Engine.operatingMode.value)

        val failure = runCatching {
            Engine.setOffNetworkProfile(context, demoProfile())
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertNull(OffNetworkProfileStore(context).read())
        assertNull(Engine.offNetworkProfileState.value.profile)
    }
}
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
class OffNetworkProfileStoreTest {
    private lateinit var context: Context

    @Before
    fun prepare() {
        context = ApplicationProvider.getApplicationContext()
        clearSandbox()
    }

    @After
    fun finish() {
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

    private fun profile(
        identityId: String,
        identityName: String,
        groupId: String,
        groupName: String,
    ) = OffNetworkProfile(
        identity = OffNetworkProfile.Identity(identityId, identityName),
        group = OffNetworkProfile.Group(groupId, groupName),
    )

    @Test
    fun missingProfileDoesNotInventAnIdentity() {
        assertNull(OffNetworkProfileStore(context).read())
    }

    @Test
    fun savedProfileCanBeReloadedAndReplacedCompletely() {
        val first = profile("alice", "Alice", "operations", "Opérations")
        OffNetworkProfileStore(context).write(first)

        // A new store instance must read the saved values.
        assertEquals(first, OffNetworkProfileStore(context).read())

        val second = profile("bob", "Bob", "rescue", "Secours")
        OffNetworkProfileStore(context).write(second)

        assertEquals(second, OffNetworkProfileStore(context).read())
    }

    @Test
    fun unsupportedSavedFormatIsReportedAndRetained() {
        val preferences = context.getSharedPreferences(
            "off-network-profile",
            Context.MODE_PRIVATE,
        )
        val saved = """{"format":"unsupported-format"}"""
        assertTrue(preferences.edit().putString("profile", saved).commit())

        val failure = runCatching {
            OffNetworkProfileStore(context).read()
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertEquals("Unsupported off-network profile format", failure?.message)
        assertEquals(saved, preferences.getString("profile", null))
    }

    @Test
    fun localProfileDoesNotChangeConnectedProvisioningOrOperatingMode() {
        val directory = File(context.filesDir, "provisioning").apply { mkdirs() }
        val bundle = File(directory, "bundle.json")
        val original = "connected provisioning marker"
        bundle.writeText(original)

        OperatingModeStore(context).write(OperatingMode.OFF_NETWORK)

        val local = profile("alice", "Alice", "operations", "Opérations")
        OffNetworkProfileStore(context).write(local)

        assertEquals(local, OffNetworkProfileStore(context).read())
        assertEquals(original, bundle.readText())
        assertEquals(
            OperatingMode.OFF_NETWORK,
            OperatingModeStore(context).read(),
        )
    }
}
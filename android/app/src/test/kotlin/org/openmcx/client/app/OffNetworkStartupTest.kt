//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app

import android.app.AlarmManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.openmcx.client.app.ui.snapshot
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** Startup must not depend on a connected bundle, even when one exists but cannot be parsed. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class OffNetworkStartupTest {
    private lateinit var context: Context

    @Before fun prepare() {
        context = ApplicationProvider.getApplicationContext()
        Engine.stop()
        // These are Robolectric sandbox files and preferences, never a phone's provisioning.
        File(context.filesDir, "provisioning").deleteRecursively()
        context.getSharedPreferences("operating-mode", Context.MODE_PRIVATE).edit().clear().commit()
        Engine.start(context) // Connected default, but no provisioning: no protocol client is created.
    }

    @After fun finish() {
        Engine.stop()
        KeepaliveAlarm.cancel(context)
        File(context.filesDir, "provisioning").deleteRecursively()
        context.getSharedPreferences("operating-mode", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun existingInstallationsKeepTheConnectedDefault() {
        assertEquals(OperatingMode.ON_NETWORK, OperatingModeStore(context).read())
        assertEquals(OperatingMode.ON_NETWORK, Engine.operatingMode.value)
        assertNull(Engine.client)
        assertEquals("not provisioned", snapshot().phase)
    }

    @Test fun savedOffNetworkChoiceStartsWithoutProvisioningAndSurvivesEngineRestart() {
        OperatingModeStore(context).write(OperatingMode.OFF_NETWORK)
        assertNull(Engine.start(context))
        assertNull(Engine.restart(context))
        assertEquals(OperatingMode.OFF_NETWORK, OperatingModeStore(context).read())
        assertEquals("off-network", snapshot().phase)
        assertFalse(snapshot().registered)
        assertNull(Engine.client)
        assertNull(Engine.mcptt)
        assertNull(Engine.mcdata)
        assertNull(Engine.mcvideo)
        assertFalse(File(context.filesDir, "provisioning").exists())
    }

    @Test fun offNetworkDoesNotParseOrRewriteTheConnectedBundleOrReadItsTlsFiles() {
        val directory = File(context.filesDir, "provisioning").apply { mkdirs() }
        val bundle = File(directory, "bundle.json").apply { writeText("deliberately invalid connected bundle") }
        val certificate = File(directory, "ca.crt").apply { writeText("deliberately invalid certificate") }
        val before = directory.listFiles()!!.associate { it.name to it.readText() }
        Engine.setOperatingMode(context, OperatingMode.OFF_NETWORK)
        assertNull(Engine.start(context)) // A repeated service start must also stay off-network.
        assertEquals(before, directory.listFiles()!!.associate { it.name to it.readText() })
        assertTrue(bundle.exists())
        assertTrue(certificate.exists())
        assertNull(Engine.client)
    }

    @Test fun returningToConnectedModeUsesTheSavedChoice() {
        Engine.setOperatingMode(context, OperatingMode.OFF_NETWORK)
        Engine.setOperatingMode(context, OperatingMode.ON_NETWORK)
        assertEquals(OperatingMode.ON_NETWORK, OperatingModeStore(context).read())
        assertEquals(OperatingMode.ON_NETWORK, snapshot().operatingMode)
        assertEquals("not provisioned", snapshot().phase)
    }

    @Test fun offNetworkCancelsAnExistingSipKeepaliveAndDoesNotRearmIt() {
        val alarms = shadowOf(context.getSystemService(AlarmManager::class.java))
        KeepaliveAlarm.schedule(context)
        assertFalse(alarms.scheduledAlarms.isEmpty())
        OperatingModeStore(context).write(OperatingMode.OFF_NETWORK)
        KeepaliveAlarm.schedule(context)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        KeepaliveReceiver().onReceive(context, android.content.Intent())
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }
}

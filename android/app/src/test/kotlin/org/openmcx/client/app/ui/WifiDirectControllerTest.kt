//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import java.net.InetAddress
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowWifiP2pGroup
import org.robolectric.shadows.ShadowWifiP2pManager
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [WifiDirectControllerTest.GroupCallbacks::class, WifiDirectControllerTest.TestChannel::class])
class WifiDirectControllerTest {
    private lateinit var app: Application
    private lateinit var wifi: GroupCallbacks
    private lateinit var controller: WifiDirectController

    @Before fun startController() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_DIRECT, true)
        shadowOf(app).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
        wifi = Shadow.extract(app.getSystemService(WifiP2pManager::class.java))
        controller = WifiDirectController(app)
        controller.discover()
    }

    @After fun closeController() = controller.close()

    @Test fun wifiDisabledDropsLinkAndIgnoresPendingGroupDetails() {
        showGroup(false)
        val first = checkNotNull(controller.link)
        controller.refreshGroup()
        val staleDetails = checkNotNull(wifi.groupCallback)

        wifiState(false)
        staleDetails.onGroupInfoAvailable(groupDetails())
        assertNull(controller.group)
        assertNull(controller.link)

        wifiState(true)
        wifi.groupCallback?.onGroupInfoAvailable(groupDetails())
        val reconnected = checkNotNull(controller.link)
        assertEquals(first.interfaceName, reconnected.interfaceName)
        assertEquals(first.ownerAddress, reconnected.ownerAddress)
        assertNotSame(first, reconnected)
    }

    @Test fun groupOwnerKeepsLinkUntilTheLastPeerLeaves() {
        showGroup(true, "02:00:00:00:00:01", "02:00:00:00:00:02")
        val first = checkNotNull(controller.link)

        showGroup(true, "02:00:00:00:00:02")
        assertSame(first, controller.link)

        showGroup(true)
        assertNull(controller.link)
        assertEquals("Waiting for a Wi-Fi Direct peer…", controller.message)

        showGroup(true, "02:00:00:00:00:02")
        assertNotSame(first, checkNotNull(controller.link))
    }

    @Test fun groupOwnerInvitesAThirdPhoneWithoutReplacingTheActiveLink() {
        val bob = WifiP2pDevice().apply {
            deviceAddress = "02:00:00:00:00:01"
            status = WifiP2pDevice.CONNECTED
        }
        val carol = WifiP2pDevice().apply {
            deviceAddress = "02:00:00:00:00:02"
            status = WifiP2pDevice.AVAILABLE
        }
        showGroup(true, bob.deviceAddress)
        val link = checkNotNull(controller.link)
        assertEquals(1, controller.connectedClientCount)

        wifi.discovered = arrayListOf(bob, carol)
        controller.discover()
        assertEquals(listOf(carol), controller.peers)
        controller.connect(carol)
        assertEquals(carol.deviceAddress, wifi.invitedAddress)
        assertSame(link, controller.link)

        showGroup(true, bob.deviceAddress, carol.deviceAddress)
        assertSame(link, controller.link)
        assertEquals(2, controller.connectedClientCount)
        assertEquals(emptyList<WifiP2pDevice>(), controller.peers)
    }

    private fun showGroup(groupOwner: Boolean, vararg clients: String) {
        wifi.info = WifiP2pInfo().apply {
            groupFormed = true
            isGroupOwner = groupOwner
            groupOwnerAddress = InetAddress.getByName("192.168.49.1")
        }
        controller.refreshGroup()
        checkNotNull(wifi.groupCallback).onGroupInfoAvailable(groupDetails(*clients))
    }

    private fun groupDetails(vararg clients: String): WifiP2pGroup {
        val group = ReflectionHelpers.callConstructor(WifiP2pGroup::class.java)
        Shadow.extract<ShadowWifiP2pGroup>(group).setInterface("p2p-wlan0-0")
        for (mac in clients) {
            ReflectionHelpers.callInstanceMethod<Unit>(group, "addClient",
                ReflectionHelpers.ClassParameter.from(String::class.java, mac))
        }
        return group
    }

    private fun wifiState(enabled: Boolean) {
        val state = if (enabled) WifiP2pManager.WIFI_P2P_STATE_ENABLED else WifiP2pManager.WIFI_P2P_STATE_DISABLED
        app.sendBroadcast(Intent(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION).putExtra(WifiP2pManager.EXTRA_WIFI_STATE, state))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Implements(WifiP2pManager::class)
    class GroupCallbacks : ShadowWifiP2pManager() {
        var info = WifiP2pInfo()
        var groupCallback: WifiP2pManager.GroupInfoListener? = null
        var discovered = arrayListOf<WifiP2pDevice>()
        var invitedAddress: String? = null

        @Implementation fun discoverPeers(channel: WifiP2pManager.Channel, listener: WifiP2pManager.ActionListener) {
            listener.onSuccess()
        }

        @Implementation fun requestPeers(channel: WifiP2pManager.Channel, listener: WifiP2pManager.PeerListListener) {
            val devices = ReflectionHelpers.callConstructor(WifiP2pDeviceList::class.java,
                ReflectionHelpers.ClassParameter.from(ArrayList::class.java, discovered))
            listener.onPeersAvailable(devices)
        }

        @Implementation fun connect(channel: WifiP2pManager.Channel, config: WifiP2pConfig, listener: WifiP2pManager.ActionListener) {
            invitedAddress = config.deviceAddress
            listener.onSuccess()
        }

        @Implementation fun requestConnectionInfo(channel: WifiP2pManager.Channel, listener: WifiP2pManager.ConnectionInfoListener) {
            listener.onConnectionInfoAvailable(info)
        }

        @Implementation override fun requestGroupInfo(channel: WifiP2pManager.Channel, listener: WifiP2pManager.GroupInfoListener) {
            groupCallback = listener
        }
    }

    @Implements(WifiP2pManager.Channel::class)
    class TestChannel {
        @Implementation fun close() = Unit
    }
}

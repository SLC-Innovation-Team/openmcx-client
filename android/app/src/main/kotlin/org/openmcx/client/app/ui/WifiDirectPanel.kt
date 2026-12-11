//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.InetAddresses
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.net.Inet4Address
import java.net.InetAddress
import org.openmcx.client.app.BuildConfig
import org.openmcx.client.app.offnetwork.OffNetworkSignallingCapture
import org.openmcx.client.app.offnetwork.WifiDirectOffNetworkTransport
import org.openmcx.client.app.offnetwork.WifiDirectVideoPeer
import org.openmcx.client.offnetwork.OFF_NETWORK_VIDEO_PORT
import kotlinx.coroutines.sync.Mutex
import org.openmcx.client.offnetwork.OffNetworkProfile

@Composable
internal fun WifiDirectPanel(profile: OffNetworkProfile?) {
    val context = LocalContext.current.applicationContext
    val wifiDirect = remember(context) { WifiDirectController(context) }
    val capture = remember { if (BuildConfig.DEBUG) OffNetworkSignallingCapture() else null }
    val permissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { wifiDirect.discover() }

    DisposableEffect(wifiDirect) {
        onDispose { wifiDirect.close() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { wifiDirect.refreshGroup() }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Wi-Fi Direct", style = MaterialTheme.typography.titleMedium)
        val group = wifiDirect.group
        if (group != null) {
            val role = if (group.isGroupOwner) "Group Owner" else "Client"
            val clients = wifiDirect.connectedClientCount?.let { " · Clients: $it" }.orEmpty()
            Text("Group formed · $role$clients")
            group.groupOwnerAddress?.hostAddress?.let { Text("Group Owner IP: $it") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (wifiDirect.canDiscoverPeers) {
                OutlinedButton(enabled = wifiDirect.supported, onClick = {
                    if (wifiDirect.hasPermission()) wifiDirect.discover()
                    else permissions.launch(wifiDirect.requiredPermissions)
                }) {
                    Text(if (group == null) "Discover peers" else "Invite peer")
                }
            }
            if (group != null) {
                OutlinedButton(enabled = wifiDirect.ready, onClick = wifiDirect::disconnect) {
                    Text("Disconnect")
                }
            }
        }
        if (wifiDirect.canDiscoverPeers && wifiDirect.peers.isNotEmpty()) {
            LazyColumn(Modifier.heightIn(max = if (group == null) 144.dp else 96.dp)) {
                items(wifiDirect.peers, key = { it.deviceAddress }) { peer ->
                    TextButton(onClick = { wifiDirect.connect(peer) }) {
                        Text(peer.deviceName.orEmpty().ifBlank { peer.deviceAddress })
                    }
                }
            }
        }
        if (capture != null && profile != null) OffNetworkCapturePanel(capture, canStart = wifiDirect.link != null)
        wifiDirect.link?.let { link ->
            // A re-formed group can reuse the same interface name and address.
            key(link) {
                WifiDirectUdpProbePanel(link.interfaceName, link.isGroupOwner, link.ownerAddress)
                if (profile != null) {
                    val transport = remember(context, link) { WifiDirectOffNetworkTransport(context, link.interfaceName, capture) }
                    val monp = rememberOffNetworkMonp(transport)
                    if (monp != null) MonpCallPanel(transport, profile, monp.voice)
                    val owner = link.ownerAddress as? Inet4Address
                    if (link.isGroupOwner || owner != null) {
                        val mediaLock = remember { Mutex() }
                        val openVideoChannel: OpenOffNetworkVideoChannel = { mode, sending, groupRoute ->
                            if (mode == DirectVideoTransport.MULTICAST) {
                                val group = InetAddresses.parseNumericAddress("239.255.24.37") as Inet4Address
                                transport.openGroup(group, OFF_NETWORK_VIDEO_PORT)
                            } else {
                                val local = InetAddresses.parseNumericAddress(transport.localIpv4Address) as Inet4Address
                                val peer = WifiDirectVideoPeer(
                                    local, owner.takeUnless { link.isGroupOwner }, OFF_NETWORK_VIDEO_PORT, groupRoute,
                                )
                                val direct = mode == DirectVideoTransport.DIRECT_MULTI_UNICAST
                                val scope = this.takeIf { direct || mode == DirectVideoTransport.MULTI_UNICAST }
                                peer.open(sending, multiUnicast = scope, direct = direct)
                            }
                        }
                        OffNetworkVideoButton(mediaLock, openVideoChannel)
                        if (monp != null) OffNetworkGroupVideoPanel(
                            transport, profile, monp.video, mediaLock, openVideoChannel, capture,
                        )
                    }
                }
            }
        }
        wifiDirect.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

/** Observes Android's Wi-Fi P2P state while the off-network screen is displayed. */
internal class WifiDirectController(private val context: Context) {
    class Link(val interfaceName: String, val isGroupOwner: Boolean, val ownerAddress: InetAddress?)

    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private var channel by mutableStateOf<WifiP2pManager.Channel?>(null)
    private var receiverRegistered = false
    private var p2pEnabled = true
    private var groupRequest = 0L

    val supported = manager != null && context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
    val ready: Boolean get() = channel != null
    var peers by mutableStateOf<List<WifiP2pDevice>>(emptyList())
        private set
    var group by mutableStateOf<WifiP2pInfo?>(null)
        private set
    val canDiscoverPeers: Boolean get() = group?.isGroupOwner != false
    var connectedClientCount by mutableStateOf<Int?>(null)
        private set
    var link by mutableStateOf<Link?>(null)
        private set
    var message by mutableStateOf(if (supported) null else "Wi-Fi Direct is unavailable on this device.")
        private set

    val requiredPermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        }

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, requiredPermissions.first()) == PackageManager.PERMISSION_GRANTED

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> refreshPeers()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val info = IntentCompat.getParcelableExtra(
                        intent, WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java,
                    )
                    if (info?.groupFormed == false) clearGroup()
                    refreshGroup()
                }
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    p2pEnabled = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) ==
                        WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    if (p2pEnabled) {
                        message = null
                        refreshGroup()
                    } else {
                        clearGroup()
                        peers = emptyList()
                        message = "Wi-Fi Direct is disabled. Turn Wi-Fi on to reconnect."
                    }
                }
            }
        }
    }

    private fun start() {
        if (!supported || ready) return
        val wifi = manager ?: return
        channel = wifi.initialize(context, Looper.getMainLooper()) {
            channel = null
            peers = emptyList()
            clearGroup()
            message = "Wi-Fi Direct channel closed. Select Discover peers to retry."
        }
        if (channel == null) {
            message = "Could not open the Wi-Fi Direct channel."
            return
        }
        if (!receiverRegistered) {
            val filter = IntentFilter(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION).apply {
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            }
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            receiverRegistered = true
        }
        refreshGroup()
    }

    fun close() {
        if (receiverRegistered) context.unregisterReceiver(receiver)
        receiverRegistered = false
        channel?.close()
        channel = null
    }

    @SuppressLint("MissingPermission") // withChannel checks the runtime permission.
    fun discover() {
        if (!canDiscoverPeers) return
        if (!hasPermission()) {
            message = "Allow the requested permission to discover Wi-Fi Direct peers."
            return
        }
        if (context.getSystemService(LocationManager::class.java)?.isLocationEnabled == false) {
            message = "Turn on Location in Android settings, then retry."
            return
        }
        start()
        withChannel { wifi, activeChannel ->
            wifi.discoverPeers(activeChannel, result("Discovery") {
                message = "Discovery started. Select a peer when it appears."
                refreshGroup()
                refreshPeers()
            })
        }
    }

    @SuppressLint("MissingPermission") // withChannel checks the runtime permission.
    fun connect(peer: WifiP2pDevice) = withChannel { wifi, activeChannel ->
        if (!canDiscoverPeers) return@withChannel
        val config = WifiP2pConfig().apply { deviceAddress = peer.deviceAddress }
        wifi.connect(activeChannel, config, result("Connection request") {
            message = if (group?.isGroupOwner == true) "Invitation requested. Accept it on the other device."
                else "Connection requested. Accept the invitation on the other device."
        })
    }

    fun disconnect() = withChannel { wifi, activeChannel ->
        wifi.removeGroup(activeChannel, result("Disconnection") {
            if (channel === activeChannel) clearGroup()
        })
    }

    @SuppressLint("MissingPermission") // withChannel checks the runtime permission.
    private fun refreshPeers() = withChannel { wifi, activeChannel ->
        wifi.requestPeers(activeChannel) { result ->
            if (channel === activeChannel && p2pEnabled && canDiscoverPeers) {
                peers = result.deviceList.filter { it.status == WifiP2pDevice.AVAILABLE }
            }
        }
    }

    @SuppressLint("MissingPermission") // withChannel checks the runtime permission.
    fun refreshGroup() = withChannel { wifi, activeChannel ->
        if (!p2pEnabled) return@withChannel
        val request = ++groupRequest
        wifi.requestConnectionInfo(activeChannel) { info ->
            if (channel !== activeChannel || request != groupRequest) return@requestConnectionInfo
            if (info?.groupFormed != true) {
                clearGroup()
                return@requestConnectionInfo
            }
            group = info
            if (!info.isGroupOwner) peers = emptyList()
            wifi.requestGroupInfo(activeChannel) { details ->
                if (channel !== activeChannel || request != groupRequest) return@requestGroupInfo
                val interfaceName = details?.`interface`?.takeIf { it.isNotBlank() }
                val ownerAddress = info.groupOwnerAddress
                val clients = details?.clientList?.takeIf { info.isGroupOwner }
                val membershipChanged = connectedClientCount != clients?.size
                connectedClientCount = clients?.size
                if (clients != null) peers = peers.filter { peer -> clients.none { it.deviceAddress == peer.deviceAddress } }
                val waitingForPeer = clients?.isEmpty() == true
                if (interfaceName == null || waitingForPeer) {
                    link = null
                    message = if (waitingForPeer) "Waiting for a Wi-Fi Direct peer…"
                        else "Waiting for the Wi-Fi Direct interface…"
                } else {
                    val current = link
                    if (current?.interfaceName != interfaceName || current.isGroupOwner != info.isGroupOwner ||
                        current.ownerAddress != ownerAddress
                    ) {
                        link = Link(interfaceName, info.isGroupOwner, ownerAddress)
                        message = null
                    } else if (membershipChanged) {
                        message = null
                    }
                }
            }
        }
    }

    private fun clearGroup() {
        groupRequest++
        if (group != null) {
            message = "Disconnected."
            peers = emptyList()
        }
        group = null
        connectedClientCount = null
        link = null
    }

    private inline fun withChannel(action: (WifiP2pManager, WifiP2pManager.Channel) -> Unit) {
        val wifi = manager ?: return
        val activeChannel = channel ?: return
        if (hasPermission()) action(wifi, activeChannel)
    }

    private fun result(operation: String, onSuccess: () -> Unit): WifiP2pManager.ActionListener =
        object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (ready) onSuccess.invoke()
            }

            override fun onFailure(reason: Int) {
                if (!ready) return
                val detail = when (reason) {
                    WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct unavailable"
                    WifiP2pManager.BUSY -> "Wi-Fi Direct busy or disabled"
                    else -> "Android error $reason"
                }
                message = "$operation failed: $detail."
            }
        }
}

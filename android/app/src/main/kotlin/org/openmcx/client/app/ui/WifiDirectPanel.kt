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
import java.net.InetAddress
import org.openmcx.client.offnetwork.OffNetworkProfile

@Composable
internal fun WifiDirectPanel(profile: OffNetworkProfile?) {
    val context = LocalContext.current.applicationContext
    val wifiDirect = remember(context) { WifiDirectController(context) }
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
        if (group == null) {
            OutlinedButton(enabled = wifiDirect.supported, onClick = {
                if (wifiDirect.hasPermission()) wifiDirect.discover()
                else permissions.launch(wifiDirect.requiredPermissions)
            }) {
                Text("Discover peers")
            }
            if (wifiDirect.peers.isNotEmpty()) {
                LazyColumn(Modifier.heightIn(max = 144.dp)) {
                    items(wifiDirect.peers, key = { it.deviceAddress }) { peer ->
                        TextButton(onClick = { wifiDirect.connect(peer) }) {
                            Text(peer.deviceName.orEmpty().ifBlank { peer.deviceAddress })
                        }
                    }
                }
            }
        } else {
            val role = if (group.isGroupOwner) "Group Owner" else "Client"
            Text("Group formed · $role")
            group.groupOwnerAddress?.hostAddress?.let { Text("Group Owner IP: $it") }
            OutlinedButton(enabled = wifiDirect.ready, onClick = wifiDirect::disconnect) {
                Text("Disconnect")
            }
            wifiDirect.link?.let { link ->
                // A re-formed group can reuse the same interface name and address.
                key(link) {
                    WifiDirectUdpProbePanel(link.interfaceName, link.isGroupOwner, link.ownerAddress)
                    if (profile != null) MonpCallPanel(link.interfaceName, profile)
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
        val config = WifiP2pConfig().apply { deviceAddress = peer.deviceAddress }
        wifi.connect(activeChannel, config, result("Connection request") {
            if (group == null) message = "Connection requested. Accept the invitation on the other device."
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
            if (channel === activeChannel && p2pEnabled && group == null) {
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
            peers = emptyList()
            wifi.requestGroupInfo(activeChannel) { details ->
                if (channel !== activeChannel || request != groupRequest) return@requestGroupInfo
                val interfaceName = details?.`interface`?.takeIf { it.isNotBlank() }
                val ownerAddress = info.groupOwnerAddress
                val waitingForPeer = info.isGroupOwner && details?.clientList?.isEmpty() == true
                if (interfaceName == null || waitingForPeer) {
                    link = null
                    message = if (waitingForPeer) "Waiting for a Wi-Fi Direct peer…"
                        else "Waiting for the Wi-Fi Direct interface…"
                } else {
                    val current = link
                    if (current?.interfaceName != interfaceName || current.isGroupOwner != info.isGroupOwner ||
                        current.ownerAddress != ownerAddress
                    ) link = Link(interfaceName, info.isGroupOwner, ownerAddress)
                    message = null
                }
            }
        }
    }

    private fun clearGroup() {
        groupRequest++
        if (group != null) message = "Disconnected."
        group = null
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

//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.ui

import android.net.InetAddresses
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openmcx.client.app.offnetwork.WifiDirectUdpProbe

@Composable
internal fun WifiDirectUdpProbePanel(interfaceName: String, isGroupOwner: Boolean, groupOwnerAddress: InetAddress?) {
    val owner = groupOwnerAddress as? Inet4Address
    var attempt by remember(interfaceName, isGroupOwner, owner) { mutableIntStateOf(0) }
    var running by remember(interfaceName, isGroupOwner, owner) { mutableStateOf(isGroupOwner) }
    var status by remember(interfaceName, isGroupOwner, owner) { mutableStateOf<String?>(null) }
    var peerDialog by remember(interfaceName, owner) { mutableStateOf(false) }

    LaunchedEffect(interfaceName, isGroupOwner, owner, attempt) {
        if (!isGroupOwner && (attempt == 0 || owner == null)) return@LaunchedEffect

        running = true
        try {
            val local = withContext(Dispatchers.IO) { wifiDirectIpv4Address(interfaceName) }
            if (isGroupOwner) {
                WifiDirectUdpProbe.listen(
                    address = local,
                    onListening = {
                        withContext(Dispatchers.Main) {
                            status = "UDP listening on ${local.hostAddress}:${WifiDirectUdpProbe.PORT}"
                        }
                    },
                    onReply = { peer, _ ->
                        withContext(Dispatchers.Main) {
                            status = "UDP probe received from ${peer.hostAddress}. Reply sent."
                        }
                    },
                )
            } else if (owner != null) {
                status = "Sending UDP probe…"
                val elapsed = WifiDirectUdpProbe.roundTrip(local, owner)
                status = "UDP round trip OK ($elapsed ms)"
            }
        } catch (_: SocketTimeoutException) {
            status = "UDP probe timed out. Check that the Group Owner is listening."
        } catch (error: IOException) {
            status = "UDP test failed: ${error.message ?: "I/O error"}"
        } finally {
            running = false
        }
    }

    if (!isGroupOwner || !running) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = !running && (isGroupOwner || owner != null),
                onClick = {
                    running = true
                    attempt++
                },
            ) {
                Text(if (isGroupOwner) "Retry UDP listener" else "Test UDP")
            }
            if (!isGroupOwner && owner != null) {
                TextButton(onClick = { peerDialog = true }) { Text("Test peer UDP") }
            }
        }
    }

    status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (peerDialog && owner != null) {
        WifiDirectPeerUdpDialog(interfaceName, owner) { peerDialog = false }
    }
}

@Composable
private fun WifiDirectPeerUdpDialog(interfaceName: String, owner: Inet4Address, close: () -> Unit) {
    var local by remember { mutableStateOf<Inet4Address?>(null) }
    var targetAddress by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<String?>(null) }
    var lastReply by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(interfaceName) {
        try {
            val address = withContext(Dispatchers.IO) { wifiDirectIpv4Address(interfaceName) }
            WifiDirectUdpProbe.listen(
                address = address,
                onListening = { withContext(Dispatchers.Main) { local = address } },
                onReply = { peer, size ->
                    withContext(Dispatchers.Main) { lastReply = "Replied to ${peer.hostAddress} ($size B)." }
                },
            )
        } catch (error: IOException) {
            result = "UDP listener failed: ${error.message ?: "I/O error"}"
        } finally {
            local = null
        }
    }

    AlertDialog(
        onDismissRequest = close,
        title = { Text("Wi-Fi Direct peer UDP") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(local?.let { "Listening on ${it.hostAddress}:${WifiDirectUdpProbe.PORT}" }
                    ?: "Starting UDP listener…")
                OutlinedTextField(
                    value = targetAddress,
                    onValueChange = { targetAddress = it },
                    enabled = !sending,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Other client's IP") },
                )
                result?.let { Text(it) }
                lastReply?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = local != null && !sending,
                onClick = {
                    val source = local ?: return@TextButton
                    val peer = runCatching { InetAddresses.parseNumericAddress(targetAddress.trim()) }.getOrNull()
                        as? Inet4Address
                    if (peer == null || peer == source || peer == owner || peer.isMulticastAddress ||
                        peer.isAnyLocalAddress || peer.isLoopbackAddress
                    ) {
                        result = "Enter the other Wi-Fi Direct client's IPv4 address."
                        return@TextButton
                    }
                    sending = true
                    result = "Sending ${WifiDirectUdpProbe.VIDEO_PACKET_BYTES} B to ${peer.hostAddress}…"
                    scope.launch {
                        try {
                            val elapsed = WifiDirectUdpProbe.roundTrip(source, peer, videoSize = true)
                            result = "Peer UDP round trip OK ($elapsed ms, ${WifiDirectUdpProbe.VIDEO_PACKET_BYTES} B each way)."
                        } catch (_: SocketTimeoutException) {
                            result = "No reply. Keep Test peer UDP open on the other client."
                        } catch (error: IOException) {
                            result = "Peer UDP test failed: ${error.message ?: "I/O error"}"
                        } finally {
                            sending = false
                        }
                    }
                },
            ) { Text("Test") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Close") } },
    )
}

private fun wifiDirectIpv4Address(interfaceName: String): Inet4Address =
    NetworkInterface.getByName(interfaceName)?.inetAddresses?.toList()
        ?.filterIsInstance<Inet4Address>()?.firstOrNull()
        ?: throw IOException("No IPv4 address on $interfaceName")

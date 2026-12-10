//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.openmcx.client.app.offnetwork.WifiDirectUdpProbe

@Composable
internal fun WifiDirectUdpProbePanel(interfaceName: String, isGroupOwner: Boolean, groupOwnerAddress: InetAddress?) {
    val owner = groupOwnerAddress as? Inet4Address
    var attempt by remember(interfaceName, isGroupOwner, owner) { mutableIntStateOf(0) }
    var running by remember(interfaceName, isGroupOwner, owner) { mutableStateOf(isGroupOwner) }
    var status by remember(interfaceName, isGroupOwner, owner) { mutableStateOf<String?>(null) }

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
                    onReply = { peer ->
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
        OutlinedButton(
            enabled = !running && (isGroupOwner || owner != null),
            onClick = {
                running = true
                attempt++
            },
        ) {
            Text(if (isGroupOwner) "Retry UDP listener" else "Test UDP")
        }
    }

    status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

private fun wifiDirectIpv4Address(interfaceName: String): Inet4Address =
    NetworkInterface.getByName(interfaceName)?.inetAddresses?.toList()
        ?.filterIsInstance<Inet4Address>()?.firstOrNull()
        ?: throw IOException("No IPv4 address on $interfaceName")

//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.ui

import android.net.InetAddresses
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import java.io.IOException
import java.net.Inet4Address
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.openmcx.client.app.offnetwork.OffNetworkMonpSignalling
import org.openmcx.client.app.offnetwork.OffNetworkTransport
import org.openmcx.client.offnetwork.OFF_NETWORK_MONP_GROUP
import org.openmcx.client.offnetwork.OFF_NETWORK_MONP_PORT

@Composable
internal fun rememberOffNetworkMonp(transport: OffNetworkTransport): OffNetworkMonpSignalling? {
    var signalling by remember(transport) { mutableStateOf<OffNetworkMonpSignalling?>(null) }
    var failure by remember(transport) { mutableStateOf<String?>(null) }

    LaunchedEffect(transport) {
        try {
            withContext(Dispatchers.IO) {
                val group = InetAddresses.parseNumericAddress(OFF_NETWORK_MONP_GROUP) as Inet4Address
                transport.openGroup(group, OFF_NETWORK_MONP_PORT).use { channel ->
                    val shared = OffNetworkMonpSignalling(channel)
                    withContext(Dispatchers.Main) { signalling = shared }
                    shared.receive()
                }
            }
        } catch (error: IOException) {
            failure = "MONP signalling failed: ${error.message ?: "I/O error"}"
        } finally {
            signalling = null
        }
    }
    failure?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    return signalling
}

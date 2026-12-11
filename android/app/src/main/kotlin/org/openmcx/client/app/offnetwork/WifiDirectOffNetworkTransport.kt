//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.offnetwork

import android.content.Context
import android.net.wifi.WifiManager
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

internal class WifiDirectOffNetworkTransport(
    context: Context,
    private val interfaceName: String,
) : OffNetworkTransport {
    private val multicastLock by lazy {
        val wifi = context.getSystemService(WifiManager::class.java) ?: throw IOException("Wi-Fi service unavailable")
        wifi.createMulticastLock("OpenMCX-OffNetwork-${System.identityHashCode(this)}").apply { setReferenceCounted(true) }
    }

    override val localIpv4Address: String
        get() = network().inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull()?.hostAddress
            ?: throw IOException("No IPv4 address on $interfaceName")

    override fun openGroup(address: Inet4Address, port: Int): OffNetworkGroupDatagramChannel {
        require(address.isMulticastAddress && port in 1..65535) { "Invalid IPv4 multicast endpoint" }
        val network = network()
        val lock = multicastLock
        lock.acquire()
        val socket = try {
            OffNetworkMulticastSocket(network, address, port)
        } catch (failure: Exception) {
            lock.release()
            throw failure
        }
        return object : OffNetworkGroupDatagramChannel by socket {
            private val closed = AtomicBoolean()

            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                try {
                    socket.close()
                } finally {
                    lock.release()
                }
            }
        }
    }

    private fun network(): NetworkInterface = NetworkInterface.getByName(interfaceName)
        ?: throw IOException("Wi-Fi Direct interface $interfaceName unavailable")
}

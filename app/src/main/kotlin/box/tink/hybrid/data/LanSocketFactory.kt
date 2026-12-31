package box.tink.hybrid.data

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Opens sockets on Wi-Fi or Ethernet when one of those networks is connected,
 * so LAN hosts stay reachable while mobile data is the default route.
 */
class LanSocketFactory(
  private val connectivity: ConnectivityManager,
  private val fallback: SocketFactory = getDefault(),
) : SocketFactory() {
  private fun delegate(): SocketFactory = lanNetwork()?.socketFactory ?: fallback

  fun lanNetwork(): Network? {
    return connectivity.allNetworks.firstOrNull { network ->
      val caps = connectivity.getNetworkCapabilities(network) ?: return@firstOrNull false
      caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }
  }

  override fun createSocket(): Socket = delegate().createSocket()

  override fun createSocket(host: String, port: Int): Socket = delegate().createSocket(host, port)

  override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
    delegate().createSocket(host, port, localHost, localPort)

  override fun createSocket(host: InetAddress, port: Int): Socket = delegate().createSocket(host, port)

  override fun createSocket(
    address: InetAddress,
    port: Int,
    localAddress: InetAddress,
    localPort: Int,
  ): Socket = delegate().createSocket(address, port, localAddress, localPort)
}

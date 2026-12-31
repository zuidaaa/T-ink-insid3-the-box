package box.tink.hybrid.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import box.tink.hybrid.backend.NetworkChecker

class AndroidNetworkChecker(context: Context) : NetworkChecker {
  private val connectivity =
    context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

  override fun isOnline(): Boolean {
    val network = connectivity.activeNetwork ?: return false
    val caps = connectivity.getNetworkCapabilities(network) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
  }
}

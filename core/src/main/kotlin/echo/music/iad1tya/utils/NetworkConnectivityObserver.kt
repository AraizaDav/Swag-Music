package echo.music.iad1tya.utils

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Reports whether Android's active default network is validated for internet access.
 * Network callbacks can arrive for overlapping old and new networks, so loss of one network
 * always re-reads the current default instead of blindly reporting offline.
 */
@SuppressLint("MissingPermission")
class NetworkConnectivityObserver(context: Context) {
  private val connectivityManager =
    context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

  private val _networkStatus = MutableStateFlow(isCurrentlyConnected())
  val networkStatus: StateFlow<Boolean> = _networkStatus

  private var isRegistered = false

  private val networkCallback =
    object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        updateFromActiveNetwork()
      }

      override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
        if (network == connectivityManager.activeNetwork) {
          _networkStatus.value = capabilities.hasUsableInternet()
        }
      }

      override fun onLost(network: Network) {
        updateFromActiveNetwork()
      }

      override fun onUnavailable() {
        updateFromActiveNetwork()
      }
    }

  init {
    try {
      connectivityManager.registerDefaultNetworkCallback(networkCallback)
      isRegistered = true
    } catch (_: Exception) {
      _networkStatus.value = isCurrentlyConnected()
    }
    updateFromActiveNetwork()
  }

  fun unregister() {
    if (!isRegistered) return
    isRegistered = false
    runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
  }

  fun isCurrentlyConnected(): Boolean =
    runCatching {
      val activeNetwork = connectivityManager.activeNetwork ?: return false
      connectivityManager.getNetworkCapabilities(activeNetwork)?.hasUsableInternet() == true
    }.getOrDefault(false)

  private fun updateFromActiveNetwork() {
    _networkStatus.value = isCurrentlyConnected()
  }

  private fun NetworkCapabilities.hasUsableInternet(): Boolean =
    hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
      hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

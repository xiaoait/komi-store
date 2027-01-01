package zed.rainxch.core.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import zed.rainxch.core.domain.model.mirror.NetworkKind
import zed.rainxch.core.domain.network.NetworkKindProvider

class AndroidNetworkKindProvider(
    private val context: Context,
) : NetworkKindProvider {
    override fun current(): NetworkKind =
        try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            when {
                caps == null -> {
                    NetworkKind.OTHER
                }

                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                    if (vpn) NetworkKind.WIFI_VPN else NetworkKind.WIFI
                }

                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                    if (vpn) NetworkKind.MOBILE_VPN else NetworkKind.MOBILE
                }

                else -> {
                    if (vpn) NetworkKind.OTHER_VPN else NetworkKind.OTHER
                }
            }
        } catch (_: Exception) {
            NetworkKind.OTHER
        }
}

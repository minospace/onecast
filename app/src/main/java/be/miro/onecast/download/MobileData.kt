package be.miro.onecast.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** True while the phone is online over mobile data, with no Wi-Fi or cable underneath (a VPN counts as what it runs on). */
fun isOnMobileData(context: Context): Boolean {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
    val network = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
    return network.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
        !network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
        !network.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
}

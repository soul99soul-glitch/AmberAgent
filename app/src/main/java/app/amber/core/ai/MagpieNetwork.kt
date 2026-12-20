package app.amber.core.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import app.amber.ai.provider.magpie.MagpieGateway
import app.amber.core.settings.prefs.SettingsAggregator
import okhttp3.OkHttpClient

private fun NetworkCapabilities.cellularOnly() =
    hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
        !hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
        !hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

// Process-scoped, like the ProviderCatalog that owns the route cache.
internal fun createMagpieGateway(context: Context, client: OkHttpClient, settings: SettingsAggregator): MagpieGateway {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val gateway = MagpieGateway(
        client = client,
        routeFor = { settings.settingsFlow.value.magpieRoutes[it.toString()] },
        cellularOnly = { manager?.getNetworkCapabilities(manager.activeNetwork)?.cellularOnly() == true },
    )
    manager?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
        private var cellular: Boolean? = null
        override fun onAvailable(network: Network) = gateway.invalidate()
        override fun onLost(network: Network) = gateway.invalidate()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val current = capabilities.cellularOnly()
            if (cellular != current) gateway.invalidate()
            cellular = current
        }
    })
    Handler(Looper.getMainLooper()).post {
        ProcessLifecycleOwner.get().lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) gateway.invalidate()
        })
    }
    return gateway
}

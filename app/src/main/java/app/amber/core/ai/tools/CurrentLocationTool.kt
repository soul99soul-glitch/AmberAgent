package app.amber.core.ai.tools

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.location.LocationManagerCompat
import app.amber.agent.RouteActivity
import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.time.Instant
import java.time.ZoneId
import kotlin.math.round

internal class CurrentLocationTool(private val context: Context) {
    private val lock = Mutex()
    private var cached: Location? = null
    private var cachedPrecise = false

    val tool = Tool(
        name = "get_current_location",
        description = "按需获取当前设备的位置。附近搜索、导航或打车前可调用。默认大致位置，仅在需要时请求精确位置。",
        needsApproval = false,
        parameters = {
            InputSchema.Obj(buildJsonObject {
                putJsonObject("precision") {
                    put("type", "string")
                    putJsonArray("enum") { add("approximate"); add("precise") }
                    put("default", "approximate")
                }
                putJsonObject("include_address") { put("type", "boolean"); put("default", true) }
                putJsonObject("refresh") { put("type", "boolean"); put("default", false) }
            })
        },
        execute = { input ->
            val args = input as? JsonObject ?: JsonObject(emptyMap())
            val result = try {
                lock.withLock { locate(args) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                denied()
            } catch (_: Exception) {
                unavailable()
            }
            listOf(UIMessagePart.Text(result.toString()))
        },
    )

    private fun granted(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private suspend fun locate(args: JsonObject): JsonObject {
        val wantsFine = (args["precision"] as? JsonPrimitive)?.content == "precise"
        val manager = context.getSystemService(LocationManager::class.java) ?: return unavailable()
        if (!LocationManagerCompat.isLocationEnabled(manager)) {
            return failure("location_services_disabled", "disabled", "请在系统设置中开启定位服务。")
        }
        val foreground = withContext(Dispatchers.Main.immediate) {
            val activity = RouteActivity.foreground ?: return@withContext false
            if (!granted(ACCESS_COARSE_LOCATION) || (wantsFine && !granted(ACCESS_FINE_LOCATION))) {
                activity.requestLocationPermission(wantsFine)
            }
            !activity.isFinishing && !activity.isDestroyed
        }
        if (!foreground) return failure("permission_restricted", "restricted", "请回到 Amber 前台后重试。")
        if (!granted(ACCESS_COARSE_LOCATION)) return denied()
        val fine = wantsFine && granted(ACCESS_FINE_LOCATION)
        val refresh = (args["refresh"] as? JsonPrimitive)?.booleanOrNull == true
        val old = cached?.takeIf {
            canReuseFix(SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos, cachedPrecise, fine, refresh)
        }
        val fix = old ?: run {
            val providers = buildList {
                if (fine) add(LocationManager.GPS_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER)
                if (android.os.Build.VERSION.SDK_INT >= 31) add(LocationManager.FUSED_PROVIDER)
            }.filter { manager.isProviderEnabled(it) }
            if (providers.isEmpty()) return unavailable()
            withTimeoutOrNull(9_000) { singleFix(manager, providers) }
                ?: return failure("timeout", "disabled", "定位超时，请移至信号良好的位置重试。")
        }
        if (!granted(if (fine) ACCESS_FINE_LOCATION else ACCESS_COARSE_LOCATION)) return denied()
        val visible = if (fine) fix else Location(fix).apply {
            latitude = round(latitude * 100) / 100
            longitude = round(longitude * 100) / 100
            accuracy = maxOf(accuracy, 1000f)
        }
        cached = visible
        cachedPrecise = fine
        val address = if ((args["include_address"] as? JsonPrimitive)?.booleanOrNull != false) {
            reverseGeocode(visible)
        } else null
        return locationPayload(visible, fine, old != null, address)
    }

    @Suppress("DEPRECATION")
    @android.annotation.SuppressLint("MissingPermission")
    internal suspend fun singleFix(manager: LocationManager, providers: List<String>): Location {
        val result = CompletableDeferred<Location>()
        val registered = mutableListOf<LocationListener>()
        try {
            for (provider in providers) {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) { result.complete(location) }
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
                    override fun onProviderEnabled(provider: String) = Unit
                    override fun onProviderDisabled(provider: String) = Unit
                }
                runCatching { manager.requestSingleUpdate(provider, listener, Looper.getMainLooper()) }
                    .onSuccess { registered.add(listener) }
            }
            check(registered.isNotEmpty()) { "No location provider available" }
            return result.await()
        } finally {
            registered.forEach { listener -> runCatching { manager.removeUpdates(listener) } }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun reverseGeocode(fix: Location): Address? {
        val result = CompletableDeferred<Address?>()
        // The legacy platform geocoder can block even after the caller's deadline.
        Dispatchers.IO.asExecutor().execute {
            result.complete(runCatching {
                if (Geocoder.isPresent()) Geocoder(context)
                    .getFromLocation(fix.latitude, fix.longitude, 1)?.firstOrNull() else null
            }.getOrNull())
        }
        return withTimeoutOrNull(2_000) { result.await() }
    }

    private fun denied() = failure("permission_denied", "denied", "请在系统设置中允许 Amber 在使用期间访问位置信息。")
    private fun unavailable() = failure("unavailable", "disabled", "暂时无法定位，请检查定位服务后重试。")
    private fun failure(code: String, status: String, message: String) = buildJsonObject {
        put("ok", false)
        put("errorCode", code)
        put("permissionStatus", status)
        put("message", message)
    }
}

internal fun canReuseFix(ageNanos: Long, cachedPrecise: Boolean, precise: Boolean, refresh: Boolean) =
    !refresh && cachedPrecise == precise && ageNanos in 0L..60_000_000_000L

internal fun locationPayload(fix: Location, precise: Boolean, cached: Boolean, address: Address?) = buildJsonObject {
    put("ok", true)
    put("latitude", fix.latitude)
    put("longitude", fix.longitude)
    put("coordinateSystem", "wgs84")
    put("accuracyMeters", fix.accuracy)
    put("precision", if (precise) "precise" else "approximate")
    put("timestamp", Instant.ofEpochMilli(fix.time).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString())
    put("cached", cached)
    address?.let {
        it.countryName?.let { value -> put("country", value) }
        it.adminArea?.let { value -> put("province", value) }
        (it.locality ?: it.subAdminArea)?.let { value -> put("city", value) }
        it.subLocality?.let { value -> put("district", value) }
        if (precise) {
            it.thoroughfare?.let { value -> put("street", value) }
            it.getAddressLine(0)?.let { value -> put("formattedAddress", value) }
        } else {
            val region = listOfNotNull(it.adminArea, it.locality ?: it.subAdminArea, it.subLocality)
                .filter(String::isNotBlank).distinct().joinToString("")
            (region.ifBlank { it.countryName })?.let { value -> put("formattedAddress", value) }
        }
    }
}

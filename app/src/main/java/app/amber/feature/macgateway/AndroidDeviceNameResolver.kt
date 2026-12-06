package app.amber.feature.macgateway

import android.content.Context
import android.os.Build
import android.provider.Settings

/**
 * Pure read-only data sources for [AndroidDeviceNameResolver], injectable in JVM unit tests
 * without Robolectric or Android framework stubs.
 */
data class AndroidDeviceNameSources(
    val systemProperty: (String) -> String? = { null },
    val globalDeviceName: () -> String? = { null },
    val globalDeviceNameKey: () -> String? = { null },
    val secureBluetoothName: () -> String? = { null },
    val buildModel: () -> String? = { null },
)

/**
 * Resolves a human-readable Android marketing/device name (e.g. `OPPO Find X9 Ultra`,
 * `Xiaomi 18`) instead of raw hardware model codes (`PMA110`, `M261DB`).
 *
 * Resolution order (skipping blank values and values equal to raw [Build.MODEL] ignoring case):
 * 1. OEM marketing-name system properties via safe reflection (`android.os.SystemProperties.get`):
 *    `ro.product.marketname` -> `ro.product.odm.marketname` -> `ro.vendor.oplus.market.name` ->
 *    `ro.product.vendor.marketname` -> `ro.config.marketing_name`
 * 2. System device name settings:
 *    `Settings.Global.DEVICE_NAME` -> `Settings.Global("device_name")` -> `Settings.Secure("bluetooth_name")`
 * 3. Final fallback:
 *    non-blank `Settings.Global.DEVICE_NAME` -> `Build.MODEL` -> `"Android"`
 */
object AndroidDeviceNameResolver {
    const val DEFAULT_FALLBACK = "Android"
    const val MAX_LENGTH = 64

    val OEM_MARKET_NAME_PROPERTIES: List<String> = listOf(
        "ro.product.marketname",
        "ro.product.odm.marketname",
        "ro.vendor.oplus.market.name",
        "ro.product.vendor.marketname",
        "ro.config.marketing_name",
    )

    private val whitespaceRegex = Regex("\\s+")

    private val systemPropertiesGetMethod by lazy {
        runCatching {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java, String::class.java)
        }.getOrNull()
    }

    fun resolve(context: Context): String = resolve(androidSources(context))

    fun resolve(sources: AndroidDeviceNameSources): String {
        val rawModel = normalize(runCatching { sources.buildModel() }.getOrNull())

        fun String?.isPreferredOverModel(): Boolean =
            this != null && (rawModel == null || !this.equals(rawModel, ignoreCase = true))

        // 1. OEM marketing-name system properties take highest priority.
        for (prop in OEM_MARKET_NAME_PROPERTIES) {
            val candidate = normalize(runCatching { sources.systemProperty(prop) }.getOrNull())
            if (candidate.isPreferredOverModel()) {
                return candidate!!
            }
        }

        // 2. System device name settings.
        val rawGlobalDeviceName = normalize(runCatching { sources.globalDeviceName() }.getOrNull())
        if (rawGlobalDeviceName.isPreferredOverModel()) {
            return rawGlobalDeviceName!!
        }

        val secondarySettings = sequenceOf(
            { runCatching { sources.globalDeviceNameKey() }.getOrNull() },
            { runCatching { sources.secureBluetoothName() }.getOrNull() },
        )
        for (provider in secondarySettings) {
            val candidate = normalize(provider())
            if (candidate.isPreferredOverModel()) {
                return candidate!!
            }
        }

        // 3. Final fallback: non-blank Settings.Global.DEVICE_NAME -> Build.MODEL -> "Android".
        return rawGlobalDeviceName ?: rawModel ?: DEFAULT_FALLBACK
    }

    internal fun normalize(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val collapsed = raw.trim().replace(whitespaceRegex, " ").trim()
        if (collapsed.isEmpty()) return null
        return collapsed.take(MAX_LENGTH).trim().takeIf { it.isNotEmpty() }
    }

    internal fun readSystemProperty(key: String): String? =
        runCatching {
            val method = systemPropertiesGetMethod ?: return@runCatching null
            (method.invoke(null, key, "") as? String)?.takeIf { it.isNotBlank() }
        }.getOrNull()

    private fun androidSources(context: Context): AndroidDeviceNameSources {
        val resolver = runCatching { context.contentResolver }.getOrNull()
        return AndroidDeviceNameSources(
            systemProperty = ::readSystemProperty,
            globalDeviceName = {
                resolver?.let { cr ->
                    runCatching { Settings.Global.getString(cr, Settings.Global.DEVICE_NAME) }.getOrNull()
                }
            },
            globalDeviceNameKey = {
                resolver?.let { cr ->
                    runCatching { Settings.Global.getString(cr, "device_name") }.getOrNull()
                }
            },
            secureBluetoothName = {
                resolver?.let { cr ->
                    runCatching { Settings.Secure.getString(cr, "bluetooth_name") }.getOrNull()
                }
            },
            buildModel = { runCatching { Build.MODEL }.getOrNull() },
        )
    }
}

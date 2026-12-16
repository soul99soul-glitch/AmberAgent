package app.amber.core.ai.tools

import android.app.Application
import android.location.Address
import android.location.Location
import android.location.LocationManager
import app.amber.core.model.MainAgentToolProfile
import app.amber.feature.tools.ToolProfileFilter
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import org.robolectric.Shadows.shadowOf
import app.amber.ai.core.InputSchema
import app.amber.ai.ui.UIMessagePart
import java.util.Locale
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CurrentLocationToolTest {
    @Test fun approximateAddressCannotExposeStreetOrHouseNumber() {
        val address = Address(Locale.CHINA).apply {
            countryName = "中国"
            adminArea = "上海市"
            locality = "上海市"
            subLocality = "黄浦区"
            thoroughfare = "南京东路"
            setAddressLine(0, "上海市黄浦区南京东路123号")
        }
        val fix = Location("network")
        val coarse = locationPayload(fix, false, false, address)
        assertFalse("street" in coarse)
        assertEquals("上海市黄浦区", coarse.getValue("formattedAddress").jsonPrimitive.content)
        assertFalse(coarse.toString().contains("南京东路"))
        val fine = locationPayload(fix, true, false, address)
        assertEquals("南京东路", fine.getValue("street").jsonPrimitive.content)
        assertEquals(address.getAddressLine(0), fine.getValue("formattedAddress").jsonPrimitive.content)
        val countryOnly = Address(Locale.CHINA).apply { countryName = "中国" }
        assertEquals("中国", locationPayload(fix, false, false, countryOnly).getValue("formattedAddress").jsonPrimitive.content)
    }

    @Test fun providersUseDistinctListenersAndReleaseBothAfterFirstFix() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val manager = checkNotNull(context.getSystemService(LocationManager::class.java))
        val shadow = shadowOf(manager)
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        providers.forEach { shadow.setProviderEnabled(it, true) }
        val fix = async(start = CoroutineStart.UNDISPATCHED) {
            CurrentLocationTool(context).singleFix(manager, providers)
        }
        val gps = shadow.getLocationUpdateListeners(providers.first()).single()
        val network = shadow.getLocationUpdateListeners(providers.last()).single()
        assertNotSame(gps, network)
        val sample = Location(providers.last())
        network.onLocationChanged(sample)
        assertSame(sample, fix.await())
        providers.forEach { assertTrue(shadow.getLocationUpdateListeners(it).isEmpty()) }
    }

    @Test fun cacheHonorsDeadlineRefreshAndPrecision() {
        assertTrue(canReuseFix(60_000_000_000, false, false, false))
        assertFalse(canReuseFix(60_000_000_001, true, true, false))
        assertFalse(canReuseFix(0, true, true, true))
        assertFalse(canReuseFix(0, false, true, false))
        assertFalse(canReuseFix(0, true, false, false))
    }

    @Test fun noForegroundActivityCannotReturnAPosition() = runBlocking {
        val tool = CurrentLocationTool(RuntimeEnvironment.getApplication()).tool
        assertEquals("get_current_location", tool.name)
        assertFalse(tool.needsApproval)
        assertEquals(listOf(tool), ToolProfileFilter.filter(listOf(tool), MainAgentToolProfile.MINIMAL).tools)
        assertTrue(app.amber.feature.tools.ToolExposureState.isResidentTool(tool.name, null))
        val schema = tool.parameters() as InputSchema.Obj
        assertEquals(setOf("precision", "refresh", "include_address"), schema.properties.keys)
        assertTrue(schema.required.isNullOrEmpty())
        val text = tool.execute(buildJsonObject {}).single() as UIMessagePart.Text
        val result = Json.parseToJsonElement(text.text).jsonObject
        assertFalse(result.getValue("ok").jsonPrimitive.boolean)
        assertTrue(result.getValue("errorCode").jsonPrimitive.content in setOf("location_services_disabled", "permission_restricted"))
        assertFalse("latitude" in result)
    }

    @Test fun coordinatesSurviveMissingGeocoderAndAddressIsOptional() {
        val fix = Location("network").apply {
            time = 1700000000000L
            latitude = 31.23
            longitude = 121.47
            accuracy = 1000f
        }
        val plain = locationPayload(fix, false, true, null)
        assertEquals("approximate", plain.getValue("precision").jsonPrimitive.content)
        assertTrue(plain.getValue("cached").jsonPrimitive.boolean)
        assertEquals("wgs84", plain.getValue("coordinateSystem").jsonPrimitive.content)
        assertEquals(31.23, plain.getValue("latitude").jsonPrimitive.double, 0.0)
        assertFalse("city" in plain)
        val address = Address(Locale.CHINA).apply { locality = "上海市" }
        assertEquals("上海市", locationPayload(fix, true, false, address).getValue("city").jsonPrimitive.content)
    }
}

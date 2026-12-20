package app.amber.feature.ui.components.message

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.amber.core.ai.generative.GenUiStreamReducer
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w390dp-h830dp")
class GenUi21ComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun allChartKindsRespondToTouchWithoutStaticValues() {
        val kind = mutableStateOf("line")
        compose.setContent {
            val input = """{"fallback":"读数","nodes":[{"id":"root","type":"ChartBasic","kind":"${kind.value}",
                "bind":"/data/values","unit":"分","showValues":false}],
                "data":{"values":[{"x":"A","y":2},{"x":"B","y":3},{"x":"C","y":5}]}}"""
            val snapshot = GenUiStreamReducer.fromRenderNativeToolInput(input, "chart").snapshot!!
            MaterialTheme { GenUiNativeSurface(snapshot) }
        }
        val reading = hasText("分", substring = true)
        for (next in listOf("line", "area", "bar", "donut", "radar", "sparkline")) {
            compose.runOnIdle { kind.value = next }
            compose.onNode(reading).assertDoesNotExist()
            compose.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(width * .5f, 20f)) }
            compose.onNode(reading).assertIsDisplayed()
        }
    }

    @Test fun editsSurviveSealingAndRecomputeTheVisibleFields() {
        val input = """{"fallback":"预算","nodes":[
            {"id":"root","type":"Card","title":"行程预算","children":["plan","details","total","progress","go"]},
            {"id":"plan","type":"FilterChips","bind":"/data/plan","options":[{"id":"a","label":"简约"},{"id":"b","label":"舒适"}]},
            {"id":"details","type":"Accordion","title":"住宿明细","children":["count"]},
            {"id":"count","type":"Stepper","label":"晚数","unit":"晚","min":1,"max":5,"bind":"/data/n","visibleWhen":"plan == 'b'"},
            {"id":"total","type":"Metric","label":"住宿合计","bind":"/computed/cost","emphasis":"hero","tone":"accent","unit":"元"},
            {"id":"progress","type":"Progress","label":"预算占比","style":"ring","max":1000,"bind":"/computed/cost"},
            {"id":"go","type":"ActionBar","action":"submit","label":"确认","fields":["plan","n"],"disabledWhen":"n >= 3"}
        ],"data":{"plan":"a","n":1},"computed":{"cost":"n * 200"}}"""
        val snapshot = GenUiStreamReducer.fromRenderNativeToolInput(input, "compose", "budget").snapshot!!
        val preview = mutableStateOf(true)
        GenUiDraftStore.reset("budget|compose|1")
        compose.setContent {
            MaterialTheme {
                val current = if (preview.value) snapshot else snapshot.copy(data = snapshot.data + ("n" to JsonPrimitive(5)))
                GenUiNativeSurface(current, preview = preview.value)
            }
        }
        compose.onNodeWithText("确认").assertIsNotEnabled()
        compose.onNodeWithText("住宿明细").performClick()
        compose.onNodeWithContentDescription("增加").assertDoesNotExist()
        compose.onNodeWithText("舒适").performClick()
        compose.onNodeWithContentDescription("增加").performClick()
        compose.onNodeWithText("400 元").assertIsDisplayed()
        compose.runOnIdle { preview.value = false }
        compose.onNodeWithText("2晚").assertIsDisplayed()
        compose.onNodeWithText("400 元").assertIsDisplayed()
        compose.onNodeWithText("确认").assertIsEnabled()
        compose.onNodeWithContentDescription("增加").performClick()
        compose.onNodeWithText("600 元").assertIsDisplayed()
        val root = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { root.draw(Canvas(bitmap)) }
        java.io.File("build/genui-preview.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        compose.onNodeWithText("确认").assertIsNotEnabled()
    }
}

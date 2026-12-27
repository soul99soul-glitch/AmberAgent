package app.amber.feature.ui.pages.personalagent

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.amber.agent.R
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.prompts.AgentPersonaAvatarStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class SpecialistBotEditorSheetTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun restoringTheEmojiOnlyRemovesThePhotoOnSave() {
        val context = RuntimeEnvironment.getApplication()
        stopKoin()
        startKoin { modules(module { single { AgentPersonaAvatarStore(context) } }) }
        try {
            val store = SpecialistBotStore(context, asyncPersist = false)
            val photo = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff338877.toInt()) }
            val bytes = ByteArrayOutputStream().apply { photo.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
            val bot = store.create("日程助手", "安排日程", avatarBytes = bytes)
            val file = File(bot.avatarPath!!)
            val saved = AtomicBoolean()
            compose.setContent {
                SpecialistBotEditorSheet(bot, store, onDismiss = {}, onSaved = { saved.set(true) })
            }
            val restore = context.getString(R.string.specialist_bot_restore_avatar)
            compose.onNodeWithText(restore).assertIsDisplayed()
            compose.onNodeWithText(restore).performClick()
            compose.onNodeWithText(context.getString(R.string.specialist_bot_custom_avatar)).assertIsDisplayed()
            assertTrue(file.isFile)
            compose.onNodeWithText(context.getString(R.string.specialist_bot_save_action)).performScrollTo().performClick()
            compose.waitUntil(5_000) { saved.get() }
            assertFalse(file.exists())
            assertNull(SpecialistBotStore(context).findById(bot.id)!!.avatarPath)
        } finally {
            stopKoin()
        }
    }
}

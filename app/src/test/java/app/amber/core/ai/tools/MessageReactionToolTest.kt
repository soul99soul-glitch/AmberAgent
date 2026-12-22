package app.amber.core.ai.tools

import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.MainAgentToolProfile
import app.amber.core.service.LocalMessageReactionResult
import app.amber.core.service.describeToolActivityNaturally
import app.amber.feature.tools.ToolExposureState
import app.amber.feature.tools.ToolProfileFilter
import app.amber.feature.tools.ToolRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageReactionToolTest {

    @Test
    fun reactToMessageIsResidentMinimalAndApprovalFree() {
        val tool = createMessageReactionTool { _, emoji ->
            LocalMessageReactionResult(applied = true, messageId = "m-1", emoji = emoji, changed = true)
        }
        assertEquals(REACT_TO_MESSAGE_TOOL_NAME, tool.name)
        assertFalse(tool.needsApproval)
        assertTrue(tool.allowsAutoApproval)
        assertTrue(ToolExposureState.isResidentTool(tool.name, null))
        assertEquals(1, ToolProfileFilter.filter(listOf(tool), MainAgentToolProfile.MINIMAL).tools.size)

        val registry = ToolRegistry.from(listOf(tool))
        val meta = registry.metadataFor(tool.name)
        assertTrue(meta != null)
        assertFalse(meta!!.needsApproval)
        assertTrue(meta.autoApprovable)
        assertFalse(meta.mutates)
        assertEquals("正在回应消息", describeToolActivityNaturally(tool.name))
    }

    @Test
    fun setsAndRemovesReactionAndRejectsUnsupportedEmoji() = runBlocking {
        var capturedTarget: String? = "unset"
        var capturedEmoji: String? = "unset"
        val tool = createMessageReactionTool { targetId, emoji ->
            capturedTarget = targetId
            capturedEmoji = emoji
            LocalMessageReactionResult(applied = true, messageId = targetId ?: "latest-user", emoji = emoji, changed = true)
        }

        val setOut = tool.execute(buildJsonObject { put("emoji", "❤️") })
        val setJson = Json.parseToJsonElement((setOut.single() as UIMessagePart.Text).text).jsonObject
        assertTrue(setJson["ok"]!!.jsonPrimitive.boolean)
        assertEquals("set", setJson["action"]!!.jsonPrimitive.content)
        assertEquals("❤️", setJson["emoji"]!!.jsonPrimitive.content)
        assertEquals("latest-user", setJson["message_id"]!!.jsonPrimitive.content)
        assertNull(capturedTarget)
        assertEquals("❤️", capturedEmoji)

        val removeOut = tool.execute(buildJsonObject { put("emoji", ""); put("message_id", "msg-42") })
        val removeJson = Json.parseToJsonElement((removeOut.single() as UIMessagePart.Text).text).jsonObject
        assertTrue(removeJson["ok"]!!.jsonPrimitive.boolean)
        assertEquals("removed", removeJson["action"]!!.jsonPrimitive.content)
        assertEquals("msg-42", capturedTarget)
        assertNull(capturedEmoji)

        for (value in listOf("🥟", "🎂", "🫶", "🔥", "🚀", "👨‍👩‍👧", "❤️‍🔥", "👍🏽", "🇨🇳", "1️⃣", "👎")) {
            tool.execute(buildJsonObject { put("emoji", value) })
            assertEquals(value, capturedEmoji)
        }
        tool.execute(buildJsonObject {})
        assertNull(capturedEmoji)
        for (value in listOf("饺子", "a", "1", "🥟🥟", "🥟好吃", "🏽", "🇨", "🔥🏽", "🥟\u200D")) {
            assertFalse(value, isAgentEmoji(value))
        }
        val badOut = tool.execute(buildJsonObject { put("emoji", "🥟🥟") })
        val badJson = Json.parseToJsonElement((badOut.single() as UIMessagePart.Text).text).jsonObject
        assertFalse(badJson["ok"]!!.jsonPrimitive.boolean)
        assertEquals("unsupported_emoji", badJson["error"]!!.jsonPrimitive.content)
        assertNull(capturedEmoji)
    }

    @Test
    fun reportsMessageNotFoundWhenStoreCannotLocateTarget() = runBlocking {
        val tool = createMessageReactionTool { _, emoji ->
            LocalMessageReactionResult(applied = false, messageId = null, emoji = emoji, changed = false)
        }
        val out = tool.execute(buildJsonObject { put("emoji", "👍") })
        val payload = Json.parseToJsonElement((out.single() as UIMessagePart.Text).text).jsonObject
        assertFalse(payload["ok"]!!.jsonPrimitive.boolean)
        assertEquals("message_not_found", payload["error"]!!.jsonPrimitive.content)
    }
}

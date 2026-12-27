package app.amber.core.ai.tools

import app.amber.ai.ui.UIMessagePart
import app.amber.core.settings.Settings
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.notes.AgentNotesStore
import app.amber.feature.todo.PersonalTodoStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DataManageToolTest {
    @Test
    fun appConfigCannotEnableUnavailableReviewOrWriteRetiredKeys() {
        val settings = Settings()
        assertTrue(runCatching { settings.patchSetting("permissions", "smartRiskReview", JsonPrimitive(true), null) }.isFailure)
        for (key in listOf("autoCloseThinking", "enableLatexRendering")) {
            assertTrue(runCatching { settings.patchSetting("settings", key, JsonPrimitive(true), null) }.isFailure)
        }
    }

    @Test
    fun mcpEnableActivatesBothManagerGatesAndPreservesId() {
        val server = app.amber.core.ai.mcp.McpServerConfig.SseTransportServer()
        val disabled = server.clone(commonOptions = server.commonOptions.copy(enable = false))
        val updated = Settings(mcpServers = listOf(disabled))
            .patchSetting("extensions", "mcpEnabled", JsonPrimitive(true), server.id.toString())
        assertTrue(server.id in updated.enabledMcpServerIds)
        assertTrue(updated.mcpServers.single().commonOptions.enable)
        assertEquals(server.id, updated.mcpServers.single().id)
    }

    @Test
    fun clipboardCannotEnableDormantDevicePrivileges() {
        val off = app.amber.feature.macgateway.DeviceToolConsentState(virtualScreen = true, blocks = true)
        assertTrue(runCatching { off.withClipboardConsent(true) }.isFailure)
        val on = off.copy(enabled = true)
        assertEquals(on.copy(clipboard = true), on.withClipboardConsent(true))
        assertEquals(off, off.copy(clipboard = true).withClipboardConsent(false))
    }

    @Test
    fun smartReviewEnablesAnActiveGateWithConfiguredJev() {
        val defaults = Settings()
        val configured = defaults.copy(jev = defaults.jev.copy(enabled = true, apiKeyMask = "configured", purposes = emptyMap()))
        val updated = configured.patchSetting("permissions", "smartRiskReview", JsonPrimitive(true), null)
        assertEquals(app.amber.core.jev.JevMode.ACTIVE, updated.jev.modeFor(app.amber.core.jev.JevPurpose.AUTO_APPROVAL_GATE))
        assertTrue(updated.agentRuntime.smartRiskReviewEnabled)
    }

    private val notes = AgentNotesStore()
    private val bots = SpecialistBotStore()
    private val todos = PersonalTodoStore()
    private val tool = DataManageTool(todos, notes, bots, { Settings() }, "main").tool()

    private suspend fun call(domain: String, action: String, id: String? = null, vararg fields: Pair<String, String>): JsonObject {
        val result = tool.execute(buildJsonObject {
            put("domain", domain)
            put("action", action)
            if (id != null) put("id", id)
            for ((key, value) in fields) put(key, value)
        }).single() as UIMessagePart.Text
        return Json.parseToJsonElement(result.text).jsonObject
    }

    @Test
    fun todoArchiveAndDeletionHaveSeparateLifecycles() = runBlocking {
        val id = todos.add("first").id
        call("todo", "update", id, "title" to "new")
        call("todo", "pin", id)
        call("todo", "archive", id)
        val item = todos.findById(id)!!
        assertTrue(item.archived && item.pinned && !item.completed)
        assertEquals("new", item.title)
        assertTrue(todos.state.value.pendingSyncDeletions.isEmpty())
        assertTrue(call("todo", "list").getValue("items").jsonArray.isEmpty())
        call("todo", "unarchive", id)
        todos.setCompleted(id, true)
        call("todo", "reopen", id)
        assertFalse(todos.findById(id)!!.isDoneBucket)
        call("todo", "delete", id)
        assertTrue(id in todos.state.value.pendingSyncDeletions)
    }

    @Test
    fun notesRestoreWithoutRedeliveryAndClearOnlyLocalNotes() = runBlocking {
        val id = notes.add("Title", "Body", "Amber").id
        notes.archiveCloudCard(id)
        call("note", "update", id, "body" to "updated")
        call("note", "archive", id)
        assertTrue(notes.listActive().isEmpty())
        call("note", "unarchive", id)
        assertEquals("updated", call("note", "read", id).field("body"))
        assertEquals(0, notes.unreadCount())
        assertEquals("invalid_arguments", call("note", "clear").field("status"))
        assertEquals(1, notes.listActive().size)
        call("note", "clear", null, "source" to "local")
        assertTrue(notes.state.value.notes.isEmpty())
        assertTrue(id in notes.state.value.archivedCloudSignalIds)
        notes.restoreCloudCard(id)
        assertTrue(id in notes.state.value.readCloudSignalIds)
    }

    @Test
    fun archivedBotRetainsItsConversationAndInvalidModelIsRejected() = runBlocking {
        val bot = bots.create("编辑", "负责编辑")
        call("bot", "rename", bot.id, "name" to "译者")
        call("bot", "pin", bot.id)
        assertEquals("invalid_arguments", call("bot", "set_model", bot.id, "modelId" to "invalid").field("status"))
        call("bot", "archive", bot.id)
        assertTrue(bots.list().isEmpty())
        assertEquals(bot.id, bots.findByConversationId(bot.conversationId)?.id)
        call("bot", "unarchive", bot.id)
        val restored = bots.list().single()
        assertEquals(bot.conversationId, restored.conversationId)
        assertTrue(restored.pinned && restored.name == "译者")
        assertEquals("deleted", call("bot", "delete", bot.id).field("status"))
        assertNull(bots.findById(bot.id))
    }

    @Test
    fun batchClearPreservesArchivedAndOpenAndCannotApproveInbox() = runBlocking {
        val done = todos.add("done")
        val old = todos.add("archived")
        todos.setCompleted(done.id, true)
        todos.setCompleted(old.id, true)
        todos.update(old.id, archived = true)
        val open = todos.add("open")
        assertEquals("invalid_arguments", call("todo", "clear_completed", open.id).field("status"))
        assertEquals("cleared", call("todo", "clear_completed").field("status"))
        assertEquals(setOf(old.id, open.id), todos.list().map { it.id }.toSet())
        assertEquals(setOf(done.id), todos.state.value.pendingSyncDeletions.keys)
        assertEquals("unsupported", call("inbox", "resolve", "approval").field("status"))
        assertEquals("unsupported", call("storyline", "resume", "x").field("status"))
    }
}

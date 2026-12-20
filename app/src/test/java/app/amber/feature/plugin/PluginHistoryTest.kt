package app.amber.feature.plugin

import android.app.Application
import androidx.room.Room
import app.amber.agent.data.db.AppDatabase
import app.amber.agent.data.db.entity.ConversationCompactEntity
import app.amber.agent.data.db.entity.ConversationEntity
import app.amber.agent.data.db.entity.MessageNodeEntity
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.GenerationChunk
import app.amber.core.ai.GenerationRunSession
import app.amber.core.ai.RunKernel
import app.amber.core.settings.Settings
import app.amber.core.utils.JsonInstant
import app.amber.feature.runtime.ToolInvocationContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PluginHistoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val store by lazy { PluginFileStore(temp.newFolder()) }
    private val db by lazy {
        Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
    }
    private val history by lazy { PluginHistory(store) { db.openHelper.readableDatabase } }
    private val observability = PluginObservabilityStore()
    private val source = mapOf(
        "plugin.json" to """{"id":"notes","name":"Notes","capabilities":{"historyRead":true,"excludeConversationIds":["skip"]},
           "tools":[{"name":"save","script":"scripts/save.js"},{"name":"unsafe","script":"scripts/save.js","host_tools":["file_write"]}],
           "triggers":[{"id":"tick","kind":"heartbeat","entry":"scripts/save.js"}]}""".toByteArray(),
        "scripts/save.js" to "return null;".toByteArray(),
    )
    private val at = LocalDateTime.parse("2026-12-20T10:00:00")
    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject

    @After fun close() = db.close()

    private suspend fun put(id: String, vararg messages: UIMessage, conversation: String = "c") {
        db.messageNodeDao().insert(MessageNodeEntity(id, conversation, 1,
            JsonInstant.encodeToString(messages.map { it.copy(createdAt = at) }), messages.lastIndex))
    }

    @Test fun selectedArchiveAndVoiceRowsHaveStablePaginationAndDisappearAfterDeletion() = runBlocking {
        for (id in listOf("c", "skip")) {
            db.conversationDao().insert(ConversationEntity(id, "a", "title", "[]", 0, 0, "[]", false))
        }
        val user = UIMessage.user("plan\n密码：hidden-password\n验证码 654321\napi_key=hidden-key")
        put("a", UIMessage.user("hidden-branch"), user)
        put("b", UIMessage.assistant("answer").copy(parts = listOf(UIMessagePart.Text("answer"),
            UIMessagePart.Reasoning("hidden-reasoning"), UIMessagePart.Tool("t", "file_write", "hidden-input"))))
        put("s", UIMessage.system("hidden-system"))
        put("x", UIMessage.user("hidden-session"), conversation = "skip")
        put("v", UIMessage.user("realtime").copy(annotations = listOf(UIMessageAnnotation.VoiceCallTranscript("call"))))
        val line = UIMessageAnnotation.VoiceCallSummary.TranscriptLine(Uuid.random(), MessageRole.USER, "cascaded", at)
        put("card", UIMessage.assistant("hidden-card").copy(annotations = listOf(
            UIMessageAnnotation.VoiceCallSummary("other", cascadedTranscript = listOf(line)))))
        db.conversationCompactDao().insert(ConversationCompactEntity(
            "episode", "c", "plan hidden-stale", 1, 0, 1, """["${user.id}"]""", 1, 1, 1, "completed"))
        store.applyPlugin(source)
        val pkg = store.readLivePlugin("notes")
        fun read(method: String, json: String = "{}") = history.read(pkg, method, args(json))
        val page = read("delta")
        assertFalse(page.toString().contains("hidden"))
        assertFalse(page.toString().contains("654321"))
        val all = page["records"]!!.jsonArray
        assertEquals(4, all.size)
        assertEquals(2, all.count { it.jsonObject["role"] == JsonPrimitive("voice_transcript") })
        assertEquals(JsonPrimitive("episode"), read("search", """{"query":"plan"}""")["records"]!!.jsonArray.single().jsonObject["episodeId"])
        val episodeHit = read("search", """{"query":"hidden-stale"}""")["records"]!!.jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), episodeHit["episodeMatch"])
        assertFalse(episodeHit.toString().contains("hidden-stale"))
        assertEquals(JsonPrimitive(4), read("list_days")["days"]!!.jsonArray.single().jsonObject["count"])
        assertEquals(1, read("read_range", """{"fromMs":0,"toMs":2000000000000,"includeArchived":false,"includeVoiceTranscripts":false}""")["records"]!!.jsonArray.size)
        assertTrue(read("delta", """{"excludeConversationIds":["c"]}""")["records"]!!.jsonArray.isEmpty())
        val first = read("delta", """{"limit":2}""")
        assertEquals(JsonPrimitive(true), first["truncated"])
        val second = read("delta", """{"cursor":${first["nextCursor"]}}""")
        assertEquals(all.toList(), first["records"]!!.jsonArray + second["records"]!!.jsonArray)
        assertEquals(JsonPrimitive(false), second["truncated"])
        db.messageNodeDao().deleteById("a")
        assertTrue(read("search", """{"query":"plan"}""")["records"]!!.jsonArray.isEmpty())
        assertTrue(read("search", """{"query":"hidden-stale"}""")["records"]!!.jsonArray.isEmpty())
        assertEquals(3, read("delta")["records"]!!.jsonArray.size)
    }

    @Test fun onlyApprovedCurrentPackageMaySampleHistoryInDryRun() = runBlocking {
        val pkg = store.validateCandidate(source)
        assertNull(history.jsReader(pkg))
        store.applyPlugin(source)
        val stale = requireNotNull(history.jsReader(pkg))
        val engine = object : PluginJsEngine {
            override fun evaluate(scriptBody: String, inputJson: String, timeoutMs: Int, maxOutputChars: Int,
                                  bridge: PluginJsHostBridge): PluginJsEvalOutcome {
                val result = requireNotNull(bridge.readHistory)("delta", """{"limit":1}""")
                assertTrue(args(result).containsKey("coverage"))
                return PluginJsEvalOutcome.Success("""{"wake":true,"mode":"subagent","subagent":{"instructions":"note"}}""", emptyList())
            }
        }
        val events = PluginEventRuntime(store, observability, engine, PluginHttpFetcher(),
            deliver = { _, _ -> fail("dry run delivered") }, conversations = history)
        val preview = events.dryRun(pkg, pkg.manifest.triggers.single(), null)
        assertTrue(preview.getValue("ok").jsonPrimitive.boolean)
        assertTrue(preview["wakeDecision"].toString().contains("history_read"))
        val other = source + ("scripts/save.js" to "return 1;".toByteArray())
        assertNull(history.jsReader(store.validateCandidate(other)))
        store.applyPlugin(other)
        assertTrue(stale("delta", "{}").contains("__error"))
        store.setPluginEnabled("notes", false)
        assertNull(history.jsReader(store.readLivePlugin("notes")))
    }

    @Test fun revokingHistoryInvalidatesReadersAndSubagentToolsImmediately() = runBlocking {
        store.applyPlugin(source)
        val installed = store.listInstalled().single()
        val pkg = installed.pkg
        val events = PluginEventRuntime(store, observability, QuickJsPluginEngine(), PluginHttpFetcher(),
            deliver = { _, _ -> fail("unexpected wake") }, conversations = history)
        val factory = PluginToolFactory(store, observability, AndroidPluginSourceLoader(null, store), events = events)
        val spec = PluginSubagentSpec(instructions = "read")
        val reader = requireNotNull(history.jsReader(pkg))
        val captured = factory.subagentTools(pkg, spec).single { it.name == "history_delta" }
        suspend fun readStatus(): JsonObject {
            val text = events.readTool().execute(args("""{"plugin_id":"notes"}""")).single() as UIMessagePart.Text
            return args(text.text)
        }
        assertTrue(readStatus().getValue("historyGranted").jsonPrimitive.boolean)
        val revision = store.revision.value
        store.setHistoryGranted("notes", false)
        assertTrue(store.revision.value > revision)
        assertFalse(store.isCurrent(installed, "tick"))
        assertFalse(store.canReadHistory(pkg))
        assertFalse(PluginFileStore(store.baseDirectory).canReadHistory(pkg))
        assertNull(history.jsReader(pkg))
        assertTrue(reader("delta", "{}").contains("__error"))
        val status = readStatus()
        assertEquals(JsonPrimitive(true), status["historyRead"])
        assertEquals(JsonPrimitive(false), status["historyGranted"])
        assertEquals(JsonPrimitive(false), status.getValue("status").jsonArray.single().jsonObject["historyGranted"])
        assertEquals(listOf("plugin__notes__save"), factory.subagentTools(pkg, spec).map { it.name })
        val denied = captured.execute(args("{}")).single() as UIMessagePart.Text
        assertEquals(JsonPrimitive(false), args(denied.text)["ok"])

        store.setHistoryGranted("notes", true)
        assertTrue(store.canReadHistory(pkg))
        assertNotNull(history.jsReader(pkg))
        assertEquals(JsonPrimitive(true), readStatus()["historyGranted"])
    }

    @Test fun isolatedKernelReceivesOnlyGrantedToolsAndNoChat() = runBlocking {
        store.applyPlugin(source)
        val pkg = store.readLivePlugin("notes")
        val events = PluginEventRuntime(store, observability, QuickJsPluginEngine(), PluginHttpFetcher(),
            deliver = { _, _ -> fail("nested wake") }, conversations = history)
        val factory = PluginToolFactory(store, observability, AndroidPluginSourceLoader(null, store), events = events)
        val model = Model(modelId = "test-model", displayName = "Test")
        val settings = Settings(chatModelId = model.id, providers = listOf(
            ProviderSetting.OpenAI(name = "test", apiKey = "fake", baseUrl = "https://example.test", models = listOf(model))),
            systemPrompt = "hidden-parent")
        val spec = PluginSubagentSpec(instructions = "save", maxTurns = 10)
        val sessions = mutableListOf<GenerationRunSession>()
        val kernel = object : RunKernel {
            override fun run(session: GenerationRunSession) = flow {
                sessions += session
                emit(GenerationChunk.Messages(session.messages + UIMessage.assistant("ok")))
            }
        }
        runPluginSubagent(pkg, PluginWake(true, "subagent", subagent = spec), factory, settings, kernel)
        val session = sessions.single()
        assertEquals(10, session.maxSteps)
        assertNull(session.conversation)
        assertEquals(ToolInvocationContext.SubAgent, session.invocationContext)
        assertTrue(session.settings.systemPrompt.contains("素材"))
        assertFalse(session.settings.systemPrompt.contains("hidden-parent"))
        assertEquals(setOf("plugin__notes__save", "history_read_range", "history_list_days", "history_search", "history_delta"),
            session.tools.map { it.name }.toSet())
        assertTrue(observability.eventsJson().contains("denied"))
        assertEquals(listOf("plugin__notes__save"), factory.subagentTools(pkg, spec.copy(allowedTools = listOf("plugin_self"))).map { it.name })
        assertTrue(factory.subagentTools(pkg, spec.copy(allowedTools = emptyList())).isEmpty())
    }
}

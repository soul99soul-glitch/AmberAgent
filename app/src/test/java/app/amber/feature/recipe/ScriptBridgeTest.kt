package app.amber.feature.recipe

import app.amber.feature.jscell.JsCellEngine
import app.amber.feature.jscell.JsCellLimits
import app.amber.feature.jscell.JsCellSession
import app.amber.feature.jscell.JsEvalOutcome
import app.amber.feature.runtime.ContentDigest
import app.amber.feature.tools.ToolRegistry
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptBridgeTest {
    private val empty = buildJsonObject {}
    private val script = ScriptPackage("amber.script.v1", "entry", "js", "return amber.call('device_status',null)")

    // Stand in only for the native VM. Host calls, cancellation, result checks and nested routing are real.
    private fun engine(evaluateBody: (String, (String, String) -> String) -> String) = object : JsCellEngine {
        override fun createSession(limits: JsCellLimits, console: (String) -> Unit, callTool: (String, String) -> String) =
            object : JsCellSession {
                override fun evaluate(code: String) = JsEvalOutcome.Completed(evaluateBody(code, callTool))
                override fun close() = Unit
            }
    }

    @Test
    fun bridgeStopsEvenWhenScriptIgnoresHostFailure() = runBlocking {
        for (reason in listOf("denied", "timeout", "device_timeout", "outcome_unknown", "invalid_args")) {
            val calls = mutableListOf<String>()
            val vm = engine { code, call ->
                assertTrue(code.contains("JSON.stringify(a==null?{}:a)"))
                call("device_status", if (reason == "invalid_args") "[]" else "{}")
                call("device_clipboard_write", "{}")
                """{"ok":true}"""
            }
            val result = runScript(script, empty, vm) { name, args ->
                calls += name
                assertEquals(empty, args)
                blockFailure(reason)
            }
            assertEquals(reason, result.stringField("error_code"))
            assertEquals(if (reason == "invalid_args") emptyList() else listOf("device_status"), calls)
        }
    }

    @Test
    fun cancelledEvaluationsReleaseRootQuotaBeforeNativeReturn() = runBlocking {
        val started = java.util.concurrent.CountDownLatch(4)
        val release = java.util.concurrent.CountDownLatch(1)
        val stalled = engine { _, _ ->
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            "null"
        }
        val jobs = List(4) {
            async(kotlinx.coroutines.Dispatchers.Default) {
                runScript(script, empty, stalled) { _, _ -> error("no calls expected") }
            }
        }
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS))
            jobs.forEach { it.cancel() }
            jobs.forEach { it.join() }
            val next = runScript(script, empty, engine { _, _ -> "42" }) { _, _ -> error("no calls expected") }
            assertEquals(JsonPrimitive(42), next["result"])
        } finally { release.countDown() }
    }

    @Test
    fun parallelNestedScriptsShareOnlyTheirOwnDepthAndRejectFurtherCalls() = runBlocking {
        val barrier = CyclicBarrier(2)
        val leaves = AtomicInteger()
        suspend fun walk(last: String): JsonObject {
            val next = mapOf("aa" to "bb", "bb" to "cc", "cc" to "dd", "dd" to last, "ee" to "device_status")
            val records = next.map { (name, target) ->
                val source = "return amber.call('$target',null)"
                val text = Json.encodeToString(ScriptPackage.serializer(),
                    script.copy(name = name, source = source, allow_remote = true))
                RecipeRecord("script:$name", text, ContentDigest.sha256(text))
            }
            val vm = engine { code, call ->
                val target = code.substringAfter("return amber.call('").substringBefore("'")
                if (target == "device_status") barrier.await(5, TimeUnit.SECONDS)
                call(if (target == "device_status") target else "script__$target", "{}")
            }
            val catalog = BlockCatalog(records, ToolRegistry.from(emptyList()), null, true, vm) { name, args ->
                assertEquals("device_status", name)
                assertEquals(empty, args)
                leaves.incrementAndGet()
                buildJsonObject { put("battery", 90) }
            }
            return catalog.call("aa", empty)
        }
        val pair = withTimeout(10_000) { List(2) { async { walk("device_status") } }.awaitAll() }
        pair.forEach { assertEquals(it.toString(), JsonPrimitive(true), it["ok"]) }
        assertEquals("cycle_detected", walk("aa").stringField("error_code"))
        assertEquals("depth_exceeded", walk("ee").stringField("error_code"))
        assertEquals(2, leaves.get())
    }
}

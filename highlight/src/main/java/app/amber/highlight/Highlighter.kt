package app.amber.highlight
import app.amber.highlight.R

import android.content.Context
import com.whl.quickjs.android.QuickJSLoader
import com.whl.quickjs.wrapper.QuickJSArray
import com.whl.quickjs.wrapper.QuickJSContext
import com.whl.quickjs.wrapper.QuickJSObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.amber.highlight.HighlightToken.Token.StringContent
import app.amber.highlight.nativebridge.HighlightNativeSwitch
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class Highlighter(ctx: Context) {
    private val appContext = ctx.applicationContext ?: ctx
    private val executorDelegate = lazy { Executors.newSingleThreadExecutor() }
    private val executor get() = executorDelegate.value

    private val script: String by lazy {
        appContext.resources.openRawResource(R.raw.prism).use {
            it.bufferedReader().readText()
        }
    }

    private val contextDelegate = lazy {
        QuickJSLoader.init()
        QuickJSContext.create().also {
            it.evaluate(script)
        }
    }
    private val context: QuickJSContext get() = contextDelegate.value

    private val highlightFn by lazy {
        context.globalObject.getJSFunction("highlight")
    }

    /** Visible for verification: true only once the QuickJS fallback executor or context is created. */
    val isJvmFallbackInitialized: Boolean
        get() = executorDelegate.isInitialized() || contextDelegate.isInitialized()

    /**
     * Phase 2 Step 2: route through [HighlightNativeSwitch] which gates on
     * `NativePathPrefs.highlight` (default false). When disabled or native
     * fails, the existing QuickJS+Prism JVM path runs unchanged.
     *
     * The diff-sampling JVM call (`samplingRate > 0`) lives inside the
     * Switch's lambda and uses the same [highlightJvm] entry, so a sampled
     * run pays exactly one extra JVM execution — no double-execution in the
     * steady-state non-sampled path.
     */
    suspend fun highlight(code: String, language: String): List<HighlightToken> {
        return withContext(Dispatchers.Default) {
            HighlightNativeSwitch.highlightOrNull(code, language) {
                highlightJvm(code, language)
            } ?: highlightJvm(code, language)
        }
    }

    private suspend fun highlightJvm(code: String, language: String): List<HighlightToken> =
        suspendCancellableCoroutine { continuation ->
            executor.submit {
                var result: Any? = null
                try {
                    result = highlightFn.call(code, language)
                    require(result is QuickJSArray) {
                        "highlight result must be an array"
                    }
                    val tokens = arrayListOf<HighlightToken>()
                    for (i in 0 until result.length()) {
                        when (val element = result[i]) {
                            is String -> tokens.add(
                                HighlightToken.Plain(
                                    content = element,
                                )
                            )

                            is QuickJSObject -> {
                                val json = element.stringify()
                                val token = format.decodeFromString<HighlightToken.Token>(
                                    HighlightTokenSerializer, json
                                )
                                tokens.add(token)
                            }

                            else -> error("Unknown type: ${element::class.java.name}")
                        }
                    }
                    if (continuation.isActive) continuation.resume(tokens)
                } catch (t: Throwable) {
                    t.printStackTrace()
                    if (continuation.isActive) {
                        continuation.resumeWithException(t)
                    }
                } finally {
                    (result as? QuickJSArray)?.release()
                }
            }
        }

    fun destroy() {
        if (!executorDelegate.isInitialized()) return
        executor.submit {
            if (contextDelegate.isInitialized()) {
                context.destroy()
            }
        }.get()
        executor.shutdown()
    }
}

private val format by lazy {
    Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }
}

sealed class HighlightToken {
    data class Plain(
        val content: String,
    ) : HighlightToken()

    @Serializable
    sealed class Token() : HighlightToken() {
        @Serializable
        data class StringContent(
            val content: String,
            val type: String,
            val length: Int,
        ) : Token()

        @Serializable
        data class StringListContent(
            val content: List<String>,
            val type: String,
            val length: Int,
        ) : Token()

        @Serializable
        data class Nested(
            val content: List<Token>,
            val type: String,
            val length: Int,
        ) : Token()
    }
}

object HighlightTokenSerializer : KSerializer<HighlightToken.Token> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("HighlightToken.Token")

    override fun serialize(
        encoder: Encoder,
        value: HighlightToken.Token
    ) {
        // not used
    }

    override fun deserialize(decoder: Decoder): HighlightToken.Token {
        val jsonDecoder = decoder as JsonDecoder
        val jsonObject = jsonDecoder.decodeJsonElement().jsonObject
        val type = jsonObject["type"]?.jsonPrimitive?.content
            ?: error("Missing type field in HighlightToken.Token")
        val length = jsonObject["length"]?.jsonPrimitive?.int
            ?: error("Missing length field in HighlightToken.Token")
        val content = jsonObject["content"]
            ?: error("Missing content field in HighlightToken.Token")

        return when (content) {
            is JsonArray -> {
                val nestedContent = arrayListOf<HighlightToken.Token>()

                content.forEach { part ->
                    if (part is JsonPrimitive) {
                        nestedContent += StringContent(
                            content = part.content,
                            type = type,
                            length = length,
                        )
                    } else if (part is JsonObject) {
                        nestedContent += format.decodeFromJsonElement(
                            HighlightTokenSerializer,
                            part
                        )
                    } else {
                        error("unknown content part type: $content / $part")
                    }
                }

                HighlightToken.Token.Nested(
                    content = nestedContent,
                    type = type,
                    length = length,
                )
            }

            is JsonPrimitive -> {
                val stringContent = content.content
                HighlightToken.Token.StringContent(
                    content = stringContent,
                    type = type,
                    length = length,
                )
            }

            else -> error("Unknown content type: ${content::class.java.name}")
        }
    }
}

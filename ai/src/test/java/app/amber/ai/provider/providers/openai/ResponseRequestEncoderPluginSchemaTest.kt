package app.amber.ai.provider.providers.openai

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelAbility
import app.amber.ai.provider.OpenAIAuthMode
import app.amber.ai.provider.OpenAIBrand
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.TextGenerationParams
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import kotlin.uuid.Uuid

class ResponseRequestEncoderPluginSchemaTest {

    @Test
    fun functionToolsEmitStrictFalseAndPreservePluginSchemaConstraints() {
        val setting = ProviderSetting.OpenAI(
            id = Uuid.random(),
            name = "OpenAI",
            baseUrl = "https://api.openai.com/v1",
            apiKey = "sk-test",
            useResponseApi = true,
            authMode = OpenAIAuthMode.API_KEY,
            brand = OpenAIBrand.OPENAI,
        )
        val model = Model(
            modelId = "gpt-5",
            displayName = "GPT-5",
            abilities = listOf(ModelAbility.TOOL),
        )
        val pluginTool = Tool(
            name = "plugin__demo__summarize",
            description = "Summarize texts",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("texts", buildJsonObject {
                            put("type", "array")
                            put("minItems", 1)
                            put("maxItems", 5)
                            put("items", buildJsonObject { put("type", "string") })
                        })
                        put("trim", buildJsonObject {
                            put("type", "boolean")
                            put("default", true)
                        })
                    },
                    required = listOf("texts"),
                    additionalProperties = false,
                )
            },
            execute = { emptyList() },
        )

        val body = ResponseRequestEncoder.buildRequestBody(
            providerSetting = setting,
            messages = emptyList(),
            params = TextGenerationParams(model = model, tools = listOf(pluginTool)),
            stream = true,
        )

        val encodedTool = body["tools"]!!.jsonArray.single().jsonObject
        assertEquals("function", encodedTool["type"]!!.jsonPrimitive.content)
        assertEquals("plugin__demo__summarize", encodedTool["name"]!!.jsonPrimitive.content)
        assertFalse(encodedTool["strict"]!!.jsonPrimitive.boolean)

        val params = encodedTool["parameters"]!!.jsonObject
        val textsProp = params["properties"]!!.jsonObject["texts"]!!.jsonObject
        assertEquals(1, textsProp["minItems"]!!.jsonPrimitive.int)
        assertEquals(5, textsProp["maxItems"]!!.jsonPrimitive.int)
        assertEquals(true, params["properties"]!!.jsonObject["trim"]!!.jsonObject["default"]!!.jsonPrimitive.boolean)
    }
}

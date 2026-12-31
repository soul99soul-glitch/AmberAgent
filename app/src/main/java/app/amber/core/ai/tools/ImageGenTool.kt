package app.amber.core.ai.tools

import kotlinx.serialization.json.*
import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.provider.*
import app.amber.ai.ui.ImageAspectRatio
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.settings.Settings
import app.amber.core.settings.getCurrentImageGenerationModel
import app.amber.core.settings.findProvider
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.repository.ImageGenerationRepository
import kotlin.uuid.Uuid

private fun String.shortImageName() = substringAfterLast('/').lowercase()
    .filter(Char::isLetterOrDigit).removePrefix("gemini")

private fun Settings.keyedImageModels(): List<Model> = providers.filter { it.enabled }.flatMap { provider ->
    provider.models.filter { model ->
        if (model.type != ModelType.IMAGE) return@filter false
        val effective = model.providerOverwrite ?: provider
        effective.enabled && when (effective) {
            is ProviderSetting.Google -> effective.authMode == GoogleAuthMode.API_KEY && effective.apiKey.isNotBlank()
            is ProviderSetting.OpenAI -> effective.authMode == OpenAIAuthMode.API_KEY && effective.apiKey.isNotBlank()
            else -> false
        }
    }
}

internal fun Settings.resolveImageModel(requested: String?): Model {
    val name = requested.orEmpty().trim()
    val available = keyedImageModels()
    val default = getCurrentImageGenerationModel()
    if (name.isEmpty()) {
        if (default != null && available.any { it.id == default.id }) return default
        // Preserve credential-backed default routes such as Codex OAuth and Vertex.
        val provider = default?.findProvider(providers)
        if (default != null && provider?.hasUsableAuth() == true &&
            providers.any { it.enabled && default in it.models } &&
            ((provider is ProviderSetting.OpenAI && provider.authMode == OpenAIAuthMode.CODEX_OAUTH) ||
                (provider is ProviderSetting.Google && provider.vertexAI && provider.useServiceAccount))) return default
    } else {
        val exact = available.filter { it.modelId.equals(name, true) || it.id.toString() == name }
        val matches = exact.ifEmpty {
            val short = name.shortImageName()
            available.filter { short.isNotBlank() && (it.modelId.shortImageName() == short || it.displayName.shortImageName() == short) }
        }
        matches.singleOrNull()?.let { return it }
        matches.firstOrNull { it.id == default?.id }?.let { return it }
    }
    val choices = available.joinToString { it.modelId }.ifEmpty { "无" }
    error("生图模型未配置、未启用、缺少 API Key 或名称不唯一。可用生图模型：$choices")
}

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

internal fun requestedImageReferences(args: JsonObject): List<ImageReference> {
    val entries = args["reference_images"]
    require(entries == null || entries is JsonArray) { "reference_images must be an array" }
    val requested = entries.orEmpty().map { item ->
        when (item) {
            is JsonObject -> ImageReference(
                requireNotNull(item.text("source") ?: item.text("url")) { "Missing reference source" },
                item.text("label") ?: item.text("role") ?: item.text("description").orEmpty(),
            )
            is JsonPrimitive -> {
                require(item.isString && item.content.isNotBlank()) { "Invalid reference image" }
                ImageReference(item.content.trim())
            }
            else -> error("Invalid reference image")
        }
    }.toMutableList()
    args.text("source_image_url")?.let { requested.add(ImageReference(it)) }
    if (requested.isEmpty() && args.text("mode") == "edit") requested.add(ImageReference("attached"))
    return requested
}

internal suspend fun imageReferences(
    args: JsonObject,
    history: suspend () -> List<UIMessage>,
    legacyAttachment: suspend () -> String?,
): List<ImageReference> {
    val requested = requestedImageReferences(args)
    var cached: List<UIMessage>? = null
    suspend fun messages() = cached ?: history().also { cached = it }
    val resolved = mutableListOf<ImageReference>()
    for (ref in requested) {
        val sources = when (ref.source) {
            "attached", "latest" -> listOfNotNull(messages().attachmentSources().lastOrNull() ?: legacyAttachment())
            "all_attached" -> messages().attachmentSources()
            "latest_generated" -> listOfNotNull(messages().latestGeneratedSource())
            else -> listOf(ref.source)
        }
        require(sources.isNotEmpty()) { "当前会话找不到参考图：${ref.source}" }
        for (source in sources) {
            require(!source.startsWith("data:", true) && !source.startsWith("base64,", true)) {
                "请使用图片 URI 或快捷引用，不接受 base64"
            }
            if (ref.label.isBlank() && resolved.any { it.source == source }) continue
            resolved.add(ref.copy(source = source))
        }
    }
    return resolved
}

fun createImageGenTool(
    conversationId: Uuid,
    settingsStore: SettingsAggregator,
    imageGenerationRepository: ImageGenerationRepository,
    imageHistory: suspend (Uuid) -> List<UIMessage> = { emptyList() },
    sourceImageResolver: suspend (conversationId: Uuid) -> String? = { null },
): Tool {
    val editCapable = imageGenerationRepository.currentModelSupportsImageEdit() ||
        settingsStore.settingsFlow.value.keyedImageModels().any(imageGenerationRepository::supportsEdit)
    val description = buildString {
        append(
            """
            Generate photographic, painted, illustrated, or otherwise textured
            raster imagery from a text prompt using the user's configured
            image-generation model. Best fits: landscapes, portraits, photo-
            realistic scenes, paintings (oil / watercolor / ink), concept art,
            illustrations, posters, book / album covers, wallpapers, character
            art, food photography, product mockups — anything where the value
            of the result depends on visual depth, lighting, texture, or
            aesthetic richness that vector code cannot fake. For purely
            structural visualizations — flowcharts, architecture diagrams,
            org charts, sequence / class / state diagrams, mind maps,
            schematics, simple line-art logos, math / data plots — prefer
            emitting an SVG show-widget block instead, since precision and
            editability matter more than visual richness there. (You CAN
            still call this tool for those if the user explicitly asks for
            an artistic / painted / textured rendering of structural content
            — they want art, not a clean diagram.) Prefer detailed English
            prompts that specify subject, style, composition, lighting, and
            mood — image models follow them more reliably. Generated images
            are bound to this conversation; deleting the conversation removes
            them. The user sees them inline and can save / share via
            long-press.
            """.trimIndent().replace("\n", " ")
        )
        if (editCapable) {
            append(
                " " +
                    "To modify an image, use mode=\"edit\" with the modification as the prompt. " +
                    "Omit source_image_url to use the user's latest local image attachment, or pass an " +
                    "exact path or MediaStore URI returned by a capture, workspace, or media tool."
            )
        }
    }
    return Tool(
        name = "generate_image",
        description = description,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("prompt", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Detailed description of the desired image. Include subject, style, composition, lighting, mood. For edits: describe the modification."
                        )
                    })
                    put("aspect_ratio", buildJsonObject {
                        put("type", "string")
                        put(
                            "enum",
                            buildJsonArray { ImageAspectRatio.entries.forEach { add(it.ratio) } }
                        )
                        put("description", "Image aspect ratio. Default 1:1 (square).")
                    })
                    putJsonObject("model") {
                        put("type", "string")
                        put("description", "Optional configured image model ID or short name, for this invocation only.")
                    }
                    putJsonObject("resolution") {
                        put("type", "string")
                        putJsonArray("enum") { add("1K"); add("2K"); add("4K") }
                    }
                    if (editCapable) putJsonObject("reference_images") {
                        put("type", "array")
                        put("description", "Ordered references imply edit. Use attached/latest, all_attached, latest_generated, persona (when enabled), an image URI from this chat, a controlled file path or HTTPS URL. Never paste base64. Label each image's role. Gemini max 14, Qwen 3.0 max 3, Qwen 3.5/2.1 max 10.")
                        putJsonObject("items") {
                            putJsonArray("anyOf") {
                                add(buildJsonObject { put("type", "string") })
                                add(buildJsonObject {
                                    put("type", "object")
                                    putJsonObject("properties") {
                                        for (name in listOf("source", "url", "label", "role", "description")) {
                                            putJsonObject(name) { put("type", "string") }
                                        }
                                    }
                                })
                            }
                        }
                    }
                    put("count", buildJsonObject {
                        put("type", "integer")
                        put("minimum", 1)
                        put("maximum", 4)
                        put("description", "Number of variants to generate, 1-4. Default 1. Only request multiple variants when the user explicitly asks for choices.")
                    })
                    if (editCapable) {
                        put("mode", buildJsonObject {
                            put("type", "string")
                            put(
                                "enum",
                                buildJsonArray { add("create"); add("edit") }
                            )
                            put(
                                "description",
                                "create (default) generates a new image; edit modifies the image from the user's latest message."
                            )
                        })
                        put("source_image_url", buildJsonObject {
                            put("type", "string")
                            put(
                                "description",
                                "Image path or content URI for mode=edit. Qwen Image and Bailian also accept a public HTTPS image URL. If omitted the app resolves the latest local image attachment."
                            )
                        })
                    }
                },
                required = listOf("prompt")
            )
        },
        execute = { args ->
            val obj = args.jsonObject
            val prompt = obj["prompt"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            require(prompt.isNotEmpty()) { "prompt is required and must not be blank" }
            val aspectRatio = ImageAspectRatio.parse(obj.text("aspect_ratio"))
            val resolution = obj.text("resolution")?.uppercase()
            require(resolution == null || resolution in setOf("1K", "2K", "4K")) { "resolution must be 1K, 2K or 4K" }
            val count = (obj["count"]?.jsonPrimitive?.intOrNull ?: 1).coerceIn(1, 4)
            val model = settingsStore.settingsFlow.value.resolveImageModel(obj.text("model"))
            val refs = imageReferences(obj, { imageHistory(conversationId) }, { sourceImageResolver(conversationId) })
            val mode = if (refs.isNotEmpty()) ImageGenerationMode.EDIT else ImageGenerationMode.CREATE
            val sourceImageUrl = refs.firstOrNull()?.source
            val files = imageGenerationRepository.generateForConversation(
                modelId = model.id,
                prompt = prompt,
                aspectRatio = aspectRatio,
                numOfImages = count,
                conversationId = conversationId,
                mode = mode,
                referenceImages = refs,
                resolution = resolution,
            ).getOrThrow()

            // Build output: Image parts first (so the timeline renders cards
            // up top) followed by a single Text summary so the main chat model
            // has a structured handle on the result for its follow-up reply.
            val parts = mutableListOf<UIMessagePart>()
            files.forEach { saved ->
                parts.add(
                    UIMessagePart.Image(
                        url = "file://${saved.file.absolutePath}",
                        metadata = buildJsonObject {
                            put("source", "generate_image")
                            put("mode", mode.name)
                            put("prompt", prompt)
                            put("aspect_ratio", aspectRatio.name)
                            put("model", saved.modelDisplayName)
                            if (mode == ImageGenerationMode.EDIT && sourceImageUrl != null) {
                                put("edit_source_url", sourceImageUrl)
                            }
                        }
                    )
                )
            }
            val summary = buildJsonObject {
                put("status", "ok")
                put("count", files.size)
                put("model", model.displayName)
                put("actual_model", model.modelId)
                put("actual_aspect_ratio", files.first().actualAspectRatio ?: aspectRatio.ratio)
                put("actual_resolution", files.first().resolution)
                put("actual_size", files.first().actualSize)
                putJsonArray("image_uris") { files.forEach { add("file://${it.file.absolutePath}") } }
                put("prompt", prompt)
                put("aspect_ratio", aspectRatio.name)
                put("mode", mode.name)
                if (mode == ImageGenerationMode.EDIT && sourceImageUrl != null) {
                    put("edit_source_url", sourceImageUrl)
                }
                put(
                    "edit_hint",
                    """改本批最后一张生成图用 {"reference_images":["latest_generated"]}。""" +
                        "指定某张时，在 reference_images 中传 image_uris 里对应的 URI。" +
                        "latest 指用户附图，改生成图时勿依赖默认附件。"
                )
            }
            parts.add(UIMessagePart.Text(summary.toString()))
            parts
        }
    )
}

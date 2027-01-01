package app.amber.core.ai.tools

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.LocaleList
import app.amber.agent.BuildConfig
import app.amber.core.automation.display.*
import app.amber.feature.subagent.EXTENDED_SUB_AGENT_OUTPUT_BUDGET_CHARS
import app.amber.feature.subagent.EXTENDED_SUB_AGENT_TIMEOUT_MS
import app.amber.feature.voice.TtsEngineProfile
import app.amber.ai.core.InputSchema
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.jev.JevMode
import app.amber.core.jev.JevPurpose
import app.amber.core.memory.model.ResidentMemoryBudget
import app.amber.core.settings.*
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.utils.appLocale
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.macgateway.DeviceToolConsentState
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.tools.LocalHeartbeatTools
import app.amber.feature.voice.VoiceSettingsStore
import app.amber.feature.voice.CustomVocabularyBuilder
import app.amber.feature.voice.MediaAsrMode
import app.amber.feature.voice.VoiceCallInterruptMode
import app.amber.feature.voice.withRealtimeOption
import app.amber.feature.macgateway.PeerDirectRouter
import app.amber.feature.plugin.safePluginText
import kotlinx.serialization.json.*
import kotlin.uuid.Uuid

private val domains = listOf("settings", "models", "providers", "search", "memory", "voice_tts", "sync",
    "proactive", "notifications", "execution", "permissions", "extensions", "persona_bots", "cloud", "virtual_display")
private val heartbeatKeys = setOf("enabled", "check_in_enabled", "check_in_prompt", "interval_minutes", "check_in_interval_minutes",
    "quiet_hours_enabled", "quiet_start", "quiet_end", "daily_budget", "battery_guard_percent", "require_charging")

private class ResidentBudgetLocked : Exception()

internal class AppConfigTool(
    private val context: Context,
    private val store: SettingsAggregator,
    private val voice: VoiceSettingsStore,
    private val bots: SpecialistBotStore,
    private val providerTools: List<Tool>,
    private val heartbeat: LocalHeartbeatTools? = null,
    private val gateway: MacGatewayRepository? = null,
    private val plugins: List<Tool> = emptyList(),
) {
    fun tool() = Tool(
        name = "app_config",
        description = """
            list_domains or get(domain) for current values and keys. set(domain,key,value) writes one key.
            Models use enabled model UUIDs, reasoning levels by name (follow = inherit for task levels).
            For providers set enabled/name with id. Use provider_config_apply for credentials, never echo secrets.
            For extensions set mcpEnabled with server id or pluginEnabled with plugin id. voice_tts customVocabulary uses one term per line.
            voice_tts.mediaAsrMode for audio/video attachments accepts online_first (default), local_first or local_only (no audio upload).
            voice_tts.asrMode for cascaded calls accepts on_device_preferred, gemini_transcribe_live or qwen_audio_4_asr.
            voice_tts lists ttsProfiles for activeTtsProfileId. extensions.subAgentModelPool takes an array of enabled chat model UUIDs.
            extensions.subAgentMaxTurns (2–8), subAgentOutputBudgetChars (8000–200000). memory.contextCompactionEnabled and contextCompactionNotifyOnly are mutually exclusive.
            memory.residentBudget is a soft limit for core memory, separate from dynamic recall. Set an integer or "default". Only the user can lock or unlock it.
            virtual_display controls windowMode (FLOATING or DOCKED), screenOff and autoMute. proactive.interval_minutes schedules checks, check_in_interval_minutes spaces greetings.
            sync collaboration controls device access, clipboard enables clipboard sharing. LAN is automatic with OS permission.
            persona_bots upsert(name,instructions[,id,tagline]) or delete(id).
            Enabling auto-approval or disabling smart risk review requires explicit user confirmation.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(buildJsonObject {
                for (field in listOf("action", "domain", "key", "id", "name", "instructions", "tagline")) {
                    put(field, buildJsonObject { put("type", "string") })
                }
                put("value", buildJsonObject {
                    put("anyOf", buildJsonArray {
                        for (kind in listOf("boolean", "number", "string")) add(buildJsonObject { put("type", kind) })
                        add(buildJsonObject {
                            put("type", "array")
                            putJsonObject("items") { put("type", "string") }
                        })
                    })
                })
            }, required = listOf("action"), additionalProperties = false)
        },
        execute = { input -> controlResult { run(input.jsonObject) } },
    )

    private suspend fun run(args: JsonObject): JsonObject {
        val action = args.field("action")
        if (action == "list_domains") return buildJsonObject { put("domains", JsonArray(domains.map { JsonPrimitive(it) })) }
        val unsupported = statusResult("unsupported")
        val domain = args.field("domain")?.takeIf { it in domains } ?: return unsupported
        val key = args.field("key")
        val id = args.field("id")
        if ("id" in args && id.isNullOrBlank()) return statusResult("invalid_arguments")
        if (domain == "extensions" && key in setOf("servers", "plugins", "pluginHash") && action != "get") return unsupported
        val before = snapshot(domain, id) ?: return unsupported
        if (action == "get") {
            if (key != null && key !in before) return unsupported
            return buildJsonObject {
                put("status", "ok")
                put("domain", domain)
                put("value", key?.let { before.getValue(it) } ?: before)
            }
        }
        var target = id
        val requested = if (domain == "memory" && key == "residentBudget" && args["value"] == JsonPrimitive("default")) {
            JsonPrimitive(ResidentMemoryBudget.DEFAULT)
        } else args["value"]
        if (domain != "persona_bots" && (action !in setOf("set", "upsert") || key == null ||
                args.keys.any { it !in setOf("action", "domain", "key", "value", "id") })) return unsupported
        if (domain == "extensions" && key == "subAgentModelPool") {
            val ids = requireNotNull(args["value"] as? JsonArray).map {
                require(it is JsonPrimitive && it.isString)
                Uuid.parse(it.content)
            }
            require(ids.distinct().size == ids.size)
            store.update { settings ->
                require(ids.all { settings.enabledModel(it)?.type == app.amber.ai.provider.ModelType.CHAT })
                val runtime = settings.agentRuntime
                settings.copy(agentRuntime = runtime.copy(subAgent = runtime.subAgent.copy(modelPool = ids)))
            }
        } else if (domain == "persona_bots") {
            if (args.keys.any { it !in setOf("action", "domain", "id", "name", "instructions", "tagline") }) return unsupported
            if (action == "delete" && args.keys != setOf("action", "domain", "id")) return unsupported
            when (action) {
                "upsert" -> {
                    val name = args.field("name")
                    val instructions = args.field("instructions")
                    val tagline = args.field("tagline")
                    require(name != null || instructions != null || tagline != null)
                    target = if (id == null) bots.create(requireNotNull(name), requireNotNull(instructions), tagline = tagline.orEmpty()).id
                    else bots.update(id, name = name, instructions = instructions, tagline = tagline)?.id ?: return statusResult("not_found")
                }
                "delete" -> if (bots.delete(requireNotNull(id)) == null) return statusResult("not_found")
                else -> return unsupported
            }
        } else {
            if (key == null) return unsupported
            if (domain == "permissions" && key in setOf("microphone", "camera", "location", "notifications", "accessibility", "contacts")) {
                return statusResult("requires_user_action")
            }
            if (key !in before) return unsupported
            val value = requested as? JsonPrimitive ?: return statusResult("invalid_arguments")
            require(value != JsonNull)
            when (domain) {
                "permissions" -> {
                    if (key == "smartRiskReview" && value.flag() && !store.settingsFlow.value.canEnableReview()) {
                        return statusResult("jev_not_ready")
                    }
                    store.update { it.patchSetting(domain, key, value, id) }
                }
                "providers" -> {
                    if (key !in setOf("name", "enabled") || id == null || providerTools.none { it.name == TOOL_PROVIDER_CONFIG_APPLY }) return unsupported
                    if (key == "enabled") value.flag() else require(value.isString && value.content.isNotBlank())
                    val result = invoke(providerTools, TOOL_PROVIDER_CONFIG_APPLY, buildJsonObject {
                        put("provider_id", id)
                        put(key, value)
                    })
                    if (result.field("status") != "ok") return statusResult("failed")
                }
                "extensions" -> if (key == "pluginEnabled") {
                    val name = if (value.flag()) "plugin_enable" else "plugin_disable"
                    if (plugins.none { it.name == name }) return unsupported
                    val result = invoke(plugins, name, buildJsonObject {
                        put("id", requireNotNull(id))
                        put("expected_hash", before.getValue("pluginHash"))
                    })
                    if (result["ok"] != JsonPrimitive(true)) return statusResult("failed")
                } else store.update { it.patchSetting(domain, key, value, id) }
                "virtual_display" -> if (key == "windowMode") {
                    store.update { it.patchSetting(domain, key, value, id) }
                } else {
                    val enabled = value.flag()
                    if (enabled && (!BuildConfig.PHONE_USE_VIRTUAL_DISPLAY_ALLOWED ||
                            VirtualDisplayProbeStore(context).compatibility() != VirtualDisplayCompatibility.VERIFIED ||
                            !isPhoneUseVirtualDisplayEnabled(context))
                    ) return statusResult("requires_user_action")
                    val runs = VirtualDisplayRunRegistry.activeRuns.value.values
                    when (key) {
                        "screenOff" -> {
                            setPhoneUseVirtualDisplayScreenOffEnabled(context, enabled)
                            if (!enabled) runs.forEach { it.restoreMainDisplayPower("setting_disabled") }
                        }
                        "autoMute" -> {
                            setPhoneUseVirtualDisplayAutoMuteEnabled(context, enabled)
                            runs.forEach { it.setAudioMuted(enabled) }
                        }
                        else -> return unsupported
                    }
                }
                "voice_tts" -> if (key == "activeTtsProfileId") {
                    require(value.isString && (value.content == TtsEngineProfile.SYSTEM_PROFILE_ID ||
                        voice.current.profiles.any { it.id == value.content }))
                    voice.selectActiveTtsProfile(value.content)
                } else voice.update {
                    when (key) {
                        "autoReadout" -> it.copy(autoReadout = value.flag())
                        "speakerPrivacy" -> it.copy(speakerPrivacy = value.flag())
                        "mediaAsrMode" -> it.copy(mediaAsrMode = MediaAsrMode.valueOf(value.content.trim().uppercase()))
                        "callInterruptMode" -> it.copy(callInterruptMode = VoiceCallInterruptMode.valueOf(value.content.uppercase()))
                        "showLiveTranscriptInCall" -> it.copy(showLiveTranscriptInCall = value.flag())
                        "customVocabulary" -> {
                            require(value.isString)
                            val terms = value.content.lines().filter { term -> term.isNotBlank() }
                            val clean = CustomVocabularyBuilder.sanitize(terms)
                            require(clean.size == terms.size)
                            it.copy(customVocabulary = clean)
                        }
                        "speechSpeed" -> it.withActiveSpeechSpeed(value.number(0.5, 2.0))
                        "dashScopeSemanticVad" -> it.withRealtimeOption(key, value.flag().toString())
                        else -> {
                            require(value.isString)
                            it.withRealtimeOption(key, value.content)
                        }
                    }
                }
                "sync", "cloud" -> {
                    val repo = gateway ?: return unsupported
                    val pairing = repo.state.value
                    if (pairing.connection == null) return statusResult("not_connected")
                    val ok = when (key) {
                        "lanDirect" -> return if (!PeerDirectRouter.hasLocalNetworkPermission(context))
                            statusResult("requires_user_action") else unsupported
                        "clipboard", "collaboration" -> {
                            val enabled = value.flag()
                            if (key == "collaboration" && enabled && !PeerDirectRouter.hasLocalNetworkPermission(context)) {
                                return statusResult("requires_user_action")
                            }
                            if (key == "clipboard" && enabled && !repo.deviceToolConsent.value.enabled) {
                                return statusResult("requires_collaboration")
                            }
                            repo.updateDeviceToolConsent {
                                if (key == "clipboard") it.withClipboardConsent(enabled)
                                else it.copy(enabled = enabled)
                            }
                            true
                        }
                        "chat" -> repo.setCloudChatSyncEnabled(value.flag(), pairing.generation)
                        "memory" -> repo.setCloudFullMemorySyncEnabled(value.flag(), pairing.generation)
                        "dialogue" -> repo.setCloudDialogueEnabled(value.flag(), pairing.generation)
                        else -> return unsupported
                    }
                    if (!ok || pairing.generation != repo.state.value.generation) return statusResult("failed")
                }
                "proactive" -> {
                    val result = invoke(heartbeat?.getTools().orEmpty(), "proactive_checkin_configure", buildJsonObject { put(key, value) })
                    if (result.field("status") != "updated") return statusResult("invalid_arguments")
                }
                "memory" -> {
                    if (key.startsWith("residentBudget") && key != "residentBudget") return unsupported
                    try {
                        store.update { it.patchSetting(domain, key, value, id) }
                    } catch (_: ResidentBudgetLocked) {
                        return statusResult("locked")
                    }
                }
                "settings" -> if (key == "language") {
                    if (Build.VERSION.SDK_INT < 33) return statusResult("requires_user_action")
                    require(value.content in setOf("system", "en", "zh-CN", "zh-TW", "ja", "ko", "ru"))
                    context.getSystemService(LocaleManager::class.java).applicationLocales =
                        LocaleList.forLanguageTags(value.content.takeUnless { it == "system" }.orEmpty())
                } else store.update { it.patchSetting(domain, key, value, id) }
                else -> store.update { it.patchSetting(domain, key, value, id) }
            }
        }
        val after = snapshot(domain, target) ?: return statusResult("failed")
        val effective = when (domain) {
            "virtual_display" -> if (key == "autoMute" || (key == "screenOff" && args["value"] == JsonPrimitive(false))) "immediate" else "next_run"
            "voice_tts" -> if (key in setOf("speakerPrivacy", "autoReadout", "mediaAsrMode")) "immediate" else "next_call"
            "settings", "notifications", "proactive", "sync", "cloud" -> "immediate"
            else -> "next_turn"
        }
        return buildJsonObject {
            val actual = key?.let { after[it] }
            val matched = actual == requested || (actual is JsonPrimitive && requested is JsonPrimitive &&
                (actual.content.equals(requested.content, true) ||
                    (actual.doubleOrNull != null && actual.doubleOrNull == requested.doubleOrNull)))
            put("status", if (key != null && !matched) "mismatch" else "ok")
            put("before", before)
            put("after", after)
            put("effective", effective)
        }
    }

    private suspend fun snapshot(domain: String, id: String?): JsonObject? {
        val s = store.settingsFlow.value
        val runtime = s.agentRuntime
        val display = s.displaySetting
        return buildJsonObject {
            when (domain) {
                "settings" -> {
                    val language = if (Build.VERSION.SDK_INT >= 33) context.getSystemService(LocaleManager::class.java)
                        .applicationLocales.toLanguageTags().ifEmpty { "system" } else context.appLocale().toLanguageTag()
                    put("language", language)
                    put("theme", display.amberBaseFamily)
                    put("font", display.chatFontFamily.name)
                    put("fontSizeRatio", display.fontSizeRatio)
                    put("sendOnEnter", display.sendOnEnter)
                    put("replyDeliveryMode", display.replyDeliveryMode.name)
                    put("showThinkingContent", display.showThinkingContent)
                    put("showModelName", display.showModelName)
                    put("enableAutoScroll", display.enableAutoScroll)
                    put("enableMessageGenerationHapticEffect", display.enableMessageGenerationHapticEffect)
                    put("showUserAvatar", display.showUserAvatar)
                    put("showAssistantBubble", display.showAssistantBubble)
                    put("showMessageJumper", display.showMessageJumper)
                    put("codeBlockAutoWrap", display.codeBlockAutoWrap)
                    put("showLineNumbers", display.showLineNumbers)
                    put("enableVolumeKeyScroll", display.enableVolumeKeyScroll)
                    put("textWeight", display.textWeight.name)
                    put("agentBubbleWidthMode", display.agentBubbleWidthMode.name)
                }
                "models" -> {
                    for (slot in providerModelSlotDefinitions()) put(slot.jsonKey, slot.idOf(s).toString())
                    put("reasoning", s.reasoningLevel.name)
                    put("voiceReasoning", s.taskModels.voice?.name ?: "follow")
                    put("compressionReasoning", s.taskModels.compression?.name ?: "follow")
                    put("visionReasoning", s.taskModels.vision?.name ?: "follow")
                }
                "providers" -> {
                    if (providerTools.none { it.name == TOOL_PROVIDER_CONFIG_STATUS }) return null
                    val result = invoke(providerTools, TOOL_PROVIDER_CONFIG_STATUS, buildJsonObject {
                        if (id != null) put("provider_id", id)
                    })
                    val profiles = result.getValue("providers").jsonArray.map { item ->
                        val p = item.jsonObject
                        buildJsonObject {
                            for (field in listOf("id", "name", "enabled")) put(field, p.getValue(field))
                            put("configured", p.getValue("auth_usable"))
                            put("writable", false)
                            put("credentialRef", "provider/" + p.field("id"))
                            put("lastUpdatedAt", JsonNull)
                        }
                    }
                    if (id == null) put("providers", JsonArray(profiles))
                    else profiles.singleOrNull()?.forEach { (k, v) -> put(k, v) }
                }
                "virtual_display" -> {
                    put("windowMode", runtime.virtualDisplayWindowMode.name)
                    put("screenOff", isPhoneUseVirtualDisplayScreenOffEnabled(context))
                    put("autoMute", isPhoneUseVirtualDisplayAutoMuteEnabled(context))
                }
                "voice_tts" -> with(voice.current) {
                    put("activeTtsProfileId", safePluginText(activeTtsProfile().id))
                    putJsonArray("ttsProfiles") {
                        for (profile in listOf(TtsEngineProfile.systemDefault()) + profiles) {
                            add(buildJsonObject {
                                put("id", safePluginText(profile.id))
                                put("name", safePluginText(profile.name))
                            })
                        }
                    }
                    put("autoReadout", autoReadout)
                    put("speakerPrivacy", speakerPrivacy)
                    put("speechSpeed", activeSpeechSpeed)
                    put("callInterruptMode", callInterruptMode.name)
                    put("mediaAsrMode", mediaAsrMode.name.lowercase())
                    put("asrMode", asrMode.name.lowercase())
                    put("callEngineMode", callEngineMode.name)
                    put("geminiLiveModel", geminiLiveModel.id)
                    put("geminiLiveVoice", geminiLiveVoice.wireId)
                    put("geminiVoiceBaseUrl", geminiVoiceBaseUrl)
                    put("dashScopeModel", dashScopeVoice.model)
                    put("dashScopeVoice", dashScopeVoice.voice)
                    put("dashScopeRegion", dashScopeVoice.region)
                    put("dashScopeWorkspaceId", dashScopeVoice.workspaceId)
                    put("dashScopeBaseUrl", dashScopeVoice.baseUrl)
                    put("dashScopeSemanticVad", dashScopeVoice.semanticVad)
                    put("showLiveTranscriptInCall", showLiveTranscriptInCall)
                    put("customVocabulary", CustomVocabularyBuilder.sanitize(customVocabulary).joinToString("\n"))
                }
                "memory" -> {
                    put("contextCompactionEnabled", runtime.contextCompaction.enabled)
                    put("contextCompactionNotifyOnly", runtime.contextCompaction.notifyOnly)
                    put("core", runtime.enableCoreMemory)
                    put("short_term", runtime.enableShortTermMemory)
                    put("long_term", runtime.enableLongTermMemory)
                    put("recentChats", runtime.enableRecentChatsReference)
                    val recall = runtime.memoryRecall
                    put("residentBudget", recall.effectiveResidentBudget)
                    put("residentBudgetEffective", recall.effectiveResidentBudget)
                    put("residentBudgetDefault", ResidentMemoryBudget.DEFAULT)
                    put("residentBudgetPresets", JsonArray(ResidentMemoryBudget.presets.map { JsonPrimitive(it) }))
                    put("residentBudgetMin", ResidentMemoryBudget.range.first)
                    put("residentBudgetMax", ResidentMemoryBudget.range.last)
                    put("residentBudgetReset", "default")
                    put("residentBudgetLocked", recall.residentBudgetLocked)
                    put("maxItems", recall.maxItems)
                    put("maxPromptChars", recall.maxPromptChars)
                    put("debug", recall.debug)
                    put("extractionEnabled", runtime.memoryWorker.extractionEnabled)
                    put("dreamMaintenanceEnabled", runtime.memoryWorker.dreamMaintenanceEnabled)
                    put("maxDailyRuns", runtime.memoryWorker.maxDailyRuns)
                    put("dreamMaxDailyRuns", runtime.memoryWorker.dreamMaxDailyRuns)
                    put("runOnlyOnIdle", runtime.memoryWorker.runOnlyOnIdle)
                    put("runOnlyOnCharging", runtime.memoryWorker.runOnlyOnCharging)
                    put("autoApplyMaintenance", runtime.memoryWorker.autoApplyMaintenance)
                }
                "search" -> {
                    put("enabled", s.enableWebSearch)
                    put("bing", s.searchBuiltinBingEnabled)
                    put("duckDuckGo", s.searchBuiltinDuckDuckGoEnabled)
                    put("googleWebViewFallback", s.searchGoogleWebViewFallbackEnabled)
                }
                "sync", "cloud" -> {
                    val state = gateway?.state?.value ?: return null
                    if (domain == "cloud") {
                        put("paired", state.connection != null)
                        put("dialogue", state.cloudDialogueEnabled)
                    } else {
                        val consent = gateway.deviceToolConsent.value
                        put("collaboration", consent.enabled)
                        put("clipboard", consent.enabled && consent.clipboard)
                        put("lanDirect", gateway.peerDirectConnectedPeerIds.value.isNotEmpty())
                        put("chat", state.cloudChatSyncEnabled)
                        put("memory", state.cloudFullMemorySyncEnabled)
                    }
                }
                "proactive" -> {
                    val tools = heartbeat?.getTools() ?: return null
                    invoke(tools, "proactive_checkin_status", buildJsonObject {}).forEach { (k, v) -> if (k in heartbeatKeys) put(k, app.amber.feature.plugin.redactPluginData(v)) }
                }
                "notifications" -> {
                    put("liveStatus", runtime.enableLiveStatusNotification)
                    put("hideSensitive", runtime.hideSensitiveLiveStatus)
                    put("message", display.enableNotificationOnMessageGeneration)
                }
                "permissions" -> {
                    put("autoApprove", runtime.autoApproveAllToolCalls)
                    put("autoApproveHighRisk", runtime.autoApproveHighRiskToolCalls)
                    put("smartRiskReview", runtime.smartRiskReviewEnabled)
                }
                "execution" -> {
                    put("keepAlive", runtime.keepGenerationAliveInBackground)
                    put("maxToolLoopSteps", runtime.maxToolLoopSteps)
                    put("generationRetryEnabled", runtime.generationRetry.enabled)
                    put("generationRetryMaxRetries", runtime.generationRetry.maxRetries)
                    put("terminalInstallTimeoutMs", runtime.terminalInstallTimeoutMs)
                    put("subAgentTimeoutMs", runtime.subAgent.timeoutMs)
                    put("modelCouncilTotalTimeoutMs", runtime.modelCouncil.totalTimeoutMs)
                }
                "extensions" -> {
                    put("jevEnabled", s.jev.enabled)
                    put("jevModel", s.jev.modelFor(s.jev.apiMode)?.let(::safePluginText) ?: "default")
                    put("subAgentMaxTurns", runtime.subAgent.maxTurns)
                    put("subAgentOutputBudgetChars", runtime.subAgent.outputBudgetChars)
                    put("subAgentModelPool", JsonArray(runtime.subAgent.modelPool.map { JsonPrimitive(it.toString()) }))
                    put("subAgentEnabled", runtime.subAgent.enabled)
                    put("subAgentMaxConcurrentRuns", runtime.subAgent.maxConcurrentRuns)
                    put("modelCouncilEnabled", runtime.modelCouncil.enabled)
                    put("modelCouncilHostModelId", runtime.modelCouncil.hostModelId?.toString() ?: "default")
                    put("modelCouncilSynthesisModelId", runtime.modelCouncil.synthesisModelId?.toString() ?: "default")
                    if (plugins.any { it.name == "plugins_list" }) {
                        val installed = invoke(plugins, "plugins_list", buildJsonObject {}).getValue("plugins").jsonArray
                        if (id == null) put("plugins", buildJsonArray {
                            for (item in installed) add(JsonObject(item.jsonObject.filterKeys { it in setOf("id", "enabled", "package_hash") }))
                        }) else installed.firstOrNull { it.jsonObject.field("id") == id }?.jsonObject?.let {
                            put("pluginEnabled", it.getValue("enabled"))
                            put("pluginHash", it.getValue("package_hash"))
                        }
                    }
                    if (id == null) put("servers", buildJsonArray {
                        s.mcpServers.forEach { add(buildJsonObject {
                            put("id", it.id.toString())
                            put("mcpEnabled", it.commonOptions.enable && it.id in s.enabledMcpServerIds)
                        }) }
                    }) else s.mcpServers.firstOrNull { it.id.toString() == id }?.let {
                        put("mcpEnabled", it.commonOptions.enable && it.id in s.enabledMcpServerIds)
                    }
                }
                "persona_bots" -> put("bots", JsonArray(bots.bots.value.filter { id == null || it.id == id }.map { it.profileJson() }))
                else -> return null
            }
        }
    }

    private suspend fun invoke(tools: List<Tool>, name: String, args: JsonObject): JsonObject {
        val text = tools.single { it.name == name }.execute(args).single() as UIMessagePart.Text
        return Json.parseToJsonElement(text.text).jsonObject
    }
}

private fun JsonPrimitive.flag(): Boolean = requireNotNull(booleanOrNull?.takeUnless { isString })
private fun JsonPrimitive.number(min: Double, max: Double) = requireNotNull(doubleOrNull?.takeIf { !isString && it in min..max })

internal fun DeviceToolConsentState.withClipboardConsent(allow: Boolean): DeviceToolConsentState {
    require(!allow || enabled)
    return copy(clipboard = allow)
}

private fun Settings.canEnableReview() = jev.enabled && !jev.activeApiKeyMask.isNullOrBlank()

internal fun Settings.patchSetting(domain: String, key: String, value: JsonPrimitive, id: String?): Settings {
    val d = displaySetting
    val r = agentRuntime
    val text = value.content.uppercase()
    fun number(range: IntRange) = requireNotNull(value.intOrNull?.takeIf { !value.isString && it in range })
    fun chatId() = if (value.content == "default") null else Uuid.parse(value.content).also {
        require(enabledModel(it)?.type == app.amber.ai.provider.ModelType.CHAT)
    }
    val slot = providerModelSlotDefinitions().find { it.jsonKey == key }
    if (domain == "models" && slot != null) {
        val uuid = Uuid.parse(value.content)
        require(enabledModel(uuid)?.type == slot.expectedType)
        return withSlot(key, uuid)
    }
    fun level() = if (text == "FOLLOW") null else ReasoningLevel.valueOf(text)
    return when ("$domain.$key") {
        "settings.enableAutoScroll" -> copy(displaySetting = d.copy(enableAutoScroll = value.flag()))
        "settings.enableMessageGenerationHapticEffect" -> copy(displaySetting = d.copy(enableMessageGenerationHapticEffect = value.flag()))
        "settings.showUserAvatar" -> copy(displaySetting = d.copy(showUserAvatar = value.flag()))
        "settings.showAssistantBubble" -> copy(displaySetting = d.copy(showAssistantBubble = value.flag()))
        "settings.showMessageJumper" -> copy(displaySetting = d.copy(showMessageJumper = value.flag()))
        "settings.codeBlockAutoWrap" -> copy(displaySetting = d.copy(codeBlockAutoWrap = value.flag()))
        "settings.showLineNumbers" -> copy(displaySetting = d.copy(showLineNumbers = value.flag()))
        "settings.enableVolumeKeyScroll" -> copy(displaySetting = d.copy(enableVolumeKeyScroll = value.flag()))
        "settings.textWeight" -> copy(displaySetting = d.copy(textWeight = TextWeight.valueOf(text)))
        "settings.agentBubbleWidthMode" -> copy(displaySetting = d.copy(agentBubbleWidthMode = AgentBubbleWidthMode.valueOf(text)))
        "virtual_display.windowMode" -> copy(agentRuntime = r.copy(virtualDisplayWindowMode = VirtualDisplayWindowMode.valueOf(text)))
        "memory.contextCompactionEnabled", "memory.contextCompactionNotifyOnly" -> {
            val on = value.flag()
            val current = r.contextCompaction
            val next = if (key == "contextCompactionEnabled") {
                current.copy(enabled = on, notifyOnly = !on && current.notifyOnly)
            } else {
                current.copy(notifyOnly = on, enabled = !on && current.enabled)
            }
            copy(agentRuntime = r.copy(contextCompaction = next))
        }
        "memory.residentBudget" -> {
            // Use the persisted snapshot under SettingsAggregator's write mutex, including on reset.
            if (r.memoryRecall.residentBudgetLocked) throw ResidentBudgetLocked()
            val chars = number(ResidentMemoryBudget.range)
            copy(agentRuntime = r.copy(memoryRecall = r.memoryRecall.copy(residentBudget = chars)))
        }
        "memory.maxItems" -> copy(agentRuntime = r.copy(memoryRecall = r.memoryRecall.copy(maxItems = number(1..40))))
        "memory.maxPromptChars" -> copy(agentRuntime = r.copy(memoryRecall = r.memoryRecall.copy(maxPromptChars = number(256..12000))))
        "memory.debug" -> copy(agentRuntime = r.copy(memoryRecall = r.memoryRecall.copy(debug = value.flag())))
        "memory.extractionEnabled" -> copy(agentRuntime = r.copy(memoryWorker = r.memoryWorker.copy(extractionEnabled = value.flag())))
        "memory.dreamMaintenanceEnabled" -> copy(agentRuntime = r.copy(memoryWorker = r.memoryWorker.copy(dreamMaintenanceEnabled = value.flag())))
        "memory.maxDailyRuns" -> copy(agentRuntime = r.copy(memoryWorker = r.memoryWorker.copy(maxDailyRuns = number(1..100))))
        "memory.dreamMaxDailyRuns" -> copy(agentRuntime = r.copy(memoryWorker = r.memoryWorker.copy(dreamMaxDailyRuns = number(1..24))))
        "memory.runOnlyOnIdle" -> copy(agentRuntime = r.copy(memoryWorker = r.memoryWorker.copy(runOnlyOnIdle = value.flag())))
        "memory.runOnlyOnCharging" -> copy(agentRuntime = r.copy(memoryWorker = r.memoryWorker.copy(runOnlyOnCharging = value.flag())))
        "memory.autoApplyMaintenance" -> copy(agentRuntime = r.copy(memoryWorker = r.memoryWorker.copy(autoApplyMaintenance = value.flag())))
        "execution.generationRetryEnabled" -> copy(agentRuntime = r.copy(generationRetry = r.generationRetry.copy(enabled = value.flag())))
        "execution.generationRetryMaxRetries" -> copy(agentRuntime = r.copy(generationRetry = r.generationRetry.copy(maxRetries = number(1..5))))
        "execution.terminalInstallTimeoutMs" -> copy(agentRuntime = r.copy(terminalInstallTimeoutMs = number(60000..3600000).toLong()))
        "execution.subAgentTimeoutMs" -> copy(agentRuntime = r.copy(subAgent = r.subAgent.copy(timeoutMs = number(60000..1200000).toLong())))
        "execution.modelCouncilTotalTimeoutMs" -> copy(agentRuntime = r.copy(modelCouncil = r.modelCouncil.copy(totalTimeoutMs = number(60000..2700000).toLong())))
        "extensions.subAgentMaxTurns" -> copy(agentRuntime = r.copy(subAgent = r.subAgent.copy(maxTurns = number(2..8))))
        "extensions.subAgentOutputBudgetChars" -> {
            val budget = number(8_000..EXTENDED_SUB_AGENT_OUTPUT_BUDGET_CHARS)
            val timeout = if (budget >= EXTENDED_SUB_AGENT_OUTPUT_BUDGET_CHARS) {
                maxOf(r.subAgent.timeoutMs, EXTENDED_SUB_AGENT_TIMEOUT_MS)
            } else r.subAgent.timeoutMs
            copy(agentRuntime = r.copy(subAgent = r.subAgent.copy(outputBudgetChars = budget, timeoutMs = timeout)))
        }
        "extensions.subAgentEnabled" -> copy(agentRuntime = r.copy(subAgent = r.subAgent.copy(enabled = value.flag())))
        "extensions.subAgentMaxConcurrentRuns" -> copy(agentRuntime = r.copy(subAgent = r.subAgent.copy(maxConcurrentRuns = number(1..5))))
        "extensions.modelCouncilEnabled" -> copy(agentRuntime = r.copy(modelCouncil = r.modelCouncil.copy(enabled = value.flag())))
        "extensions.modelCouncilHostModelId" -> copy(agentRuntime = r.copy(modelCouncil = r.modelCouncil.copy(hostModelId = chatId())))
        "extensions.modelCouncilSynthesisModelId" -> copy(agentRuntime = r.copy(modelCouncil = r.modelCouncil.copy(synthesisModelId = chatId())))
        "settings.theme" -> {
            require(text == "WARM" || text == "SAGE")
            copy(displaySetting = d.copy(amberBaseFamily = text, appliedThemePackageId = null, themePack = null))
        }
        "settings.font" -> copy(displaySetting = d.copy(chatFontFamily = ChatFontFamily.valueOf(text)))
        "settings.fontSizeRatio" -> copy(displaySetting = d.copy(fontSizeRatio = value.number(0.5, 2.0).toFloat()))
        "settings.sendOnEnter" -> copy(displaySetting = d.copy(sendOnEnter = value.flag()))
        "settings.replyDeliveryMode" -> copy(displaySetting = d.copy(replyDeliveryMode = ReplyDeliveryMode.valueOf(text)))
        "settings.showThinkingContent" -> copy(displaySetting = d.copy(showThinkingContent = value.flag()))
        "settings.showModelName" -> copy(displaySetting = d.copy(showModelName = value.flag()))
        "models.reasoning" -> withReasoningLevelForModel(chatModelId, requireNotNull(level()))
        "models.voiceReasoning" -> copy(taskModels = taskModels.copy(voice = level()))
        "models.compressionReasoning" -> copy(taskModels = taskModels.copy(compression = level()))
        "models.visionReasoning" -> copy(taskModels = taskModels.copy(vision = level()))
        "search.enabled" -> copy(enableWebSearch = value.flag())
        "search.bing" -> copy(searchBuiltinBingEnabled = value.flag())
        "search.duckDuckGo" -> copy(searchBuiltinDuckDuckGoEnabled = value.flag())
        "search.googleWebViewFallback" -> copy(searchGoogleWebViewFallbackEnabled = value.flag())
        "memory.core" -> copy(agentRuntime = r.copy(enableCoreMemory = value.flag()))
        "memory.short_term" -> copy(agentRuntime = r.copy(enableShortTermMemory = value.flag()))
        "memory.long_term" -> copy(agentRuntime = r.copy(enableLongTermMemory = value.flag()))
        "memory.recentChats" -> copy(agentRuntime = r.copy(enableRecentChatsReference = value.flag()))
        "notifications.message" -> copy(displaySetting = d.copy(enableNotificationOnMessageGeneration = value.flag()))
        "notifications.liveStatus" -> copy(agentRuntime = r.copy(enableLiveStatusNotification = value.flag()))
        "notifications.hideSensitive" -> copy(agentRuntime = r.copy(hideSensitiveLiveStatus = value.flag()))
        "permissions.autoApprove" -> copy(agentRuntime = r.copy(autoApproveAllToolCalls = value.flag()))
        "permissions.autoApproveHighRisk" -> copy(agentRuntime = r.copy(autoApproveHighRiskToolCalls = value.flag()))
        "permissions.smartRiskReview" -> {
            val enabled = value.flag()
            require(!enabled || canEnableReview())
            val purposes = when {
                !enabled -> jev.purposes - JevPurpose.AUTO_APPROVAL_GATE - JevPurpose.APPROVAL_TRIAGE
                jev.modeFor(JevPurpose.APPROVAL_TRIAGE) == JevMode.ACTIVE -> jev.purposes
                else -> jev.purposes + (JevPurpose.AUTO_APPROVAL_GATE to JevMode.ACTIVE)
            }
            copy(agentRuntime = r.copy(smartRiskReviewEnabled = enabled), jev = jev.copy(purposes = purposes))
        }
        "execution.keepAlive" -> copy(agentRuntime = r.copy(keepGenerationAliveInBackground = value.flag()))
        "execution.maxToolLoopSteps" -> copy(agentRuntime = r.copy(maxToolLoopSteps = requireNotNull(value.intOrNull)
            .also { require(it in MIN_AGENT_TOOL_LOOP_STEPS..MAX_AGENT_TOOL_LOOP_STEPS) }))
        "extensions.jevEnabled" -> copy(jev = jev.copy(enabled = value.flag()))
        "extensions.jevModel" -> {
            require(value.isString && value.content.isNotBlank() && safePluginText(value.content) == value.content)
            copy(jev = jev.withModel(jev.apiMode, value.content.takeUnless { it == "default" }))
        }
        "extensions.mcpEnabled" -> {
            val server = Uuid.parse(requireNotNull(id))
            require(mcpServers.any { it.id == server })
            val enabled = value.flag()
            copy(
                mcpServers = mcpServers.map {
                    if (enabled && it.id == server) it.clone(commonOptions = it.commonOptions.copy(enable = true)) else it
                },
                enabledMcpServerIds = if (enabled) enabledMcpServerIds + server else enabledMcpServerIds - server,
            )
        }
        else -> throw IllegalArgumentException()
    }
}

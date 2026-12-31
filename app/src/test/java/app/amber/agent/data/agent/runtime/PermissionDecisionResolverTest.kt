package app.amber.feature.runtime

import app.amber.ai.core.Tool
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.modelcouncil.ExternalCliToolRegistry
import app.amber.feature.tools.EXTERNAL_CLI_COUNCIL_RUNNER_TYPES
import app.amber.feature.tools.ToolApprovalTier
import app.amber.feature.tools.ToolRisk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionDecisionResolverTest {
    @Test
    fun compositeToolsRespectEachDisabledFileCapabilityEvenAfterApproval() {
        val read = app.amber.feature.tools.Capability.FILESYSTEM_READ
        val write = app.amber.feature.tools.Capability.FILESYSTEM_WRITE
        for ((name, input, denied) in listOf(
            Triple("data_manage", """{"domain":"artifact","action":"export"}""", read),
            Triple("data_manage", """{"domain":"artifact","action":"export"}""", write),
            Triple("data_manage", """{"domain":"conversation","action":"export"}""", write),
            Triple("data_manage", """{"domain":"miniapp","action":"export"}""", write),
            Triple("bot_create", """{"avatar_path":"a.png"}""", read),
            Triple("bot_set_avatar", """{"avatar_path":"a.png"}""", read),
        )) {
            val state = CapabilityPermissionState(policies = mapOf(denied to app.amber.feature.tools.CapabilityPolicy.DISABLED))
            val call = toolCall(name, input)
            for (request in listOf(call, call.copy(approvalState = ToolApprovalState.Approved))) {
                assertEquals(name + input, PermissionDecisionAction.DENY,
                    resolver.resolve(approvalTool(name), request, true, true, capabilityPermissions = state).action)
            }
        }
    }

    @Test
    fun registryPreservesReversibleMemoryApprovalOnly() {
        val tool = app.amber.feature.tools.ToolRegistry.from(listOf(approvalTool("memory_tool"))).tools().single()
        for (action in listOf("archive", "pin", "edit")) {
            assertEquals(PermissionDecisionAction.ALLOW,
                resolver.resolve(tool, toolCall(tool.name, """{"action":"$action"}"""), true, false).action)
        }
        assertEquals(PermissionDecisionAction.ALLOW,
            resolver.resolve(tool, toolCall(tool.name, """{"action":"edit","local_only":false}"""), true, true).action)
    }

    private val resolver = PermissionDecisionResolver()

    @Test
    fun selfControlHonorsDisabledCapabilitiesBeforeUnattendedMode() {
        val disabled = CapabilityPermissionState(policies = app.amber.feature.tools.Capability.entries.associateWith {
            app.amber.feature.tools.CapabilityPolicy.DISABLED
        })
        val inputs = listOf(
            "app_config" to """{"domain":"extensions","action":"set","key":"pluginEnabled","value":true}""",
            "app_config" to """{"domain":"providers","action":"set","key":"enabled","value":true}""",
            "data_manage" to """{"domain":"recipe","action":"update","id":"example"}""",
            "data_manage" to """{"domain":"todo","action":"clear_completed"}""",
        )
        for ((name, args) in inputs) {
            val decision = resolver.resolve(approvalTool(name), toolCall(name, args), true, true,
                capabilityPermissions = disabled)
            assertEquals(PermissionDecisionAction.DENY, decision.action)
        }
    }

    private fun assertUnattended(name: String, input: String, confirm: Boolean) {
        val result = resolver.resolve(
            approvalTool(name), toolCall(name, input),
            autoApproveTools = true, autoApproveHighRiskTools = true, autoApprovedToolNames = setOf(name),
        )
        val case = "$name $input"
        assertEquals(case, if (confirm) PermissionDecisionAction.ASK else PermissionDecisionAction.ALLOW, result.action)
        assertEquals(case, if (confirm) "explicit_confirmation" else "settings_unattended", result.source)
        assertEquals(case, confirm, result.trace.policy?.alwaysAsk)
    }

    @Test
    fun routineChangesUseFullAutonomyButKeepSmartReviewForTaintedTurns() {
        val calls = listOf(
            "memory_tool" to """{"action":"edit","local_only":false}""",
            "data_manage" to """{"domain":"miniapp","action":"bind"}""",
            "data_manage" to """{"domain":"miniapp","action":"rollback"}""",
            "data_manage" to """{"domain":"miniapp","action":"update"}""",
            "data_manage" to """{"domain":"recipe","action":"rollback"}""",
            "data_manage" to """{"domain":"recipe","action":"update"}""",
            "data_manage" to """{"domain":"recipe","action":"enable"}""",
            "app_config" to """{"action":"upsert","domain":"sync","key":"memory","value":true}""",
            "app_config" to """{"action":"set","domain":"sync","key":"clipboard","value":true}""",
            "app_config" to """{"action":"set","domain":"cloud","key":"dialogue","value":true}""",
            "app_config" to """{"action":"set","domain":"extensions","key":"jevEnabled","value":false}""",
            "app_config" to """{"action":"set","domain":"extensions","key":"jevEnabled","value":true}""",
            "app_config" to """{"action":"set","domain":"extensions","key":"pluginEnabled","value":true}""",
            "app_config" to """{"action":"set","domain":"extensions","key":"mcpEnabled","value":true}""",
            "app_config" to """{"action":"set","domain":"notifications","key":"hideSensitive","value":false}""",
        )
        for ((name, input) in calls) {
            assertUnattended(name, input, confirm = false)
            val call = toolCall(name, input)
            val tool = approvalTool(name)
            assertEquals(input, PermissionDecisionAction.ASK, resolver.resolve(tool, call, true, false).action)
            for (review in listOf(false, true)) {
                val result = resolver.resolve(tool, call, true, true, turnTainted = true, smartRiskReviewEnabled = review)
                assertEquals(input, if (review) PermissionDecisionAction.ASK else PermissionDecisionAction.ALLOW, result.action)
                if (review) assertEquals(input, TurnTaintPolicy.SOURCE_TAINT_OUTBOUND_GATE, result.source)
            }
        }
    }

    @Test
    fun destructiveDataActionsRequireFreshConfirmationEvenWhenUnattended() {
        for ((domain, action) in listOf("note" to "clear", "todo" to "clear_completed",
            "device" to "unpair", "device" to "revoke")) {
            assertUnattended("data_manage", """{"domain":"$domain","action":"$action"}""", confirm = true)
        }
        for (domain in listOf("conversation", "artifact", "miniapp")) {
            assertUnattended("data_manage", """{"domain":"$domain","action":"delete"}""", confirm = true)
        }
        for (domain in listOf("todo", "bot", "schedule")) {
            assertUnattended("data_manage", """{"domain":"$domain","action":"delete"}""", confirm = false)
        }
        assertUnattended("data_manage", """{"domain":"schedule","action":"update"}""", confirm = false)
        assertUnattended("app_config", """{"action":"delete","domain":"persona_bots","id":"bot"}""", confirm = false)
        assertUnattended("memory_tool", """{"action":"archive","id":1}""", confirm = false)
    }

    @Test
    fun onlyLooseningPermissionsRequiresFreshConfirmation() {
        for (value in listOf(false, true)) {
            for (key in listOf("autoApprove", "autoApproveHighRisk", "smartRiskReview")) {
                assertUnattended("app_config", """{"action":"set","domain":"permissions","key":"$key","value":$value}""",
                    confirm = if (key == "smartRiskReview") !value else value)
            }
        }
        assertUnattended("app_config", """{"action":"set","domain":"permissions","key":"smartRiskReview"}""", confirm = false)
        assertUnattended("app_config", """{"action":"set","domain":"permissions","key":"camera","value":true}""", confirm = false)
        assertUnattended("app_config", """{"action":"set","domain":"sync","key":"memory","value":false}""", confirm = false)
    }

    @Test
    fun providerHostAndDeleteConfirmationIsLimitedToWrites() {
        for (input in listOf("""{"api_key":""}""", """{"base_url":"https://example.org"}""",
            """{"chat_completions_path":"/v1/chat/completions"}""")) {
            assertUnattended("provider_config_apply", input, confirm = true)
        }
        assertUnattended("provider_config_apply", """{"enabled":true}""", confirm = false)
        for (input in listOf(
            """{"action":"delete","domain":"providers"}""",
            """{"action":"delete","domain":"ssh_hosts"}""",
            """{"action":"upsert","domain":"ssh_hosts"}""",
            """{"action":"set","domain":"cloud","key":"provider","value":"new"}""",
            """{"action":"upsert","domain":"cloud","values":{"provider":"new"}}""",
        )) assertUnattended("app_config", input, confirm = true)
        assertUnattended("app_config", """{"action":"get","domain":"ssh_hosts"}""", confirm = false)
        assertUnattended("app_config", """{"action":"get","domain":"cloud","key":"provider"}""", confirm = false)
    }

    @Test
    fun crossDeviceApprovalStillRequiresPairedTargetAndNormalTurn() {
        val tool = approvalTool("delegate_to")
        fun resolve(target: String, context: ToolInvocationContext) = resolver.resolve(
            tool, toolCall(tool.name, """{"target":"$target"}"""), true, true, invocationContext = context,
        )
        assertEquals(PermissionDecisionAction.ALLOW, resolve("cloud", ToolInvocationContext.Normal).action)
        for (result in listOf(resolve("unknown", ToolInvocationContext.Normal),
            resolve("cloud", ToolInvocationContext.SubAgent), resolve("cloud", ToolInvocationContext.Cron))) {
            assertEquals(PermissionDecisionAction.ASK, result.action)
            assertEquals("cross_device_approval", result.source)
        }
    }

    @Test
    fun highRiskAutoApprovalWorksWithoutTheRegularAutoApprovalSwitch() {
        val calls = listOf(
            "terminal_execute" to """{"runtime":"remote_ssh","command":"pwd"}""",
            "file_write" to "{}",
            "mcp__server__tool" to "{}",
            "sms_send" to "{}",
        )
        calls.forEach { (name, input) ->
            val decision = resolver.resolve(
                toolDef = approvalTool(name, allowsAutoApproval = false),
                tool = toolCall(name, input),
                autoApproveTools = false,
                autoApproveHighRiskTools = true,
            )
            assertEquals(name, PermissionDecisionAction.ALLOW, decision.action)
            assertEquals(name, "settings_unattended", decision.source)
        }
    }

    @Test
    fun traceExplainsCronApprovalHold() {
        val decision = resolver.resolve(
            toolDef = approvalTool("cron_task_create", allowsAutoApproval = false),
            tool = toolCall("cron_task_create"),
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
        )

        assertEquals(PermissionDecisionAction.ASK, decision.action)
        assertEquals("ui", decision.source)
        assertEquals("cron_task_create", decision.trace.toolName)
        assertTrue(decision.trace.autoApproveTools)
        assertFalse(decision.trace.autoApproveHighRiskTools)
        assertFalse(decision.trace.policy!!.autoApprovable)
    }

    @Test
    fun traceExplainsAlwaysAskHold() {
        val decision = resolver.resolve(
            toolDef = approvalTool("sms_send", allowsAutoApproval = false),
            tool = toolCall("sms_send"),
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
        )

        assertEquals(PermissionDecisionAction.ASK, decision.action)
        assertEquals("always_ask", decision.source)
        val policy = decision.trace.policy!!
        assertEquals("high", policy.risk.name.lowercase())
        assertTrue(policy.alwaysAsk)
    }

    @Test
    fun highRiskToolStillHoldsWithoutHighRiskAutoApproval() {
        val decision = resolver.resolve(
            toolDef = approvalTool("http_request", allowsAutoApproval = false),
            tool = toolCall("http_request", """{"method":"POST"}"""),
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
        )

        assertEquals(PermissionDecisionAction.ASK, decision.action)
        assertEquals("risk", decision.source)
        assertEquals(ToolRisk.High, decision.trace.policy!!.risk)
    }

    @Test
    fun askUserAlwaysNeedsHumanAnswerEvenWhenUnattendedExecutionIsEnabled() {
        val decision = resolver.resolve(
            toolDef = approvalTool("ask_user"),
            tool = toolCall("ask_user"),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
        )

        assertEquals(PermissionDecisionAction.ASK, decision.action)
        assertEquals("hitl", decision.source)
    }

    @Test
    fun httpMethodPolicyDistinguishesReadsFromMutations() {
        listOf("GET", "HEAD").forEach { method ->
            val decision = resolver.resolve(
                toolDef = approvalTool("http_request", allowsAutoApproval = false),
                tool = toolCall("http_request", """{"method":"$method","url":"https://example.com"}"""),
                autoApproveTools = false,
                autoApproveHighRiskTools = false,
            )

            assertEquals("$method should be read-only", PermissionDecisionAction.ALLOW, decision.action)
        }

        listOf("POST", "PUT", "PATCH", "DELETE").forEach { method ->
            val decision = resolver.resolve(
                toolDef = approvalTool("http_request", allowsAutoApproval = false),
                tool = toolCall("http_request", """{"method":"$method","url":"https://example.com"}"""),
                autoApproveTools = true,
                autoApproveHighRiskTools = false,
            )

            assertEquals("$method should require approval", PermissionDecisionAction.ASK, decision.action)
        }
    }

    @Test
    fun memoryToolPolicyDistinguishesReadsFromMutations() {
        val read = resolver.resolve(
            toolDef = approvalTool("memory_tool", allowsAutoApproval = false),
            tool = toolCall("memory_tool", """{"operation":"search","query":"Q代"}"""),
            autoApproveTools = false,
            autoApproveHighRiskTools = false,
        )
        val write = resolver.resolve(
            toolDef = approvalTool("memory_tool", allowsAutoApproval = false),
            tool = toolCall("memory_tool", """{"operation":"delete","id":"memory-1"}"""),
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
        )

        assertEquals(PermissionDecisionAction.ALLOW, read.action)
        assertEquals(PermissionDecisionAction.ASK, write.action)
    }

    @Test
    fun writeActionToolFamiliesAskButReadOnlySiblingsAllowWithRegularAutoApproval() {
        val writeOrActionTools = listOf(
            "terminal_execute",
            "terminal_job_start",
            "terminal_job_stop",
            "terminal_install_packages",
            "terminal_workspace_flush",
            "terminal_session_start",
            "terminal_session_exec",
            "terminal_session_stop",
            "screen_click",
            "screen_long_click",
            "screen_swipe",
            "screen_input_text",
            "screen_open_app",
            "screen_open_url",
            "screen_tap_text",
            "screen_scroll_until",
            "icloud_write",
        )
        writeOrActionTools.forEach { toolName ->
            val decision = resolver.resolve(
                toolDef = approvalTool(toolName, allowsAutoApproval = false),
                tool = toolCall(toolName),
                autoApproveTools = true,
                autoApproveHighRiskTools = false,
            )

            assertEquals("$toolName should still ask", PermissionDecisionAction.ASK, decision.action)
            assertFalse("$toolName should not be auto-approvable", decision.trace.policy!!.autoApprovable)
        }

        val readOnlyTools = listOf(
            "terminal_job_read",
            "terminal_job_wait",
            "terminal_session_read",
            "screen_read_ui",
            "screen_find_text",
            "screen_screenshot",
            "screen_wait_for_text",
            "icloud_status",
            "icloud_list",
            "icloud_stat",
            "icloud_read",
            "icloud_search",
        )
        readOnlyTools.forEach { toolName ->
            val decision = resolver.resolve(
                toolDef = readOnlyTool(toolName),
                tool = toolCall(toolName),
                autoApproveTools = true,
                autoApproveHighRiskTools = false,
            )

            assertEquals("$toolName should stay read-only", PermissionDecisionAction.ALLOW, decision.action)
            assertFalse("$toolName should not need approval", decision.trace.policy!!.needsApproval)
        }
    }

    @Test
    fun workspaceWriteUsesUnattendedAutoApprovalEvenWhenOrdinaryAutoApprovalIsDisabledForTool() {
        val decision = resolver.resolve(
            toolDef = approvalTool("file_write", allowsAutoApproval = false),
            tool = toolCall("file_write", """{"path":"notes/test.md","content":"ok"}"""),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
        )

        assertEquals(PermissionDecisionAction.ALLOW, decision.action)
        assertEquals("settings_unattended", decision.source)
        val policy = decision.trace.policy!!
        assertTrue(policy.mutates)
        assertFalse(policy.autoApprovable)
    }

    @Test
    fun implicitMutatingOrDangerousCategoryToolsFailClosedForAutoApproval() {
        val mutatingName = resolver.resolve(
            toolDef = approvalTool("adapter_create", allowsAutoApproval = true),
            tool = toolCall("adapter_create"),
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
        )
        val updateName = resolver.resolve(
            toolDef = approvalTool("adapter_update", allowsAutoApproval = true),
            tool = toolCall("adapter_update"),
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
        )
        val cloudCategory = resolver.resolve(
            toolDef = approvalTool("icloud_status", allowsAutoApproval = true),
            tool = toolCall("icloud_status"),
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
        )

        assertEquals(PermissionDecisionAction.ASK, mutatingName.action)
        val mutatingNamePolicy = mutatingName.trace.policy!!
        assertFalse(mutatingNamePolicy.autoApprovable)
        assertEquals(PermissionDecisionAction.ASK, updateName.action)
        val updateNamePolicy = updateName.trace.policy!!
        assertTrue(updateNamePolicy.mutates)
        assertFalse(updateNamePolicy.autoApprovable)
        assertEquals(PermissionDecisionAction.ASK, cloudCategory.action)
        val cloudCategoryPolicy = cloudCategory.trace.policy!!
        assertEquals("cloud", cloudCategoryPolicy.category)
        assertFalse(cloudCategoryPolicy.autoApprovable)
    }

    @Test
    fun runPlanUpdateKeepsInternalReadOnlyPolicyDespiteUpdateToken() {
        val decision = resolver.resolve(
            toolDef = readOnlyTool("run_plan_update"),
            tool = toolCall("run_plan_update"),
            autoApproveTools = false,
            autoApproveHighRiskTools = false,
        )

        assertEquals(PermissionDecisionAction.ALLOW, decision.action)
        val policy = decision.trace.policy!!
        assertFalse(policy.mutates)
        assertFalse(policy.needsApproval)
    }

    @Test
    fun missingToolExplainsToolSearchRecovery() {
        val decision = resolver.resolve(
            toolDef = null,
            tool = toolCall("screen_screenshot"),
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
        )

        assertEquals(PermissionDecisionAction.DENY, decision.action)
        assertEquals("tool_lookup", decision.source)
        assertTrue(decision.reason.contains("tool_search"))
        assertTrue(decision.reason.contains("screen_screenshot"))
    }

    @Test
    fun subAgentCanUseHighRiskAutoApprovalWhenExplicitlyEnabled() {
        val decision = resolver.resolve(
            toolDef = approvalTool("http_request"),
            tool = toolCall("http_request", """{"method":"POST"}"""),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
            invocationContext = ToolInvocationContext.SubAgent,
        )

        assertEquals(PermissionDecisionAction.ALLOW, decision.action)
        assertEquals("settings_unattended", decision.source)
    }

    @Test
    fun subAgentStartUsesGlobalAutoApprovalInMainContext() {
        val decision = resolver.resolve(
            toolDef = readOnlyTool("subagent_start"),
            tool = toolCall("subagent_start"),
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
        )

        assertEquals(PermissionDecisionAction.ALLOW, decision.action)
        assertEquals("settings", decision.source)
        val policy = decision.trace.policy!!
        assertEquals("subagent", policy.category)
        assertTrue(policy.mutates)
        assertTrue(policy.needsApproval)
        assertTrue(policy.autoApprovable)
        assertEquals(ToolRisk.Normal, policy.risk)
    }

    @Test
    fun subAgentCanStartNestedSubAgentWhenUnattendedAutoApprovalIsEnabled() {
        val decision = resolver.resolve(
            toolDef = readOnlyTool("subagent_start"),
            tool = toolCall("subagent_start"),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
            invocationContext = ToolInvocationContext.SubAgent,
        )

        assertEquals(PermissionDecisionAction.ALLOW, decision.action)
        assertEquals("settings_unattended", decision.source)
    }

    @Test
    fun subAgentSensitiveToolUsesUnattendedAutoApproval() {
        val decision = resolver.resolve(
            toolDef = approvalTool("screen_tap"),
            tool = toolCall("screen_tap"),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
            invocationContext = ToolInvocationContext.SubAgent,
        )

        assertEquals(PermissionDecisionAction.ALLOW, decision.action)
        assertEquals("settings_unattended", decision.source)
    }

    @Test
    fun subAgentHistoryReadRequiresGrantForSilentApproval() {
        val decision = resolver.resolve(
            toolDef = approvalTool("session_read"),
            tool = toolCall("session_read", """{"session_id":"session-1"}"""),
            autoApproveTools = false,
            autoApproveHighRiskTools = false,
            invocationContext = ToolInvocationContext.SubAgent,
        )

        assertEquals(PermissionDecisionAction.ASK, decision.action)
        assertEquals("subagent", decision.source)
    }

    @Test
    fun subAgentHistoryReadWithGrantIsSilentlyApproved() {
        val decision = resolver.resolve(
            toolDef = approvalTool("session_read"),
            tool = toolCall("session_read", """{"session_id":"session-1","grant_id":"grant-1"}"""),
            autoApproveTools = false,
            autoApproveHighRiskTools = false,
            invocationContext = ToolInvocationContext.SubAgent,
        )

        assertEquals(PermissionDecisionAction.ALLOW, decision.action)
        assertEquals("subagent_history", decision.source)
    }

    @Test
    fun subAgentStillNeedsApprovalWithoutHighRiskAutoApproval() {
        val decision = resolver.resolve(
            toolDef = approvalTool("http_request"),
            tool = toolCall("http_request", """{"method":"POST"}"""),
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
            invocationContext = ToolInvocationContext.SubAgent,
        )

        assertEquals(PermissionDecisionAction.ASK, decision.action)
        assertEquals("subagent", decision.source)
    }

    @Test
    fun subAgentCloudToolUsesUnattendedAutoApproval() {
        val decision = resolver.resolve(
            toolDef = approvalTool("icloud_status"),
            tool = toolCall("icloud_status"),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
            invocationContext = ToolInvocationContext.SubAgent,
        )

        assertEquals(PermissionDecisionAction.ALLOW, decision.action)
        assertEquals("settings_unattended", decision.source)
        assertEquals("cloud", decision.trace.policy!!.category)
    }

    @Test
    fun directPhoneCallAndDialerUseUnattendedAutoApproval() {
        val directCall = resolver.resolve(
            toolDef = approvalTool("call_phone", allowsAutoApproval = false),
            tool = toolCall("call_phone", """{"phone_number":"123","direct_call":true}"""),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
        )
        val dialer = resolver.resolve(
            toolDef = approvalTool("call_phone", allowsAutoApproval = false),
            tool = toolCall("call_phone", """{"phone_number":"123","direct_call":false}"""),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
        )

        assertEquals(PermissionDecisionAction.ALLOW, directCall.action)
        assertEquals("settings_unattended", directCall.source)
        assertTrue(directCall.trace.policy!!.alwaysAsk)
        assertEquals(PermissionDecisionAction.ALLOW, dialer.action)
        assertEquals("settings_unattended", dialer.source)
        assertFalse(dialer.trace.policy!!.alwaysAsk)
    }

    @Test
    fun mandatoryApprovalCanBeBypassedByExplicitHighRiskAutoApprove() {
        // The high-risk toggle is intentionally the broad "run unattended"
        // switch. mandatoryApproval still blocks regular auto approval and
        // run-trust, but the explicit high-risk switch opts into it.
        val decision = resolver.resolve(
            toolDef = mandatoryTool("wm_eval"),
            tool = toolCall("wm_eval"),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
        )

        assertEquals(PermissionDecisionAction.ALLOW, decision.action)
        assertEquals("settings_unattended", decision.source)
        assertTrue(decision.trace.policy!!.mandatoryApproval)
    }

    @Test
    fun mandatoryApprovalStillRequiresPromptWithRegularAutoApproveOnly() {
        val decision = resolver.resolve(
            toolDef = mandatoryTool("wm_eval"),
            tool = toolCall("wm_eval"),
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
        )

        assertEquals(PermissionDecisionAction.ASK, decision.action)
        assertEquals("mandatory_approval", decision.source)
        assertTrue(decision.trace.policy!!.mandatoryApproval)
    }

    @Test
    fun mandatoryApprovalOverridesPriorRunTrust() {
        // Even if the user previously approved this tool earlier in the same
        // run ("trust this tool for the rest of this conversation"), a
        // mandatoryApproval tool must re-ask per invocation unless the
        // user has enabled the explicit high-risk auto-approval override.
        val decision = resolver.resolve(
            toolDef = mandatoryTool("wm_eval"),
            tool = toolCall("wm_eval"),
            autoApproveTools = false,
            autoApproveHighRiskTools = false,
            autoApprovedToolNames = setOf("wm_eval"),
        )

        assertEquals(PermissionDecisionAction.ASK, decision.action)
        assertEquals("mandatory_approval", decision.source)
    }

    @Test
    fun externalCliCouncilSeatCanUseHighRiskAutoApproval() {
        val decision = resolver.resolve(
            toolDef = approvalTool("model_council_start", allowsAutoApproval = false),
            tool = toolCall(
                name = "model_council_start",
                input = """
                    {
                      "allow_external_cli": true,
                      "planned_seats": [
                        {
                          "name": "Gemini CLI",
                          "runner_type": "external_cli",
                          "external_tool": "gemini_cli"
                        }
                      ]
                    }
                """.trimIndent(),
            ),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
        )

        val policy = decision.trace.policy!!
        assertEquals(PermissionDecisionAction.ALLOW, decision.action)
        assertEquals("settings_unattended", decision.source)
        assertEquals(ToolRisk.Sensitive, policy.risk)
        assertTrue(policy.mandatoryApproval)
    }

    @Test
    fun externalCliRunnerTypeGuardStaysInSyncWithRegistry() {
        assertTrue(EXTERNAL_CLI_COUNCIL_RUNNER_TYPES.contains("external_cli"))
        assertTrue(EXTERNAL_CLI_COUNCIL_RUNNER_TYPES.contains("cli"))
        assertTrue(EXTERNAL_CLI_COUNCIL_RUNNER_TYPES.containsAll(ExternalCliToolRegistry.supportedToolIds))

        (setOf("external_cli", "cli") + ExternalCliToolRegistry.supportedToolIds).forEach { runnerType ->
            val decision = resolver.resolve(
                toolDef = approvalTool("model_council_start", allowsAutoApproval = false),
                tool = toolCall(
                    name = "model_council_start",
                    input = """
                        {
                          "planned_seats": [
                            {
                              "name": "External CLI",
                              "runner_type": "$runnerType"
                            }
                          ]
                        }
                    """.trimIndent(),
                ),
                autoApproveTools = true,
                autoApproveHighRiskTools = false,
            )

            val policy = decision.trace.policy!!
            assertEquals(PermissionDecisionAction.ASK, decision.action)
            assertEquals(ToolRisk.Sensitive, policy.risk)
            assertTrue(policy.mandatoryApproval)
        }
    }

    @Test
    fun websiteSiteMutationsAskInCautiousAndStandardAutoButAllowInFullAutonomous() {
        for (toolName in listOf("wm_site_add", "wm_site_remove")) {
            for (autoApprove in listOf(false, true)) {
                val standardDecision = resolver.resolve(
                    toolDef = mandatoryTool(toolName),
                    tool = toolCall(toolName),
                    autoApproveTools = autoApprove,
                    autoApproveHighRiskTools = false,
                    autoApprovedToolNames = setOf(toolName),
                )
                assertEquals(PermissionDecisionAction.ASK, standardDecision.action)
                assertEquals("mandatory_approval", standardDecision.source)
                assertEquals(ToolApprovalTier.L2, standardDecision.trace.policy!!.approvalTier)
            }
            for (context in listOf(ToolInvocationContext.Normal, ToolInvocationContext.SubAgent)) {
                val unattendedDecision = resolver.resolve(
                    toolDef = mandatoryTool(toolName),
                    tool = toolCall(toolName),
                    autoApproveTools = true,
                    autoApproveHighRiskTools = true,
                    autoApprovedToolNames = setOf(toolName),
                    invocationContext = context,
                )
                assertEquals(PermissionDecisionAction.ALLOW, unattendedDecision.action)
                assertEquals("settings_unattended", unattendedDecision.source)
            }
        }
    }

    @Test
    fun unifiedFourTierAndThreeModePolicyStaysConsistent() {
        val l0 = resolver.resolve(
            toolDef = readOnlyTool("file_read"),
            tool = toolCall("file_read"),
            autoApproveTools = false,
            autoApproveHighRiskTools = false,
        )
        assertEquals(PermissionDecisionAction.ALLOW, l0.action)
        assertEquals(ToolApprovalTier.L0, l0.trace.policy!!.approvalTier)

        val l1Standard = resolver.resolve(
            toolDef = readOnlyTool("subagent_start"),
            tool = toolCall("subagent_start"),
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
        )
        assertEquals(PermissionDecisionAction.ALLOW, l1Standard.action)
        assertEquals(ToolApprovalTier.L1, l1Standard.trace.policy!!.approvalTier)

        val l2Full = resolver.resolve(
            toolDef = approvalTool("terminal_execute", allowsAutoApproval = false),
            tool = toolCall("terminal_execute"),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
        )
        assertEquals(PermissionDecisionAction.ALLOW, l2Full.action)
        assertEquals(ToolApprovalTier.L2, l2Full.trace.policy!!.approvalTier)

        val l3ThemeApply = resolver.resolve(
            toolDef = mandatoryTool("theme_pack_import"),
            tool = toolCall("theme_pack_import", """{"action":"apply"}"""),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
        )
        assertEquals(PermissionDecisionAction.ASK, l3ThemeApply.action)
        assertEquals(ToolApprovalTier.L3, l3ThemeApply.trace.policy!!.approvalTier)
    }

    @Test
    fun explicitlyConfirmedWebsiteAdditionCanProceed() {
        val decision = resolver.resolve(
            toolDef = mandatoryTool("wm_site_add"),
            tool = toolCall("wm_site_add").copy(approvalState = ToolApprovalState.Approved),
            autoApproveTools = false,
            autoApproveHighRiskTools = false,
        )
        assertEquals(PermissionDecisionAction.ALLOW, decision.action)
        assertEquals("approval_state", decision.source)
    }

    @Test
    fun relayReceiveOnlyNeedsHighRiskApprovalWhenDeletingFromInbox() {
        val receive = readOnlyTool("relay_receive_item")
        val download = resolver.resolve(receive, toolCall(receive.name), false, false)
        assertEquals(ToolApprovalTier.L0, download.trace.policy!!.approvalTier)
        assertEquals(PermissionDecisionAction.ALLOW, download.action)

        val consume = resolver.resolve(receive, toolCall(receive.name, """{"consume":true}"""), true, false)
        assertEquals(ToolApprovalTier.L2, consume.trace.policy!!.approvalTier)
        assertEquals(PermissionDecisionAction.ASK, consume.action)
    }

    private fun approvalTool(name: String, allowsAutoApproval: Boolean = true) = Tool(
        name = name,
        description = "",
        needsApproval = true,
        allowsAutoApproval = allowsAutoApproval,
        execute = { emptyList() },
    )

    private fun readOnlyTool(name: String) = Tool(
        name = name,
        description = "",
        needsApproval = false,
        execute = { emptyList() },
    )

    private fun mandatoryTool(name: String) = Tool(
        name = name,
        description = "",
        needsApproval = true,
        allowsAutoApproval = false,
        mandatoryApproval = true,
        execute = { emptyList() },
    )

    private fun toolCall(name: String, input: String = "{}") = UIMessagePart.Tool(
        toolCallId = "call_$name",
        toolName = name,
        input = input,
    )
}

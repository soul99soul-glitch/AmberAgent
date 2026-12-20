import { GenUiMediaTurn } from './GenUiMedia.ets';
// Run-scoped catalog and refresh retain the captured provider and settings.
import { hilog } from '@kit.PerformanceAnalysisKit';
import type {
  AgentTool, ChatStreamProvider, ChatToolDefinition, DeviceCapabilitiesSnapshot, DualSlotGatewayConfig,
  GenerativeUiSetting, PairedCrossDeviceTargets, TextGenerationParams,
  ToolLoopExecutionStage, ToolLoopOptions, UIMessage,
} from '@amber/chat-domain';
import {
  AgentToolDispatcher, GenUiTurnArbiter, PermissionDecisionResolver, asChatStreamProvider,
  createRenderLiveWidgetToolDeclaration, createRenderNativeUiToolDeclaration, currentMessages, defaultToolInvocationHooks,
  extractHandoffOriginFromConversation, findOnlineCloudMacDevice, makeGenerativeUiSetting,
  makeTextGenerationParams,
} from '@amber/chat-domain';
import type { DetachedConversationContext } from './ConversationRunService.ets';
import type { ConversationRunToolPorts, PreparedConversationTools } from './ConversationRunPorts.ets';
import type { RunToolCatalogSnapshot } from './RunToolCatalog.ets';
import { scopeRunTools } from './ConversationRunToolScope.ets';
import { resolveChatKvStore } from './ChatKvStoreProvider.ets';
import { getCachedPairedDevices } from './CrossDeviceWave2Runtime.ets';
import { loadDualSlotGateways } from './MacGatewayClient.ets';

const ROUNDTRIP_EXCLUDED_TOOL_NAMES: ReadonlyArray<string> = [
  'send_to_device',
  'handoff_to_device',
  'amber_drop_send',
];

const filterRoundtripTools = (tools: AgentTool[], roundtripId: string | null): AgentTool[] => {
  if (roundtripId === null || roundtripId.trim().length === 0) return tools;
  return tools.filter((tool: AgentTool): boolean => ROUNDTRIP_EXCLUDED_TOOL_NAMES.indexOf(tool.name) < 0);
};

export const buildConversationToolLoop = async (
  ctx: DetachedConversationContext, ports: ConversationRunToolPorts,
): Promise<ToolLoopOptions> => {
  const seed = ctx.seed;
  const rt = seed.runtime;
  const runtime = seed.agentRuntime;
  const conversation = ctx.activeConversation();
  const prepared: PreparedConversationTools = await ports.prepareTools(ctx, ports.compressProvider(seed));
  const terminalGuard = prepared.terminalGuard;
  ctx.subAgentTools = [];
  if (seed.subAgentEnabled && !ctx.isWakeupSynthesis) {
    try { ctx.subAgentTools = await ports.loadSubAgentTools(ctx); }
    catch (error) {
      const message: string = error instanceof Error ? error.message : String(error);
      hilog.warn(0x0001, 'Chat.RunTools', 'prepareSubAgentTools failed: %{public}s', message);
    }
  }
  ports.warnIfToolAbilityMissing(ctx);
  const genUiSetting: GenerativeUiSetting = seed.genUiSetting ?? makeGenerativeUiSetting({
    enabled: seed.generativeWidgetsEnabled,
    enableLiveWidgets: false,
  });
  const modelSupportsTools: boolean = rt.modelAbilities.includes('tool');
  const withGenUiTools = (list: AgentTool[]): AgentTool[] => {
    if (!modelSupportsTools || !genUiSetting.enabled || !genUiSetting.enableSemanticGeneration) return list;
    const result: AgentTool[] = list.slice();
    if (!result.some((t: AgentTool): boolean => t.name === 'render_native_ui')) {
      result.push(createRenderNativeUiToolDeclaration());
    }
    if (genUiSetting.enableLiveWidgets && !result.some((t: AgentTool): boolean => t.name === 'render_live_widget')) {
      result.push(createRenderLiveWidgetToolDeclaration());
    }
    return result;
  };
  const catalog = async (): Promise<RunToolCatalogSnapshot> => {
    // Only enabled skills refresh; provider/model and other run settings stay captured.
    const skillTools: AgentTool[] = await ports.createSkillTools(ctx);
    return ports.createCatalog(ctx, filterRoundtripTools(withGenUiTools([...prepared.profiledTools, ...skillTools]), ctx.roundtripId));
  };
  let snapshot: RunToolCatalogSnapshot = await catalog();
  ctx.baseTools = snapshot.baseTools;
  const tools: AgentTool[] = filterRoundtripTools(
    scopeRunTools(withGenUiTools([...snapshot.tools, ...ctx.subAgentTools]), ctx.conversationId, ctx.activityStore),
    ctx.roundtripId,
  );
  const convMsgs: UIMessage[] = currentMessages(conversation);
  let lastUserId: string = '';
  for (let i: number = convMsgs.length - 1; i >= 0; i--) {
    if (convMsgs[i].role === 'user') { lastUserId = convMsgs[i].id; break; }
  }
  const lastBranchNodeId: string = conversation.messageNodes.length > 0
    ? conversation.messageNodes[conversation.messageNodes.length - 1].id : '';
  const genUiArbiter: GenUiTurnArbiter = new GenUiTurnArbiter({
    conversationId: ctx.conversationId,
    branchNodeId: lastBranchNodeId,
    triggeringUserMessageId: lastUserId,
  });
  const pairing: DualSlotGatewayConfig | null = runtime.autoApproveHighRiskToolCalls
    ? await loadDualSlotGateways(resolveChatKvStore()).catch((): null => null) : null;
  const cloud = pairing?.cloud ?? null;
  const hasDirectMac: boolean = (pairing?.mac ?? null) !== null;
  const options: ToolLoopOptions = {
    dispatcher: new AgentToolDispatcher({ conversationId: ctx.conversationId, autoApprovalReview: ports.createAutoApprovalReview(ctx),
      resolver: new PermissionDecisionResolver({
        smartRiskReviewEnabled: runtime.smartRiskReviewEnabled,
        pairedTargets: (): PairedCrossDeviceTargets => {
          const devices: DeviceCapabilitiesSnapshot[] = cloud === null ? [] : getCachedPairedDevices(cloud);
          return {
            devices,
            hasCloud: cloud !== null,
            hasMac: hasDirectMac || findOnlineCloudMacDevice(devices) !== null,
            returnDeviceId: extractHandoffOriginFromConversation(ctx.activeConversation())?.sourceDeviceId,
          };
        },
      }),
      toolPolicyOverrides: runtime.toolPolicyOverrides,
      hooks: terminalGuard === null
      ? defaultToolInvocationHooks() : [...defaultToolInvocationHooks(), terminalGuard.hook] }),
    captureInvocationMetadata: terminalGuard === null ? undefined : terminalGuard.captureInvocationMetadata,
    tools,
    recipeAdapter: snapshot.recipeAdapter,
    pluginAdapter: snapshot.pluginAdapter,
    goalAdapter: prepared.goalAdapter,
    refreshTools: async (): Promise<AgentTool[]> => {
      snapshot = await catalog();
      ctx.baseTools = snapshot.baseTools;
      options.recipeAdapter = snapshot.recipeAdapter;
      options.pluginAdapter = snapshot.pluginAdapter;
      return filterRoundtripTools(
        scopeRunTools(withGenUiTools([...snapshot.tools, ...ctx.subAgentTools]), ctx.conversationId, ctx.activityStore),
        ctx.roundtripId,
      );
    },
    makeProviderForStep: (definitions: ChatToolDefinition[]): ChatStreamProvider =>
      asChatStreamProvider(rt.api, (): TextGenerationParams => makeTextGenerationParams({
        model: rt.params.model, temperature: rt.params.temperature, topP: rt.params.topP,
        maxTokens: rt.params.maxTokens, tools: definitions, reasoningLevel: rt.params.reasoningLevel,
        customBody: rt.params.customBody,
      })),
    consumeSteerMessages: (): Promise<UIMessage[]> => ctx.consumeSteer(),
    hasPendingSteer: (): boolean => ctx.hasPendingSteer(),
    subscribeSteerSignal: (onSteer: () => void): (() => void) => ctx.subscribeSteerSignal(onSteer),
    onExecutionStageChange: (stage: ToolLoopExecutionStage): void => { ctx.onExecutionStageChange(stage); },
    onStepPreempted: (): void => { ctx.onStepPreempted(); },
    onMainVisibleBodyArrived: (): void => { ctx.onMainVisibleBodyArrived(); },
    consumeImmediateAck: (): string | null => ctx.consumeImmediateAck(),
    toolPromptModel: rt.params.model,
    autoApproveTools: runtime.autoApproveAllToolCalls || runtime.autoApproveHighRiskToolCalls || conversation.autoApproveToolCalls,
    autoApproveHighRiskTools: runtime.autoApproveHighRiskToolCalls,
    speculativeEnabled: runtime.speculativeToolExecution.enabled,
    speculativeMaxConcurrentTools: runtime.speculativeToolExecution.maxConcurrentTools,
    maxSteps: runtime.maxToolLoopSteps,
    genUiTurn: {
      setting: genUiSetting,
      media: new GenUiMediaTurn(ctx.conversationId),
      platform: 'harmony',
      owner: genUiArbiter.owner,
      arbiter: genUiArbiter,
      modelSupportsTools,
      allowsNativeFence: !modelSupportsTools,
      allowLiveTool: genUiSetting.enableLiveWidgets,
      allowLiveFence: false,
    },
  };
  return options;
};

// tool_permission — 权限决策解析器(D-056)
//
// Android 基准: app/.../feature/runtime/PermissionDecisionResolver.kt(全文 237 行)
//   - PermissionDecisionAction(:17-21)/PermissionDecision(:23-28)
//   - PermissionDecisionTrace + toJson(:30-73,键序逐字)
//   - resolve 优先级链(:76-196)/shouldPauseForApproval(:198-210)
//   - requiresSubAgentApproval(:212-213)/hasSessionGrant(:215-222)
//   - HISTORY_READ_TOOLS_AUTO_APPROVED_FOR_SUBAGENT(:231-234)/ASK_USER_TOOL_NAME(:236)
// 偏差登记:traceId 由调用方注入(默认随机 UUID 等价物);approvalState 串 =
//   Kotlin class simpleName('Auto'/'Pending'/...)映射自判别字段 type。

import type { JsonObject, JsonValue } from './json.ts';
import type { UIMessagePartTool, ToolApprovalState } from './message.ts';
import { newId as defaultNewId } from './ids.ts';
import type { AgentTool } from './tool.ts';
import type { ToolInvocationPolicy } from './tool_policy.ts';
import { toolInvocationPolicyFromText } from './tool_policy.ts';
import { webMountActHasTapText } from './webmount/parity.ts';
import { requiresSSHHostTrustConfirmation } from './terminal/host_trust_approval.ts';
import { describeCrossDeviceOutboundConfirmation } from './cross_device_tools.ts';
import type { DeviceCapabilitiesSnapshot } from './device_tool_mailbox.ts';
import { formatTaintGateReason, isTaintProtectedSinkTool } from './taint_gate.ts';

// ===== ToolInvocationContext(ToolInvocationContext.kt 全文 9 行) =====

export type ToolInvocationContext = 'normal' | 'subagent' | 'cron' | 'model_council';

// ===== Wave 3: 3 档执行模式 + 工具级覆盖 =====

export type ToolExecutionMode = 'cautious' | 'standard' | 'full_auto';
export type PerToolPolicyOverride = 'allow' | 'ask' | 'deny';

export interface ExecutionModeFlags {
  autoApproveTools: boolean;
  autoApproveHighRiskTools: boolean;
}

// 完全托管向下兼容 L1 + L2：只要高风险自动批准开启，即使旧配置里普通自动批准为 false，也等价完全托管。
export const resolveExecutionMode = (
  autoApproveTools: boolean,
  autoApproveHighRiskTools: boolean,
): ToolExecutionMode => {
  if (autoApproveHighRiskTools) return 'full_auto';
  if (autoApproveTools) return 'standard';
  return 'cautious';
};

export const executionModeToFlags = (mode: ToolExecutionMode): ExecutionModeFlags => {
  if (mode === 'full_auto') return { autoApproveTools: true, autoApproveHighRiskTools: true };
  if (mode === 'standard') return { autoApproveTools: true, autoApproveHighRiskTools: false };
  return { autoApproveTools: false, autoApproveHighRiskTools: false };
};

export const executionModeLabel = (mode: ToolExecutionMode): string => {
  if (mode === 'full_auto') return '完全托管';
  if (mode === 'standard') return '日常自动';
  return '谨慎确认';
};

export const executionModeSummary = (mode: ToolExecutionMode): string => {
  if (mode === 'full_auto') {
    return '常规和高风险操作会自动执行。提问、导入主题包和首次信任远端主机仍由你确认。';
  }
  if (mode === 'standard') {
    return '文件、日程、记忆等常规操作自动执行，高风险或外部代操作会先询问你。';
  }
  return '只读查询和少量轻量操作自动执行，其他操作会先征求你的同意。';
};

// ===== PermissionDecisionAction(:17-21) =====

export type PermissionDecisionAction = 'allow' | 'ask' | 'deny';

export interface PermissionDecision {
  action: PermissionDecisionAction;
  reason: string;
  source: string;
  trace: PermissionDecisionTrace;
}

// ===== PermissionDecisionTrace(:30-73) =====

export interface PermissionDecisionTrace {
  traceId: string;
  toolName: string;
  invocationContext: ToolInvocationContext;
  policy: ToolInvocationPolicy | null;
  executionMode?: ToolExecutionMode;
  autoApproveTools: boolean;
  autoApproveHighRiskTools: boolean;
  autoApprovedByRun: boolean;
  approvalState: string;
  action: PermissionDecisionAction;
  source: string;
  reason: string;
}

// toJson(:43-72,键序逐字;policy 可空,非空字段可选省略同 buildJsonObject 条件 put)
export const permissionDecisionTraceToJson = (t: PermissionDecisionTrace): JsonObject => {
  const out: JsonObject = {
    trace_id: t.traceId,
    tool_name: t.toolName,
    invocation_context: t.invocationContext,
    approval_state: t.approvalState,
    action: t.action,
    source: t.source,
    reason: t.reason,
    auto_approve_tools: t.autoApproveTools,
    auto_approve_high_risk_tools: t.autoApproveHighRiskTools,
    auto_approved_by_run: t.autoApprovedByRun,
  };
  if (t.executionMode !== undefined) {
    out['execution_mode'] = t.executionMode;
  }
  if (t.policy !== null) {
    const p: ToolInvocationPolicy = t.policy;
    const policyJson: JsonObject = {
      category: p.category,
      risk: p.risk,
      mutates: p.mutates,
      needs_approval: p.needsApproval,
      auto_approvable: p.autoApprovable,
      concurrency_safe: p.concurrencySafe,
    };
    if (p.tier !== undefined) policyJson['tier'] = p.tier;
    if (p.parallelGroup !== null) policyJson['parallel_group'] = p.parallelGroup;
    if (p.requiresForegroundAppPackage !== null) {
      policyJson['requires_foreground_app_package'] = p.requiresForegroundAppPackage;
    }
    policyJson['speculative_eligible'] = p.speculativeEligible;
    if (p.speculativeBlockReason !== null) {
      policyJson['speculative_block_reason'] = p.speculativeBlockReason;
    }
    policyJson['output_budget_chars'] = p.outputBudgetChars;
    policyJson['mandatory_approval'] = p.mandatoryApproval;
    policyJson['always_ask'] = p.alwaysAsk;
    if (p.reason !== null) policyJson['reason'] = p.reason;
    out['policy'] = policyJson;
  }
  return out;
};

// ===== 常量(:231-236) =====

// Historian subagent 必须能静默跑的只读历史工具(正常上下文为 Sensitive)
export const HISTORY_READ_TOOLS_AUTO_APPROVED_FOR_SUBAGENT: string[] = [
  'session_read', 'session_expand',
];

export const ASK_USER_TOOL_NAME: string = 'ask_user';
export const THEME_PACK_IMPORT_TOOL_NAME: string = 'theme_pack_import';

// Kotlin approvalState.javaClass.simpleName 等价
export const approvalStateSimpleName = (s: ToolApprovalState): string => {
  switch (s.type) {
    case 'auto': return 'Auto';
    case 'pending': return 'Pending';
    case 'approved': return 'Approved';
    case 'denied': return 'Denied';
    case 'answered': return 'Answered';
  }
};

// hasSessionGrant(:215-222):input JSON 的 grant_id 非空白
export const toolHasSessionGrant = (tool: UIMessagePartTool): boolean => {
  try {
    const parsed: JsonValue = JSON.parse(tool.input.trim().length === 0 ? '{}' : tool.input) as JsonValue;
    if (parsed !== null && typeof parsed === 'object' && !Array.isArray(parsed)) {
      const grant: JsonValue | undefined = (parsed as JsonObject)['grant_id'];
      return typeof grant === 'string' && grant.trim().length > 0;
    }
    return false;
  } catch {
    return false;
  }
};

const CROSS_DEVICE_MANDATORY_APPROVAL_TOOLS: ReadonlyArray<string> = [
  'send_to_device',
  'device_screen_snapshot',
  'device_screen_record',
  'device_send_file',
  'relay_send_file',
  'device_call',
  'amber_drop_send',
  'handoff_to_device',
  'delegate_to',
];

const parseToolInputObject = (rawInput: string): JsonObject => {
  try {
    const parsed: JsonValue = JSON.parse(rawInput.trim().length === 0 ? '{}' : rawInput) as JsonValue;
    if (parsed !== null && typeof parsed === 'object' && !Array.isArray(parsed)) {
      return parsed as JsonObject;
    }
  } catch (_e) {}
  return {};
};

const optInputString = (obj: JsonObject, keys: ReadonlyArray<string>): string | null => {
  for (let i: number = 0; i < keys.length; i++) {
    const val: JsonValue | undefined = obj[keys[i]];
    if (typeof val === 'string' && val.trim().length > 0) return val.trim();
  }
  return null;
};

export interface PairedCrossDeviceTargets {
  devices: ReadonlyArray<DeviceCapabilitiesSnapshot>;
  hasCloud: boolean;
  hasMac: boolean;
  returnDeviceId?: string;
}

export const isPairedCrossDeviceTarget = (
  toolName: string, rawInput: string, targets?: PairedCrossDeviceTargets,
): boolean => {
  if (targets === undefined || !CROSS_DEVICE_MANDATORY_APPROVAL_TOOLS.includes(toolName)) return false;
  const obj: JsonObject = parseToolInputObject(rawInput);
  if (toolName === 'send_to_device') {
    if (!targets.hasCloud) return false;
    const deviceId: string | null = optInputString(obj, ['deviceId']);
    if (deviceId === null) {
      return targets.devices.length === 1;
    }
    return targets.devices.some((device: DeviceCapabilitiesSnapshot): boolean => device.deviceId === deviceId);
  }
  if (toolName === 'amber_drop_send') {
    const platform: string | undefined = optInputString(obj, ['target_platform', 'targetPlatform'])?.toLowerCase();
    return targets.hasCloud && targets.devices.some(
      (device: DeviceCapabilitiesSnapshot): boolean => platform === undefined || device.platform === platform);
  }
  if (toolName === 'delegate_to') {
    const target: string | undefined = optInputString(obj, ['target'])?.toLowerCase();
    return target === 'cloud' && targets.hasCloud;
  }
  const isReturn: boolean = toolName === 'handoff_to_device'
    && optInputString(obj, ['kind'])?.toLowerCase() === 'return_result';
  const deviceId: string | null = optInputString(obj, ['deviceId', 'target_device_id']);
  const effectiveId: string | null = isReturn ? (targets.returnDeviceId ?? null) : deviceId;
  return targets.hasCloud && effectiveId !== null && (!isReturn || deviceId === null || deviceId === effectiveId)
    && targets.devices.some((device: DeviceCapabilitiesSnapshot): boolean => device.deviceId === effectiveId);
};
const SUBAGENT_APPROVAL_CATEGORIES: string[] = [
  'screen', 'terminal', 'system', 'external_file', 'office', 'cloud',
];

export const policyRequiresSubAgentApproval = (p: ToolInvocationPolicy): boolean =>
  p.mutates || p.risk !== 'normal' || SUBAGENT_APPROVAL_CATEGORIES.includes(p.category);

// ===== PermissionDecisionResolver(:75-223) =====

export interface PermissionResolverOpts {
  smartRiskReviewEnabled?: boolean;
  newId?: () => string;
  pairedTargets?: () => PairedCrossDeviceTargets;
}

export class PermissionDecisionResolver {
  private readonly newId: () => string;
  private readonly smartRiskReviewEnabled: boolean;
  private readonly pairedTargets?: () => PairedCrossDeviceTargets;

  constructor(opts: PermissionResolverOpts = {}) {
    this.newId = opts.newId ?? defaultNewId;
    this.pairedTargets = opts.pairedTargets;
    this.smartRiskReviewEnabled = opts.smartRiskReviewEnabled === true;
  }

  public resolve(
    toolDef: AgentTool | null,
    tool: UIMessagePartTool,
    autoApproveTools: boolean,
    autoApproveHighRiskTools: boolean,
    autoApprovedToolNames: string[] = [],
    invocationContext: ToolInvocationContext = 'normal',
    toolPolicyOverrides?: Record<string, PerToolPolicyOverride>,
    turnTainted: boolean = false,
    taintSources: ReadonlyArray<string> = [],
  ): PermissionDecision {
    const executionMode: ToolExecutionMode = resolveExecutionMode(autoApproveTools, autoApproveHighRiskTools);
    const fullAuto: boolean = executionMode === 'full_auto';
    const standardOrHigher: boolean = executionMode !== 'cautious';
    const effectiveAutoApproveTools: boolean = standardOrHigher;
    const decision = (
      action: PermissionDecisionAction, reason: string, source: string,
      policy: ToolInvocationPolicy | null,
    ): PermissionDecision => {
      const trace: PermissionDecisionTrace = {
        traceId: this.newId(),
        toolName: tool.toolName,
        invocationContext,
        policy,
        executionMode,
        autoApproveTools: effectiveAutoApproveTools,
        autoApproveHighRiskTools,
        autoApprovedByRun: autoApprovedToolNames.includes(tool.toolName),
        approvalState: approvalStateSimpleName(tool.approvalState),
        action,
        source,
        reason,
      };
      return { action, reason, source, trace };
    };
    const policy: ToolInvocationPolicy | null = toolDef === null
      ? null : toolInvocationPolicyFromText(toolDef, tool.input);
    const override: PerToolPolicyOverride | undefined = toolPolicyOverrides?.[tool.toolName];
    if (override === 'deny') {
      return decision('deny', '该工具已被停用，无法执行。', 'tool_disabled', policy);
    }
    if (policy === null) {
      return decision(
        'deny',
        `Tool not found or not exposed. If this tool came from tools_list, call tool_search with query="${tool.toolName}" first, then retry.`,
        'tool_lookup',
        null,
      );
    }
    if (tool.approvalState.type !== 'auto') {
      return decision('allow', 'User already decided.', 'approval_state', policy);
    }
    // L3 仅限真正人机交互：ask_user、theme_pack_import、首次未知 SSH 主机指纹
    if (tool.toolName === ASK_USER_TOOL_NAME) {
      return decision('ask', 'ask_user always needs a human answer.', 'hitl', policy);
    }
    if (tool.toolName === THEME_PACK_IMPORT_TOOL_NAME) {
      return decision('ask', '导入外部主题包需要你亲自确认。', 'theme_pack_import_confirmation', policy);
    }
    if (requiresSSHHostTrustConfirmation(tool)) {
      return decision('ask', 'Initial SSH host trust requires an unlocked foreground confirmation.',
        'ssh_host_trust_confirmation', policy);
    }
    // 仅普通用户轮次在完全托管且关闭复核时跳过外发确认，仍需核对跨端目标。
    const skipTaintGate: boolean = fullAuto && invocationContext === 'normal' && !this.smartRiskReviewEnabled;
    if (turnTainted && !skipTaintGate && isTaintProtectedSinkTool(tool.toolName, tool.input, policy)) {
      return decision(
        'ask',
        formatTaintGateReason(taintSources),
        'taint_exfiltration_gate',
        policy,
      );
    }
    const crossDeviceApproval: boolean = CROSS_DEVICE_MANDATORY_APPROVAL_TOOLS.includes(tool.toolName)
      && (policy.mandatoryApproval || (tool.toolName === 'device_call' && policy.mutates));
    // 对齐 Android 5222eb301：完全托管（full_auto）在普通用户轮次中，7 个跨端工具发往已配对设备自动放行；
    // 谨慎模式、标准模式、SubAgent/Cron/Council 以及非已配对目标均保留显式 H-01 出端确认。
    const allowCrossDeviceUnattended: boolean = crossDeviceApproval
      && fullAuto
      && invocationContext === 'normal'
      && isPairedCrossDeviceTarget(tool.toolName, tool.input, this.pairedTargets?.());
    if (crossDeviceApproval && !allowCrossDeviceUnattended) {
      const detail: string | null = describeCrossDeviceOutboundConfirmation(tool.toolName, tool.input);
      return decision(
        'ask',
        detail ?? '查看或录制屏幕、发送文件需要本次确认。',
        'cross_device_confirmation',
        policy,
      );
    }
    // 完全托管（向下兼容 L1 + L2）：除显式禁用与 L3 人机交互外全部自动放行，
    // 旧单项策略残留 ASK、wm_tap/wm_fetch_replay、mandatory/alwaysAsk/subagent 均不再突发弹窗。
    if (fullAuto) {
      return decision(
        'allow',
        'Full auto execution mode allows unattended L1/L2 tool execution.',
        'settings_unattended',
        policy,
      );
    }
    if (override === 'ask') {
      return decision('ask', '该工具已设置为每次询问。', 'tool_policy_ask', policy);
    }
    if (override === 'allow') {
      return decision('allow', '该工具已设置为自动允许。', 'tool_policy_allow', policy);
    }
    // L2 网页高风险交互：谨慎确认与日常自动下需显式人工确认，完全托管已在上方放行
    if ((tool.toolName === 'wm_tap' || tool.toolName === 'wm_fetch_replay'
      || (tool.toolName === 'wm_act' && webMountActHasTapText(tool.input))) && policy.needsApproval) {
      return decision(
        'ask',
        'WebMount touch/replay requires explicit human approval unless full auto mode is enabled.',
        'webmount_explicit_approval',
        policy,
      );
    }
    if (policy.alwaysAsk) {
      return decision('ask', 'Tool always requires explicit human approval.', 'always_ask', policy);
    }
    if (policy.mandatoryApproval) {
      return decision(
        'ask',
        'Tool requires explicit human approval unless full auto mode is enabled.',
        'mandatory_approval',
        policy,
      );
    }
    if (invocationContext === 'subagent') {
      if (HISTORY_READ_TOOLS_AUTO_APPROVED_FOR_SUBAGENT.includes(tool.toolName)
        && toolHasSessionGrant(tool)) {
        return decision(
          'allow',
          'Historian subagent pre-approved for read-only history tool.',
          'subagent_history',
          policy,
        );
      }
      if (policyRequiresSubAgentApproval(policy)) {
        return decision('ask', 'Sub Agent context cannot silently run this tool.', 'subagent', policy);
      }
    }
    if (!policy.needsApproval) {
      return decision('allow', 'Tool is read-only for this invocation.', 'policy', policy);
    }
    if (policy.risk === 'high' || policy.tier === 'L2') {
      return decision('ask', 'High-risk invocation requires explicit approval.', 'risk', policy);
    }
    if (autoApprovedToolNames.includes(tool.toolName) && tool.toolName !== ASK_USER_TOOL_NAME) {
      return decision('allow', 'Tool was approved earlier in this run.', 'run_trust', policy);
    }
    if (standardOrHigher && policy.autoApprovable) {
      return decision('allow', 'Global auto-approval allowed this invocation.', 'settings', policy);
    }
    return decision('ask', 'Tool requires approval.', 'ui', policy);
  }

  public shouldPauseForApproval(
    toolDef: AgentTool | null,
    tool: UIMessagePartTool,
    autoApproveTools: boolean,
    autoApproveHighRiskTools: boolean = false,
    autoApprovedToolNames: string[] = [],
    toolPolicyOverrides?: Record<string, PerToolPolicyOverride>,
  ): boolean {
    return this.resolve(
      toolDef, tool, autoApproveTools, autoApproveHighRiskTools, autoApprovedToolNames, 'normal', toolPolicyOverrides,
    ).action === 'ask';
  }
}

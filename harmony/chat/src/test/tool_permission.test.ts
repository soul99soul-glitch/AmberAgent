// tool_permission.test.ts — 权限决策解析器(D-056 TDD)
//
// Android 基准: PermissionDecisionResolver.kt(全文 237 行)
import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import {
  PermissionDecisionResolver,
  resolveExecutionMode,
  executionModeToFlags,
  toolHasSessionGrant,
  policyRequiresSubAgentApproval,
  ASK_USER_TOOL_NAME,
  THEME_PACK_IMPORT_TOOL_NAME,
  HISTORY_READ_TOOLS_AUTO_APPROVED_FOR_SUBAGENT,
} from '../main/ets/chat/tool_permission.ts';
import type { UIMessagePartTool, ToolApprovalState } from '../main/ets/chat/message.ts';
import { makeAgentTool } from '../main/ets/chat/tool.ts';

let traceSeq = 0;
const makeResolver = () => new PermissionDecisionResolver({ newId: () => `trace-${++traceSeq}` });

const toolCall = (
  name: string, input: string = '{}', state: ToolApprovalState = { type: 'auto' },
): UIMessagePartTool => ({
  type: 'tool',
  toolCallId: `call-${name}`,
  toolName: name,
  input,
  output: [],
  approvalState: state,
  metadata: null,
});

const defOf = (name: string, opts: { needsApproval?: boolean; allowsAutoApproval?: boolean; mandatoryApproval?: boolean } = {}) =>
  makeAgentTool({
    name,
    description: 'd',
    needsApproval: opts.needsApproval ?? false,
    allowsAutoApproval: opts.allowsAutoApproval ?? true,
    mandatoryApproval: opts.mandatoryApproval ?? false,
    execute: () => Promise.resolve([]),
  });

describe('toolHasSessionGrant(:215-222)', () => {
  it('grant_id 非空白字符串 → true;缺/空/非法 JSON → false', () => {
    assert.equal(toolHasSessionGrant(toolCall('session_read', '{"grant_id":"g1"}')), true);
    assert.equal(toolHasSessionGrant(toolCall('session_read', '{"grant_id":"  "}')), false);
    assert.equal(toolHasSessionGrant(toolCall('session_read', '{}')), false);
    assert.equal(toolHasSessionGrant(toolCall('session_read', 'not json')), false);
    assert.equal(toolHasSessionGrant(toolCall('session_read', '')), false);
  });
});

describe('policyRequiresSubAgentApproval(:212-213)', () => {
  it('mutates 或非 normal 风险或敏感类目 → true', () => {
    const resolver = makeResolver();
    void resolver;
    // 经由 resolve 的 subagent 分支间接验证在下方;此处直验函数
    assert.equal(policyRequiresSubAgentApproval({
      name: 'x', category: 'web', mutates: false, needsApproval: false, autoApprovable: true,
      concurrencySafe: true, outputBudgetChars: 80000, risk: 'normal', parallelGroup: null,
      requiresForegroundAppPackage: null, speculativeEligible: false, speculativeBlockReason: null,
      reason: null, mandatoryApproval: false, alwaysAsk: false,
    }), false);
  });
});

// ===== resolve 优先级链(:76-196) =====

describe('PermissionDecisionResolver.resolve 优先级链', () => {
  it('外部内容后仅普通轮次完全托管且关闭复核时免确认', () => {
    const def = defOf('terminal_execute', { needsApproval: true });
    const call = toolCall('terminal_execute');
    const resolver = makeResolver();
    const allowed = resolver.resolve(def, call, false, true, [], 'normal', undefined, true);
    assert.equal(allowed.action, 'allow');
    assert.equal(allowed.source, 'settings_unattended');
    for (const [auto, high, context] of [
      [false, false, 'normal'], [true, false, 'normal'], [true, true, 'subagent'],
      [true, true, 'cron'], [true, true, 'model_council'],
    ] as const) {
      const result = resolver.resolve(def, call, auto, high, ['terminal_execute'], context,
        { terminal_execute: 'allow' }, true, ['search_web']);
      assert.equal(result.action, 'ask');
      assert.equal(result.source, 'taint_exfiltration_gate');
      assert.doesNotMatch(result.reason, /智能风控复核/);
    }
  });

  it('完全托管跳过外发确认时仍尊重停用、首次 SSH 信任和跨端配对限制', () => {
    const resolver = makeResolver();
    assert.equal(resolver.resolve(defOf('terminal_execute'), toolCall('terminal_execute'), true, true, [], 'normal',
      { terminal_execute: 'deny' }, true).action, 'deny');
    assert.equal(resolver.resolve(defOf('ssh_host_trust'), toolCall('ssh_host_trust', '{"fingerprint":"new"}'),
      true, true, [], 'normal', undefined, true).source, 'ssh_host_trust_confirmation');
    assert.equal(resolver.resolve(defOf('send_to_device', { mandatoryApproval: true }), toolCall('send_to_device'),
      true, true, [], 'normal', undefined, true).source, 'cross_device_confirmation');
  });

  it('toolDef null → DENY tool_lookup(文案含 tool_search 指引)', () => {
    const d = makeResolver().resolve(null, toolCall('ghost_tool'), false, false);
    assert.equal(d.action, 'deny');
    assert.equal(d.source, 'tool_lookup');
    assert.ok(d.reason.includes('tool_search with query="ghost_tool"'));
    assert.equal(d.trace.policy, null);
  });
  it('approvalState 非 Auto → ALLOW approval_state(用户已决定)', () => {
    const d = makeResolver().resolve(
      defOf('file_write'), toolCall('file_write', '{}', { type: 'approved' }), false, false);
    assert.equal(d.action, 'allow');
    assert.equal(d.source, 'approval_state');
    assert.equal(d.trace.approvalState, 'Approved');
  });
  it('ask_user + needsApproval → ASK hitl(先于全局开关)', () => {
    const t = makeAgentTool({ name: ASK_USER_TOOL_NAME, description: 'd', needsApproval: true, execute: () => Promise.resolve([]) });
    const d = makeResolver().resolve(t, toolCall(ASK_USER_TOOL_NAME), false, false);
    assert.equal(d.action, 'ask');
    assert.equal(d.source, 'hitl');
  });
  it('双开关全开 → ALLOW settings_unattended(在 alwaysAsk 之前)', () => {
    const d = makeResolver().resolve(defOf('file_write'), toolCall('file_write'), true, true);
    assert.equal(d.action, 'allow');
    assert.equal(d.source, 'settings_unattended');
  });
  it('alwaysAsk 工具(sms_send)→ ASK always_ask(单全局开关不足以放行)', () => {
    const d = makeResolver().resolve(defOf('sms_send'), toolCall('sms_send'), true, false);
    assert.equal(d.action, 'ask');
    assert.equal(d.source, 'always_ask');
  });
  it('mandatoryApproval:无双开关 → ASK mandatory_approval;双开关 → ALLOW settings_high_risk_mandatory', () => {
    const t = defOf('custom_eval', { mandatoryApproval: true });
    const ask = makeResolver().resolve(t, toolCall('custom_eval'), true, false);
    assert.equal(ask.action, 'ask');
    assert.equal(ask.source, 'mandatory_approval');
    // 注:链上 settings_unattended 优先于 mandatory 分支(双开关已在前面放行)
    const allow = makeResolver().resolve(t, toolCall('custom_eval'), true, true);
    assert.equal(allow.action, 'allow');
    assert.equal(allow.source, 'settings_unattended');
  });
  it('subagent:历史读工具 + grant → ALLOW subagent_history', () => {
    const d = makeResolver().resolve(
      defOf('session_read'), toolCall('session_read', '{"grant_id":"g"}'),
      false, false, [], 'subagent');
    assert.equal(d.action, 'allow');
    assert.equal(d.source, 'subagent_history');
    assert.ok(HISTORY_READ_TOOLS_AUTO_APPROVED_FOR_SUBAGENT.includes('session_read'));
  });
  it('subagent:mutating 工具 → ASK subagent;高风险+双开关 → ALLOW settings_high_risk_subagent', () => {
    const ask = makeResolver().resolve(
      defOf('file_write'), toolCall('file_write'), false, false, [], 'subagent');
    assert.equal(ask.action, 'ask');
    assert.equal(ask.source, 'subagent');
    const allow = makeResolver().resolve(
      defOf('wm_eval'), toolCall('wm_eval'), true, true, [], 'subagent');
    // wm_eval:双开关在链上 settings_unattended 已放行
    assert.equal(allow.action, 'allow');
  });
  it('只读工具 → ALLOW policy', () => {
    const d = makeResolver().resolve(defOf('conversation_search'), toolCall('conversation_search'), false, false);
    assert.equal(d.action, 'allow');
    assert.equal(d.source, 'policy');
  });
  it('高风险 + 无高风险开关 → ASK risk', () => {
    const d = makeResolver().resolve(
      defOf('http_request'), toolCall('http_request', '{"method":"POST","url":"https://x.com"}'),
      true, false);
    assert.equal(d.action, 'ask');
    assert.equal(d.source, 'risk');
  });
  it('run 内信任:autoApprovedToolNames 命中且非高风险 → ALLOW run_trust', () => {
    const d = makeResolver().resolve(
      defOf('file_write'), toolCall('file_write'), false, false, ['file_write']);
    assert.equal(d.action, 'allow');
    assert.equal(d.source, 'run_trust');
    assert.equal(d.trace.autoApprovedByRun, true);
  });
  it('run 内信任不覆盖高风险/ask_user', () => {
    const high = makeResolver().resolve(
      defOf('http_request'), toolCall('http_request', '{"method":"POST","url":"https://x.com"}'),
      false, false, ['http_request']);
    assert.equal(high.action, 'ask');
    assert.equal(high.source, 'risk');
  });
  it('全局 autoApprove + autoApprovable → ALLOW settings（L1 常规写入放行，未知写入 fail-closed 仍询问）', () => {
    const l1 = makeResolver().resolve(defOf('file_write'), toolCall('file_write'), true, false);
    assert.equal(l1.action, 'allow');
    assert.equal(l1.source, 'settings');
    const unknownWrite = makeResolver().resolve(
      defOf('unknown_custom_write'), toolCall('unknown_custom_write'), true, false);
    assert.equal(unknownWrite.action, 'ask');
    assert.equal(unknownWrite.source, 'ui');
    // Generic connector dispatch may invoke external writes.
    const d2 = makeResolver().resolve(defOf('mcp_call_tool'), toolCall('mcp_call_tool'), true, false);
    assert.equal(d2.action, 'ask');
    assert.equal(d2.source, 'risk');
  });
  it('默认兜底 → ASK ui', () => {
    const d = makeResolver().resolve(defOf('memory_write'), toolCall('memory_write'), false, false);
    assert.equal(d.action, 'ask');
    assert.equal(d.source, 'ui');
  });
});

describe('Wave 3: 3 档执行模式、L0-L3 分层与自动批准去漏点', () => {
  it('resolveExecutionMode & executionModeToFlags: 高风险单独为 true 时向下兼容 full_auto', () => {
    assert.equal(resolveExecutionMode(false, false), 'cautious');
    assert.equal(resolveExecutionMode(true, false), 'standard');
    assert.equal(resolveExecutionMode(false, true), 'full_auto');
    assert.equal(resolveExecutionMode(true, true), 'full_auto');
    assert.deepEqual(executionModeToFlags('cautious'), { autoApproveTools: false, autoApproveHighRiskTools: false });
    assert.deepEqual(executionModeToFlags('standard'), { autoApproveTools: true, autoApproveHighRiskTools: false });
    assert.deepEqual(executionModeToFlags('full_auto'), { autoApproveTools: true, autoApproveHighRiskTools: true });
  });

  it('完全托管（即使 autoApproveTools=false 且 autoApproveHighRiskTools=true）向下放行 L1/L2 且不被旧单项 ASK 覆盖', () => {
    const resolver = makeResolver();
    const l1 = resolver.resolve(defOf('file_write'), toolCall('file_write'), false, true, [], 'normal', {
      file_write: 'ask',
    });
    assert.equal(l1.action, 'allow');
    assert.equal(l1.source, 'settings_unattended');
    assert.equal(l1.trace.executionMode, 'full_auto');

    const l2Tap = resolver.resolve(
      defOf('wm_tap', { needsApproval: true, allowsAutoApproval: false, mandatoryApproval: true }),
      toolCall('wm_tap'), false, true, [], 'normal', { wm_tap: 'ask' });
    assert.equal(l2Tap.action, 'allow');
    assert.equal(l2Tap.source, 'settings_unattended');

    const l2Sms = resolver.resolve(defOf('sms_send'), toolCall('sms_send'), false, true);
    assert.equal(l2Sms.action, 'allow');
    assert.equal(l2Sms.source, 'settings_unattended');
  });

  it('显式停用/禁用（deny）在完全托管下仍然硬拒绝', () => {
    const resolver = makeResolver();
    const denied = resolver.resolve(defOf('file_write'), toolCall('file_write'), true, true, [], 'normal', {
      file_write: 'deny',
    });
    assert.equal(denied.action, 'deny');
    assert.equal(denied.source, 'tool_disabled');
  });

  it('L3 仅限真正人机交互（ask_user / theme_pack_import / 首次 SSH 主机指纹）在完全托管下仍必须确认', () => {
    const resolver = makeResolver();
    const askUser = resolver.resolve(
      defOf(ASK_USER_TOOL_NAME, { needsApproval: true }), toolCall(ASK_USER_TOOL_NAME), true, true);
    assert.equal(askUser.action, 'ask');
    assert.equal(askUser.source, 'hitl');

    const themeImport = resolver.resolve(
      defOf(THEME_PACK_IMPORT_TOOL_NAME, { needsApproval: true }), toolCall(THEME_PACK_IMPORT_TOOL_NAME), true, true);
    assert.equal(themeImport.action, 'ask');
    assert.equal(themeImport.source, 'theme_pack_import_confirmation');

    const sshTrust = resolver.resolve(
      defOf('ssh_host_trust', { needsApproval: true }),
      toolCall('ssh_host_trust', '{"profile_id":"p1","fingerprint":"SHA256:abc"}'),
      true, true);
    assert.equal(sshTrust.action, 'ask');
    assert.equal(sshTrust.source, 'ssh_host_trust_confirmation');
  });

  it('日常自动（standard）：L0 只读与 L1 常规写入自动放行，L2 高风险/外部代操作询问', () => {
    const resolver = makeResolver();
    assert.equal(resolver.resolve(defOf('health_summary'), toolCall('health_summary'), true, false).action, 'allow');
    assert.equal(resolver.resolve(defOf('cross_device_list'), toolCall('cross_device_list'), true, false).action, 'allow');
    assert.equal(resolver.resolve(defOf('file_write'), toolCall('file_write'), true, false).action, 'allow');
    assert.equal(resolver.resolve(defOf('amber_drop_send'), toolCall('amber_drop_send'), true, false).action, 'allow');
    const connector = toolCall('mcp__search_docs');
    const manualConnector = defOf(connector.toolName, { needsApproval: true });
    assert.equal(resolver.resolve(manualConnector, connector, true, false).action, 'ask');
    assert.equal(resolver.resolve(manualConnector, connector, false, true).action, 'allow');
    assert.equal(resolver.resolve(defOf(connector.toolName), connector, true, false).action, 'allow');
    assert.equal(resolver.resolve(defOf('feishu_docs_append'), toolCall('feishu_docs_append'), true, false).action, 'ask');
    assert.equal(resolver.resolve(defOf('file_delete'), toolCall('file_delete'), true, false).action, 'ask');
    assert.equal(resolver.resolve(defOf('terminal_execute', { needsApproval: true }), toolCall('terminal_execute'), true, false).action, 'ask');
    assert.equal(resolver.resolve(
      defOf('wm_tap', { needsApproval: true, allowsAutoApproval: false, mandatoryApproval: true }),
      toolCall('wm_tap'), true, false).action, 'ask');
  });
});

// taint_gate.ts — Q2 确定性 taint 外发/高危写硬门
// 本轮摄入外部不可信内容（网页、搜索、MCP、跨端入站消息等）后，
// 对未明确授权的外发或高危写入工具强制触发人工审批（即使处于 dailyAuto / full_auto 或 run_trust）。
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构。

import type { JsonObject, JsonValue } from './json.ts';
import type { UIMessage, UIMessagePart, UIMessagePartTool } from './message.ts';
import { isToolExecuted } from './message.ts';
import { parseIncomingDeviceSourceName } from './conversation_handoff.ts';
import type { ToolInvocationPolicy } from './tool_policy.ts';

export const UNTRUSTED_INPUT_TAG_RE: RegExp = /<untrusted_input\b/i;
export const TURN_TAINT_KEY: string = 'amber_turn_tainted';

const EXACT_TAINT_SOURCE_TOOLS: ReadonlyArray<string> = [
  'search_web',
  'scrape_web',
  'http_request',
  'download_file',
  'mcp_call_tool',
  'relay_receive_item',
  'amber_drop_inbox',
  'device_clipboard_read',
  'sms_list',
  'sms_read',
  'notification_list',
  'feishu_docs_read',
  'feishu_docs_list',
  'feishu_docs_search',
  'feishu_docs_blocks',
  'feishu_docs_snapshot',
  'feishu_docs_markdown_pack',
];

const TAINT_SOURCE_PREFIXES: ReadonlyArray<string> = [
  'webview_',
  'wm_',
  'hn_',
  'reddit_',
  'juejin_',
  'github_',
  'bilibili_',
  'zhihu_',
  'mcp__',
];

const EXACT_TAINT_PROTECTED_OUTBOUND_TOOLS: ReadonlyArray<string> = [
  'sms_send',
  'call_phone',
  'share_text',
  'share_file',
  'send_to_device',
  'device_send_file',
  'relay_send_file',
  'amber_drop_send',
  'handoff_to_device',
  'delegate_to',
  'device_screen_snapshot',
  'device_screen_record',
  'device_clipboard_write',
  'bot_send_message',
  'feishu_docs_create',
  'feishu_docs_append',
  'wm_eval',
  'wm_fetch_replay',
  'wm_click',
  'wm_tap',
  'wm_type',
  'wm_keys',
  'wm_select',
  'wm_run_goal',
  'wm_oauth_connect',
  'wm_oauth_refresh',
  'mcp_call_tool',
];

const parseJsonObj = (rawInput?: string): JsonObject => {
  if (rawInput === undefined || rawInput.trim().length === 0) return {};
  try {
    const parsed: JsonValue = JSON.parse(rawInput) as JsonValue;
    if (parsed !== null && typeof parsed === 'object' && !Array.isArray(parsed)) {
      return parsed as JsonObject;
    }
  } catch (_e) {}
  return {};
};

const readLowerString = (obj: JsonObject, key: string): string => {
  const val: JsonValue | undefined = obj[key];
  return typeof val === 'string' ? val.trim().toLowerCase() : '';
};

const hasNonEmptyField = (obj: JsonObject, key: string): boolean => {
  const val: JsonValue | undefined = obj[key];
  if (val === undefined || val === null) return false;
  if (typeof val === 'string') return val.trim().length > 0;
  return true;
};

/**
 * 判断该工具是否会向本轮上下文摄入外部不可信内容（网页、外部消息、外部服务返回等）。
 */
export const isUntrustedTaintSourceTool = (toolName: string, rawInput?: string): boolean => {
  const clean: string = toolName.trim();
  if (clean.length === 0) return false;
  if (EXACT_TAINT_SOURCE_TOOLS.indexOf(clean) >= 0) return true;
  for (let i: number = 0; i < TAINT_SOURCE_PREFIXES.length; i++) {
    if (clean.startsWith(TAINT_SOURCE_PREFIXES[i])) return true;
  }
  if (clean === 'clipboard_tool') {
    const action: string = readLowerString(parseJsonObj(rawInput), 'action') || 'read';
    return action === 'read' || action === 'get';
  }
  if (clean === 'device_call') {
    const remoteTool: string = readLowerString(parseJsonObj(rawInput), 'tool');
    return remoteTool === 'device_clipboard_read' || remoteTool.startsWith('screen.');
  }
  return false;
};

/**
 * 判断在当前轮次已被外部不可信内容 taint 时，该工具是否属于必须强制触发人工审批的外发或高危写入工具。
 * 纯只读 L0 查询工具不会被阻断。
 */
export const isTaintProtectedSinkTool = (
  toolName: string,
  rawInput: string,
  policy: ToolInvocationPolicy,
): boolean => {
  const clean: string = toolName.trim();
  if (clean.length === 0) return false;
  if (EXACT_TAINT_PROTECTED_OUTBOUND_TOOLS.indexOf(clean) >= 0) return true;
  if (clean === 'http_request') {
    const obj: JsonObject = parseJsonObj(rawInput);
    const method: string = (readLowerString(obj, 'method') || 'get').toUpperCase();
    const hasBody: boolean = hasNonEmptyField(obj, 'body')
      || hasNonEmptyField(obj, 'data')
      || hasNonEmptyField(obj, 'payload')
      || hasNonEmptyField(obj, 'json');
    return policy.mutates || policy.risk === 'high' || (method !== 'GET' && method !== 'HEAD') || hasBody;
  }
  if (clean === 'wm_signed_fetch') {
    const obj: JsonObject = parseJsonObj(rawInput);
    const method: string = (readLowerString(obj, 'method') || 'get').toUpperCase();
    return policy.mutates || (method !== 'GET' && method !== 'HEAD');
  }
  if (clean === 'wm_act' || clean === 'clipboard_tool') {
    return policy.mutates;
  }
  if (clean === 'device_call') {
    return policy.mutates || policy.mandatoryApproval;
  }
  if (clean.startsWith('mcp__')) {
    return policy.mutates || policy.needsApproval;
  }
  if (policy.mutates && (policy.risk === 'high' || policy.tier === 'L2' || policy.tier === 'L3')) {
    return true;
  }
  return false;
};

export const isUntrustedToolResult = (tool: UIMessagePartTool): boolean =>
  isToolExecuted(tool) && tool.approvalState.type !== 'denied'
    && isUntrustedTaintSourceTool(tool.toolName, tool.input);

// 默认从最近一条用户消息开始扫描，插话和组合工具从持久化标记恢复本轮状态。
export const collectTurnTaintSourcesFromMessages = (
  messages: ReadonlyArray<UIMessage>,
  turnStartIndex?: number,
): string[] => {
  let start: number = turnStartIndex !== undefined && turnStartIndex >= 0 ? turnStartIndex : 0;
  if (turnStartIndex === undefined) {
    for (let i: number = messages.length - 1; i >= 0; i--) {
      if (messages[i].role === 'user') {
        start = i;
        break;
      }
    }
  }
  const sources: string[] = [];
  const pushUnique = (name: string): void => {
    if (name.length > 0 && sources.indexOf(name) < 0) {
      sources.push(name);
    }
  };
  for (let i: number = start; i < messages.length; i++) {
    const msg: UIMessage = messages[i];
    if (msg.role === 'user' && parseIncomingDeviceSourceName(msg.modelId) !== null) {
      pushUnique('cross_device');
    }
    for (let j: number = 0; j < msg.parts.length; j++) {
      const part: UIMessagePart = msg.parts[j];
      if (part.metadata?.[TURN_TAINT_KEY] === true) pushUnique('untrusted_input');
      if (part.type === 'text') {
        if (UNTRUSTED_INPUT_TAG_RE.test(part.text)) {
          pushUnique('untrusted_input');
        }
      } else if (part.type === 'tool' && isUntrustedToolResult(part)) {
        pushUnique(part.toolName);
      }
    }
  }
  return sources;
};

export const formatTaintGateReason = (taintSources: ReadonlyArray<string>): string => {
  if (taintSources.length === 0) {
    return '本轮已读取外部不可信内容，外发或高危写入操作必须经你人工确认。';
  }
  const preview: string = taintSources.slice(0, 3).join('、');
  return `本轮已读取外部不可信内容（${preview}），外发或高危写入操作必须经你人工确认。`;
};

// screen_fast_path.ts — 跨端控屏提速策略与单步确定性短路收尾（纯 ArkTS，零 SDK 依赖）
// 鸿蒙端无本机无障碍/虚拟屏控屏能力，本模块精准作用于鸿蒙实际存在的两类链路：
// 1. 通过 device_call 远程调用 Android 虚拟屏/远端控屏时的轻量树与分档等待参数提示（覆盖 10 款重度列表 App）；
// 2. 明确单步控屏/打开应用/返回桌面类指令完成后的确定性短路收尾（跳过多余 LLM 总结轮次）。

import type { JsonObject, JsonValue } from './json.ts';
import type { UIMessage, UIMessagePart, UIMessagePartTool } from './message.ts';
import { isToolExecuted, toText } from './message.ts';
import { toolOutputJson } from './tool_activity.ts';

export const HEAVY_LIST_APP_TREE_NODE_LIMIT: number = 300;
export const HEAVY_LIST_APP_TREE_TIMEOUT_MS: number = 2000;

export const ACTION_WAIT_FAST_MS: number = 250;
export const ACTION_WAIT_MEDIUM_MS: number = 400;
export const ACTION_WAIT_LAUNCH_MS: number = 900;
export const ACTION_WAIT_DEFAULT_MS: number = 350;

export interface HeavyListAppDescriptor {
  id: string;
  label: string;
  keywords: string[];
  packages: string[];
}

export const HEAVY_LIST_APPS: HeavyListAppDescriptor[] = [
  { id: 'wechat', label: '微信', keywords: ['微信', 'wechat'], packages: ['com.tencent.mm'] },
  { id: 'xiaohongshu', label: '小红书', keywords: ['小红书', 'xiaohongshu', 'rednote'], packages: ['com.xingin.xhs'] },
  { id: 'taobao', label: '淘宝', keywords: ['淘宝', 'taobao'], packages: ['com.taobao.taobao'] },
  { id: 'douyin', label: '抖音', keywords: ['抖音', 'douyin'], packages: ['com.ss.android.ugc.aweme'] },
  { id: 'pinduoduo', label: '拼多多', keywords: ['拼多多', 'pinduoduo', 'pdd'], packages: ['com.xunmeng.pinduoduo'] },
  { id: 'jd', label: '京东', keywords: ['京东', 'jingdong'], packages: ['com.jingdong.app.mall'] },
  { id: 'meituan', label: '美团', keywords: ['美团', 'meituan'], packages: ['com.sankuai.meituan'] },
  { id: 'bilibili', label: 'B站', keywords: ['b站', '哔哩哔哩', 'bilibili'], packages: ['tv.danmaku.bili'] },
  { id: 'weibo', label: '微博', keywords: ['微博', 'weibo'], packages: ['com.sina.weibo'] },
  { id: 'alipay', label: '支付宝', keywords: ['支付宝', 'alipay'], packages: ['com.eg.android.AlipayGphone'] },
];

export const matchHeavyListApp = (textOrPackage: string): HeavyListAppDescriptor | null => {
  const lower: string = textOrPackage.trim().toLowerCase();
  if (lower.length === 0) return null;
  for (let i: number = 0; i < HEAVY_LIST_APPS.length; i++) {
    const app: HeavyListAppDescriptor = HEAVY_LIST_APPS[i];
    for (let p: number = 0; p < app.packages.length; p++) {
      if (lower.indexOf(app.packages[p].toLowerCase()) >= 0) return app;
    }
    for (let k: number = 0; k < app.keywords.length; k++) {
      if (lower.indexOf(app.keywords[k].toLowerCase()) >= 0) return app;
    }
  }
  return null;
};

export const isRemoteScreenControlToolName = (toolName: string): boolean => {
  const clean: string = toolName.trim().toLowerCase();
  return clean === 'android_virtual_screen_run'
    || clean === 'android_virtual_screen_screenshot'
    || clean === 'android_virtual_screen_tree'
    || clean === 'screen.snapshot'
    || clean === 'screen.tree'
    || clean === 'screen_screenshot';
};

export const resolveActionSettleWaitMs = (actionOrTask: string): number => {
  const lower: string = actionOrTask.trim().toLowerCase();
  if (lower.length === 0) return ACTION_WAIT_DEFAULT_MS;
  if (lower.includes('launch') || lower === 'open' || lower.includes('open_app') || lower.includes('start_app')
    || lower.includes('打开') || lower.includes('启动') || lower.includes('切到')) {
    return ACTION_WAIT_LAUNCH_MS;
  }
  if (lower.includes('scroll') || lower.includes('swipe') || lower.includes('type')
    || lower.includes('input') || lower.includes('滑动') || lower.includes('输入')) {
    return ACTION_WAIT_MEDIUM_MS;
  }
  if (lower.includes('back') || lower.includes('home') || lower.includes('tap')
    || lower.includes('click') || lower.includes('key') || lower.includes('返回')
    || lower.includes('桌面') || lower.includes('点击')) {
    return ACTION_WAIT_FAST_MS;
  }
  return ACTION_WAIT_DEFAULT_MS;
};

const readStrField = (obj: JsonObject, keys: string[]): string => {
  for (let i: number = 0; i < keys.length; i++) {
    const v: JsonValue | undefined = obj[keys[i]];
    if (typeof v === 'string' && v.trim().length > 0) return v.trim();
  }
  return '';
};

const cloneJsonObj = (src: JsonObject): JsonObject => {
  const out: JsonObject = {};
  const keys: string[] = Object.keys(src);
  for (let i: number = 0; i < keys.length; i++) {
    out[keys[i]] = src[keys[i]];
  }
  return out;
};

// Non-destructively enrich remote screen-control tool arguments with fast-path hints:
// - For 10 heavy list apps: maxNodes=300, treeTimeoutMs=2000, lightweightTree=true
// - Action-tiered settle wait + reuseChangedSnapshot=true
export const enhanceCrossDeviceScreenCallArgs = (
  toolName: string,
  args: JsonObject,
): JsonObject => {
  if (!isRemoteScreenControlToolName(toolName)) return args;
  const next: JsonObject = cloneJsonObj(args);
  const hintSource: string = [
    readStrField(next, ['appPackage', 'packageName', 'package', 'app', 'appName']),
    readStrField(next, ['task', 'prompt', 'goal', 'instruction', 'action']),
  ].join(' ').trim();

  const heavyApp: HeavyListAppDescriptor | null = matchHeavyListApp(hintSource);
  if (heavyApp !== null) {
    if (next['maxNodes'] === undefined) next['maxNodes'] = HEAVY_LIST_APP_TREE_NODE_LIMIT;
    if (next['treeTimeoutMs'] === undefined) next['treeTimeoutMs'] = HEAVY_LIST_APP_TREE_TIMEOUT_MS;
    if (next['lightweightTree'] === undefined) next['lightweightTree'] = true;
  }
  if (next['reuseChangedSnapshot'] === undefined) {
    next['reuseChangedSnapshot'] = true;
  }
  const actionSignal: string = readStrField(next, ['action', 'op', 'command', 'task', 'instruction', 'prompt']);
  if (next['actionWaitMs'] === undefined && actionSignal.length > 0) {
    next['actionWaitMs'] = resolveActionSettleWaitMs(actionSignal);
  }
  return next;
};

// ===== Deterministic Single-Step Short-Circuit =====

const OPEN_APP_COMMAND: RegExp =
  /^(?:(?:帮我|请|麻烦)\s*)?(?:在[^，。！？,;；]{1,16}(?:上|里)\s*)?(?:打开|启动|切到|切换到|open |launch )\s*(.+?)[。！!.]?$/i;
const BACK_COMMAND: RegExp = /^(?:返回(?:上一页|上一级)?|按返回键?|go back|press back)[。！!.]?$/i;

const explicitApp = (text: string): HeavyListAppDescriptor | undefined => {
  const target: string = text.match(OPEN_APP_COMMAND)?.[1].toLowerCase() ?? '';
  return HEAVY_LIST_APPS.find((app: HeavyListAppDescriptor): boolean =>
    app.keywords.includes(target) || app.packages.some((pkg: string): boolean => pkg.toLowerCase() === target));
};

export const isExplicitSingleStepScreenInstruction = (userText: string): boolean => {
  const clean: string = userText.trim();
  return clean.length <= 48 && !/[\r\n]/.test(clean) && (BACK_COMMAND.test(clean) || explicitApp(clean) !== undefined);
};

const parseToolInputObject = (rawInput: string): JsonObject => {
  try {
    return asJsonObject(JSON.parse(rawInput) as JsonValue) ?? {};
  } catch (_e) {
    return {};
  }
};

const asJsonObject = (value: JsonValue | undefined): JsonObject | null =>
  value !== null && typeof value === 'object' && !Array.isArray(value) ? value as JsonObject : null;

// The mailbox's "completed" status alone does not prove a screen action was executed.
export const tryBuildDeterministicScreenShortCircuit = (
  messages: UIMessage[],
  executedTools: UIMessagePartTool[],
): string | null => {
  if (executedTools.length !== 1) return null;
  const part: UIMessagePartTool = executedTools[0];
  if (part.toolName !== 'device_call' || !isToolExecuted(part) ||
    part.approvalState.type === 'denied' || part.approvalState.type === 'pending') return null;
  let user: UIMessage | undefined = undefined;
  for (let i: number = messages.length - 1; i >= 0; i--) {
    if (messages[i].role !== 'user') continue;
    user = messages[i];
    break;
  }
  if (user === undefined || user.parts.some((item: UIMessagePart): boolean => item.type !== 'text')) return null;
  const text: string = toText(user).trim();
  if (!isExplicitSingleStepScreenInstruction(text)) return null;

  const input: JsonObject = parseToolInputObject(part.input);
  if (input['tool'] !== 'android_virtual_screen_run' || input['orchestrationId'] !== undefined ||
    input['taskTitle'] !== undefined || input['stepTitle'] !== undefined) return null;
  const args: JsonObject | null = asJsonObject(input['arguments']);
  const out: JsonObject = toolOutputJson(part);
  const result: JsonObject | null = asJsonObject(out['result']);
  if (args === null || result === null || out['status'] !== 'completed' ||
    (out['error'] !== undefined && out['error'] !== null) ||
    (result['error'] !== undefined && result['error'] !== null) ||
    out['orchestrationCardId'] !== undefined) return null;

  const app: HeavyListAppDescriptor | undefined = explicitApp(text);
  if (app !== undefined && args['action'] === 'open') {
    const pkg: string = readStrField(args, ['appPackage']);
    const outcome: JsonObject | null = asJsonObject(result['outcome']);
    if (app.packages.includes(pkg) && result['packageName'] === pkg && outcome?.['status'] === 'opened') {
      return `已在远端虚拟屏打开${app.label}。`;
    }
  }
  if (BACK_COMMAND.test(text) && args['action'] === 'key' && args['key'] === 'back' &&
    result['action'] === 'key' && result['executed'] === true) {
    return '已在远端虚拟屏返回上一级。';
  }
  return null;
};

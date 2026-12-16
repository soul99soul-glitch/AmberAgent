// tool_display.ts — 工具调用的用户可见文案(纯函数,无 UI 依赖)
//
// 职责:
//   - 工具显示标题:display_title(模型提供) → 静态中文标签 → 调用方兜底
//   - 模型槽位中文名(settings_set_model_slot;原先只在沙盒 inputPreview 内部可见)
//   - 待授权摘要:按工具产出「标签: 值」行 + 破坏性标记 + 后果提示
//
// iOS 基准:
//   - ChatToolSupport.swift displayName(for:)(静态标签表)/ isDestructiveAppleAction
//     (_delete/_cancel/_remove 后缀)/ appleConsequenceWarning(闹钟响铃/取消提示)
//   - ChatToolSupport.swift appleArgumentsPreview(标签行;值 trim + 截 160;无行 →
//     「无需额外参数」)
// 偏差登记:
//   - 时间值做轻量格式化(ISO-8601 → "YYYY-MM-DD HH:mm"),iOS 原样显示
//   - wm_act 只展示步骤动作序列,绝不展示 type 步骤的输入文本(可能含账号/口令)
//   - 未知工具的兜底摘要只取顶层标量参数(先经敏感键脱敏);provider_* 工具不展示参数
//     (提供商名/URL/身份可能含凭据,与 toolSandboxInputPreview 同口径)

import type { JsonObject, JsonValue } from './json.ts';
import { maskSensitiveJsonObject } from './conversation_export.ts';
import { SSH_PROFILE_TOOL_NAMES } from './terminal/profile_tools.ts';

// ===== 跨端设备名解析（供纯函数将 deviceId 映射为可读设备名） =====

export type CrossDeviceNameResolver = (deviceId: string) => string | null;

let crossDeviceNameResolver: CrossDeviceNameResolver | null = null;

export const registerCrossDeviceNameResolver = (resolver: CrossDeviceNameResolver | null): void => {
  crossDeviceNameResolver = resolver;
};

export const resolveCrossDeviceDisplayName = (
  deviceId: string | null | undefined,
  fallback: string = '另一台设备',
): string => {
  const cleanId: string = typeof deviceId === 'string' ? deviceId.trim() : '';
  if (cleanId.length === 0) return fallback;
  if (crossDeviceNameResolver !== null) {
    try {
      const resolved: string | null = crossDeviceNameResolver(cleanId);
      if (resolved !== null && resolved.trim().length > 0) return resolved.trim();
    } catch (_e) {}
  }
  const lower: string = cleanId.toLowerCase();
  if (lower === 'mac') return 'Mac';
  if (lower === 'cloud') return '云端';
  return fallback;
};

/** 跨端 device_call 子工具名 → 人话动作（未知返回空串，由调用方回退「执行操作」） */
export const humanRemoteSubToolAction = (subTool: string | null | undefined): string => {
  const clean: string = typeof subTool === 'string' ? subTool.trim().toLowerCase() : '';
  if (clean.length === 0) return '';
  if (clean === 'mac_open_url') return '打开网页';
  if (clean === 'mac_run_task') return '处理任务';
  if (clean === 'mac_schedule_control') return '管理定时任务';
  if (clean === 'android_virtual_screen_run') return '操作虚拟屏';
  if (clean === 'screen.snapshot' || clean === 'android_virtual_screen_screenshot') return '查看屏幕';
  if (clean === 'screen.record') return '录制屏幕';
  if (clean === 'device_clipboard_read') return '读取剪贴板';
  if (clean === 'device_clipboard_write') return '写入剪贴板';
  if (clean === 'device_media_search' || clean === 'device_media_latest' || clean === 'device_media_read') return '查看图片';
  if (clean === 'device_wake') return '唤醒设备';
  if (clean === 'device_status') return '查看设备状态';
  if (clean === 'file_open' || clean === 'mac_open_file') return '打开文件';
  if (clean === 'file_read' || clean === 'file_list' || clean === 'file_search') return '查看文件';
  if (clean === 'file_write' || clean === 'file_edit') return '编辑文件';
  return '';
};

// ===== 模型槽位 =====

const MODEL_SLOT_LABELS: Record<string, string> = {
  'chat': '对话模型',
  'assistant_chat': '助手模型',
  'title': '标题模型',
  'ocr': '视觉识别模型',
  'compress': '压缩模型',
  'suggestion': '建议模型',
  'image_generation': '生图模型',
};

/** 槽位 id → 中文名;未知/空 → null */
export const modelSlotLabel = (slot: string | null): string | null => {
  if (slot === null) return null;
  const key: string = slot.trim().toLowerCase();
  if (key.length === 0) return null;
  const label: string | undefined = MODEL_SLOT_LABELS[key];
  return label !== undefined ? label : null;
};

/** settings_set_model_slot 的动作标题:「设置对话模型」;槽位未知 → 「设置默认模型」 */
export const modelSlotActionTitle = (slot: string | null): string => {
  const label: string | null = modelSlotLabel(slot);
  return label !== null ? `设置${label}` : '设置默认模型';
};

// ===== 静态标签 =====

const TOOL_STATIC_LABELS: Record<string, string> = {
  'ssh_key_list': '查看本机 SSH 密钥',
  'ssh_key_generate': '生成 SSH 密钥',
  'ssh_key_import': '导入 SSH 密钥',
  'ssh_key_delete': '删除 SSH 密钥',
  'ssh_host_trust': '首次信任 SSH 主机',
  'ssh_profile_list': '查看 SSH 配置',
  'ssh_profile_create': '新建 SSH 配置',
  'ssh_profile_update': '修改 SSH 配置',
  'ssh_profile_delete': '删除 SSH 配置',
  'calendar_events_list': '查看日历事件',
  'calendar_event_create': '新建日历事件',
  'calendar_event_update': '更新日历事件',
  'calendar_event_delete': '删除日历事件',
  'reminders_list': '查看提醒事项',
  'reminder_create': '新建提醒事项',
  'reminder_update': '更新提醒事项',
  'reminder_delete': '删除提醒事项',
  'reminder_complete': '完成提醒事项',
  'notification_schedule': '安排本地通知',
  'notification_cancel': '取消本地通知',
  'alarm_schedule': '安排系统闹钟',
  'alarms_list': '查看 Amber 闹钟',
  'alarm_cancel': '取消系统闹钟',
  'contacts_pick': '选择联系人',
  'photos_pick': '选择照片',
  'get_current_location': '获取当前位置',
  'weather_read': '读取天气',
  'mcp_describe_tool': '查看 MCP 工具说明',
  'wm_get': '读取网页节点',
  'wm_visual_snapshot': '读取视觉快照',
  'wm_visual_read': '视觉核验网页',
  'wm_clear_session': '清除站点登录状态',
  'wm_act': '执行网页动作批',
  'agent_soul_get': '读取形象人设',
  'agent_soul_update': '更新形象人设',
  'bot_create': '创建专职 Bot',
  'bot_list': '查看专职 Bot 列表',
  'bot_send_message': '与专职 Bot 协作',
  'react_to_message': '贴气泡表情',
  'todo_add': '记录待办',
  'todo_complete': '更新待办状态',
  'todo_list': '查看待办清单',
  'leave_note': '发布动态便签',
  'episode_recall': '回忆归档话题',
  'device_list': '查看在线设备',
  'cross_device_list': '查看在线设备',
  'health_summary_read': '查看健康汇总',
  'health_detail_read': '查看健康详情',
  'send_to_device': '发消息给另一台设备',
  'device_call': '在另一台设备上执行操作',
  'device_screen_snapshot': '查看设备屏幕',
  'device_screen_record': '录制设备屏幕',
  'device_send_file': '把文件发给另一台设备',
  'relay_send_file': '把文件发给另一台设备',
  'relay_receive_item': '接收跨设备内容',
  'amber_drop_send': '发送内容到另一台设备',
  'amber_drop_inbox': '查看跨设备收件箱',
  'handoff_to_device': '接力对话到其他设备',
  'delegate_to': '委派跨端执行',
};

const stringField = (obj: JsonObject, key: string): string | null => {
  const v: JsonValue | undefined = obj[key];
  if (typeof v === 'string') return v;
  if (typeof v === 'number' || typeof v === 'boolean') return String(v);
  return null;
};

/** 工具名(+ 输入)→ 静态中文标签;无映射 → null。不读 display_title。 */
export const toolStaticLabel = (toolName: string, input?: JsonObject): string | null => {
  if (toolName === 'send_to_chat') return '正在发送内容到对话';
  if (toolName === 'voice_call') {
    const action: string | null = input !== undefined ? stringField(input, 'action') : null;
    if (action === 'start') return '发起语音通话';
    if (action === 'end') return '结束语音通话';
    return '查看通话状态';
  }
  if (toolName === 'settings_set_model_slot') {
    return modelSlotActionTitle(input !== undefined ? stringField(input, 'slot') : null);
  }
  if (toolName === 'send_to_device' && input !== undefined) {
    const devId: string | null = stringField(input, 'deviceId');
    return `发消息给 ${resolveCrossDeviceDisplayName(devId)}`;
  }
  if (toolName === 'device_call' && input !== undefined) {
    const devName: string = resolveCrossDeviceDisplayName(stringField(input, 'deviceId'));
    const action: string = humanRemoteSubToolAction(stringField(input, 'tool'));
    return action.length > 0 ? `在 ${devName} 上${action}` : `在 ${devName} 上执行操作`;
  }
  if (toolName === 'delegate_to' && input !== undefined) {
    const target: string = (stringField(input, 'target') ?? '').trim().toLowerCase();
    if (target === 'mac') return '交给 Mac 处理';
    if (target === 'cloud') return '交给云端处理';
  }
  if (toolName === 'device_screen_snapshot' && input !== undefined) {
    const devId: string | null = stringField(input, 'deviceId');
    if (devId === null || devId.trim().length === 0) return '查看虚拟屏';
    return `查看 ${resolveCrossDeviceDisplayName(devId)} 的屏幕`;
  }
  if (toolName === 'device_screen_record' && input !== undefined) {
    const devId: string | null = stringField(input, 'deviceId');
    return `录制 ${resolveCrossDeviceDisplayName(devId)} 的屏幕`;
  }
  if ((toolName === 'device_send_file' || toolName === 'relay_send_file') && input !== undefined) {
    const devId: string | null = stringField(input, 'deviceId') ?? stringField(input, 'target_device_id');
    return `把文件发给 ${resolveCrossDeviceDisplayName(devId)}`;
  }
  if (toolName === 'handoff_to_device' && input !== undefined) {
    const kind: string = (stringField(input, 'kind') ?? '').trim().toLowerCase();
    const devId: string | null = stringField(input, 'deviceId');
    if (kind === 'return_result') {
      return devId !== null && devId.trim().length > 0
        ? `把结果带回 ${resolveCrossDeviceDisplayName(devId)}`
        : '把结果带回原设备';
    }
    return `接力到 ${resolveCrossDeviceDisplayName(devId)}`;
  }
  const label: string | undefined = TOOL_STATIC_LABELS[toolName];
  return label !== undefined ? label : null;
};

export const DISPLAY_TITLE_MAX_CHARS: number = 24;

/** 输入里的 display_title:仅字符串;折叠空白 + trim;空 → null;超长截断加 … */
export const toolInputDisplayTitle = (input: JsonObject): string | null => {
  const raw: JsonValue | undefined = input['display_title'];
  if (typeof raw !== 'string') return null;
  // 去掉控制字符(含换行),避免单行胶囊被撑高或注入不可见字符
  const compact: string = raw.replace(/[\u0000-\u001f\u007f\u2028\u2029]+/g, ' ').replace(/\s+/g, ' ').trim();
  if (compact.length === 0) return null;
  const chars: string[] = Array.from(compact);
  if (chars.length <= DISPLAY_TITLE_MAX_CHARS) return compact;
  return `${chars.slice(0, DISPLAY_TITLE_MAX_CHARS - 1).join('')}…`;
};

// ===== 破坏性判定 =====

/** iOS isDestructiveAppleAction 同口径(_delete/_cancel/_remove)+ wm_clear_session */
export const isDestructiveTool = (toolName: string): boolean =>
  toolName.endsWith('_delete') || toolName.endsWith('_cancel') || toolName.endsWith('_remove')
    || toolName === 'wm_clear_session';

// ===== 待授权摘要 =====

export type ToolApprovalWarningLevel = 'none' | 'caution' | 'danger';

export interface ToolApprovalLine {
  label: string;
  value: string;
}

export interface ToolApprovalSummary {
  /** 静态中文标签(不取模型给的 display_title,授权界面以工具真实身份为准) */
  title: string;
  lines: ToolApprovalLine[];
  /** 无参数行时的补充说明(如「无需额外参数」);有行时为 '' */
  note: string;
  destructive: boolean;
  warning: string;
  warningLevel: ToolApprovalWarningLevel;
}

export const APPROVAL_VALUE_MAX_CHARS: number = 160;
const APPROVAL_GENERIC_MAX_LINES: number = 4;

const compactValue = (text: string, max: number = APPROVAL_VALUE_MAX_CHARS): string => {
  const compact: string = text.replace(/\s+/g, ' ').trim();
  const chars: string[] = Array.from(compact);
  return chars.length > max ? `${chars.slice(0, max - 1).join('')}…` : compact;
};

const scalarText = (obj: JsonObject, key: string): string | null => {
  const v: string | null = stringField(obj, key);
  if (v === null) return null;
  const t: string = compactValue(v);
  return t.length > 0 ? t : null;
};

const ISO_RE: RegExp = /^(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2})(?::\d{2}(?:\.\d+)?)?(Z|[+-]\d{2}:?\d{2})?$/;

/** ISO-8601 → "YYYY-MM-DD HH:mm"(带时区后缀时保留,Z → UTC);非 ISO 原样 */
export const formatApprovalTime = (raw: string): string => {
  const t: string = raw.trim();
  const m: RegExpExecArray | null = ISO_RE.exec(t);
  if (m === null) return compactValue(t);
  const zone: string | undefined = m[3];
  if (zone === undefined) return `${m[1]} ${m[2]}`;
  return `${m[1]} ${m[2]} ${zone === 'Z' ? 'UTC' : zone}`;
};

const timeText = (obj: JsonObject, key: string): string | null => {
  const v: string | null = scalarText(obj, key);
  return v !== null ? formatApprovalTime(v) : null;
};

const intOf = (obj: JsonObject, key: string): number | null => {
  const v: JsonValue | undefined = obj[key];
  if (typeof v === 'number' && Number.isFinite(v)) return Math.trunc(v);
  if (typeof v === 'string' && /^-?\d+$/.test(v.trim())) return parseInt(v.trim(), 10);
  return null;
};

const numberOf = (obj: JsonObject, key: string): number | null => {
  const v: JsonValue | undefined = obj[key];
  if (typeof v === 'number' && Number.isFinite(v)) return v;
  if (typeof v === 'string' && v.trim().length > 0 && Number.isFinite(Number(v.trim()))) return Number(v.trim());
  return null;
};

const pad2 = (n: number): string => (n < 10 ? `0${n}` : `${n}`);

const WEEKDAY_LABELS: Record<string, string> = {
  'sunday': '周日', 'monday': '周一', 'tuesday': '周二', 'wednesday': '周三',
  'thursday': '周四', 'friday': '周五', 'saturday': '周六',
};

const weekdaysText = (obj: JsonObject): string | null => {
  const v: JsonValue | undefined = obj['weekdays'];
  if (!Array.isArray(v)) return null;
  const out: string[] = [];
  for (const item of v) {
    if (typeof item !== 'string') continue;
    const key: string = item.trim().toLowerCase();
    const label: string | undefined = WEEKDAY_LABELS[key];
    out.push(label !== undefined ? label : compactValue(item, 12));
  }
  return out.length > 0 ? out.join('、') : null;
};

/** 秒 → 「1 小时 30 分」「5 分钟」「45 秒」 */
export const formatDurationSeconds = (seconds: number): string => {
  const total: number = Math.max(0, Math.round(seconds));
  const h: number = Math.floor(total / 3600);
  const m: number = Math.floor((total % 3600) / 60);
  const s: number = total % 60;
  const parts: string[] = [];
  if (h > 0) parts.push(`${h} 小时`);
  if (m > 0) parts.push(h > 0 ? `${m} 分` : `${m} 分钟`);
  if (s > 0 || parts.length === 0) parts.push(`${s} 秒`);
  return parts.join(' ');
};

const ALARM_KIND_LABELS: Record<string, string> = {
  'one_time': '一次性闹钟',
  'weekly': '每周重复',
  'timer': '倒计时',
};

const RECURRENCE_LABELS: Record<string, string> = {
  'daily': '天', 'weekly': '周', 'monthly': '月',
};

const recurrenceText = (obj: JsonObject): string | null => {
  const raw: string | null = scalarText(obj, 'recurrence');
  if (raw === null) return null;
  const freq: string = raw.toLowerCase();
  if (freq === 'none') return '不重复';
  const unit: string | undefined = RECURRENCE_LABELS[freq];
  if (unit === undefined) return raw;
  const interval: number | null = intOf(obj, 'recurrence_interval');
  let text: string = interval !== null && interval > 1 ? `每 ${interval} ${unit}` : `每${unit}`;
  const end: string | null = timeText(obj, 'recurrence_end_at');
  if (end !== null) text += `，至 ${end}`;
  return text;
};

const priorityText = (obj: JsonObject): string | null => {
  const p: number | null = intOf(obj, 'priority');
  if (p === null) return scalarText(obj, 'priority');
  if (p <= 0) return '无';
  if (p <= 4) return `高（${p}）`;
  if (p === 5) return `中（${p}）`;
  return `低（${p}）`;
};

class LineCollector {
  readonly lines: ToolApprovalLine[] = [];

  add(label: string, value: string | null): void {
    if (value === null) return;
    const v: string = value.trim();
    if (v.length === 0) return;
    this.lines.push({ label, value: v });
  }
}

const WM_ACT_KNOWN_ACTIONS: string[] = ['find', 'wait', 'click', 'tap', 'type', 'keys', 'scroll', 'select'];
const WM_ACT_INPUT_ACTIONS: string[] = ['click', 'tap', 'type', 'keys', 'select'];

/** wm_act 步骤动作序列:「find → click → type（共 3 步）」;只读 action,绝不读 text */
export const wmActStepsText = (input: JsonObject): string | null => {
  const raw: JsonValue | undefined = input['steps'];
  if (!Array.isArray(raw) || raw.length === 0) return null;
  const actions: string[] = [];
  for (const step of raw) {
    let action: string = '?';
    if (step !== null && typeof step === 'object' && !Array.isArray(step)) {
      const a: JsonValue | undefined = (step as JsonObject)['action'];
      if (typeof a === 'string') {
        const key: string = a.trim().toLowerCase();
        action = WM_ACT_KNOWN_ACTIONS.indexOf(key) >= 0 ? key : '?';
      }
    }
    actions.push(action);
  }
  const shown: string[] = actions.slice(0, 12);
  const tail: string = actions.length > shown.length ? ' → …' : '';
  return `${shown.join(' → ')}${tail}（共 ${actions.length} 步）`;
};

const wmActHasInput = (input: JsonObject): boolean => {
  const raw: JsonValue | undefined = input['steps'];
  if (!Array.isArray(raw)) return false;
  for (const step of raw) {
    if (step !== null && typeof step === 'object' && !Array.isArray(step)) {
      const a: JsonValue | undefined = (step as JsonObject)['action'];
      if (typeof a === 'string' && WM_ACT_INPUT_ACTIONS.indexOf(a.trim().toLowerCase()) >= 0) return true;
    }
  }
  return false;
};

const GENERIC_SKIP_TOOLS: string[] = ['ask_user', 'novel_workspace_write'];
const GENERIC_SKIP_KEYS: string[] = ['display_title'];

const sshAuthLabel = (value: string | null): string | null =>
  value === 'password' ? '密码' : value === 'privateKey' ? '私钥' : value;

/**
 * SSH 配置审批摘要:说清改哪一条(名称 + id)、改了哪些字段;凭据只写「将设置/更换密码」,
 * 绝不出现明文。
 *
 * `existing` 由调用方从保存的 profile 解析后传入:改名的调用通常只带 name,
 * 删除的调用只带 id — 没有它就无法告诉用户到底动了哪一条。
 */
const sshProfileApprovalSummary = (
  title: string, toolName: string, input: JsonObject,
  existing: { name: string; host: string; port: number } | null,
): ToolApprovalSummary => {
  const out: LineCollector = new LineCollector();
  const inputName: string | null = scalarText(input, 'name');
  const inputId: string | null = scalarText(input, 'id');
  const currentName: string | null = existing !== null ? compactValue(existing.name) : null;
  const currentHost: string | null = existing !== null ? compactValue(existing.host) : null;
  // 改名:同时给出原名称与新名称;删除:给出名称与主机,让用户确认是哪一台。
  out.add('配置', currentName !== null && inputName !== null && currentName !== inputName
    ? `${currentName} → ${inputName}` : (inputName ?? currentName));
  out.add('配置 ID', inputId);
  // 删除调用通常只带 id:主机从保存的 profile 补上,否则用户看不出删的是哪一台。
  out.add('主机', scalarText(input, 'host') ?? (toolName === 'ssh_profile_delete' ? currentHost : null));
  out.add('端口', scalarText(input, 'port'));
  out.add('用户名', scalarText(input, 'username'));
  out.add('本机密钥', scalarText(input, 'key_id'));
  out.add('跳板配置', scalarText(input, 'jump_profile_id'));
  out.add('认证方式', sshAuthLabel(scalarText(input, 'auth_method')));
  const hasPassword: boolean = scalarText(input, 'password') !== null;
  const hasKey: boolean = scalarText(input, 'private_key') !== null;
  const clearing: boolean = input['clear_credential'] === true || input['clear_credential'] === 'true';
  if (clearing) {
    out.add('凭据', '将删除已保存的密码/私钥');
  } else if (hasPassword) {
    out.add('凭据', '将设置或更换密码');
  } else if (hasKey) {
    out.add('凭据', '将设置或更换私钥');
  }
  if (toolName === 'ssh_profile_delete') {
    return summaryOf(title, toolName, out, '将删除该 SSH 配置及本设备保存的凭据，无法撤销。', 'danger');
  }
  if (clearing) {
    return summaryOf(title, toolName, out, '将删除已保存的凭据，之后连接需要重新输入。', 'caution');
  }
  // 只有 host 或 port 真的变了才会清空已确认的主机指纹。
  const turnsTrustOff: boolean = Object.prototype.hasOwnProperty.call(input, 'jump_profile_id') || existing !== null && (
    (scalarText(input, 'host') !== null && scalarText(input, 'host') !== currentHost)
    || (numberOf(input, 'port') !== null && numberOf(input, 'port') !== existing.port));
  if (turnsTrustOff) {
    return summaryOf(title, toolName, out, '改主机或端口后会清除已确认的主机指纹，需重新确认。', 'caution');
  }
  return summaryOf(title, toolName, out);
};

const genericLines = (toolName: string, input: JsonObject, out: LineCollector): void => {
  if (toolName.startsWith('provider_')) return;
  const masked: JsonObject = maskSensitiveJsonObject(input);
  for (const key of Object.keys(masked)) {
    if (out.lines.length >= APPROVAL_GENERIC_MAX_LINES) break;
    if (GENERIC_SKIP_KEYS.indexOf(key) >= 0) continue;
    out.add(key, scalarText(masked, key));
  }
};

const summaryOf = (
  title: string,
  toolName: string,
  out: LineCollector,
  warning: string = '',
  warningLevel: ToolApprovalWarningLevel = 'none',
): ToolApprovalSummary => ({
  title,
  lines: out.lines,
  note: out.lines.length === 0 ? '无需额外参数' : '',
  destructive: isDestructiveTool(toolName),
  warning,
  warningLevel: warning.length > 0 ? warningLevel : 'none',
});

/**
 * 待授权摘要。已知工具 → 逐工具标签行;未知工具 → 顶层标量参数兜底(最多 4 行,先脱敏)。
 * 不适用(ask_user 等已有专用卡片 / 兜底无内容)→ null。
 * recipe/plugin/SSH 由宿主专用摘要处理,调用方应先判定。
 */
export interface ToolApprovalSummaryContext {
  /** 改/删 SSH 配置时,保存的 profile 摘要(用于显示原名称与主机)。纯函数不查库。 */
  sshProfile?: { name: string; host: string; port: number } | null;
}

export const buildToolApprovalSummary = (
  toolName: string,
  input: JsonObject,
  context: ToolApprovalSummaryContext = {},
): ToolApprovalSummary | null => {
  const out: LineCollector = new LineCollector();
  const staticLabel: string | null = toolStaticLabel(toolName, input);
  const title: string = staticLabel ?? toolName;

  if (toolName === 'calendar_events_list') {
    out.add('开始', timeText(input, 'start_at'));
    out.add('结束', timeText(input, 'end_at'));
    const s: ToolApprovalSummary = summaryOf(title, toolName, out);
    if (s.lines.length === 0) s.note = '默认读取从现在起 7 天内的事件';
    return s;
  }
  if (toolName === 'calendar_event_create' || toolName === 'calendar_event_update'
    || toolName === 'calendar_event_delete') {
    out.add('标题', scalarText(input, 'title'));
    out.add('开始', timeText(input, 'start_at'));
    out.add('结束', timeText(input, 'end_at'));
    out.add('地点', scalarText(input, 'location'));
    out.add('重复', recurrenceText(input));
    out.add('事件 ID', scalarText(input, 'event_id'));
    if (toolName === 'calendar_event_delete') {
      return summaryOf(title, toolName, out, '批准后将从系统日历删除这个事件，无法撤销。', 'caution');
    }
    return summaryOf(title, toolName, out);
  }
  if (toolName === 'reminders_list') {
    const inc: JsonValue | undefined = input['include_completed'];
    out.add('包含已完成', inc === true || inc === 'true' ? '是' : null);
    return summaryOf(title, toolName, out);
  }
  if (toolName === 'reminder_create' || toolName === 'reminder_update' || toolName === 'reminder_delete'
    || toolName === 'reminder_complete') {
    out.add('标题', scalarText(input, 'title'));
    const removeDue: JsonValue | undefined = input['remove_due_date'];
    out.add('到期', removeDue === true || removeDue === 'true' ? '清除到期时间' : timeText(input, 'due_at'));
    out.add('优先级', priorityText(input));
    out.add('提醒 ID', scalarText(input, 'reminder_id'));
    if (toolName === 'reminder_delete') {
      return summaryOf(title, toolName, out, '批准后将删除这条提醒事项，无法撤销。', 'caution');
    }
    return summaryOf(title, toolName, out);
  }
  if (toolName === 'notification_schedule') {
    out.add('标题', scalarText(input, 'title'));
    out.add('正文', scalarText(input, 'body'));
    out.add('时间', timeText(input, 'fire_at'));
    return summaryOf(title, toolName, out, '同一时间只保留一条 Amber 通知，新安排会替换之前的。', 'caution');
  }
  if (toolName === 'notification_cancel') {
    return summaryOf(title, toolName, out, '批准后将取消 Amber 已安排的本地通知。', 'caution');
  }
  if (toolName === 'alarm_schedule') {
    out.add('标题', scalarText(input, 'title'));
    const kindRaw: string | null = scalarText(input, 'kind');
    const kind: string = kindRaw !== null ? kindRaw.toLowerCase() : '';
    const kindLabel: string | undefined = ALARM_KIND_LABELS[kind];
    out.add('类型', kindLabel !== undefined ? kindLabel : kindRaw);
    const fireAt: string | null = timeText(input, 'fire_at');
    const weekdays: string | null = weekdaysText(input);
    const hour: number | null = intOf(input, 'hour');
    const minute: number | null = intOf(input, 'minute');
    const duration: number | null = numberOf(input, 'duration_seconds');
    if (fireAt !== null) out.add('时间', fireAt);
    if (weekdays !== null || hour !== null) {
      const clock: string = hour !== null ? `${pad2(hour)}:${pad2(minute ?? 0)}` : '';
      out.add('时间', [weekdays ?? '', clock].filter((p: string): boolean => p.length > 0).join(' '));
    }
    if (duration !== null) out.add('时长', formatDurationSeconds(duration));
    return summaryOf(title, toolName, out, '这是会响铃的系统闹钟，仅在你批准后创建。', 'caution');
  }
  if (toolName === 'alarms_list') {
    return summaryOf(title, toolName, out);
  }
  if (toolName === 'alarm_cancel') {
    out.add('闹钟 ID', scalarText(input, 'alarm_id'));
    return summaryOf(title, toolName, out, '批准后会立即取消这个 Amber 闹钟。', 'caution');
  }
  if (toolName === 'contacts_pick' || toolName === 'photos_pick') {
    out.add('最多选择', scalarText(input, 'max_count'));
    return summaryOf(title, toolName, out);
  }
  if (toolName === 'weather_read') {
    out.add('地点', scalarText(input, 'location'));
    const useCurrent: JsonValue | undefined = input['use_current_location'];
    out.add('位置', useCurrent === true || useCurrent === 'true' ? '使用当前大致位置' : null);
    const lat: number | null = numberOf(input, 'latitude');
    const lng: number | null = numberOf(input, 'longitude');
    out.add('坐标', lat !== null && lng !== null ? `${lat}, ${lng}` : null);
    return summaryOf(title, toolName, out);
  }
  if (toolName === 'settings_set_model_slot') {
    const slot: string | null = scalarText(input, 'slot');
    out.add('槽位', modelSlotLabel(slot) ?? slot);
    const ref: string | null = scalarText(input, 'model_ref');
    const id: string | null = scalarText(input, 'model_id');
    out.add('模型', ref ?? (id !== null ? `ID ${id}` : null));
    return summaryOf(title, toolName, out);
  }
  if (toolName === 'mcp_describe_tool') {
    out.add('服务器', scalarText(input, 'server') ?? scalarText(input, 'server_id') ?? scalarText(input, 'name'));
    out.add('工具', scalarText(input, 'tool') ?? scalarText(input, 'tool_name'));
    return summaryOf(title, toolName, out);
  }
  if (toolName === 'wm_get') {
    out.add('目标', scalarText(input, 'target') ?? scalarText(input, 'selector'));
    const kind: string | null = scalarText(input, 'kind');
    const attr: string | null = scalarText(input, 'attr_name');
    out.add('读取', kind === 'attr' && attr !== null ? `属性 ${attr}` : kind);
    return summaryOf(title, toolName, out);
  }
  if (toolName === 'wm_visual_snapshot') {
    return summaryOf(title, toolName, out);
  }
  if (toolName === 'wm_visual_read') {
    out.add('问题', scalarText(input, 'question') ?? '（默认）核验页面当前可见内容');
    return summaryOf(title, toolName, out, '当前页面截图将发送给视觉模型服务商。', 'caution');
  }
  if (toolName === 'wm_clear_session') {
    out.add('站点', scalarText(input, 'site_id'));
    const scopeRaw: string | null = scalarText(input, 'scope');
    const all: boolean = scopeRaw !== null && scopeRaw.toLowerCase() === 'all';
    out.add('范围', all ? '所有站点' : '仅此站点');
    if (all) {
      return summaryOf(title, toolName, out, '将清除所有站点 Cookie 与网站数据，所有网站都需要重新登录。', 'danger');
    }
    return summaryOf(title, toolName, out, '将清除该站点的 Cookie 与网站数据，需要重新登录。', 'caution');
  }
  if (toolName === 'wm_act') {
    out.add('步骤', wmActStepsText(input));
    if (wmActHasInput(input)) {
      return summaryOf(title, toolName, out, '将在网页中执行点击或输入操作。', 'caution');
    }
    return summaryOf(title, toolName, out);
  }
  if (toolName === 'send_to_device') {
    const devId: string | null = scalarText(input, 'deviceId');
    const target: string = devId !== null ? resolveCrossDeviceDisplayName(devId, '所选设备') : '已配对设备';
    out.add('目标设备', target);
    out.add('消息内容', scalarText(input, 'message'));
    const includeCtx: boolean = input['includeContext'] === true || input['includeContext'] === 'true';
    out.add('发送范围', includeCtx ? '本次消息与当前对话精简背景' : '仅发送这条消息（不带历史记录）');
    return summaryOf(
      `发消息给 ${target}`,
      toolName,
      out,
      '批准后将发给目标设备，对方会自动回复并带回结果。',
      'caution',
    );
  }
  if (toolName === 'device_call') {
    const devName: string = resolveCrossDeviceDisplayName(scalarText(input, 'deviceId'), '所选设备');
    const subTool: string | null = scalarText(input, 'tool');
    const action: string = humanRemoteSubToolAction(subTool);
    out.add('目标设备', devName);
    out.add('操作', action.length > 0 ? action : '执行设备操作');
    const rawArgs: JsonValue | undefined = input['arguments'];
    if (rawArgs !== undefined && rawArgs !== null && typeof rawArgs === 'object' && !Array.isArray(rawArgs)) {
      const argObj: JsonObject = rawArgs as JsonObject;
      out.add('任务', scalarText(argObj, 'task') ?? scalarText(argObj, 'goal') ?? scalarText(argObj, 'url'));
    }
    if (subTool === 'mac_run_task') {
      out.add('范围', '本次 Mac 任务的参数');
      return summaryOf(`在 ${devName} 上处理任务`, toolName, out, '批准后将任务发送到所选设备。', 'caution');
    }
    return summaryOf(
      action.length > 0 ? `在 ${devName} 上${action}` : `在 ${devName} 上执行操作`,
      toolName,
      out,
      '批准后将由所选设备执行这项操作。',
      'caution',
    );
  }
  if (toolName === 'device_screen_snapshot') {
    const devId: string | null = scalarText(input, 'deviceId');
    const devName: string = devId !== null ? resolveCrossDeviceDisplayName(devId, '所选设备') : '虚拟屏';
    out.add('目标设备', devName);
    return summaryOf(
      devId !== null ? `查看 ${devName} 的屏幕` : '查看虚拟屏',
      toolName,
      out,
      '批准后会获取一次当前屏幕画面。',
      'caution',
    );
  }
  if (toolName === 'device_screen_record') {
    const devName: string = resolveCrossDeviceDisplayName(scalarText(input, 'deviceId'), '所选设备');
    const secs: number | null = intOf(input, 'seconds');
    out.add('目标设备', devName);
    out.add('时长', formatDurationSeconds(secs !== null && secs > 0 ? secs : 10));
    return summaryOf(`录制 ${devName} 的屏幕`, toolName, out, '批准后会录制一段屏幕视频。', 'caution');
  }
  if (toolName === 'device_send_file' || toolName === 'relay_send_file') {
    const devName: string = resolveCrossDeviceDisplayName(
      scalarText(input, 'deviceId') ?? scalarText(input, 'target_device_id'),
      '所选设备',
    );
    out.add('目标设备', devName);
    out.add('文件', scalarText(input, 'path') ?? scalarText(input, 'attachmentId'));
    return summaryOf(`把文件发给 ${devName}`, toolName, out, '批准后会将文件发送给目标设备。', 'caution');
  }
  if (toolName === 'amber_drop_send') {
    const platformRaw: string | null = scalarText(input, 'target_platform') ?? scalarText(input, 'targetPlatform');
    const devId: string | null = scalarText(input, 'target_device_id');
    const targetLabel: string = devId !== null
      ? resolveCrossDeviceDisplayName(devId, '所选设备')
      : (platformRaw !== null ? platformRaw : '其他已配对设备');
    out.add('目标设备', targetLabel);
    out.add('文件', scalarText(input, 'filename'));
    out.add('内容', scalarText(input, 'text'));
    return summaryOf('发送内容到其他设备', toolName, out, '批准后将通过云端把内容发往目标设备。', 'caution');
  }
  if (toolName === 'handoff_to_device') {
    const kindRaw: string | null = scalarText(input, 'kind');
    const isReturn: boolean = kindRaw !== null && kindRaw.toLowerCase() === 'return_result';
    const devId: string | null = scalarText(input, 'deviceId');
    const target: string = isReturn
      ? '原发起设备与原会话'
      : (devId !== null ? resolveCrossDeviceDisplayName(devId, '所选设备') : '任意其他已配对设备');
    out.add('目标', target);
    out.add('范围', isReturn ? '仅回传最近的助手答复及其产出文件，或本次结果摘要' : '上传本会话最近最多 30 条消息与附件');
    out.add('备注', scalarText(input, 'pendingTask'));
    return summaryOf(
      isReturn ? '将结果带回原设备' : title,
      toolName,
      out,
      '批准后将把本机对话内容通过云端发往目标设备。',
      'caution',
    );
  }
  if (toolName === 'delegate_to') {
    const targetRaw: string | null = scalarText(input, 'target');
    const targetLower: string = targetRaw !== null ? targetRaw.toLowerCase() : '';
    const targetLabel: string = targetLower === 'mac' ? 'Mac' : (targetLower === 'cloud' ? 'Amber 云端' : '远端设备');
    out.add('目标', targetLabel);
    out.add('范围', '仅发送本次委派的任务正文（不含完整本地历史）');
    out.add('任务', scalarText(input, 'task'));
    return summaryOf(
      `交给 ${targetLabel} 处理`,
      toolName,
      out,
      '批准后将把该任务正文发往远端执行。',
      'caution',
    );
  }
  if (SSH_PROFILE_TOOL_NAMES.indexOf(toolName) >= 0) {
    return sshProfileApprovalSummary(title, toolName, input, context.sshProfile ?? null);
  }

  // 未知工具:顶层标量参数兜底
  if (GENERIC_SKIP_TOOLS.indexOf(toolName) >= 0) return null;
  genericLines(toolName, input, out);
  if (out.lines.length === 0) return null;
  return summaryOf(staticLabel ?? '执行操作', toolName, out);
};

// ===== 人话工具详情（工具详情页默认视图：不出现工具英文名，默认不显示 JSON） =====

const HUMAN_FIELD_LABELS: Record<string, string> = {
  'deviceid': '目标设备',
  'target_device_id': '目标设备',
  'target': '执行目标',
  'target_platform': '目标平台',
  'task': '任务内容',
  'goal': '目标',
  'query': '搜索内容',
  'q': '搜索内容',
  'url': '链接',
  'path': '文件路径',
  'filename': '文件名',
  'name': '名称',
  'title': '标题',
  'text': '内容',
  'content': '内容',
  'summary': '摘要',
  'message': '说明',
  'pendingtask': '待继续事项',
  'seconds': '时长',
  'command': '命令',
  'location': '地点',
  'kind': '类型',
  'status': '状态',
};

const HUMAN_STATUS_LABELS: Record<string, string> = {
  'completed': '已完成',
  'done': '已完成',
  'succeeded': '已完成',
  'ok': '已完成',
  'pending': '处理中',
  'running': '进行中',
  'failed': '未能完成',
  'error': '未能完成',
  'denied': '已拒绝',
  'cancelled': '已取消',
};

const looksLikeMechanicalToolName = (raw: string): boolean => {
  const clean: string = raw.trim();
  if (clean.length === 0) return true;
  return /^[a-z0-9_.:/-]+$/i.test(clean);
};

/** 面向审批卡与工具详情页的人话标题：绝不暴露英文机械工具名 */
export const humanToolTitle = (toolName: string, input?: JsonObject, preferredTitle?: string | null): string => {
  if (preferredTitle !== undefined && preferredTitle !== null && preferredTitle.trim().length > 0
    && !looksLikeMechanicalToolName(preferredTitle)) {
    return preferredTitle.trim();
  }
  const staticLabel: string | null = toolStaticLabel(toolName, input);
  if (staticLabel !== null && !looksLikeMechanicalToolName(staticLabel)) return staticLabel;
  const subAction: string = humanRemoteSubToolAction(toolName);
  if (subAction.length > 0) return subAction;
  return '工具操作';
};

export interface ToolHumanDetail {
  title: string;
  inputLines: ToolApprovalLine[];
  outputSummary: string;
  outputLines: ToolApprovalLine[];
}

const formatHumanDetailFieldValue = (key: string, value: string): string => {
  const lowerKey: string = key.toLowerCase();
  if (lowerKey === 'deviceid' || lowerKey === 'target_device_id') {
    return resolveCrossDeviceDisplayName(value, '所选设备');
  }
  if (lowerKey === 'tool') {
    const mapped: string = humanRemoteSubToolAction(value);
    return mapped.length > 0 ? mapped : '执行操作';
  }
  if (lowerKey === 'target') {
    const low: string = value.toLowerCase();
    if (low === 'mac') return 'Mac';
    if (low === 'cloud') return '云端';
  }
  if (lowerKey === 'kind') {
    const low: string = value.toLowerCase();
    if (low === 'continue') return '接力到其他设备';
    if (low === 'return_result') return '把结果带回原设备';
    if (low === 'clipboard') return '剪贴板文本';
    if (low === 'image') return '图片';
    if (low === 'file') return '文件';
  }
  if (lowerKey === 'status') {
    const mapped: string | undefined = HUMAN_STATUS_LABELS[value.toLowerCase()];
    if (mapped !== undefined) return mapped;
  }
  return value;
};

/**
 * 供工具详情页默认视图使用的人话摘要：不出现英文工具名，默认不显示 JSON。
 */
export const buildToolHumanDetail = (
  toolName: string,
  input: JsonObject,
  outputJson: JsonObject,
  rawOutputText: string,
  preferredTitle?: string | null,
): ToolHumanDetail => {
  const title: string = humanToolTitle(toolName, input, preferredTitle);
  if (toolName === 'send_to_chat') return { title, inputLines: [], outputLines: [], outputSummary: title };
  const approval: ToolApprovalSummary | null = buildToolApprovalSummary(toolName, input);
  const inputLines: ToolApprovalLine[] = [];
  if (approval !== null && approval.lines.length > 0) {
    for (let i: number = 0; i < approval.lines.length; i++) {
      const line: ToolApprovalLine = approval.lines[i];
      const lowerLabel: string = line.label.toLowerCase();
      const mappedLabel: string = HUMAN_FIELD_LABELS[lowerLabel] ?? line.label;
      if (looksLikeMechanicalToolName(mappedLabel) && mappedLabel === line.label) continue;
      inputLines.push({
        label: mappedLabel,
        value: formatHumanDetailFieldValue(lowerLabel, line.value),
      });
    }
  } else {
    const masked: JsonObject = maskSensitiveJsonObject(input);
    for (const key of Object.keys(masked)) {
      if (inputLines.length >= 6) break;
      if (key === 'display_title') continue;
      const lowerKey: string = key.toLowerCase();
      const mappedLabel: string | undefined = HUMAN_FIELD_LABELS[lowerKey];
      if (mappedLabel === undefined) continue;
      const val: string | null = scalarText(masked, key);
      if (val !== null) {
        inputLines.push({ label: mappedLabel, value: formatHumanDetailFieldValue(lowerKey, val) });
      }
    }
  }

  const outputLines: ToolApprovalLine[] = [];
  let outputSummary: string = '';
  const maskedOut: JsonObject = maskSensitiveJsonObject(outputJson);
  const statusRaw: string | null = scalarText(maskedOut, 'status');
  if (statusRaw !== null) {
    outputLines.push({ label: '状态', value: formatHumanDetailFieldValue('status', statusRaw) });
  }
  const detailText: string | null = scalarText(maskedOut, 'detailText')
    ?? scalarText(maskedOut, 'summary')
    ?? scalarText(maskedOut, 'message')
    ?? scalarText(maskedOut, 'text');
  if (detailText !== null) {
    outputSummary = detailText;
  } else {
    const errVal: JsonValue | undefined = maskedOut['error'];
    if (errVal !== undefined && errVal !== null && typeof errVal === 'object' && !Array.isArray(errVal)) {
      const errMsg: string | null = scalarText(errVal as JsonObject, 'message');
      if (errMsg !== null) outputSummary = errMsg;
    } else if (typeof errVal === 'string' && errVal.trim().length > 0 && !looksLikeMechanicalToolName(errVal)) {
      outputSummary = compactValue(errVal, 240);
    }
  }
  const devNameOut: string | null = scalarText(maskedOut, 'deviceName') ?? scalarText(maskedOut, 'targetLabel');
  if (devNameOut !== null) outputLines.push({ label: '设备', value: devNameOut });
  const nameOut: string | null = scalarText(maskedOut, 'name') ?? scalarText(maskedOut, 'title');
  if (nameOut !== null) outputLines.push({ label: '项目', value: nameOut });
  const durationMs: number | null = intOf(maskedOut, 'durationMs');
  if (durationMs !== null && durationMs > 0) {
    outputLines.push({ label: '时长', value: formatDurationSeconds(Math.round(durationMs / 1000)) });
  }

  if (outputSummary.length === 0) {
    const trimmedRaw: string = rawOutputText.trim();
    const isJsonLike: boolean = (trimmedRaw.startsWith('{') && trimmedRaw.endsWith('}'))
      || (trimmedRaw.startsWith('[') && trimmedRaw.endsWith(']'));
    if (trimmedRaw.length > 0 && !isJsonLike) {
      outputSummary = compactValue(trimmedRaw, 360);
    } else if (maskedOut['ok'] === false || statusRaw === 'failed' || statusRaw === 'error') {
      outputSummary = '这项操作未能完成。';
    } else if (trimmedRaw.length > 0 || Object.keys(maskedOut).length > 0) {
      outputSummary = '已完成这项操作。';
    } else {
      outputSummary = '等待结果返回。';
    }
  }

  if (toolName === 'send_to_device') {
    const targetName: string | null = scalarText(maskedOut, 'targetDeviceName');
    if (targetName !== null && maskedOut['ok'] === true) {
      outputSummary = `已发给 ${targetName}，回复完成后会自动带回当前对话。`;
    }
  }
  if (toolName === 'device_call') {
    const subTool: string | null = stringField(input, 'tool');
    if (subTool !== null && subTool.length > 0) {
      outputSummary = outputSummary.split(subTool).join(humanRemoteSubToolAction(subTool) || '所请求的操作');
    }
    if (outputSummary.startsWith('目标设备未开放该能力：')) outputSummary = '目标设备暂未开放这项操作。';
  }
  return { title, inputLines, outputSummary, outputLines };
};

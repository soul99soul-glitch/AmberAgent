// conversation_handoff.ts — 对话接力（Conversation Handoff，严格对齐 §2.3 统一合同）纯逻辑
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构、零 SDK 依赖。

import type { AmberRelayTargetPlatform } from './cloud_dialogue_contract.ts';
import type { RemoteGatewaySlot } from './gateway_slots.ts';
import type { JsonObject, JsonValue } from './json.ts';
import type { UIMessage, UIMessagePart, UIMessagePartCrossDeviceCard } from './message.ts';
import { makeUIMessage, toText } from './message.ts';
import type { Conversation, MessageNode } from './conversation.ts';
import { makeConversation, toMessageNode } from './conversation.ts';
import { utf8ByteLength } from './memory_sync.ts';
import type { CrossDeviceCardAttachment } from './cross_device_card.ts';
import { formatCrossDeviceCardForModel, makeResultCrossDeviceCard } from './cross_device_card.ts';
import type { DeviceCapabilitiesSnapshot } from './device_tool_mailbox.ts';

export const HANDOFF_MAX_RECENT_MESSAGES: number = 30;
export const HANDOFF_WIRE_RECENT_MESSAGES_LIMIT: number = 10;
export const HANDOFF_MAX_SUMMARY_CHARS: number = 800;
export const HANDOFF_MAX_MESSAGE_CHARS: number = 4000;
export const HANDOFF_MAX_PAYLOAD_BYTES: number = 256 * 1024;
export const HANDOFF_CONTINUITY_WHAT_MAX_CHARS: number = 600;
export const HANDOFF_CONTINUITY_MAX_TOOLS: number = 6;
export const HANDOFF_CONTINUITY_MAX_ARTIFACTS: number = 6;
export const HANDOFF_CONTINUITY_MAX_MEMORIES: number = 6;
export const HANDOFF_CONTINUITY_MAX_OPEN_LOOPS: number = 5;
export const HANDOFF_CONTINUITY_PROMPT_MAX_CHARS: number = 2400;

export type HandoffHost = 'cloud' | 'mac' | 'local';
export type HandoffKind = 'continue' | 'return_result';
export type HandoffContinuityMode = 'explicit_handoff' | 'passive_checkpoint';
export type HandoffActiveTaskStatus = 'idle' | 'running' | 'waiting_approval';

export interface HandoffToolSummary {
  toolName: string;
  status: string;
  summary: string;
  timestampMs: number;
}

export interface HandoffArtifactRef {
  id: string;
  kind: string;
  title: string;
  relayId?: string;
  mimeType?: string;
  previewText?: string;
}

export interface HandoffContinuityPacket {
  mode: string;
  topicTitle?: string;
  whatJustHappened: string;
  toolSummaries: HandoffToolSummary[];
  artifactRefs: HandoffArtifactRef[];
  workingMemories: string[];
  openLoops: string[];
  memoryRev?: number;
  soulRev?: number;
  activeTaskStatus?: string;
  activeTaskLabel?: string;
}

export interface RawHandoffToolSummary {
  toolName?: string;
  status?: string;
  summary?: string;
  timestampMs?: number;
}

export interface RawHandoffArtifactRef {
  id?: string;
  kind?: string;
  title?: string;
  relayId?: string;
  mimeType?: string;
  previewText?: string;
}

export interface RawHandoffContinuityPacket {
  mode?: string;
  topicTitle?: string;
  whatJustHappened?: string;
  toolSummaries?: RawHandoffToolSummary[];
  artifactRefs?: RawHandoffArtifactRef[];
  workingMemories?: string[];
  openLoops?: string[];
  memoryRev?: number;
  soulRev?: number;
  activeTaskStatus?: string;
  activeTaskLabel?: string;
}

export interface HandoffOriginPointer {
  sourceDeviceId: string;
  sourceDeviceName: string;
  sourceConversationId: string;
  handoffId?: string;
}

export interface HandoffMessageAttachment {
  relayId: string;
  mimeType: string;
  name: string;
  partIndex?: number;
}

export interface HandoffRecentMessage {
  role: 'user' | 'assistant';
  text: string;
  attachments?: HandoffMessageAttachment[];
}

export interface ConversationHandoffCreateRequest {
  // §1.2 二期冻结扩展字段
  kind?: HandoffKind;
  targetConversationId?: string;
  // §2.3 冻结字段
  targetDeviceId?: string;
  sourceDeviceName?: string;
  sourceConversationId?: string;
  title?: string;
  summary: string;
  messages?: HandoffRecentMessage[];
  pendingTask?: string;
  // Plan A Phase 1 结构化连续上下文包（100% 向后兼容）
  continuity?: HandoffContinuityPacket;
  // 向后兼容字段（供旧测试/旧服务端兼容）
  conversationId?: string;
  workItemId?: string;
  host: HandoffHost;
  recentMessages?: HandoffRecentMessage[];
  targetPlatform?: AmberRelayTargetPlatform;
}

export interface ConversationHandoffItem {
  id: string;
  kind?: HandoffKind;
  targetConversationId?: string;
  sourceConversationId?: string;
  conversationId?: string;
  workItemId?: string;
  host: HandoffHost;
  title?: string;
  summary: string;
  messages: HandoffRecentMessage[];
  recentMessages: HandoffRecentMessage[];
  pendingTask?: string;
  continuity?: HandoffContinuityPacket;
  sourceDeviceId: string;
  sourceDeviceName: string;
  sourcePlatform: string;
  targetDeviceId?: string;
  targetPlatform?: string;
  createdAtMs: number;
  expiresAtMs: number;
  slot?: RemoteGatewaySlot;
  gatewayId?: string;
  pairedDeviceId?: string;
  localExpiresAtMs?: number;
}

export interface ConversationHandoffListResponse {
  items: ConversationHandoffItem[];
  serverTimeMs: number;
}

export interface ConversationHandoffDeleteResponse {
  deleted: boolean;
  id: string;
}

export interface RawHandoffMessageAttachment {
  relayId?: string;
  mimeType?: string;
  name?: string;
}

export interface RawHandoffRecentMessage {
  role?: string;
  text?: string;
  attachments?: RawHandoffMessageAttachment[];
}

export interface RawConversationHandoffItem {
  id?: string;
  handoffId?: string;
  kind?: string;
  targetConversationId?: string;
  sourceConversationId?: string;
  conversationId?: string;
  workItemId?: string;
  host?: string;
  title?: string;
  summary?: string;
  messages?: RawHandoffRecentMessage[];
  recentMessages?: RawHandoffRecentMessage[];
  pendingTask?: string;
  continuity?: RawHandoffContinuityPacket;
  sourceDeviceId?: string;
  sourceDeviceName?: string;
  sourcePlatform?: string;
  targetDeviceId?: string;
  targetPlatform?: string;
  createdAtMs?: number;
  createdAt?: number;
  expiresAtMs?: number;
  expiresAt?: number;
}

export interface RawConversationHandoffListResponse {
  items?: RawConversationHandoffItem[];
  serverTimeMs?: number;
}

export interface RawConversationHandoffDeleteResponse {
  deleted?: boolean;
  id?: string;
}

const trimOptional = (raw: string | undefined): string | undefined => {
  if (typeof raw !== 'string') return undefined;
  const trimmed: string = raw.trim();
  return trimmed.length > 0 ? trimmed : undefined;
};

const clipText = (raw: string, maxChars: number): string => {
  const clean: string = raw.trim();
  if (clean.length <= maxChars) return clean;
  const end: number = maxChars - 1;
  const lastUnit: number = clean.charCodeAt(end - 1);
  return `${clean.substring(0, lastUnit >= 0xd800 && lastUnit <= 0xdbff ? end - 1 : end).trimEnd()}…`;
};

const normalizeAttachments = (raw: RawHandoffMessageAttachment[] | undefined): HandoffMessageAttachment[] | undefined => {
  if (!Array.isArray(raw) || raw.length === 0) return undefined;
  const out: HandoffMessageAttachment[] = [];
  for (let i: number = 0; i < raw.length; i++) {
    const entry: RawHandoffMessageAttachment = raw[i];
    if (entry === null || entry === undefined || typeof entry !== 'object') continue;
    const relayId: string = typeof entry.relayId === 'string' ? entry.relayId.trim() : '';
    if (relayId.length === 0) continue;
    const mimeType: string = typeof entry.mimeType === 'string' && entry.mimeType.trim().length > 0
      ? entry.mimeType.trim()
      : 'application/octet-stream';
    const name: string = typeof entry.name === 'string' && entry.name.trim().length > 0
      ? entry.name.trim()
      : '附件';
    out.push({ relayId, mimeType, name });
  }
  return out.length > 0 ? out : undefined;
};

export const normalizeHandoffContinuityPacket = (
  raw: RawHandoffContinuityPacket | null | undefined,
): HandoffContinuityPacket | undefined => {
  if (raw === null || raw === undefined || typeof raw !== 'object' || Array.isArray(raw)) return undefined;
  const rawMode: string = typeof raw.mode === 'string' ? raw.mode.trim().toLowerCase() : '';
  const mode: string = rawMode === 'passive_checkpoint' ? 'passive_checkpoint' : 'explicit_handoff';
  const whatJustHappened: string = typeof raw.whatJustHappened === 'string'
    ? clipText(raw.whatJustHappened, HANDOFF_CONTINUITY_WHAT_MAX_CHARS) : '';

  const toolSummaries: HandoffToolSummary[] = [];
  if (Array.isArray(raw.toolSummaries)) {
    const startIdx: number = Math.max(0, raw.toolSummaries.length - HANDOFF_CONTINUITY_MAX_TOOLS);
    for (let i: number = startIdx; i < raw.toolSummaries.length; i++) {
      const entry: RawHandoffToolSummary = raw.toolSummaries[i];
      if (entry === null || entry === undefined || typeof entry !== 'object') continue;
      const toolName: string = typeof entry.toolName === 'string' ? clipText(entry.toolName, 64) : '';
      if (toolName.length === 0) continue;
      const status: string = typeof entry.status === 'string' && entry.status.trim().length > 0
        ? clipText(entry.status, 32).toLowerCase() : 'completed';
      const summary: string = typeof entry.summary === 'string' ? clipText(entry.summary, 240) : '';
      const ts: number = typeof entry.timestampMs === 'number' && Number.isFinite(entry.timestampMs) && entry.timestampMs >= 0
        ? Math.floor(entry.timestampMs) : 0;
      toolSummaries.push({ toolName, status, summary, timestampMs: ts });
    }
  }

  const artifactRefs: HandoffArtifactRef[] = [];
  if (Array.isArray(raw.artifactRefs)) {
    const startIdx: number = Math.max(0, raw.artifactRefs.length - HANDOFF_CONTINUITY_MAX_ARTIFACTS);
    for (let i: number = startIdx; i < raw.artifactRefs.length; i++) {
      const entry: RawHandoffArtifactRef = raw.artifactRefs[i];
      if (entry === null || entry === undefined || typeof entry !== 'object') continue;
      const id: string = typeof entry.id === 'string' ? clipText(entry.id, 128) : '';
      const title: string = typeof entry.title === 'string' ? clipText(entry.title, 160) : '';
      if (id.length === 0 || title.length === 0) continue;
      const kind: string = typeof entry.kind === 'string' && entry.kind.trim().length > 0
        ? clipText(entry.kind, 32).toLowerCase() : 'file';
      const ref: HandoffArtifactRef = { id, kind, title };
      const relayId: string | undefined = trimOptional(entry.relayId);
      if (relayId !== undefined && relayId.length <= 128) ref.relayId = relayId;
      const mimeType: string | undefined = trimOptional(entry.mimeType);
      if (mimeType !== undefined) ref.mimeType = clipText(mimeType, 128);
      const previewText: string | undefined = trimOptional(entry.previewText);
      if (previewText !== undefined) ref.previewText = clipText(previewText, 240);
      artifactRefs.push(ref);
    }
  }

  const workingMemories: string[] = [];
  if (Array.isArray(raw.workingMemories)) {
    for (let i: number = 0; i < raw.workingMemories.length && workingMemories.length < HANDOFF_CONTINUITY_MAX_MEMORIES; i++) {
      const item: string = typeof raw.workingMemories[i] === 'string' ? clipText(raw.workingMemories[i], 220) : '';
      if (item.length > 0) workingMemories.push(item);
    }
  }

  const openLoops: string[] = [];
  if (Array.isArray(raw.openLoops)) {
    for (let i: number = 0; i < raw.openLoops.length && openLoops.length < HANDOFF_CONTINUITY_MAX_OPEN_LOOPS; i++) {
      const item: string = typeof raw.openLoops[i] === 'string' ? clipText(raw.openLoops[i], 200) : '';
      if (item.length > 0) openLoops.push(item);
    }
  }

  const packet: HandoffContinuityPacket = {
    mode,
    whatJustHappened,
    toolSummaries,
    artifactRefs,
    workingMemories,
    openLoops,
  };
  const topicTitle: string | undefined = trimOptional(raw.topicTitle);
  if (topicTitle !== undefined) packet.topicTitle = clipText(topicTitle, 160);
  if (typeof raw.memoryRev === 'number' && Number.isFinite(raw.memoryRev) && raw.memoryRev >= 0) {
    packet.memoryRev = Math.floor(raw.memoryRev);
  }
  if (typeof raw.soulRev === 'number' && Number.isFinite(raw.soulRev) && raw.soulRev >= 0) {
    packet.soulRev = Math.floor(raw.soulRev);
  }
  const activeTaskStatusRaw: string = typeof raw.activeTaskStatus === 'string'
    ? raw.activeTaskStatus.trim().toLowerCase() : '';
  if (activeTaskStatusRaw === 'idle' || activeTaskStatusRaw === 'running' || activeTaskStatusRaw === 'waiting_approval') {
    packet.activeTaskStatus = activeTaskStatusRaw;
  }
  const activeTaskLabel: string | undefined = trimOptional(raw.activeTaskLabel);
  if (activeTaskLabel !== undefined) packet.activeTaskLabel = clipText(activeTaskLabel, 120);
  return packet;
};

export const serializeHandoffContinuityPacket = (packet: HandoffContinuityPacket): JsonObject => {
  const normalized: HandoffContinuityPacket = normalizeHandoffContinuityPacket(packet) ?? {
    mode: 'explicit_handoff',
    whatJustHappened: '',
    toolSummaries: [],
    artifactRefs: [],
    workingMemories: [],
    openLoops: [],
  };
  const toolRows: JsonValue[] = [];
  for (let i: number = 0; i < normalized.toolSummaries.length; i++) {
    const t: HandoffToolSummary = normalized.toolSummaries[i];
    toolRows.push({
      toolName: t.toolName,
      status: t.status,
      summary: t.summary,
      timestampMs: t.timestampMs,
    });
  }
  const artifactRows: JsonValue[] = [];
  for (let i: number = 0; i < normalized.artifactRefs.length; i++) {
    const a: HandoffArtifactRef = normalized.artifactRefs[i];
    const row: JsonObject = { id: a.id, kind: a.kind, title: a.title };
    if (a.relayId !== undefined) row['relayId'] = a.relayId;
    if (a.mimeType !== undefined) row['mimeType'] = a.mimeType;
    if (a.previewText !== undefined) row['previewText'] = a.previewText;
    artifactRows.push(row);
  }
  const obj: JsonObject = {
    mode: normalized.mode,
    whatJustHappened: normalized.whatJustHappened,
    toolSummaries: toolRows,
    artifactRefs: artifactRows,
    workingMemories: normalized.workingMemories.slice(),
    openLoops: normalized.openLoops.slice(),
  };
  if (normalized.topicTitle !== undefined) obj['topicTitle'] = normalized.topicTitle;
  if (normalized.memoryRev !== undefined) obj['memoryRev'] = normalized.memoryRev;
  if (normalized.soulRev !== undefined) obj['soulRev'] = normalized.soulRev;
  if (normalized.activeTaskStatus !== undefined) obj['activeTaskStatus'] = normalized.activeTaskStatus;
  if (normalized.activeTaskLabel !== undefined) obj['activeTaskLabel'] = normalized.activeTaskLabel;
  return obj;
};

export interface BuildContinuityPacketOptions {
  mode?: HandoffContinuityMode;
  topicTitle?: string;
  pendingTask?: string;
  workingMemories?: string[];
  openLoops?: string[];
  memoryRev?: number;
  soulRev?: number;
  activeTaskStatus?: HandoffActiveTaskStatus;
  activeTaskLabel?: string;
  attachmentsByMessageId?: Record<string, HandoffMessageAttachment[]>;
}

export const buildHandoffContinuityPacket = (
  messages: UIMessage[],
  opts?: BuildContinuityPacketOptions,
): HandoffContinuityPacket => {
  const mode: HandoffContinuityMode = opts?.mode ?? 'explicit_handoff';
  const toolSummaries: HandoffToolSummary[] = [];
  const artifactRefs: HandoffArtifactRef[] = [];
  const seenArtifacts: Set<string> = new Set<string>();
  const recentLines: string[] = [];

  for (let i: number = 0; i < messages.length; i++) {
    const m: UIMessage = messages[i];
    if (m.role === 'user' || m.role === 'assistant') {
      const plain: string = toText(m).replace(/\s+/g, ' ').trim();
      if (plain.length > 0) {
        const speaker: string = m.role === 'assistant' ? 'Amber' : '我';
        recentLines.push(`${speaker}：${clipText(plain, 160)}`);
      }
    }
    const atts: HandoffMessageAttachment[] = opts?.attachmentsByMessageId?.[m.id] ?? [];
    for (let j: number = 0; j < m.parts.length; j++) {
      const part: UIMessagePart = m.parts[j];
      if (part.type === 'tool') {
        const status: string = part.approvalState.type === 'denied'
          ? 'denied'
          : (part.approvalState.type === 'pending'
            ? 'pending'
            : (part.output.length > 0 ? 'completed' : 'running'));
        let summaryText: string = '';
        for (let k: number = 0; k < part.output.length; k++) {
          const outPart: UIMessagePart = part.output[k];
          if (outPart.type === 'text' && outPart.text.trim().length > 0) {
            summaryText = outPart.text.replace(/\s+/g, ' ').trim();
            break;
          }
        }
        if (summaryText.length === 0 && part.input.trim().length > 0) {
          summaryText = part.input.replace(/\s+/g, ' ').trim();
        }
        const parsedTs: number = Date.parse(m.createdAt);
        toolSummaries.push({
          toolName: clipText(part.toolName, 64),
          status,
          summary: clipText(summaryText || part.toolName, 160),
          timestampMs: Number.isFinite(parsedTs) && parsedTs > 0 ? Math.floor(parsedTs) : 0,
        });
      } else if (part.type === 'document') {
        const key: string = `doc:${part.url || part.fileName}`;
        if (!seenArtifacts.has(key)) {
          seenArtifacts.add(key);
          const matchedAtt: HandoffMessageAttachment | undefined = atts.find(
            (a: HandoffMessageAttachment): boolean => a.partIndex === j || (a.partIndex === undefined && a.name === part.fileName),
          );
          const ref: HandoffArtifactRef = {
            id: `${m.id}:doc:${j}`,
            kind: 'document',
            title: clipText(part.fileName || '文档', 100),
          };
          if (matchedAtt !== undefined) ref.relayId = matchedAtt.relayId;
          if (part.mime.trim().length > 0) ref.mimeType = part.mime.trim();
          artifactRefs.push(ref);
        }
      } else if (part.type === 'image') {
        const key: string = `img:${part.url}`;
        if (!seenArtifacts.has(key)) {
          seenArtifacts.add(key);
          const name: string = part.url.substring(part.url.lastIndexOf('/') + 1);
          const matchedAtt: HandoffMessageAttachment | undefined = atts.find(
            (a: HandoffMessageAttachment): boolean => a.partIndex === j || (a.partIndex === undefined && a.name === name),
          );
          const ref: HandoffArtifactRef = {
            id: `${m.id}:img:${j}`,
            kind: 'image',
            title: matchedAtt?.name ?? '图片',
          };
          if (matchedAtt !== undefined) ref.relayId = matchedAtt.relayId;
          ref.mimeType = matchedAtt?.mimeType ?? 'image/jpeg';
          artifactRefs.push(ref);
        }
      } else if (part.type === 'mini_app') {
        const key: string = `app:${part.appId}`;
        if (!seenArtifacts.has(key)) {
          seenArtifacts.add(key);
          artifactRefs.push({
            id: part.appId || `${m.id}:app:${j}`,
            kind: 'mini_app',
            title: clipText(part.title || '小应用', 100),
            previewText: part.description.trim().length > 0 ? clipText(part.description, 160) : undefined,
          });
        }
      }
    }
  }

  const tailStart: number = Math.max(0, recentLines.length - 4);
  const whatBase: string = recentLines.slice(tailStart).join(' / ');
  const whatJustHappened: string = clipText(
    whatBase.length > 0 ? whatBase : ((opts?.topicTitle ?? '').trim() || '继续当前对话'),
    HANDOFF_CONTINUITY_WHAT_MAX_CHARS,
  );

  const openLoops: string[] = [];
  if (opts?.pendingTask !== undefined && opts.pendingTask.trim().length > 0) {
    openLoops.push(clipText(opts.pendingTask, 180));
  }
  if (opts?.openLoops !== undefined) {
    for (let i: number = 0; i < opts.openLoops.length && openLoops.length < HANDOFF_CONTINUITY_MAX_OPEN_LOOPS; i++) {
      const loop: string = clipText(opts.openLoops[i], 180);
      if (loop.length > 0 && openLoops.indexOf(loop) < 0) openLoops.push(loop);
    }
  }

  const workingMemories: string[] = [];
  if (opts?.workingMemories !== undefined) {
    for (let i: number = 0; i < opts.workingMemories.length && workingMemories.length < HANDOFF_CONTINUITY_MAX_MEMORIES; i++) {
      const mem: string = clipText(opts.workingMemories[i], 180);
      if (mem.length > 0 && workingMemories.indexOf(mem) < 0) workingMemories.push(mem);
    }
  }

  const packet: HandoffContinuityPacket = {
    mode,
    whatJustHappened,
    toolSummaries: toolSummaries.length > HANDOFF_CONTINUITY_MAX_TOOLS
      ? toolSummaries.slice(toolSummaries.length - HANDOFF_CONTINUITY_MAX_TOOLS)
      : toolSummaries,
    artifactRefs: artifactRefs.length > HANDOFF_CONTINUITY_MAX_ARTIFACTS
      ? artifactRefs.slice(artifactRefs.length - HANDOFF_CONTINUITY_MAX_ARTIFACTS)
      : artifactRefs,
    workingMemories,
    openLoops,
  };
  const cleanTopic: string | undefined = trimOptional(opts?.topicTitle);
  if (cleanTopic !== undefined) packet.topicTitle = clipText(cleanTopic, 120);
  if (opts?.memoryRev !== undefined && Number.isFinite(opts.memoryRev) && opts.memoryRev >= 0) {
    packet.memoryRev = Math.floor(opts.memoryRev);
  }
  if (opts?.soulRev !== undefined && Number.isFinite(opts.soulRev) && opts.soulRev >= 0) {
    packet.soulRev = Math.floor(opts.soulRev);
  }
  if (opts?.activeTaskStatus !== undefined) packet.activeTaskStatus = opts.activeTaskStatus;
  const cleanLabel: string | undefined = trimOptional(opts?.activeTaskLabel);
  if (cleanLabel !== undefined) packet.activeTaskLabel = clipText(cleanLabel, 120);
  return packet;
};

/**
 * 将跨端连续上下文包渲染为有界 `<cross-device-continuity>` 系统上下文块（供下一轮推理一次性注入）。
 */
export const formatCrossDeviceContinuityBlock = (
  sourceDeviceName: string,
  packet: HandoffContinuityPacket | undefined,
  summary: string,
  pendingTask?: string,
): string => {
  const deviceLabel: string = sourceDeviceName.trim() || '其他设备';
  const lines: string[] = ['<cross-device-continuity>'];
  lines.push('请参考以下跨端上下文，接续用户当前的请求。');
  lines.push(`来源设备：${deviceLabel}`);
  if (packet?.topicTitle !== undefined && packet.topicTitle.trim().length > 0) {
    lines.push(`当前主题：${packet.topicTitle.trim()}`);
  }
  const what: string = (packet?.whatJustHappened ?? '').trim() || summary.trim();
  if (what.length > 0) {
    lines.push(`刚刚发生：${clipText(what, HANDOFF_CONTINUITY_WHAT_MAX_CHARS)}`);
  }
  if (packet?.activeTaskStatus !== undefined && packet.activeTaskStatus !== 'idle') {
    const label: string = packet.activeTaskLabel ? `（${packet.activeTaskLabel}）` : '';
    lines.push(`他端任务状态：${packet.activeTaskStatus}${label}`);
  }
  const loops: string[] = [];
  if (pendingTask !== undefined && pendingTask.trim().length > 0) loops.push(clipText(pendingTask, 200));
  if (packet !== undefined) {
    for (let i: number = 0; i < packet.openLoops.length; i++) {
      if (loops.indexOf(packet.openLoops[i]) < 0) loops.push(packet.openLoops[i]);
    }
  }
  if (loops.length > 0) {
    lines.push('未闭环事项：');
    for (let i: number = 0; i < loops.length; i++) {
      lines.push(`- ${loops[i]}`);
    }
  }
  if (packet !== undefined && packet.toolSummaries.length > 0) {
    lines.push('近期工具轨迹：');
    for (let i: number = 0; i < packet.toolSummaries.length; i++) {
      const t: HandoffToolSummary = packet.toolSummaries[i];
      lines.push(`- [${t.status}] ${t.toolName}: ${clipText(t.summary, 140)}`);
    }
  }
  if (packet !== undefined && packet.artifactRefs.length > 0) {
    lines.push('关联产物：');
    for (let i: number = 0; i < packet.artifactRefs.length; i++) {
      const a: HandoffArtifactRef = packet.artifactRefs[i];
      const extra: string = a.previewText ? ` — ${clipText(a.previewText, 100)}` : '';
      lines.push(`- (${a.kind}) ${a.title}${extra}`);
    }
  }
  if (packet !== undefined && packet.workingMemories.length > 0) {
    lines.push('相关工作记忆：');
    for (let i: number = 0; i < packet.workingMemories.length; i++) {
      lines.push(`- ${packet.workingMemories[i]}`);
    }
  }
  const closing: string = '\n</cross-device-continuity>';
  const content: string = lines.slice(1).join('\n').replace(/<(?=\/?cross-device-continuity>)/gi, '＜');
  return lines[0] + '\n' + clipText(content, HANDOFF_CONTINUITY_PROMPT_MAX_CHARS - lines[0].length - 1 - closing.length)
    + closing;
};

export const normalizeHandoffRecentMessages = (
  raw: RawHandoffRecentMessage[] | undefined,
): HandoffRecentMessage[] => {
  if (!Array.isArray(raw)) return [];
  const startIdx: number = Math.max(0, raw.length - HANDOFF_MAX_RECENT_MESSAGES);
  const out: HandoffRecentMessage[] = [];
  for (let i: number = startIdx; i < raw.length; i++) {
    const entry: RawHandoffRecentMessage = raw[i];
    if (entry === null || entry === undefined || typeof entry !== 'object') continue;
    const rawRole: string = typeof entry.role === 'string' ? entry.role.trim().toLowerCase() : 'user';
    if (rawRole !== 'user' && rawRole !== 'assistant') continue;
    const role: 'user' | 'assistant' = rawRole;
    const text: string = typeof entry.text === 'string' ? clipText(entry.text, HANDOFF_MAX_MESSAGE_CHARS) : '';
    const attachments: HandoffMessageAttachment[] | undefined = normalizeAttachments(entry.attachments);
    if (text.length === 0 && attachments === undefined) continue;
    const item: HandoffRecentMessage = { role, text };
    if (attachments !== undefined) item.attachments = attachments;
    out.push(item);
  }
  return out;
};

export const normalizeConversationHandoffItem = (
  raw: RawConversationHandoffItem | null | undefined,
  slot?: RemoteGatewaySlot,
): ConversationHandoffItem | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const id: string = typeof raw.id === 'string' && raw.id.trim().length > 0
    ? raw.id.trim()
    : (typeof raw.handoffId === 'string' ? raw.handoffId.trim() : '');
  const summary: string = typeof raw.summary === 'string' ? clipText(raw.summary, HANDOFF_MAX_SUMMARY_CHARS) : '';
  const hostRaw: string = typeof raw.host === 'string' ? raw.host.trim().toLowerCase() : '';
  const host: HandoffHost = hostRaw === 'cloud' || hostRaw === 'mac' || hostRaw === 'local'
    ? hostRaw
    : (slot === 'mac' ? 'mac' : 'cloud');
  const expiresRaw: number | undefined = raw.expiresAtMs ?? raw.expiresAt;
  if (id.length === 0 || summary.length === 0) return null;
  const createdRaw: number | undefined = raw.createdAtMs ?? raw.createdAt;
  const createdAtMs: number = typeof createdRaw === 'number' && Number.isFinite(createdRaw) && createdRaw >= 0
    ? Math.floor(createdRaw) : 0;
  const expiresAtMs: number = typeof expiresRaw === 'number' && Number.isFinite(expiresRaw) && expiresRaw > 0
    ? Math.floor(expiresRaw)
    : (createdAtMs > 0 ? createdAtMs + 15 * 60 * 1000 : Date.now() + 15 * 60 * 1000);
  if (raw.expiresAtMs !== undefined && (!Number.isFinite(raw.expiresAtMs) || raw.expiresAtMs <= 0)) return null;

  const normalizedMsgs: HandoffRecentMessage[] = normalizeHandoffRecentMessages(
    Array.isArray(raw.messages) && raw.messages.length > 0 ? raw.messages : raw.recentMessages,
  );

  const kindRaw: string = typeof raw.kind === 'string' ? raw.kind.trim().toLowerCase() : '';
  const kind: HandoffKind = kindRaw === 'return_result' ? 'return_result' : 'continue';
  const item: ConversationHandoffItem = {
    id,
    kind,
    host,
    summary,
    messages: normalizedMsgs,
    recentMessages: normalizedMsgs,
    sourceDeviceId: typeof raw.sourceDeviceId === 'string' ? raw.sourceDeviceId.trim() : '',
    sourceDeviceName: typeof raw.sourceDeviceName === 'string' && raw.sourceDeviceName.trim().length > 0
      ? raw.sourceDeviceName.trim()
      : '其他设备',
    sourcePlatform: typeof raw.sourcePlatform === 'string' && raw.sourcePlatform.trim().length > 0
      ? raw.sourcePlatform.trim().toLowerCase()
      : 'unknown',
    createdAtMs,
    expiresAtMs,
  };
  const targetConvId: string | undefined = trimOptional(raw.targetConversationId);
  if (targetConvId !== undefined) item.targetConversationId = targetConvId;
  const srcConvId: string | undefined = trimOptional(raw.sourceConversationId) ?? trimOptional(raw.conversationId);
  if (srcConvId !== undefined) {
    item.sourceConversationId = srcConvId;
    item.conversationId = srcConvId;
  }
  const workItemId: string | undefined = trimOptional(raw.workItemId);
  if (workItemId !== undefined) item.workItemId = workItemId;
  const title: string | undefined = trimOptional(raw.title);
  if (title !== undefined) item.title = title;
  const pendingTask: string | undefined = trimOptional(raw.pendingTask);
  if (pendingTask !== undefined) item.pendingTask = pendingTask;
  const continuity: HandoffContinuityPacket | undefined = normalizeHandoffContinuityPacket(raw.continuity);
  if (continuity !== undefined) item.continuity = continuity;
  const targetDeviceId: string | undefined = trimOptional(raw.targetDeviceId);
  if (targetDeviceId !== undefined) item.targetDeviceId = targetDeviceId;
  const targetPlatform: string | undefined = trimOptional(raw.targetPlatform);
  if (targetPlatform !== undefined) item.targetPlatform = targetPlatform.toLowerCase();
  if (slot !== undefined) item.slot = slot;
  return item;
};

export const normalizeConversationHandoffListResponse = (
  raw: RawConversationHandoffListResponse | null | undefined,
  slot?: RemoteGatewaySlot,
): ConversationHandoffListResponse => {
  if (raw === null || raw === undefined || typeof raw !== 'object') {
    return { items: [], serverTimeMs: 0 };
  }
  const items: ConversationHandoffItem[] = [];
  if (Array.isArray(raw.items)) {
    for (let i: number = 0; i < raw.items.length; i++) {
      const item: ConversationHandoffItem | null = normalizeConversationHandoffItem(raw.items[i], slot);
      if (item !== null) items.push(item);
    }
  }
  const serverTimeMs: number = typeof raw.serverTimeMs === 'number' && Number.isFinite(raw.serverTimeMs) && raw.serverTimeMs >= 0
    ? Math.floor(raw.serverTimeMs) : 0;
  return { items, serverTimeMs };
};

export const validateHandoffCreateRequest = (req: ConversationHandoffCreateRequest): string | null => {
  if (req.host !== 'cloud' && req.host !== 'mac' && req.host !== 'local') {
    return '无效的对话宿主类型';
  }
  if (typeof req.summary !== 'string' || req.summary.trim().length === 0) {
    return '接力摘要不能为空';
  }
  return null;
};

const messageTextForHandoff = (m: UIMessage): string => {
  const chunks: string[] = [];
  const plain: string = toText(m).trim();
  if (plain.length > 0) chunks.push(plain);
  for (let i: number = 0; i < m.parts.length; i++) {
    const part: UIMessagePart = m.parts[i];
    if (part.type === 'crossDeviceCard') {
      chunks.push(formatCrossDeviceCardForModel(part));
    }
  }
  return clipText(chunks.join('\n'), HANDOFF_MAX_MESSAGE_CHARS);
};

export interface HandoffBuildOptions {
  kind?: HandoffKind;
  targetConversationId?: string;
  sourceDeviceName?: string;
  pendingTask?: string;
  attachmentsByMessageId?: Record<string, HandoffMessageAttachment[]>;
  continuity?: HandoffContinuityPacket;
}

export const buildHandoffCreateRequestFromMessages = (
  conversationId: string,
  title: string,
  host: HandoffHost,
  messages: UIMessage[],
  workItemId?: string,
  targetPlatform?: AmberRelayTargetPlatform,
  targetDeviceId?: string,
  options?: HandoffBuildOptions,
): ConversationHandoffCreateRequest => {
  const eligible: HandoffRecentMessage[] = [];
  for (let i: number = 0; i < messages.length; i++) {
    const m: UIMessage = messages[i];
    if (m.role !== 'user' && m.role !== 'assistant') continue;
    const text: string = options?.kind === 'return_result'
      ? clipText(toText(m).trim(), HANDOFF_MAX_MESSAGE_CHARS) : messageTextForHandoff(m);
    const atts: HandoffMessageAttachment[] | undefined = options?.attachmentsByMessageId?.[m.id];
    if (text.length === 0 && (atts === undefined || atts.length === 0)) continue;
    const entry: HandoffRecentMessage = { role: m.role, text };
    if (atts !== undefined && atts.length > 0) entry.attachments = atts.slice();
    eligible.push(entry);
  }
  // 最多 30 条，从新到旧截断（保留最新的 30 条）
  const recent: HandoffRecentMessage[] = eligible.length > HANDOFF_MAX_RECENT_MESSAGES
    ? eligible.slice(eligible.length - HANDOFF_MAX_RECENT_MESSAGES)
    : eligible;

  const cleanTitle: string = clipText(title, 160) || '当前对话';
  let summary: string = cleanTitle;
  if (recent.length > 0) {
    const tailParts: string[] = [];
    const previewStart: number = Math.max(0, recent.length - 4);
    for (let i: number = previewStart; i < recent.length; i++) {
      const prefix: string = recent[i].role === 'assistant' ? 'Amber' : '我';
      const compact: string = recent[i].text.replace(/\s+/g, ' ').trim();
      if (compact.length > 0) tailParts.push(`${prefix}：${compact}`);
    }
    const joined: string = tailParts.join(' / ');
    summary = clipText(joined.length > 0 ? `${cleanTitle}：${joined}` : cleanTitle, HANDOFF_MAX_SUMMARY_CHARS);
  }
  const cleanConvId: string = conversationId.trim();
  const cleanSourceName: string = (options?.sourceDeviceName ?? '').trim() || '鸿蒙设备';
  const recentWire: HandoffRecentMessage[] = recent.length > HANDOFF_WIRE_RECENT_MESSAGES_LIMIT
    ? recent.slice(recent.length - HANDOFF_WIRE_RECENT_MESSAGES_LIMIT)
    : recent;
  const req: ConversationHandoffCreateRequest = {
    host,
    sourceDeviceName: cleanSourceName,
    sourceConversationId: cleanConvId,
    title: cleanTitle,
    summary,
    messages: recent,
    recentMessages: recentWire,
  };
  if (options?.continuity !== undefined) {
    req.continuity = normalizeHandoffContinuityPacket(options.continuity);
  }
  if (options?.kind !== undefined) {
    req.kind = options.kind;
  }
  if (options?.targetConversationId !== undefined && options.targetConversationId.trim().length > 0) {
    req.targetConversationId = options.targetConversationId.trim();
  }
  if (cleanConvId.length > 0) req.conversationId = cleanConvId;
  if (workItemId !== undefined && workItemId.trim().length > 0) req.workItemId = workItemId.trim();
  if (targetPlatform !== undefined) req.targetPlatform = targetPlatform;
  if (targetDeviceId !== undefined && targetDeviceId.trim().length > 0) req.targetDeviceId = targetDeviceId.trim();
  if (options?.pendingTask !== undefined && options.pendingTask.trim().length > 0) {
    req.pendingTask = clipText(options.pendingTask, 400);
  }
  return req;
};

const serializeHandoffMessage = (m: HandoffRecentMessage): JsonObject => {
  const row: JsonObject = { role: m.role, text: m.text };
  if (m.attachments !== undefined && m.attachments.length > 0) {
    const attRows: JsonValue[] = [];
    for (let i: number = 0; i < m.attachments.length; i++) {
      const a: HandoffMessageAttachment = m.attachments[i];
      attRows.push({ relayId: a.relayId, mimeType: a.mimeType, name: a.name });
    }
    row['attachments'] = attRows;
  }
  return row;
};

/** POST /v2/handoff 同时携带当前字段和旧网关读取的兼容字段。 */
export const serializeHandoffWirePayload = (
  req: ConversationHandoffCreateRequest,
  fallbackDeviceName: string = '鸿蒙设备',
  maxBytes: number = HANDOFF_MAX_PAYLOAD_BYTES,
): string => {
  const rawMessages: HandoffRecentMessage[] = req.messages ?? req.recentMessages ?? [];
  // 严格保证 role 只能是 user 或 assistant，最多 30 条（保留最新）
  const validMessages: HandoffRecentMessage[] = [];
  for (let i: number = 0; i < rawMessages.length; i++) {
    const m: HandoffRecentMessage = rawMessages[i];
    const roleLower: string = typeof m.role === 'string' ? m.role.trim().toLowerCase() : '';
    if (roleLower !== 'user' && roleLower !== 'assistant') continue;
    const role: 'user' | 'assistant' = roleLower;
    const entry: HandoffRecentMessage = { role, text: clipText(m.text, HANDOFF_MAX_MESSAGE_CHARS) };
    if (m.attachments !== undefined && m.attachments.length > 0) {
      entry.attachments = m.attachments.slice();
    }
    validMessages.push(entry);
  }
  const kept: HandoffRecentMessage[] = validMessages.length > HANDOFF_MAX_RECENT_MESSAGES
    ? validMessages.slice(validMessages.length - HANDOFF_MAX_RECENT_MESSAGES)
    : validMessages;

  const sourceConversationId: string = (req.sourceConversationId ?? req.conversationId ?? '').trim();
  const continuity: JsonObject | undefined = req.continuity === undefined
    ? undefined : serializeHandoffContinuityPacket(req.continuity);
  const buildObj = (msgs: HandoffRecentMessage[]): JsonObject => {
    const recentTail: HandoffRecentMessage[] = msgs.length > HANDOFF_WIRE_RECENT_MESSAGES_LIMIT
      ? msgs.slice(msgs.length - HANDOFF_WIRE_RECENT_MESSAGES_LIMIT)
      : msgs;
    const obj: JsonObject = {
      sourceDeviceName: clipText(req.sourceDeviceName ?? '', 64) || fallbackDeviceName,
      sourceConversationId,
      host: req.host,
      title: clipText(req.title ?? '', 160) || '当前对话',
      summary: clipText(req.summary, HANDOFF_MAX_SUMMARY_CHARS),
      messages: msgs.map(serializeHandoffMessage),
      recentMessages: recentTail.map((msg: HandoffRecentMessage): JsonObject => serializeHandoffMessage({
        role: msg.role, text: clipText(msg.text, 1000), attachments: msg.attachments,
      })),
    };
    if (sourceConversationId.length > 0) obj['conversationId'] = sourceConversationId;
    const workItemId: string | undefined = trimOptional(req.workItemId);
    if (workItemId !== undefined) obj['workItemId'] = workItemId;
    if (req.kind === 'return_result' || req.kind === 'continue') {
      obj['kind'] = req.kind;
    }
    if (req.targetDeviceId !== undefined && req.targetDeviceId.trim().length > 0) {
      obj['targetDeviceId'] = req.targetDeviceId.trim();
    }
    const targetPlatform: string | undefined = trimOptional(req.targetPlatform);
    if (targetPlatform !== undefined) obj['targetPlatform'] = targetPlatform;
    if (req.targetConversationId !== undefined && req.targetConversationId.trim().length > 0) {
      obj['targetConversationId'] = req.targetConversationId.trim();
    }
    if (req.pendingTask !== undefined && req.pendingTask.trim().length > 0) {
      obj['pendingTask'] = clipText(req.pendingTask, HANDOFF_MAX_MESSAGE_CHARS);
    }
    if (continuity !== undefined) obj['continuity'] = continuity;
    return obj;
  };

  let serialized: string = JSON.stringify(buildObj(kept));
  while (utf8ByteLength(serialized) > maxBytes && kept.length > 0) {
    kept.shift();
    serialized = JSON.stringify(buildObj(kept));
  }
  return serialized;
};

export const pickLatestIncomingHandoff = (
  items: ConversationHandoffItem[],
  selfDeviceIds: string[],
  nowMs: number,
  dismissedIds: Set<string>,
): ConversationHandoffItem | null => {
  let latest: ConversationHandoffItem | null = null;
  for (let i: number = 0; i < items.length; i++) {
    const item: ConversationHandoffItem = items[i];
    if (dismissedIds.has(item.id)) continue;
    if (nowMs >= (item.localExpiresAtMs ?? item.expiresAtMs)) continue;
    if (item.sourceDeviceId.length > 0 && selfDeviceIds.indexOf(item.sourceDeviceId) >= 0) continue;
    if (item.targetDeviceId !== undefined) {
      if (item.pairedDeviceId !== undefined
        ? item.targetDeviceId !== item.pairedDeviceId : selfDeviceIds.indexOf(item.targetDeviceId) < 0) continue;
    } else if (item.targetPlatform !== undefined && item.targetPlatform !== 'harmony') {
      continue;
    }
    if (latest === null || item.createdAtMs > latest.createdAtMs) {
      latest = item;
    }
  }
  return latest;
};

export const buildHandoffContinuationDraft = (item: ConversationHandoffItem): string => {
  const lines: string[] = [];
  const titleLabel: string = item.title !== undefined && item.title.length > 0 ? `「${item.title}」` : '这段对话';
  lines.push(`继续来自 ${item.sourceDeviceName} 的${titleLabel}：`);
  lines.push(item.summary);
  const list: HandoffRecentMessage[] = item.messages.length > 0 ? item.messages : item.recentMessages;
  if (list.length > 0) {
    const tail: HandoffRecentMessage[] = list.slice(Math.max(0, list.length - 3));
    lines.push('');
    for (let i: number = 0; i < tail.length; i++) {
      if (tail[i].role !== 'user' && tail[i].role !== 'assistant') continue;
      const prefix: string = tail[i].role === 'assistant' ? 'Amber' : '我';
      lines.push(`${prefix}：${tail[i].text}`);
    }
  }
  return lines.join('\n');
};

/**
 * §0.4 接力接收端创建带完整上下文的新本地会话：
 * - 标注「从 <设备名> 接力」来源
 * - 注入来源摘要、未完成任务与最近消息（最多 30 条），用户可直接继续对话。
 */
export const buildHandoffContinuationConversation = (
  item: ConversationHandoffItem,
  newConversationId: string,
  assistantId?: string,
  attachmentsByRelayId?: ReadonlyMap<string, UIMessagePart>,
): Conversation => {
  const sourceName: string = item.sourceDeviceName.trim() || '其他设备';
  const rawTitle: string = (item.title ?? '').trim();
  const convTitle: string = rawTitle.length > 0
    ? `从 ${sourceName} 接力 · ${clipText(rawTitle, 28)}`
    : `从 ${sourceName} 接力`;

  const nodes: MessageNode[] = [];
  const contextLines: string[] = [
    `[从 ${sourceName} 接力的对话上下文]`,
    `来源摘要：${item.summary}`,
  ];
  if (item.pendingTask !== undefined && item.pendingTask.trim().length > 0) {
    contextLines.push(`待继续事项：${item.pendingTask.trim()}`);
  }
  const sysMeta: JsonObject = {
    handoffOrigin: {
      sourceDeviceId: item.sourceDeviceId,
      sourceDeviceName: sourceName,
      sourceConversationId: item.sourceConversationId ?? item.conversationId ?? '',
      handoffId: item.id,
    },
  };
  const sysMsg: UIMessage = makeUIMessage('system', [{
    type: 'text',
    text: contextLines.join('\n'),
    metadata: sysMeta,
  }]);
  nodes.push(toMessageNode(sysMsg));

  const list: HandoffRecentMessage[] = item.messages.length > 0 ? item.messages : item.recentMessages;
  const maxCopy: HandoffRecentMessage[] = list.length > HANDOFF_MAX_RECENT_MESSAGES
    ? list.slice(list.length - HANDOFF_MAX_RECENT_MESSAGES)
    : list;
  for (let i: number = 0; i < maxCopy.length; i++) {
    const entry: HandoffRecentMessage = maxCopy[i];
    let body: string = entry.text;
    const parts: UIMessagePart[] = [];
    const missing: string[] = [];
    for (const attachment of entry.attachments ?? []) {
      const part: UIMessagePart | undefined = attachmentsByRelayId?.get(attachment.relayId);
      if (part !== undefined) parts.push(part);
      else missing.push(attachment.name);
    }
    if (missing.length > 0) {
      body = body.length > 0 ? `${body}\n[附带文件：${missing.join('、')}]` : `[附带文件：${missing.join('、')}]`;
    }
    if (body.trim().length > 0) parts.unshift({ type: 'text', text: body, metadata: null });
    if (parts.length === 0) continue;
    const msg: UIMessage = makeUIMessage(entry.role, parts);
    nodes.push(toMessageNode(msg));
  }

  const openingLines: string[] = [`已从 ${sourceName} 接力这段对话。`, `摘要：${item.summary}`];
  if (item.pendingTask !== undefined && item.pendingTask.trim().length > 0) {
    openingLines.push(`未完成事项：${item.pendingTask.trim()}`);
  }
  openingLines.push('你可以直接继续说，我会接着上面的上下文推进。');
  const introMsg: UIMessage = makeUIMessage('assistant', [{
    type: 'text',
    text: openingLines.join('\n'),
    metadata: { handoffSourceDevice: sourceName, handoffId: item.id },
  }]);
  nodes.push(toMessageNode(introMsg));

  return makeConversation(newConversationId, nodes, {
    title: convTitle,
    assistantId,
  });
};

/**
 * §1.3 从接力续聊会话中读取来源设备指针（用于展示「来自 {sourceDeviceName}」与「把结果带回 {sourceDeviceName}」）。
 */
export const extractHandoffOriginFromConversation = (
  conv: Conversation | null | undefined,
): HandoffOriginPointer | null => {
  if (conv === null || conv === undefined) return null;
  for (let i: number = 0; i < conv.messageNodes.length; i++) {
    const node: MessageNode = conv.messageNodes[i];
    for (let j: number = 0; j < node.messages.length; j++) {
      const msg: UIMessage = node.messages[j];
      for (let k: number = 0; k < msg.parts.length; k++) {
        const part: UIMessagePart = msg.parts[k];
        if (part.type !== 'text' || part.metadata === null) continue;
        const rawOrigin: JsonValue | undefined = part.metadata['handoffOrigin'];
        if (typeof rawOrigin !== 'object' || rawOrigin === null || Array.isArray(rawOrigin)) continue;
        const obj: JsonObject = rawOrigin as JsonObject;
        const sourceDeviceId: string = typeof obj['sourceDeviceId'] === 'string'
          ? (obj['sourceDeviceId'] as string).trim() : '';
        const sourceDeviceName: string = typeof obj['sourceDeviceName'] === 'string'
          ? (obj['sourceDeviceName'] as string).trim() : '';
        const sourceConversationId: string = typeof obj['sourceConversationId'] === 'string'
          ? (obj['sourceConversationId'] as string).trim() : '';
        const handoffId: string = typeof obj['handoffId'] === 'string'
          ? (obj['handoffId'] as string).trim() : '';
        if (sourceDeviceName.length > 0 || sourceDeviceId.length > 0) {
          const ptr: HandoffOriginPointer = {
            sourceDeviceId,
            sourceDeviceName: sourceDeviceName || '原设备',
            sourceConversationId,
          };
          if (handoffId.length > 0) ptr.handoffId = handoffId;
          return ptr;
        }
      }
    }
  }
  return null;
};

/**
 * §1.3 明确选择目标设备：仅 1 台其他在线设备时默认预选该设备，否则返回 null 供用户点选。
 */
export const selectDefaultHandoffTarget = (
  onlineDevices: ReadonlyArray<DeviceCapabilitiesSnapshot>,
  selfDeviceId: string = '',
): DeviceCapabilitiesSnapshot | null => {
  const cleanSelf: string = selfDeviceId.trim();
  const others: DeviceCapabilitiesSnapshot[] = [];
  for (let i: number = 0; i < onlineDevices.length; i++) {
    const dev: DeviceCapabilitiesSnapshot = onlineDevices[i];
    if (dev.online === false) continue;
    if (cleanSelf.length > 0 && dev.deviceId === cleanSelf) continue;
    others.push(dev);
  }
  return others.length === 1 ? others[0] : null;
};

/**
 * §1.3 构造「把结果带回原设备」（kind="return_result"）接力请求。
 */
export const latestHandoffResult = (messages: UIMessage[]): UIMessage[] => {
  for (let i = messages.length - 1; i >= 0; i--) {
    const message = messages[i];
    if (message.role !== 'assistant' || message.parts.some(p => p.type === 'tool')) continue;
    if (message.parts.some(p => (p.type === 'text' && p.text.trim().length > 0)
      || p.type === 'document' || p.type === 'image')) return [message];
  }
  return [];
};

export const buildReturnResultHandoffRequest = (
  origin: HandoffOriginPointer,
  currentConversationId: string,
  title: string,
  messages: UIMessage[],
  sourceDeviceName: string,
  summaryOverride?: string,
  attachmentsByMessageId?: Record<string, HandoffMessageAttachment[]>,
): ConversationHandoffCreateRequest => {
  const req: ConversationHandoffCreateRequest = buildHandoffCreateRequestFromMessages(
    currentConversationId,
    title || '处理结果',
    'local',
    latestHandoffResult(messages),
    undefined,
    undefined,
    origin.sourceDeviceId || undefined,
    {
      kind: 'return_result',
      targetConversationId: origin.sourceConversationId || undefined,
      sourceDeviceName,
      attachmentsByMessageId,
    },
  );
  if (summaryOverride !== undefined && summaryOverride.trim().length > 0) {
    req.summary = clipText(summaryOverride, HANDOFF_MAX_SUMMARY_CHARS);
  }
  return req;
};

/**
 * §1.3 原设备收到 kind="return_result" 后，构造成插入原对话的 crossDeviceCard(kind="result")。
 */
export const buildReturnResultCrossDeviceCard = (
  item: ConversationHandoffItem,
  attachments: CrossDeviceCardAttachment[] = [],
): UIMessagePartCrossDeviceCard => {
  const sourceName: string = item.sourceDeviceName.trim() || '其他设备';
  const msgLines: string[] = [];
  const list: HandoffRecentMessage[] = item.messages.length > 0 ? item.messages : item.recentMessages;
  for (let i: number = 0; i < list.length; i++) {
    const t: string = list[i].text.trim();
    if (t.length > 0) msgLines.push(t);
  }
  const detailText: string = msgLines.length > 0 ? msgLines.join('\n\n') : item.summary;
  return makeResultCrossDeviceCard({
    cardId: `handoff-return-${item.id}`,
    sourceDeviceId: item.sourceDeviceId || 'remote',
    sourceDeviceName: sourceName,
    title: item.title && item.title.trim().length > 0
      ? `${sourceName} 返回结果 · ${item.title.trim()}`
      : `${sourceName} 返回处理结果`,
    status: 'done',
    createdAt: item.createdAtMs > 0 ? item.createdAtMs : Date.now(),
    targetLabel: sourceName,
    summary: item.summary,
    detailText,
    attachments,
  });
};

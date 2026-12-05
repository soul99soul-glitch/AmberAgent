// cross_device_card.ts — 跨设备统一对话流卡片（§4 crossDeviceCard）纯领域模型与持久化辅助
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构、零 SDK 依赖。

import type { JsonObject, JsonValue } from './json.ts';
import type {
  CrossDeviceCardKind,
  CrossDeviceCardStatus,
  UIMessage,
  UIMessagePart,
  UIMessagePartCrossDeviceCard,
} from './message.ts';
import { makeUIMessage } from './message.ts';
import type { Conversation, MessageNode } from './conversation.ts';
import { makeMessageNode, patchConversation, toMessageNode } from './conversation.ts';
import { nowIso } from './ids.ts';

export const CROSS_DEVICE_CARD_KINDS: ReadonlyArray<CrossDeviceCardKind> = [
  'screen',
  'result',
  'file',
  'approval',
  'handoff',
  'orchestration',
];

export const CROSS_DEVICE_CARD_STATUSES: ReadonlyArray<CrossDeviceCardStatus> = [
  'pending',
  'running',
  'done',
  'failed',
  'expired',
];

export interface CrossDeviceCardAttachment {
  name: string;
  mimeType: string;
  relayId?: string;
  localPath?: string;
  url?: string;
  sizeBytes?: number;
}

export interface ScreenCardPayload {
  imageRef: string;
  videoRef: string;
  durationMs: number;
  posterRef: string;
  liveSessionId: string;
  targetDeviceId: string;
  targetDeviceName: string;
}

export type OrchestrationStepStatus =
  | 'pending'
  | 'running'
  | 'waiting_approval'
  | 'done'
  | 'failed'
  | 'skipped';

export interface OrchestrationStep {
  stepId: string;
  title: string;
  targetDeviceId: string;
  targetDeviceName: string;
  tool: string;
  status: OrchestrationStepStatus;
  callId: string | null;
  outputSummary: string | null;
  relayId: string | null;
}

export interface OrchestrationFinalResult {
  summary: string;
  attachments: CrossDeviceCardAttachment[];
}

export interface OrchestrationCardPayload {
  taskId: string;
  currentStepIndex: number;
  steps: OrchestrationStep[];
  finalResult: OrchestrationFinalResult | null;
}

export interface ResultCardPayload {
  targetLabel: string;
  summary: string;
  detailText: string;
  attachments: CrossDeviceCardAttachment[];
}

export interface FileCardPayload {
  name: string;
  mimeType: string;
  sizeBytes: number;
  relayId: string;
  localPath: string;
  direction: string;
}

export interface ApprovalCardPayload {
  requestId: string;
  actionSummary: string;
  riskLevel: string;
  expiresAt: number;
  requiresLocalApproval: boolean;
  highRisk: boolean;
  kind: string;
  toolName: string;
  question: string;
  options: string[];
  slot: string;
  gatewayId: string;
  pairedDeviceId: string;
}

export interface HandoffCardPayload {
  handoffId: string;
  direction: 'out' | 'in';
  summary: string;
  messageCount: number;
  sourceConversationId: string;
  title: string;
  pendingTask: string;
  targetDeviceName: string;
  slot: string;
  gatewayId: string;
  pairedDeviceId: string;
  messagesJson: string;
  continuity?: JsonObject;
  localAttachments: CrossDeviceCardAttachment[];
  expiresAt: number;
}

const isObj = (v: JsonValue | undefined): v is JsonObject =>
  typeof v === 'object' && v !== null && !Array.isArray(v);

const readStr = (obj: JsonObject, key: string, fallback: string = ''): string => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'string' ? v : fallback;
};

const readNum = (obj: JsonObject, key: string, fallback: number = 0): number => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'number' && Number.isFinite(v) ? Math.floor(v) : fallback;
};

const readBool = (obj: JsonObject, key: string, fallback: boolean = false): boolean => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'boolean' ? v : fallback;
};

export const normalizeCrossDeviceCardKind = (raw: string): CrossDeviceCardKind | null => {
  const clean: string = raw.trim();
  if (
    clean === 'screen'
    || clean === 'result'
    || clean === 'file'
    || clean === 'approval'
    || clean === 'handoff'
    || clean === 'orchestration'
  ) {
    return clean;
  }
  return null;
};

export const normalizeCrossDeviceCardStatus = (raw: string): CrossDeviceCardStatus => {
  const clean: string = raw.trim();
  if (clean === 'pending' || clean === 'running' || clean === 'done' || clean === 'failed' || clean === 'expired') {
    return clean;
  }
  return 'done';
};

export interface CrossDeviceCardInit {
  kind: CrossDeviceCardKind;
  cardId: string;
  sourceDeviceId: string;
  sourceDeviceName: string;
  title: string;
  status: CrossDeviceCardStatus;
  createdAt?: number;
  payload: JsonObject;
  metadata?: JsonObject | null;
}

export const makeCrossDeviceCard = (init: CrossDeviceCardInit): UIMessagePartCrossDeviceCard => ({
  type: 'crossDeviceCard',
  kind: init.kind,
  cardId: init.cardId,
  sourceDeviceId: init.sourceDeviceId,
  sourceDeviceName: init.sourceDeviceName,
  title: init.title,
  status: init.status,
  createdAt: init.createdAt !== undefined && Number.isFinite(init.createdAt) && init.createdAt > 0
    ? Math.floor(init.createdAt)
    : Date.now(),
  payload: init.payload,
  metadata: init.metadata ?? null,
});

export interface ScreenCardInput {
  cardId: string;
  sourceDeviceId: string;
  sourceDeviceName: string;
  title?: string;
  status?: CrossDeviceCardStatus;
  createdAt?: number;
  imageRef?: string;
  videoRef?: string;
  durationMs?: number;
  posterRef?: string;
  liveSessionId?: string;
  targetDeviceId?: string;
  targetDeviceName?: string;
}

export const makeScreenCrossDeviceCard = (input: ScreenCardInput): UIMessagePartCrossDeviceCard => {
  const payload: JsonObject = {};
  if (input.imageRef !== undefined && input.imageRef.trim().length > 0) {
    payload['imageRef'] = input.imageRef.trim();
  }
  if (input.videoRef !== undefined && input.videoRef.trim().length > 0) {
    payload['videoRef'] = input.videoRef.trim();
  }
  if (input.durationMs !== undefined && Number.isFinite(input.durationMs) && input.durationMs > 0) {
    payload['durationMs'] = Math.floor(input.durationMs);
  }
  if (input.posterRef !== undefined && input.posterRef.trim().length > 0) {
    payload['posterRef'] = input.posterRef.trim();
  }
  if (input.liveSessionId !== undefined && input.liveSessionId.trim().length > 0) {
    payload['liveSessionId'] = input.liveSessionId.trim();
  }
  if (input.targetDeviceId !== undefined && input.targetDeviceId.trim().length > 0) {
    payload['targetDeviceId'] = input.targetDeviceId.trim();
  }
  if (input.targetDeviceName !== undefined && input.targetDeviceName.trim().length > 0) {
    payload['targetDeviceName'] = input.targetDeviceName.trim();
  }
  return makeCrossDeviceCard({
    kind: 'screen',
    cardId: input.cardId,
    sourceDeviceId: input.sourceDeviceId,
    sourceDeviceName: input.sourceDeviceName,
    title: input.title ?? `${input.sourceDeviceName || '远端设备'} 屏幕画面`,
    status: input.status ?? 'done',
    createdAt: input.createdAt,
    payload,
  });
};

export interface ResultCardInput {
  cardId: string;
  sourceDeviceId: string;
  sourceDeviceName: string;
  title: string;
  status?: CrossDeviceCardStatus;
  createdAt?: number;
  targetLabel: string;
  summary: string;
  detailText: string;
  attachments?: CrossDeviceCardAttachment[];
}

export const serializeCardAttachments = (attachments: CrossDeviceCardAttachment[]): JsonValue[] => {
  const out: JsonValue[] = [];
  for (let i: number = 0; i < attachments.length; i++) {
    const att: CrossDeviceCardAttachment = attachments[i];
    const row: JsonObject = {
      name: att.name,
      mimeType: att.mimeType,
    };
    if (att.relayId !== undefined && att.relayId.trim().length > 0) row['relayId'] = att.relayId.trim();
    if (att.localPath !== undefined && att.localPath.trim().length > 0) row['localPath'] = att.localPath.trim();
    if (att.url !== undefined && att.url.trim().length > 0) row['url'] = att.url.trim();
    if (att.sizeBytes !== undefined && Number.isFinite(att.sizeBytes) && att.sizeBytes >= 0) {
      row['sizeBytes'] = Math.floor(att.sizeBytes);
    }
    out.push(row);
  }
  return out;
};

export const makeResultCrossDeviceCard = (input: ResultCardInput): UIMessagePartCrossDeviceCard => {
  const payload: JsonObject = {
    targetLabel: input.targetLabel,
    summary: input.summary,
    detailText: input.detailText,
    attachments: serializeCardAttachments(input.attachments ?? []),
  };
  return makeCrossDeviceCard({
    kind: 'result',
    cardId: input.cardId,
    sourceDeviceId: input.sourceDeviceId,
    sourceDeviceName: input.sourceDeviceName,
    title: input.title,
    status: input.status ?? 'done',
    createdAt: input.createdAt,
    payload,
  });
};

export interface FileCardInput {
  cardId: string;
  sourceDeviceId: string;
  sourceDeviceName: string;
  title?: string;
  status?: CrossDeviceCardStatus;
  createdAt?: number;
  name: string;
  mimeType: string;
  sizeBytes: number;
  relayId?: string;
  localPath?: string;
  direction?: 'in' | 'out';
}

export const makeFileCrossDeviceCard = (input: FileCardInput): UIMessagePartCrossDeviceCard => {
  const payload: JsonObject = {
    name: input.name,
    mimeType: input.mimeType,
    sizeBytes: Math.max(0, Math.floor(input.sizeBytes)),
  };
  if (input.relayId !== undefined && input.relayId.trim().length > 0) {
    payload['relayId'] = input.relayId.trim();
  }
  if (input.localPath !== undefined && input.localPath.trim().length > 0) {
    payload['localPath'] = input.localPath.trim();
  }
  if (input.direction !== undefined) {
    payload['direction'] = input.direction;
  }
  return makeCrossDeviceCard({
    kind: 'file',
    cardId: input.cardId,
    sourceDeviceId: input.sourceDeviceId,
    sourceDeviceName: input.sourceDeviceName,
    title: input.title ?? input.name,
    status: input.status ?? 'done',
    createdAt: input.createdAt,
    payload,
  });
};

export interface ApprovalCardInput {
  cardId: string;
  sourceDeviceId: string;
  sourceDeviceName: string;
  title: string;
  status?: CrossDeviceCardStatus;
  createdAt?: number;
  requestId: string;
  actionSummary: string;
  riskLevel: string;
  expiresAt: number;
  requiresLocalApproval?: boolean;
  highRisk?: boolean;
  kind?: string;
  toolName?: string;
  question?: string;
  options?: string[];
  slot?: string;
  gatewayId?: string;
  pairedDeviceId?: string;
}

export const makeApprovalCrossDeviceCard = (input: ApprovalCardInput): UIMessagePartCrossDeviceCard => {
  const payload: JsonObject = {
    requestId: input.requestId,
    actionSummary: input.actionSummary,
    riskLevel: input.riskLevel,
    expiresAt: Math.max(0, Math.floor(input.expiresAt)),
  };
  if (input.requiresLocalApproval === true) payload['requiresLocalApproval'] = true;
  if (input.highRisk === true) payload['highRisk'] = true;
  if (input.kind !== undefined && input.kind.length > 0) payload['kind'] = input.kind;
  if (input.toolName !== undefined && input.toolName.length > 0) payload['toolName'] = input.toolName;
  if (input.question !== undefined && input.question.length > 0) payload['question'] = input.question;
  if (input.options !== undefined && input.options.length > 0) payload['options'] = input.options.slice();
  if (input.slot !== undefined && input.slot.length > 0) payload['slot'] = input.slot;
  if (input.gatewayId !== undefined && input.gatewayId.length > 0) payload['gatewayId'] = input.gatewayId;
  if (input.pairedDeviceId !== undefined && input.pairedDeviceId.length > 0) {
    payload['pairedDeviceId'] = input.pairedDeviceId;
  }
  return makeCrossDeviceCard({
    kind: 'approval',
    cardId: input.cardId,
    sourceDeviceId: input.sourceDeviceId,
    sourceDeviceName: input.sourceDeviceName,
    title: input.title,
    status: input.status ?? 'pending',
    createdAt: input.createdAt,
    payload,
  });
};

export interface HandoffCardInput {
  cardId: string;
  sourceDeviceId: string;
  sourceDeviceName: string;
  title: string;
  status?: CrossDeviceCardStatus;
  createdAt?: number;
  handoffId: string;
  direction: 'out' | 'in';
  summary: string;
  messageCount: number;
  sourceConversationId?: string;
  pendingTask?: string;
  targetDeviceName?: string;
  slot?: string;
  gatewayId?: string;
  pairedDeviceId?: string;
  messagesJson?: string;
  continuity?: JsonObject;
  localAttachments?: CrossDeviceCardAttachment[];
  expiresAt?: number;
}

export const makeHandoffCrossDeviceCard = (input: HandoffCardInput): UIMessagePartCrossDeviceCard => {
  const payload: JsonObject = {
    handoffId: input.handoffId,
    direction: input.direction,
    summary: input.summary,
    messageCount: Math.max(0, Math.floor(input.messageCount)),
  };
  if (input.sourceConversationId !== undefined && input.sourceConversationId.length > 0) {
    payload['sourceConversationId'] = input.sourceConversationId;
  }
  if (input.title.trim().length > 0) {
    payload['title'] = input.title.trim();
  }
  if (input.pendingTask !== undefined && input.pendingTask.trim().length > 0) {
    payload['pendingTask'] = input.pendingTask.trim();
  }
  if (input.targetDeviceName !== undefined && input.targetDeviceName.trim().length > 0) {
    payload['targetDeviceName'] = input.targetDeviceName.trim();
  }
  if (input.slot !== undefined && input.slot.length > 0) payload['slot'] = input.slot;
  if (input.gatewayId !== undefined && input.gatewayId.length > 0) payload['gatewayId'] = input.gatewayId;
  if (input.pairedDeviceId !== undefined && input.pairedDeviceId.length > 0) {
    payload['pairedDeviceId'] = input.pairedDeviceId;
  }
  if (input.expiresAt !== undefined) payload['expiresAt'] = input.expiresAt;
  if (input.continuity !== undefined) payload['continuity'] = input.continuity;
  if (input.localAttachments !== undefined && input.localAttachments.length > 0) {
    payload['localAttachments'] = serializeCardAttachments(input.localAttachments);
  }
  if (input.messagesJson !== undefined && input.messagesJson.length > 0) {
    payload['messagesJson'] = input.messagesJson;
  }
  return makeCrossDeviceCard({
    kind: 'handoff',
    cardId: input.cardId,
    sourceDeviceId: input.sourceDeviceId,
    sourceDeviceName: input.sourceDeviceName,
    title: input.title,
    status: input.status ?? (input.direction === 'in' ? 'pending' : 'done'),
    createdAt: input.createdAt,
    payload,
  });
};

export interface OrchestrationCardInput {
  cardId: string;
  sourceDeviceId: string;
  sourceDeviceName: string;
  title: string;
  status?: CrossDeviceCardStatus;
  createdAt?: number;
  taskId?: string;
  currentStepIndex?: number;
  steps: OrchestrationStep[];
  finalResult?: OrchestrationFinalResult | null;
}

const normalizeOrchestrationStepStatus = (raw: string): OrchestrationStepStatus => {
  const clean: string = raw.trim().toLowerCase();
  if (
    clean === 'pending'
    || clean === 'running'
    || clean === 'waiting_approval'
    || clean === 'done'
    || clean === 'failed'
    || clean === 'skipped'
  ) {
    return clean;
  }
  return 'pending';
};

const serializeOrchestrationSteps = (steps: ReadonlyArray<OrchestrationStep>): JsonValue[] => {
  const out: JsonValue[] = [];
  for (let i: number = 0; i < steps.length; i++) {
    const s: OrchestrationStep = steps[i];
    out.push({
      stepId: s.stepId,
      title: s.title,
      targetDeviceId: s.targetDeviceId,
      targetDeviceName: s.targetDeviceName,
      tool: s.tool,
      status: s.status,
      callId: s.callId,
      outputSummary: s.outputSummary,
      relayId: s.relayId,
    });
  }
  return out;
};

export const makeOrchestrationCrossDeviceCard = (
  input: OrchestrationCardInput,
): UIMessagePartCrossDeviceCard => {
  const taskId: string = (input.taskId ?? input.cardId).trim() || input.cardId;
  const payload: JsonObject = {
    taskId,
    currentStepIndex: Math.max(0, Math.floor(input.currentStepIndex ?? 0)),
    steps: serializeOrchestrationSteps(input.steps),
  };
  if (input.finalResult !== undefined && input.finalResult !== null) {
    payload['finalResult'] = {
      summary: input.finalResult.summary,
      attachments: serializeCardAttachments(input.finalResult.attachments),
    };
  }
  return makeCrossDeviceCard({
    kind: 'orchestration',
    cardId: input.cardId,
    sourceDeviceId: input.sourceDeviceId,
    sourceDeviceName: input.sourceDeviceName,
    title: input.title,
    status: input.status ?? 'running',
    createdAt: input.createdAt,
    payload,
  });
};

// ── Payload Readers ──

export const readScreenCardPayload = (card: UIMessagePartCrossDeviceCard): ScreenCardPayload => ({
  imageRef: readStr(card.payload, 'imageRef', ''),
  videoRef: readStr(card.payload, 'videoRef', ''),
  durationMs: Math.max(0, readNum(card.payload, 'durationMs', 0)),
  posterRef: readStr(card.payload, 'posterRef', ''),
  liveSessionId: readStr(card.payload, 'liveSessionId', ''),
  targetDeviceId: readStr(card.payload, 'targetDeviceId', card.sourceDeviceId),
  targetDeviceName: readStr(card.payload, 'targetDeviceName', card.sourceDeviceName),
});

export const readOrchestrationCardPayload = (card: UIMessagePartCrossDeviceCard): OrchestrationCardPayload => {
  const steps: OrchestrationStep[] = [];
  const rawSteps: JsonValue | undefined = card.payload['steps'];
  if (Array.isArray(rawSteps)) {
    for (let i: number = 0; i < rawSteps.length; i++) {
      const entry: JsonValue = rawSteps[i];
      if (!isObj(entry)) continue;
      const callIdRaw: JsonValue | undefined = entry['callId'];
      const outputSummaryRaw: JsonValue | undefined = entry['outputSummary'];
      const relayIdRaw: JsonValue | undefined = entry['relayId'];
      steps.push({
        stepId: readStr(entry, 'stepId', `s${i + 1}`),
        title: readStr(entry, 'title', `步骤 ${i + 1}`),
        targetDeviceId: readStr(entry, 'targetDeviceId', ''),
        targetDeviceName: readStr(entry, 'targetDeviceName', '远端设备'),
        tool: readStr(entry, 'tool', ''),
        status: normalizeOrchestrationStepStatus(readStr(entry, 'status', 'pending')),
        callId: typeof callIdRaw === 'string' && callIdRaw.trim().length > 0 ? callIdRaw.trim() : null,
        outputSummary: typeof outputSummaryRaw === 'string' && outputSummaryRaw.trim().length > 0
          ? outputSummaryRaw.trim()
          : null,
        relayId: typeof relayIdRaw === 'string' && relayIdRaw.trim().length > 0 ? relayIdRaw.trim() : null,
      });
    }
  }
  let finalResult: OrchestrationFinalResult | null = null;
  const rawFinal: JsonValue | undefined = card.payload['finalResult'];
  if (isObj(rawFinal)) {
    const atts: CrossDeviceCardAttachment[] = [];
    const rawAtts: JsonValue | undefined = rawFinal['attachments'];
    if (Array.isArray(rawAtts)) {
      for (let i: number = 0; i < rawAtts.length; i++) {
        const entry: JsonValue = rawAtts[i];
        if (!isObj(entry)) continue;
        const att: CrossDeviceCardAttachment = {
          name: readStr(entry, 'name', '附件'),
          mimeType: readStr(entry, 'mimeType', 'application/octet-stream'),
        };
        const relayId: string = readStr(entry, 'relayId', '').trim();
        if (relayId.length > 0) att.relayId = relayId;
        const localPath: string = readStr(entry, 'localPath', '').trim();
        if (localPath.length > 0) att.localPath = localPath;
        const url: string = readStr(entry, 'url', '').trim();
        if (url.length > 0) att.url = url;
        const size: number = readNum(entry, 'sizeBytes', -1);
        if (size >= 0) att.sizeBytes = size;
        atts.push(att);
      }
    }
    const summary: string = readStr(rawFinal, 'summary', '');
    if (summary.length > 0 || atts.length > 0) {
      finalResult = { summary, attachments: atts };
    }
  }
  return {
    taskId: readStr(card.payload, 'taskId', card.cardId),
    currentStepIndex: Math.max(0, readNum(card.payload, 'currentStepIndex', 0)),
    steps,
    finalResult,
  };
};

export const upsertOrchestrationStep = (
  card: UIMessagePartCrossDeviceCard,
  step: OrchestrationStep,
  nextStatus?: CrossDeviceCardStatus,
  finalResult?: OrchestrationFinalResult | null,
): UIMessagePartCrossDeviceCard => {
  const existing: OrchestrationCardPayload = readOrchestrationCardPayload(card);
  const steps: OrchestrationStep[] = existing.steps.slice();
  let updatedIdx: number = -1;
  for (let i: number = 0; i < steps.length; i++) {
    if (steps[i].stepId === step.stepId) {
      steps[i] = step;
      updatedIdx = i;
      break;
    }
  }
  if (updatedIdx < 0) {
    updatedIdx = steps.length;
    steps.push(step);
  }
  let derivedStatus: CrossDeviceCardStatus = nextStatus ?? card.status;
  if (nextStatus === undefined) {
    if (steps.some((s: OrchestrationStep): boolean => s.status === 'failed')) {
      derivedStatus = 'failed';
    } else if (steps.some((s: OrchestrationStep): boolean => s.status === 'running' || s.status === 'waiting_approval')) {
      derivedStatus = 'running';
    } else if (steps.length > 0 && steps.every((s: OrchestrationStep): boolean => s.status === 'done' || s.status === 'skipped')) {
      derivedStatus = 'done';
    } else {
      derivedStatus = 'pending';
    }
  }
  const mergedFinal: OrchestrationFinalResult | null = finalResult !== undefined ? finalResult : existing.finalResult;
  return makeOrchestrationCrossDeviceCard({
    cardId: card.cardId,
    sourceDeviceId: card.sourceDeviceId,
    sourceDeviceName: card.sourceDeviceName,
    title: card.title,
    status: derivedStatus,
    createdAt: card.createdAt,
    taskId: existing.taskId,
    currentStepIndex: updatedIdx,
    steps,
    finalResult: mergedFinal,
  });
};

export const normalizeOrchestrationCardFromWire = (
  raw: JsonValue,
): UIMessagePartCrossDeviceCard | null => {
  if (!isObj(raw)) return null;
  const kindRaw: string = readStr(raw, 'kind', 'orchestration');
  if (kindRaw !== 'orchestration') return null;
  const payloadRaw: JsonValue | undefined = raw['payload'];
  if (!isObj(payloadRaw)) return null;
  const cardId: string = readStr(raw, 'cardId', '').trim() || readStr(payloadRaw, 'taskId', '').trim();
  if (cardId.length === 0) return null;
  const createdAtRaw: number = readNum(raw, 'createdAt', 0);
  const base: UIMessagePartCrossDeviceCard = makeCrossDeviceCard({
    kind: 'orchestration',
    cardId,
    sourceDeviceId: readStr(raw, 'sourceDeviceId', 'cloud'),
    sourceDeviceName: readStr(raw, 'sourceDeviceName', '云端'),
    title: readStr(raw, 'title', '跨设备任务编排'),
    status: normalizeCrossDeviceCardStatus(readStr(raw, 'status', 'running')),
    createdAt: createdAtRaw > 0 ? createdAtRaw : Date.now(),
    payload: payloadRaw,
  });
  const parsed: OrchestrationCardPayload = readOrchestrationCardPayload(base);
  return makeOrchestrationCrossDeviceCard({
    cardId: base.cardId,
    sourceDeviceId: base.sourceDeviceId,
    sourceDeviceName: base.sourceDeviceName,
    title: base.title,
    status: base.status,
    createdAt: base.createdAt,
    taskId: parsed.taskId,
    currentStepIndex: parsed.currentStepIndex,
    steps: parsed.steps,
    finalResult: parsed.finalResult,
  });
};

export const readDeviceCallResult = (result: JsonValue | null): OrchestrationFinalResult => {
  if (typeof result === 'string') return { summary: result.trim(), attachments: [] };
  if (!isObj(result)) return { summary: '', attachments: [] };
  const attachments: CrossDeviceCardAttachment[] = [];
  const raw: JsonValue | undefined = result['attachments'];
  if (Array.isArray(raw)) {
    for (const attachment of raw) {
      if (!isObj(attachment)) continue;
      const relayId: string = readStr(attachment, 'relayId', '');
      if (relayId.length === 0) continue;
      attachments.push({
        relayId,
        name: readStr(attachment, 'name', readStr(attachment, 'filename', '附件')),
        mimeType: readStr(attachment, 'mimeType', 'application/octet-stream'),
      });
    }
  }
  return { summary: readStr(result, 'summary', readStr(result, 'message', readStr(result, 'text', ''))), attachments };
};

export const readResultCardPayload = (card: UIMessagePartCrossDeviceCard): ResultCardPayload => {
  const attachments: CrossDeviceCardAttachment[] = [];
  const rawAtts: JsonValue | undefined = card.payload['attachments'];
  if (Array.isArray(rawAtts)) {
    for (let i: number = 0; i < rawAtts.length; i++) {
      const entry: JsonValue = rawAtts[i];
      if (!isObj(entry)) continue;
      const att: CrossDeviceCardAttachment = {
        name: readStr(entry, 'name', '附件'),
        mimeType: readStr(entry, 'mimeType', 'application/octet-stream'),
      };
      const relayId: string = readStr(entry, 'relayId', '').trim();
      if (relayId.length > 0) att.relayId = relayId;
      const localPath: string = readStr(entry, 'localPath', '').trim();
      if (localPath.length > 0) att.localPath = localPath;
      const url: string = readStr(entry, 'url', '').trim();
      if (url.length > 0) att.url = url;
      const size: number = readNum(entry, 'sizeBytes', -1);
      if (size >= 0) att.sizeBytes = size;
      attachments.push(att);
    }
  }
  return {
    targetLabel: readStr(card.payload, 'targetLabel', card.sourceDeviceName || '远端'),
    summary: readStr(card.payload, 'summary', ''),
    detailText: readStr(card.payload, 'detailText', ''),
    attachments,
  };
};

export const readFileCardPayload = (card: UIMessagePartCrossDeviceCard): FileCardPayload => ({
  name: readStr(card.payload, 'name', card.title || '文件'),
  mimeType: readStr(card.payload, 'mimeType', 'application/octet-stream'),
  sizeBytes: Math.max(0, readNum(card.payload, 'sizeBytes', 0)),
  relayId: readStr(card.payload, 'relayId', ''),
  localPath: readStr(card.payload, 'localPath', ''),
  direction: readStr(card.payload, 'direction', 'in'),
});

export const readApprovalCardPayload = (card: UIMessagePartCrossDeviceCard): ApprovalCardPayload => {
  const options: string[] = [];
  const rawOpts: JsonValue | undefined = card.payload['options'];
  if (Array.isArray(rawOpts)) {
    for (let i: number = 0; i < rawOpts.length; i++) {
      if (typeof rawOpts[i] === 'string') {
        const s: string = (rawOpts[i] as string).trim();
        if (s.length > 0) options.push(s);
      }
    }
  }
  return {
    requestId: readStr(card.payload, 'requestId', card.cardId),
    actionSummary: readStr(card.payload, 'actionSummary', card.title),
    riskLevel: readStr(card.payload, 'riskLevel', 'L2'),
    expiresAt: Math.max(0, readNum(card.payload, 'expiresAt', 0)),
    requiresLocalApproval: readBool(card.payload, 'requiresLocalApproval', false),
    highRisk: readBool(card.payload, 'highRisk', false),
    kind: readStr(card.payload, 'kind', 'tool_approval'),
    toolName: readStr(card.payload, 'toolName', ''),
    question: readStr(card.payload, 'question', ''),
    options,
    slot: readStr(card.payload, 'slot', 'cloud'),
    gatewayId: readStr(card.payload, 'gatewayId', ''),
    pairedDeviceId: readStr(card.payload, 'pairedDeviceId', ''),
  };
};

export const readHandoffCardPayload = (card: UIMessagePartCrossDeviceCard): HandoffCardPayload => {
  const dirRaw: string = readStr(card.payload, 'direction', 'in');
  const continuity: JsonValue | undefined = card.payload['continuity'];
  const localAttachments: CrossDeviceCardAttachment[] = [];
  const rawAtts: JsonValue | undefined = card.payload['localAttachments'];
  if (Array.isArray(rawAtts)) {
    for (let i: number = 0; i < rawAtts.length; i++) {
      const entry: JsonValue = rawAtts[i];
      if (!isObj(entry)) continue;
      const att: CrossDeviceCardAttachment = {
        name: readStr(entry, 'name', '附件'),
        mimeType: readStr(entry, 'mimeType', 'application/octet-stream'),
      };
      const relayId: string = readStr(entry, 'relayId', '').trim();
      if (relayId.length > 0) att.relayId = relayId;
      const localPath: string = readStr(entry, 'localPath', '').trim();
      if (localPath.length > 0) att.localPath = localPath;
      const url: string = readStr(entry, 'url', '').trim();
      if (url.length > 0) att.url = url;
      const size: number = readNum(entry, 'sizeBytes', -1);
      if (size >= 0) att.sizeBytes = size;
      localAttachments.push(att);
    }
  }
  return {
    handoffId: readStr(card.payload, 'handoffId', card.cardId),
    direction: dirRaw === 'out' ? 'out' : 'in',
    summary: readStr(card.payload, 'summary', ''),
    messageCount: Math.max(0, readNum(card.payload, 'messageCount', 0)),
    sourceConversationId: readStr(card.payload, 'sourceConversationId', ''),
    title: readStr(card.payload, 'title', card.title),
    pendingTask: readStr(card.payload, 'pendingTask', ''),
    targetDeviceName: readStr(card.payload, 'targetDeviceName', ''),
    slot: readStr(card.payload, 'slot', 'cloud'),
    gatewayId: readStr(card.payload, 'gatewayId', ''),
    pairedDeviceId: readStr(card.payload, 'pairedDeviceId', ''),
    messagesJson: readStr(card.payload, 'messagesJson', ''),
    continuity: isObj(continuity) ? continuity : undefined,
    localAttachments,
    expiresAt: readNum(card.payload, 'expiresAt', card.createdAt + 15 * 60 * 1000),
  };
};

export const updateCrossDeviceCardStatus = (
  card: UIMessagePartCrossDeviceCard,
  status: CrossDeviceCardStatus,
  payloadPatch?: JsonObject,
): UIMessagePartCrossDeviceCard => {
  const nextPayload: JsonObject = {};
  const existingKeys: string[] = Object.keys(card.payload);
  for (let i: number = 0; i < existingKeys.length; i++) {
    const k: string = existingKeys[i];
    nextPayload[k] = card.payload[k];
  }
  if (payloadPatch !== undefined) {
    const patchKeys: string[] = Object.keys(payloadPatch);
    for (let i: number = 0; i < patchKeys.length; i++) {
      const k: string = patchKeys[i];
      nextPayload[k] = payloadPatch[k];
    }
  }
  return {
    type: 'crossDeviceCard',
    kind: card.kind,
    cardId: card.cardId,
    sourceDeviceId: card.sourceDeviceId,
    sourceDeviceName: card.sourceDeviceName,
    title: card.title,
    status,
    createdAt: card.createdAt,
    payload: nextPayload,
    metadata: card.metadata,
  };
};

// ── Model-readable projection (让本机 Agent 重启后也能读懂持久化卡片) ──

export const formatCrossDeviceCardForModel = (card: UIMessagePartCrossDeviceCard): string => {
  if (card.kind === 'result') {
    const p: ResultCardPayload = readResultCardPayload(card);
    const lines: string[] = [`[跨设备执行结果 · ${p.targetLabel} · ${card.title} · 状态:${card.status}]`];
    if (p.summary.length > 0) lines.push(`摘要：${p.summary}`);
    if (p.detailText.length > 0 && p.detailText !== p.summary) {
      lines.push(`详情：${p.detailText}`);
    }
    if (p.attachments.length > 0) {
      const names: string[] = p.attachments.map((a: CrossDeviceCardAttachment): string => `${a.name} (${a.mimeType})`);
      lines.push(`附件：${names.join('、')}`);
    }
    return lines.join('\n');
  }
  if (card.kind === 'screen') {
    const p: ScreenCardPayload = readScreenCardPayload(card);
    const target: string = p.targetDeviceName || card.sourceDeviceName || '远端设备';
    if (p.videoRef.length > 0) {
      const secPart: string = p.durationMs > 0 ? ` · ${Math.max(1, Math.round(p.durationMs / 1000))}秒` : '';
      return `[跨设备屏幕录制 · ${target} · 状态:${card.status}${secPart} · 视频:${p.videoRef}]`;
    }
    const visualRef: string = p.imageRef.length > 0 ? p.imageRef : p.posterRef;
    return visualRef.length > 0
      ? `[跨设备屏幕画面 · ${target} · 状态:${card.status} · 图片:${visualRef}]`
      : `[跨设备屏幕画面 · ${target} · 状态:${card.status}]`;
  }
  if (card.kind === 'orchestration') {
    const p: OrchestrationCardPayload = readOrchestrationCardPayload(card);
    const lines: string[] = [`[跨设备编排 · ${card.title} · 状态:${card.status} · 共${p.steps.length}步]`];
    for (let i: number = 0; i < p.steps.length; i++) {
      const s: OrchestrationStep = p.steps[i];
      const summaryPart: string = s.outputSummary !== null ? ` · ${s.outputSummary}` : '';
      lines.push(`${i + 1}. [${s.status}] ${s.title} (${s.targetDeviceName}/${s.tool})${summaryPart}`);
    }
    if (p.finalResult !== null && p.finalResult.summary.length > 0) {
      lines.push(`最终结果：${p.finalResult.summary}`);
    }
    return lines.join('\n');
  }
  if (card.kind === 'file') {
    const p: FileCardPayload = readFileCardPayload(card);
    const refPart: string = p.localPath.length > 0
      ? `本地路径:${p.localPath}`
      : (p.relayId.length > 0 ? `中转ID:${p.relayId}` : '');
    return `[跨设备文件 · ${p.name} (${p.mimeType}, ${p.sizeBytes} bytes) · 来源:${card.sourceDeviceName || '其他设备'} · ${refPart}]`;
  }
  if (card.kind === 'approval') {
    const p: ApprovalCardPayload = readApprovalCardPayload(card);
    return `[跨设备审批 · 来源:${card.sourceDeviceName || '远端'} · ${p.actionSummary} · 风险:${p.riskLevel} · 状态:${card.status}]`;
  }
  const h: HandoffCardPayload = readHandoffCardPayload(card);
  const dirLabel: string = h.direction === 'out' ? '已接力发出' : `来自 ${card.sourceDeviceName || '其他设备'} 的接力`;
  return `[跨设备对话接力 · ${dirLabel} · ${card.title} · 共${h.messageCount}条 · 摘要:${h.summary}]`;
};

export const formatCrossDeviceCardAttribution = (
  agentDisplayName: string,
  modelId: string | null,
): string => {
  const base: string = agentDisplayName.trim().length > 0 ? agentDisplayName.trim() : 'Amber';
  if (modelId === 'mac-gateway') return `${base}·Mac`;
  if (modelId === 'cloud-gateway') return `${base}·云端`;
  return base;
};

export const crossDeviceResultMessageParts = (card: UIMessagePartCrossDeviceCard): UIMessagePart[] => {
  const parts: UIMessagePart[] = [card];
  if (card.kind !== 'result') return parts;
  for (const attachment of readResultCardPayload(card).attachments) {
    if (attachment.mimeType.startsWith('image/') && attachment.url) {
      parts.push({ type: 'image', url: attachment.url, metadata: { crossDeviceResultAttachment: true } });
    }
  }
  return parts;
};

// ── Conversation persistence helpers (按 cardId 幂等写入/更新，不重复落盘) ──

export const findCrossDeviceCardInConversation = (
  conversation: Conversation,
  cardId: string,
): UIMessagePartCrossDeviceCard | null => {
  const cleanId: string = cardId.trim();
  if (cleanId.length === 0) return null;
  for (let i: number = 0; i < conversation.messageNodes.length; i++) {
    const node: MessageNode = conversation.messageNodes[i];
    for (let j: number = 0; j < node.messages.length; j++) {
      const msg: UIMessage = node.messages[j];
      for (let k: number = 0; k < msg.parts.length; k++) {
        const part: UIMessagePart = msg.parts[k];
        if (part.type === 'crossDeviceCard' && part.cardId === cleanId) {
          return part;
        }
        if (part.type === 'tool') {
          for (let m: number = 0; m < part.output.length; m++) {
            const outPart: UIMessagePart = part.output[m];
            if (outPart.type === 'crossDeviceCard' && outPart.cardId === cleanId) {
              return outPart;
            }
          }
        }
      }
    }
  }
  return null;
};

export interface UpsertCrossDeviceCardOptions {
  modelId?: string | null;
  extraParts?: UIMessagePart[];
}

export const upsertCrossDeviceCardInConversation = (
  conversation: Conversation,
  card: UIMessagePartCrossDeviceCard,
  opts?: UpsertCrossDeviceCardOptions,
): Conversation => {
  const nodes: MessageNode[] = conversation.messageNodes.slice();
  for (let i: number = 0; i < nodes.length; i++) {
    const node: MessageNode = nodes[i];
    for (let j: number = 0; j < node.messages.length; j++) {
      const msg: UIMessage = node.messages[j];
      let replaced: boolean = false;
      let nextParts: UIMessagePart[] = msg.parts.map((part: UIMessagePart): UIMessagePart => {
        if (part.type === 'crossDeviceCard' && part.cardId === card.cardId) {
          replaced = true;
          return card;
        }
        if (part.type === 'tool') {
          let toolReplaced: boolean = false;
          const nextOut: UIMessagePart[] = part.output.map((outPart: UIMessagePart): UIMessagePart => {
            if (outPart.type === 'crossDeviceCard' && outPart.cardId === card.cardId) {
              toolReplaced = true;
              return card;
            }
            return outPart;
          });
          if (toolReplaced) {
            replaced = true;
            return {
              type: 'tool',
              toolCallId: part.toolCallId,
              toolName: part.toolName,
              input: part.input,
              output: card.kind === 'result'
                ? nextOut.filter((part: UIMessagePart): boolean =>
                  part.type !== 'image' || part.metadata?.['crossDeviceResultAttachment'] !== true)
                  .concat(crossDeviceResultMessageParts(card).slice(1))
                : nextOut,
              approvalState: part.approvalState,
              metadata: part.metadata,
            };
          }
        }
        return part;
      });
      if (replaced) {
        if (card.kind === 'result' && msg.parts.some((part: UIMessagePart): boolean =>
          part.type === 'crossDeviceCard' && part.cardId === card.cardId)) {
          nextParts = nextParts.filter((part: UIMessagePart): boolean =>
            part.type !== 'image' || part.metadata?.['crossDeviceResultAttachment'] !== true)
            .concat(crossDeviceResultMessageParts(card).slice(1));
        }
        const nextMsg: UIMessage = makeUIMessage(msg.role, nextParts, {
          id: msg.id,
          createdAt: msg.createdAt,
          finishedAt: msg.finishedAt,
          modelId: msg.modelId,
          usage: msg.usage,
          annotations: msg.annotations,
          translation: msg.translation,
          originRef: msg.originRef,
          replyTo: msg.replyTo,
          reactions: msg.reactions,
        });
        const nextMsgs: UIMessage[] = node.messages.slice();
        nextMsgs[j] = nextMsg;
        nodes[i] = makeMessageNode(nextMsgs, node.selectIndex, node.id);
        return patchConversation(conversation, { messageNodes: nodes });
      }
    }
  }

  const parts: UIMessagePart[] = opts?.extraParts !== undefined
    ? crossDeviceResultMessageParts(card).concat(opts.extraParts)
    : crossDeviceResultMessageParts(card);
  const createdAtIso: string = card.createdAt > 0
    ? new Date(card.createdAt).toISOString()
    : nowIso();
  const created: UIMessage = makeUIMessage('assistant', parts, {
    id: `xdev-card-${card.cardId}`,
    createdAt: createdAtIso,
    finishedAt: createdAtIso,
    modelId: opts?.modelId ?? null,
  });
  nodes.push(toMessageNode(created));
  return patchConversation(conversation, { messageNodes: nodes });
};

const isProtectedCrossDeviceMessage = (message: UIMessage): boolean => {
  if (message.id.startsWith('xdev-in-') || message.id.startsWith('xdev-return-') || message.id.startsWith('xdev-call-')
    || message.id.startsWith('xdev-delegate-')) {
    return true;
  }
  return (message.id.startsWith('xdev-card-') || message.originRef !== undefined)
    && message.parts.some((part: UIMessagePart): boolean => part.type === 'crossDeviceCard');
};

/** Inbox and remote-result nodes written during generation must survive its older message snapshot. */
export const preserveCrossDeviceCardWrites = (
  target: Conversation,
  latest: Conversation | null,
  branchBase: Conversation | null,
): Conversation => {
  if (latest === null) return target;
  const baselineIds: Set<string> = new Set<string>(branchBase?.messageNodes.map((node: MessageNode): string => node.id) ?? []);
  const incoming: Map<string, MessageNode> = new Map<string, MessageNode>();
  for (const node of latest.messageNodes) {
    if (node.messages.length !== 1) continue;
    const message: UIMessage = node.messages[0];
    if (isProtectedCrossDeviceMessage(message)) {
      incoming.set(node.id, node);
    }
  }
  if (incoming.size === 0) return target;
  const nodes: MessageNode[] = target.messageNodes.map((node: MessageNode): MessageNode => {
    const saved: MessageNode | undefined = incoming.get(node.id);
    incoming.delete(node.id);
    return saved ?? node;
  });
  for (const node of incoming.values()) {
    if (!baselineIds.has(node.id)) nodes.push(node);
  }
  return patchConversation(target, { messageNodes: nodes });
};

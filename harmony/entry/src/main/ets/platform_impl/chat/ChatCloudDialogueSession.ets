import type {
  Conversation, MessageNode, UIMessage, UIMessagePart, KeyValueStore, JsonObject,
  MacDecisionTrustContext, CloudDialogueCardModel, CloudConfigViewDto, CloudExecutionTarget,
  MessageOriginRef, MessageReplyTo, MessageReactions, MessageReactionActor,
  CloudDialogueFeatureSupport, CloudDialogueReplyRefInput, CloudDialogueReactionResult,
  ComposerReplyDraft, FoldedReactionEntry, CloudProactiveCardItem,
} from '@amber/chat-domain';
import { deriveNoteTitleFromBody } from '@amber/chat-domain';
import {
  makeUIMessage, makeMessageNode, toMessageNode,
  patchConversation, newId, nowIso,
  isUpfrontCloudAcknowledgement,
  CLOUD_LOCAL_APPROVAL_NOTICE,
  DEFAULT_CLOUD_ORIGIN_LEDGER_ID,
  LOCAL_ORIGIN_LEDGER_ID,
  PROACTIVE_REACTION_WITHDRAW_NOTICE,
  isKnownCloudDialogueEventKind, isRemoteApprovalForbidden,
  isStopTooLate, isOutcomeUnknown,
  normalizeCloudDialogueReceipt,
  extractCloudDialogueCard, lockCloudDialogueCardForLocalApproval,
  updateCloudDialogueCardStatus, buildCloudDialogueCardMetadata, readCloudDialogueCardFromMetadata,
  buildProactiveSignalMetadata,
  isMacExecutorKind, sortCloudDialogueEventsAscending,
  canonicalAnchorKey, sameOriginRef,
  validateReplyDraftForExecutionTarget,
  extractProactiveSignalIdFromMessage, resolveProactiveFeedbackActionForEmoji,
  foldReactionEvent, projectFoldedReactionsForTarget, mergeReactionsWithFolded,
  applyReactionToUIMessage,
} from '@amber/chat-domain';
import {
  MacGatewayClient, MacGatewayError, describeMacGatewayError, sameApprovalPairing,
  CLOUD_DIALOGUE_ENABLED_KEY, CLOUD_DIALOGUE_STATE_KEY,
  isValidCloudRequestId, validateCloudDialogueText,
  type CloudDialogueClientLike,
  type MacGatewayConnection, type CloudDialogueInputState,
  type CloudDialogueReceipt, type CloudDialogueEvent, type CloudDialogueEventsPage,
} from '../MacGatewayClient.ets';
import type {
  ConversationTaskRunner, LocalTaskRecord, LocalTaskInputRecord,
} from '../ConversationTaskRunner.ets';

export type { CloudDialogueClientLike } from '../MacGatewayClient.ets';

const CONNECTION_KEY: string = 'mac_gateway_connection_v1';
const POLL_INTERVAL_MS: number = 1000;
const MAX_SEEN_EVENT_IDS: number = 500;
const MAX_STORED_INPUTS: number = 60;
const MAX_STORED_TASKS: number = 30;
const MAX_STORED_CARDS: number = 24;
const MAX_STORED_PROACTIVE_CARDS: number = 120;
const MAX_SINGLE_LINE_CHARS: number = 140;

export interface CloudDialogueInputRecord {
  requestId: string;
  eventId: string;
  originLedgerId?: string;
  kind: 'message' | 'followup' | 'stop';
  text: string;
  topicId: string;
  workItemId: string;
  state: CloudDialogueInputState;
  messageId: string;
  conversationId?: string;
  causedByInputId?: string;
  causedByRequestId?: string;
  updatedAt: number;
}

export interface CloudDialogueTaskRecord {
  workItemId: string;
  topicId: string;
  title: string;
  status: 'queued' | 'running' | 'completed' | 'blocked' | 'failed' | 'cancelled' | 'interrupted' | 'unknown';
  progressText: string;
  stopRequested: boolean;
  resultText: string;
  conversationId?: string;
  parentRunId?: string;
  executorKind?: string;
  executorId?: string;
  epoch?: number;
  outcomeUnknown?: boolean;
  stopTooLate?: boolean;
  retryRequestId?: string;
  updatedAt: number;
}

export interface CloudDialoguePendingRetry {
  kind: 'message' | 'followup' | 'stop';
  workItemId: string;
  text: string;
  requestId: string;
  conversationId: string;
  replyKey?: string;
}

export interface SetMessageReactionOutcome {
  ok: boolean;
  notice?: string;
  conflict?: boolean;
}

interface ExplicitFollowupTarget {
  workItemId: string;
  text: string;
}

interface DialogueCursor {
  conversationId: string;
  cursor: number;
  supportsReactions: boolean;
  replayAfter?: number;
  replayUntil?: number;
}

interface DialogueCheckpoint extends DialogueCursor {
  seenEventIds: string[];
}

const cloudBubbleId = (kind: string, ledgerId: string, eventId: string): string =>
  ledgerId === DEFAULT_CLOUD_ORIGIN_LEDGER_ID
    ? `cloud-${kind}-${eventId}`
    : `cloud-ledger-${kind}-${JSON.stringify([ledgerId, eventId])}`;

interface PersistedCloudDialogueSlice {
  scopeKey: string;
  boundConversationId: string;
  cursor: number;
  conversationCursors?: DialogueCursor[];
  seenEventIds: string[];
  inputs: CloudDialogueInputRecord[];
  tasks: CloudDialogueTaskRecord[];
  smartCards?: CloudDialogueCardModel[];
  proactiveCards?: CloudProactiveCardItem[];
  foldedReactions?: FoldedReactionEntry[];
}

export interface ChatCloudDialoguePorts {
  kvStore: KeyValueStore;
  currentConversation: () => Conversation | null;
  mutateConversation: (
    conversationId: string,
    update: (latest: Conversation) => Conversation | null,
  ) => Promise<Conversation | null>;
  error: (message: string) => void;
  autoScrollEnabled: () => boolean;
  jumpToBottom: () => void;
  clientFactory?: (connection: MacGatewayConnection) => CloudDialogueClientLike;
  taskRunner?: () => ConversationTaskRunner | null;
  onLocalTasksChanged?: () => void;
  onDialogueConnected?: (connection: MacGatewayConnection) => void;
  beforeCloudMessage?: () => Promise<void>;
  onSoulRevision?: (soulRevision: number, connection: MacGatewayConnection) => void;
  onMemoryRev?: (memoryRev: number, connection: MacGatewayConnection) => void;
  onCloudSuggestionEligible?: (events: CloudDialogueEvent[], replyId: string, conversationId: string) => void;
  onRequestRevision?: (prompt: string, card: CloudDialogueCardModel) => void;
  isSpecialistBotConversation?: (conversationId: string) => boolean;
  mainConversationId?: () => string;
}

export const formatCloudInputStateBadge = (
  kind: 'message' | 'followup' | 'stop',
  state: CloudDialogueInputState,
  workItemId: string = '',
  isLocal: boolean = false,
): string => {
  const prefix: string = kind === 'followup'
    ? (workItemId.length > 0 ? `补充说明(${shortWorkItemId(workItemId)})` : '补充说明')
    : (kind === 'stop' ? '停止请求' : (isLocal ? '本地提问' : '云端消息'));
  if (state === 'received') return `${prefix} · 已接收待消费 [received]`;
  if (state === 'consumed') return `${prefix} · 已消费 [consumed]`;
  return `${prefix} · 已取消未执行 [cancelled]`;
};

export const sanitizeSingleLineProgress = (raw: string): string => {
  const collapsed: string = raw.replace(/[\r\n\t]+/g, ' ').replace(/\s+/g, ' ').trim();
  if (collapsed.length <= MAX_SINGLE_LINE_CHARS) return collapsed;
  return `${collapsed.substring(0, MAX_SINGLE_LINE_CHARS - 1)}…`;
};

export const shortWorkItemId = (workItemId: string): string => {
  const trimmed: string = workItemId.trim();
  if (trimmed.length <= 14) return trimmed;
  return trimmed.substring(0, 14);
};

const formatUserCloudMessageText = (
  kind: 'message' | 'followup',
  text: string,
  state: CloudDialogueInputState,
  workItemId: string,
): string => {
  if (kind === 'followup') {
    const targetLabel: string = workItemId.length > 0 ? ` · 任务 ${shortWorkItemId(workItemId)}` : '';
    return `[补充说明${targetLabel}]\n${text}\n\n— ${formatCloudInputStateBadge('followup', state, workItemId)}`;
  }
  return `${text}\n\n— ${formatCloudInputStateBadge('message', state, workItemId)}`;
};

@Observed
export class ChatCloudDialogueSession {
  enabled: boolean = false;
  paired: boolean = false;
  gatewayName: string = '';
  submitting: boolean = false;
  switchingMode: boolean = false;
  cursor: number = 0;
  boundConversationId: string = '';
  followupTargetWorkItemId: string = '';
  get activeProgressText(): string {
    const active = this.runningTasks();
    return active.reduce((latest: CloudDialogueTaskRecord | undefined, task: CloudDialogueTaskRecord) =>
      latest === undefined || task.updatedAt >= latest.updatedAt ? task : latest, undefined)?.progressText ?? '';
  }
  tasks: CloudDialogueTaskRecord[] = [];
  inputs: CloudDialogueInputRecord[] = [];
  smartCards: CloudDialogueCardModel[] = [];
  proactiveCards: CloudProactiveCardItem[] = [];
  cloudConfig: CloudConfigViewDto | null = null;
  cloudConfigLoading: boolean = false;
  cloudConfigUnsupported: boolean = false;
  cloudConfigError: string = '';
  cloudModelMenuOpen: boolean = false;
  supportedFeatures: CloudDialogueFeatureSupport = {
    negotiated: false,
    replyRef: false,
    reaction: false,
    raw: [],
  };
  foldedReactions: FoldedReactionEntry[] = [];
  animatedReactionMessageIds: string[] = [];
  uiTick: number = 0;

  private ports: ChatCloudDialoguePorts | null = null;
  private connection: MacGatewayConnection | null = null;
  private seenEventIds: string[] = [];
  private conversationCursors: DialogueCursor[] = [];
  private persistTail: Promise<void> = Promise.resolve();
  private liveReactionConversation: string = '';
  private liveReactionAnimationArmed: boolean = false;
  private recentEvents: CloudDialogueEvent[] = [];
  private retryingTasks: Set<string> = new Set<string>();
  private pendingRetry: CloudDialoguePendingRetry | null = null;
  private pollTimer: number = -1;
  private pollInFlight: boolean = false;
  private pageAlive: boolean = false;
  private pageVisible: boolean = false;
  private unsubLocalRunner: (() => void) | null = null;

  start(ports: ChatCloudDialoguePorts): void {
    this.ports = ports;
    this.pageAlive = true;
    this.pageVisible = true;
    this.attachLocalRunner();
    this.refreshConfigAndStart();
  }

  show(): void {
    this.pageVisible = true;
    this.attachLocalRunner();
    this.refreshConfigAndStart();
  }

  hide(): void {
    this.pageVisible = false;
    this.liveReactionAnimationArmed = false;
    this.stopPolling();
  }

  dispose(): void {
    this.pageVisible = false;
    this.pageAlive = false;
    this.stopPolling();
    if (this.unsubLocalRunner !== null) {
      this.unsubLocalRunner();
      this.unsubLocalRunner = null;
    }
  }

  private localRunner(): ConversationTaskRunner | null {
    return this.ports !== null && this.ports.taskRunner !== undefined ? this.ports.taskRunner() : null;
  }

  private attachLocalRunner(): void {
    if (this.unsubLocalRunner !== null) return;
    const runner: ConversationTaskRunner | null = this.localRunner();
    if (runner === null) return;
    runner.ensureHydrated().catch((): void => {});
    this.unsubLocalRunner = runner.subscribe((): void => {
      if (this.pageAlive) {
        this.uiTick++;
        this.ports?.onLocalTasksChanged?.();
      }
    });
  }

  isCurrentConversationSpecialistBot(): boolean {
    if (this.ports === null || this.ports.isSpecialistBotConversation === undefined) return false;
    const convId: string = this.ports.currentConversation()?.id ?? '';
    return convId.length > 0 && this.ports.isSpecialistBotConversation(convId);
  }

  isActiveMode(): boolean {
    if (this.isCurrentConversationSpecialistBot()) return false;
    return this.enabled && this.paired && this.connection !== null;
  }

  supportsCloudReplyRef(): boolean {
    return this.supportedFeatures.replyRef;
  }

  supportsCloudReaction(): boolean {
    return this.supportedFeatures.reaction;
  }

  canQuoteMessageInCurrentMode(message: UIMessage): boolean {
    if (!this.isActiveMode()) return true;
    if (!this.supportsCloudReplyRef()) return false;
    return message.originRef !== undefined && message.originRef.originLedgerId !== LOCAL_ORIGIN_LEDGER_ID;
  }

  canReactToMessageInCurrentMode(message: UIMessage): boolean {
    if (message.role !== 'user' && message.role !== 'assistant') return false;
    if (message.role === 'user' && !message.reactions?.user?.emoji) return false;
    const cloudTarget: boolean = message.originRef !== undefined && message.originRef.originLedgerId !== LOCAL_ORIGIN_LEDGER_ID;
    if (!this.isActiveMode()) return !cloudTarget;
    return this.supportsCloudReaction() && cloudTarget;
  }

  isReactionNewlyAnimated(messageId: string): boolean {
    return this.animatedReactionMessageIds.indexOf(messageId) >= 0;
  }

  clearAnimatedReaction(messageId: string): void {
    const idx: number = this.animatedReactionMessageIds.indexOf(messageId);
    if (idx >= 0) {
      const next: string[] = this.animatedReactionMessageIds.slice();
      next.splice(idx, 1);
      this.animatedReactionMessageIds = next;
    }
  }

  private absorbSupportedFeatures(features: CloudDialogueFeatureSupport | undefined): void {
    if (features === undefined) return;
    if (features.negotiated !== this.supportedFeatures.negotiated
      || features.replyRef !== this.supportedFeatures.replyRef
      || features.reaction !== this.supportedFeatures.reaction
      || features.raw.join(',') !== this.supportedFeatures.raw.join(',')) {
      this.supportedFeatures = {
        negotiated: features.negotiated,
        replyRef: features.replyRef,
        reaction: features.reaction,
        raw: features.raw.slice(),
      };
      this.uiTick++;
    }
  }

  currentConnection(): MacGatewayConnection | null {
    return this.connection;
  }

  activeExecutionTarget(): CloudExecutionTarget {
    if (!this.isActiveMode()) return 'local';
    const target: CloudDialogueTaskRecord | null = this.followupTargetTask();
    if (target !== null && isMacExecutorKind(target.executorKind)) return 'mac';
    return 'cloud';
  }

  openCloudModelMenu(): void {
    if (!this.isActiveMode()) return;
    this.cloudModelMenuOpen = true;
    this.uiTick++;
    this.refreshCloudConfiguration(false).catch((): void => {});
  }

  closeCloudModelMenu(): void {
    if (this.cloudModelMenuOpen) {
      this.cloudModelMenuOpen = false;
      this.uiTick++;
    }
  }

  async refreshCloudConfiguration(force: boolean = false): Promise<void> {
    const conn: MacGatewayConnection | null = this.connection;
    if (!this.paired || conn === null) return;
    if (!force && (this.cloudConfig !== null || this.cloudConfigLoading || this.cloudConfigUnsupported)) return;
    const cli: CloudDialogueClientLike = this.client();
    if (cli.fetchCloudConfiguration === undefined) return;
    this.cloudConfigLoading = true;
    this.cloudConfigError = '';
    this.uiTick++;
    try {
      const view: CloudConfigViewDto = await cli.fetchCloudConfiguration();
      if (this.connection !== conn) return;
      this.cloudConfig = view;
      this.cloudConfigUnsupported = false;
      this.cloudConfigError = '';
    } catch (e) {
      if (this.connection !== conn) return;
      const err: Error = e as Error;
      if (err instanceof MacGatewayError && err.statusCode === 404) {
        this.cloudConfig = null;
        this.cloudConfigUnsupported = true;
        this.cloudConfigError = '';
      } else {
        this.cloudConfigError = describeMacGatewayError(err);
      }
    } finally {
      if (this.connection === conn) {
        this.cloudConfigLoading = false;
        this.uiTick++;
      }
    }
  }

  isLocalAsyncReady(): boolean {
    return !this.isActiveMode() && this.localRunner() !== null;
  }

  isStripVisible(): boolean {
    if (this.isActiveMode()) return true;
    if (!this.isLocalAsyncReady()) return false;
    return this.runningTasks().length > 0 || this.recentInputs().length > 0;
  }

  modeHeaderLabel(): string {
    if (this.isActiveMode()) return `云主对话 · ${this.gatewayName}`;
    const runner: ConversationTaskRunner | null = this.localRunner();
    const convId: string = this.ports?.currentConversation()?.id ?? '';
    if (runner === null || convId.length === 0) return '本地异步执行';
    const active: LocalTaskRecord[] = runner.activeAndQueuedTasksForConversation(convId);
    const runningCount: number = active.filter((t: LocalTaskRecord): boolean => t.status === 'running').length;
    const queuedCount: number = active.filter((t: LocalTaskRecord): boolean => t.status === 'queued').length;
    if (runningCount > 0 && queuedCount > 0) return `本地异步执行 · 运行 ${runningCount} · 排队 ${queuedCount}`;
    if (runningCount > 0) return `本地异步执行 · 运行 ${runningCount}`;
    if (queuedCount > 0) return `本地异步执行 · 排队 ${queuedCount}`;
    return '本地异步执行';
  }

  runningTasks(): CloudDialogueTaskRecord[] {
    if (this.isActiveMode()) {
      return this.tasks.filter(
        (t: CloudDialogueTaskRecord): boolean => (t.status === 'running' || t.status === 'unknown')
          && this.conversationIdForTask(t.workItemId, t.topicId) === this.resolveStableConversationId(),
      );
    }
    const runner: ConversationTaskRunner | null = this.localRunner();
    const convId: string = this.ports?.currentConversation()?.id ?? '';
    if (runner === null || convId.length === 0) return [];
    return runner.activeAndQueuedTasksForConversation(convId).map((t: LocalTaskRecord): CloudDialogueTaskRecord => ({
      workItemId: t.taskId,
      topicId: t.conversationId,
      title: t.title,
      status: t.status,
      progressText: t.progressText,
      stopRequested: t.stopRequested,
      resultText: t.resultText,
      updatedAt: t.updatedAt,
    }));
  }

  unknownTasks(): CloudDialogueTaskRecord[] {
    if (!this.isActiveMode()) return [];
    return this.runningTasks().filter(
      (t: CloudDialogueTaskRecord): boolean => t.status === 'unknown',
    );
  }

  pendingApprovalCards(): CloudDialogueCardModel[] {
    const owner = this.resolveStableConversationId();
    return this.smartCards.filter(
      (c: CloudDialogueCardModel): boolean => c.conversationId === owner && c.cardKind === 'approval' && c.status === 'pending',
    );
  }

  findSmartCard(target: string | CloudDialogueCardModel): CloudDialogueCardModel | null {
    if (typeof target !== 'string') {
      return this.smartCards.find((c: CloudDialogueCardModel): boolean => this.sameCard(c, target)) ?? null;
    }
    const matches = this.smartCards.filter((c: CloudDialogueCardModel): boolean => c.cardId === target);
    return matches.length === 1 ? matches[0] : null;
  }

  private sameCard(a: CloudDialogueCardModel, b: CloudDialogueCardModel): boolean {
    return a.cardId === b.cardId && a.conversationId === b.conversationId && a.workItemId === b.workItemId
      && a.sessionKey === b.sessionKey;
  }

  private resolveStableConversationId(preferred: string = ''): string {
    const cleanPreferred: string = preferred.trim();
    if (cleanPreferred.length > 0) return cleanPreferred;
    if (this.isCurrentConversationSpecialistBot()) {
      return this.ports?.mainConversationId?.() || this.boundConversationId.trim();
    }
    const currentId: string = this.ports?.currentConversation()?.id?.trim() ?? '';
    if (currentId.length > 0) return currentId;
    return this.boundConversationId.trim();
  }

  recentInputs(): CloudDialogueInputRecord[] {
    if (this.isActiveMode()) {
      const owner = this.resolveStableConversationId();
      return this.inputs.filter((input: CloudDialogueInputRecord): boolean =>
        (input.conversationId ?? this.boundConversationId) === owner).slice(-4);
    }
    const runner: ConversationTaskRunner | null = this.localRunner();
    const convId: string = this.ports?.currentConversation()?.id ?? '';
    if (runner === null || convId.length === 0) return [];
    const list: LocalTaskInputRecord[] = runner.inputsForConversation(convId);
    return list.slice(Math.max(0, list.length - 4)).map((i: LocalTaskInputRecord): CloudDialogueInputRecord => ({
      requestId: i.requestId,
      eventId: i.requestId,
      kind: i.kind,
      text: i.text,
      topicId: i.conversationId,
      workItemId: i.taskId,
      state: i.state,
      messageId: i.messageId,
      updatedAt: i.updatedAt,
    }));
  }

  followupTargetTask(): CloudDialogueTaskRecord | null {
    if (this.followupTargetWorkItemId.length === 0) return null;
    const found: CloudDialogueTaskRecord | undefined = this.runningTasks().find(
      (t: CloudDialogueTaskRecord): boolean =>
        t.workItemId === this.followupTargetWorkItemId
        && (t.status === 'running' || t.status === 'queued' || t.status === 'unknown'),
    );
    return found ?? null;
  }

  toggleFollowupTarget(workItemId: string): void {
    if (this.followupTargetWorkItemId === workItemId) {
      this.followupTargetWorkItemId = '';
    } else {
      this.followupTargetWorkItemId = workItemId;
    }
    this.uiTick++;
  }

  clearFollowupTarget(): void {
    if (this.followupTargetWorkItemId.length > 0) {
      this.followupTargetWorkItemId = '';
      this.uiTick++;
    }
  }

  async setCloudModeEnabled(enabled: boolean): Promise<void> {
    if (this.ports === null || this.switchingMode) return;
    if (enabled && !this.paired) return;
    this.switchingMode = true;
    this.clearFollowupTarget();
    try {
      await this.ports.kvStore.put(CLOUD_DIALOGUE_ENABLED_KEY, enabled ? 'true' : 'false');
      await this.refreshConfigAndStart();
    } catch (error) {
      this.ports.error((error as Error).message);
    } finally {
      this.switchingMode = false;
    }
  }

  async refreshConfigAndStart(): Promise<void> {
    if (this.ports === null) return;
    try {
      const rawConn: string | null = await this.ports.kvStore.get(CONNECTION_KEY);
      const rawEnabled: string | null = await this.ports.kvStore.get(CLOUD_DIALOGUE_ENABLED_KEY);
      let parsedConn: MacGatewayConnection | null = null;
      if (rawConn !== null && rawConn.length > 0) {
        try {
          parsedConn = JSON.parse(rawConn) as MacGatewayConnection;
        } catch (_e) {
          parsedConn = null;
        }
      }
      const nextPaired: boolean = parsedConn !== null;
      const nextEnabled: boolean = nextPaired && rawEnabled === 'true';
      const prevScope: string = this.scopeKey(this.connection);
      const nextScope: string = this.scopeKey(parsedConn);
      this.connection = parsedConn;
      this.paired = nextPaired;
      this.gatewayName = parsedConn?.name ?? '';
      this.enabled = nextEnabled;
      if (parsedConn !== null && this.ports.onDialogueConnected !== undefined) {
        this.ports.onDialogueConnected(parsedConn);
      }
      if (nextScope.length === 0) {
        this.resetMemoryState();
      } else if (prevScope !== nextScope) {
        this.cloudConfig = null;
        this.cloudConfigUnsupported = false;
        this.cloudConfigError = '';
        await this.restorePersistedSlice(nextScope);
      }
      if (!nextEnabled) this.clearFollowupTarget();
      this.uiTick++;
      if (nextEnabled) {
        this.refreshCloudConfiguration(false).catch((): void => {});
      }
      if (this.shouldPollCloud()) {
        this.ensurePolling();
        await this.pollOnce();
      } else {
        this.stopPolling();
      }
    } catch (_e) {
      // 配置读取异常不阻塞页面
    }
  }

  private scopeKey(conn: MacGatewayConnection | null): string {
    if (conn === null) return '';
    return `${conn.gatewayId}:${conn.deviceId}`;
  }

  private async restorePersistedSlice(scopeKey: string): Promise<void> {
    if (this.ports === null || scopeKey.length === 0) return;
    const raw: string | null = await this.ports.kvStore.get(CLOUD_DIALOGUE_STATE_KEY);
    if (raw === null || raw.length === 0) {
      this.resetMemoryState();
      return;
    }
    try {
      const slice: PersistedCloudDialogueSlice = JSON.parse(raw) as PersistedCloudDialogueSlice;
      if (slice.scopeKey !== scopeKey) {
        this.resetMemoryState();
        return;
      }
      this.boundConversationId = typeof slice.boundConversationId === 'string' ? slice.boundConversationId : '';
      this.cursor = typeof slice.cursor === 'number' && slice.cursor >= 0 ? Math.floor(slice.cursor) : 0;
      this.conversationCursors = Array.isArray(slice.conversationCursors) ? slice.conversationCursors : [];
      this.seenEventIds = Array.isArray(slice.seenEventIds) ? slice.seenEventIds.slice(-MAX_SEEN_EVENT_IDS) : [];
      this.inputs = Array.isArray(slice.inputs) ? slice.inputs.slice(-MAX_STORED_INPUTS) : [];
      this.tasks = Array.isArray(slice.tasks) ? slice.tasks.slice(-MAX_STORED_TASKS) : [];
      this.smartCards = Array.isArray(slice.smartCards) ? slice.smartCards : [];
      this.proactiveCards = Array.isArray(slice.proactiveCards) ? slice.proactiveCards.slice(-MAX_STORED_PROACTIVE_CARDS) : [];
      this.foldedReactions = Array.isArray(slice.foldedReactions) ? slice.foldedReactions : [];
      this.supportedFeatures = { negotiated: false, replyRef: false, reaction: false, raw: [] };
      this.animatedReactionMessageIds = [];
      this.liveReactionAnimationArmed = false;
      this.uiTick++;
    } catch (_e) {
      this.resetMemoryState();
    }
  }

  private resetMemoryState(): void {
    this.boundConversationId = '';
    this.cursor = 0;
    this.seenEventIds = [];
    this.conversationCursors = [];
    this.pendingRetry = null;
    this.recentEvents = [];
    this.inputs = [];
    this.tasks = [];
    this.smartCards = [];
    this.proactiveCards = [];
    this.foldedReactions = [];
    this.animatedReactionMessageIds = [];
    this.liveReactionAnimationArmed = false;
    this.supportedFeatures = { negotiated: false, replyRef: false, reaction: false, raw: [] };
    this.followupTargetWorkItemId = '';
    this.cloudConfig = null;
    this.cloudConfigLoading = false;
    this.cloudConfigUnsupported = false;
    this.cloudConfigError = '';
    this.cloudModelMenuOpen = false;
    this.uiTick++;
  }

  private persistSlice(checkpoint?: DialogueCheckpoint): Promise<void> {
    const scope: string = this.scopeKey(this.connection);
    const write = this.persistTail.then(async (): Promise<void> => {
      if (scope === this.scopeKey(this.connection)) await this.writeSlice(checkpoint);
    });
    this.persistTail = write.catch((): void => {});
    return write;
  }

  private async writeSlice(checkpoint?: DialogueCheckpoint): Promise<void> {
    if (this.ports === null || this.connection === null) return;
    let cursors: DialogueCursor[] = this.conversationCursors;
    if (checkpoint !== undefined) {
      const position: DialogueCursor = { conversationId: checkpoint.conversationId, cursor: checkpoint.cursor,
        supportsReactions: checkpoint.supportsReactions, replayAfter: checkpoint.replayAfter, replayUntil: checkpoint.replayUntil };
      cursors = [...cursors.filter((item: DialogueCursor): boolean => item.conversationId !== position.conversationId), position];
    }
    const slice: PersistedCloudDialogueSlice = {
      scopeKey: this.scopeKey(this.connection),
      boundConversationId: this.boundConversationId,
      cursor: checkpoint?.cursor ?? this.cursor,
      conversationCursors: cursors,
      seenEventIds: checkpoint?.seenEventIds ?? this.seenEventIds,
      inputs: this.inputs.slice(-MAX_STORED_INPUTS),
      tasks: this.tasks.slice(-MAX_STORED_TASKS),
      smartCards: this.smartCards,
      proactiveCards: this.proactiveCards.slice(-MAX_STORED_PROACTIVE_CARDS),
      foldedReactions: this.foldedReactions,
    };
    await this.ports.kvStore.put(CLOUD_DIALOGUE_STATE_KEY, JSON.stringify(slice));
    if (checkpoint !== undefined && slice.scopeKey === this.scopeKey(this.connection)) {
      this.conversationCursors = cursors;
      this.cursor = checkpoint.cursor;
      this.seenEventIds = checkpoint.seenEventIds;
    }
  }

  private shouldPollCloud(): boolean {
    return this.paired && (this.enabled ||
      this.tasks.some((task: CloudDialogueTaskRecord): boolean =>
        task.status === 'running' || task.status === 'queued' || task.status === 'unknown') ||
      this.inputs.some((input: CloudDialogueInputRecord): boolean => input.state === 'received'
        || (input.kind === 'message' && input.state !== 'cancelled' && input.workItemId.length === 0
          && Date.now() - input.updatedAt < 15000)));
  }

  private ensurePolling(): void {
    if (!this.pageAlive || !this.pageVisible || !this.shouldPollCloud() || this.pollTimer >= 0) return;
    this.pollTimer = setInterval((): void => {
      this.pollOnce().catch((): void => {});
    }, POLL_INTERVAL_MS);
  }

  private stopPolling(): void {
    if (this.pollTimer >= 0) {
      clearInterval(this.pollTimer);
      this.pollTimer = -1;
    }
  }

  private client(): CloudDialogueClientLike {
    const conn: MacGatewayConnection | null = this.connection;
    if (conn === null) {
      throw new MacGatewayError('unreachable', '未配对 Mac Gateway');
    }
    if (this.ports !== null && this.ports.clientFactory !== undefined) {
      return this.ports.clientFactory(conn);
    }
    return MacGatewayClient.of(conn);
  }

  private resolveRequestId(
    kind: 'message' | 'followup' | 'stop',
    workItemId: string,
    text: string,
    conversationId: string,
    explicitId?: string,
    replyKey: string = '',
  ): string {
    if (explicitId !== undefined && explicitId.length > 0) return explicitId;
    const retry: CloudDialoguePendingRetry | null = this.pendingRetry;
    if (retry !== null
      && retry.kind === kind
      && retry.workItemId === workItemId
      && retry.text === text
      && retry.conversationId === conversationId
      && (retry.replyKey ?? '') === replyKey) {
      return retry.requestId;
    }
    const prefix: string = kind === 'message' ? 'msg' : (kind === 'followup' ? 'inp' : 'stp');
    const generated: string = `${prefix}-${Date.now()}-${newId().substring(0, 12)}`;
    this.pendingRetry = {
      kind: kind,
      workItemId: workItemId,
      text: text,
      requestId: generated,
      conversationId: conversationId,
      replyKey: replyKey,
    };
    return generated;
  }

  private clearPendingRetryIfMatched(requestId: string): void {
    if (this.pendingRetry !== null && this.pendingRetry.requestId === requestId) {
      this.pendingRetry = null;
    }
  }

  /**
   * 统一提交入口：
   * - 若已选中补充目标任务（followupTargetWorkItemId）或使用显式前缀 `@task:<id> ` / `/followup <id> `，发送 `inputs`
   * - 否则作为新消息发送 `messages`（即使当前已有运行中云任务，也可直接提独立新问题 B）
   */
  async submitComposerText(rawText: string, replyDraft: ComposerReplyDraft | null = null): Promise<boolean> {
    if (!this.isActiveMode() || this.ports === null) return false;
    const trimmed: string = rawText.trim();
    const validationError: string | null = validateCloudDialogueText(trimmed);
    if (validationError !== null) {
      this.ports.error(validationError);
      return false;
    }
    const explicitFollowup = this.parseExplicitFollowupPrefix(trimmed);
    if (explicitFollowup !== null) {
      return await this.submitFollowupInternal(explicitFollowup.workItemId, explicitFollowup.text, replyDraft);
    }
    const targetTask: CloudDialogueTaskRecord | null = this.followupTargetTask();
    if (targetTask !== null) {
      return await this.submitFollowupInternal(targetTask.workItemId, trimmed, replyDraft);
    }
    return await this.submitMessageInternal(trimmed, replyDraft);
  }

  private parseExplicitFollowupPrefix(text: string): ExplicitFollowupTarget | null {
    const match: RegExpMatchArray | null = text.match(/^(?:\/followup|@task:)\s*([A-Za-z0-9._:-]+)\s+([\s\S]+)$/);
    if (match !== null) {
      const target: ExplicitFollowupTarget = { workItemId: match[1], text: match[2].trim() };
      return target;
    }
    if (text.startsWith('/followup ') || text.startsWith('/input ')) {
      const running: CloudDialogueTaskRecord[] = this.runningTasks();
      if (running.length > 0) {
        const body: string = text.replace(/^\/(?:followup|input)\s+/, '').trim();
        if (body.length > 0) {
          const target: ExplicitFollowupTarget = { workItemId: running[0].workItemId, text: body };
          return target;
        }
      }
    }
    return null;
  }

  private cloudReplyRef(draft: ComposerReplyDraft | null, conversationId: string): CloudDialogueReplyRefInput | undefined {
    const validation = validateReplyDraftForExecutionTarget(draft, true, this.supportsCloudReplyRef(), conversationId);
    if (!validation.ok) throw new Error(validation.reason);
    return validation.cloudRef;
  }

  private async clientForMessage(): Promise<CloudDialogueClientLike> {
    const conn: MacGatewayConnection | null = this.connection;
    const enabled: boolean = this.enabled;
    await this.ports?.beforeCloudMessage?.();
    if (this.scopeKey(conn) !== this.scopeKey(this.connection) || conn?.token !== this.connection?.token
      || enabled !== this.enabled) {
      throw new Error('云端连接已切换，请重新发送');
    }
    return this.client();
  }

  async sendMessage(
    text: string,
    explicitRequestId?: string,
    owner: string = '',
    replyDraft: ComposerReplyDraft | null = null,
  ): Promise<CloudDialogueReceipt> {
    const trimmed: string = text.trim();
    const conversationId: string = this.resolveStableConversationId(owner);
    if (this.boundConversationId.length === 0 && conversationId.length > 0) this.boundConversationId = conversationId;
    const replyRef = this.cloudReplyRef(replyDraft, conversationId);
    const replyKey: string = replyRef !== undefined ? canonicalAnchorKey(replyRef) : '';
    const reqId: string = this.resolveRequestId('message', '', trimmed, conversationId, explicitRequestId, replyKey);
    const client: CloudDialogueClientLike = await this.clientForMessage();
    const rawReceipt: CloudDialogueReceipt = await client.messages(reqId, trimmed, conversationId, replyRef);
    const receipt: CloudDialogueReceipt = normalizeCloudDialogueReceipt(rawReceipt);
    this.absorbSupportedFeatures(receipt.supportedFeatures);
    this.clearPendingRetryIfMatched(reqId);
    await this.recordInputReceipt('message', reqId, trimmed, '', receipt, conversationId);
    this.ensurePolling();
    await this.pollOnce();
    return receipt;
  }

  async sendFollowup(
    workItemId: string,
    text: string,
    explicitRequestId?: string,
    replyDraft: ComposerReplyDraft | null = null,
  ): Promise<CloudDialogueReceipt> {
    const trimmed: string = text.trim();
    const targetId: string = workItemId.trim();
    const conversationId: string = this.resolveStableConversationId(this.conversationIdForTask(targetId));
    const replyRef = this.cloudReplyRef(replyDraft, conversationId);
    const replyKey: string = replyRef !== undefined ? canonicalAnchorKey(replyRef) : '';
    const reqId: string = this.resolveRequestId('followup', targetId, trimmed, conversationId, explicitRequestId, replyKey);
    const client: CloudDialogueClientLike = await this.clientForMessage();
    const rawReceipt: CloudDialogueReceipt = await client.inputs(targetId, reqId, trimmed, conversationId, replyRef);
    const receipt: CloudDialogueReceipt = normalizeCloudDialogueReceipt(rawReceipt);
    this.absorbSupportedFeatures(receipt.supportedFeatures);
    this.clearPendingRetryIfMatched(reqId);
    await this.recordInputReceipt('followup', reqId, trimmed, targetId, receipt, conversationId);
    if (this.followupTargetWorkItemId === targetId) {
      this.followupTargetWorkItemId = '';
    }
    await this.pollOnce();
    return receipt;
  }

  async submitLocalComposer(
    conversationId: string,
    parts: UIMessagePart[],
    rawText: string,
    onUserMessagePersisted?: () => void,
    replyTo?: MessageReplyTo,
  ): Promise<boolean> {
    const runner: ConversationTaskRunner | null = this.localRunner();
    if (runner === null || this.ports === null) return false;
    const trimmed: string = rawText.trim();
    try {
      const explicitFollowup = this.parseExplicitFollowupPrefix(trimmed);
      if (explicitFollowup !== null) {
        const followupParts: UIMessagePart[] = [
          { type: 'text', text: explicitFollowup.text, metadata: null },
        ];
        for (const p of parts) {
          if (p.type !== 'text') followupParts.push(p);
        }
        await runner.submitFollowup(conversationId, explicitFollowup.workItemId, followupParts, explicitFollowup.text, replyTo);
        onUserMessagePersisted?.();
        if (this.followupTargetWorkItemId === explicitFollowup.workItemId) {
          this.followupTargetWorkItemId = '';
        }
        if (this.ports.autoScrollEnabled()) this.ports.jumpToBottom();
        this.uiTick++;
        return true;
      }
      const targetTask: CloudDialogueTaskRecord | null = this.followupTargetTask();
      if (targetTask !== null && targetTask.topicId === conversationId) {
        await runner.submitFollowup(conversationId, targetTask.workItemId, parts, trimmed, replyTo);
        onUserMessagePersisted?.();
        this.followupTargetWorkItemId = '';
        if (this.ports.autoScrollEnabled()) this.ports.jumpToBottom();
        this.uiTick++;
        return true;
      }
      const fallbackConv: Conversation | null = this.ports.currentConversation();
      await runner.submitLiveInterjection(conversationId, parts, trimmed, {
        fallbackConversation: fallbackConv,
        replyTo: replyTo,
        onUserMessagePersisted: (): void => {
          onUserMessagePersisted?.();
          if (this.ports?.autoScrollEnabled()) this.ports.jumpToBottom();
        },
      });
      if (this.ports.autoScrollEnabled()) this.ports.jumpToBottom();
      this.uiTick++;
      return true;
    } catch (e) {
      this.ports.error((e as Error).message);
      return false;
    }
  }

  async stopTask(workItemId: string, explicitRequestId?: string): Promise<CloudDialogueReceipt | null> {
    if (this.ports === null) return null;
    const targetId: string = workItemId.trim();
    if (targetId.length === 0) return null;
    if (!this.isActiveMode()) {
      const runner: ConversationTaskRunner | null = this.localRunner();
      const convId: string = this.ports.currentConversation()?.id ?? '';
      if (runner === null || convId.length === 0) return null;
      await runner.stopTask(convId, targetId);
      if (this.followupTargetWorkItemId === targetId) {
        this.followupTargetWorkItemId = '';
      }
      this.uiTick++;
      return null;
    }
    return await this.stopCloudTask(targetId, explicitRequestId);
  }

  async stopCloudTask(workItemId: string, explicitRequestId?: string): Promise<CloudDialogueReceipt | null> {
    const targetId: string = workItemId.trim();
    if (!this.paired || targetId.length === 0) return null;
    const conversationId: string = this.resolveStableConversationId(this.conversationIdForTask(targetId));
    const reqId: string = this.resolveRequestId('stop', targetId, '', conversationId, explicitRequestId);
    this.submitting = true;
    this.uiTick++;
    try {
      const rawReceipt: CloudDialogueReceipt = await this.client().stop(targetId, reqId, conversationId);
      const receipt: CloudDialogueReceipt = normalizeCloudDialogueReceipt(rawReceipt);
      this.clearPendingRetryIfMatched(reqId);
      if (isStopTooLate(receipt)) {
        this.markTaskStopTooLate(targetId);
      } else {
        this.markTaskStopRequested(targetId);
      }
      await this.recordInputReceipt('stop', reqId, '停止任务', targetId, receipt, conversationId);
      if (this.followupTargetWorkItemId === targetId) {
        this.followupTargetWorkItemId = '';
      }
      await this.pollOnce();
      return receipt;
    } catch (e) {
      await this.handleGatewayError(e as Error);
      return null;
    } finally {
      this.submitting = false;
      this.uiTick++;
    }
  }

  async recheckUnknownTask(workItemId: string): Promise<void> {
    const targetId: string = workItemId.trim();
    if (!this.paired || targetId.length === 0) return;
    const convId: string = this.resolveStableConversationId(this.conversationIdForTask(targetId));
    const relatedInputs: CloudDialogueInputRecord[] = this.inputs.filter(
      (item: CloudDialogueInputRecord): boolean => item.workItemId === targetId && isValidCloudRequestId(item.requestId),
    );
    for (const inp of relatedInputs) {
      try {
        const raw: CloudDialogueReceipt = await this.client().receipts(inp.requestId, convId);
        const receipt: CloudDialogueReceipt = normalizeCloudDialogueReceipt(raw);
        if (isOutcomeUnknown(receipt)) {
          this.markTaskOutcomeUnknown(targetId, '仍在等待服务端确认结果，可稍后重查、重试或放弃');
        }
      } catch (_e) {
        // 单条 receipt 重查失败不阻断事件轮询
      }
    }
    await this.pollOnce();
    this.uiTick++;
  }

  async retryUnknownTask(workItemId: string): Promise<CloudDialogueReceipt | null> {
    const targetId: string = workItemId.trim();
    if (!this.paired || targetId.length === 0) return null;
    const task = this.tasks.find((t: CloudDialogueTaskRecord): boolean => t.workItemId === targetId);
    if (task?.status !== 'unknown' || this.retryingTasks.has(targetId)) return null;
    const owner = this.conversationIdForTask(targetId, task.topicId);
    let source = this.inputs.find((i: CloudDialogueInputRecord): boolean =>
      i.kind === 'message' && i.workItemId === targetId);
    if (source === undefined && task.topicId.length > 0) {
      // A root receipt can create several work items and stores the first one on the input.
      const roots = this.inputs.filter((i: CloudDialogueInputRecord): boolean =>
        i.kind === 'message' && i.topicId === task.topicId && (i.conversationId ?? this.boundConversationId) === owner);
      if (roots.length === 1) source = roots[0];
    }
    if (source === undefined || owner.length === 0) {
      this.ports?.error('找不到原始请求，请在原对话中重新发送。');
      return null;
    }
    this.retryingTasks.add(targetId);
    try {
      // Save the idempotency key before sending. A lost response can then be retried after restart.
      const requestId = task.retryRequestId ?? `retry-${newId()}`;
      task.retryRequestId = requestId;
      await this.persistSlice();
      const receipt = await this.sendMessage(source.text, requestId, owner);
      await this.retireUnknownTask(targetId, 'failed');
      return receipt;
    } catch (e) {
      await this.handleGatewayError(e as Error);
      return null;
    } finally {
      this.retryingTasks.delete(targetId);
    }
  }

  async abandonUnknownTask(workItemId: string): Promise<void> {
    await this.retireUnknownTask(workItemId.trim(), 'cancelled');
  }

  private async retireUnknownTask(workItemId: string, status: 'failed' | 'cancelled'): Promise<void> {
    const task = this.tasks.find((t: CloudDialogueTaskRecord): boolean => t.workItemId === workItemId);
    if (task?.status !== 'unknown') return;
    task.status = status;
    task.progressText = status === 'failed' ? '已重新发起新请求' : '已手动放弃未明任务';
    task.outcomeUnknown = false;
    task.retryRequestId = undefined;
    task.updatedAt = Date.now();
    this.tasks = this.tasks.slice();
    if (this.followupTargetWorkItemId === workItemId) this.followupTargetWorkItemId = '';
    // Retiring a local task does not settle or cancel a server-side input.
    await this.persistSlice();
    this.uiTick++;
  }

  approvalPairingFor(card: CloudDialogueCardModel): MacGatewayConnection | null {
    const live = this.findSmartCard(card);
    return live?.status === 'pending' && !live.requiresLocalApproval ? this.connection : null;
  }

  cardsForMacDecision(source: MacGatewayConnection | undefined, sessionKey: string,
    toolCallId: string): CloudDialogueCardModel[] {
    if (source === undefined || !sameApprovalPairing(this.connection, source)) return [];
    return this.smartCards.filter((c: CloudDialogueCardModel): boolean =>
      c.sessionKey === sessionKey && c.toolCallId === toolCallId && c.status === 'pending');
  }

  async syncMacDecisionCards(source: MacGatewayConnection, sessionKey: string, toolCallId: string,
    result: 'approved' | 'rejected' | 'local'): Promise<void> {
    for (const card of this.cardsForMacDecision(source, sessionKey, toolCallId)) {
      const updated = result === 'local' ? lockCloudDialogueCardForLocalApproval(card)
        : updateCloudDialogueCardStatus(card, result);
      await this.upsertSmartCardAndSyncMessage(updated);
    }
  }

  async approveSmartCard(
    cardId: string | CloudDialogueCardModel,
    trustContext?: MacDecisionTrustContext,
    canSendTrusted?: () => Promise<boolean>,
  ): Promise<boolean> {
    const card: CloudDialogueCardModel | null = this.findSmartCard(cardId);
    if (card === null || card.cardKind !== 'approval' || card.status !== 'pending') return false;
    if (isRemoteApprovalForbidden(card.riskLevel, card.requiresLocalApproval, card.riskLevel === 'L3', false)) {
      const locked: CloudDialogueCardModel = lockCloudDialogueCardForLocalApproval(card, CLOUD_LOCAL_APPROVAL_NOTICE);
      await this.upsertSmartCardAndSyncMessage(locked);
      this.ports?.error(CLOUD_LOCAL_APPROVAL_NOTICE);
      return false;
    }
    const cl: CloudDialogueClientLike = this.client();
    if (cl.decide !== undefined && card.sessionKey.length > 0 && card.toolCallId.length > 0 && trustContext !== undefined) {
      try {
        await cl.decide(card.sessionKey, card.toolCallId, true, trustContext, canSendTrusted);
      } catch (e) {
        if (e instanceof MacGatewayError && (e as MacGatewayError).requiresMacApproval) {
          await this.markSmartCardLocalOnlyBy403(card);
          return false;
        }
        await this.handleGatewayError(e as Error);
        return false;
      }
    } else {
      this.ports?.error('请在任务中心打开对应的 Mac 待审批操作');
      return false;
    }
    const approved: CloudDialogueCardModel = updateCloudDialogueCardStatus(card, 'approved');
    await this.upsertSmartCardAndSyncMessage(approved);
    return true;
  }

  async markSmartCardLocalOnlyBy403(cardId: string | CloudDialogueCardModel): Promise<void> {
    const card: CloudDialogueCardModel | null = this.findSmartCard(cardId);
    if (card === null) {
      this.ports?.error(CLOUD_LOCAL_APPROVAL_NOTICE);
      return;
    }
    const locked: CloudDialogueCardModel = lockCloudDialogueCardForLocalApproval(card, CLOUD_LOCAL_APPROVAL_NOTICE);
    await this.upsertSmartCardAndSyncMessage(locked);
    this.ports?.error(CLOUD_LOCAL_APPROVAL_NOTICE);
  }

  async rejectSmartCard(cardId: string | CloudDialogueCardModel): Promise<boolean> {
    const card: CloudDialogueCardModel | null = this.findSmartCard(cardId);
    if (card === null || card.cardKind !== 'approval' || card.status !== 'pending') return false;
    const cl: CloudDialogueClientLike = this.client();
    if (cl.decide !== undefined && card.sessionKey.length > 0 && card.toolCallId.length > 0) {
      const rejectTrust: MacDecisionTrustContext = {
        surface: 'app',
        trustedForeground: false,
        biometricVerified: false,
        gatewayIdMatches: true,
      };
      try {
        await cl.decide(card.sessionKey, card.toolCallId, false, rejectTrust);
      } catch (e) {
        await this.handleGatewayError(e as Error);
        return false;
      }
    } else {
      this.ports?.error('请在任务中心打开对应的 Mac 待审批操作');
      return false;
    }
    const rejected: CloudDialogueCardModel = updateCloudDialogueCardStatus(card, 'rejected');
    await this.upsertSmartCardAndSyncMessage(rejected);
    return true;
  }

  requestSmartCardRevision(cardId: string | CloudDialogueCardModel, note: string = ''): string {
    const card = typeof cardId === 'string' ? this.findSmartCard(cardId) : cardId;
    if (card !== null && card.conversationId !== this.resolveStableConversationId()) return '';
    if (card === null) return '';
    if (card.workItemId.length > 0) {
      this.followupTargetWorkItemId = card.workItemId;
      this.uiTick++;
    }
    const targetLabel: string = card.targetSummary.length > 0 ? card.targetSummary : card.title;
    const prefix: string = card.workItemId.length > 0 ? `@task:${card.workItemId} ` : '';
    const suffix: string = note.trim().length > 0 ? note.trim() : '';
    const prompt: string = `${prefix}请修改「${targetLabel}」：${suffix}`;
    this.ports?.onRequestRevision?.(prompt, card);
    return prompt;
  }

  private async submitMessageInternal(text: string, replyDraft: ComposerReplyDraft | null = null): Promise<boolean> {
    this.submitting = true;
    this.uiTick++;
    try {
      await this.sendMessage(text, undefined, '', replyDraft);
      return true;
    } catch (e) {
      await this.handleGatewayError(e as Error);
      return false;
    } finally {
      this.submitting = false;
      this.uiTick++;
    }
  }

  private async submitFollowupInternal(
    workItemId: string,
    text: string,
    replyDraft: ComposerReplyDraft | null = null,
  ): Promise<boolean> {
    this.submitting = true;
    this.uiTick++;
    try {
      await this.sendFollowup(workItemId, text, undefined, replyDraft);
      return true;
    } catch (e) {
      await this.handleGatewayError(e as Error);
      return false;
    } finally {
      this.submitting = false;
      this.uiTick++;
    }
  }

  private async recordInputReceipt(
    kind: 'message' | 'followup' | 'stop',
    requestId: string,
    text: string,
    explicitWorkItemId: string,
    receipt: CloudDialogueReceipt,
    conversationId: string = '',
  ): Promise<void> {
    const resolvedWorkItemId: string = explicitWorkItemId.length > 0
      ? explicitWorkItemId
      : (receipt.workItemIds.length > 0 ? receipt.workItemIds[0] : '');
    const topicId: string = receipt.topicId ?? '';
    const ledgerId: string = receipt.originLedgerId?.trim() || DEFAULT_CLOUD_ORIGIN_LEDGER_ID;
    const existingIdx: number = this.inputs.findIndex(
      (item: CloudDialogueInputRecord): boolean => item.requestId === requestId,
    );
    const previous: CloudDialogueInputRecord | undefined = existingIdx >= 0 ? this.inputs[existingIdx] : undefined;
    const serverConvId: string = typeof receipt.conversationId === 'string' ? receipt.conversationId.trim() : '';
    const ownerId: string = previous?.conversationId ?? (serverConvId.length > 0 ? serverConvId : conversationId);
    const messageId: string = kind === 'stop' ? '' : (previous?.messageId || cloudBubbleId('input', ledgerId, receipt.eventId));
    if (kind !== 'stop') {
      const display: string = formatUserCloudMessageText(kind, text, receipt.state, resolvedWorkItemId);
      const originRef: MessageOriginRef | undefined = ownerId.length > 0 && receipt.eventId.length > 0
        ? { conversationId: ownerId, originLedgerId: ledgerId, eventId: receipt.eventId }
        : undefined;
      const replyTo: MessageReplyTo | undefined = receipt.replyTo ?? undefined;
      const folded: MessageReactions | undefined = projectFoldedReactionsForTarget(this.foldedReactions, originRef);
      await this.appendOrUpdateConversationMessage(
        ownerId, messageId, 'user', display, null, 'cloud', originRef, replyTo, folded,
      );
    }
    const record: CloudDialogueInputRecord = {
      requestId: requestId,
      eventId: receipt.eventId,
      originLedgerId: ledgerId,
      kind: kind,
      text: text,
      topicId: topicId,
      workItemId: resolvedWorkItemId,
      state: receipt.state,
      messageId: messageId,
      conversationId: ownerId,
      causedByInputId: receipt.causedByInputId ?? undefined,
      causedByRequestId: receipt.causedByRequestId ?? undefined,
      updatedAt: Date.now(),
    };
    if (existingIdx >= 0) {
      const nextInputs: CloudDialogueInputRecord[] = this.inputs.slice();
      nextInputs[existingIdx] = record;
      this.inputs = nextInputs;
    } else {
      this.inputs = [...this.inputs, record].slice(-MAX_STORED_INPUTS);
    }
    for (const wid of receipt.workItemIds) {
      this.ensureTaskRecord(wid, topicId, kind === 'message' ? text : '', ownerId, receipt.parentRunId ?? undefined,
        receipt.executorKind ?? undefined, receipt.executorId ?? undefined, receipt.epoch ?? undefined);
      if (isOutcomeUnknown(receipt)) {
        this.markTaskOutcomeUnknown(wid, '执行结果未明，请重查状态、重试或放弃');
      }
    }
    if (explicitWorkItemId.length > 0) {
      this.ensureTaskRecord(explicitWorkItemId, topicId, '', ownerId, receipt.parentRunId ?? undefined,
        receipt.executorKind ?? undefined, receipt.executorId ?? undefined, receipt.epoch ?? undefined);
      if (isOutcomeUnknown(receipt)) {
        this.markTaskOutcomeUnknown(explicitWorkItemId, '执行结果未明，请重查状态、重试或放弃');
      }
    }
    await this.persistSlice();
    this.uiTick++;
  }

  private ensureTaskRecord(
    workItemId: string,
    topicId: string,
    fallbackTitle: string,
    conversationId: string = '',
    parentRunId?: string,
    executorKind?: string,
    executorId?: string,
    epoch?: number,
  ): void {
    const trimmedId: string = workItemId.trim();
    if (trimmedId.length === 0) return;
    const idx: number = this.tasks.findIndex((t: CloudDialogueTaskRecord): boolean => t.workItemId === trimmedId);
    const cleanTitle: string = sanitizeSingleLineProgress(fallbackTitle);
    const cleanConvId: string = conversationId.trim();
    if (idx < 0) {
      const created: CloudDialogueTaskRecord = {
        workItemId: trimmedId,
        topicId: topicId,
        title: cleanTitle.length > 0 ? cleanTitle : `任务 ${shortWorkItemId(trimmedId)}`,
        status: 'running',
        progressText: '云端执行中…',
        stopRequested: false,
        resultText: '',
        conversationId: cleanConvId.length > 0 ? cleanConvId : undefined,
        parentRunId: parentRunId,
        executorKind: executorKind,
        executorId: executorId,
        epoch: epoch,
        updatedAt: Date.now(),
      };
      this.tasks = [...this.tasks, created].slice(-MAX_STORED_TASKS);
      return;
    }
    const current: CloudDialogueTaskRecord = this.tasks[idx];
    const updated: CloudDialogueTaskRecord = {
      workItemId: current.workItemId,
      topicId: topicId.length > 0 ? topicId : current.topicId,
      title: current.title.startsWith('任务 ') && cleanTitle.length > 0 ? cleanTitle : current.title,
      status: current.status,
      progressText: current.progressText,
      stopRequested: current.stopRequested,
      resultText: current.resultText,
      conversationId: cleanConvId.length > 0 ? cleanConvId : current.conversationId,
      parentRunId: parentRunId ?? current.parentRunId,
      executorKind: executorKind ?? current.executorKind,
      executorId: executorId ?? current.executorId,
      epoch: epoch ?? current.epoch,
      outcomeUnknown: current.outcomeUnknown,
      retryRequestId: current.retryRequestId,
      stopTooLate: current.stopTooLate,
      updatedAt: Date.now(),
    };
    const next: CloudDialogueTaskRecord[] = this.tasks.slice();
    next[idx] = updated;
    this.tasks = next;
  }

  private markTaskStopRequested(workItemId: string): void {
    const idx: number = this.tasks.findIndex((t: CloudDialogueTaskRecord): boolean => t.workItemId === workItemId);
    if (idx < 0) return;
    const current: CloudDialogueTaskRecord = this.tasks[idx];
    const nextTask: CloudDialogueTaskRecord = {
      workItemId: current.workItemId,
      topicId: current.topicId,
      title: current.title,
      status: current.status,
      progressText: current.status === 'running' ? '正在停止…' : current.progressText,
      stopRequested: true,
      resultText: current.resultText,
      conversationId: current.conversationId,
      parentRunId: current.parentRunId,
      executorKind: current.executorKind,
      executorId: current.executorId,
      epoch: current.epoch,
      outcomeUnknown: current.outcomeUnknown,
      retryRequestId: current.retryRequestId,
      stopTooLate: current.stopTooLate,
      updatedAt: Date.now(),
    };
    const next: CloudDialogueTaskRecord[] = this.tasks.slice();
    next[idx] = nextTask;
    this.tasks = next;
  }

  private markTaskStopTooLate(workItemId: string): void {
    const idx: number = this.tasks.findIndex((t: CloudDialogueTaskRecord): boolean => t.workItemId === workItemId);
    if (idx < 0) return;
    const current: CloudDialogueTaskRecord = this.tasks[idx];
    const nextTask: CloudDialogueTaskRecord = {
      workItemId: current.workItemId,
      topicId: current.topicId,
      title: current.title,
      status: current.status,
      progressText: current.status === 'failed' || current.status === 'cancelled' || current.status === 'blocked'
        ? current.progressText : '停止晚于任务完成，已保留最终结果',
      stopRequested: true,
      resultText: current.resultText,
      conversationId: current.conversationId,
      parentRunId: current.parentRunId,
      executorKind: current.executorKind,
      executorId: current.executorId,
      epoch: current.epoch,
      outcomeUnknown: current.outcomeUnknown,
      retryRequestId: current.retryRequestId,
      stopTooLate: true,
      updatedAt: Date.now(),
    };
    const next: CloudDialogueTaskRecord[] = this.tasks.slice();
    next[idx] = nextTask;
    this.tasks = next;
  }

  private markTaskOutcomeUnknown(workItemId: string, progressHint: string): void {
    const idx: number = this.tasks.findIndex((t: CloudDialogueTaskRecord): boolean => t.workItemId === workItemId);
    if (idx < 0) return;
    const current: CloudDialogueTaskRecord = this.tasks[idx];
    if (current.status !== 'running' && current.status !== 'queued' && current.status !== 'unknown') return;
    const nextTask: CloudDialogueTaskRecord = {
      workItemId: current.workItemId,
      topicId: current.topicId,
      title: current.title,
      status: 'unknown',
      progressText: sanitizeSingleLineProgress(progressHint) || '执行结果未明，可重查、重试或放弃',
      stopRequested: current.stopRequested,
      resultText: current.resultText,
      conversationId: current.conversationId,
      parentRunId: current.parentRunId,
      executorKind: current.executorKind,
      executorId: current.executorId,
      epoch: current.epoch,
      outcomeUnknown: true,
      retryRequestId: current.retryRequestId,
      stopTooLate: current.stopTooLate,
      updatedAt: Date.now(),
    };
    const next: CloudDialogueTaskRecord[] = this.tasks.slice();
    next[idx] = nextTask;
    this.tasks = next;
  }

  private upsertSmartCardInMemory(card: CloudDialogueCardModel): void {
    const idx: number = this.smartCards.findIndex((c: CloudDialogueCardModel): boolean => this.sameCard(c, card));
    if (idx >= 0) {
      const next: CloudDialogueCardModel[] = this.smartCards.slice();
      next[idx] = card;
      this.smartCards = next;
    } else {
      const cards = [...this.smartCards, card];
      this.smartCards = cards.filter((c: CloudDialogueCardModel, index: number): boolean =>
        c.status === 'pending' || index >= cards.length - MAX_STORED_CARDS);
    }
  }

  private async rememberEventCard(ev: CloudDialogueEvent, owner: string): Promise<CloudDialogueCardModel | null> {
    let card = extractCloudDialogueCard(ev, this.gatewayName, owner);
    if (card === null) return null;
    const previous = this.findSmartCard(card);
    if (previous !== null) {
      if (previous.requiresLocalApproval) card = lockCloudDialogueCardForLocalApproval(card);
      if (previous.status !== 'pending') card = updateCloudDialogueCardStatus(card, previous.status);
      if (card.requiresLocalApproval !== previous.requiresLocalApproval) {
        await this.upsertSmartCardAndSyncMessage(card);
        return card;
      }
    }
    this.upsertSmartCardInMemory(card);
    return card;
  }

  private async upsertSmartCardAndSyncMessage(card: CloudDialogueCardModel): Promise<void> {
    this.upsertSmartCardInMemory(card);
    const task = this.tasks.find((t: CloudDialogueTaskRecord): boolean => t.workItemId === card.workItemId);
    if (task?.status === 'blocked' && card.status !== 'pending' && this.smartCards.every(
      (c: CloudDialogueCardModel): boolean => c.workItemId !== task.workItemId || c.status !== 'pending',
    ) && (task.progressText === '等待操作审批' || task.progressText === CLOUD_LOCAL_APPROVAL_NOTICE)) {
      task.status = 'running';
      task.progressText = '等待云端继续执行';
      task.updatedAt = Date.now();
      this.tasks = this.tasks.slice();
    }
    const owner: string = this.resolveStableConversationId(card.conversationId);
    if (owner.length > 0 && this.ports !== null) {
      await this.ports.mutateConversation(owner, (latest: Conversation): Conversation | null => {
        let modified: boolean = false;
        const nodes: MessageNode[] = latest.messageNodes.slice();
        for (let i: number = 0; i < nodes.length; i++) {
          const node: MessageNode = nodes[i];
          const nextMsgs: UIMessage[] = node.messages.slice();
          let nodeModified: boolean = false;
          for (let j: number = 0; j < nextMsgs.length; j++) {
            const msg: UIMessage = nextMsgs[j];
            if (msg.parts.length === 0) continue;
            const first: UIMessagePart = msg.parts[0];
            if (first.type !== 'text' || first.metadata === null) continue;
            const stored = readCloudDialogueCardFromMetadata(first.metadata);
            if (stored !== null && this.sameCard(stored, card)) {
              const updatedParts = msg.parts.slice();
              updatedParts[0] = { type: 'text', text: first.text, metadata: buildCloudDialogueCardMetadata(card, first.metadata) };
              nextMsgs[j] = makeUIMessage(msg.role, updatedParts, {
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
              nodeModified = true;
              modified = true;
            }
          }
          if (nodeModified) {
            nodes[i] = makeMessageNode(nextMsgs, node.selectIndex, node.id);
          }
        }
        return modified ? patchConversation(latest, { messageNodes: nodes }) : null;
      });
    }
    await this.persistSlice();
    this.uiTick++;
  }

  async pollOnce(): Promise<void> {
    if (!this.shouldPollCloud() || this.pollInFlight || this.ports === null) return;
    this.pollInFlight = true;
    try {
      await this.refreshPendingReceipts();
      const convId: string = this.resolveStableConversationId();
      if (convId.length === 0 && this.isCurrentConversationSpecialistBot()) return;
      const scope: string = this.scopeKey(this.connection);
      const saved = this.conversationCursors.find((c: DialogueCursor): boolean => c.conversationId === convId);
      const after: number = saved?.cursor ?? 0;
      const page: CloudDialogueEventsPage = await this.client().events(after, 100, convId);
      if (scope !== this.scopeKey(this.connection)) return;
      this.absorbSupportedFeatures(page.supportedFeatures);
      if (typeof page.soulRevision === 'number' && this.connection !== null && this.ports.onSoulRevision !== undefined) {
        this.ports.onSoulRevision(page.soulRevision, this.connection);
      }
      if (typeof page.memoryRev === 'number' && page.memoryRev > 0
        && this.connection !== null && this.ports.onMemoryRev !== undefined) {
        this.ports.onMemoryRev(page.memoryRev, this.connection);
      }
      const supportsReactions: boolean = this.supportsCloudReaction();
      let replayAfter: number | undefined;
      let replayUntil: number | undefined;
      if (supportsReactions && saved !== undefined && after > 0) {
        replayAfter = saved.supportsReactions ? saved.replayAfter : 0;
        replayUntil = saved.replayUntil ?? after;
        if (replayAfter !== undefined) {
          // Rows previously filtered by the server can precede the text cursor. Process one history page per poll.
          const archive = await this.client().events(replayAfter, 100, convId);
          if (scope !== this.scopeKey(this.connection)) return;
          for (const ev of sortCloudDialogueEventsAscending(archive.items)) {
            if (ev.seq <= replayUntil && ev.kind === 'message_reaction') await this.applyEvent(ev, false);
          }
          replayAfter = archive.items.length < 100 || archive.nextCursor >= replayUntil ? undefined : archive.nextCursor;
        }
        if (replayAfter === undefined) replayUntil = undefined;
      }
      const isLiveReactionPoll: boolean = this.liveReactionAnimationArmed && this.pageVisible
        && this.liveReactionConversation === convId;
      let cursor: number = after;
      let seen: string[] = this.seenEventIds;
      for (const ev of sortCloudDialogueEventsAscending(page.items)) {
        const ledger: string = ev.originLedgerId
          ?? (ev.kind === 'message_reaction' ? ev.target?.originLedgerId : undefined) ?? DEFAULT_CLOUD_ORIGIN_LEDGER_ID;
        const key: string = canonicalAnchorKey({
          conversationId: ev.conversationId ?? convId, originLedgerId: ledger, eventId: ev.id,
        });
        if (ev.id.length === 0 || seen.indexOf(key) < 0) {
          await this.applyEvent(ev, isLiveReactionPoll);
          if (ev.id.length > 0) seen = [...seen, key].slice(-MAX_SEEN_EVENT_IDS);
        }
        cursor = Math.max(cursor, ev.seq);
      }
      cursor = Math.max(cursor, page.nextCursor);
      if (cursor > after || seen !== this.seenEventIds || supportsReactions !== saved?.supportsReactions
        || replayAfter !== saved?.replayAfter) {
        await this.persistSlice({ conversationId: convId, cursor, seenEventIds: seen,
          supportsReactions, replayAfter, replayUntil });
        this.uiTick++;
      } else {
        this.cursor = after;
      }
      this.liveReactionConversation = convId;
      this.liveReactionAnimationArmed = page.items.length < 100;
    } catch (e) {
      await this.handleGatewayError(e as Error);
    } finally {
      this.pollInFlight = false;
      if (!this.shouldPollCloud()) this.stopPolling();
    }
  }

  private async refreshPendingReceipts(): Promise<void> {
    let changed: boolean = false;
    const now: number = Date.now();
    for (let i: number = 0; i < this.inputs.length; i++) {
      const item: CloudDialogueInputRecord = this.inputs[i];
      const needsWorkItem: boolean = item.kind === 'message'
        && item.workItemId.length === 0
        && (now - item.updatedAt) < 15000;
      const needsStateUpdate: boolean = item.state === 'received';
      if (!needsWorkItem && !needsStateUpdate) continue;
      if (!isValidCloudRequestId(item.requestId)) continue;
      try {
        const convId: string = this.resolveStableConversationId(item.conversationId ?? '');
        const rawReceipt: CloudDialogueReceipt = await this.client().receipts(item.requestId, convId);
        const receipt: CloudDialogueReceipt = normalizeCloudDialogueReceipt(rawReceipt);
        const resolvedWid: string = item.workItemId.length > 0
          ? item.workItemId
          : (receipt.workItemIds.length > 0 ? receipt.workItemIds[0] : '');
        const resolvedTopic: string = receipt.topicId ?? item.topicId;
        const resolvedConv: string = (typeof receipt.conversationId === 'string' && receipt.conversationId.trim().length > 0)
          ? receipt.conversationId.trim()
          : (item.conversationId ?? '');
        for (const wid of receipt.workItemIds) {
          this.ensureTaskRecord(wid, resolvedTopic, item.kind === 'message' ? item.text : '', resolvedConv,
            receipt.parentRunId ?? undefined, receipt.executorKind ?? undefined, receipt.executorId ?? undefined,
            receipt.epoch ?? undefined);
          if (isOutcomeUnknown(receipt)) {
            this.markTaskOutcomeUnknown(wid, '执行结果未明，可重查、重试或放弃');
            changed = true;
          }
          if (isStopTooLate(receipt)) {
            this.markTaskStopTooLate(wid);
            changed = true;
          }
        }
        if (receipt.state !== item.state || resolvedWid !== item.workItemId || resolvedTopic !== item.topicId) {
          const updated: CloudDialogueInputRecord = {
            requestId: item.requestId,
            eventId: item.eventId,
            originLedgerId: item.originLedgerId,
            kind: item.kind,
            text: item.text,
            topicId: resolvedTopic,
            workItemId: resolvedWid,
            state: receipt.state,
            messageId: item.messageId,
            conversationId: resolvedConv.length > 0 ? resolvedConv : item.conversationId,
            causedByInputId: receipt.causedByInputId ?? item.causedByInputId,
            causedByRequestId: receipt.causedByRequestId ?? item.causedByRequestId,
            updatedAt: Date.now(),
          };
          const nextInputs: CloudDialogueInputRecord[] = this.inputs.slice();
          nextInputs[i] = updated;
          this.inputs = nextInputs;
          if (updated.kind !== 'stop' && updated.messageId.length > 0) {
            const display: string = formatUserCloudMessageText(
              updated.kind, updated.text, updated.state, updated.workItemId,
            );
            await this.appendOrUpdateConversationMessage(
              updated.conversationId ?? this.boundConversationId, updated.messageId, 'user', display);
          }
          changed = true;
        }
      } catch (_e) {
        // 单条 receipt 查询失败不中断整体轮询
      }
    }
    if (changed) {
      await this.persistSlice();
      this.uiTick++;
    }
  }

  private emitSuggestionEvent(event: CloudDialogueEvent, owner: string): void {
    if (owner.length === 0 || this.ports?.currentConversation()?.id !== owner) return;
    const history: CloudDialogueEvent[] = this.recentEvents.filter((item: CloudDialogueEvent): boolean =>
      this.conversationIdForTask(item.workItemId ?? '', item.topicId ?? '', item.conversationId ?? '') === owner);
    this.ports?.onCloudSuggestionEligible?.(history, event.id, owner);
  }

  async setMessageReaction(
    message: UIMessage,
    emoji: string | null,
    explicitRequestId?: string,
  ): Promise<SetMessageReactionOutcome> {
    if (this.ports === null) return { ok: false };
    const conv: Conversation | null = this.ports.currentConversation();
    if (conv === null || !this.canReactToMessageInCurrentMode(message)
      || (message.originRef !== undefined && message.originRef.conversationId !== conv.id)) return { ok: false };
    const cleanEmoji: string | null = emoji !== null && emoji.trim().length > 0 ? emoji.trim() : null;
    const prevEmoji: string | null = message.reactions?.user?.emoji ?? null;
    const effectiveEmoji: string | null = cleanEmoji === prevEmoji ? null : cleanEmoji;
    if (message.role === 'user' && effectiveEmoji !== null) return { ok: false };
    const signalId: string = extractProactiveSignalIdFromMessage(message);

    // 云端已锚定消息走 PUT /v2/dialogue/messages/{eventId}/reaction
    if (this.isActiveMode() && message.originRef !== undefined) {
      const cli: CloudDialogueClientLike = this.client();
      if (cli.putMessageReaction === undefined) {
        this.ports.error('当前客户端未接入云端气泡表情接口');
        return { ok: false };
      }
      const ref: MessageOriginRef = message.originRef;
      const key: string = canonicalAnchorKey(ref);
      const knownUser = this.foldedReactions.find((entry: FoldedReactionEntry): boolean => entry.key === key)?.user;
      const baseSeq: number = message.reactions?.user?.seq ?? (knownUser?.emoji === null ? knownUser.seq : 0);
      const reqId: string = explicitRequestId !== undefined && explicitRequestId.trim().length > 0
        ? explicitRequestId.trim()
        : `react-${Date.now()}-${newId().substring(0, 12)}`;
      try {
        const res: CloudDialogueReactionResult = await cli.putMessageReaction(ref.eventId, {
          conversationId: ref.conversationId,
          originLedgerId: ref.originLedgerId,
          requestId: reqId,
          baseSeq: baseSeq,
          emoji: effectiveEmoji,
        });
        const targetRef: MessageOriginRef = {
          conversationId: res.conversationId || ref.conversationId,
          originLedgerId: res.originLedgerId || ref.originLedgerId,
          eventId: res.eventId || ref.eventId,
        };
        const folded = foldReactionEvent(
          this.foldedReactions,
          targetRef,
          res.actor,
          res.emoji,
          res.seq,
          res.updatedAtMs,
        );
        if (folded.changed) {
          this.foldedReactions = folded.entries;
          await this.applyReactionByOriginRef(targetRef, res.actor, res.emoji, res.seq, res.updatedAtMs, true);
        }
        let notice: string | undefined;
        // The reaction PUT also records the proactive opened or dismiss feedback.
        if (signalId.length > 0 && res.conflict !== true && res.emoji === null
          && prevEmoji !== null && resolveProactiveFeedbackActionForEmoji(prevEmoji) !== null) {
          notice = PROACTIVE_REACTION_WITHDRAW_NOTICE;
        }
        await this.persistSlice();
        this.uiTick++;
        return { ok: true, notice, conflict: res.conflict === true };
      } catch (e) {
        await this.handleGatewayError(e as Error);
        return { ok: false };
      }
    }

    // 纯本地离线消息：本地持久化用户反应（不虚报跨端恢复）
    const nextSeq: number = (message.reactions?.user?.seq ?? 0) + 1;
    const updatedAtMs: number = Date.now();
    await this.ports.mutateConversation(conv.id, (latest: Conversation): Conversation | null => {
      let modified: boolean = false;
      const nodes: MessageNode[] = latest.messageNodes.map((node: MessageNode): MessageNode => {
        const idx: number = node.messages.findIndex((m: UIMessage): boolean => m.id === message.id);
        if (idx < 0) return node;
        const applied = applyReactionToUIMessage(node.messages[idx], 'user', effectiveEmoji, nextSeq, updatedAtMs);
        if (!applied.changed) return node;
        modified = true;
        const nextMsgs: UIMessage[] = node.messages.slice();
        nextMsgs[idx] = applied.message;
        return makeMessageNode(nextMsgs, node.selectIndex, node.id);
      });
      return modified ? patchConversation(latest, { messageNodes: nodes }) : null;
    });
    if (effectiveEmoji !== null && this.animatedReactionMessageIds.indexOf(message.id) < 0) {
      this.animatedReactionMessageIds = [...this.animatedReactionMessageIds, message.id];
    }
    this.uiTick++;
    return { ok: true };
  }

  private async applyReactionByOriginRef(
    targetRef: MessageOriginRef,
    actor: MessageReactionActor,
    emoji: string | null,
    seq: number,
    updatedAtMs: number | undefined,
    animateIfVisible: boolean,
  ): Promise<void> {
    if (this.ports === null) return;
    const convId: string = targetRef.conversationId.trim() || this.resolveStableConversationId();
    if (convId.length === 0) return;
    const updatedIds: string[] = [];
    await this.ports.mutateConversation(convId, (latest: Conversation): Conversation | null => {
      let modified: boolean = false;
      const nodes: MessageNode[] = latest.messageNodes.map((node: MessageNode): MessageNode => {
        let nodeModified: boolean = false;
        const nextMsgs: UIMessage[] = node.messages.map((msg: UIMessage): UIMessage => {
          if (!sameOriginRef(msg.originRef, targetRef)) return msg;
          const res = applyReactionToUIMessage(msg, actor, emoji, seq, updatedAtMs);
          if (!res.changed) return msg;
          nodeModified = true;
          modified = true;
          updatedIds.push(res.message.id);
          return res.message;
        });
        return nodeModified ? makeMessageNode(nextMsgs, node.selectIndex, node.id) : node;
      });
      return modified ? patchConversation(latest, { messageNodes: nodes }) : null;
    });
    if (animateIfVisible && emoji !== null && updatedIds.length > 0) {
      const nextAnim: string[] = this.animatedReactionMessageIds.slice();
      for (const mid of updatedIds) {
        if (nextAnim.indexOf(mid) < 0) nextAnim.push(mid);
      }
      this.animatedReactionMessageIds = nextAnim;
    }
  }

  private async applyEvent(ev: CloudDialogueEvent, isLiveReactionPoll: boolean = false): Promise<void> {
    if (!isKnownCloudDialogueEventKind(ev.kind)) {
      // Contract v1 forward compatibility: safely ignore unknown event kinds while advancing cursor.
      return;
    }
    if (ev.kind === 'message_reaction') {
      // message_reaction 不触发生成、不创建新气泡、不进入建议/记忆抽取
      if ((ev.actor !== 'user' && ev.actor !== 'agent') || ev.emoji === undefined) return;
      const actor: MessageReactionActor = ev.actor;
      const targetRef: MessageOriginRef | undefined = ev.target ?? undefined;
      if (targetRef === undefined || (ev.conversationId && ev.conversationId !== targetRef.conversationId)) return;
      const folded = foldReactionEvent(
        this.foldedReactions,
        targetRef,
        actor,
        ev.emoji ?? null,
        ev.seq,
        ev.updatedAtMs ?? undefined,
      );
      this.foldedReactions = folded.entries;
      const entry = folded.entries.find((item: FoldedReactionEntry): boolean => sameOriginRef(item.target, targetRef));
      const slot = actor === 'agent' ? entry?.agent : entry?.user;
      if (slot !== undefined && slot.seq === ev.seq) {
        await this.applyReactionByOriginRef(
          targetRef,
          actor,
          slot.emoji,
          slot.seq,
          ev.updatedAtMs ?? undefined,
          isLiveReactionPoll,
        );
      }
      return;
    }
    this.recentEvents = [...this.recentEvents, ev].slice(-60);
    const wid: string = ev.workItemId ?? '';
    const topicId: string = ev.topicId ?? '';
    const evConvId: string = typeof ev.conversationId === 'string' ? ev.conversationId.trim() : '';
    const causedByInputId: string = typeof ev.causedByInputId === 'string' ? ev.causedByInputId.trim() : '';
    const causedByRequestId: string = typeof ev.causedByRequestId === 'string' ? ev.causedByRequestId.trim() : '';
    const parentRunId: string | undefined = typeof ev.parentRunId === 'string' ? ev.parentRunId : undefined;
    const executorKind: string | undefined = typeof ev.executorKind === 'string' ? ev.executorKind : undefined;
    const executorId: string | undefined = typeof ev.executorId === 'string' ? ev.executorId : undefined;
    const epoch: number | undefined = typeof ev.epoch === 'number' ? ev.epoch : undefined;
    const remoteSource: 'cloud' | 'mac' = isMacExecutorKind(executorKind) ? 'mac' : 'cloud';
    const resolvedLedgerId: string = typeof ev.originLedgerId === 'string' && ev.originLedgerId.trim().length > 0
      ? ev.originLedgerId.trim()
      : DEFAULT_CLOUD_ORIGIN_LEDGER_ID;

    if (ev.kind === 'user_message' || ev.kind === 'followup') {
      if (wid.length > 0) {
        this.ensureTaskRecord(wid, topicId, ev.kind === 'user_message' ? ev.text : '', evConvId,
          parentRunId, executorKind, executorId, epoch);
      }
      const owner: string = this.conversationIdForTask(wid, topicId, evConvId) || this.resolveStableConversationId(evConvId);
      if (owner.length > 0 && ev.id.length > 0) {
        const originRef: MessageOriginRef = {
          conversationId: owner,
          originLedgerId: resolvedLedgerId,
          eventId: ev.id,
        };
        const folded: MessageReactions | undefined = projectFoldedReactionsForTarget(this.foldedReactions, originRef);
        const existingInput: CloudDialogueInputRecord | undefined = this.inputs.find(
          (item: CloudDialogueInputRecord): boolean => item.eventId === ev.id
            && (item.conversationId ?? this.boundConversationId) === owner
            && (item.originLedgerId ?? DEFAULT_CLOUD_ORIGIN_LEDGER_ID) === resolvedLedgerId,
        );
        if (existingInput !== undefined && existingInput.messageId.length > 0) {
          await this.syncMessageAnchorMetadata(owner, existingInput.messageId, originRef, ev.replyTo ?? undefined, folded);
        } else if (ev.text.trim().length > 0) {
          const msgId: string = cloudBubbleId('input', resolvedLedgerId, ev.id);
          await this.appendOrUpdateConversationMessage(
            owner, msgId, 'user', ev.text, null, remoteSource, originRef, ev.replyTo ?? undefined, folded,
          );
        }
      }
      return;
    }
    if (ev.kind === 'stop_too_late') {
      if (wid.length > 0) {
        this.ensureTaskRecord(wid, topicId, '', evConvId);
        this.markTaskStopTooLate(wid);
      }
      const index = this.causalInputIndex(causedByInputId, causedByRequestId, evConvId);
      if (index >= 0 && this.inputs[index].kind === 'stop') {
        await this.updateInputStateAtIndex(index, 'cancelled', wid, topicId);
      }
      return;
    }
    if (ev.kind === 'stop_requested') {
      if (wid.length > 0) {
        this.ensureTaskRecord(wid, topicId, '', evConvId, parentRunId, executorKind, executorId, epoch);
        if (isStopTooLate(ev)) {
          this.markTaskStopTooLate(wid);
        } else {
          this.markTaskStopRequested(wid);
        }
      }
      return;
    }
    if (ev.kind === 'input_consumed' || ev.kind === 'input_cancelled') {
      const nextState: CloudDialogueInputState = ev.kind === 'input_consumed' ? 'consumed' : 'cancelled';
      const prefix: string = ev.kind === 'input_consumed' ? 'consumed:' : 'cancelled:';
      const targetEventId: string = ev.id.startsWith(prefix) ? ev.id.substring(prefix.length) : '';
      await this.updateInputStateByEvent(targetEventId, wid, topicId, nextState, causedByInputId, causedByRequestId, evConvId);
      return;
    }
    if (ev.kind === 'process_event') {
      // process_event 只允许原地刷新同一处单行进度文案，严禁生成每工具卡片或进入会话消息流
      const progressLine: string = sanitizeSingleLineProgress(ev.text);
      if (wid.length > 0) {
        this.ensureTaskRecord(wid, topicId, '', evConvId, parentRunId, executorKind, executorId, epoch);
        const idx: number = this.tasks.findIndex((t: CloudDialogueTaskRecord): boolean => t.workItemId === wid);
        if (isOutcomeUnknown(ev)) {
          this.markTaskOutcomeUnknown(wid, progressLine);
        } else if (idx >= 0 && (this.tasks[idx].status === 'running' || this.tasks[idx].status === 'unknown')) {
          const cur: CloudDialogueTaskRecord = this.tasks[idx];
          const nextTask: CloudDialogueTaskRecord = {
            workItemId: cur.workItemId,
            topicId: topicId.length > 0 ? topicId : cur.topicId,
            title: cur.title,
            status: 'running',
            progressText: progressLine.length > 0 ? progressLine : cur.progressText,
            stopRequested: cur.stopRequested,
            resultText: cur.resultText,
            conversationId: evConvId.length > 0 ? evConvId : cur.conversationId,
            parentRunId: parentRunId ?? cur.parentRunId,
            executorKind: executorKind ?? cur.executorKind,
            executorId: executorId ?? cur.executorId,
            epoch: epoch ?? cur.epoch,
            outcomeUnknown: false,
            retryRequestId: cur.retryRequestId,
            stopTooLate: cur.stopTooLate,
            updatedAt: Date.now(),
          };
          const next: CloudDialogueTaskRecord[] = this.tasks.slice();
          next[idx] = nextTask;
          this.tasks = next;
        }
      }
      return;
    }
    if (ev.kind === 'approval_required') {
      const owner: string = this.conversationIdForTask(wid, topicId, evConvId);
      const card = await this.rememberEventCard(ev, owner);
      if (wid.length > 0 && card?.status === 'pending') {
        this.ensureTaskRecord(wid, topicId, card?.title ?? '', owner, parentRunId, executorKind, executorId, epoch);
        const idx: number = this.tasks.findIndex((t: CloudDialogueTaskRecord): boolean => t.workItemId === wid);
        if (idx >= 0) {
          const cur: CloudDialogueTaskRecord = this.tasks[idx];
          const nextTask: CloudDialogueTaskRecord = {
            workItemId: cur.workItemId,
            topicId: cur.topicId,
            title: cur.title,
            status: 'blocked',
            progressText: card !== null && card.requiresLocalApproval
              ? CLOUD_LOCAL_APPROVAL_NOTICE
              : '等待操作审批',
            stopRequested: cur.stopRequested,
            resultText: cur.resultText,
            conversationId: cur.conversationId,
            parentRunId: cur.parentRunId,
            executorKind: cur.executorKind,
            executorId: cur.executorId,
            epoch: cur.epoch,
            outcomeUnknown: cur.outcomeUnknown,
            retryRequestId: cur.retryRequestId,
            stopTooLate: cur.stopTooLate,
            updatedAt: Date.now(),
          };
          const next: CloudDialogueTaskRecord[] = this.tasks.slice();
          next[idx] = nextTask;
          this.tasks = next;
        }
      }
      if (card !== null) {
        const msgId: string = `cloud-approval-${ev.id}`;
        const summaryText: string = ev.text.trim().length > 0
          ? ev.text.trim()
          : (card.targetSummary.length > 0 ? card.targetSummary : card.title);
        await this.appendOrUpdateConversationMessage(
          owner, msgId, 'assistant', summaryText, buildCloudDialogueCardMetadata(card), remoteSource,
        );
      }
      return;
    }
    if (ev.kind === 'approval_resolved') {
      const targetCardId: string = (ev.approvalId ?? ev.toolCallId ?? '').trim();
      if (targetCardId.length > 0) {
        const matches = this.smartCards.filter((c: CloudDialogueCardModel): boolean =>
          (c.approvalId === targetCardId || c.toolCallId === targetCardId)
          && (!wid || c.workItemId === wid) && (!evConvId || c.conversationId === evConvId)
          && (!ev.sessionKey || c.sessionKey === ev.sessionKey));
        const existing = matches.length === 1 ? matches[0] : null;
        if (existing !== null) {
          const outcomeLower: string = typeof ev.outcome === 'string' ? ev.outcome.trim().toLowerCase() : '';
          if (outcomeLower !== 'approved' && outcomeLower !== 'allowed'
            && outcomeLower !== 'rejected' && outcomeLower !== 'denied') return;
          const nextStatus: 'approved' | 'rejected' = outcomeLower === 'approved' || outcomeLower === 'allowed'
            ? 'approved'
            : 'rejected';
          await this.upsertSmartCardAndSyncMessage(updateCloudDialogueCardStatus(existing, nextStatus));
        }
      }
      return;
    }
    if (ev.kind === 'assistant_reply' || ev.kind === 'proactive_message') {
      const isProactive: boolean = ev.kind === 'proactive_message';
      const isAck: boolean = !isProactive && isUpfrontCloudAcknowledgement(ev);
      if (!isAck && !isProactive) {
        await this.markTopicInputsConsumed(topicId, wid, causedByInputId, causedByRequestId, evConvId);
      }
      const msgId: string = cloudBubbleId(isProactive ? 'proactive' : 'reply', resolvedLedgerId, ev.id);
      const owner: string = this.conversationIdForTask(wid, topicId, evConvId)
        || (isProactive ? this.resolveStableConversationId(evConvId) : '');
      const card = await this.rememberEventCard(ev, owner);
      let meta: JsonObject | null = null;
      if (card !== null) {
        meta = buildCloudDialogueCardMetadata(card);
      }
      if (typeof ev.proactiveSignalId === 'string' && ev.proactiveSignalId.length > 0) {
        meta = buildProactiveSignalMetadata(ev.proactiveSignalId, meta);
      }
      const originRef: MessageOriginRef | undefined = owner.length > 0 && ev.id.length > 0
        ? { conversationId: owner, originLedgerId: resolvedLedgerId, eventId: ev.id }
        : undefined;
      const folded: MessageReactions | undefined = projectFoldedReactionsForTarget(this.foldedReactions, originRef);
      const eventCreatedAtMs: number | undefined = typeof ev.createdAtMs === 'number' && Number.isFinite(ev.createdAtMs) && ev.createdAtMs > 0
        ? Math.floor(ev.createdAtMs)
        : undefined;
      await this.appendOrUpdateConversationMessage(
        owner, msgId, 'assistant', ev.text, meta, remoteSource, originRef, ev.replyTo ?? undefined, folded, eventCreatedAtMs,
      );
      if (isProactive) {
        this.upsertProactiveCardFromEvent(ev, owner, eventCreatedAtMs ?? Date.now());
      }
      if (!isAck && !isProactive) this.emitSuggestionEvent(ev, owner);
      return;
    }
    if (ev.kind === 'task_result') {
      const outcomeRaw: string = typeof ev.outcome === 'string' ? ev.outcome.trim() : '';
      const stopTooLateFlag: boolean = isStopTooLate(ev);
      let finalStatus: 'completed' | 'blocked' | 'failed' | 'cancelled' | 'unknown' = 'unknown';
      if (isOutcomeUnknown(ev)) finalStatus = 'unknown';
      else if (outcomeRaw === 'completed') finalStatus = 'completed';
      else if (outcomeRaw === 'blocked') finalStatus = 'blocked';
      else if (outcomeRaw === 'failed') finalStatus = 'failed';
      else if (outcomeRaw === 'cancelled') finalStatus = 'cancelled';
      else if (stopTooLateFlag) finalStatus = 'completed';
      const isUnknownOutcome: boolean = finalStatus === 'unknown';
      const owner: string = this.conversationIdForTask(wid, topicId, evConvId);
      const card = await this.rememberEventCard(ev, owner);
      let taskTitle: string = wid.length > 0 ? `任务 ${shortWorkItemId(wid)}` : '云任务';
      if (wid.length > 0) {
        const previous = this.tasks.find((task: CloudDialogueTaskRecord): boolean => task.workItemId === wid);
        if (previous !== undefined && (previous.status === 'failed' || previous.status === 'completed'
          || previous.status === 'cancelled' || previous.status === 'blocked') && (stopTooLateFlag || isUnknownOutcome)) {
          if (stopTooLateFlag) this.markTaskStopTooLate(wid);
          return;
        }
        this.ensureTaskRecord(wid, topicId, '', owner, parentRunId, executorKind, executorId, epoch);
        const idx: number = this.tasks.findIndex((t: CloudDialogueTaskRecord): boolean => t.workItemId === wid);
        if (idx >= 0) {
          const cur: CloudDialogueTaskRecord = this.tasks[idx];
          taskTitle = cur.title;
          const nextTask: CloudDialogueTaskRecord = {
            workItemId: cur.workItemId,
            topicId: topicId.length > 0 ? topicId : cur.topicId,
            title: cur.title,
            status: finalStatus,
            progressText: isUnknownOutcome
              ? (sanitizeSingleLineProgress(ev.text) || '执行结果未明，可重查、重试或放弃')
              : (stopTooLateFlag ? '停止晚于任务完成，已保留最终结果' : ''),
            stopRequested: cur.stopRequested || stopTooLateFlag,
            resultText: ev.text,
            conversationId: owner.length > 0 ? owner : cur.conversationId,
            parentRunId: parentRunId ?? cur.parentRunId,
            executorKind: executorKind ?? cur.executorKind,
            executorId: executorId ?? cur.executorId,
            epoch: epoch ?? cur.epoch,
            outcomeUnknown: isUnknownOutcome,
            retryRequestId: cur.retryRequestId,
            stopTooLate: stopTooLateFlag || cur.stopTooLate === true,
            updatedAt: Date.now(),
          };
          const next: CloudDialogueTaskRecord[] = this.tasks.slice();
          next[idx] = nextTask;
          this.tasks = next;
        }
        if (!isUnknownOutcome && this.followupTargetWorkItemId === wid) {
          this.followupTargetWorkItemId = '';
        }
      }
      const statusLabel: string = finalStatus === 'completed'
        ? (stopTooLateFlag ? '已完成（停止指令较晚）' : '已完成')
        : (finalStatus === 'cancelled'
          ? '已停止'
          : (finalStatus === 'blocked'
            ? '需确认'
            : (finalStatus === 'failed' ? '失败' : '未知状态')));
      const header: string = `[${taskTitle} · ${statusLabel}]`;
      const body: string = ev.text.trim().length > 0 ? `${header}\n${ev.text}` : header;
      const msgId: string = cloudBubbleId('result', resolvedLedgerId, ev.id);
      let meta: JsonObject | null = null;
      if (card !== null) {
        meta = buildCloudDialogueCardMetadata(card);
      }
      const originRef: MessageOriginRef | undefined = owner.length > 0 && ev.id.length > 0
        ? { conversationId: owner, originLedgerId: resolvedLedgerId, eventId: ev.id }
        : undefined;
      const folded: MessageReactions | undefined = projectFoldedReactionsForTarget(this.foldedReactions, originRef);
      const resultCreatedAtMs: number | undefined = typeof ev.createdAtMs === 'number' && Number.isFinite(ev.createdAtMs) && ev.createdAtMs > 0
        ? Math.floor(ev.createdAtMs)
        : undefined;
      await this.appendOrUpdateConversationMessage(
        owner, msgId, 'assistant', body, meta, remoteSource, originRef, ev.replyTo ?? undefined, folded, resultCreatedAtMs,
      );
      if (finalStatus === 'completed') this.emitSuggestionEvent(ev, owner);
    }
  }

  private async markTopicInputsConsumed(
    topicId: string,
    workItemId: string,
    causedByInputId: string = '',
    causedByRequestId: string = '',
    conversationId: string = '',
  ): Promise<void> {
    if (causedByInputId.length > 0 || causedByRequestId.length > 0) {
      const idx = this.causalInputIndex(causedByInputId, causedByRequestId, conversationId);
      if (idx >= 0 && this.inputs[idx].state === 'received') {
        await this.updateInputStateAtIndex(idx, 'consumed', workItemId, topicId);
      }
      return;
    }
    for (let i: number = 0; i < this.inputs.length; i++) {
      const rec: CloudDialogueInputRecord = this.inputs[i];
      if (rec.state !== 'received' || (conversationId && rec.conversationId && conversationId !== rec.conversationId)) continue;
      if (rec.kind !== 'message') continue;
      const topicMatch: boolean = topicId.length > 0 && rec.topicId === topicId;
      const widMatch: boolean = workItemId.length > 0 && rec.workItemId === workItemId;
      if (topicMatch || widMatch) {
        await this.updateInputStateAtIndex(i, 'consumed');
      }
    }
  }

  private causalInputIndex(causedByInputId: string, causedByRequestId: string, conversationId: string): number {
    const inConversation = (input: CloudDialogueInputRecord): boolean =>
      !conversationId || !input.conversationId || input.conversationId === conversationId;
    let idx: number = -1;
    if (causedByInputId.length > 0) {
      idx = this.inputs.findIndex((item: CloudDialogueInputRecord): boolean => inConversation(item) && item.eventId === causedByInputId);
    }
    if (idx < 0 && causedByRequestId.length > 0) {
      idx = this.inputs.findIndex((item: CloudDialogueInputRecord): boolean => inConversation(item) && item.requestId === causedByRequestId);
    }
    return idx;
  }

  private async updateInputStateByEvent(
    targetEventId: string,
    workItemId: string,
    topicId: string,
    nextState: CloudDialogueInputState,
    causedByInputId: string = '',
    causedByRequestId: string = '',
    conversationId: string = '',
  ): Promise<void> {
    const hasExplicitCausal: boolean = causedByInputId.length > 0 || causedByRequestId.length > 0;
    let idx = this.causalInputIndex(causedByInputId, causedByRequestId, conversationId);
    if (idx < 0 && !hasExplicitCausal && targetEventId.length > 0) {
      idx = this.inputs.findIndex((item: CloudDialogueInputRecord): boolean => item.eventId === targetEventId);
    }
    if (idx < 0 && !hasExplicitCausal && workItemId.length > 0) {
      idx = this.inputs.findIndex(
        (item: CloudDialogueInputRecord): boolean => item.workItemId === workItemId && item.state === 'received',
      );
    }
    if (idx >= 0) {
      const matched: CloudDialogueInputRecord = this.inputs[idx];
      if (workItemId.length > 0) {
        this.ensureTaskRecord(workItemId, topicId, matched.kind === 'message' ? matched.text : '', matched.conversationId);
      }
      await this.updateInputStateAtIndex(idx, nextState, workItemId, topicId);
    } else if (!hasExplicitCausal && workItemId.length > 0 && nextState === 'consumed') {
      this.ensureTaskRecord(workItemId, topicId, '');
    }
  }

  private async updateInputStateAtIndex(
    index: number,
    nextState: CloudDialogueInputState,
    workItemId: string = '',
    topicId: string = '',
  ): Promise<void> {
    if (index < 0 || index >= this.inputs.length) return;
    const cur: CloudDialogueInputRecord = this.inputs[index];
    const nextWid: string = cur.workItemId.length > 0 ? cur.workItemId : workItemId;
    const nextTopic: string = cur.topicId.length > 0 ? cur.topicId : topicId;
    if (cur.state === nextState && cur.workItemId === nextWid && cur.topicId === nextTopic) return;
    const updated: CloudDialogueInputRecord = {
      requestId: cur.requestId,
      eventId: cur.eventId,
      originLedgerId: cur.originLedgerId,
      kind: cur.kind,
      text: cur.text,
      topicId: nextTopic,
      workItemId: nextWid,
      state: nextState,
      messageId: cur.messageId,
      conversationId: cur.conversationId,
      causedByInputId: cur.causedByInputId,
      causedByRequestId: cur.causedByRequestId,
      updatedAt: Date.now(),
    };
    const nextInputs: CloudDialogueInputRecord[] = this.inputs.slice();
    nextInputs[index] = updated;
    this.inputs = nextInputs;
    if (updated.kind !== 'stop' && updated.messageId.length > 0) {
      const display: string = formatUserCloudMessageText(
        updated.kind, updated.text, updated.state, updated.workItemId,
      );
      await this.appendOrUpdateConversationMessage(
        updated.conversationId ?? this.boundConversationId, updated.messageId, 'user', display);
    }
  }

  conversationIdForTask(workItemId: string, topicId: string = '', explicitConversationId: string = ''): string {
    const cleanExplicit: string = explicitConversationId.trim();
    if (cleanExplicit.length > 0) return cleanExplicit;
    if (workItemId.length > 0) {
      const task: CloudDialogueTaskRecord | undefined = this.tasks.find(
        (t: CloudDialogueTaskRecord): boolean => t.workItemId === workItemId,
      );
      if (task !== undefined && typeof task.conversationId === 'string' && task.conversationId.trim().length > 0) {
        return task.conversationId.trim();
      }
    }
    const matches: CloudDialogueInputRecord[] = this.inputs.filter((item: CloudDialogueInputRecord): boolean =>
      item.kind === 'message' && workItemId.length > 0 && item.workItemId === workItemId);
    if (matches.length === 0 && topicId.length > 0) {
      for (const item of this.inputs) {
        if (item.kind === 'message' && item.topicId === topicId) matches.push(item);
      }
    }
    const owners: Set<string> = new Set<string>();
    for (const item of matches) {
      const id: string = item.conversationId ?? this.boundConversationId;
      if (id.length > 0) owners.add(id);
    }
    return owners.size === 1 ? Array.from(owners)[0] : '';
  }

  private async syncMessageAnchorMetadata(
    convId: string,
    messageId: string,
    originRef?: MessageOriginRef,
    replyTo?: MessageReplyTo,
    foldedReactions?: MessageReactions,
  ): Promise<void> {
    if (this.ports === null || convId.length === 0 || messageId.length === 0) return;
    await this.ports.mutateConversation(convId, (latest: Conversation): Conversation | null => {
      const nodes: MessageNode[] = latest.messageNodes.slice();
      for (let i: number = 0; i < nodes.length; i++) {
        const node: MessageNode = nodes[i];
        const msgIdx: number = node.messages.findIndex((m: UIMessage): boolean =>
          m.id === messageId || sameOriginRef(m.originRef, originRef));
        if (msgIdx < 0) continue;
        const oldMsg: UIMessage = node.messages[msgIdx];
        const nextOrigin: MessageOriginRef | undefined = originRef ?? oldMsg.originRef;
        const nextReplyTo: MessageReplyTo | undefined = replyTo ?? oldMsg.replyTo;
        const nextReactions: MessageReactions | undefined = mergeReactionsWithFolded(oldMsg.reactions, foldedReactions);
        const updatedMsg: UIMessage = makeUIMessage(oldMsg.role, oldMsg.parts, {
          id: oldMsg.id,
          createdAt: oldMsg.createdAt,
          finishedAt: oldMsg.finishedAt,
          modelId: oldMsg.modelId,
          usage: oldMsg.usage,
          annotations: oldMsg.annotations,
          translation: oldMsg.translation,
          originRef: nextOrigin,
          replyTo: nextReplyTo,
          reactions: nextReactions,
        });
        const nextMsgs: UIMessage[] = node.messages.slice();
        nextMsgs[msgIdx] = updatedMsg;
        nodes[i] = makeMessageNode(nextMsgs, node.selectIndex, node.id);
        return patchConversation(latest, { messageNodes: nodes });
      }
      return null;
    });
  }

  private async appendOrUpdateConversationMessage(
    convId: string,
    messageId: string,
    role: 'user' | 'assistant',
    text: string,
    metadata: JsonObject | null = null,
    remoteSource: 'cloud' | 'mac' = 'cloud',
    originRef?: MessageOriginRef,
    replyTo?: MessageReplyTo,
    foldedReactions?: MessageReactions,
    createdAtMs?: number,
  ): Promise<void> {
    if (this.ports === null) return;
    if (convId.length === 0) return;
    const ports: ChatCloudDialoguePorts = this.ports;
    let appendedNew: boolean = false;
    await ports.mutateConversation(convId, (latest: Conversation): Conversation | null => {
      const nodes: MessageNode[] = latest.messageNodes.slice();
      for (let i: number = 0; i < nodes.length; i++) {
        const node: MessageNode = nodes[i];
        const msgIdx: number = node.messages.findIndex((m: UIMessage): boolean =>
          m.id === messageId || sameOriginRef(m.originRef, originRef));
        if (msgIdx >= 0) {
          const oldMsg: UIMessage = node.messages[msgIdx];
          const prevMeta: JsonObject | null = oldMsg.parts.length > 0 && oldMsg.parts[0].type === 'text'
            ? oldMsg.parts[0].metadata
            : null;
          const updatedParts: UIMessagePart[] = [{ type: 'text', text: text, metadata: metadata ?? prevMeta }];
          const nextOrigin: MessageOriginRef | undefined = originRef ?? oldMsg.originRef;
          const nextReplyTo: MessageReplyTo | undefined = replyTo ?? oldMsg.replyTo;
          const nextReactions: MessageReactions | undefined = mergeReactionsWithFolded(oldMsg.reactions, foldedReactions);
          const updatedMsg: UIMessage = makeUIMessage(oldMsg.role, updatedParts, {
            id: oldMsg.id,
            createdAt: oldMsg.createdAt,
            finishedAt: oldMsg.finishedAt,
            modelId: oldMsg.modelId,
            usage: oldMsg.usage,
            annotations: oldMsg.annotations,
            translation: oldMsg.translation,
            originRef: nextOrigin,
            replyTo: nextReplyTo,
            reactions: nextReactions,
          });
          const nextMsgs: UIMessage[] = node.messages.slice();
          nextMsgs[msgIdx] = updatedMsg;
          nodes[i] = makeMessageNode(nextMsgs, node.selectIndex, node.id);
          return patchConversation(latest, { messageNodes: nodes });
        }
      }
      appendedNew = true;
      const newParts: UIMessagePart[] = [{ type: 'text', text: text, metadata: metadata }];
      const createdAtIso: string = typeof createdAtMs === 'number' && Number.isFinite(createdAtMs) && createdAtMs > 0
        ? new Date(Math.floor(createdAtMs)).toISOString()
        : nowIso();
      const createdMsg: UIMessage = makeUIMessage(role, newParts, {
        id: messageId,
        createdAt: createdAtIso,
        finishedAt: role === 'assistant' ? createdAtIso : null,
        modelId: role === 'assistant' ? (remoteSource === 'mac' ? 'mac-gateway' : 'cloud-gateway') : null,
        originRef: originRef,
        replyTo: replyTo,
        reactions: foldedReactions,
      });
      const nextNodes: MessageNode[] = [...nodes, toMessageNode(createdMsg)];
      const nextTitle: string = latest.title.trim().length === 0 && role === 'user'
        ? sanitizeSingleLineProgress(text).substring(0, 24)
        : latest.title;
      return patchConversation(latest, { messageNodes: nextNodes, title: nextTitle });
    });
    if (appendedNew && ports.currentConversation()?.id === convId && ports.autoScrollEnabled()) {
      ports.jumpToBottom();
    }
  }

  private upsertProactiveCardFromEvent(ev: CloudDialogueEvent, ownerConversationId: string, receivedAtMs: number): void {
    const signalId: string = (ev.proactiveSignalId ?? ev.proactive?.signalId ?? ev.id).trim();
    const text: string = ev.text;
    if (signalId.length === 0 || text.trim().length === 0) return;
    const rawTitle: string = (ev.proactive?.title ?? '').trim();
    const title: string = rawTitle.length > 0 ? rawTitle : (deriveNoteTitleFromBody(text) || '主动发现');
    const checkPrompt: string | null = typeof ev.proactive?.checkPrompt === 'string' && ev.proactive.checkPrompt.trim().length > 0
      ? ev.proactive.checkPrompt.trim()
      : null;
    const convId: string | null = ownerConversationId.trim().length > 0 ? ownerConversationId.trim() : null;
    const idx: number = this.proactiveCards.findIndex(
      (c: CloudProactiveCardItem): boolean => c.signalId === signalId,
    );
    const prev: CloudProactiveCardItem | undefined = idx >= 0 ? this.proactiveCards[idx] : undefined;
    const nextCard: CloudProactiveCardItem = {
      signalId,
      eventId: ev.id.trim().length > 0 ? ev.id.trim() : `proactive:${signalId}`,
      title,
      text,
      receivedAtMs: prev !== undefined && prev.receivedAtMs > 0 ? prev.receivedAtMs : receivedAtMs,
      conversationId: convId ?? (prev !== undefined ? prev.conversationId : null),
      feedbackState: prev !== undefined ? prev.feedbackState : null,
      checkPrompt: checkPrompt ?? (prev !== undefined ? (prev.checkPrompt ?? null) : null),
    };
    const nextList: CloudProactiveCardItem[] = this.proactiveCards.slice();
    if (idx >= 0) {
      nextList[idx] = nextCard;
    } else {
      nextList.push(nextCard);
    }
    this.proactiveCards = nextList.slice(-MAX_STORED_PROACTIVE_CARDS);
    this.uiTick++;
  }

  async dismissProactiveCard(signalId: string, conversationId: string): Promise<void> {
    const cleanId: string = signalId.trim();
    if (cleanId.length === 0) return;
    const idx: number = this.proactiveCards.findIndex(
      (c: CloudProactiveCardItem): boolean => c.signalId === cleanId,
    );
    if (idx >= 0) {
      const cur: CloudProactiveCardItem = this.proactiveCards[idx];
      const updated: CloudProactiveCardItem = {
        signalId: cur.signalId,
        eventId: cur.eventId,
        title: cur.title,
        text: cur.text,
        receivedAtMs: cur.receivedAtMs,
        conversationId: cur.conversationId,
        feedbackState: 'dismiss',
        checkPrompt: cur.checkPrompt ?? null,
      };
      const next: CloudProactiveCardItem[] = this.proactiveCards.slice();
      next[idx] = updated;
      this.proactiveCards = next;
      this.uiTick++;
      await this.persistSlice().catch((): void => {});
    }
    if (this.connection !== null) {
      const targetConv: string = conversationId.trim().length > 0
        ? conversationId.trim()
        : (this.boundConversationId || this.ports?.currentConversation()?.id || '');
      try {
        await MacGatewayClient.of(this.connection).postProactiveSignalFeedback(cleanId, 'dismiss', targetConv);
      } catch (_e) {
        // Offline or unsupported gateway: local archive state already persisted
      }
    }
  }

  private async handleGatewayError(err: Error): Promise<void> {
    if (this.ports === null) return;
    const kind: string = err instanceof MacGatewayError ? (err as MacGatewayError).kind : '';
    if (kind === 'unauthorized') {
      this.stopPolling();
      this.enabled = false;
      this.paired = false;
      this.connection = null;
      this.followupTargetWorkItemId = '';
      await this.ports.kvStore.delete(CONNECTION_KEY);
      await this.ports.kvStore.delete(CLOUD_DIALOGUE_ENABLED_KEY);
      await this.ports.kvStore.delete(CLOUD_DIALOGUE_STATE_KEY);
      this.ports.error(describeMacGatewayError(err));
      this.uiTick++;
      return;
    }
    this.ports.error(describeMacGatewayError(err));
  }
}

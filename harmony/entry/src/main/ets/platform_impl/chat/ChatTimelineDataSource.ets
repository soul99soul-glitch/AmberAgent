import type {
  ChatTimelineRow, UIMessage, UIMessagePartTool, ChatEpisodeLedger, ChatEpisodeRecord, ConversationCompact,
  MessageTurnProjection, AssistantTurnRole, TurnProgressSummary,
  VoiceCallCardModel, VoiceCallTimelineProjection, VoiceCallTranscriptEntry,
} from '@amber/chat-domain';
import { MessageRowViewState } from '../../components/MessageRowViewState.ets';

export type ChatTimelineItemKind = 'message' | 'compact' | 'episode' | 'voice_call';

interface MessageViewStateSlot {
  value: MessageRowViewState | null;
}

@Observed
export class ChatTimelineItem {
  readonly key: string;
  readonly kind: ChatTimelineItemKind;
  row: ChatTimelineRow;
  message: UIMessage;
  streaming: boolean;
  compactCount: number;
  rowIndex: number;
  episodeId: string = '';
  episodeTitle: string = '';
  episodeSummary: string = '';
  episodeReason: string = 'manual_new_topic';
  isAssistantContinuation: boolean = false;
  turnRole: AssistantTurnRole = 'none';
  isTurnTail: boolean = false;
  turnHeadline: string = '';
  turnStatusKind: string = 'completed';
  turnStepCount: number = 0;
  turnHasError: boolean = false;
  turnTools: UIMessagePartTool[] = [];
  turnReasoning: string[] = [];
  tailTurnHeadline: string = '';
  tailTurnStatusKind: string = 'completed';
  tailTurnStepCount: number = 0;
  tailTurnHasError: boolean = false;
  tailTurnTools: UIMessagePartTool[] = [];
  tailTurnReasoning: string[] = [];
  standaloneToolIds: string[] = [];
  processScreenshotUrls: string[] = [];
  hiddenScreenFileIds: string[] = [];
  isNewEntrance: boolean = false;
  voiceCallCard: VoiceCallCardModel | null = null;
  private readonly stateSlot: MessageViewStateSlot;

  get viewState(): MessageRowViewState {
    return this.stateSlot.value ??= new MessageRowViewState();
  }

  constructor(key: string, kind: ChatTimelineItemKind, row: ChatTimelineRow,
    message: UIMessage, streaming: boolean, compactCount: number, rowIndex: number,
    stateSlot: MessageViewStateSlot, isNewEntrance: boolean = false) {
    this.key = key;
    this.kind = kind;
    this.row = row;
    this.message = message;
    this.streaming = streaming;
    this.compactCount = compactCount;
    this.rowIndex = rowIndex;
    this.isNewEntrance = isNewEntrance;
    this.stateSlot = stateSlot;
    if (streaming) {
      this.viewState.sawStream = true;
    }
  }

  update(row: ChatTimelineRow, message: UIMessage, streaming: boolean,
    compactCount: number, rowIndex: number): void {
    const previous: ChatTimelineRow = this.row;
    if (previous.nodeId !== row.nodeId || previous.message !== row.message ||
      previous.branchCount !== row.branchCount || previous.selectIndex !== row.selectIndex ||
      previous.isAssistant !== row.isAssistant || previous.isLastAssistant !== row.isLastAssistant ||
      previous.displayRevision !== row.displayRevision) this.row = row;
    if (this.message !== message) this.message = message;
    if (this.streaming !== streaming) this.streaming = streaming;
    if (streaming) this.viewState.sawStream = true;
    if (this.compactCount !== compactCount) this.compactCount = compactCount;
    if (this.rowIndex !== rowIndex) this.rowIndex = rowIndex;
  }

  updateEpisode(ep: ChatEpisodeRecord): void {
    if (this.episodeId !== ep.id) this.episodeId = ep.id;
    if (this.episodeTitle !== ep.title) this.episodeTitle = ep.title;
    if (this.episodeSummary !== ep.summary) this.episodeSummary = ep.summary;
    if (this.episodeReason !== ep.reason) this.episodeReason = ep.reason;
  }

  updateVoiceCallCard(card: VoiceCallCardModel): void {
    const previous = this.voiceCallCard;
    if (previous === card) return;
    if (previous === null || previous.signature !== card.signature || previous.startedAt !== card.startedAt
      || previous.endedAt !== card.endedAt || previous.entries.length !== card.entries.length
      || card.entries.some((entry: VoiceCallTranscriptEntry, index: number): boolean => {
        const old = previous.entries[index];
        return entry.messageId !== old.messageId || entry.text !== old.text || entry.role !== old.role
          || entry.createdAt !== old.createdAt;
      })) {
      this.voiceCallCard = card;
    }
  }

  updateTurn(proj: MessageTurnProjection): void {
    if (this.isAssistantContinuation !== proj.isAssistantContinuation) {
      this.isAssistantContinuation = proj.isAssistantContinuation;
    }
    if (this.turnRole !== proj.turnRole) this.turnRole = proj.turnRole;
    const nextIsTail: boolean = proj.isTurnTail === true;
    if (this.isTurnTail !== nextIsTail) this.isTurnTail = nextIsTail;
    const summary: TurnProgressSummary | null = proj.turnProgress;
    const nextHeadline: string = summary !== null && summary.showSingleLineStatus ? summary.headline : '';
    const nextKind: string = summary !== null ? summary.statusKind : 'completed';
    const nextSteps: number = summary !== null ? summary.stepCount : 0;
    const nextErr: boolean = summary !== null ? summary.hasError : false;
    const nextTools: UIMessagePartTool[] = summary !== null ? summary.allTools : [];
    const nextReasoning: string[] = summary !== null ? summary.reasoning : [];
    if (this.turnHeadline !== nextHeadline) this.turnHeadline = nextHeadline;
    if (this.turnStatusKind !== nextKind) this.turnStatusKind = nextKind;
    if (this.turnStepCount !== nextSteps) this.turnStepCount = nextSteps;
    if (this.turnHasError !== nextErr) this.turnHasError = nextErr;
    if (this.turnTools.length !== nextTools.length ||
      nextTools.some((t: UIMessagePartTool, i: number): boolean => t !== this.turnTools[i])) {
      this.turnTools = nextTools;
    }
    if (this.turnReasoning.length !== nextReasoning.length ||
      nextReasoning.some((item: string, i: number): boolean => item !== this.turnReasoning[i])) {
      this.turnReasoning = nextReasoning;
    }
    const tailSummary: TurnProgressSummary | null = proj.tailTurnProgress ?? null;
    const nextTailHeadline: string = tailSummary !== null && tailSummary.showSingleLineStatus ? tailSummary.headline : '';
    const nextTailKind: string = tailSummary !== null ? tailSummary.statusKind : 'completed';
    const nextTailSteps: number = tailSummary !== null ? tailSummary.stepCount : 0;
    const nextTailErr: boolean = tailSummary !== null ? tailSummary.hasError : false;
    const nextTailTools: UIMessagePartTool[] = tailSummary !== null ? tailSummary.allTools : [];
    const nextTailReasoning: string[] = tailSummary !== null ? tailSummary.reasoning : [];
    if (this.tailTurnHeadline !== nextTailHeadline) this.tailTurnHeadline = nextTailHeadline;
    if (this.tailTurnStatusKind !== nextTailKind) this.tailTurnStatusKind = nextTailKind;
    if (this.tailTurnStepCount !== nextTailSteps) this.tailTurnStepCount = nextTailSteps;
    if (this.tailTurnHasError !== nextTailErr) this.tailTurnHasError = nextTailErr;
    if (this.tailTurnTools.length !== nextTailTools.length ||
      nextTailTools.some((t: UIMessagePartTool, i: number): boolean => t !== this.tailTurnTools[i])) {
      this.tailTurnTools = nextTailTools;
    }
    if (this.tailTurnReasoning.length !== nextTailReasoning.length ||
      nextTailReasoning.some((item: string, i: number): boolean => item !== this.tailTurnReasoning[i])) {
      this.tailTurnReasoning = nextTailReasoning;
    }
    if (this.standaloneToolIds.length !== proj.standaloneToolIds.length ||
      proj.standaloneToolIds.some((id: string, i: number): boolean => id !== this.standaloneToolIds[i])) {
      this.standaloneToolIds = proj.standaloneToolIds;
    }
    const urls: string[] = proj.processScreenshotUrls ?? [];
    if (urls.length !== this.processScreenshotUrls.length ||
      urls.some((url: string, i: number): boolean => url !== this.processScreenshotUrls[i])) {
      this.processScreenshotUrls = urls;
    }
    const hidden: string[] = proj.hiddenScreenFileIds ?? [];
    if (hidden.length !== this.hiddenScreenFileIds.length ||
      hidden.some((id: string, i: number): boolean => id !== this.hiddenScreenFileIds[i])) {
      this.hiddenScreenFileIds = hidden;
    }
  }
}

// A source item owns its identity independently of the native row's lifetime.
// Text frames update ObjectLink fields; only topology changes notify LazyForEach.
interface StreamingTailFastCache {
  rows: ChatTimelineRow[];
  compacts: ConversationCompact[];
  episodes: ChatEpisodeRecord[];
  turnPrefixItems: ChatTimelineItem[];
  tailItems: ChatTimelineItem[];
  tailIds: string[];
  turnRowStreamingIds: ReadonlySet<string>;
}

const streamingRow = (message: UIMessage): ChatTimelineRow => ({
  nodeId: '', message, branchCount: 1, selectIndex: 0,
  isAssistant: message.role === 'assistant', isLastAssistant: true,
  displayRevision: 0, displaySignature: '',
});

export class ChatTimelineDataSource implements IDataSource {
  private items: ChatTimelineItem[] = [];
  private streamingTailCache: StreamingTailFastCache | null = null;
  private byKey: Map<string, ChatTimelineItem> = new Map<string, ChatTimelineItem>();
  private readonly viewStates: Map<string, MessageViewStateSlot> = new Map<string, MessageViewStateSlot>();
  private listeners: DataChangeListener[] = [];

  totalCount(): number { return this.items.length; }
  getData(index: number): ChatTimelineItem { return this.items[index]; }

  registerDataChangeListener(listener: DataChangeListener): void {
    if (this.listeners.indexOf(listener) < 0) this.listeners.push(listener);
  }

  unregisterDataChangeListener(listener: DataChangeListener): void {
    const index: number = this.listeners.indexOf(listener);
    if (index >= 0) this.listeners.splice(index, 1);
  }

  rowIndexAt(dataIndex: number): number {
    return dataIndex >= 0 && dataIndex < this.items.length ? this.items[dataIndex].rowIndex : -1;
  }

  dataIndexForRow(rowIndex: number): number {
    return this.items.findIndex((item: ChatTimelineItem): boolean =>
      (item.kind === 'message' || item.kind === 'voice_call') && item.rowIndex === rowIndex);
  }

  dataIndexForNode(nodeId: string): number {
    if (nodeId.length === 0) return -1;
    return this.items.findIndex((item: ChatTimelineItem): boolean =>
      (item.kind === 'message' || item.kind === 'voice_call') && item.row.nodeId === nodeId);
  }

  private itemFor(key: string, kind: ChatTimelineItemKind, row: ChatTimelineRow,
    message: UIMessage, streaming: boolean, compactCount: number, rowIndex: number,
    animateNew: boolean = false): ChatTimelineItem {
    const previous: ChatTimelineItem | undefined = this.byKey.get(key);
    if (previous !== undefined) {
      previous.update(row, message, streaming, compactCount, rowIndex);
      return previous;
    }
    let slot: MessageViewStateSlot | undefined = this.viewStates.get(message.id);
    if (slot === undefined) {
      slot = { value: null };
      this.viewStates.set(message.id, slot);
    }
    return new ChatTimelineItem(key, kind, row, message, streaming, compactCount,
      rowIndex, slot, animateNew);
  }

  sync(rows: ChatTimelineRow[], streamingTail: UIMessage[], regenTail: UIMessage | null,
    regenNodeId: string, compactCount: (messageId: string) => number,
    episodeLedger?: ChatEpisodeLedger | null,
    projectTurns?: (messages: UIMessage[], streamingIds: ReadonlySet<string>, boundaryIds: ReadonlySet<string>) => MessageTurnProjection[],
    activeStreamingMessageIds?: ReadonlySet<string>,
    projectVoiceCalls?: (messages: UIMessage[]) => VoiceCallTimelineProjection,
    compactSnapshot?: ConversationCompact[]): void {
    const episodes: ChatEpisodeRecord[] = episodeLedger?.episodes ?? [];
    const saved: StreamingTailFastCache | null = this.streamingTailCache;
    // Fast path for active streaming turns (single or multi-message tool+reply tail):
    // when history rows, compacts and episodes are reference-identical and the tail
    // message IDs match, re-project only the trailing assistant turn instead of all rows.
    if (saved !== null && regenTail === null && streamingTail.length > 0 &&
      streamingTail.length === saved.tailItems.length && rows === saved.rows &&
      compactSnapshot === saved.compacts && saved.episodes.length === episodes.length &&
      episodes.every((ep: ChatEpisodeRecord, index: number): boolean => ep === saved.episodes[index]) &&
      streamingTail.every((msg: UIMessage, index: number): boolean =>
        msg.role === 'assistant' && msg.id === saved.tailIds[index]) &&
      projectTurns !== undefined && projectVoiceCalls !== undefined) {
      let activeIdsInTurn: boolean = true;
      if (activeStreamingMessageIds !== undefined && activeStreamingMessageIds.size > 0) {
        activeStreamingMessageIds.forEach((id: string): void => {
          if (!saved.turnRowStreamingIds.has(id) && saved.tailIds.indexOf(id) < 0) {
            activeIdsInTurn = false;
          }
        });
      }
      if (activeIdsInTurn && projectVoiceCalls(streamingTail).hiddenIndices.size === 0) {
        const turnMessages: UIMessage[] = [];
        const turnStreamingIds: Set<string> = new Set<string>();
        for (const prefixItem of saved.turnPrefixItems) {
          turnMessages.push(prefixItem.message);
          if (prefixItem.streaming) turnStreamingIds.add(prefixItem.message.id);
        }
        for (const msg of streamingTail) {
          turnMessages.push(msg);
          turnStreamingIds.add(msg.id);
        }
        const projections: MessageTurnProjection[] = projectTurns(
          turnMessages, turnStreamingIds, new Set<string>());
        if (projections.length === turnMessages.length && projections[0].turnRole === 'head') {
          for (let i: number = 0; i < saved.tailItems.length; i++) {
            const msg: UIMessage = streamingTail[i];
            const tailItem: ChatTimelineItem = saved.tailItems[i];
            tailItem.update(streamingRow(msg), msg, true, 0, tailItem.rowIndex);
          }
          const prefixLen: number = saved.turnPrefixItems.length;
          for (let i: number = 0; i < prefixLen; i++) {
            saved.turnPrefixItems[i].updateTurn(projections[i]);
          }
          for (let i: number = 0; i < saved.tailItems.length; i++) {
            saved.tailItems[i].updateTurn(projections[prefixLen + i]);
          }
          return;
        }
      }
    }
    this.streamingTailCache = null;
    const hadItems: boolean = this.items.length > 0;
    const episodesByAfterId: Map<string, ChatEpisodeRecord[]> = new Map<string, ChatEpisodeRecord[]>();
    const boundaryIds: Set<string> = new Set<string>();
    if (episodeLedger !== undefined && episodeLedger !== null) {
      for (const ep of episodeLedger.episodes) {
        boundaryIds.add(ep.afterMessageId);
        const list: ChatEpisodeRecord[] = episodesByAfterId.get(ep.afterMessageId) ?? [];
        list.push(ep);
        episodesByAfterId.set(ep.afterMessageId, list);
      }
    }

    const rowMessages: UIMessage[] = rows.map((row: ChatTimelineRow): UIMessage =>
      regenTail !== null && row.nodeId === regenNodeId ? regenTail as UIMessage : row.message);
    const voiceProjection: VoiceCallTimelineProjection | null = projectVoiceCalls !== undefined
      ? projectVoiceCalls(rowMessages) : null;

    const next: ChatTimelineItem[] = [];
    const positions: Map<string, number> = new Map<string, number>();
    const streamingIds: Set<string> = new Set<string>();
    // 仅对“追加在已有尾部之后”的全新消息播放入场动效；冷加载、切会话、向上加载历史与轮询刷新均不重播。
    let lastKnownRowIndex: number = -1;
    if (hadItems) {
      for (let index: number = rows.length - 1; index >= 0; index--) {
        if (this.byKey.has(`message:${rows[index].message.id}`)) {
          lastKnownRowIndex = index;
          break;
        }
      }
    }
    let previousMessageId: string = '';
    for (let index: number = 0; index < rows.length; index++) {
      const row: ChatTimelineRow = rows[index];
      const regenerating: boolean = regenTail !== null && row.nodeId === regenNodeId;
      const message: UIMessage = rowMessages[index];
      const isHiddenVoiceRow: boolean = voiceProjection !== null && voiceProjection.hiddenIndices.has(index);
      const count: number = compactCount(row.message.id);

      if (!isHiddenVoiceRow) {
        const isUnfinished: boolean = message.finishedAt === null || message.finishedAt === undefined || message.finishedAt.length === 0;
        const rowStreaming: boolean = regenerating ||
          (activeStreamingMessageIds !== undefined && activeStreamingMessageIds.has(message.id) && isUnfinished);
        if (rowStreaming) streamingIds.add(message.id);
        positions.set(message.id, next.length);
        previousMessageId = message.id;
        const msgKey: string = `message:${message.id}`;
        const isTailNew: boolean = hadItems && lastKnownRowIndex >= 0 && index > lastKnownRowIndex && !this.byKey.has(msgKey);
        next.push(this.itemFor(msgKey, 'message', row, message, rowStreaming, count, index, isTailNew));
      } else {
        const voiceCard: VoiceCallCardModel | undefined = voiceProjection?.cardsByIndex.get(index);
        if ((message.role === 'user' || voiceCard !== undefined) && previousMessageId.length > 0) {
          boundaryIds.add(previousMessageId);
        }
        if (voiceCard !== undefined) {
          const cardItem: ChatTimelineItem = this.itemFor(
            `voice_call:${voiceCard.callId}`, 'voice_call', row, message, false, 0, index);
          cardItem.updateVoiceCallCard(voiceCard);
          next.push(cardItem);
        }
      }
      if (count > 0) {
        next.push(this.itemFor(`compact:${row.message.id}`, 'compact', row,
          row.message, false, count, index));
      }
      const sealedHere: ChatEpisodeRecord[] | undefined = episodesByAfterId.get(row.message.id);
      if (sealedHere !== undefined) {
        for (const ep of sealedHere) {
          const epItem: ChatTimelineItem = this.itemFor(`episode:${ep.id}`, 'episode', row, row.message, false, 0, index);
          epItem.updateEpisode(ep);
          next.push(epItem);
        }
      }
    }
    if (regenTail !== null) streamingIds.add(regenTail.id);
    for (let index: number = 0; index < streamingTail.length; index++) {
      const message: UIMessage = streamingTail[index];
      if (projectVoiceCalls !== undefined && projectVoiceCalls([message]).hiddenIndices.size > 0) {
        continue;
      }
      streamingIds.add(message.id);
      const existingIndex: number | undefined = positions.get(message.id);
      if (existingIndex !== undefined) {
        const existing: ChatTimelineItem = next[existingIndex];
        existing.update(existing.row, message, true, existing.compactCount, existing.rowIndex);
        continue;
      }
      const row: ChatTimelineRow = streamingRow(message);
      positions.set(message.id, next.length);
      const streamKey: string = `message:${message.id}`;
      const isNewStream: boolean = hadItems && !this.byKey.has(streamKey);
      next.push(this.itemFor(streamKey, 'message', row, message, true, 0, rows.length + index, isNewStream));
    }

    if (projectTurns !== undefined) {
      const messageItems: ChatTimelineItem[] = [];
      const orderedMessages: UIMessage[] = [];
      for (const item of next) {
        if (item.kind === 'message') {
          messageItems.push(item);
          orderedMessages.push(item.message);
        }
      }
      const projections: MessageTurnProjection[] = projectTurns(orderedMessages, streamingIds, boundaryIds);
      for (let i: number = 0; i < messageItems.length && i < projections.length; i++) {
        messageItems[i].updateTurn(projections[i]);
      }
    }
    const nextKeys: Set<string> = new Set<string>();
    const nextByKey: Map<string, ChatTimelineItem> = new Map<string, ChatTimelineItem>();
    for (const item of next) {
      nextKeys.add(item.key);
      nextByKey.set(item.key, item);
    }
    for (let index: number = this.items.length - 1; index >= 0; index--) {
      if (!nextKeys.has(this.items[index].key)) {
        this.items.splice(index, 1);
        this.notifyDelete(index);
      }
    }
    const retainedKeys: Set<string> = new Set<string>();
    for (const item of this.items) retainedKeys.add(item.key);
    for (let index: number = 0; index < next.length; index++) {
      const item: ChatTimelineItem = next[index];
      if (this.items[index] === item) continue;
      // New prefixes append without searching the old list. Existing items only
      // move for actual reorder; they retain their state even through removal.
      const oldIndex: number = retainedKeys.has(item.key) ? this.items.indexOf(item, index + 1) : -1;
      if (oldIndex >= 0) {
        this.items.splice(oldIndex, 1);
        this.notifyDelete(oldIndex);
      }
      this.items.splice(index, 0, item);
      this.notifyAdd(index);
    }
    this.byKey = nextByKey;
    if (regenTail === null && streamingTail.length > 0 && compactSnapshot !== undefined &&
      voiceProjection?.hiddenIndices.size === 0 && projectTurns !== undefined &&
      next.length >= streamingTail.length) {
      const tailStart: number = next.length - streamingTail.length;
      const tailItems: ChatTimelineItem[] = [];
      const tailIds: string[] = [];
      let tailAligned: boolean = true;
      for (let i: number = 0; i < streamingTail.length; i++) {
        const candidate: ChatTimelineItem = next[tailStart + i];
        const msg: UIMessage = streamingTail[i];
        if (candidate.kind !== 'message' || !candidate.streaming || msg.role !== 'assistant' ||
          candidate.message.id !== msg.id || candidate.rowIndex !== rows.length + i) {
          tailAligned = false;
          break;
        }
        tailItems.push(candidate);
        tailIds.push(msg.id);
      }
      if (tailAligned && tailItems[tailItems.length - 1].isTurnTail) {
        const turnPrefixItems: ChatTimelineItem[] = [];
        const turnRowStreamingIds: Set<string> = new Set<string>();
        let validPrefix: boolean = true;
        if (tailItems[0].turnRole !== 'head') {
          let cursor: number = tailStart - 1;
          while (cursor >= 0) {
            const prevItem: ChatTimelineItem = next[cursor];
            if (prevItem.kind !== 'message' || prevItem.message.role !== 'assistant' ||
              boundaryIds.has(prevItem.message.id)) {
              validPrefix = false;
              break;
            }
            turnPrefixItems.unshift(prevItem);
            if (prevItem.streaming) turnRowStreamingIds.add(prevItem.message.id);
            if (prevItem.turnRole === 'head') break;
            cursor--;
          }
          if (turnPrefixItems.length === 0 || turnPrefixItems[0].turnRole !== 'head') {
            validPrefix = false;
          }
        }
        if (validPrefix) {
          this.streamingTailCache = {
            rows, compacts: compactSnapshot, episodes,
            turnPrefixItems, tailItems, tailIds, turnRowStreamingIds,
          };
        }
      }
    }
  }

  clear(): void {
    this.streamingTailCache = null;
    for (let index: number = this.items.length - 1; index >= 0; index--) {
      this.items.splice(index, 1);
      this.notifyDelete(index);
    }
    this.byKey.clear();
    this.viewStates.clear();
  }

  private notifyAdd(index: number): void {
    for (const listener of this.listeners.slice()) listener.onDataAdd(index);
  }

  private notifyDelete(index: number): void {
    for (const listener of this.listeners.slice()) listener.onDataDelete(index);
  }
}

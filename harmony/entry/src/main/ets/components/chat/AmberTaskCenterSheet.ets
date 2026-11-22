// AmberTaskCenterSheet — 底栏「任务」原位面板
// 聚合：云端后台（ChatCloudDialogueSession）+ Mac 会话（MacGatewayStatus.sessions）+
// 本机后台（ConversationTaskRunner）+ 子代理（SubAgentManager）+ 当前待审批/异常卡点；
// 诚实展示真实来源与状态（需你处理 / 后台运行中 / 最近完成），不伪造百分比进度条，支持原位补充说明与停止。

import type {
  SubAgentManager, SubAgentRun, MacGatewayPendingApproval, MacDecisionTrustContext,
  CloudDialogueCardModel,
} from '@amber/chat-domain';
import {
  CLOUD_LOCAL_APPROVAL_NOTICE,
  extractCloudDialogueSources,
  isRemoteApprovalForbidden,
  normalizeCloudDialogueRiskLevel,
} from '@amber/chat-domain';
import { getChatKvStore, getConversationTaskRunner, getSubAgentManager } from '../../di/AppContainer.ets';
import {
  ChatCloudDialogueSession, type CloudDialogueTaskRecord,
} from '../../platform_impl/chat/ChatCloudDialogueSession.ets';
import type { LocalTaskRecord } from '../../platform_impl/ConversationTaskRunner.ets';
import {
  MacGatewayClient, MacGatewayError, sameApprovalPairing, loadMacGatewayConnection, describeMacGatewayError,
  type MacGatewayConnection, type MacGatewaySession, type MacGatewayStatus,
} from '../../platform_impl/MacGatewayClient.ets';
import { authenticateForMacDecision, isMacDecisionUnlockedForeground } from '../../platform_impl/MacGatewayTrustAuth.ets';
import { CloudDialogueSmartCard } from '../CloudDialogueSmartCard.ets';
import {
  ACCENT, ACCENT_INK, ERROR, ERROR_BG, INFO_FG, INK, INK2,
  LINE2, SUCCESS_FG, SURFACE, SURFACE2, WARNING_BG, WARNING_FG, accentEdge,
} from '../../design/tokens.ets';

export type TaskCenterBucket = 'attention' | 'running' | 'recent';

export interface UnifiedTaskCardItem {
  id: string;
  bucket: TaskCenterBucket;
  channelKind: 'cloud' | 'mac' | 'local' | 'subagent' | 'approval';
  channelBadge: string;
  title: string;
  detail: string;
  conversationId: string;
  canFollowup: boolean;
  canStop: boolean;
  stopRequested: boolean;
  outcomeUnknown?: boolean;
  updatedAt: number;
  macPendingApproval?: MacGatewayPendingApproval;
  macApprovalConnection?: MacGatewayConnection;
}

@Component
export struct AmberTaskCenterSheet {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @ObjectLink cloudDialogue: ChatCloudDialogueSession;
  @Prop @Watch('onConversationChanged') currentConversationId: string = '';
  @Prop pendingApprovalCount: number = 0;
  @Prop consecutiveErrorCount: number = 0;
  @Prop hasUnrecoveredError: boolean = false;

  onBackToChat: () => void = (): void => {};
  onOpenTasksSettings: () => void = (): void => {};
  onOpenGatewaySettings: () => void = (): void => {};
  onJumpToConversation: (conversationId: string) => void = (_conversationId: string): void => {};
  onFocusApproval: () => void = (): void => {};
  onStatusMessage: (msg: string) => void = (_msg: string): void => {};

  @State private localTasks: LocalTaskRecord[] = [];
  @State private subAgentRuns: SubAgentRun[] = [];
  @State private macSessions: MacGatewaySession[] = [];
  private macSessionsConnection: MacGatewayConnection | undefined = undefined;
  @State private followupItemId: string = '';
  @State private followupChannel: string = '';
  @State private followupConvId: string = '';
  @State private followupText: string = '';
  @State private busyAction: boolean = false;
  @State private busyApprovalAction: string = '';
  @State private busyUnknownId: string = '';
  @State private busyUnknownAction: string = '';
  @State private localBlockedApprovalIds: string[] = [];

  private unsubscribeRunner: (() => void) | null = null;
  private unsubscribeSubAgents: (() => void) | null = null;
  private pollTimer: number = -1;
  private alive: boolean = false;

  aboutToAppear(): void {
    this.alive = true;
    const runner = getConversationTaskRunner();
    runner.ensureHydrated().then((): void => {
      if (this.alive) this.localTasks = runner.recentTasks(20);
    }).catch((): void => {});
    this.unsubscribeRunner = runner.subscribe((): void => {
      if (this.alive) this.localTasks = runner.recentTasks(20);
    });
    const owner: (() => void) | null = this.unsubscribeRunner;
    getSubAgentManager().then((manager: SubAgentManager): void => {
      if (!this.alive || this.unsubscribeRunner !== owner) return;
      const refresh = (): void => {
        const active: SubAgentRun[] = manager.listActive();
        this.subAgentRuns = active.concat(manager.recentRuns(24).filter(
          (run: SubAgentRun): boolean => run.status !== 'running'));
      };
      this.unsubscribeSubAgents = manager.onRunsChanged(refresh);
      refresh();
    }).catch((): void => {});
    this.refreshAsyncSources();
    this.pollTimer = setInterval((): void => {
      this.refreshAsyncSources();
    }, 3000);
  }

  aboutToDisappear(): void {
    this.alive = false;
    if (this.unsubscribeRunner !== null) {
      this.unsubscribeRunner();
      this.unsubscribeRunner = null;
    }
    this.unsubscribeSubAgents?.();
    this.unsubscribeSubAgents = null;
    if (this.pollTimer >= 0) {
      clearInterval(this.pollTimer);
      this.pollTimer = -1;
    }
  }

  private refreshAsyncSources(): void {
    if (this.cloudDialogue.paired) {
      loadMacGatewayConnection(getChatKvStore()).then(async (conn: MacGatewayConnection | null): Promise<void> => {
        if (conn === null || !this.alive) return;
        try {
          const st: MacGatewayStatus = await MacGatewayClient.of(conn).status();
          if (this.alive && Array.isArray(st.sessions)) {
            this.macSessionsConnection = conn;
            this.macSessions = st.sessions;
          }
        } catch (_e) {
          // Gateway offline: leave cached list intact without fabricating
        }
      }).catch((): void => {});
    } else {
      this.macSessionsConnection = undefined;
      this.macSessions = [];
    }
  }

  private collectItems(): UnifiedTaskCardItem[] {
    const items: UnifiedTaskCardItem[] = [];
    const seenIds: Set<string> = new Set<string>();

    if (this.pendingApprovalCount > 0) {
      items.push({
        id: 'approval:current',
        bucket: 'attention',
        channelKind: 'approval',
        channelBadge: '⚠ 待审批',
        title: `当前对话有 ${this.pendingApprovalCount} 项工具操作等待你的确认`,
        detail: '高风险或写入操作已暂停，确认或拒绝后继续执行。',
        conversationId: this.currentConversationId,
        canFollowup: false,
        canStop: false,
        stopRequested: false,
        updatedAt: Date.now(),
      });
    }

    if (this.hasUnrecoveredError && this.consecutiveErrorCount >= 4) {
      items.push({
        id: 'error:streak',
        bucket: 'attention',
        channelKind: 'approval',
        channelBadge: '⚠ 连续受阻',
        title: `本轮连续遇到 ${this.consecutiveErrorCount} 次未恢复异常`,
        detail: '建议回到对话查看失败节点并决定重试或切换策略。',
        conversationId: this.currentConversationId,
        canFollowup: false,
        canStop: false,
        stopRequested: false,
        updatedAt: Date.now() - 1,
      });
    }

    for (const t of this.cloudDialogue.tasks) {
      const uid: string = `cloud:${t.workItemId}`;
      if (seenIds.has(uid)) continue;
      seenIds.add(uid);
      const isUnknown: boolean = t.status === 'unknown' || t.outcomeUnknown === true;
      const isActive: boolean = t.status === 'running' || t.status === 'queued';
      const needsAttention: boolean = isUnknown || t.status === 'failed' || t.status === 'blocked' || t.status === 'interrupted';
      const bucket: TaskCenterBucket = needsAttention ? 'attention' : isActive ? 'running' : 'recent';
      items.push({
        id: t.workItemId,
        bucket,
        channelKind: 'cloud',
        channelBadge: isUnknown ? '⚠ 结果未明' : '☁️ 云端后台',
        title: t.title.length > 0 ? t.title : '云端任务',
        detail: t.progressText.length > 0 ? t.progressText : (t.resultText.length > 0 ? t.resultText : t.status),
        conversationId: this.cloudDialogue.conversationIdForTask(t.workItemId, t.topicId),
        canFollowup: isActive,
        canStop: isActive,
        stopRequested: t.stopRequested,
        outcomeUnknown: isUnknown,
        updatedAt: t.updatedAt,
      });
    }

    for (const s of this.macSessions) {
      const sid: string = `mac:${s.key}`;
      if (seenIds.has(sid)) continue;
      seenIds.add(sid);
      const stateLower: string = s.state.toLowerCase();
      const hasApproval: boolean = s.pendingApproval !== undefined;
      const needsAttention: boolean = hasApproval || s.abnormal || stateLower === 'waiting' || stateLower === 'stalled' ||
        (s.waitReason !== undefined && s.waitReason.trim().length > 0);
      const isActive: boolean = stateLower === 'running' || stateLower === 'working' || stateLower === 'active';
      const bucket: TaskCenterBucket = needsAttention ? 'attention' : isActive ? 'running' : 'recent';
      const detailText: string = s.pendingApproval !== undefined
        ? `待确认工具：${s.pendingApproval.tool}${s.pendingApproval.detail ? ` · ${s.pendingApproval.detail}` : ''}`
        : (s.waitReason && s.waitReason.length > 0 ? s.waitReason : `${s.agent} · ${s.state}`);
      items.push({
        id: s.key,
        bucket,
        channelKind: 'mac',
        channelBadge: s.host && s.host.length > 0 ? `☁️ ${s.host}` : '☁️ Mac 会话',
        title: s.subject.length > 0 ? s.subject : s.agent,
        detail: detailText,
        conversationId: '',
        canFollowup: false,
        canStop: false,
        stopRequested: false,
        updatedAt: s.updatedAt,
        macPendingApproval: s.pendingApproval,
        macApprovalConnection: this.macSessionsConnection,
      });
    }

    for (const lt of this.localTasks) {
      const lid: string = `local:${lt.taskId}`;
      if (seenIds.has(lid) || seenIds.has(`cloud:${lt.taskId}`)) continue;
      seenIds.add(lid);
      const isActive: boolean = lt.status === 'running' || lt.status === 'queued';
      const needsAttention: boolean = lt.status === 'failed' || lt.status === 'interrupted';
      const bucket: TaskCenterBucket = needsAttention ? 'attention' : isActive ? 'running' : 'recent';
      items.push({
        id: lt.taskId,
        bucket,
        channelKind: 'local',
        channelBadge: '📱 本机',
        title: lt.title.length > 0 ? lt.title : '本机后台任务',
        detail: lt.progressText.length > 0 ? lt.progressText : (lt.resultText.length > 0 ? lt.resultText : lt.status),
        conversationId: lt.conversationId,
        canFollowup: isActive,
        canStop: isActive,
        stopRequested: lt.stopRequested,
        updatedAt: lt.updatedAt,
      });
    }

    for (const run of this.subAgentRuns) {
      const bucket: TaskCenterBucket = run.status === 'approval_required' || run.status === 'failed' || run.status === 'interrupted'
        ? 'attention'
        : run.status === 'running' ? 'running' : 'recent';
      items.push({
        id: run.runId,
        bucket,
        channelKind: 'subagent',
        channelBadge: '📱 子代理',
        title: run.definition.name || run.definition.id,
        detail: run.task.objective || run.displayText || run.status,
        conversationId: run.parentConversationId,
        canFollowup: false,
        canStop: run.status === 'running',
        stopRequested: false,
        updatedAt: run.updatedAtMs,
      });
    }

    return items.sort((a: UnifiedTaskCardItem, b: UnifiedTaskCardItem): number => b.updatedAt - a.updatedAt);
  }

  private bucketItems(all: UnifiedTaskCardItem[], bucket: TaskCenterBucket): UnifiedTaskCardItem[] {
    const filtered: UnifiedTaskCardItem[] = all.filter((i: UnifiedTaskCardItem): boolean => i.bucket === bucket);
    return bucket === 'recent' ? filtered.slice(0, 6) : filtered;
  }

  private stopItem(item: UnifiedTaskCardItem): void {
    if (this.busyAction) return;
    if (item.channelKind === 'cloud') {
      this.cloudDialogue.stopCloudTask(item.id).catch((err: Error): void => {
        this.onStatusMessage(err.message);
      });
    } else if (item.channelKind === 'local') {
      getConversationTaskRunner().stopTask(item.conversationId, item.id).catch((err: Error): void => {
        this.onStatusMessage(err.message);
      });
    } else if (item.channelKind === 'subagent') {
      getSubAgentManager().then((mgr: SubAgentManager): Promise<void> =>
        mgr.cancel(item.id).then((): void => { this.refreshAsyncSources(); }),
      ).catch((err: Error): void => {
        this.onStatusMessage(err.message);
      });
    }
  }

  private approvalKey(item: UnifiedTaskCardItem, pending: MacGatewayPendingApproval): string {
    return JSON.stringify([item.macApprovalConnection?.gatewayId, item.macApprovalConnection?.deviceId,
      item.id, pending.toolCallId]);
  }

  private buildApprovalSmartCard(item: UnifiedTaskCardItem, pending: MacGatewayPendingApproval): CloudDialogueCardModel {
    const blockedBy403: boolean = this.localBlockedApprovalIds.indexOf(this.approvalKey(item, pending)) >= 0
      || this.cloudDialogue.cardsForMacDecision(item.macApprovalConnection, item.id, pending.toolCallId)
        .some((card: CloudDialogueCardModel): boolean => card.requiresLocalApproval);
    const riskLevel = normalizeCloudDialogueRiskLevel(pending.riskLevel ?? null, pending.requiresLocalApproval ?? null, pending.highRisk);
    const localOnly: boolean = isRemoteApprovalForbidden(riskLevel, pending.requiresLocalApproval ?? null, pending.highRisk, blockedBy403);
    const deviceLabel: string = (pending.targetDevice && pending.targetDevice.trim().length > 0)
      ? pending.targetDevice.trim()
      : (item.macApprovalConnection?.name ?? 'Mac');
    return {
      cardId: `mac:${pending.toolCallId}`,
      cardKind: 'approval',
      workItemId: item.id,
      topicId: '',
      conversationId: item.conversationId,
      title: pending.tool,
      bodyText: pending.detail ?? '',
      targetDevice: deviceLabel,
      targetSummary: pending.targetSummary && pending.targetSummary.length > 0
        ? pending.targetSummary
        : `${pending.tool}${pending.detail ? ` · ${pending.detail}` : ''}`,
      riskLevel: riskLevel ?? (localOnly ? 'L3' : 'L2'),
      sourceChips: extractCloudDialogueSources(pending.sourceRefs, pending.sourcePaths),
      diffPreview: pending.diffPreview ?? '',
      requiresLocalApproval: localOnly,
      remoteApprovalBlockedReason: localOnly ? CLOUD_LOCAL_APPROVAL_NOTICE : '',
      approvalId: pending.toolCallId,
      toolCallId: pending.toolCallId,
      sessionKey: item.id,
      status: 'pending',
      createdAt: item.updatedAt,
    };
  }

  private onConversationChanged(): void {
    this.followupItemId = '';
    this.followupChannel = '';
    this.followupConvId = '';
    this.followupText = '';
  }

  private runUnknownTaskAction(workItemId: string, action: 'recheck' | 'retry' | 'abandon'): void {
    if (this.busyUnknownId.length > 0) return;
    this.busyUnknownId = workItemId;
    this.busyUnknownAction = action;
    (async (): Promise<void> => {
      if (action === 'recheck') {
        await this.cloudDialogue.recheckUnknownTask(workItemId);
      } else if (action === 'retry') {
        await this.cloudDialogue.retryUnknownTask(workItemId);
      } else {
        await this.cloudDialogue.abandonUnknownTask(workItemId);
      }
    })().catch((): void => {}).finally((): void => {
      if (this.alive && this.busyUnknownId === workItemId) {
        this.busyUnknownId = '';
        this.busyUnknownAction = '';
      }
    });
  }

  private hasStandardCardActions(item: UnifiedTaskCardItem): boolean {
    if (item.channelKind === 'approval') return true;
    if (item.conversationId.length > 0 && item.conversationId !== this.currentConversationId) return true;
    if (item.canFollowup || item.canStop) return true;
    return false;
  }

  private decideMacApproval(item: UnifiedTaskCardItem, allow: boolean): void {
    const pending: MacGatewayPendingApproval | undefined = item.macPendingApproval;
    if (pending === undefined || this.busyAction) return;
    if (allow && this.buildApprovalSmartCard(item, pending).requiresLocalApproval) {
      this.onStatusMessage(CLOUD_LOCAL_APPROVAL_NOTICE);
      return;
    }
    const approvalConnection: MacGatewayConnection | undefined = item.macApprovalConnection;
    if (approvalConnection === undefined) return;
    this.busyAction = true;
    this.busyApprovalAction = allow ? 'approve' : 'reject';
    (async (): Promise<void> => {
      const conn: MacGatewayConnection | null = await loadMacGatewayConnection(getChatKvStore());
      if (!this.alive || conn === null || !sameApprovalPairing(conn, approvalConnection)) {
        this.onStatusMessage('配对已变更，请刷新待审批列表');
        return;
      }
      if (allow) {
        const verified: boolean = await authenticateForMacDecision(`批准 Mac 执行 ${pending.tool}`);
        if (!verified) {
          this.onStatusMessage('前台生物识别未通过，已取消发送批准');
          return;
        }
      }
      const trustContext: MacDecisionTrustContext = {
        surface: 'app', trustedForeground: allow, biometricVerified: allow, gatewayIdMatches: true,
      };
      const canSendTrusted = async (): Promise<boolean> => {
        const current: MacGatewayConnection | null = await loadMacGatewayConnection(getChatKvStore());
        return sameApprovalPairing(current, approvalConnection) &&
          await isMacDecisionUnlockedForeground() && this.alive;
      };
      await MacGatewayClient.of(conn).decide(item.id, pending.toolCallId, allow, trustContext,
        allow ? canSendTrusted : undefined);
      await this.cloudDialogue.syncMacDecisionCards(approvalConnection, item.id, pending.toolCallId, allow ? 'approved' : 'rejected');
      this.onStatusMessage(allow ? `已批准 ${pending.tool}` : `已拒绝 ${pending.tool}`);
      this.refreshAsyncSources();
    })().catch(async (err: Error): Promise<void> => {
      if (allow && err instanceof MacGatewayError && err.requiresMacApproval) {
        if (this.localBlockedApprovalIds.indexOf(this.approvalKey(item, pending)) < 0) {
          this.localBlockedApprovalIds = [...this.localBlockedApprovalIds, this.approvalKey(item, pending)];
        }
        await this.cloudDialogue.syncMacDecisionCards(approvalConnection, item.id, pending.toolCallId, 'local');
        this.onStatusMessage(CLOUD_LOCAL_APPROVAL_NOTICE);
        return;
      }
      this.onStatusMessage(describeMacGatewayError(err));
    }).finally((): void => {
      if (this.alive) {
        this.busyAction = false;
        this.busyApprovalAction = '';
      }
    });
  }

  private submitInlineFollowup(): void {
    const clean: string = this.followupText.trim();
    if (clean.length === 0 || this.followupItemId.length === 0 || this.busyAction) return;
    this.busyAction = true;
    const itemId: string = this.followupItemId;
    const channel: string = this.followupChannel;
    const convId: string = this.followupConvId || this.currentConversationId;
    const finish = (): void => {
      this.busyAction = false;
      this.followupText = '';
      this.followupItemId = '';
    };

    if (channel === 'cloud') {
      this.cloudDialogue.sendFollowup(itemId, clean)
        .then((): void => {
          finish();
          this.onStatusMessage('已向云端任务发送补充说明');
        })
        .catch((err: Error): void => {
          this.busyAction = false;
          this.onStatusMessage(`发送失败：${err.message}`);
        });
    } else if (channel === 'local') {
      getConversationTaskRunner()
        .submitFollowup(convId, itemId, [{ type: 'text', text: clean, metadata: null }], clean)
        .then((): void => {
          finish();
          this.onStatusMessage('已向本机后台任务发送补充说明');
        })
        .catch((err: Error): void => {
          this.busyAction = false;
          this.onStatusMessage(`发送失败：${err.message}`);
        });
    } else {
      finish();
    }
  }

  @Builder
  private TaskSection(title: string, badgeColor: string, rows: UnifiedTaskCardItem[]): void {
    if (rows.length > 0) {
      Column({ space: 8 }) {
        Row({ space: 6 }) {
          Text(title)
            .fontSize(12.5)
            .fontWeight(FontWeight.Bold)
            .fontColor(badgeColor)
          Text(`${rows.length}`)
            .fontSize(11.5)
            .fontWeight(FontWeight.Medium)
            .fontColor(INK2)
        }
        .width('100%')

        ForEach(rows, (item: UnifiedTaskCardItem): void => {
          Column({ space: 8 }) {
            Row({ space: 8 }) {
              Text(item.channelBadge)
                .fontSize(11.5)
                .fontWeight(item.bucket === 'attention' ? FontWeight.Medium : FontWeight.Normal)
                .fontColor(item.bucket === 'attention' ? WARNING_FG : INK2)
                .maxLines(1)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
                .constraintSize({ maxWidth: 148 })
                .padding({ left: 8, right: 8, top: 3, bottom: 3 })
                .borderRadius(999)
                .backgroundColor(item.bucket === 'attention' ? WARNING_BG : SURFACE)

              Text(item.title)
                .fontSize(13.5)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK)
                .maxLines(1)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
                .layoutWeight(1)
            }
            .width('100%')
            .alignItems(VerticalAlign.Center)

            if (item.macPendingApproval === undefined && item.detail.length > 0) {
              Text(item.detail)
                .fontSize(12.5)
                .fontColor(INK2)
                .lineHeight(18)
                .maxLines(2)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
                .width('100%')
            }

            if (item.channelKind === 'cloud' && item.outcomeUnknown === true) {
              Column({ space: 6 }) {
                Text('未确认云端是否已落盘，建议先重查再决定重试或放弃')
                  .fontSize(11.5)
                  .fontColor(WARNING_FG)
                  .width('100%')

                Row({ space: 8 }) {
                  Row() {
                    Text(this.busyUnknownId === item.id && this.busyUnknownAction === 'recheck' ? '重查中…' : '重查')
                      .fontSize(12.5)
                      .fontWeight(FontWeight.Medium)
                      .fontColor(INK)
                      .maxLines(1)
                  }
                  .layoutWeight(1)
                  .constraintSize({ minHeight: 44, minWidth: 44 })
                  .justifyContent(FlexAlign.Center)
                  .alignItems(VerticalAlign.Center)
                  .padding({ left: 8, right: 8 })
                  .borderRadius(10)
                  .backgroundColor(SURFACE)
                  .border({ width: 0.75, color: LINE2 })
                  .opacity(this.busyUnknownId === item.id ? 0.55 : 1)
                  .enabled(this.busyUnknownId.length === 0)
                  .onClick((): void => {
                    this.runUnknownTaskAction(item.id, 'recheck');
                  })

                  Row() {
                    Text(this.busyUnknownId === item.id && this.busyUnknownAction === 'retry' ? '重试中…' : '重试')
                      .fontSize(12.5)
                      .fontWeight(FontWeight.Medium)
                      .fontColor(WARNING_FG)
                      .maxLines(1)
                  }
                  .layoutWeight(1)
                  .constraintSize({ minHeight: 44, minWidth: 44 })
                  .justifyContent(FlexAlign.Center)
                  .alignItems(VerticalAlign.Center)
                  .padding({ left: 8, right: 8 })
                  .borderRadius(10)
                  .backgroundColor(WARNING_BG)
                  .border({ width: 0.75, color: WARNING_FG })
                  .opacity(this.busyUnknownId === item.id ? 0.55 : 1)
                  .enabled(this.busyUnknownId.length === 0)
                  .onClick((): void => {
                    this.runUnknownTaskAction(item.id, 'retry');
                  })

                  Row() {
                    Text(this.busyUnknownId === item.id && this.busyUnknownAction === 'abandon' ? '放弃中…' : '放弃')
                      .fontSize(12.5)
                      .fontWeight(FontWeight.Medium)
                      .fontColor(ERROR)
                      .maxLines(1)
                  }
                  .layoutWeight(1)
                  .constraintSize({ minHeight: 44, minWidth: 44 })
                  .justifyContent(FlexAlign.Center)
                  .alignItems(VerticalAlign.Center)
                  .padding({ left: 8, right: 8 })
                  .borderRadius(10)
                  .backgroundColor(ERROR_BG)
                  .border({ width: 0.75, color: ERROR })
                  .opacity(this.busyUnknownId === item.id ? 0.55 : 1)
                  .enabled(this.busyUnknownId.length === 0)
                  .onClick((): void => {
                    this.runUnknownTaskAction(item.id, 'abandon');
                  })
                }
                .width('100%')
              }
              .width('100%')
            }

            if (this.hasStandardCardActions(item)) {
              Row({ space: 8 }) {
                if (item.channelKind === 'approval') {
                  Row() {
                    Text('前往处理 ›')
                      .fontSize(12)
                      .fontWeight(FontWeight.Medium)
                      .fontColor(INK)
                      .maxLines(1)
                      .padding({ left: 10, right: 10, top: 6, bottom: 6 })
                      .borderRadius(999)
                      .backgroundColor(SURFACE)
                      .border({ width: 0.75, color: accentEdge(this.accentColorStore) })
                  }
                  .constraintSize({ minHeight: 44, minWidth: 44 })
                  .justifyContent(FlexAlign.Center)
                  .alignItems(VerticalAlign.Center)
                  .onClick((): void => {
                    this.onFocusApproval();
                    this.onBackToChat();
                  })
                } else if (item.conversationId.length > 0 && item.conversationId !== this.currentConversationId) {
                  Row() {
                    Text('切到该对话 ›')
                      .fontSize(12)
                      .fontWeight(FontWeight.Medium)
                      .fontColor(INK)
                      .maxLines(1)
                      .padding({ left: 10, right: 10, top: 6, bottom: 6 })
                      .borderRadius(999)
                      .backgroundColor(SURFACE)
                      .border({ width: 0.75, color: accentEdge(this.accentColorStore) })
                  }
                  .constraintSize({ minHeight: 44, minWidth: 44 })
                  .justifyContent(FlexAlign.Center)
                  .alignItems(VerticalAlign.Center)
                  .onClick((): void => {
                    this.onJumpToConversation(item.conversationId);
                  })
                }

                if (item.canFollowup) {
                  Row() {
                    Text(this.followupItemId === item.id ? '收起补充' : '补充说明')
                      .fontSize(12)
                      .fontWeight(FontWeight.Medium)
                      .fontColor(INK)
                      .maxLines(1)
                      .padding({ left: 10, right: 10, top: 6, bottom: 6 })
                      .borderRadius(999)
                      .backgroundColor(SURFACE)
                      .border({ width: 0.75, color: LINE2 })
                  }
                  .constraintSize({ minHeight: 44, minWidth: 44 })
                  .justifyContent(FlexAlign.Center)
                  .alignItems(VerticalAlign.Center)
                  .onClick((): void => {
                    if (this.followupItemId === item.id) {
                      this.followupItemId = '';
                    } else {
                      this.followupItemId = item.id;
                      this.followupChannel = item.channelKind;
                      this.followupConvId = item.conversationId;
                      this.followupText = '';
                    }
                  })
                }

                Blank()

                if (item.canStop) {
                  Row() {
                    Text(item.stopRequested ? '停止中…' : '停止')
                      .fontSize(12)
                      .fontWeight(FontWeight.Medium)
                      .fontColor(ERROR)
                      .maxLines(1)
                      .padding({ left: 10, right: 10, top: 6, bottom: 6 })
                      .borderRadius(999)
                      .backgroundColor(SURFACE)
                      .border({ width: 0.75, color: ERROR })
                  }
                  .constraintSize({ minHeight: 44, minWidth: 44 })
                  .justifyContent(FlexAlign.Center)
                  .alignItems(VerticalAlign.Center)
                  .opacity(item.stopRequested ? 0.5 : 1)
                  .enabled(!item.stopRequested)
                  .onClick((): void => { this.stopItem(item); })
                }
              }
              .width('100%')
              .alignItems(VerticalAlign.Center)
            }

            if (item.macPendingApproval !== undefined) {
              CloudDialogueSmartCard({
                card: this.buildApprovalSmartCard(item, item.macPendingApproval),
                busy: this.busyAction,
                busyAction: this.busyApprovalAction,
                onApprove: (): void => { this.decideMacApproval(item, true); },
                onReject: (): void => { this.decideMacApproval(item, false); },
                onRequestRevision: (card: CloudDialogueCardModel): void => {
                  const targetLabel: string = card.targetSummary.length > 0 ? card.targetSummary : card.title;
                  this.onStatusMessage(`请前往对话对「${targetLabel}」点名修改`);
                  this.onBackToChat();
                },
              })
            }

            if (this.followupItemId === item.id) {
              Row({ space: 8 }) {
                TextInput({ text: this.followupText, placeholder: '输入补充说明，任务将在下一边界接收…' })
                  .layoutWeight(1)
                  .constraintSize({ minHeight: 44 })
                  .fontSize(13)
                  .fontColor(INK)
                  .placeholderColor(INK2)
                  .backgroundColor(SURFACE)
                  .borderRadius(10)
                  .padding({ left: 10, right: 10, top: 8, bottom: 8 })
                  .onChange((v: string): void => { this.followupText = v; })

                Row() {
                  Text(this.busyAction ? '发送中' : '发送')
                    .fontSize(12.5)
                    .fontWeight(FontWeight.Medium)
                    .fontColor(ACCENT_INK)
                    .maxLines(1)
                }
                .constraintSize({ minHeight: 44, minWidth: 64 })
                .justifyContent(FlexAlign.Center)
                .alignItems(VerticalAlign.Center)
                .padding({ left: 12, right: 12 })
                .borderRadius(10)
                .backgroundColor(this.accentColorStore)
                .opacity(!this.busyAction && this.followupText.trim().length > 0 ? 1 : 0.45)
                .enabled(!this.busyAction && this.followupText.trim().length > 0)
                .onClick((): void => { this.submitInlineFollowup(); })
              }
              .width('100%')
              .alignItems(VerticalAlign.Center)
              .padding({ top: 2 })
            }
          }
          .width('100%')
          .padding({ left: 12, right: 12, top: 10, bottom: 10 })
          .borderRadius(16)
          .backgroundColor(SURFACE2)
        }, (item: UnifiedTaskCardItem): string =>
          `${item.channelKind}-${item.id}-${item.bucket}-${item.stopRequested}-${item.updatedAt}-${this.busyUnknownId}-${this.busyUnknownAction}-${this.localBlockedApprovalIds.length}-${JSON.stringify(item.macPendingApproval ?? null)}`)
      }
      .width('100%')
    }
  }

  @Builder
  private SheetBody(): void {
    Column({ space: 10 }) {
      Row({ space: 4 }) {
        Text('任务中心')
          .fontSize(15)
          .fontWeight(FontWeight.Bold)
          .fontColor(INK)
        Text(this.cloudDialogue.paired ? ` · ☁️ ${this.cloudDialogue.gatewayName || 'Mac Gateway'}` : ' · 📱 仅本机')
          .fontSize(12)
          .fontColor(INK2)
          .layoutWeight(1)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Row() {
          Text('定时与任务 ›')
            .fontSize(12.5)
            .fontWeight(FontWeight.Medium)
            .fontColor(INFO_FG)
            .maxLines(1)
        }
        .constraintSize({ minHeight: 44 })
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .padding({ left: 8, right: 2 })
        .onClick((): void => { this.onOpenTasksSettings(); })
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)

      if (this.collectItems().length === 0) {
        Column({ space: 8 }) {
          Text('暂无进行中或待处理的任务')
            .fontSize(13.5)
            .fontWeight(FontWeight.Medium)
            .fontColor(INK)
            .width('100%')
          Text(this.cloudDialogue.paired
            ? '云端或本机发起较长任务后，可在此统一查看进展、补充说明或停止。'
            : '在本机对话发起耗时任务可并行运行；如需跨设备云端执行，可前往配对 Mac Gateway。')
            .fontSize(12.5)
            .fontColor(INK2)
            .lineHeight(18)
            .width('100%')
          if (!this.cloudDialogue.paired) {
            Row() {
              Text('配置 Mac Gateway ›')
                .fontSize(12.5)
                .fontWeight(FontWeight.Medium)
                .fontColor(INFO_FG)
            }
            .constraintSize({ minHeight: 44 })
            .alignItems(VerticalAlign.Center)
            .onClick((): void => { this.onOpenGatewaySettings(); })
          }
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
        .padding(14)
        .borderRadius(16)
        .backgroundColor(SURFACE2)
      } else {
        Scroll() {
          Column({ space: 12 }) {
            this.TaskSection('需你处理', WARNING_FG, this.bucketItems(this.collectItems(), 'attention'))
            this.TaskSection('后台运行中', INFO_FG, this.bucketItems(this.collectItems(), 'running'))
            this.TaskSection('最近完成', SUCCESS_FG, this.bucketItems(this.collectItems(), 'recent'))
          }
          .width('100%')
        }
        .layoutWeight(1)
        .scrollBar(BarState.Off)
      }
    }
    .width('100%')
    .height('100%')
    .padding({ left: 16, right: 16, top: 4, bottom: 10 })
  }

  build(): void {
    Column() {
      ForEach([this.themeEpoch], (_epoch: number): void => {
        this.SheetBody();
      }, (epoch: number): string => `task-center:${epoch}:${this.accentColorStore}`)
    }
    .width('100%')
    .height('100%')
  }
}

// SettingCronTasksPage — 设置 → 主动任务与定时
// 统一收归云端主动心跳/静默/节制配置（MacGatewayClient /v2/proactive/*）与本机定时任务（AgentCronManager），
// 保持底栏「动态」便签墙零配置表单、纯净阅读。

import { promptAction, router } from '@kit.ArkUI';
import type {
  AgentCronManager,
  AgentCronTask,
  ProactiveRestraintDraft,
  ProactiveRestraintSnapshot,
  ProactiveSummaryDto,
  SpecialistBot,
  SubAgentResolvedPixelIdentity,
} from '@amber/chat-domain';
import {
  HEARTBEAT_INTERVAL_PRESETS,
  HEARTBEAT_RECOMMENDED_INTERVAL_MINUTES,
  buildProactiveRestraintPatch,
  formatHeartbeatIntervalLabel,
  resolveSubAgentPixelIdentity,
  validateHeartbeatIntervalInput,
} from '@amber/chat-domain';
import {
  getAgentCronManager,
  getChatKvStore,
  isAgentCronExecutionAvailable,
} from '../di/AppContainer.ets';
import {
  MacGatewayClient,
  MacGatewayError,
  describeMacGatewayError,
  loadMacGatewayConnection,
  type MacGatewayConnection,
} from '../platform_impl/MacGatewayClient.ets';
import {
  APP_STORAGE_SPECIALIST_BOTS_EPOCH,
  getSpecialistBotStore,
  hydrateSpecialistBotStore,
} from '../platform_impl/SpecialistBotRuntime.ets';
import {
  ACCENT,
  BG,
  BODY,
  BODY2,
  ERROR,
  INK,
  INK2,
  INK3,
  INK4,
  LINE,
  LINE2,
  META,
  MONO_SMALL,
  SURFACE2,
  TEXT_STYLES,
  accentSoftBg,
} from '../design/tokens.ets';
import { FONT_MONO, FONT_SANS, FONT_SANS_SEMIBOLD } from '../design/fonts.ets';
import { SubAgentAvatar } from '../components/SubAgentAvatar.ets';
import {
  CardGroup,
  FooterNote,
  NavRow,
  PageSpacer,
  PageTitleBar,
  PaperSeparator,
  PlainSection,
  SectionHeader,
  ToggleRow,
} from '../components/PageTemplate.ets';
import { Icon } from '../components/ui/Icon.ets';

@Entry
@Component
struct SettingCronTasksPage {
  @StorageProp('themeEpoch') themeEpoch: number = 0; // 主题重建订阅(勿删):epoch 递增即重读令牌
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp(APP_STORAGE_SPECIALIST_BOTS_EPOCH) botsEpoch: number = 0;
  @State tasks: AgentCronTask[] = [];
  @State loaded: boolean = false;
  @State pressedTask: string = '';

  // 云端主动心跳与节制设置（已配对 Mac Gateway 时可用）
  @State private gatewayConnection: MacGatewayConnection | null = null;
  @State private proactiveSummary: ProactiveSummaryDto | null = null;
  @State private proactiveLoading: boolean = false;
  @State private proactiveSaving: boolean = false;
  @State private proactiveUnsupported: boolean = false;
  @State private proactiveAdvancedExpanded: boolean = false;
  @State private customHeartbeatMinutesDraft: string = '';
  @State private maxDigsDraft: string = '';
  @State private maxTokensDraft: string = '';
  @State private maxDeliveriesDraft: string = '';

  private readonly executionAvailable: boolean = isAgentCronExecutionAvailable();
  private manager: AgentCronManager | null = null;
  private alive: boolean = false;

  aboutToAppear(): void {
    this.alive = true;
    hydrateSpecialistBotStore().catch((): void => {});
    getAgentCronManager().then((m: AgentCronManager): void => {
      this.manager = m;
      this.reload();
    }).catch((): void => { this.loaded = true; });
    this.loadCloudProactiveState();
  }

  aboutToDisappear(): void {
    this.alive = false;
  }

  onPageShow(): void {
    this.reload();
    this.loadCloudProactiveState();
  }

  private loadCloudProactiveState(): void {
    loadMacGatewayConnection(getChatKvStore()).then((conn: MacGatewayConnection | null): void => {
      if (!this.alive) return;
      this.gatewayConnection = conn;
      if (conn === null) {
        this.proactiveSummary = null;
        this.proactiveUnsupported = false;
        this.proactiveLoading = false;
        return;
      }
      this.refreshProactiveSummary(conn);
    }).catch((): void => {});
  }

  private syncProactiveDrafts(restraint: ProactiveRestraintSnapshot): void {
    this.customHeartbeatMinutesDraft = restraint.heartbeatIntervalMinutes > 0
      ? String(restraint.heartbeatIntervalMinutes)
      : '';
    this.maxDigsDraft = String(restraint.heartbeatMaxDigsPerDay);
    this.maxTokensDraft = String(restraint.heartbeatMaxTokensPerDay);
    this.maxDeliveriesDraft = String(restraint.heartbeatMaxDeliveriesPerDay);
  }

  private refreshProactiveSummary(connOverride?: MacGatewayConnection | null): void {
    const conn: MacGatewayConnection | null = connOverride !== undefined ? connOverride : this.gatewayConnection;
    if (conn === null || this.proactiveLoading) return;
    this.proactiveLoading = true;
    MacGatewayClient.of(conn).getProactiveSummary()
      .then((summary: ProactiveSummaryDto | null): void => {
        if (!this.alive) return;
        this.proactiveLoading = false;
        if (summary === null) {
          this.proactiveUnsupported = true;
          this.proactiveSummary = null;
          return;
        }
        this.proactiveUnsupported = false;
        this.proactiveSummary = summary;
        this.syncProactiveDrafts(summary.restraint);
      })
      .catch((err: Error): void => {
        if (!this.alive) return;
        this.proactiveLoading = false;
        if (err instanceof MacGatewayError && (err.statusCode === 404 || err.statusCode === 501)) {
          this.proactiveUnsupported = true;
          this.proactiveSummary = null;
          return;
        }
        promptAction.showToast({ message: describeMacGatewayError(err), duration: 1800 });
      });
  }

  private submitProactiveDraft(draft: ProactiveRestraintDraft): void {
    const conn: MacGatewayConnection | null = this.gatewayConnection;
    const summary: ProactiveSummaryDto | null = this.proactiveSummary;
    if (conn === null || summary === null || this.proactiveSaving) return;
    const built = buildProactiveRestraintPatch(summary.restraint, draft);
    if (!built.ok) {
      promptAction.showToast({ message: built.error ?? '参数无效', duration: 1800 });
      return;
    }
    if (built.changedKeys.length === 0) return;
    this.proactiveSaving = true;
    MacGatewayClient.of(conn).patchProactiveRestraint(built.patch)
      .then((updated: ProactiveRestraintSnapshot): void => {
        if (!this.alive) return;
        this.proactiveSaving = false;
        this.proactiveSummary = {
          restraint: updated,
          monitorsCount: summary.monitorsCount,
          webhooksCount: summary.webhooksCount,
          wakeupsCount: summary.wakeupsCount,
          recentRunsCount: summary.recentRunsCount,
        };
        this.syncProactiveDrafts(updated);
        promptAction.showToast({ message: '已保存主动巡检设置', duration: 1500 });
      })
      .catch((err: Error): void => {
        if (!this.alive) return;
        this.proactiveSaving = false;
        promptAction.showToast({ message: describeMacGatewayError(err), duration: 1800 });
      });
  }

  private saveCustomHeartbeatInterval(): void {
    const check = validateHeartbeatIntervalInput(this.customHeartbeatMinutesDraft);
    if (!check.ok || check.value === undefined) {
      promptAction.showToast({ message: check.error ?? '请输入有效间隔', duration: 1800 });
      return;
    }
    this.submitProactiveDraft({ heartbeatIntervalMinutes: check.value });
  }

  private saveHeartbeatDailyCaps(): void {
    const digs: number = Number.parseInt(this.maxDigsDraft.trim(), 10);
    const tokens: number = Number.parseInt(this.maxTokensDraft.trim(), 10);
    const deliveries: number = Number.parseInt(this.maxDeliveriesDraft.trim(), 10);
    if (!Number.isFinite(digs) || !Number.isFinite(tokens) || !Number.isFinite(deliveries)) {
      promptAction.showToast({ message: '上限必须为整数', duration: 1600 });
      return;
    }
    this.submitProactiveDraft({
      heartbeatMaxDigsPerDay: digs,
      heartbeatMaxTokensPerDay: tokens,
      heartbeatMaxDeliveriesPerDay: deliveries,
    });
  }

  private targetBotBadge(t: AgentCronTask): string {
    if (this.botsEpoch < 0) return '';
    const botId: string = typeof t.targetBotId === 'string' ? t.targetBotId.trim() : '';
    if (botId.length === 0) return '主对话';
    const found: SpecialistBot | null = getSpecialistBotStore().findById(botId);
    if (found !== null) return `${found.avatarEmoji} ${found.name}`;
    return '主对话（原 Bot 已删）';
  }

  private cronHelperIdentity(t: AgentCronTask): SubAgentResolvedPixelIdentity {
    return resolveSubAgentPixelIdentity({
      nickname: t.pixelNickname ?? null,
      fallbackIdentity: `cron:${t.id}`,
    });
  }

  private reload(): void {
    const m: AgentCronManager | null = this.manager;
    if (m === null) return;
    m.ensurePixelNicknames().then((list: AgentCronTask[]): void => {
      if (!this.alive) return;
      this.tasks = list;
      this.loaded = true;
    }).catch((e: Error): void => {
      if (!this.alive) return;
      this.loaded = true;
      promptAction.showToast({ message: e.message, duration: 1800 });
    });
  }

  private fmtTime(ms: number | null): string {
    if (ms === null) return '—';
    const d: Date = new Date(ms);
    const p = (n: number): string => n < 10 ? `0${n}` : `${n}`;
    return `${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
  }

  private statusLabel(t: AgentCronTask): string {
    if (t.lastStatus === 'Running') return '运行中';
    if (t.lastStatus === 'Queued') return '已排队';
    if (t.lastStatus === 'Failed') return '上次失败';
    if (t.lastStatus === 'Cancelled') return '本轮已取消';
    if (t.lastStatus === 'Suspend') return '已停止';
    if (t.lastStatus === 'Succeeded') return '上次成功';
    return '';
  }

  private isRunning(t: AgentCronTask): boolean {
    return t.lastStatus === 'Running';
  }

  @Builder
  private CloudProactiveCard(): void {
    if (this.gatewayConnection === null) {
      NavRow({
        label: '云端主动巡检与心跳',
        valueText: '未配对',
        desc: '配对 Mac Gateway 后可在此配置云端心跳检查间隔、静默时段与每日节制上限',
        showChevron: true,
        isLast: true,
        onRowClick: (): void => { router.pushUrl({ url: 'pages/SettingMacGatewayPage' }); },
      })
    } else if (this.proactiveUnsupported) {
      NavRow({
        label: '云端主动巡检与心跳',
        desc: '当前网关版本尚未开放心跳配置',
        showChevron: false,
        isLast: true,
      })
    } else if (this.proactiveSummary === null) {
      NavRow({
        label: this.proactiveLoading ? '正在读取云端心跳配置…' : '点击读取云端心跳配置',
        showChevron: false,
        isLast: true,
        onRowClick: (): void => { this.refreshProactiveSummary(); },
      })
    } else {
      NavRow({
        label: '云端心跳间隔',
        valueText: formatHeartbeatIntervalLabel(this.proactiveSummary.restraint.heartbeatIntervalMinutes),
        desc: '30 分钟为推荐巡检间隔；有变化才会在「动态」便签墙留言',
        linkText: this.proactiveLoading ? '刷新中…' : '刷新',
        showChevron: false,
        onRowClick: (): void => { this.refreshProactiveSummary(); },
      })
      Flex({ wrap: FlexWrap.Wrap, justifyContent: FlexAlign.Start }) {
        ForEach(HEARTBEAT_INTERVAL_PRESETS.slice(), (minutes: number): void => {
          Text(minutes === 0
            ? '关闭'
            : (minutes === HEARTBEAT_RECOMMENDED_INTERVAL_MINUTES
              ? '30分 · 推荐'
              : (minutes >= 60 ? `${minutes / 60}小时` : `${minutes}分`)))
            .fontSize(12.5)
            .fontWeight(this.proactiveSummary?.restraint.heartbeatIntervalMinutes === minutes
              ? FontWeight.Medium : FontWeight.Normal)
            .fontColor(this.proactiveSummary?.restraint.heartbeatIntervalMinutes === minutes
              ? this.accentColorStore : INK2)
            .padding({ left: 10, right: 10, top: 6, bottom: 6 })
            .margin({ right: 8, bottom: 8 })
            .borderRadius(999)
            .backgroundColor(this.proactiveSummary?.restraint.heartbeatIntervalMinutes === minutes
              ? accentSoftBg(this.accentColorStore) : SURFACE2)
            .border({
              width: this.proactiveSummary?.restraint.heartbeatIntervalMinutes === minutes ? 1 : 0.75,
              color: this.proactiveSummary?.restraint.heartbeatIntervalMinutes === minutes
                ? this.accentColorStore : LINE,
            })
            .onClick((): void => {
              if (!this.proactiveSaving) {
                this.submitProactiveDraft({ heartbeatIntervalMinutes: minutes });
              }
            })
        }, (minutes: number): string => `cron-hb-${minutes}-${this.proactiveSummary?.restraint.heartbeatIntervalMinutes}`)
      }
      .width('100%')
      .padding({ left: 14, right: 14, top: 2, bottom: 6 })

      ToggleRow({
        label: '静默时段',
        desc: `${this.proactiveSummary.restraint.quietHoursStart}–${this.proactiveSummary.restraint.quietHoursEnd}（静默期不打扰）`,
        checked: this.proactiveSummary.restraint.quietHoursEnabled,
        onToggle: (): void => {
          if (!this.proactiveSaving && this.proactiveSummary !== null) {
            this.submitProactiveDraft({ quietHoursEnabled: !this.proactiveSummary.restraint.quietHoursEnabled });
          }
        },
      })

      if (this.proactiveSummary.restraint.autoReactionsSupportedByServer) {
        ToggleRow({
          label: 'Agent 自动气泡表情',
          desc: '允许 Amber 在已结束的云端对话中回应表情',
          checked: this.proactiveSummary.restraint.autoReactionsEnabled,
          onToggle: (): void => {
            if (!this.proactiveSaving && this.proactiveSummary !== null) {
              this.submitProactiveDraft({ autoReactionsEnabled: !this.proactiveSummary.restraint.autoReactionsEnabled });
            }
          },
        })
      }

      NavRow({
        label: '更多节制设置',
        valueText: this.proactiveAdvancedExpanded
          ? '收起'
          : `每日上限 ${this.proactiveSummary.restraint.heartbeatMaxDeliveriesPerDay} 次`,
        desc: '自定义间隔、今日巡检用量与每日上限',
        showChevron: true,
        isLast: !this.proactiveAdvancedExpanded,
        onRowClick: (): void => {
          this.proactiveAdvancedExpanded = !this.proactiveAdvancedExpanded;
        },
      })

      if (this.proactiveAdvancedExpanded) {
        Row({ space: 8 }) {
          TextInput({ text: this.customHeartbeatMinutesDraft, placeholder: '自定义间隔 15–1440 分钟' })
            .type(InputType.Number)
            .layoutWeight(1)
            .onChange((value: string): void => { this.customHeartbeatMinutesDraft = value; })
          Button(this.proactiveSaving ? '保存中…' : '应用')
            .enabled(!this.proactiveSaving && this.customHeartbeatMinutesDraft.trim().length > 0)
            .onClick((): void => { this.saveCustomHeartbeatInterval(); })
        }
        .width('100%')
        .padding({ left: 14, right: 14, top: 4, bottom: 8 })

        NavRow({
          label: '今日巡检用量',
          valueText: `检查 ${this.proactiveSummary.restraint.heartbeatDigsToday}/${this.proactiveSummary.restraint.heartbeatMaxDigsPerDay}`,
          desc: `Token ${this.proactiveSummary.restraint.heartbeatTokensUsedToday}/${this.proactiveSummary.restraint.heartbeatMaxTokensPerDay} · 留言 ${this.proactiveSummary.restraint.heartbeatDeliveriesToday}/${this.proactiveSummary.restraint.heartbeatMaxDeliveriesPerDay}`,
          showChevron: false,
        })

        Column({ space: 8 }) {
          Row({ space: 8 }) {
            Column({ space: 2 }) {
              Text('检查上限').fontSize(11).fontColor(INK3)
              TextInput({ text: this.maxDigsDraft })
                .type(InputType.Number)
                .onChange((v: string): void => { this.maxDigsDraft = v; })
            }.layoutWeight(1).alignItems(HorizontalAlign.Start)

            Column({ space: 2 }) {
              Text('Token 上限').fontSize(11).fontColor(INK3)
              TextInput({ text: this.maxTokensDraft })
                .type(InputType.Number)
                .onChange((v: string): void => { this.maxTokensDraft = v; })
            }.layoutWeight(1).alignItems(HorizontalAlign.Start)

            Column({ space: 2 }) {
              Text('留言上限').fontSize(11).fontColor(INK3)
              TextInput({ text: this.maxDeliveriesDraft })
                .type(InputType.Number)
                .onChange((v: string): void => { this.maxDeliveriesDraft = v; })
            }.layoutWeight(1).alignItems(HorizontalAlign.Start)
          }
          .width('100%')

          Row() {
            Text(`时区 ${this.proactiveSummary.restraint.zoneId}`)
              .fontSize(11)
              .fontColor(INK3)
              .layoutWeight(1)
            Button(this.proactiveSaving ? '保存中…' : '保存上限')
              .enabled(!this.proactiveSaving)
              .onClick((): void => { this.saveHeartbeatDailyCaps(); })
          }
          .width('100%')
          .alignItems(VerticalAlign.Center)
        }
        .width('100%')
        .padding({ left: 14, right: 14, top: 4, bottom: 12 })
      }
    }
  }

  @Builder
  private taskRow(t: AgentCronTask, isLast: boolean): void {
    Column() {
      Row() {
        SubAgentAvatar({
          subagentId: this.cronHelperIdentity(t).avatarIdentity,
          name: this.cronHelperIdentity(t).displayName,
          avatarSize: 32,
          status: this.isRunning(t) ? 'running' : '',
        }).margin({ right: 12 })
        Column() {
          Row() {
            Text(t.title)
              .fontSize(BODY).fontWeight(600).lineHeight(TEXT_STYLES.body.lineHeight)
              .fontFamily(FONT_SANS_SEMIBOLD).fontColor(INK)
              .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
            Stack({ alignContent: Alignment.Start }) {
              Column()
                .width(42).height(24).borderRadius(99)
                .backgroundColor(this.executionAvailable && t.enabled ? this.accentColorStore : LINE2)
              Column()
                .width(20).height(20).borderRadius(10)
                .backgroundColor('#FFFFFF')
                .margin({ left: this.executionAvailable && t.enabled ? 22 : 2 })
                .animation({ duration: 150, curve: Curve.EaseOut })
            }
            .clip(true)
            .margin({ left: 12 })
            .opacity(this.executionAvailable ? 1 : 0.5)
            .onClick((): void => {
              if (!this.executionAvailable) return;
              const m: AgentCronManager | null = this.manager;
              if (m === null) return;
              m.updateTask(t.id, { enabled: !t.enabled })
                .then((): void => { this.reload(); })
                .catch((e: Error): void => {
                  promptAction.showToast({ message: e.message, duration: 1800 });
                });
            })
            .accessibilityText(this.executionAvailable && t.enabled ? '已开启' : '已关闭')
          }
          .width('100%')

          Text(t.prompt)
            .fontSize(BODY2).fontWeight(FontWeight.Normal).lineHeight(TEXT_STYLES.secondary.lineHeight)
            .fontFamily(FONT_SANS).fontColor(INK3).margin({ top: 4 })
            .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })

          if (t.lastError !== null && t.lastError.length > 0) {
            Text(t.lastError)
              .fontSize(MONO_SMALL).fontWeight(FontWeight.Normal).lineHeight(TEXT_STYLES.meta.lineHeight)
              .fontFamily(FONT_MONO).fontColor(ERROR).margin({ top: 4 })
              .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          }

          Row({ space: 6 }) {
            Text(this.cronHelperIdentity(t).displayName)
              .fontSize(11)
              .fontFamily(FONT_SANS_SEMIBOLD)
              .fontColor(INK2)
              .padding({ left: 7, right: 7, top: 2, bottom: 2 })
              .borderRadius(999)
              .backgroundColor(SURFACE2)
              .maxLines(1)
            Text(this.targetBotBadge(t))
              .fontSize(11)
              .fontFamily(FONT_SANS)
              .fontColor(this.accentColorStore)
              .padding({ left: 7, right: 7, top: 2, bottom: 2 })
              .borderRadius(999)
              .backgroundColor(accentSoftBg(this.accentColorStore))
              .maxLines(1)
            Text(`下次 ${this.fmtTime(t.nextRunAtMs)}`)
              .fontSize(11.5)
              .fontFamily(FONT_SANS)
              .fontColor(INK3)
              .maxLines(1)
            if (this.statusLabel(t).length > 0) {
              Text(`· ${this.statusLabel(t)}`)
                .fontSize(11.5)
                .fontFamily(FONT_SANS)
                .fontWeight(FontWeight.Medium)
                .fontColor(t.lastStatus === 'Failed' ? ERROR : INK3)
                .maxLines(1)
            }
          }
          .margin({ top: 4 })
          .alignItems(VerticalAlign.Center)

          Row() {
            Row() {
              Text(t.cronExpression)
                .fontSize(MONO_SMALL).fontWeight(FontWeight.Normal).lineHeight(TEXT_STYLES.meta.lineHeight)
                .fontFamily(FONT_MONO).fontColor(INK4)
                .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
            }
            .layoutWeight(1).clip(true).alignItems(VerticalAlign.Center)
            if (this.isRunning(t)) {
              Text('停止本轮')
                .fontSize(MONO_SMALL).fontWeight(FontWeight.Medium).lineHeight(TEXT_STYLES.meta.lineHeight)
                .fontFamily(FONT_MONO).fontColor(ERROR)
                .padding({ left: 8, right: 8, top: 6, bottom: 6 })
                .accessibilityText('停止本轮生成')
                .onClick((): void => {
                  const m: AgentCronManager | null = this.manager;
                  if (m === null) return;
                  m.cancelRun(t.id).then((stopped: boolean): void => {
                    promptAction.showToast({
                      message: stopped ? '已停止本轮生成' : '当前没有在跑的运行', duration: 1500,
                    });
                    this.reload();
                  }).catch((e: Error): void => {
                    promptAction.showToast({ message: e.message, duration: 1800 });
                  });
                })
            }
            Row() {
              Icon({
                name: 'retry', iconSize: 15,
                color: this.executionAvailable && !this.isRunning(t) ? INK3 : INK4,
              })
            }
            .width(44).height(44)
            .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)
            .accessibilityText('立即运行')
            .onClick((): void => {
              if (!this.executionAvailable) {
                promptAction.showToast({
                  message: '当前 Harmony 版本暂不支持 Cron 执行', duration: 1800,
                });
                return;
              }
              if (this.isRunning(t)) {
                promptAction.showToast({ message: '任务正在运行', duration: 1500 });
                return;
              }
              const m: AgentCronManager | null = this.manager;
              if (m === null) return;
              m.runTaskNow(t.id).then((ok: boolean): void => {
                promptAction.showToast({ message: ok ? '已触发运行' : '运行失败', duration: 1500 });
                this.reload();
              }).catch((e: Error): void => {
                promptAction.showToast({ message: e.message, duration: 1800 });
              });
            })
            Row() {
              Icon({ name: 'trash', iconSize: 15, color: ERROR })
            }
            .width(44).height(44)
            .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)
            .margin({ left: 2 })
            .accessibilityText('删除定时任务')
            .onClick((): void => {
              const m: AgentCronManager | null = this.manager;
              if (m === null) return;
              AlertDialog.show({
                title: '删除定时任务',
                message: this.isRunning(t)
                  ? `删除「${t.title}」？正在运行的生成也会被停止，且不再排下一周期。`
                  : `删除「${t.title}」？`,
                primaryButton: { value: '取消', action: (): void => {} },
                secondaryButton: { value: '删除', fontColor: ERROR, action: (): void => {
                  m.deleteTask(t.id).then((): void => { this.reload(); })
                    .catch((e: Error): void => {
                      promptAction.showToast({ message: e.message, duration: 1800 });
                    });
                } },
              });
            })
          }
          .width('100%').margin({ top: 2 })
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)
      .constraintSize({ minHeight: 64 })
      .padding({ left: 16, right: 16, top: 12, bottom: 12 })
      .backgroundColor(this.pressedTask === t.id ? SURFACE2 : Color.Transparent)
      .onTouch((e: TouchEvent): void => {
        if (e.type === TouchType.Down) this.pressedTask = t.id;
        else if (e.type === TouchType.Up || e.type === TouchType.Cancel) this.pressedTask = '';
      })
      if (!isLast) {
        PaperSeparator()
      }
    }
    .width('100%')
  }

  build(): void {
    Column() {
      // 主题纪元重挂载(勿拆):epoch 变化 → 整页子树销毁重建,全量重读令牌
      ForEach([this.themeEpoch], (_e: number): void => {
        PageTitleBar({ title: '主动任务与定时' })

        Scroll() {
          Column() {
            PlainSection({ label: '云端主动巡检与心跳' })
            CardGroup({ radius: 18, stroke: true, content: (): void => { this.CloudProactiveCard(); } })
              .margin({ left: 16, right: 16 })
            FooterNote({ text: '主动提醒与巡检结论会自动沉淀到聊天底栏「动态」便签墙，这里统一管理开关与频率。' })

            SectionHeader({ label: '本机定时任务' })
            if (!this.executionAvailable) {
              Text('当前 Harmony 版本暂不支持后台执行。已有任务仅供查看，不能启用或立即运行。')
                .fontSize(BODY2).fontWeight(FontWeight.Normal).lineHeight(TEXT_STYLES.secondary.lineHeight)
                .fontFamily(FONT_SANS).fontColor(ERROR)
                .width('100%').padding({ left: 16, right: 16, top: 8, bottom: 8 })
            }

            if (this.loaded && this.tasks.length === 0) {
              Column() {
                Text('// 暂无本机定时任务')
                  .fontSize(META).fontWeight(FontWeight.Medium).lineHeight(TEXT_STYLES.meta.lineHeight)
                  .fontColor(INK3).fontFamily(FONT_MONO)
                Text('在对话中让 Amber 或专职 Bot 帮你创建定时任务，完成后结果会自动贴到「动态」便签墙')
                  .fontSize(BODY2).fontWeight(FontWeight.Normal).lineHeight(TEXT_STYLES.secondary.lineHeight)
                  .fontFamily(FONT_SANS).fontColor(INK4).margin({ top: 8 })
                  .textAlign(TextAlign.Center)
                  .padding({ left: 24, right: 24 })
              }
              .width('100%').padding({ top: 36, bottom: 24 }).alignItems(HorizontalAlign.Center)
            } else {
              ForEach(this.tasks, (t: AgentCronTask, idx: number): void => {
                this.taskRow(t, idx === this.tasks.length - 1);
              }, (t: AgentCronTask): string => t.id)
            }
            PageSpacer()
          }
          .width('100%')
        }
        .layoutWeight(1)
        .align(Alignment.TopStart)
      }, (e: number): string => `theme-${e}`)
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%').height('100%').backgroundColor(BG)
  }
}

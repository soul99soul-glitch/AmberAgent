// ChatStageHost — 折叠屏/宽屏右侧统一联动舞台宿主 + Muse 式人设伴生舞台 + 琥珀缝指示器
//
// 规格（遵循 unslop 原则）：
// - 并排舞台（inline，expanded >= 920vp）：SURFACE 背景，左缘 px2vp(1) LINE2 分隔线，无阴影
// - 浮层舞台（overlay，medium 600–919vp）：INK 8% 暗幕 + 右侧圆角 20vp + 柔和中性阴影
// - 人设伴生舞台（persona）：右上克制图钉/关闭 + 居中 92vp 大头像（右下 28vp 编辑铅笔）+ 名称与真实状态 + 3 段图标分段栏（任务/动态/产物）
// - 琥珀缝：舞台关闭且有未查看新信号时，窗口右缘 y=40% 显示 2×28vp 强调色实线（无呼吸/发光，热区 24×88vp）

import type {
  AmberPersonaMood,
  ConversationArtifactSource,
  ConversationRecap,
  ConversationRecapNode,
  NotesWallEntry,
  PersonaAvatarActivityKind,
  PersonalTodoItem,
  SandboxActivityUiState,
  SpecialistBot,
  TaskInboxProjection,
  UIMessagePartDocument,
  UIMessagePartTool,
} from '@amber/chat-domain';
import {
  DEFAULT_SPECIALIST_BOT_EMOJI, toolDisplayTitle, toolInputAsJson, toolInputDisplayTitle, toolStaticLabel,
} from '@amber/chat-domain';
import {
  ACCENT, BG, ERROR, HOME_GLASS_EDGE, HOME_GLASS_SHADOW, INK, INK2, INK3, INK4, LINE, LINE2,
  SIGNAL, SURFACE, SURFACE2, accentEdge, accentSoftBg,
} from '../../design/tokens.ets';
import { FONT_MONO, FONT_SANS } from '../../design/fonts.ets';
import type { StageMode } from '../../design/adaptive.ets';
import { ChatStageSession, type PersonaStageTab } from '../../platform_impl/chat/ChatStageSession.ets';
import { ChatCloudDialogueSession } from '../../platform_impl/chat/ChatCloudDialogueSession.ets';
import { ChatArtifactSession } from '../../platform_impl/chat/ChatArtifactSession.ets';
import { ChatRunDetailsSession } from '../../platform_impl/chat/ChatRunDetailsSession.ets';
import { AmberPersonaMedallion } from './AmberPersonaMedallion.ets';
import { AmberTaskCenterSheet } from './AmberTaskCenterSheet.ets';
import { AmberNotesWallSheet } from './AmberNotesWallSheet.ets';
import { ChatArtifactShelf } from '../ChatArtifactShelf.ets';
import { ChatRecapPanel } from '../ChatRecapPanel.ets';
import { SubAgentRunSheet } from '../SubAgentRunSheet.ets';
import { ChatCouncilRunSheet } from '../ChatCouncilRunSheet.ets';
import { ChatMessageToolPreviewSheet } from '../ChatMessageToolPreviewSheet.ets';
import { Icon } from '../ui/Icon.ets';

@Component
export struct ChatStageHost {
  @ObjectLink stage: ChatStageSession;
  @ObjectLink cloudDialogue: ChatCloudDialogueSession;
  @ObjectLink artifacts: ChatArtifactSession;
  @ObjectLink runDetails: ChatRunDetailsSession;
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('statusBarHeight') statusBarHeight: number = 44;
  @StorageProp('navBarHeight') navBarHeight: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('reduceMotion') reduceMotion: boolean = false;
  @Prop stageMode: StageMode = 'sheet';
  @Prop stageWidth: number = 380;
  @Prop taskInbox: TaskInboxProjection;
  @Prop unreadNotesCount: number = 0;
  @Prop artifactCount: number = 0;
  @Prop recap: ConversationRecap | null = null;
  @Prop recapLoading: boolean = false;
  @Prop recapError: string = '';
  @Prop recapStale: boolean = false;
  @Prop turnStepsTitle: string = '';
  @Prop turnStepsTools: UIMessagePartTool[] = [];
  @Prop turnStepsReasoning: string[] = [];
  @Prop agentDisplayName: string = 'Amber';
  @Prop agentSoulIsDefault: boolean = true;
  @Prop activeSpecialistBot: SpecialistBot | null = null;
  @Prop sending: boolean = false;
  @Prop mood: AmberPersonaMood = 'idle';
  @Prop personaActivity: PersonaAvatarActivityKind = 'idle';
  @Prop personaStatusText: string = '本机';
  @Prop personaIsLocal: boolean = true;
  @Prop modalOverlayOpen: boolean = false;

  onClose: () => void = (): void => {};
  onBackToArtifactShelf: () => void = (): void => {};
  onTogglePin: () => void = (): void => {};
  onOpenFromSeam: () => void = (): void => {};
  onOpenPersonaEditor: () => void = (): void => {};
  onSelectPersonaTab: (tab: PersonaStageTab) => void = (_tab: PersonaStageTab): void => {};
  onJumpToConversation: (conversationId: string) => void = (_id: string): void => {};
  onDelegateSuggestion: (item: PersonalTodoItem) => void = (_item: PersonalTodoItem): void => {};
  onOpenProactiveSettings: () => void = (): void => {};
  onContinueNoteInChat: (entry: NotesWallEntry) => void = (_entry: NotesWallEntry): void => {};
  onDraft: (text: string) => void = (_text: string): void => {};
  onRunMiniApp: (appId: string) => void = (_appId: string): void => {};
  onRefreshRecap: () => void = (): void => {};
  onLocateRecapNode: (node: ConversationRecapNode) => void = (_node: ConversationRecapNode): void => {};
  onOpenToolFromTurnSteps: (tool: UIMessagePartTool) => void = (_tool: UIMessagePartTool): void => {};

  private stageTitle(): string {
    if (this.stage.content === 'tasks') return '任务';
    if (this.stage.content === 'notes') return '动态';
    if (this.stage.content === 'recap') return '对话回顾';
    if (this.stage.content === 'artifacts' || (this.stage.content === 'persona' && this.stage.personaTab === 'artifacts')) {
      if (this.stage.artifactSubKind === 'document') {
        return this.artifacts.documentPreviewTitle.trim().length > 0 ? this.artifacts.documentPreviewTitle : '文档预览';
      }
      if (this.stage.artifactSubKind === 'diff') {
        return this.artifacts.artifactDiffTitle.trim().length > 0 ? this.artifacts.artifactDiffTitle : '版本对比';
      }
      return '产物';
    }
    if (this.stage.content === 'run') {
      if (this.stage.runSubKind === 'council') return '模型议会';
      if (this.stage.runSubKind === 'subagent') return '子代理运行';
      if (this.stage.runSubKind === 'tool') return '工具详情';
      if (this.stage.runSubKind === 'sandbox') return '执行沙盒';
      return this.turnStepsTitle.trim().length > 0 ? this.turnStepsTitle : '本轮步骤明细';
    }
    return '';
  }

  private stageSecondaryMeta(): string {
    if (this.stage.content === 'tasks') {
      const activeCount: number = this.taskInbox.activeItems.length;
      if (activeCount > 0) return `${activeCount} 进行中`;
      return this.taskInbox.suggestedItems.length > 0 ? `${this.taskInbox.suggestedItems.length} 建议` : '';
    }
    if (this.stage.content === 'notes') {
      return this.unreadNotesCount > 0 ? `${this.unreadNotesCount} 未读` : '';
    }
    if (this.stage.content === 'artifacts' && this.stage.artifactSubKind === 'shelf') {
      return this.artifactCount > 0 ? `${this.artifactCount}` : '';
    }
    if (this.stage.content === 'recap' && this.recap !== null && this.recap.nodes.length > 0) {
      return `${this.recap.nodes.length} 节点`;
    }
    return '';
  }

  private canNavigateBackToShelf(): boolean {
    return (this.stage.content === 'artifacts'
      || (this.stage.content === 'persona' && this.stage.personaTab === 'artifacts'))
      && (this.stage.artifactSubKind === 'document' || this.stage.artifactSubKind === 'diff');
  }

  private toolStepDisplayTitle(part: UIMessagePartTool): string {
    if (part.toolName === 'send_to_chat') return toolDisplayTitle(part);
    try {
      const inputObj = toolInputAsJson(part);
      const dt: string | null = toolInputDisplayTitle(inputObj);
      if (dt !== null && dt.length > 0) return dt;
      const st: string | null = toolStaticLabel(part.toolName, inputObj);
      if (st !== null && st.length > 0) return st;
    } catch (_e) {}
    return toolStaticLabel(part.toolName) ?? part.toolName;
  }

  private stageTransition(): TransitionEffect {
    if (this.reduceMotion) {
      return TransitionEffect.OPACITY.animation({ duration: 140, curve: Curve.EaseOut });
    }
    return TransitionEffect.OPACITY
      .combine(TransitionEffect.translate({ x: this.stageWidth }))
      .animation({ duration: 280, curve: Curve.FastOutSlowIn });
  }

  @Builder
  private PinAndCloseControls(btnSize: number): void {
    Row({ space: 8 }) {
      // 仅 expanded 并排态提供克制图钉（固定/取消固定常驻舞台）
      if (this.stageMode === 'inline') {
        Row() {
          Icon({
            name: this.stage.pinnedOnExpanded ? 'pin_fill' : 'pin',
            iconSize: 15,
            color: this.stage.pinnedOnExpanded ? this.accentColorStore : INK2,
          })
        }
        .width(btnSize)
        .height(btnSize)
        .borderRadius(999)
        .backgroundColor(this.stage.pinnedOnExpanded ? accentSoftBg(this.accentColorStore) : SURFACE2)
        .border({
          width: this.stage.pinnedOnExpanded ? 0.75 : 0,
          color: this.stage.pinnedOnExpanded ? accentEdge(this.accentColorStore) : Color.Transparent,
        })
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .accessibilityText(this.stage.pinnedOnExpanded ? '取消固定右侧舞台' : '固定右侧舞台')
        .onClick((): void => { this.onTogglePin(); })
      }

      Row() {
        Icon({ name: 'close', iconSize: 15, color: INK2 })
      }
      .width(btnSize)
      .height(btnSize)
      .borderRadius(999)
      .backgroundColor(SURFACE2)
      .justifyContent(FlexAlign.Center)
      .alignItems(VerticalAlign.Center)
      .accessibilityText('关闭右侧舞台')
      .onClick((): void => { this.onClose(); })
    }
    .alignItems(VerticalAlign.Center)
  }

  @Builder
  private StageHeader(): void {
    Column() {
      Row({ space: 8 }) {
        if (this.canNavigateBackToShelf()) {
          Row({ space: 2 }) {
            Icon({ name: 'chevron_left', iconSize: 15, color: this.accentColorStore })
            Text('列表')
              .fontSize(13)
              .fontFamily(FONT_SANS)
              .fontWeight(FontWeight.Medium)
              .fontColor(this.accentColorStore)
          }
          .height(32)
          .padding({ left: 4, right: 8 })
          .borderRadius(8)
          .alignItems(VerticalAlign.Center)
          .onClick((): void => { this.onBackToArtifactShelf(); })
        }

        Row({ space: 8 }) {
          Text(this.stageTitle())
            .fontSize(17)
            .fontFamily(FONT_SANS)
            .fontWeight(FontWeight.Medium)
            .fontColor(INK)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .constraintSize({ maxWidth: 180 })

          if (this.stageSecondaryMeta().length > 0) {
            Text(this.stageSecondaryMeta())
              .fontSize(13)
              .fontFamily(FONT_MONO)
              .fontColor(INK3)
              .maxLines(1)
          }
        }
        .layoutWeight(1)
        .alignItems(VerticalAlign.Center)

        // 至多一个上下文操作
        if (this.stage.content === 'notes') {
          Row() {
            Icon({ name: 'gear', iconSize: 16, color: INK2 })
          }
          .width(34)
          .height(34)
          .borderRadius(999)
          .backgroundColor(SURFACE2)
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .accessibilityText('主动任务与定时设置')
          .onClick((): void => { this.onOpenProactiveSettings(); })
        } else if (this.stage.content === 'recap') {
          Row() {
            Icon({ name: 'retry', iconSize: 16, color: this.recapLoading ? INK3 : this.accentColorStore })
          }
          .width(34)
          .height(34)
          .borderRadius(999)
          .backgroundColor(SURFACE2)
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .enabled(!this.recapLoading)
          .accessibilityText('刷新回顾')
          .onClick((): void => { this.onRefreshRecap(); })
        }

        this.PinAndCloseControls(34)
      }
      .width('100%')
      .height(52)
      .padding({ left: 20, right: 16 })
      .margin({ top: this.statusBarHeight + 4 })
      .alignItems(VerticalAlign.Center)

      Divider().color(LINE).strokeWidth(0.5)
    }
    .width('100%')
  }

  @Builder
  private PersonaAvatarHero(): void {
    Stack({ alignContent: Alignment.TopEnd }) {
      Column() {
        // 92vp 大圆形头像 + 右下 28vp 编辑铅笔圆钮（100×100 完整容纳 92+8vp 外环，对齐 4vp 网格）
        Stack({ alignContent: Alignment.BottomEnd }) {
          Stack({ alignContent: Alignment.Center }) {
            if (this.activeSpecialistBot !== null) {
              Stack({ alignContent: Alignment.Center }) {
                Text(this.activeSpecialistBot.avatarEmoji.trim().length > 0
                  ? this.activeSpecialistBot.avatarEmoji.trim()
                  : DEFAULT_SPECIALIST_BOT_EMOJI)
                  .fontSize(40)
                  .maxLines(1)
              }
              .width(92)
              .height(92)
              .borderRadius(999)
              .backgroundColor(BG)
              .border({ width: 1, color: LINE2 })
            } else {
              AmberPersonaMedallion({
                medallionSize: 92,
                displayName: this.agentDisplayName,
                isDefault: this.agentSoulIsDefault,
                sending: this.sending,
                mood: this.mood,
                activity: this.personaActivity,
                sheetOpen: this.modalOverlayOpen,
              })
            }
          }
          .width(100)
          .height(100)

          Row() {
            Icon({ name: 'hi_pencil', iconSize: 13, color: INK2 })
          }
          .width(28)
          .height(28)
          .margin({ right: 2, bottom: 2 })
          .borderRadius(14)
          .backgroundColor(SURFACE)
          .border({ width: 1, color: HOME_GLASS_EDGE })
          .shadow({ radius: 6, color: HOME_GLASS_SHADOW, offsetY: 1 })
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .accessibilityText(this.activeSpecialistBot !== null ? '编辑专职助手' : '编辑形象与人设')
          .onClick((): void => { this.onOpenPersonaEditor(); })
        }
        .width(100)
        .height(100)
        .onClick((): void => { this.onOpenPersonaEditor(); })

        Text(this.agentDisplayName.trim().length > 0 ? this.agentDisplayName.trim() : 'Amber')
          .fontSize(19)
          .fontFamily(FONT_SANS)
          .fontWeight(FontWeight.Medium)
          .fontColor(INK)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .margin({ top: 8 })

        Row({ space: 6 }) {
          Column()
            .width(7)
            .height(7)
            .borderRadius(999)
            .backgroundColor(this.sending ? this.accentColorStore : (this.personaIsLocal ? SIGNAL : INK3))
          Text(this.personaStatusText)
            .fontSize(12.5)
            .fontFamily(FONT_SANS)
            .fontColor(INK2)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
        }
        .margin({ top: 4 })
        .alignItems(VerticalAlign.Center)
      }
      .width('100%')
      .padding({ top: 10, bottom: 12, left: 20, right: 20 })
      .alignItems(HorizontalAlign.Center)

      // 右上角克制图钉 + 关闭钮，与头像顶部共享留白，适配 Pura X Max 665vp 高度
      Row() {
        this.PinAndCloseControls(32)
      }
      .padding({ right: 16, top: 4 })
    }
    .width('100%')
    .margin({ top: this.statusBarHeight + 6 })
  }

  private personaSegmentCount(tab: PersonaStageTab): number {
    if (tab === 'tasks') return this.taskInbox.badgeCount;
    if (tab === 'notes') return this.unreadNotesCount;
    return this.artifactCount;
  }

  @Builder
  private PersonaSegmentChip(tab: PersonaStageTab, iconName: string, label: string): void {
    Row({ space: 5 }) {
      Icon({
        name: iconName,
        iconSize: 14,
        color: this.stage.personaTab === tab ? INK : INK2,
      })
      Text(label)
        .fontSize(12.5)
        .fontFamily(FONT_SANS)
        .fontWeight(this.stage.personaTab === tab ? FontWeight.Medium : FontWeight.Normal)
        .fontColor(this.stage.personaTab === tab ? INK : INK2)
        .maxLines(1)
      if (this.personaSegmentCount(tab) > 0) {
        Text(`${this.personaSegmentCount(tab) > 99 ? '99+' : this.personaSegmentCount(tab)}`)
          .fontSize(11)
          .fontFamily(FONT_MONO)
          .fontColor(this.stage.personaTab === tab ? this.accentColorStore : INK3)
          .maxLines(1)
      }
    }
    .layoutWeight(1)
    .height('100%')
    .borderRadius(9)
    .backgroundColor(this.stage.personaTab === tab ? SURFACE : Color.Transparent)
    .border({
      width: this.stage.personaTab === tab ? 0.75 : 0,
      color: this.stage.personaTab === tab ? LINE : Color.Transparent,
    })
    .justifyContent(FlexAlign.Center)
    .alignItems(VerticalAlign.Center)
    .onClick((): void => { this.onSelectPersonaTab(tab); })
    .accessibilityText(`切换到${label}`)
  }

  @Builder
  private PersonaSegmentedBar(): void {
    Column() {
      Column({ space: 8 }) {
        Row({ space: 2 }) {
          this.PersonaSegmentChip('tasks', 'check_circle', '任务')
          this.PersonaSegmentChip('notes', 'bell', '动态')
          this.PersonaSegmentChip('artifacts', 'box', '产物')
        }
        .width('100%')
        .height(36)
        .padding(3)
        .borderRadius(12)
        .backgroundColor(SURFACE2)
        .border({ width: 0.75, color: LINE })
        .alignItems(VerticalAlign.Center)
      }
      .width('100%')
      .padding({ left: 16, right: 16, bottom: 10 })

      Divider().color(LINE).strokeWidth(0.5)
    }
    .width('100%')
  }

  @Builder
  private ArtifactSubDetailHeader(): void {
    Row({ space: 8 }) {
      Row({ space: 2 }) {
        Icon({ name: 'chevron_left', iconSize: 15, color: this.accentColorStore })
        Text('列表')
          .fontSize(13)
          .fontFamily(FONT_SANS)
          .fontWeight(FontWeight.Medium)
          .fontColor(this.accentColorStore)
      }
      .height(32)
      .padding({ left: 4, right: 8 })
      .borderRadius(8)
      .alignItems(VerticalAlign.Center)
      .onClick((): void => { this.onBackToArtifactShelf(); })

      Text(this.stageTitle())
        .fontSize(14.5)
        .fontFamily(FONT_SANS)
        .fontWeight(FontWeight.Medium)
        .fontColor(INK)
        .layoutWeight(1)
        .maxLines(1)
        .textOverflow({ overflow: TextOverflow.Ellipsis })
    }
    .width('100%')
    .padding({ left: 16, right: 16, top: 8, bottom: 4 })
    .alignItems(VerticalAlign.Center)
  }

  @Builder
  private ArtifactShelfEmbedded(): void {
    ChatArtifactShelf({
      artifacts: this.artifacts.shelfArtifacts,
      embeddedInStage: true,
      onDismiss: (): void => { this.onClose(); },
      onOpenDocument: (part: UIMessagePartDocument): void => {
        this.artifacts.openDocumentPreview(part);
        this.stage.openArtifact('document', true);
      },
      onOpenDiff: (name: string): void => {
        this.artifacts.openArtifactDiff(name).catch((): void => {});
        if (this.artifacts.artifactDiffOpen) this.stage.openArtifact('diff', true);
      },
      onRunMiniApp: (appId: string): void => { this.onRunMiniApp(appId); },
      onSource: (source: ConversationArtifactSource): void => {
        this.artifacts.openArtifactSource(source).catch((): void => {});
      },
      onAction: (prompt: string): void => { this.onDraft(prompt); },
    })
      .layoutWeight(1)
      .width('100%')
  }

  @Builder
  private PersonaStageContent(): void {
    Column() {
      this.PersonaAvatarHero()
      this.PersonaSegmentedBar()

      if (this.stage.personaTab === 'tasks') {
        AmberTaskCenterSheet({
          inbox: this.taskInbox,
          embeddedInStage: true,
          onBackToChat: (): void => { this.onClose(); },
          onJumpToConversation: (id: string): void => { this.onJumpToConversation(id); },
          onDelegateSuggestion: (item: PersonalTodoItem): void => { this.onDelegateSuggestion(item); },
        })
          .layoutWeight(1)
          .width('100%')
      } else if (this.stage.personaTab === 'notes') {
        AmberNotesWallSheet({
          cloudDialogue: this.cloudDialogue,
          embeddedInStage: true,
          onBackToChat: (): void => { this.onClose(); },
          onOpenProactiveSettings: (): void => { this.onOpenProactiveSettings(); },
          onContinueInChat: (entry: NotesWallEntry): void => { this.onContinueNoteInChat(entry); },
        })
          .layoutWeight(1)
          .width('100%')
      } else {
        if (this.stage.artifactSubKind === 'document') {
          this.ArtifactSubDetailHeader()
          this.DocumentPreviewBody()
        } else if (this.stage.artifactSubKind === 'diff') {
          this.ArtifactSubDetailHeader()
          this.ArtifactDiffBody()
        } else {
          this.ArtifactShelfEmbedded()
        }
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(SURFACE)
  }

  @Builder
  private DocumentPreviewBody(): void {
    Scroll() {
      Text(this.artifacts.documentPreviewText)
        .fontSize(14.5)
        .fontFamily(FONT_SANS)
        .fontColor(INK)
        .lineHeight(22)
        .copyOption(CopyOptions.InApp)
        .width('100%')
    }
    .width('100%')
    .layoutWeight(1)
    .align(Alignment.TopStart)
    .padding({ left: 20, right: 20, top: 12, bottom: 20 + this.navBarHeight })
  }

  @Builder
  private ArtifactDiffBody(): void {
    Scroll() {
      Text(this.artifacts.artifactDiffText)
        .fontSize(13)
        .fontFamily(FONT_MONO)
        .fontColor(INK)
        .lineHeight(20)
        .copyOption(CopyOptions.InApp)
        .width('100%')
    }
    .width('100%')
    .layoutWeight(1)
    .align(Alignment.TopStart)
    .padding({ left: 20, right: 20, top: 12, bottom: 20 + this.navBarHeight })
  }

  @Builder
  private SandboxStageBody(timeline: SandboxActivityUiState[]): void {
    Column({ space: 12 }) {
      Row({ space: 8 }) {
        Column({ space: 2 }) {
          Text(this.runDetails.currentSandboxActivity(timeline)?.title ?? '执行沙盒')
            .fontSize(14)
            .fontWeight(FontWeight.Medium)
            .fontColor(INK)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Text(((): string => {
            const a: SandboxActivityUiState | null = this.runDetails.currentSandboxActivity(timeline);
            if (a === null) return '';
            return a.runtime.trim().length > 0 ? a.runtime : a.toolName;
          })())
            .fontSize(11)
            .fontFamily(FONT_MONO)
            .fontColor(INK3)
            .maxLines(1)
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        if ((this.runDetails.currentSandboxActivity(timeline)?.canCancel ?? false) && this.runDetails.sending()) {
          Text('中断')
            .fontSize(12)
            .fontColor(this.accentColorStore)
            .padding({ left: 10, right: 10, top: 6, bottom: 6 })
            .backgroundColor(SURFACE2)
            .borderRadius(8)
            .onClick((): void => { this.runDetails.requestStop(); })
        }

        if (timeline.length > 0) {
          Row({ space: 4 }) {
            Text('‹')
              .fontSize(15)
              .fontColor(this.runDetails.currentSandboxIndexOf(timeline) > 0 ? INK : INK4)
              .padding({ left: 6, right: 6 })
              .onClick((): void => {
                const idx: number = this.runDetails.currentSandboxIndexOf(timeline);
                if (idx > 0) this.runDetails.selectedSandboxIndex = idx - 1;
              })
            Text(this.runDetails.sandboxStepText(
              this.runDetails.currentSandboxActivity(timeline) ?? timeline[timeline.length - 1],
            ))
              .fontSize(12)
              .fontFamily(FONT_MONO)
              .fontColor(INK3)
            Text('›')
              .fontSize(15)
              .fontColor(
                this.runDetails.currentSandboxIndexOf(timeline) >= 0 &&
                this.runDetails.currentSandboxIndexOf(timeline) < timeline.length - 1 ? INK : INK4,
              )
              .padding({ left: 6, right: 6 })
              .onClick((): void => {
                const idx: number = this.runDetails.currentSandboxIndexOf(timeline);
                if (idx >= 0 && idx < timeline.length - 1) this.runDetails.selectedSandboxIndex = idx + 1;
              })
          }
          .alignItems(VerticalAlign.Center)
        }
      }
      .width('100%')
      .padding({ left: 14, right: 14, top: 10, bottom: 10 })
      .backgroundColor(BG)
      .borderRadius(12)
      .border({ width: 0.75, color: LINE })

      Scroll() {
        Column({ space: 10 }) {
          Text('调用内容').fontSize(11.5).fontColor(INK3).width('100%')
          Text(((): string => {
            const a: SandboxActivityUiState | null = this.runDetails.currentSandboxActivity(timeline);
            if (a === null) return '无内容';
            return a.inputPreview.trim().length > 0 ? a.inputPreview : a.title;
          })())
            .fontSize(12).fontFamily(FONT_MONO).fontColor(INK).width('100%')
            .padding(12).backgroundColor(SURFACE2).borderRadius(10)

          Text('调用结果').fontSize(11.5).fontColor(INK3).width('100%')
          Text(((): string => {
            const a: SandboxActivityUiState | null = this.runDetails.currentSandboxActivity(timeline);
            if (a === null) return '无输出';
            if (a.outputTail.trim().length > 0) return a.outputTail;
            if (a.status === 'running' || a.status === 'waiting_for_permission') return '等待工具返回输出…';
            return '无输出';
          })())
            .fontSize(12).fontFamily(FONT_MONO).fontColor(INK).width('100%')
            .padding(12).backgroundColor(SURFACE2).borderRadius(10)
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
      }
      .layoutWeight(1)
      .width('100%')
      .align(Alignment.TopStart)
    }
    .width('100%')
    .layoutWeight(1)
    .padding({ left: 20, right: 20, top: 12, bottom: 20 + this.navBarHeight })
  }

  @Builder
  private TurnStepsStageBody(): void {
    if (this.turnStepsTools.length === 0 && this.turnStepsReasoning.length === 0) {
      Column() {
        Text('暂无可查看的步骤明细')
          .fontSize(13)
          .fontColor(INK3)
      }
      .width('100%')
      .layoutWeight(1)
      .padding({ left: 20, right: 20, top: 16 })
      .alignItems(HorizontalAlign.Start)
    } else {
      Scroll() {
        Column({ space: 8 }) {
          ForEach(this.turnStepsReasoning, (reasoning: string): void => {
            Text(reasoning).fontSize(13).fontColor(INK2).lineHeight(20).width('100%')
          }, (_text: string, index: number): string => `stage-reasoning-${index}`)

          ForEach(this.turnStepsTools, (tool: UIMessagePartTool): void => {
            Row({ space: 10 }) {
              Column()
                .width(7)
                .height(7)
                .borderRadius(999)
                .backgroundColor(tool.approvalState.type === 'denied' ? ERROR : (tool.output.length > 0 ? SIGNAL : this.accentColorStore))
              Column({ space: 2 }) {
                Text(this.toolStepDisplayTitle(tool))
                  .fontSize(13.5)
                  .fontColor(INK)
                  .maxLines(1)
                  .textOverflow({ overflow: TextOverflow.Ellipsis })
                Text(tool.toolName)
                  .fontSize(11)
                  .fontFamily(FONT_MONO)
                  .fontColor(INK3)
                  .maxLines(1)
              }
              .layoutWeight(1)
              .alignItems(HorizontalAlign.Start)

              Text('查看 ›')
                .fontSize(12)
                .fontColor(this.accentColorStore)
            }
            .width('100%')
            .padding({ left: 14, right: 14, top: 10, bottom: 10 })
            .borderRadius(12)
            .backgroundColor(SURFACE2)
            .onClick((): void => { this.onOpenToolFromTurnSteps(tool); })
          }, (t: UIMessagePartTool): string => t.toolCallId)
        }
        .width('100%')
        .padding({ left: 20, right: 20, top: 12, bottom: 20 + this.navBarHeight })
      }
      .width('100%')
      .layoutWeight(1)
      .align(Alignment.TopStart)
    }
  }

  @Builder
  private StageBody(): void {
    if (this.stage.content === 'tasks') {
      AmberTaskCenterSheet({
        inbox: this.taskInbox,
        embeddedInStage: true,
        onBackToChat: (): void => { this.onClose(); },
        onJumpToConversation: (id: string): void => { this.onJumpToConversation(id); },
        onDelegateSuggestion: (item: PersonalTodoItem): void => { this.onDelegateSuggestion(item); },
      })
        .layoutWeight(1)
        .width('100%')
    } else if (this.stage.content === 'notes') {
      AmberNotesWallSheet({
        cloudDialogue: this.cloudDialogue,
        embeddedInStage: true,
        onBackToChat: (): void => { this.onClose(); },
        onOpenProactiveSettings: (): void => { this.onOpenProactiveSettings(); },
        onContinueInChat: (entry: NotesWallEntry): void => { this.onContinueNoteInChat(entry); },
      })
        .layoutWeight(1)
        .width('100%')
    } else if (this.stage.content === 'artifacts') {
      if (this.stage.artifactSubKind === 'document') {
        this.DocumentPreviewBody()
      } else if (this.stage.artifactSubKind === 'diff') {
        this.ArtifactDiffBody()
      } else {
        this.ArtifactShelfEmbedded()
      }
    } else if (this.stage.content === 'recap') {
      ChatRecapPanel({
        recap: this.recap,
        loading: this.recapLoading,
        error: this.recapError,
        stale: this.recapStale,
        embeddedInStage: true,
        onClose: (): void => { this.onClose(); },
        onRefresh: (): void => { this.onRefreshRecap(); },
        onLocate: (node: ConversationRecapNode): void => { this.onLocateRecapNode(node); },
        onNextStep: (text: string): void => { this.onDraft(text); },
      })
        .layoutWeight(1)
        .width('100%')
    } else if (this.stage.content === 'run') {
      if (this.stage.runSubKind === 'subagent') {
        SubAgentRunSheet({
          runId: this.runDetails.subAgentSheetRunId,
          tools: this.runDetails.subAgentSheetTools,
          liveText: this.runDetails.subAgentLiveText,
          onDismiss: (): void => { this.onClose(); },
        })
          .layoutWeight(1)
          .width('100%')
      } else if (this.stage.runSubKind === 'council') {
        ChatCouncilRunSheet({
          runId: this.runDetails.councilSheetRunId,
          tools: this.runDetails.councilSheetTools,
          onDismiss: (): void => { this.onClose(); },
        })
          .layoutWeight(1)
          .width('100%')
      } else if (this.stage.runSubKind === 'tool' && this.runDetails.toolPreviewPart !== null) {
        ChatMessageToolPreviewSheet({
          part: this.toolPreviewPart(this.runDetails.snapshotVersion),
          jevSubjectHash: this.runDetails.jevSubjectHash(
            this.toolPreviewPart(this.runDetails.snapshotVersion),
            this.runDetails.toolPreviewLocator ?? undefined,
          ),
          onDismiss: (): void => { this.onClose(); },
        })
          .layoutWeight(1)
          .width('100%')
      } else if (this.stage.runSubKind === 'sandbox') {
        this.SandboxStageBody(this.sandboxTimeline(this.runDetails.snapshotVersion))
      } else {
        this.TurnStepsStageBody()
      }
    }
  }

  private toolPreviewPart(_version: number): UIMessagePartTool {
    return this.runDetails.currentToolPreviewPart();
  }

  private sandboxTimeline(_version: number): SandboxActivityUiState[] {
    return this.runDetails.sandboxTimeline();
  }

  @Builder
  private StagePanelContent(): void {
    if (this.stage.content === 'persona') {
      this.PersonaStageContent()
    } else {
      Column() {
        this.StageHeader()
        this.StageBody()
      }
      .width('100%')
      .height('100%')
      .backgroundColor(SURFACE)
    }
  }

  @Builder
  private AmberSeam(): void {
    // 标志性细节「琥珀缝」：2×28vp 强调色实线，不发光、不呼吸，热区 24×88vp，点击或左滑摊开舞台
    Row() {
      Column()
        .width(2)
        .height(28)
        .borderRadius({ topLeft: 2, bottomLeft: 2 })
        .backgroundColor(this.accentColorStore)
    }
    .width(24)
    .height(88)
    .justifyContent(FlexAlign.End)
    .alignItems(VerticalAlign.Center)
    .position({ right: 0, top: '40%' })
    .translate({ y: -44 })
    .hitTestBehavior(HitTestMode.Default)
    .accessibilityText('有新产物或任务更新，轻点或左滑展开右侧舞台')
    .onClick((): void => { this.onOpenFromSeam(); })
    .gesture(
      PanGesture({ direction: PanDirection.Left, distance: 10 })
        .onActionEnd((event: GestureEvent): void => {
          if (event.offsetX <= -12) this.onOpenFromSeam();
        }),
    )
    .transition(TransitionEffect.OPACITY.animation({ duration: 140, curve: Curve.EaseOut }))
  }

  build(): void {
    if (this.stageMode === 'sheet') {
      Column().width(0).height(0)
    } else if (this.stage.isOpen()) {
      if (this.stageMode === 'inline') {
        // 并排舞台：靠右固定，左侧 1px 静默分隔线，无重投影
        Row() {
          Column()
            .width(this.getUIContext().px2vp(1))
            .height('100%')
            .backgroundColor(LINE2)
          Column() {
            this.StagePanelContent()
          }
          .layoutWeight(1)
          .height('100%')
        }
        .width(this.stageWidth)
        .height('100%')
        .backgroundColor(SURFACE)
        .position({ right: 0, top: 0 })
        .onClick((): void => {})
        .transition(this.stageTransition())
        .opacity(this.themeEpoch >= 0 ? 1 : 1)
      } else {
        // 浮层舞台（medium）：INK 8% 暗幕 + 右侧圆角 20vp + 柔和中性阴影
        Stack({ alignContent: Alignment.TopEnd }) {
          Column()
            .width('100%')
            .height('100%')
            .backgroundColor(INK)
            .opacity(0.08)
            .onClick((): void => { this.onClose(); })
            .transition(TransitionEffect.OPACITY.animation({
              duration: this.reduceMotion ? 140 : 240,
              curve: Curve.FastOutSlowIn,
            }))

          Column() {
            this.StagePanelContent()
          }
          .width(this.stageWidth)
          .height('100%')
          .backgroundColor(SURFACE)
          .borderRadius({ topLeft: 20, bottomLeft: 20 })
          .border({ width: { left: 0.75 }, color: LINE })
          .shadow({ radius: 24, color: HOME_GLASS_SHADOW, offsetX: -4, offsetY: 0 })
          .clip(true)
          .onClick((): void => {})
          .transition(this.stageTransition())
        }
        .width('100%')
        .height('100%')
        .opacity(this.themeEpoch >= 0 ? 1 : 1)
      }
    } else if (this.stage.unseenCount > 0) {
      this.AmberSeam()
    } else {
      Column().width(0).height(0)
    }
  }
}

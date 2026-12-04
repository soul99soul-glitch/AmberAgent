// AmberBottomModeBar — 底栏双态原位切换器
// - 静息态：黄金配重 3+1（[ 对话 | 任务 [N] | 动态 [N] ] + [ 本机 ⇄ 云端 ]）
// - 聚焦态：150ms 淡变切为写作元控制栏（[ 模型名 ] + [ 💭 思考强度 | 上下文环 ]）

import { formatContextTokens, formatTargetModelPillLabel } from '@amber/chat-domain';
import type { CloudExecutionTarget } from '@amber/chat-domain';
import {
  ACCENT, ACCENT_INK, BG_GLASS, ERROR, HOME_GLASS_EDGE, HOME_GLASS_SHADOW, INK, INK2, INK3, LINE,
  STATUS_AMBER, SURFACE, SURFACE2, accentEdge, accentSoftBg,
} from '../../design/tokens.ets';
import { FONT_MONO, FONT_SANS } from '../../design/fonts.ets';
import { ChatCloudDialogueSession } from '../../platform_impl/chat/ChatCloudDialogueSession.ets';
import { ChatModelContextSession } from '../../platform_impl/chat/ChatModelContextSession.ets';
import { AmberHostSwitcherPill } from './AmberHostSwitcherPill.ets';
import { Icon } from '../ui/Icon.ets';

export type BottomDockTab = 'chat' | 'tasks' | 'notes';

@Component
export struct AmberBottomModeBar {
  @ObjectLink cloudDialogue: ChatCloudDialogueSession;
  @ObjectLink modelContext: ChatModelContextSession;
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('appBackgrounded') appBackgrounded: boolean = false;
  @StorageProp('reduceMotion') reduceMotion: boolean = false;
  @Prop inputFocused: boolean = false;
  @Prop hasDraftText: boolean = false;
  @Prop @Watch('onActiveTabChange') activeTab: BottomDockTab = 'chat';
  @Prop attentionTaskCount: number = 0;
  @Prop runningTaskCount: number = 0;
  @Prop unreadNotesCount: number = 0;
  @Prop horizontalPadding: number = 20;
  @State private indicatorX: number = 0;
  @State private indicatorW: number = 48;
  @State private indicatorReady: boolean = false;
  private tabX: number[] = [0, 50, 100];
  private tabW: number[] = [48, 48, 48];
  private measuredTabs: boolean[] = [false, false, false];
  onSelectTab: (tab: BottomDockTab) => void = (_tab: BottomDockTab): void => {};
  onOpenGatewaySettings: () => void = (): void => {};

  private tabIndexOf(tab: BottomDockTab): number {
    if (tab === 'tasks') return 1;
    if (tab === 'notes') return 2;
    return 0;
  }

  private tabForIndex(index: number): BottomDockTab {
    if (index === 1) return 'tasks';
    if (index === 2) return 'notes';
    return 'chat';
  }

  private onActiveTabChange(): void {
    const idx: number = this.tabIndexOf(this.activeTab);
    if (!this.measuredTabs[idx]) return;
    const nextX: number = this.tabX[idx];
    const nextW: number = this.tabW[idx];
    if (!this.indicatorReady) {
      this.indicatorX = nextX;
      this.indicatorW = nextW;
      this.indicatorReady = true;
      return;
    }
    animateTo({ duration: this.reduceMotion ? 130 : 240, curve: Curve.FastOutSlowIn }, (): void => {
      this.indicatorX = nextX;
      this.indicatorW = nextW;
    });
  }

  private recordTabArea(tab: BottomDockTab, area: Area): void {
    const idx: number = this.tabIndexOf(tab);
    const x: number = Number(area.position.x);
    const w: number = Number(area.width);
    if (!Number.isFinite(x) || !Number.isFinite(w) || w <= 0) return;
    this.tabX[idx] = x;
    this.tabW[idx] = w;
    this.measuredTabs[idx] = true;
    if (this.activeTab === tab) {
      if (!this.indicatorReady) {
        this.indicatorX = x;
        this.indicatorW = w;
        this.indicatorReady = true;
      } else if (Math.abs(this.indicatorX - x) > 0.5 || Math.abs(this.indicatorW - w) > 0.5) {
        animateTo({ duration: this.reduceMotion ? 120 : 200, curve: Curve.FastOutSlowIn }, (): void => {
          this.indicatorX = x;
          this.indicatorW = w;
        });
      }
    }
  }

  private resolveTabByLocalX(localX: number): BottomDockTab {
    let bestIdx: number = 0;
    let bestDist: number = Number.MAX_VALUE;
    for (let i: number = 0; i < 3; i++) {
      const center: number = this.tabX[i] + this.tabW[i] * 0.5;
      const dist: number = Math.abs(localX - center);
      if (dist < bestDist) {
        bestDist = dist;
        bestIdx = i;
      }
    }
    return this.tabForIndex(bestIdx);
  }

  private badgeCountFor(tab: BottomDockTab): number {
    if (tab === 'tasks') return this.attentionTaskCount + this.runningTaskCount;
    if (tab === 'notes') return this.unreadNotesCount;
    return 0;
  }

  private activeTarget(): CloudExecutionTarget {
    if (this.cloudDialogue.uiTick < 0) return 'local';
    return this.cloudDialogue.activeExecutionTarget();
  }

  private shortModelTitle(): string {
    const target: CloudExecutionTarget = this.activeTarget();
    const cloudModelId: string = this.cloudDialogue.cloudConfig?.model.modelId ?? '';
    return formatTargetModelPillLabel(
      target,
      this.modelContext.modelLabel,
      cloudModelId,
      this.cloudDialogue.cloudConfigLoading,
    );
  }

  private isModelPillConfigured(): boolean {
    const target: CloudExecutionTarget = this.activeTarget();
    if (target === 'cloud') {
      return (this.cloudDialogue.cloudConfig?.model.modelId ?? '').trim().length > 0;
    }
    if (target === 'mac') return true;
    return this.modelContext.modelLabel.trim().length > 0;
  }

  private handleModelPillTap(): void {
    const target: CloudExecutionTarget = this.activeTarget();
    if (target === 'cloud') {
      this.cloudDialogue.openCloudModelMenu();
      return;
    }
    if (target === 'mac') {
      this.onOpenGatewaySettings();
      return;
    }
    this.modelContext.toggleModelMenu();
  }

  private reasoningLabel(): string {
    const level: string = this.modelContext.currentReasoningLevel.trim();
    if (level === 'low') return '轻思';
    if (level === 'medium') return '中思';
    if (level === 'high') return '深思';
    if (level === 'xhigh') return '极深';
    if (level === 'none' || level === 'off') return '关闭';
    return level.length > 0 ? level : '思考';
  }

  private cycleReasoningLevel(): void {
    const levels = this.modelContext.reasoningLevels;
    if (levels.length === 0) return;
    const cur: string = this.modelContext.currentReasoningLevel;
    let idx: number = levels.findIndex((item): boolean => item.level === cur);
    idx = (idx + 1) % levels.length;
    this.modelContext.handleReasoningLevelChange(levels[idx].level);
  }

  private contextPercentLabel(): string {
    const w: number | null = this.modelContext.contextWindowTokens;
    if (w !== null && w > 0) {
      const pct: number = Math.round(this.modelContext.contextUsageRatio() * 100);
      return `${pct}%`;
    }
    const used: number = this.modelContext.displayedContextTokens();
    return used > 0 ? formatContextTokens(used) : '—';
  }

  @Builder
  TabChip(tab: BottomDockTab, label: string): void {
    Row({ space: 4 }) {
      Text(label)
        .fontSize(12.5)
        .fontFamily(FONT_SANS)
        .fontWeight(this.activeTab === tab ? FontWeight.Bold : FontWeight.Medium)
        .fontColor(this.activeTab === tab ? INK : INK2)
        .maxLines(1)
      if (this.badgeCountFor(tab) > 0) {
        Text(`${this.badgeCountFor(tab)}`)
          .fontSize(10)
          .fontFamily(FONT_MONO)
          .fontWeight(FontWeight.Bold)
          .fontColor(ACCENT_INK)
          .padding({ left: 5, right: 5, top: 1, bottom: 1 })
          .borderRadius(999)
          .backgroundColor(tab === 'tasks' && this.attentionTaskCount > 0 ? ERROR : STATUS_AMBER)
      }
    }
    .height(30)
    .padding({ left: 12, right: 12 })
    .borderRadius(999)
    .backgroundColor(this.indicatorReady ? Color.Transparent : (this.activeTab === tab ? SURFACE : Color.Transparent))
    .alignItems(VerticalAlign.Center)
    .justifyContent(FlexAlign.Center)
    .onAreaChange((_old: Area, area: Area): void => {
      this.recordTabArea(tab, area);
    })
    .onClick((): void => {
      if (tab !== 'chat' && this.activeTab === tab) {
        this.onSelectTab('chat');
      } else {
        this.onSelectTab(tab);
      }
    })
  }

  @Builder
  RestingSwitcherRow(): void {
    Row({ space: 8 }) {
      // 左侧 3 段共享滑块胶囊：[ 对话 | 任务 [N] | 中心 ]（支持点按与水平轻扫）
      Stack({ alignContent: Alignment.Start }) {
        if (this.indicatorReady) {
          Column()
            .width(this.indicatorW)
            .height(30)
            .borderRadius(999)
            .backgroundColor(SURFACE)
            .border({ width: 0.75, color: LINE })
            .shadow({ radius: 6, color: HOME_GLASS_SHADOW, offsetY: 1 })
            .translate({ x: this.indicatorX })
            .hitTestBehavior(HitTestMode.None)
        }

        Row({ space: 2 }) {
          this.TabChip('chat', '对话')
          this.TabChip('tasks', '任务')
          this.TabChip('notes', '动态')
        }
        .alignItems(VerticalAlign.Center)
      }
      .height(36)
      .padding({ left: 3, right: 3 })
      .borderRadius(999)
      .backgroundColor(SURFACE2)
      .border({ width: 0.9, color: LINE })
      .gesture(
        PanGesture({ direction: PanDirection.Horizontal, distance: 10 })
          .onActionUpdate((event: GestureEvent): void => {
            if (event.fingerList.length === 0) return;
            const localX: number = event.fingerList[0].localX - 3;
            const target: BottomDockTab = this.resolveTabByLocalX(localX);
            if (target !== this.activeTab) this.onSelectTab(target);
          }),
      )

      Blank()

      // 右侧对位宿主胶囊：[ 📱 本机 ⇄ ☁️ 云端 ]
      AmberHostSwitcherPill({
        cloudDialogue: this.cloudDialogue,
        onOpenGatewaySettings: (): void => { this.onOpenGatewaySettings(); },
      })
    }
    .width('100%')
    .height(38)
    .alignItems(VerticalAlign.Center)
    .transition(TransitionEffect.OPACITY.animation({ duration: 150, curve: Curve.EaseOut }))
  }

  @Builder
  FocusedComposerBar(): void {
    Row({ space: 6 }) {
      // 左：[ 当前模型名 ] 快捷切换胶囊（按执行目标联动：本机→本机模型、云端→云端模型、Mac→Mac 端模型）
      Row({ space: 4 }) {
        Text(this.shortModelTitle())
          .fontSize(12)
          .fontFamily(FONT_MONO)
          .fontColor(this.isModelPillConfigured() ? INK : this.accentColorStore)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .constraintSize({ maxWidth: 152 })
        Icon({ name: 'chevron_down', iconSize: 11, color: INK3 })
      }
      .height(34)
      .padding({ left: 11, right: 9 })
      .borderRadius(999)
      .backgroundColor(this.appBackgrounded ? BG_GLASS : SURFACE2)
      .border({ width: 0.75, color: LINE })
      .alignItems(VerticalAlign.Center)
      .onClick((): void => {
        this.handleModelPillTap();
      })
      .accessibilityText(this.activeTarget() === 'cloud'
        ? '切换云端模型'
        : (this.activeTarget() === 'mac' ? '查看 Mac 端模型配置' : '切换当前模型'))

      Blank()

      // 右：[ 💭 思考强度 ] + [ 上下文环 ]（仅本机目标显示，避免在云端/Mac 目标下误改本机参数）
      if (this.activeTarget() === 'local') {
        Row({ space: 6 }) {
        if (this.modelContext.reasoningLevels.length > 0) {
          Row({ space: 3 }) {
            Icon({ name: 'brain', iconSize: 12, color: INK2 })
            Text(this.reasoningLabel())
              .fontSize(11.5)
              .fontFamily(FONT_SANS)
              .fontColor(INK2)
          }
          .height(34)
          .padding({ left: 9, right: 9 })
          .borderRadius(999)
          .backgroundColor(SURFACE2)
          .border({ width: 0.75, color: LINE })
          .alignItems(VerticalAlign.Center)
          .onClick((): void => {
            this.cycleReasoningLevel();
          })
          .accessibilityText('切换思考强度')
        }

        Row({ space: 4 }) {
          Column()
            .width(8)
            .height(8)
            .borderRadius(999)
            .border({ width: 2, color: this.modelContext.contextRingColor() })
          Text(this.contextPercentLabel())
            .fontSize(11)
            .fontFamily(FONT_MONO)
            .fontColor(INK3)
        }
        .height(34)
        .padding({ left: 8, right: 9 })
        .borderRadius(999)
        .backgroundColor(SURFACE2)
        .border({ width: 0.75, color: LINE })
        .alignItems(VerticalAlign.Center)
        .onClick((): void => {
          this.modelContext.contextMeterOpen = !this.modelContext.contextMeterOpen;
        })
        .accessibilityText('查看上下文用量')
        }
        .alignItems(VerticalAlign.Center)
      }
    }
    .width('100%')
    .height(38)
    .alignItems(VerticalAlign.Center)
    .transition(TransitionEffect.OPACITY.animation({ duration: 150, curve: Curve.EaseOut }))
  }

  build(): void {
    Column() {
      if (this.inputFocused || this.hasDraftText || this.modelContext.modelMenuOpen
        || this.modelContext.contextMeterOpen || this.cloudDialogue.cloudModelMenuOpen) {
        this.FocusedComposerBar()
      } else {
        this.RestingSwitcherRow()
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
    .padding({ left: this.horizontalPadding, right: this.horizontalPadding })
  }
}

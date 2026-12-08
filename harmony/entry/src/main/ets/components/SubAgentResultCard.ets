// iOS ChatSubAgentResultCard + ChatSubAgentReturnStackCapsule 对应：
// - 单条归队：默认折叠胶囊，点击原位展开完整 Markdown；
// - 连续 >=2 条已归队子代理：合并为像素头像叠放胶囊，点击展开按帮手标签切换阅读。
import type {
  SubAgentResolvedPixelIdentity,
  SubAgentReturnBatchItem,
  SubAgentTaskStep,
  UIMessagePartTool,
} from '@amber/chat-domain';
import {
  formatSubAgentReturnBatchHeadline,
  formatSubAgentReturnBatchTitle,
  subAgentCompactResultSummary,
  subAgentFinalTextFromTools,
  subAgentResolvedIdentityFromTools,
} from '@amber/chat-domain';
import {
  ACCENT, INK, INK2, INK3, LINE, META, MOTION_OVERLAY, SURFACE, SURFACE2, accentEdge, accentSoftBg,
} from '../design/tokens.ets';
import { SubAgentAvatar } from './SubAgentAvatar.ets';
import { MarkdownText } from './MarkdownText.ets';
import { Icon } from './ui/Icon.ets';
import { loadSubAgentHistoricalText } from '../platform_impl/SubAgentRunDisplaySupport.ets';
import type { MessageRowViewState } from './MessageRowViewState.ets';

@Component
export struct SubAgentResultCard {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('reduceMotion') reduceMotion: boolean = false;
  @Prop runId: string = '';
  viewState: MessageRowViewState | null = null;
  @Prop @Watch('refreshResult') tools: UIMessagePartTool[];
  onToggleResult: () => void = (): void => {};
  @State expanded: boolean = false;
  @State resultText: string = '';
  @State loading: boolean = false;
  private alive: boolean = false;
  private readSequence: number = 0;

  aboutToAppear(): void {
    this.alive = true;
    if (this.viewState !== null && this.runId.length > 0) {
      this.expanded = this.viewState.subAgentResultExpanded.get(this.runId) ?? false;
    }
    this.refreshResult();
  }

  aboutToDisappear(): void {
    this.saveExpandedState();
    this.alive = false;
    this.readSequence++;
  }

  private resolvedIdentity(): SubAgentResolvedPixelIdentity {
    return subAgentResolvedIdentityFromTools(this.runId, this.tools);
  }

  private saveExpandedState(): void {
    if (this.viewState !== null && this.runId.length > 0) {
      this.viewState.subAgentResultExpanded.set(this.runId, this.expanded);
    }
  }

  private refreshResult(): void {
    this.resultText = subAgentFinalTextFromTools(this.runId, this.tools);
    if (!this.alive || !this.expanded) return;
    const sequence: number = ++this.readSequence;
    const runId: string = this.runId;
    this.loading = true;
    loadSubAgentHistoricalText(runId, this.tools).then((text: string): void => {
      if (!this.alive || sequence !== this.readSequence || runId !== this.runId) return;
      this.resultText = text;
      this.loading = false;
    }).catch((): void => {
      if (this.alive && sequence === this.readSequence) this.loading = false;
    });
  }

  private toggle(): void {
    this.onToggleResult();
    const update = (): void => {
      this.expanded = !this.expanded;
      this.saveExpandedState();
    };
    if (this.reduceMotion) update();
    else this.getUIContext().animateTo({ duration: MOTION_OVERLAY, curve: Curve.EaseOut }, update);
    if (this.expanded) this.refreshResult();
  }

  build(): void {
    Column() {
      Column() {
        Row({ space: 7 }) {
          SubAgentAvatar({
            subagentId: this.resolvedIdentity().avatarIdentity,
            name: this.resolvedIdentity().displayName,
            avatarSize: 20,
          })
          Text(this.resolvedIdentity().displayName)
            .fontSize(META).fontWeight(FontWeight.Medium).fontColor(INK)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
            .constraintSize({ maxWidth: '52%' })
          Text(subAgentCompactResultSummary(this.resultText)).fontSize(META).fontColor(INK3)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          if (this.expanded) { Blank() }
          Icon({ name: 'chevron_down', iconSize: 12, color: INK3 })
            .rotate({ angle: this.expanded ? 180 : 0 })
        }
        .height(44).padding({ left: 10, right: 10 })
        .width(this.expanded ? '100%' : 'auto')
        .constraintSize({ maxWidth: '100%' })
        .onClick((): void => { this.toggle(); })
        .accessibilityText(`${this.resolvedIdentity().displayName}，已返回结果，${this.expanded ? '收起' : '展开'}`)
        if (this.expanded) {
          Column() {
            if (this.resultText.trim().length > 0) {
              MarkdownText({ content: this.resultText, fontSize: 14, fontColor: INK2,
                viewState: this.viewState, streamKey: `subagent:${this.runId}` })
            } else {
              Text(this.loading ? '正在读取子代理结果…' : '暂无结果').fontSize(META).fontColor(INK3)
            }
          }
          .width('100%').alignItems(HorizontalAlign.Start)
          .padding({ left: 10, right: 10, top: 2, bottom: 10 })
        }
      }
      .constraintSize({ maxWidth: '100%', minWidth: this.expanded ? '100%' : 0 })
      .backgroundColor(SURFACE)
      .borderRadius(this.expanded ? 16 : 22)
      .border({ width: 0.7, color: LINE })
      .clip(true)
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%').alignItems(HorizontalAlign.Start)
  }
}

interface ResolvedStackStepItem {
  step: SubAgentTaskStep;
  identity: SubAgentResolvedPixelIdentity;
  batchItem: SubAgentReturnBatchItem;
}

const SUB_AGENT_REPORT_PREVIEW_HEIGHT: number = 168;

/**
 * 连续 >=2 个已归队子代理的像素头像叠放胶囊（对齐 iOS ChatSubAgentReturnStackCapsule）。
 */
@Component
export struct SubAgentReturnStackCapsule {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('reduceMotion') reduceMotion: boolean = false;
  @StorageProp('appBackgrounded') appBackgrounded: boolean = false;
  @Prop @Watch('onStepsChanged') steps: SubAgentTaskStep[] = [];
  @Prop canOpenRun: boolean = true;
  viewState: MessageRowViewState | null = null;
  onToggleResult: () => void = (): void => {};
  onOpenRun: (runId: string, tools: UIMessagePartTool[]) => void = (_runId: string, _tools: UIMessagePartTool[]): void => {};

  @State private expanded: boolean = false;
  @State private selectedRunId: string = '';
  @State private selectedText: string = '';
  @State private displayedRunId: string = '';
  @State private contentOpacity: number = 1;
  @State private previewOverflows: boolean = false;
  @State private loading: boolean = false;
  private alive: boolean = false;
  private readSequence: number = 0;

  private stackStateKey(): string {
    const firstId: string = this.steps.length > 0 ? this.steps[0].runId : 'batch';
    return `stack:${firstId}:${this.steps.length}`;
  }

  aboutToAppear(): void {
    this.alive = true;
    if (this.viewState !== null) {
      this.expanded = this.viewState.subAgentResultExpanded.get(this.stackStateKey()) ?? false;
    }
    this.ensureSelectionValid();
    if (this.expanded) this.refreshSelectedResult();
  }

  aboutToDisappear(): void {
    this.saveExpandedState();
    this.alive = false;
    this.readSequence++;
  }

  private saveExpandedState(): void {
    if (this.viewState !== null) {
      this.viewState.subAgentResultExpanded.set(this.stackStateKey(), this.expanded);
    }
  }

  private onStepsChanged(): void {
    this.ensureSelectionValid();
    if (this.expanded) this.refreshSelectedResult();
  }

  private resolvedItems(): ResolvedStackStepItem[] {
    return this.steps.map((step: SubAgentTaskStep): ResolvedStackStepItem => {
      const identity: SubAgentResolvedPixelIdentity = subAgentResolvedIdentityFromTools(step.runId, step.tools);
      return {
        step,
        identity,
        batchItem: {
          id: step.runId,
          displayName: identity.displayName,
          avatarIdentity: identity.avatarIdentity,
        },
      };
    });
  }

  private ensureSelectionValid(): void {
    if (this.steps.length === 0) {
      this.selectedRunId = '';
      return;
    }
    const exists: boolean = this.steps.some((s: SubAgentTaskStep): boolean => s.runId === this.selectedRunId);
    if (!exists) {
      this.selectedRunId = this.steps[0].runId;
    }
  }

  private selectedStep(): SubAgentTaskStep | null {
    if (this.steps.length === 0) return null;
    const hit: SubAgentTaskStep | undefined = this.steps.find(
      (s: SubAgentTaskStep): boolean => s.runId === this.selectedRunId,
    );
    return hit ?? this.steps[0];
  }

  private refreshSelectedResult(animate: boolean = false): void {
    const sequence: number = ++this.readSequence;
    const target: SubAgentTaskStep | null = this.selectedStep();
    if (target === null) {
      this.selectedText = '';
      this.displayedRunId = '';
      this.contentOpacity = 1;
      this.loading = false;
      return;
    }
    if (!this.alive || !this.expanded) return;
    const runId: string = target.runId;
    const fallback: string = subAgentFinalTextFromTools(runId, target.tools);
    if (this.displayedRunId.length === 0 || !animate) {
      this.displayedRunId = runId;
      this.selectedText = fallback;
      this.contentOpacity = 1;
    }
    this.loading = true;
    loadSubAgentHistoricalText(runId, target.tools).then((text: string): void => {
      this.revealReport(runId, text, sequence, animate);
    }).catch((): void => {
      this.revealReport(runId, fallback, sequence, animate);
    });
  }

  private revealReport(runId: string, text: string, sequence: number, animate: boolean): void {
    const current = (): boolean => this.alive && this.expanded && sequence === this.readSequence && runId === this.selectedRunId;
    if (!current()) return;
    const show = (): void => {
      this.displayedRunId = runId;
      this.selectedText = text;
      this.contentOpacity = 1;
      this.loading = false;
    };
    if (!animate || this.reduceMotion || this.appBackgrounded || this.displayedRunId === runId) {
      show();
      return;
    }
    const fadeIn = (): void => {
      if (!current()) return;
      if (this.reduceMotion || this.appBackgrounded) show();
      else this.getUIContext().animateTo({ duration: 160, curve: Curve.EaseOut }, show);
    };
    if (this.contentOpacity === 0) fadeIn();
    else this.getUIContext().animateTo({ duration: 90, curve: Curve.EaseIn, onFinish: fadeIn }, (): void => {
      this.contentOpacity = 0;
    });
  }

  private toggle(): void {
    this.onToggleResult();
    const update = (): void => {
      this.expanded = !this.expanded;
      this.saveExpandedState();
    };
    if (this.reduceMotion || this.appBackgrounded) update();
    else this.getUIContext().animateTo({ duration: MOTION_OVERLAY, curve: Curve.EaseOut }, update);
    if (this.expanded) {
      this.ensureSelectionValid();
      this.refreshSelectedResult();
    } else {
      this.readSequence++;
      this.contentOpacity = 1;
    }
  }

  private selectItem(runId: string): void {
    if (this.selectedRunId === runId) return;
    this.selectedRunId = runId;
    this.refreshSelectedResult(true);
  }

  private openSelectedReport(): void {
    const selected: SubAgentTaskStep | null = this.selectedStep();
    if (this.canOpenRun && selected !== null) this.onOpenRun(selected.runId, selected.tools);
  }

  @Builder
  private ReportPreview(): void {
    Stack({ alignContent: Alignment.Bottom }) {
      // Measure the full Markdown in the scroll axis, but keep the preview itself fixed and passive.
      Scroll() {
        Column() {
          if (this.selectedText.trim().length > 0) {
            MarkdownText({
              content: this.selectedText,
              fontSize: 14,
              fontColor: INK2,
              viewState: this.viewState,
              streamKey: `subagent:${this.displayedRunId}`,
            })
          } else {
            Text(this.loading ? '正在读取子代理结果…' : '暂无结果')
              .fontSize(META)
              .fontColor(INK3)
          }
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
        .onAreaChange((_old: Area, area: Area): void => {
          this.previewOverflows = Number(area.height) > SUB_AGENT_REPORT_PREVIEW_HEIGHT + 0.5;
        })
      }
      .width('100%')
      .height(SUB_AGENT_REPORT_PREVIEW_HEIGHT)
      .align(Alignment.TopStart)
      .enableScrollInteraction(false)
      .scrollBar(BarState.Off)
      .clip(true)

      if (this.previewOverflows) {
        Column()
          .width('100%')
          .height(28)
          .linearGradient({ direction: GradientDirection.Bottom, colors: [[Color.Transparent, 0], [SURFACE, 1]] })
          .hitTestBehavior(HitTestMode.None)
      }
    }
    .width('100%')
    .height(SUB_AGENT_REPORT_PREVIEW_HEIGHT)
    .clip(true)
    .opacity(this.contentOpacity)
  }

  private batchItems(): SubAgentReturnBatchItem[] {
    return this.resolvedItems().map((r: ResolvedStackStepItem): SubAgentReturnBatchItem => r.batchItem);
  }

  private headerLabel(): string {
    const items: SubAgentReturnBatchItem[] = this.batchItems();
    return this.expanded
      ? formatSubAgentReturnBatchTitle(items)
      : formatSubAgentReturnBatchHeadline(items);
  }

  build(): void {
    Column() {
      Column() {
        Row({ space: 8 }) {
          Row() {
            ForEach(
              this.batchItems().slice(0, 4),
              (item: SubAgentReturnBatchItem, idx: number): void => {
                Stack({ alignContent: Alignment.Center }) {
                  SubAgentAvatar({
                    subagentId: item.avatarIdentity,
                    name: item.displayName,
                    avatarSize: 22,
                  })
                }
                .borderRadius(6)
                .border({ width: 1.5, color: SURFACE })
                .margin({ left: idx === 0 ? 0 : -7 })
                .zIndex(10 - idx)
              },
              (item: SubAgentReturnBatchItem): string => item.id,
            )

            if (this.steps.length > 4) {
              Text(`+${this.steps.length - 4}`)
                .fontSize(10)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK3)
                .padding({ left: 5, right: 5, top: 2, bottom: 2 })
                .borderRadius(999)
                .backgroundColor(SURFACE2)
                .border({ width: 1, color: SURFACE })
                .margin({ left: 4 })
            }
          }
          .alignItems(VerticalAlign.Center)

          Text(this.headerLabel())
            .fontSize(META)
            .fontWeight(FontWeight.Medium)
            .fontColor(INK)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)

          Icon({ name: 'chevron_down', iconSize: 12, color: INK3 })
            .rotate({ angle: this.expanded ? 180 : 0 })
        }
        .width('100%')
        .height(44)
        .padding({ left: 11, right: 11 })
        .alignItems(VerticalAlign.Center)
        .onClick((): void => { this.toggle(); })
        .accessibilityText(`${this.headerLabel()}，${this.expanded ? '收起' : '展开'}`)

        if (this.expanded) {
          Column({ space: 10 }) {
            Scroll() {
              Row({ space: 6 }) {
                ForEach(this.resolvedItems(), (item: ResolvedStackStepItem): void => {
                  Row({ space: 5 }) {
                    SubAgentAvatar({
                      subagentId: item.identity.avatarIdentity,
                      name: item.identity.displayName,
                      avatarSize: 18,
                    })
                    Text(item.identity.displayName)
                      .fontSize(12)
                      .fontWeight(item.step.runId === this.selectedRunId ? FontWeight.Medium : FontWeight.Normal)
                      .fontColor(item.step.runId === this.selectedRunId ? this.accentColorStore : INK2)
                      .maxLines(1)
                  }
                  .padding({ left: 8, right: 10, top: 5, bottom: 5 })
                  .borderRadius(999)
                  .backgroundColor(item.step.runId === this.selectedRunId
                    ? accentSoftBg(this.accentColorStore)
                    : SURFACE2)
                  .border({
                    width: 0.7,
                    color: item.step.runId === this.selectedRunId
                      ? accentEdge(this.accentColorStore)
                      : LINE,
                  })
                  .alignItems(VerticalAlign.Center)
                  .onClick((): void => { this.selectItem(item.step.runId); })
                }, (item: ResolvedStackStepItem): string => `stack-tab-${item.step.runId}-${item.step.runId === this.selectedRunId}`)
              }
            }
            .scrollable(ScrollDirection.Horizontal)
            .scrollBar(BarState.Off)
            .width('100%')

            this.ReportPreview()
            if (this.canOpenRun) {
              Row({ space: 4 }) {
                Text('查看完整')
                  .fontSize(META)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(this.accentColorStore)
                Icon({ name: 'chevron_right', iconSize: 12, color: this.accentColorStore })
              }
              .width('100%')
              .height(32)
              .justifyContent(FlexAlign.End)
              .onClick((): void => { this.openSelectedReport(); })
              .accessibilityText('查看完整报告')
            }
          }
          .width('100%')
          .padding({ left: 10, right: 10, top: 2, bottom: 12 })
          .alignItems(HorizontalAlign.Start)
        }
      }
      .width('100%')
      .backgroundColor(SURFACE)
      .borderRadius(this.expanded ? 16 : 22)
      .border({ width: 0.7, color: LINE })
      .clip(true)
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
    .alignItems(HorizontalAlign.Start)
    .margin({ bottom: 10 })
  }
}

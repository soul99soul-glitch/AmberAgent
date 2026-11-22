import {
  ACCENT, ACCENT_INK, ERROR, ERROR_BG, INK, INK2, LINE, LINE2, META, SURFACE, SURFACE2,
  WARNING_BG, WARNING_FG, accentEdge,
} from '../../design/tokens.ets';
import { FONT_SANS } from '../../design/fonts.ets';
import {
  ChatCloudDialogueSession,
  type CloudDialogueTaskRecord,
} from '../../platform_impl/chat/ChatCloudDialogueSession.ets';

// 仅在有真实运行中后台任务、结果未明任务或显式指定补充目标时展示简洁状态行；
// 绝不向用户暴露内部调度模式名或队列回执状态码（如「本地异步执行」「已消费 [consumed]」）。
@Component
export struct ChatCloudDialogueStrip {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @ObjectLink session: ChatCloudDialogueSession;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @State private busyUnknownId: string = '';
  @State private busyUnknownAction: string = '';
  private alive: boolean = false;

  aboutToAppear(): void {
    this.alive = true;
  }

  aboutToDisappear(): void {
    this.alive = false;
    this.busyUnknownId = '';
    this.busyUnknownAction = '';
  }

  private shouldRender(): boolean {
    if (this.session.uiTick < 0 || this.themeEpoch < 0) return false;
    // 普通本机前台对话不需要在输入框上方叠加冗余「补充 / 停止」条；
    // 仅在显式选定了补充目标，或云端主对话有运行中/结果未明后台任务时展示。
    if (this.session.followupTargetTask() !== null) return true;
    return this.session.isActiveMode() && (this.session.runningTasks().length > 0 || this.session.unknownTasks().length > 0);
  }

  private activeRunningOnlyTasks(): CloudDialogueTaskRecord[] {
    return this.session.runningTasks().filter(
      (task: CloudDialogueTaskRecord): boolean => task.status !== 'unknown' && task.outcomeUnknown !== true,
    );
  }

  private runUnknownAction(workItemId: string, action: 'recheck' | 'retry' | 'abandon'): void {
    if (this.busyUnknownId.length > 0) return;
    this.busyUnknownId = workItemId;
    this.busyUnknownAction = action;
    (async (): Promise<void> => {
      if (action === 'recheck') {
        await this.session.recheckUnknownTask(workItemId);
      } else if (action === 'retry') {
        await this.session.retryUnknownTask(workItemId);
      } else {
        await this.session.abandonUnknownTask(workItemId);
      }
    })().catch((): void => {}).finally((): void => {
      if (this.alive && this.busyUnknownId === workItemId) {
        this.busyUnknownId = '';
        this.busyUnknownAction = '';
      }
    });
  }

  @Builder
  private StripContent(): void {
    Column({ space: 6 }) {
      if (this.session.followupTargetTask() !== null) {
        Row({ space: 8 }) {
          Text(`补充说明：${this.session.followupTargetTask()?.title ?? ''}`)
            .fontSize(12.5)
            .fontFamily(FONT_SANS)
            .fontColor(INK)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)

          Row() {
            Text('取消')
              .fontSize(12)
              .fontFamily(FONT_SANS)
              .fontWeight(FontWeight.Medium)
              .fontColor(INK)
              .padding({ left: 10, right: 10, top: 5, bottom: 5 })
              .backgroundColor(SURFACE2)
              .borderRadius(999)
              .border({ width: 0.75, color: accentEdge(this.accentColorStore) })
          }
          .constraintSize({ minHeight: 44, minWidth: 44 })
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .accessibilityText('取消补充说明')
          .onClick((): void => {
            this.session.clearFollowupTarget();
          })
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)
        .padding({ left: 12, right: 6, top: 2, bottom: 2 })
        .backgroundColor(SURFACE)
        .borderRadius(12)
        .border({ width: 0.75, color: accentEdge(this.accentColorStore) })
      }

      if (this.session.isActiveMode()) {
        ForEach(this.session.unknownTasks(), (task: CloudDialogueTaskRecord): void => {
          Column({ space: 8 }) {
            Row({ space: 8 }) {
              Text('结果未明')
                .fontSize(11.5)
                .fontWeight(FontWeight.Bold)
                .fontFamily(FONT_SANS)
                .fontColor(WARNING_FG)
                .maxLines(1)
                .padding({ left: 8, right: 8, top: 3, bottom: 3 })
                .backgroundColor(WARNING_BG)
                .borderRadius(999)

              Column({ space: 2 }) {
                Text(`${task.title}${task.progressText.length > 0 ? ` · ${task.progressText}` : ''}`)
                  .fontSize(12.5)
                  .fontWeight(FontWeight.Medium)
                  .fontFamily(FONT_SANS)
                  .fontColor(INK)
                  .lineHeight(18)
                  .maxLines(2)
                  .textOverflow({ overflow: TextOverflow.Ellipsis })
                  .width('100%')
                Text('未确认是否已落盘，建议先重查再决定重试或放弃')
                  .fontSize(11.5)
                  .fontFamily(FONT_SANS)
                  .fontColor(INK2)
                  .maxLines(1)
                  .textOverflow({ overflow: TextOverflow.Ellipsis })
                  .width('100%')
              }
              .layoutWeight(1)
              .alignItems(HorizontalAlign.Start)
            }
            .width('100%')
            .alignItems(VerticalAlign.Top)

            Row({ space: 8 }) {
              Row() {
                Text(this.busyUnknownId === task.workItemId && this.busyUnknownAction === 'recheck' ? '重查中…' : '重查')
                  .fontSize(12.5)
                  .fontWeight(FontWeight.Medium)
                  .fontFamily(FONT_SANS)
                  .fontColor(INK)
                  .maxLines(1)
              }
              .layoutWeight(1)
              .constraintSize({ minHeight: 44, minWidth: 44 })
              .justifyContent(FlexAlign.Center)
              .alignItems(VerticalAlign.Center)
              .padding({ left: 8, right: 8 })
              .backgroundColor(SURFACE)
              .borderRadius(10)
              .border({ width: 0.75, color: LINE2 })
              .opacity(this.busyUnknownId === task.workItemId ? 0.55 : 1)
              .enabled(this.busyUnknownId.length === 0)
              .onClick((): void => {
                this.runUnknownAction(task.workItemId, 'recheck');
              })

              Row() {
                Text(this.busyUnknownId === task.workItemId && this.busyUnknownAction === 'retry' ? '重试中…' : '重试')
                  .fontSize(12.5)
                  .fontWeight(FontWeight.Medium)
                  .fontFamily(FONT_SANS)
                  .fontColor(WARNING_FG)
                  .maxLines(1)
              }
              .layoutWeight(1)
              .constraintSize({ minHeight: 44, minWidth: 44 })
              .justifyContent(FlexAlign.Center)
              .alignItems(VerticalAlign.Center)
              .padding({ left: 8, right: 8 })
              .backgroundColor(WARNING_BG)
              .borderRadius(10)
              .border({ width: 0.75, color: WARNING_FG })
              .opacity(this.busyUnknownId === task.workItemId ? 0.55 : 1)
              .enabled(this.busyUnknownId.length === 0)
              .onClick((): void => {
                this.runUnknownAction(task.workItemId, 'retry');
              })

              Row() {
                Text(this.busyUnknownId === task.workItemId && this.busyUnknownAction === 'abandon' ? '放弃中…' : '放弃')
                  .fontSize(12.5)
                  .fontWeight(FontWeight.Medium)
                  .fontFamily(FONT_SANS)
                  .fontColor(ERROR)
                  .maxLines(1)
              }
              .layoutWeight(1)
              .constraintSize({ minHeight: 44, minWidth: 44 })
              .justifyContent(FlexAlign.Center)
              .alignItems(VerticalAlign.Center)
              .padding({ left: 8, right: 8 })
              .backgroundColor(ERROR_BG)
              .borderRadius(10)
              .border({ width: 0.75, color: ERROR })
              .opacity(this.busyUnknownId === task.workItemId ? 0.55 : 1)
              .enabled(this.busyUnknownId.length === 0)
              .onClick((): void => {
                this.runUnknownAction(task.workItemId, 'abandon');
              })
            }
            .width('100%')
          }
          .width('100%')
          .padding({ left: 12, right: 12, top: 10, bottom: 10 })
          .backgroundColor(SURFACE2)
          .borderRadius(14)
          .border({ width: 0.75, color: WARNING_FG })
        }, (task: CloudDialogueTaskRecord): string =>
          `unknown-${task.workItemId}-${task.updatedAt}-${task.progressText}-${this.busyUnknownId}-${this.busyUnknownAction}`)

        ForEach(this.activeRunningOnlyTasks(), (task: CloudDialogueTaskRecord): void => {
          Row({ space: 6 }) {
            if (task.status === 'queued') {
              Text('排队')
                .fontSize(11)
                .fontWeight(FontWeight.Medium)
                .fontFamily(FONT_SANS)
                .fontColor(WARNING_FG)
                .maxLines(1)
                .padding({ left: 7, right: 7, top: 2, bottom: 2 })
                .backgroundColor(WARNING_BG)
                .borderRadius(999)
            } else {
              LoadingProgress()
                .width(14)
                .height(14)
                .color(this.accentColorStore)
            }

            Text(`${task.title}${task.progressText.length > 0 ? ` · ${task.progressText}` : ''}`)
              .fontSize(META)
              .fontFamily(FONT_SANS)
              .fontColor(INK2)
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .layoutWeight(1)

            Row() {
              Text(this.session.followupTargetWorkItemId === task.workItemId ? '取消补充' : '补充')
                .fontSize(11.5)
                .fontWeight(FontWeight.Medium)
                .fontFamily(FONT_SANS)
                .fontColor(this.session.followupTargetWorkItemId === task.workItemId ? ACCENT_INK : INK)
                .maxLines(1)
                .padding({ left: 10, right: 10, top: 5, bottom: 5 })
                .backgroundColor(this.session.followupTargetWorkItemId === task.workItemId ? this.accentColorStore : SURFACE)
                .borderRadius(999)
                .border({ width: 0.75, color: accentEdge(this.accentColorStore) })
            }
            .constraintSize({ minHeight: 44, minWidth: 44 })
            .justifyContent(FlexAlign.Center)
            .alignItems(VerticalAlign.Center)
            .onClick((): void => {
              this.session.toggleFollowupTarget(task.workItemId);
            })

            Row() {
              Text(task.stopRequested ? '停止中…' : '停止')
                .fontSize(11.5)
                .fontWeight(FontWeight.Medium)
                .fontFamily(FONT_SANS)
                .fontColor(ERROR)
                .maxLines(1)
                .padding({ left: 10, right: 10, top: 5, bottom: 5 })
                .backgroundColor(SURFACE)
                .borderRadius(999)
                .border({ width: 0.75, color: ERROR })
            }
            .constraintSize({ minHeight: 44, minWidth: 44 })
            .justifyContent(FlexAlign.Center)
            .alignItems(VerticalAlign.Center)
            .opacity(task.stopRequested ? 0.5 : 1)
            .enabled(!task.stopRequested)
            .onClick((): void => {
              this.session.stopTask(task.workItemId);
            })
          }
          .width('100%')
          .alignItems(VerticalAlign.Center)
          .padding({ left: 12, right: 6, top: 2, bottom: 2 })
          .backgroundColor(SURFACE2)
          .borderRadius(12)
          .border({ width: 0.75, color: LINE })
        }, (task: CloudDialogueTaskRecord): string =>
          `${task.workItemId}-${task.status}-${task.stopRequested}-${task.progressText}-${this.session.followupTargetWorkItemId}`)
      }
    }
    .width('100%')
    .padding({ left: 20, right: 20, top: 4, bottom: 6 })
  }

  build(): void {
    if (this.shouldRender()) {
      Column() {
        ForEach([this.themeEpoch], (_epoch: number): void => {
          this.StripContent();
        }, (epoch: number): string => `strip:${epoch}:${this.accentColorStore}`)
      }
      .width('100%')
    }
  }
}

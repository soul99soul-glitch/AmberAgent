import {
  ACCENT, BG, ERROR, ERROR_BG, INK, INK2, LINE, LINE2, META, STATUS_AMBER, SURFACE, SURFACE2,
  WARNING_BG, WARNING_FG, accentEdge, accentSoftBg,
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

  build(): void {
    if (this.shouldRender()) {
      Column({ space: 6 }) {
        if (this.session.followupTargetTask() !== null) {
          Row({ space: 8 }) {
            Text(`补充说明：${this.session.followupTargetTask()?.title ?? ''}`)
              .fontSize(12)
              .fontFamily(FONT_SANS)
              .fontColor(INK)
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .layoutWeight(1)
            Text('取消')
              .fontSize(11.5)
              .fontFamily(FONT_SANS)
              .fontWeight(FontWeight.Medium)
              .fontColor(this.accentColorStore)
              .padding({ left: 8, right: 8, top: 3, bottom: 3 })
              .backgroundColor(accentSoftBg(this.accentColorStore))
              .borderRadius(999)
              .onClick((): void => {
                this.session.clearFollowupTarget();
              })
          }
          .width('100%')
          .padding({ left: 12, right: 10, top: 6, bottom: 6 })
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
                  .padding({ left: 8, right: 8, top: 3, bottom: 3 })
                  .backgroundColor(WARNING_BG)
                  .borderRadius(999)
                Text(`${task.title}${task.progressText.length > 0 ? ` · ${task.progressText}` : ''}`)
                  .fontSize(12.5)
                  .fontFamily(FONT_SANS)
                  .fontColor(INK)
                  .maxLines(2)
                  .textOverflow({ overflow: TextOverflow.Ellipsis })
                  .layoutWeight(1)
              }
              .width('100%')

              Row({ space: 8 }) {
                Row() {
                  Text('重查')
                    .fontSize(12.5)
                    .fontWeight(FontWeight.Medium)
                    .fontFamily(FONT_SANS)
                    .fontColor(INK)
                }
                .layoutWeight(1)
                .constraintSize({ minHeight: 44 })
                .justifyContent(FlexAlign.Center)
                .alignItems(VerticalAlign.Center)
                .backgroundColor(SURFACE)
                .borderRadius(10)
                .border({ width: 0.75, color: LINE2 })
                .onClick((): void => {
                  this.session.recheckUnknownTask(task.workItemId).catch((): void => {});
                })

                Row() {
                  Text('重试')
                    .fontSize(12.5)
                    .fontWeight(FontWeight.Medium)
                    .fontFamily(FONT_SANS)
                    .fontColor(WARNING_FG)
                }
                .layoutWeight(1)
                .constraintSize({ minHeight: 44 })
                .justifyContent(FlexAlign.Center)
                .alignItems(VerticalAlign.Center)
                .backgroundColor(WARNING_BG)
                .borderRadius(10)
                .border({ width: 0.75, color: WARNING_FG })
                .onClick((): void => {
                  this.session.retryUnknownTask(task.workItemId).catch((): void => {});
                })

                Row() {
                  Text('放弃')
                    .fontSize(12.5)
                    .fontWeight(FontWeight.Medium)
                    .fontFamily(FONT_SANS)
                    .fontColor(ERROR)
                }
                .layoutWeight(1)
                .constraintSize({ minHeight: 44 })
                .justifyContent(FlexAlign.Center)
                .alignItems(VerticalAlign.Center)
                .backgroundColor(ERROR_BG)
                .borderRadius(10)
                .border({ width: 0.75, color: ERROR })
                .onClick((): void => {
                  this.session.abandonUnknownTask(task.workItemId).catch((): void => {});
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
            `unknown-${task.workItemId}-${task.updatedAt}-${task.progressText}`)

          ForEach(this.activeRunningOnlyTasks(), (task: CloudDialogueTaskRecord): void => {
            Row({ space: 8 }) {
              if (task.status === 'queued') {
                Text('排队')
                  .fontSize(10.5)
                  .fontFamily(FONT_SANS)
                  .fontColor(STATUS_AMBER)
                  .padding({ left: 6, right: 6, top: 2, bottom: 2 })
                  .backgroundColor(BG)
                  .borderRadius(999)
              } else {
                LoadingProgress()
                  .width(13)
                  .height(13)
                  .color(this.accentColorStore)
              }
              Text(`${task.title}${task.progressText.length > 0 ? ` · ${task.progressText}` : ''}`)
                .fontSize(META)
                .fontFamily(FONT_SANS)
                .fontColor(INK2)
                .maxLines(1)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
                .layoutWeight(1)
              Text(this.session.followupTargetWorkItemId === task.workItemId ? '取消补充' : '补充')
                .fontSize(11)
                .fontFamily(FONT_SANS)
                .fontColor(this.session.followupTargetWorkItemId === task.workItemId ? BG : this.accentColorStore)
                .padding({ left: 8, right: 8, top: 4, bottom: 4 })
                .backgroundColor(this.session.followupTargetWorkItemId === task.workItemId ? this.accentColorStore : SURFACE)
                .borderRadius(999)
                .border({ width: 0.5, color: accentEdge(this.accentColorStore) })
                .onClick((): void => {
                  this.session.toggleFollowupTarget(task.workItemId);
                })
              Text(task.stopRequested ? '停止中…' : '停止')
                .fontSize(11)
                .fontFamily(FONT_SANS)
                .fontColor(ERROR)
                .padding({ left: 8, right: 8, top: 4, bottom: 4 })
                .backgroundColor(SURFACE)
                .borderRadius(999)
                .border({ width: 0.5, color: LINE })
                .enabled(!task.stopRequested)
                .onClick((): void => {
                  this.session.stopTask(task.workItemId);
                })
            }
            .width('100%')
            .padding({ left: 12, right: 10, top: 6, bottom: 6 })
            .backgroundColor(SURFACE2)
            .borderRadius(12)
            .border({ width: 0.5, color: LINE })
          }, (task: CloudDialogueTaskRecord): string =>
            `${task.workItemId}-${task.status}-${task.stopRequested}-${task.progressText}-${this.session.followupTargetWorkItemId}`)
        }
      }
      .width('100%')
      .padding({ left: 20, right: 20, top: 4, bottom: 6 })
    }
  }
}

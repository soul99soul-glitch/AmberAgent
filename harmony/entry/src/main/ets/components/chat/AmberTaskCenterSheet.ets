// AmberTaskCenterSheet — 底栏第 2 Tab「任务」Action Inbox & Recap 面板
// 对齐 Android PersonalTasksPanel.kt 定稿：
// - 标题「任务」+ 短副标题「待办、建议与回顾」，右侧仅保留干净圆形关闭钮（无顶部输入框、无调试/设置跳转按钮）
// - 三段分区：进行中与待办 / 为你发现（ph_lightbulb，零星星图标，支持一键转交主对话）/ 最近做过（紧凑折叠回顾 + 清空已完成）
// - 左圆勾选完成；右滑置顶/取消置顶、左滑删除/清理，操作后通过 PersonalTodoStore 实时同步减少底栏角标
// - 零工程/调试字段（过滤 UUID、generation/terminal、原始报错与占位标题）

import type { PersonalTodoItem, TaskInboxEntry, TaskInboxProjection } from '@amber/chat-domain';
import {
  RECENT_DONE_COMPACT_LIMIT,
  formatRelativeTaskTime,
  formatTodoDeadlineLabel,
  isTodoOverdue,
} from '@amber/chat-domain';
import { getPersonalTodoStore } from '../../platform_impl/PersonalTodoRuntime.ets';
import {
  ACCENT,
  ACCENT_INK,
  ERROR,
  INK,
  INK2,
  INK3,
  INK4,
  LINE,
  SURFACE,
  SURFACE2,
  WARNING_FG,
  accentEdge,
  accentSoftBg,
} from '../../design/tokens.ets';
import { FONT_SANS, FONT_SANS_MEDIUM, FONT_SANS_SEMIBOLD } from '../../design/fonts.ets';
import { Icon } from '../ui/Icon.ets';

@Component
export struct AmberTaskCenterSheet {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('darkMode') darkMode: boolean = false;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @Prop inbox: TaskInboxProjection;
  @Prop embeddedInStage: boolean = false;

  onBackToChat: () => void = (): void => {};
  onJumpToConversation: (conversationId: string) => void = (_conversationId: string): void => {};
  onDelegateSuggestion: (item: PersonalTodoItem) => void = (_item: PersonalTodoItem): void => {};

  @State private doneExpanded: boolean = false;
  private listScroller: ListScroller = new ListScroller();

  private isEmptyProjection(p: TaskInboxProjection): boolean {
    return p.activeItems.length === 0 && p.suggestedItems.length === 0 && p.recentDoneItems.length === 0;
  }

  private visibleDoneItems(p: TaskInboxProjection): TaskInboxEntry[] {
    if (this.doneExpanded || p.recentDoneItems.length <= RECENT_DONE_COMPACT_LIMIT) {
      return p.recentDoneItems;
    }
    return p.recentDoneItems.slice(0, RECENT_DONE_COMPACT_LIMIT);
  }

  private hiddenDoneCount(p: TaskInboxProjection): number {
    return Math.max(0, p.recentDoneItems.length - this.visibleDoneItems(p).length);
  }

  private handleToggleComplete(entry: TaskInboxEntry): void {
    if (!entry.canToggleComplete) return;
    const store = getPersonalTodoStore();
    if (entry.isExternal) {
      store.toggleExternalCompleted(entry.rawId).catch((): void => {});
    } else {
      store.toggleCompleted(entry.rawId).catch((): void => {});
    }
  }

  private handleTogglePin(entry: TaskInboxEntry): void {
    this.listScroller.closeAllSwipeActions();
    const store = getPersonalTodoStore();
    if (entry.isExternal) {
      store.toggleExternalPinned(entry.rawId).catch((): void => {});
    } else {
      store.togglePinned(entry.rawId).catch((): void => {});
    }
  }

  private handleDelete(entry: TaskInboxEntry): void {
    this.listScroller.closeAllSwipeActions();
    const store = getPersonalTodoStore();
    if (entry.isExternal) {
      store.dismissExternal(entry.rawId).catch((): void => {});
    } else {
      store.delete(entry.rawId).catch((): void => {});
    }
  }

  private handleClearCompleted(): void {
    getPersonalTodoStore().clearCompleted(this.inbox.completedExternalIdsInView).catch((): void => {});
  }

  private cardBorderColor(entry: TaskInboxEntry, isSuggestion: boolean): string {
    if (isSuggestion || entry.pinned) return accentEdge(this.accentColorStore);
    if (entry.statusTone === 'failed') return this.darkMode ? '#4DE9786E' : '#3DB54137';
    return LINE;
  }

  private checkboxBorderColor(entry: TaskInboxEntry): string {
    if (entry.completed) return this.accentColorStore;
    if (entry.statusTone === 'failed') return ERROR;
    if (entry.statusTone === 'attention') return WARNING_FG;
    if (entry.statusTone === 'running') return this.accentColorStore;
    return INK3;
  }

  private subtitleColor(entry: TaskInboxEntry): string {
    if (entry.statusTone === 'failed') return ERROR;
    if (entry.statusTone === 'attention') return WARNING_FG;
    return INK3;
  }

  private badgeColor(entry: TaskInboxEntry): string {
    if (entry.statusTone === 'running') return this.accentColorStore;
    if (entry.statusTone === 'attention') return WARNING_FG;
    if (entry.statusTone === 'failed') return ERROR;
    return INK3;
  }

  private badgeBgColor(entry: TaskInboxEntry): string {
    if (entry.statusTone === 'running') return accentSoftBg(this.accentColorStore);
    if (entry.statusTone === 'attention') return this.darkMode ? '#2A2418' : '#FFF8E1';
    if (entry.statusTone === 'failed') return this.darkMode ? '#2A1F1D' : '#FFF0EE';
    return SURFACE2;
  }

  private metaLineText(entry: TaskInboxEntry): string {
    const pieces: string[] = [];
    if (entry.sourceLabel !== null && entry.sourceLabel.trim().length > 0) {
      pieces.push(entry.sourceLabel.trim());
    }
    const rel: string = formatRelativeTaskTime(entry.sortTimestampMs);
    if (rel.length > 0) pieces.push(rel);
    return pieces.join(' · ');
  }

  private deadlineBadgeText(entry: TaskInboxEntry): string {
    return formatTodoDeadlineLabel(entry.dueAtMs ?? null, entry.remindAtMs ?? null, entry.completed);
  }

  private deadlineBadgeColor(entry: TaskInboxEntry): string {
    if (isTodoOverdue(entry.dueAtMs ?? null, entry.completed)) return ERROR;
    if (!entry.completed && (entry.dueAtMs ?? null) !== null) return this.accentColorStore;
    return INK3;
  }

  private deadlineBadgeBgColor(entry: TaskInboxEntry): string {
    if (isTodoOverdue(entry.dueAtMs ?? null, entry.completed)) {
      return this.darkMode ? '#2A1F1D' : '#FFF0EE';
    }
    if (!entry.completed && (entry.dueAtMs ?? null) !== null) {
      return accentSoftBg(this.accentColorStore);
    }
    return SURFACE2;
  }

  @Builder
  private PinSwipeAction(entry: TaskInboxEntry): void {
    Row({ space: 6 }) {
      Icon({ name: 'pin', iconSize: 15, color: '#FFFFFF' })
      Text(entry.pinned ? '取消置顶' : '置顶')
        .fontSize(12.5)
        .fontFamily(FONT_SANS_SEMIBOLD)
        .fontWeight(FontWeight.Medium)
        .fontColor('#FFFFFF')
        .maxLines(1)
    }
    .height('100%')
    .padding({ left: 16, right: 16 })
    .margin({ right: 6 })
    .borderRadius(14)
    .backgroundColor(this.darkMode ? '#9E6A1C' : '#D98A2B')
    .justifyContent(FlexAlign.Center)
    .alignItems(VerticalAlign.Center)
    .onClick((): void => { this.handleTogglePin(entry); })
  }

  @Builder
  private DeleteSwipeAction(entry: TaskInboxEntry): void {
    Row({ space: 6 }) {
      Text(entry.isExternal ? '清理' : '删除')
        .fontSize(12.5)
        .fontFamily(FONT_SANS_SEMIBOLD)
        .fontWeight(FontWeight.Medium)
        .fontColor('#FFFFFF')
        .maxLines(1)
      Icon({ name: 'trash', iconSize: 15, color: '#FFFFFF' })
    }
    .height('100%')
    .padding({ left: 16, right: 16 })
    .margin({ left: 6 })
    .borderRadius(14)
    .backgroundColor(this.darkMode ? '#9F352D' : '#C94A3F')
    .justifyContent(FlexAlign.Center)
    .alignItems(VerticalAlign.Center)
    .onClick((): void => { this.handleDelete(entry); })
  }

  private sectionHeaderText(section: 'active' | 'suggested' | 'done'): string {
    if (section === 'active') return `进行中与待办 · ${this.inbox.activeItems.length}`;
    if (section === 'suggested') return `为你发现 · ${this.inbox.suggestedItems.length}`;
    return `最近做过 · ${this.inbox.recentDoneItems.length}`;
  }

  @Builder
  private SectionHeaderRow(section: 'active' | 'suggested' | 'done'): void {
    Row() {
      Row({ space: 5 }) {
        if (section === 'suggested') {
          Icon({ name: 'ph_lightbulb', iconSize: 13, color: this.accentColorStore })
        }
        Text(this.sectionHeaderText(section))
          .fontSize(12)
          .fontFamily(FONT_SANS_SEMIBOLD)
          .fontWeight(FontWeight.Medium)
          .fontColor(INK3)
      }
      .alignItems(VerticalAlign.Center)

      Blank()

      if (section === 'done') {
        Text('清空已完成')
          .fontSize(12)
          .fontFamily(FONT_SANS_MEDIUM)
          .fontColor(INK3)
          .padding({ left: 8, right: 4, top: 4, bottom: 4 })
          .borderRadius(8)
          .onClick((): void => { this.handleClearCompleted(); })
      }
    }
    .width('100%')
    .padding({ left: 4, right: 4, top: 6, bottom: 2 })
    .alignItems(VerticalAlign.Center)
  }

  @Builder
  private TaskRowCard(entry: TaskInboxEntry, isSuggestion: boolean): void {
    Row({ space: 10 }) {
      // 左侧圆形勾选框 ○ / ✓
      Row() {
        Stack({ alignContent: Alignment.Center }) {
          Column()
            .width(19)
            .height(19)
            .borderRadius(999)
            .backgroundColor(entry.completed ? this.accentColorStore : Color.Transparent)
            .opacity(entry.completed ? (entry.canToggleComplete ? 0.92 : 0.55) : 1)
            .border({ width: 1.5, color: this.checkboxBorderColor(entry) })
          if (entry.completed) {
            Icon({ name: 'check', iconSize: 11, color: ACCENT_INK })
          }
        }
      }
      .width(28)
      .height(28)
      .justifyContent(FlexAlign.Center)
      .alignItems(VerticalAlign.Center)
      .accessibilityText(entry.completed ? '已完成' : '标记完成')
      .onClick((): void => { this.handleToggleComplete(entry); })

      Column({ space: 4 }) {
        Row({ space: 5 }) {
          if (entry.pinned) {
            Icon({ name: 'pin_fill', iconSize: 12, color: this.accentColorStore })
          }
          Text(entry.title)
            .fontSize(14)
            .lineHeight(19)
            .fontFamily(entry.completed ? FONT_SANS : FONT_SANS_MEDIUM)
            .fontWeight(entry.completed ? FontWeight.Normal : FontWeight.Medium)
            .fontColor(entry.completed ? INK2 : INK)
            .maxLines(2)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)

        if (entry.subtitle !== null && entry.subtitle.trim().length > 0) {
          Text(entry.subtitle)
            .fontSize(12)
            .lineHeight(16.5)
            .fontFamily(FONT_SANS)
            .fontColor(this.subtitleColor(entry))
            .maxLines(entry.completed ? 1 : 2)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .width('100%')
        }

        if ((entry.statusBadge !== null && entry.statusBadge.length > 0)
          || this.deadlineBadgeText(entry).length > 0
          || this.metaLineText(entry).length > 0) {
          Row({ space: 6 }) {
            if (entry.statusBadge !== null && entry.statusBadge.length > 0) {
              Text(entry.statusBadge)
                .fontSize(11)
                .fontFamily(FONT_SANS_MEDIUM)
                .fontWeight(FontWeight.Medium)
                .fontColor(this.badgeColor(entry))
                .padding({ left: 6, right: 6, top: 2, bottom: 2 })
                .borderRadius(6)
                .backgroundColor(this.badgeBgColor(entry))
                .maxLines(1)
            }
            if (this.deadlineBadgeText(entry).length > 0) {
              Row({ space: 3 }) {
                Icon({ name: 'clock', iconSize: 10.5, color: this.deadlineBadgeColor(entry) })
                Text(this.deadlineBadgeText(entry))
                  .fontSize(11)
                  .fontFamily(FONT_SANS_MEDIUM)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(this.deadlineBadgeColor(entry))
                  .maxLines(1)
              }
              .padding({ left: 6, right: 6, top: 2, bottom: 2 })
              .borderRadius(6)
              .backgroundColor(this.deadlineBadgeBgColor(entry))
              .alignItems(VerticalAlign.Center)
            }
            if (this.metaLineText(entry).length > 0) {
              Text(this.metaLineText(entry))
                .fontSize(11.5)
                .fontFamily(FONT_SANS)
                .fontColor(INK4)
                .maxLines(1)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
                .layoutWeight(1)
            }
          }
          .width('100%')
          .alignItems(VerticalAlign.Center)
        }
      }
      .layoutWeight(1)
      .alignItems(HorizontalAlign.Start)

      if (isSuggestion && entry.todoItem !== null) {
        Text('交给 Amber')
          .fontSize(12)
          .fontFamily(FONT_SANS_MEDIUM)
          .fontWeight(FontWeight.Medium)
          .fontColor(this.accentColorStore)
          .padding({ left: 10, right: 10, top: 6, bottom: 6 })
          .borderRadius(999)
          .backgroundColor(accentSoftBg(this.accentColorStore))
          .border({ width: 0.5, color: accentEdge(this.accentColorStore) })
          .maxLines(1)
          .onClick((): void => {
            if (entry.todoItem !== null) {
              this.onDelegateSuggestion(entry.todoItem);
            }
          })
      }
    }
    .width('100%')
    .padding({ left: 10, right: 12, top: 10, bottom: 10 })
    .borderRadius(15)
    .backgroundColor(SURFACE)
    .border({ width: 0.75, color: this.cardBorderColor(entry, isSuggestion) })
    .alignItems(VerticalAlign.Top)
    .onClick((): void => {
      if (isSuggestion && entry.todoItem !== null) {
        this.onDelegateSuggestion(entry.todoItem);
        return;
      }
      if (entry.conversationId !== null && entry.conversationId.length > 0) {
        this.onJumpToConversation(entry.conversationId);
      }
    })
  }

  @Builder
  private EmptyStateView(): void {
    Column({ space: 10 }) {
      Row() {
        Icon({ name: 'ph_listChecks', iconSize: 21, color: this.accentColorStore })
      }
      .width(44)
      .height(44)
      .borderRadius(999)
      .backgroundColor(accentSoftBg(this.accentColorStore))
      .justifyContent(FlexAlign.Center)
      .alignItems(VerticalAlign.Center)

      Text('暂无待办或进行中的任务')
        .fontSize(15)
        .fontFamily(FONT_SANS_SEMIBOLD)
        .fontWeight(FontWeight.Medium)
        .fontColor(INK)
        .textAlign(TextAlign.Center)

      Text('在对话里交代给 Amber 的事情、为你发现的下一步，以及最近完成的事都会整理在这里')
        .fontSize(13)
        .lineHeight(19)
        .fontFamily(FONT_SANS)
        .fontColor(INK3)
        .textAlign(TextAlign.Center)
        .padding({ left: 16, right: 16 })

      Text('右滑置顶 · 左滑删除或清理')
        .fontSize(11.5)
        .fontFamily(FONT_SANS)
        .fontColor(INK4)
        .textAlign(TextAlign.Center)
        .margin({ top: 2 })
    }
    .width('100%')
    .layoutWeight(1)
    .justifyContent(FlexAlign.Center)
    .alignItems(HorizontalAlign.Center)
    .padding({ left: 20, right: 20, bottom: 20 })
  }

  @Builder
  private InboxListBody(): void {
    List({ space: 8, scroller: this.listScroller }) {
      if (this.inbox.activeItems.length > 0) {
        ListItem() {
          this.SectionHeaderRow('active')
        }
        ForEach(this.inbox.activeItems, (entry: TaskInboxEntry): void => {
          ListItem() {
            this.TaskRowCard(entry, false)
          }
          .swipeAction({
            start: {
              builder: (): void => { this.PinSwipeAction(entry); },
              actionAreaDistance: 64,
              onAction: (): void => { this.handleTogglePin(entry); },
            },
            end: {
              builder: (): void => { this.DeleteSwipeAction(entry); },
              actionAreaDistance: 64,
              onAction: (): void => { this.handleDelete(entry); },
            },
            edgeEffect: SwipeEdgeEffect.Spring,
          })
        }, (entry: TaskInboxEntry): string =>
          `${entry.id}-${entry.pinned}-${entry.completed}-${entry.statusTone}-${entry.sortTimestampMs}-${entry.dueAtMs ?? 0}-${entry.remindAtMs ?? 0}-${entry.title}`)
      }

      if (this.inbox.suggestedItems.length > 0) {
        ListItem() {
          this.SectionHeaderRow('suggested')
        }
        ForEach(this.inbox.suggestedItems, (entry: TaskInboxEntry): void => {
          ListItem() {
            this.TaskRowCard(entry, true)
          }
          .swipeAction({
            start: {
              builder: (): void => { this.PinSwipeAction(entry); },
              actionAreaDistance: 64,
              onAction: (): void => { this.handleTogglePin(entry); },
            },
            end: {
              builder: (): void => { this.DeleteSwipeAction(entry); },
              actionAreaDistance: 64,
              onAction: (): void => { this.handleDelete(entry); },
            },
            edgeEffect: SwipeEdgeEffect.Spring,
          })
        }, (entry: TaskInboxEntry): string =>
          `${entry.id}-${entry.pinned}-${entry.completed}-${entry.sortTimestampMs}-${entry.dueAtMs ?? 0}-${entry.remindAtMs ?? 0}-${entry.title}`)
      }

      if (this.inbox.recentDoneItems.length > 0) {
        ListItem() {
          this.SectionHeaderRow('done')
        }
        ForEach(this.visibleDoneItems(this.inbox), (entry: TaskInboxEntry): void => {
          ListItem() {
            this.TaskRowCard(entry, false)
          }
          .swipeAction({
            start: {
              builder: (): void => { this.PinSwipeAction(entry); },
              actionAreaDistance: 64,
              onAction: (): void => { this.handleTogglePin(entry); },
            },
            end: {
              builder: (): void => { this.DeleteSwipeAction(entry); },
              actionAreaDistance: 64,
              onAction: (): void => { this.handleDelete(entry); },
            },
            edgeEffect: SwipeEdgeEffect.Spring,
          })
        }, (entry: TaskInboxEntry): string =>
          `${entry.id}-${entry.pinned}-${entry.completed}-${entry.sortTimestampMs}-${entry.dueAtMs ?? 0}-${entry.remindAtMs ?? 0}-${entry.title}`)

        if (this.inbox.recentDoneItems.length > RECENT_DONE_COMPACT_LIMIT) {
          ListItem() {
            Row({ space: 4 }) {
              Text(this.doneExpanded ? '收起' : `展开其余 ${this.hiddenDoneCount(this.inbox)} 项`)
                .fontSize(12.5)
                .fontFamily(FONT_SANS_MEDIUM)
                .fontColor(INK3)
              Icon({
                name: this.doneExpanded ? 'arrow_up' : 'chevron_down',
                iconSize: 13,
                color: INK3,
              })
            }
            .width('100%')
            .height(36)
            .justifyContent(FlexAlign.Center)
            .alignItems(VerticalAlign.Center)
            .borderRadius(12)
            .onClick((): void => { this.doneExpanded = !this.doneExpanded; })
          }
        }
      }
    }
    .width('100%')
    .layoutWeight(1)
    .scrollBar(BarState.Off)
    .edgeEffect(EdgeEffect.Spring)
  }

  build(): void {
    Column({ space: 8 }) {
      if (!this.embeddedInStage) {
        // 顶栏：标题「任务」+ 短副标题「待办、建议与回顾」，右侧仅保留干净圆形关闭钮
        Row({ space: 10 }) {
          Column({ space: 2 }) {
            Text('任务')
              .fontSize(16.5)
              .fontFamily(FONT_SANS_SEMIBOLD)
              .fontWeight(FontWeight.Bold)
              .fontColor(INK)
            Text('待办、建议与回顾')
              .fontSize(12)
              .fontFamily(FONT_SANS)
              .fontColor(INK3)
          }
          .alignItems(HorizontalAlign.Start)
          .layoutWeight(1)

          Row() {
            Icon({ name: 'close', iconSize: 15, color: INK2 })
          }
          .width(34)
          .height(34)
          .borderRadius(999)
          .backgroundColor(SURFACE2)
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .accessibilityText('关闭任务面板')
          .onClick((): void => { this.onBackToChat(); })
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)
        .padding({ left: 2, right: 2, bottom: 2 })
      }

      if (this.isEmptyProjection(this.inbox)) {
        this.EmptyStateView()
      } else {
        this.InboxListBody()
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
    .height('100%')
    .padding(this.embeddedInStage
      ? { left: 20, right: 20, top: 8, bottom: 16 }
      : { left: 16, right: 16, top: 2, bottom: 10 })
  }
}

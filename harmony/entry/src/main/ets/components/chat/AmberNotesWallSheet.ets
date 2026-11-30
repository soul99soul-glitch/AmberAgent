// AmberNotesWallSheet — 底栏第 3 Tab「动态」Markdown 便签墙面板
// 对齐 Android PersonalNotesWallPanel.kt 定稿：
// - 标题「动态」+ 副标题「主动留言与发现」；主交互面零配置表单/开关/运行日志
// - 顶栏右侧简洁圆形齿轮钮直达「设置 → 主动任务与定时」+ 干净圆形关闭钮
// - 统一汇聚 leave_note、本机 Cron/Heartbeat 与云端 ProactiveCard；区分主化身与专职 Bot 署名头像
// - 暖纸 Bento 布局：顶部通栏焦点明信片 + 下方 2 列错落便签墙（空态禁用星星/Sparkles）
// - 卡片预览解析 Markdown 内联样式（绝不裸露 **、###、[文本](链接)）；点击弹出详情 Sheet（showClose: false + 自定义关闭钮），
//   正文复用对话气泡 MarkdownText 完整排版，底部提供「接着聊」「置顶」「知道了」

import type {
  NotePreviewInlineSpan,
  NotesWallEntry,
  NotesWallProjection,
  SpecialistBot,
} from '@amber/chat-domain';
import {
  DEFAULT_AGENT_SOUL_NAME,
  DEFAULT_SPECIALIST_BOT_EMOJI,
  buildNotesWallProjection,
  findNotesWallEntryById,
  flattenNotePreviewSpans,
  formatRelativeTaskTime,
  parseNotePreviewMarkdown,
  stripNoteMarkdownSyntax,
} from '@amber/chat-domain';
import { ChatCloudDialogueSession } from '../../platform_impl/chat/ChatCloudDialogueSession.ets';
import {
  APP_STORAGE_AGENT_NOTES_EPOCH,
  getAgentNotesStore,
  hydrateAgentNotesStore,
} from '../../platform_impl/AgentNotesRuntime.ets';
import {
  APP_STORAGE_MAIN_CONVERSATION_ID,
  APP_STORAGE_SPECIALIST_BOTS_EPOCH,
  getMainConversationIdSync,
  getSpecialistBotStore,
  hydrateSpecialistBotStore,
} from '../../platform_impl/SpecialistBotRuntime.ets';
import {
  ACCENT,
  ACCENT_INK,
  BG,
  INK,
  INK2,
  INK3,
  INK4,
  LINE,
  SURFACE,
  SURFACE2,
  accentEdge,
  accentSoftBg,
} from '../../design/tokens.ets';
import { FONT_MONO, FONT_SANS, FONT_SANS_MEDIUM, FONT_SANS_SEMIBOLD } from '../../design/fonts.ets';
import { AmberPersonaMedallion } from './AmberPersonaMedallion.ets';
import { MarkdownText } from '../MarkdownText.ets';
import { Icon } from '../ui/Icon.ets';

interface StaggeredNoteColumns {
  left: NotesWallEntry[];
  right: NotesWallEntry[];
}

@Component
export struct AmberNotesWallSheet {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('darkMode') darkMode: boolean = false;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('agentSoulDisplayName') agentSoulDisplayName: string = DEFAULT_AGENT_SOUL_NAME;
  @StorageProp('agentSoulIsDefault') agentSoulIsDefault: boolean = true;
  @StorageProp(APP_STORAGE_AGENT_NOTES_EPOCH) notesEpoch: number = 0;
  @StorageProp(APP_STORAGE_SPECIALIST_BOTS_EPOCH) botsEpoch: number = 0;
  @StorageProp(APP_STORAGE_MAIN_CONVERSATION_ID) mainConversationIdStore: string = '';
  @ObjectLink cloudDialogue: ChatCloudDialogueSession;

  onBackToChat: () => void = (): void => {};
  onOpenProactiveSettings: () => void = (): void => {};
  onContinueInChat: (entry: NotesWallEntry) => void = (_entry: NotesWallEntry): void => {};

  @State private selectedNoteId: string = '';

  aboutToAppear(): void {
    hydrateAgentNotesStore().catch((): void => {});
    hydrateSpecialistBotStore().catch((): void => {});
  }

  private currentProjection(): NotesWallProjection {
    if (this.notesEpoch < 0 || this.botsEpoch < 0 || this.cloudDialogue.uiTick < 0) {
      return { focusNote: null, gridNotes: [], unreadCount: 0 };
    }
    const mainId: string = this.mainConversationIdStore.trim().length > 0
      ? this.mainConversationIdStore.trim()
      : getMainConversationIdSync();
    const bots: SpecialistBot[] = getSpecialistBotStore().list();
    return buildNotesWallProjection({
      notesState: getAgentNotesStore().snapshot(),
      cloudCards: this.cloudDialogue.proactiveCards,
      mainConversationId: mainId,
      mainPersonaName: this.agentSoulDisplayName,
      specialistBots: bots,
    });
  }

  private isEmptyProjection(p: NotesWallProjection): boolean {
    return p.focusNote === null && p.gridNotes.length === 0;
  }

  private selectedEntry(): NotesWallEntry | null {
    return findNotesWallEntryById(this.currentProjection(), this.selectedNoteId);
  }

  private openDetail(entry: NotesWallEntry): void {
    if (!entry.read) {
      this.markEntryRead(entry);
    }
    this.selectedNoteId = entry.id;
  }

  private markEntryRead(entry: NotesWallEntry): void {
    const store = getAgentNotesStore();
    if (entry.isCloudCard) {
      store.markCloudCardRead(entry.rawId).catch((): void => {});
    } else {
      store.markRead(entry.rawId).catch((): void => {});
    }
  }

  private toggleEntryPin(entry: NotesWallEntry): void {
    const store = getAgentNotesStore();
    if (entry.isCloudCard) {
      store.toggleCloudCardPinned(entry.rawId).catch((): void => {});
    } else {
      store.togglePinned(entry.rawId).catch((): void => {});
    }
  }

  private archiveEntry(entry: NotesWallEntry): void {
    this.selectedNoteId = '';
    const store = getAgentNotesStore();
    if (entry.isCloudCard) {
      store.archiveCloudCard(entry.rawId).catch((): void => {});
      this.cloudDialogue.dismissProactiveCard(entry.rawId, entry.conversationId ?? '').catch((): void => {});
    } else {
      store.archive(entry.rawId).catch((): void => {});
    }
  }

  private continueEntryInChat(entry: NotesWallEntry): void {
    this.selectedNoteId = '';
    this.onContinueInChat(entry);
  }

  private splitIntoStaggeredColumns(notes: NotesWallEntry[]): StaggeredNoteColumns {
    const left: NotesWallEntry[] = [];
    const right: NotesWallEntry[] = [];
    let leftWeight: number = 0;
    let rightWeight: number = 0;
    for (const note of notes) {
      const estWeight: number = 48 + Math.min(120, Math.ceil(stripNoteMarkdownSyntax(note.body).length * 0.9));
      if (leftWeight <= rightWeight) {
        left.push(note);
        leftWeight += estWeight;
      } else {
        right.push(note);
        rightWeight += estWeight;
      }
    }
    return { left, right };
  }

  private focusCardFill(): string {
    return this.darkMode ? '#241E18' : '#F8EFE1';
  }

  private stickyPaperFill(seedKey: string): string {
    let hash: number = 0;
    for (let i: number = 0; i < seedKey.length; i++) {
      hash = ((hash * 31) + seedKey.charCodeAt(i)) | 0;
    }
    const bucket: number = Math.abs(hash) % 4;
    if (this.darkMode) {
      if (bucket === 0) return SURFACE;
      if (bucket === 1) return '#221F1A';
      if (bucket === 2) return '#241D18';
      return '#1D221D';
    }
    if (bucket === 0) return '#FFFAF0';
    if (bucket === 1) return '#F7F2E8';
    if (bucket === 2) return '#FBF1EA';
    return '#F2F4EC';
  }

  private shouldShowBodyPreview(entry: NotesWallEntry): boolean {
    if (entry.body.trim().length === 0) return false;
    const stripped: string = stripNoteMarkdownSyntax(entry.body);
    return stripped.length > 0 && stripped !== entry.title;
  }

  private previewSpans(entry: NotesWallEntry): NotePreviewInlineSpan[] {
    return flattenNotePreviewSpans(parseNotePreviewMarkdown(entry.body));
  }

  private spanFontColor(span: NotePreviewInlineSpan): string {
    if (span.kind === 'bold' || span.kind === 'bold_italic') return INK;
    if (span.kind === 'code') return this.accentColorStore;
    return INK2;
  }

  private spanFontWeight(span: NotePreviewInlineSpan): FontWeight {
    if (span.kind === 'bold' || span.kind === 'bold_italic') return FontWeight.Bold;
    return FontWeight.Normal;
  }

  private spanFontStyle(span: NotePreviewInlineSpan): FontStyle {
    if (span.kind === 'italic' || span.kind === 'bold_italic') return FontStyle.Italic;
    return FontStyle.Normal;
  }

  @Builder
  private AuthorAvatar(entry: NotesWallEntry, diameter: number): void {
    if (entry.isMainPersona) {
      AmberPersonaMedallion({
        medallionSize: diameter,
        displayName: entry.authorName,
        isDefault: this.agentSoulIsDefault,
        sending: false,
        mood: 'idle',
        sheetOpen: true,
      })
    } else {
      Row() {
        Text(entry.authorAvatarEmoji !== null && entry.authorAvatarEmoji.trim().length > 0
          ? entry.authorAvatarEmoji
          : DEFAULT_SPECIALIST_BOT_EMOJI)
          .fontSize(Math.round(diameter * 0.54))
      }
      .width(diameter)
      .height(diameter)
      .borderRadius(999)
      .backgroundColor(accentSoftBg(this.accentColorStore))
      .justifyContent(FlexAlign.Center)
      .alignItems(VerticalAlign.Center)
    }
  }

  @Builder
  private MarkdownPreviewText(entry: NotesWallEntry, fontSize: number, lineHeight: number, maxLines: number): void {
    Text() {
      ForEach(this.previewSpans(entry), (span: NotePreviewInlineSpan, idx: number): void => {
        Span(span.text)
          .fontSize(span.kind === 'code' ? fontSize - 1 : fontSize)
          .fontFamily(span.kind === 'code' ? FONT_MONO : FONT_SANS)
          .fontWeight(this.spanFontWeight(span))
          .fontStyle(this.spanFontStyle(span))
          .fontColor(this.spanFontColor(span))
          .decoration({
            type: span.kind === 'strike' ? TextDecorationType.LineThrough : TextDecorationType.None,
            color: INK3,
          })
      }, (span: NotePreviewInlineSpan, idx: number): string => `${entry.id}-sp-${idx}-${span.kind}-${span.text.length}`)
    }
    .fontSize(fontSize)
    .lineHeight(lineHeight)
    .fontColor(INK2)
    .maxLines(maxLines)
    .textOverflow({ overflow: TextOverflow.Ellipsis })
    .width('100%')
  }

  @Builder
  private FocusPostcard(entry: NotesWallEntry): void {
    Column({ space: 8 }) {
      Row({ space: 10 }) {
        this.AuthorAvatar(entry, 34)
        Column({ space: 1 }) {
          Text(entry.authorName)
            .fontSize(13)
            .fontFamily(FONT_SANS_SEMIBOLD)
            .fontWeight(FontWeight.Medium)
            .fontColor(INK)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          if (formatRelativeTaskTime(entry.createdAtMs).length > 0) {
            Text(formatRelativeTaskTime(entry.createdAtMs))
              .fontSize(11.5)
              .fontFamily(FONT_SANS)
              .fontColor(INK4)
              .maxLines(1)
          }
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        if (entry.pinned) {
          Icon({ name: 'pin_fill', iconSize: 14, color: this.accentColorStore })
        }
        if (!entry.read) {
          Column()
            .width(8)
            .height(8)
            .borderRadius(999)
            .backgroundColor(this.accentColorStore)
        }
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)

      if (entry.title.length > 0) {
        Text(entry.title)
          .fontSize(15.5)
          .lineHeight(21)
          .fontFamily(FONT_SANS_SEMIBOLD)
          .fontWeight(FontWeight.Bold)
          .fontColor(INK)
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .width('100%')
      }

      if (this.shouldShowBodyPreview(entry)) {
        this.MarkdownPreviewText(entry, 13, 19, 3)
      }
    }
    .width('100%')
    .padding({ left: 15, right: 15, top: 13, bottom: 13 })
    .borderRadius(18)
    .backgroundColor(this.focusCardFill())
    .border({ width: 0.75, color: accentEdge(this.accentColorStore) })
    .onClick((): void => { this.openDetail(entry); })
  }

  @Builder
  private StickyNoteCard(entry: NotesWallEntry): void {
    Column({ space: 7 }) {
      Row({ space: 6 }) {
        this.AuthorAvatar(entry, 22)
        Text(entry.authorName)
          .fontSize(11.5)
          .fontFamily(FONT_SANS_MEDIUM)
          .fontColor(INK3)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .layoutWeight(1)
        if (entry.pinned) {
          Icon({ name: 'pin_fill', iconSize: 11, color: this.accentColorStore })
        }
        if (!entry.read) {
          Column()
            .width(6)
            .height(6)
            .borderRadius(999)
            .backgroundColor(this.accentColorStore)
        }
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)

      if (entry.title.length > 0) {
        Text(entry.title)
          .fontSize(13.5)
          .lineHeight(18.5)
          .fontFamily(FONT_SANS_SEMIBOLD)
          .fontWeight(FontWeight.Medium)
          .fontColor(INK)
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .width('100%')
      }

      if (this.shouldShowBodyPreview(entry)) {
        this.MarkdownPreviewText(entry, 12.5, 18, 4)
      }

      if (formatRelativeTaskTime(entry.createdAtMs).length > 0) {
        Text(formatRelativeTaskTime(entry.createdAtMs))
          .fontSize(10.5)
          .fontFamily(FONT_SANS)
          .fontColor(INK4)
          .maxLines(1)
          .width('100%')
      }
    }
    .width('100%')
    .padding({ left: 12, right: 12, top: 11, bottom: 11 })
    .borderRadius(16)
    .backgroundColor(this.stickyPaperFill(entry.id))
    .border({
      width: 0.75,
      color: (entry.pinned || !entry.read) ? accentEdge(this.accentColorStore) : LINE,
    })
    .alignItems(HorizontalAlign.Start)
    .onClick((): void => { this.openDetail(entry); })
  }

  @Builder
  private EmptyStateView(): void {
    Column({ space: 10 }) {
      Row() {
        Icon({ name: 'ph_notebook', iconSize: 21, color: this.accentColorStore })
      }
      .width(46)
      .height(46)
      .borderRadius(999)
      .backgroundColor(accentSoftBg(this.accentColorStore))
      .justifyContent(FlexAlign.Center)
      .alignItems(VerticalAlign.Center)

      Text('还没有动态便签')
        .fontSize(15)
        .fontFamily(FONT_SANS_SEMIBOLD)
        .fontWeight(FontWeight.Medium)
        .fontColor(INK)
        .textAlign(TextAlign.Center)

      Text('定时巡检、主动提醒，或 Amber 与专职 Bot 留给你的阶段发现都会贴在这面便签墙上')
        .fontSize(13)
        .lineHeight(19)
        .fontFamily(FONT_SANS)
        .fontColor(INK3)
        .textAlign(TextAlign.Center)
        .padding({ left: 16, right: 16 })

      Text('设置主动任务与定时')
        .fontSize(13)
        .fontFamily(FONT_SANS_MEDIUM)
        .fontWeight(FontWeight.Medium)
        .fontColor(this.accentColorStore)
        .padding({ left: 16, right: 16, top: 9, bottom: 9 })
        .margin({ top: 4 })
        .borderRadius(999)
        .backgroundColor(accentSoftBg(this.accentColorStore))
        .border({ width: 0.75, color: accentEdge(this.accentColorStore) })
        .onClick((): void => { this.onOpenProactiveSettings(); })
    }
    .width('100%')
    .layoutWeight(1)
    .justifyContent(FlexAlign.Center)
    .alignItems(HorizontalAlign.Center)
    .padding({ left: 20, right: 20, bottom: 20 })
  }

  @Builder
  private StaggeredWallBody(projection: NotesWallProjection): void {
    Scroll() {
      Column({ space: 10 }) {
        if (projection.focusNote !== null) {
          this.FocusPostcard(projection.focusNote)
        }

        if (projection.gridNotes.length > 0) {
          Row({ space: 10 }) {
            Column({ space: 10 }) {
              ForEach(this.splitIntoStaggeredColumns(projection.gridNotes).left, (entry: NotesWallEntry): void => {
                this.StickyNoteCard(entry)
              }, (entry: NotesWallEntry): string =>
                `l-${entry.id}-${entry.pinned}-${entry.read}-${entry.createdAtMs}`)
            }
            .layoutWeight(1)
            .alignItems(HorizontalAlign.Start)

            Column({ space: 10 }) {
              ForEach(this.splitIntoStaggeredColumns(projection.gridNotes).right, (entry: NotesWallEntry): void => {
                this.StickyNoteCard(entry)
              }, (entry: NotesWallEntry): string =>
                `r-${entry.id}-${entry.pinned}-${entry.read}-${entry.createdAtMs}`)
            }
            .layoutWeight(1)
            .alignItems(HorizontalAlign.Start)
          }
          .width('100%')
          .alignItems(VerticalAlign.Top)
        }
      }
      .width('100%')
      .padding({ top: 4, bottom: 12 })
    }
    .width('100%')
    .layoutWeight(1)
    .align(Alignment.TopStart)
    .scrollBar(BarState.Off)
    .edgeEffect(EdgeEffect.Spring)
  }

  @Builder
  private NoteDetailSheetContent(): void {
    if (this.selectedEntry() !== null) {
      this.NoteDetailBody(this.selectedEntry()!)
    }
  }

  @Builder
  private NoteDetailBody(entry: NotesWallEntry): void {
    Column({ space: 14 }) {
      // 详情顶栏：署名头像 + 相对时间 + 置顶标记 + 自定义圆形关闭钮（配合 showClose: false）
      Row({ space: 10 }) {
        this.AuthorAvatar(entry, 38)
        Column({ space: 2 }) {
          Text(entry.authorName)
            .fontSize(15)
            .fontFamily(FONT_SANS_SEMIBOLD)
            .fontWeight(FontWeight.Medium)
            .fontColor(INK)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          if (formatRelativeTaskTime(entry.createdAtMs).length > 0) {
            Text(formatRelativeTaskTime(entry.createdAtMs))
              .fontSize(12)
              .fontFamily(FONT_SANS)
              .fontColor(INK4)
          }
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        if (entry.pinned) {
          Icon({ name: 'pin_fill', iconSize: 16, color: this.accentColorStore })
        }

        Row() {
          Icon({ name: 'close', iconSize: 16, color: INK2 })
        }
        .width(34)
        .height(34)
        .borderRadius(999)
        .backgroundColor(SURFACE2)
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .accessibilityText('关闭便签详情')
        .onClick((): void => { this.selectedNoteId = ''; })
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)

      // 正文区：清洗后的标题 + 复用对话气泡 MarkdownText 完整排版
      Scroll() {
        Column({ space: 10 }) {
          if (entry.title.length > 0) {
            Text(entry.title)
              .fontSize(18)
              .lineHeight(25)
              .fontFamily(FONT_SANS_SEMIBOLD)
              .fontWeight(FontWeight.Bold)
              .fontColor(INK)
              .width('100%')
          }
          if (this.shouldShowBodyPreview(entry)) {
            MarkdownText({
              content: entry.body,
              fontSize: 14.5,
              fontColor: INK2,
              fillWidth: true,
              streaming: false,
            })
          }
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
        .padding({ bottom: 8 })
      }
      .width('100%')
      .layoutWeight(1)
      .align(Alignment.TopStart)
      .scrollBar(BarState.Auto)

      // 底部操作栏：接着聊 / 置顶 / 知道了
      Row({ space: 8 }) {
        Row({ space: 6 }) {
          Icon({ name: 'ph_chatCircleDots', iconSize: 15, color: ACCENT_INK })
          Text('接着聊')
            .fontSize(13.5)
            .fontFamily(FONT_SANS_SEMIBOLD)
            .fontWeight(FontWeight.Medium)
            .fontColor(ACCENT_INK)
            .maxLines(1)
        }
        .layoutWeight(1)
        .height(42)
        .borderRadius(999)
        .backgroundColor(this.accentColorStore)
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .onClick((): void => { this.continueEntryInChat(entry); })

        Row() {
          Text(entry.pinned ? '取消置顶' : '置顶')
            .fontSize(13)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(entry.pinned ? this.accentColorStore : INK2)
            .maxLines(1)
        }
        .height(42)
        .padding({ left: 15, right: 15 })
        .borderRadius(999)
        .backgroundColor(SURFACE)
        .border({ width: 0.75, color: entry.pinned ? accentEdge(this.accentColorStore) : LINE })
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .onClick((): void => { this.toggleEntryPin(entry); })

        Row() {
          Text('知道了')
            .fontSize(13)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK3)
            .maxLines(1)
        }
        .height(42)
        .padding({ left: 15, right: 15 })
        .borderRadius(999)
        .backgroundColor(SURFACE)
        .border({ width: 0.75, color: LINE })
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .onClick((): void => { this.archiveEntry(entry); })
      }
      .width('100%')
      .padding({ top: 4 })
    }
    .width('100%')
    .height('100%')
    .padding({ left: 20, right: 20, top: 8, bottom: 24 })
    .backgroundColor(BG)
  }

  build(): void {
    Column({ space: 8 }) {
      // 顶栏：标题「动态」+ 副标题「主动留言与发现」+ 右侧简洁齿轮钮与圆形关闭钮
      Row({ space: 8 }) {
        Column({ space: 2 }) {
          Text('动态')
            .fontSize(16.5)
            .fontFamily(FONT_SANS_SEMIBOLD)
            .fontWeight(FontWeight.Bold)
            .fontColor(INK)
          Text('主动留言与发现')
            .fontSize(12)
            .fontFamily(FONT_SANS)
            .fontColor(INK3)
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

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

        Row() {
          Icon({ name: 'close', iconSize: 15, color: INK2 })
        }
        .width(34)
        .height(34)
        .borderRadius(999)
        .backgroundColor(SURFACE2)
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .accessibilityText('关闭动态面板')
        .onClick((): void => { this.onBackToChat(); })
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)
      .padding({ left: 2, right: 2, bottom: 2 })

      if (this.isEmptyProjection(this.currentProjection())) {
        this.EmptyStateView()
      } else {
        this.StaggeredWallBody(this.currentProjection())
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
    .height('100%')
    .padding({ left: 16, right: 16, top: 2, bottom: 10 })
    .bindSheet(this.selectedNoteId.length > 0, this.NoteDetailSheetContent(), {
      height: SheetSize.LARGE,
      detents: [SheetSize.MEDIUM, SheetSize.LARGE],
      showClose: false,
      dragBar: true,
      backgroundColor: BG,
      onDisappear: (): void => { this.selectedNoteId = ''; },
    })
  }
}

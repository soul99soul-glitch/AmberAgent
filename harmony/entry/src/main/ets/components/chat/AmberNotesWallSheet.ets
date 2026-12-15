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
  SubAgentResolvedPixelIdentity,
} from '@amber/chat-domain';
import {
  DEFAULT_AGENT_SOUL_NAME,
  DEFAULT_SPECIALIST_BOT_EMOJI,
  buildNotesWallProjection,
  findNotesWallEntryById,
  flattenNotePreviewSpans,
  formatRelativeTaskTime,
  parseNotePreviewMarkdown,
  resolveSubAgentPixelIdentity,
  sanitizeNoteBody,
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
  APP_STORAGE_PROACTIVE_PIXEL_EPOCH,
  getProactivePixelHelperStore,
} from '../../platform_impl/ProactivePixelHelperStore.ets';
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
import { SubAgentAvatar } from '../SubAgentAvatar.ets';
import { MarkdownText } from '../MarkdownText.ets';
import { Icon } from '../ui/Icon.ets';

interface NotesWallContent {
  projection: NotesWallProjection;
}

interface NoteDetailContent {
  entry: NotesWallEntry;
}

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
  @StorageProp(APP_STORAGE_PROACTIVE_PIXEL_EPOCH) proactivePixelEpoch: number = 0;
  @ObjectLink @Watch('onCloudDialogueChanged') cloudDialogue: ChatCloudDialogueSession;
  @Prop embeddedInStage: boolean = false;

  onBackToChat: () => void = (): void => {};
  onOpenProactiveSettings: () => void = (): void => {};
  onContinueInChat: (entry: NotesWallEntry) => void = (_entry: NotesWallEntry): void => {};

  @State private detailOpen: boolean = false;
  @State private selectedNote: NotesWallEntry | null = null;

  aboutToAppear(): void {
    hydrateAgentNotesStore().catch((): void => {});
    hydrateSpecialistBotStore().catch((): void => {});
    this.syncCloudPixelHelpersAsync();
  }

  private onCloudDialogueChanged(): void {
    this.syncCloudPixelHelpersAsync();
  }

  private syncCloudPixelHelpersAsync(): void {
    const keys: string[] = [];
    for (const card of this.cloudDialogue.proactiveCards) {
      const id: string = card.signalId.trim();
      if (id.length > 0) keys.push(id);
    }
    const store = getProactivePixelHelperStore();
    if (keys.length === 0) {
      store.hydrate().catch((): void => {});
      return;
    }
    store.ensureAssignedAsync(keys).catch((): void => {});
  }

  private isCloudPixelHelperEntry(entry: NotesWallEntry): boolean {
    return entry.isCloudCard && entry.authorBotId === null;
  }

  private cloudHelperIdentity(entry: NotesWallEntry): SubAgentResolvedPixelIdentity {
    const nick: string | null = this.proactivePixelEpoch >= 0
      ? getProactivePixelHelperStore().nicknameFor(entry.rawId)
      : null;
    return resolveSubAgentPixelIdentity({
      nickname: nick,
      fallbackIdentity: `cloud:${entry.rawId}`,
    });
  }

  private displayAuthorName(entry: NotesWallEntry): string {
    if (this.isCloudPixelHelperEntry(entry)) {
      return this.cloudHelperIdentity(entry).displayName;
    }
    return entry.authorName;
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

  private focusEntries(projection: NotesWallProjection): NotesWallEntry[] {
    return projection.focusNote === null ? [] : [projection.focusNote];
  }

  private isEmptyProjection(p: NotesWallProjection): boolean {
    return p.focusNote === null && p.gridNotes.length === 0;
  }

  private selectedEntry(): NotesWallEntry | null {
    if (this.selectedNote === null) return null;
    // An archived entry leaves the wall before the sheet finishes closing.
    return findNotesWallEntryById(this.currentProjection(), this.selectedNote.id) ?? this.selectedNote;
  }

  private openDetail(entry: NotesWallEntry): void {
    this.selectedNote = entry;
    this.detailOpen = true;
    if (!entry.read) {
      this.markEntryRead(entry);
    }
  }

  private showFeedbackToast(message: string): void {
    try {
      this.getUIContext().getPromptAction().showToast({ message });
    } catch {
      // Ignore toast display error if UI context is already detaching
    }
  }

  private markEntryRead(entry: NotesWallEntry, showFeedback: boolean = false): void {
    const store = getAgentNotesStore();
    const update: Promise<boolean> = entry.isCloudCard
      ? store.markCloudCardRead(entry.rawId)
      : store.markRead(entry.rawId);
    update.then((changed: boolean): void => {
      if (showFeedback && changed) {
        this.showFeedbackToast('已标记为已读');
      }
    }).catch((): void => {
      if (showFeedback) {
        this.showFeedbackToast('暂时无法更新已读状态，请重试');
      }
    });
  }

  private toggleEntryPin(entry: NotesWallEntry): void {
    const store = getAgentNotesStore();
    const update: Promise<boolean> = entry.isCloudCard
      ? store.toggleCloudCardPinned(entry.rawId)
      : store.togglePinned(entry.rawId);
    update.then((pinned: boolean): void => {
      this.showFeedbackToast(pinned ? '已置顶到动态顶部' : '已取消置顶');
    }).catch((): void => { this.showFeedbackToast('暂时无法更新置顶，请重试'); });
  }

  private async archiveEntry(entry: NotesWallEntry): Promise<void> {
    const store = getAgentNotesStore();
    let archived: boolean;
    try {
      archived = entry.isCloudCard ? await store.archiveCloudCard(entry.rawId) : await store.archive(entry.rawId);
    } catch {
      this.showFeedbackToast('暂时无法归档，请重试');
      return;
    }
    if (this.selectedNote?.id === entry.id) this.detailOpen = false;
    if (archived) {
      this.showFeedbackToast('已归档这条动态');
    }
    if (archived && entry.isCloudCard) {
      await this.cloudDialogue.dismissProactiveCard(entry.rawId, entry.conversationId ?? '');
    }
  }

  private async deleteLocalEntry(entry: NotesWallEntry): Promise<void> {
    if (entry.isCloudCard) {
      await this.archiveEntry(entry);
      return;
    }
    const store = getAgentNotesStore();
    let deleted: boolean;
    try {
      deleted = await store.deleteNote(entry.rawId);
    } catch {
      this.showFeedbackToast('暂时无法删除，请重试');
      return;
    }
    if (this.selectedNote?.id === entry.id) this.detailOpen = false;
    if (deleted) {
      this.showFeedbackToast('已删除这条便签');
    }
  }

  private continueEntryInChat(entry: NotesWallEntry): void {
    if (!entry.read) {
      this.markEntryRead(entry, false);
    }
    this.detailOpen = false;
    this.onContinueInChat(entry);
  }

  private entryMetaText(entry: NotesWallEntry): string {
    const parts: string[] = [];
    if (entry.sourceBadgeLabel !== null && entry.sourceBadgeLabel.trim().length > 0) {
      parts.push(entry.sourceBadgeLabel.trim());
    }
    const rel: string = formatRelativeTaskTime(entry.createdAtMs);
    if (rel.length > 0) parts.push(rel);
    return parts.join(' · ');
  }

  private stickyCardMenu(entry: NotesWallEntry): MenuElement[] {
    const items: MenuElement[] = [
      {
        value: '接着聊',
        action: (): void => { this.continueEntryInChat(entry); },
      },
    ];
    if (!entry.read) {
      items.push({
        value: '标记已读',
        action: (): void => { this.markEntryRead(entry, true); },
      });
    }
    items.push({
      value: entry.pinned ? '取消置顶' : '置顶',
      action: (): void => { this.toggleEntryPin(entry); },
    });
    items.push({
      value: '归档',
      action: (): void => { this.archiveEntry(entry).catch((): void => {}); },
    });
    if (!entry.isCloudCard) {
      items.push({
        value: '删除',
        action: (): void => { this.deleteLocalEntry(entry).catch((): void => {}); },
      });
    }
    return items;
  }

  private splitIntoStaggeredColumns(notes: NotesWallEntry[]): StaggeredNoteColumns {
    const left: NotesWallEntry[] = [];
    const right: NotesWallEntry[] = [];
    let leftWeight: number = 0;
    let rightWeight: number = 0;
    for (const note of notes) {
      const estWeight: number = 48 + Math.min(120, Math.ceil(sanitizeNoteBody(note.body).length * 0.9));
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
    return this.darkMode ? '#262019' : '#F8EFE1';
  }

  private helperMedallionFill(): string {
    return this.darkMode ? '#2F2820' : '#EFE5D5';
  }

  private stickyPaperFill(seedKey: string): string {
    let hash: number = 0;
    for (let i: number = 0; i < seedKey.length; i++) {
      hash = ((hash * 31) + seedKey.charCodeAt(i)) | 0;
    }
    const bucket: number = Math.abs(hash) % 4;
    if (this.darkMode) {
      if (bucket === 0) return SURFACE;
      if (bucket === 1) return '#231F1A';
      if (bucket === 2) return '#261E19';
      return '#1D231E';
    }
    if (bucket === 0) return '#FFFAF0';
    if (bucket === 1) return '#F7F2E8';
    if (bucket === 2) return '#FBF1EA';
    return '#F2F4EC';
  }

  private shouldShowBodyPreview(entry: NotesWallEntry): boolean {
    if (entry.body.trim().length === 0) return false;
    const stripped: string = stripNoteMarkdownSyntax(sanitizeNoteBody(entry.body));
    return stripped.length > 0 && stripped !== entry.title;
  }

  private previewSpans(entry: NotesWallEntry): NotePreviewInlineSpan[] {
    return flattenNotePreviewSpans(parseNotePreviewMarkdown(sanitizeNoteBody(entry.body)));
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
    if (this.isCloudPixelHelperEntry(entry)) {
      Row() {
        SubAgentAvatar({
          subagentId: this.cloudHelperIdentity(entry).avatarIdentity,
          name: this.cloudHelperIdentity(entry).displayName,
          avatarSize: Math.max(16, Math.round(diameter * 0.78)),
        })
      }
      .width(diameter)
      .height(diameter)
      .borderRadius(Math.max(7, Math.round(diameter * 0.3)))
      .backgroundColor(this.helperMedallionFill())
      .border({ width: 0.5, color: LINE })
      .justifyContent(FlexAlign.Center)
      .alignItems(VerticalAlign.Center)
    } else if (entry.isMainPersona) {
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
    Column({ space: 10 }) {
      Column({ space: 8 }) {
        Row({ space: 10 }) {
          this.AuthorAvatar(entry, 34)
          Column({ space: 2 }) {
            Row({ space: 5 }) {
              Text(this.displayAuthorName(entry))
                .fontSize(13)
                .fontFamily(FONT_SANS_SEMIBOLD)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK)
                .maxLines(1)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
                .constraintSize({ maxWidth: '64%' })
              if (this.isCloudPixelHelperEntry(entry)) {
                Text('捎来消息')
                  .fontSize(11.5)
                  .fontFamily(FONT_SANS)
                  .fontColor(INK3)
                  .maxLines(1)
              }
            }
            .alignItems(VerticalAlign.Center)

            if (this.entryMetaText(entry).length > 0) {
              Row({ space: 6 }) {
                if (entry.sourceBadgeLabel !== null && entry.sourceBadgeLabel.trim().length > 0) {
                  Text(entry.sourceBadgeLabel.trim())
                    .fontSize(10.5)
                    .fontFamily(FONT_SANS_MEDIUM)
                    .fontColor(this.accentColorStore)
                    .padding({ left: 6, right: 6, top: 1.5, bottom: 1.5 })
                    .borderRadius(999)
                    .backgroundColor(accentSoftBg(this.accentColorStore))
                    .maxLines(1)
                }
                if (formatRelativeTaskTime(entry.createdAtMs).length > 0) {
                  Text(formatRelativeTaskTime(entry.createdAtMs))
                    .fontSize(11)
                    .fontFamily(FONT_SANS)
                    .fontColor(INK4)
                    .maxLines(1)
                }
              }
              .alignItems(VerticalAlign.Center)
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
            .lineHeight(21.5)
            .fontFamily(FONT_SANS_SEMIBOLD)
            .fontWeight(FontWeight.Bold)
            .fontColor(INK)
            .maxLines(2)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .width('100%')
        }

        if (this.shouldShowBodyPreview(entry)) {
          this.MarkdownPreviewText(entry, 13, 19.5, 3)
        }
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
      .onClick((): void => { this.openDetail(entry); })

      // 轻分割线 + 快捷操作底栏（置顶 / 知道了 / 接着聊）
      Row()
        .width('100%')
        .height(0.5)
        .backgroundColor(LINE)
        .opacity(0.75)

      Row({ space: 8 }) {
        Row({ space: 4 }) {
          Icon({
            name: entry.pinned ? 'pin_fill' : 'pin',
            iconSize: 12.5,
            color: entry.pinned ? this.accentColorStore : INK3,
          })
          Text(entry.pinned ? '已置顶' : '置顶')
            .fontSize(11.5)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(entry.pinned ? this.accentColorStore : INK3)
            .maxLines(1)
        }
        .height(30)
        .padding({ left: 9, right: 10 })
        .borderRadius(999)
        .backgroundColor(entry.pinned ? accentSoftBg(this.accentColorStore) : SURFACE2)
        .alignItems(VerticalAlign.Center)
        .accessibilityText(entry.pinned ? '取消置顶' : '置顶便签')
        .onClick((): void => { this.toggleEntryPin(entry); })

        Row({ space: 4 }) {
          Icon({ name: 'check_circle', iconSize: 12.5, color: INK3 })
          Text('知道了')
            .fontSize(11.5)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK3)
            .maxLines(1)
        }
        .height(30)
        .padding({ left: 9, right: 10 })
        .borderRadius(999)
        .backgroundColor(SURFACE2)
        .alignItems(VerticalAlign.Center)
        .accessibilityText('归档这条动态')
        .onClick((): void => { this.archiveEntry(entry).catch((): void => {}); })

        Blank()

        Row({ space: 5 }) {
          Icon({ name: 'ph_chatCircleDots', iconSize: 13, color: this.accentColorStore })
          Text('接着聊')
            .fontSize(12)
            .fontFamily(FONT_SANS_SEMIBOLD)
            .fontWeight(FontWeight.Medium)
            .fontColor(this.accentColorStore)
            .maxLines(1)
        }
        .height(30)
        .padding({ left: 12, right: 12 })
        .borderRadius(999)
        .backgroundColor(accentSoftBg(this.accentColorStore))
        .border({ width: 0.5, color: accentEdge(this.accentColorStore) })
        .alignItems(VerticalAlign.Center)
        .accessibilityText('围绕这条动态接着聊')
        .onClick((): void => { this.continueEntryInChat(entry); })
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)
    }
    .width('100%')
    .padding({ left: 15, right: 15, top: 13, bottom: 11 })
    .borderRadius(18)
    .backgroundColor(this.focusCardFill())
    .border({ width: 0.75, color: (entry.pinned || !entry.read) ? accentEdge(this.accentColorStore) : LINE })
  }

  @Builder
  private StickyNoteCard(entry: NotesWallEntry): void {
    Column({ space: 7 }) {
      Row({ space: 6 }) {
        this.AuthorAvatar(entry, 24)
        Text(this.displayAuthorName(entry))
          .fontSize(11.5)
          .fontFamily(FONT_SANS_MEDIUM)
          .fontColor(INK2)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .layoutWeight(1)
        if (entry.pinned) {
          Icon({ name: 'pin_fill', iconSize: 11, color: this.accentColorStore })
        }
        if (!entry.read) {
          Column()
            .width(6.5)
            .height(6.5)
            .borderRadius(999)
            .backgroundColor(this.accentColorStore)
        }
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)

      if (entry.sourceBadgeLabel !== null && entry.sourceBadgeLabel.trim().length > 0) {
        Text(entry.sourceBadgeLabel.trim())
          .fontSize(10)
          .fontFamily(FONT_SANS_MEDIUM)
          .fontColor(!entry.read ? this.accentColorStore : INK3)
          .padding({ left: 6, right: 6, top: 1.5, bottom: 1.5 })
          .borderRadius(999)
          .backgroundColor(!entry.read ? accentSoftBg(this.accentColorStore) : SURFACE2)
          .maxLines(1)
      }

      if (entry.title.length > 0) {
        Text(entry.title)
          .fontSize(13.5)
          .lineHeight(19)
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

      Row({ space: 6 }) {
        if (formatRelativeTaskTime(entry.createdAtMs).length > 0) {
          Text(formatRelativeTaskTime(entry.createdAtMs))
            .fontSize(10.5)
            .fontFamily(FONT_SANS)
            .fontColor(INK4)
            .maxLines(1)
            .layoutWeight(1)
        } else {
          Blank()
        }
        Row() {
          Icon({ name: 'more', iconSize: 13, color: INK3 })
        }
        .width(24)
        .height(22)
        .borderRadius(999)
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .accessibilityText('更多便签操作')
        .bindMenu(this.stickyCardMenu(entry))
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)
    }
    .width('100%')
    .padding({ left: 12, right: 12, top: 11, bottom: 9 })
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
  private StaggeredWallBody(content: NotesWallContent): void {
    Scroll() {
      Column({ space: 10 }) {
        ForEach(this.focusEntries(content.projection), (entry: NotesWallEntry): void => {
          this.FocusPostcard(entry)
        }, (entry: NotesWallEntry): string =>
          `${entry.id}-${entry.pinned}-${entry.read}-${entry.createdAtMs}`)

        if (content.projection.gridNotes.length > 0) {
          Row({ space: 10 }) {
            Column({ space: 10 }) {
              ForEach(this.splitIntoStaggeredColumns(content.projection.gridNotes).left, (entry: NotesWallEntry): void => {
                this.StickyNoteCard(entry)
              }, (entry: NotesWallEntry): string =>
                `l-${entry.id}-${entry.pinned}-${entry.read}-${entry.createdAtMs}`)
            }
            .layoutWeight(1)
            .alignItems(HorizontalAlign.Start)

            Column({ space: 10 }) {
              ForEach(this.splitIntoStaggeredColumns(content.projection.gridNotes).right, (entry: NotesWallEntry): void => {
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
      this.NoteDetailBody({ entry: this.selectedEntry()! })
    }
  }

  @Builder
  private NoteDetailBody(content: NoteDetailContent): void {
    Column({ space: 14 }) {
      // 详情顶栏：署名头像 + 相对时间 + 置顶标记 + 自定义圆形关闭钮（配合 showClose: false）
      Row({ space: 10 }) {
        this.AuthorAvatar(content.entry, 38)
        Column({ space: 2 }) {
          Text(this.displayAuthorName(content.entry))
            .fontSize(15)
            .fontFamily(FONT_SANS_SEMIBOLD)
            .fontWeight(FontWeight.Medium)
            .fontColor(INK)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          if (this.entryMetaText(content.entry).length > 0) {
            Text(this.entryMetaText(content.entry))
              .fontSize(12)
              .fontFamily(FONT_SANS)
              .fontColor(INK4)
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
          }
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        if (content.entry.pinned) {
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
        .onClick((): void => { this.detailOpen = false; })
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)

      // 正文区：清洗后的标题 + 复用对话气泡 MarkdownText 完整排版
      Scroll() {
        Column({ space: 10 }) {
          if (content.entry.title.length > 0) {
            Text(content.entry.title)
              .fontSize(18)
              .lineHeight(25)
              .fontFamily(FONT_SANS_SEMIBOLD)
              .fontWeight(FontWeight.Bold)
              .fontColor(INK)
              .width('100%')
          }
          if (content.entry.body.trim().length > 0 && content.entry.body.trim() !== content.entry.title) {
            MarkdownText({
              content: content.entry.body,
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
        .onClick((): void => { this.continueEntryInChat(content.entry); })

        Row() {
          Text(content.entry.pinned ? '取消置顶' : '置顶')
            .fontSize(13)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(content.entry.pinned ? this.accentColorStore : INK2)
            .maxLines(1)
        }
        .height(42)
        .padding({ left: 15, right: 15 })
        .borderRadius(999)
        .backgroundColor(SURFACE)
        .border({ width: 0.75, color: content.entry.pinned ? accentEdge(this.accentColorStore) : LINE })
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .onClick((): void => { this.toggleEntryPin(content.entry); })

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
        .onClick((): void => { this.archiveEntry(content.entry).catch((): void => {}); })

        if (!content.entry.isCloudCard) {
          Row() {
            Icon({ name: 'trash', iconSize: 15, color: INK3 })
          }
          .width(42)
          .height(42)
          .borderRadius(999)
          .backgroundColor(SURFACE)
          .border({ width: 0.75, color: LINE })
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .accessibilityText('删除这条便签')
          .onClick((): void => { this.deleteLocalEntry(content.entry).catch((): void => {}); })
        }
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
      if (!this.embeddedInStage) {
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
      }

      if (this.isEmptyProjection(this.currentProjection())) {
        this.EmptyStateView()
      } else {
        this.StaggeredWallBody({ projection: this.currentProjection() })
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
    .height('100%')
    .padding(this.embeddedInStage
      ? { left: 20, right: 20, top: 8, bottom: 16 }
      : { left: 16, right: 16, top: 2, bottom: 10 })
    .bindSheet($$this.detailOpen, this.NoteDetailSheetContent(), {
      height: SheetSize.LARGE,
      detents: [SheetSize.MEDIUM, SheetSize.LARGE],
      showClose: false,
      dragBar: true,
      backgroundColor: BG,
      onDisappear: (): void => { this.selectedNote = null; },
    })
  }
}

import type { NotesWallEntry, PersonalTodoItem, TaskInboxProjection } from '@amber/chat-domain';
import { formatDurationClock, formatMediaFileSize, resolveCloudComposerPlaceholder } from '@amber/chat-domain';
import { ChatComposerSession } from '../../platform_impl/chat/ChatComposerSession.ets';
import type { PendingDoc, PendingMedia } from '../../platform_impl/chat/ChatComposerSession.ets';
import { ChatConversationPresentation } from '../../platform_impl/chat/ChatConversationPresentation.ets';
import { ChatCloudDialogueSession } from '../../platform_impl/chat/ChatCloudDialogueSession.ets';
import { ChatModelContextSession } from '../../platform_impl/chat/ChatModelContextSession.ets';
import { ChatCloudDialogueStrip } from './ChatCloudDialogueStrip.ets';
import { ComposerReplyDraftBar } from './MessageInteractionParts.ets';
import { AmberBottomModeBar, type BottomDockTab } from './AmberBottomModeBar.ets';
import { AmberTaskCenterSheet } from './AmberTaskCenterSheet.ets';
import { AmberNotesWallSheet } from './AmberNotesWallSheet.ets';
import { ChatInput } from '../ChatInput.ets';
import { JevCompletionNoticeView } from '../JevCompletionNotice.ets';
import { Icon } from '../ui/Icon.ets';
import { VoiceCallController } from '../../platform_impl/voice/VoiceCallController.ets';
import { VoiceCallTalkBar } from '../voice/VoiceCallTalkBar.ets';
import { ACCENT, BG, BG_FADE_END, BG_FADE_START, ERROR, ERROR_BG, HOME_GLASS_EDGE, HOME_GLASS_SHADOW, INK2, INK3, LINE, META, OVERLAY, SURFACE2 } from '../../design/tokens.ets';
import type { StageMode } from '../../design/adaptive.ets';

@Component
export struct ChatComposerPane {
  @ObjectLink composer: ChatComposerSession;
  @ObjectLink presentation: ChatConversationPresentation;
  @ObjectLink cloudDialogue: ChatCloudDialogueSession;
  @ObjectLink modelContext: ChatModelContextSession;
  @ObjectLink voiceCall: VoiceCallController;
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('agentSoulDisplayName') agentSoulDisplayName: string = 'Amber';
  @Prop navBarHeight: number = 0;
  @Prop stageMode: StageMode = 'sheet';
  @Prop horizontalPadding: number = 20;
  @Prop keyboardVisible: boolean = false;
  @Prop storageDegraded: boolean = false;
  @Prop retryStatus: string = '';
  @Prop manualCompacting: boolean = false;
  @Prop @Watch('onActiveTabChange') activeTab: BottomDockTab = 'chat';
  @Prop taskInbox: TaskInboxProjection;
  @Prop unreadNotesCount: number = 0;
  @Prop pendingApprovalCount: number = 0;
  @Prop consecutiveErrorCount: number = 0;
  @Prop hasUnrecoveredError: boolean = false;
  @BuilderParam sandboxContent: () => void;
  @BuilderParam runtimeContent: () => void;
  onCompact: () => void = (): void => {};
  onRetryStorage: () => void = (): void => {};
  onSelectTab: (tab: BottomDockTab) => void = (_tab: BottomDockTab): void => {};
  onOpenGatewaySettings: () => void = (): void => {};
  onOpenVoiceSettings: () => void = (): void => {};
  onOpenTasksSettings: () => void = (): void => {};
  onOpenConversation: (conversationId: string) => void = (_id: string): void => {};
  onDelegateSuggestion: (item: PersonalTodoItem) => void = (_item: PersonalTodoItem): void => {};
  onContinueNoteInChat: (entry: NotesWallEntry) => void = (_entry: NotesWallEntry): void => {};
  @StorageProp('reduceMotion') reduceMotion: boolean = false;
  @State private panelDragOffsetY: number = 0;
  @State private dockSlideProgress: number = 0;
  @State private dockViewportWidth: number = 360;
  @State private dockTransitioning: boolean = false;
  private prevActiveTab: BottomDockTab = 'chat';
  private dockSettleTimer: number = -1;
  private dockTransitionSeq: number = 0;

  aboutToAppear(): void {
    this.prevActiveTab = this.activeTab;
    this.dockSlideProgress = this.activeTab === 'notes' ? 1 : 0;
  }

  aboutToDisappear(): void {
    this.clearDockSettleTimer();
  }

  private clearDockSettleTimer(): void {
    if (this.dockSettleTimer >= 0) {
      clearTimeout(this.dockSettleTimer);
      this.dockSettleTimer = -1;
    }
  }

  private onActiveTabChange(): void {
    const prev: BottomDockTab = this.prevActiveTab;
    const next: BottomDockTab = this.activeTab;
    this.prevActiveTab = next;

    if (next === 'chat') {
      this.clearDockSettleTimer();
      this.dockTransitionSeq++;
      this.dockTransitioning = false;
      return;
    }

    const targetProgress: number = next === 'notes' ? 1 : 0;
    if (prev === 'chat') {
      // 从对话首次展开浮层：直接定位到目标页，避免与外层垂直弹出叠加横向飞入
      this.clearDockSettleTimer();
      this.dockTransitionSeq++;
      this.dockTransitioning = false;
      this.dockSlideProgress = targetProgress;
      return;
    }

    // 任务 ⇄ 动态方向性左右滑动 + 柔和淡入淡出（单一标量驱动，连点安全重定位不留幽灵层）
    this.clearDockSettleTimer();
    const seq: number = ++this.dockTransitionSeq;
    const durationMs: number = this.reduceMotion ? 140 : 260;
    this.dockTransitioning = true;
    this.getUIContext().animateTo({ duration: durationMs, curve: Curve.EaseOut }, (): void => {
      this.dockSlideProgress = targetProgress;
    });
    this.dockSettleTimer = setTimeout((): void => {
      if (this.dockTransitionSeq === seq) {
        this.dockSettleTimer = -1;
        this.dockTransitioning = false;
      }
    }, durationMs + 20);
  }

  private dockSlideDistance(): number {
    return this.reduceMotion ? 24 : this.dockViewportWidth;
  }

  private tasksPaneTranslateX(): number {
    return -this.dockSlideProgress * this.dockSlideDistance();
  }

  private notesPaneTranslateX(): number {
    return (1 - this.dockSlideProgress) * this.dockSlideDistance();
  }

  private tasksPaneOpacity(): number {
    return Math.max(0, Math.min(1, 1 - this.dockSlideProgress * 0.92));
  }

  private notesPaneOpacity(): number {
    return Math.max(0, Math.min(1, 0.08 + this.dockSlideProgress * 0.92));
  }

  private isDockPaneVisible(pane: 'tasks' | 'notes'): boolean {
    return this.dockTransitioning || this.activeTab === pane;
  }

  @Builder
  InlineDockPanel(): void {
    if (this.stageMode === 'sheet' && this.activeTab !== 'chat') {
      Column() {
        // 顶部拖拽握把：支持下拉跟手收起回「对话」
        Row() {
          Column()
            .width(36)
            .height(4)
            .borderRadius(999)
            .backgroundColor(LINE)
        }
        .width('100%')
        .height(22)
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .gesture(
          PanGesture({ direction: PanDirection.Vertical, distance: 6 })
            .onActionUpdate((event: GestureEvent): void => {
              this.panelDragOffsetY = Math.max(0, event.offsetY);
            })
            .onActionEnd((event: GestureEvent): void => {
              const shouldDismiss: boolean = this.panelDragOffsetY > 64 || event.velocityY > 420;
              animateTo({ duration: this.reduceMotion ? 130 : 220, curve: Curve.FastOutSlowIn }, (): void => {
                this.panelDragOffsetY = 0;
                if (shouldDismiss) this.onSelectTab('chat');
              });
            }),
        )

        // 统一高度外壳内，任务（左）⇄ 动态（右）方向性左右滑动 + 柔和淡入淡出，保持外层浮层稳定不重弹
        Stack({ alignContent: Alignment.Top }) {
          Column() {
            AmberTaskCenterSheet({
              inbox: this.taskInbox,
              onBackToChat: (): void => { this.onSelectTab('chat'); },
              onJumpToConversation: (id: string): void => {
                this.onSelectTab('chat');
                this.onOpenConversation(id);
              },
              onDelegateSuggestion: (item: PersonalTodoItem): void => {
                this.onSelectTab('chat');
                this.onDelegateSuggestion(item);
              },
            })
          }
          .width('100%')
          .height('100%')
          .translate({ x: this.tasksPaneTranslateX() })
          .opacity(this.tasksPaneOpacity())
          .visibility(this.isDockPaneVisible('tasks') ? Visibility.Visible : Visibility.Hidden)
          .hitTestBehavior(this.activeTab === 'tasks' ? HitTestMode.Default : HitTestMode.None)

          Column() {
            AmberNotesWallSheet({
              cloudDialogue: this.cloudDialogue,
              onBackToChat: (): void => { this.onSelectTab('chat'); },
              onOpenProactiveSettings: (): void => { this.onOpenTasksSettings(); },
              onContinueInChat: (entry: NotesWallEntry): void => {
                this.onSelectTab('chat');
                this.onContinueNoteInChat(entry);
              },
            })
          }
          .width('100%')
          .height('100%')
          .translate({ x: this.notesPaneTranslateX() })
          .opacity(this.notesPaneOpacity())
          .visibility(this.isDockPaneVisible('notes') ? Visibility.Visible : Visibility.Hidden)
          .hitTestBehavior(this.activeTab === 'notes' ? HitTestMode.Default : HitTestMode.None)
        }
        .width('100%')
        .layoutWeight(1)
        .clip(true)
        .onAreaChange((_old: Area, area: Area): void => {
          const w: number = Number(area.width);
          if (Number.isFinite(w) && w > 0 && Math.abs(w - this.dockViewportWidth) > 0.5) {
            this.dockViewportWidth = w;
          }
        })
      }
      .width('100%')
      .height(430)
      .borderRadius({ topLeft: 26, topRight: 26, bottomLeft: 0, bottomRight: 0 })
      .backgroundColor(BG)
      .border({ width: { top: 0.75, left: 0.5, right: 0.5, bottom: 0 }, color: HOME_GLASS_EDGE })
      .shadow({ radius: 18, color: HOME_GLASS_SHADOW, offsetY: -4 })
      .margin({ bottom: 8 })
      .translate({ y: this.panelDragOffsetY })
      .clip(true)
      .transition(
        this.reduceMotion
          ? TransitionEffect.OPACITY.animation({ duration: 140, curve: Curve.EaseOut })
          : TransitionEffect.OPACITY.combine(TransitionEffect.translate({ y: 42 }))
              .animation({ duration: 240, curve: Curve.FastOutSlowIn }),
      )
    }
  }

  private effectiveSending(): boolean {
    return this.presentation.sending || (!this.cloudDialogue.isActiveMode() && this.cloudDialogue.runningTasks().length > 0);
  }

  private mediaMetaLabel(media: PendingMedia): string {
    const parts: string[] = [];
    if (media.durationSeconds !== undefined && media.durationSeconds > 0) {
      const dur: string = formatDurationClock(media.durationSeconds);
      if (dur.length > 0) parts.push(dur);
    }
    const sizeLabel: string = formatMediaFileSize(media.fileSizeBytes);
    if (sizeLabel.length > 0) parts.push(sizeLabel);
    if (parts.length > 0) return parts.join(' · ');
    return media.kind === 'video' ? '视频' : '音频';
  }

  private composerPlaceholder(): string {
    if (this.cloudDialogue.uiTick < 0) return '输入消息…';
    const target = this.cloudDialogue.activeExecutionTarget();
    const hasFollowup: boolean = this.cloudDialogue.followupTargetTask() !== null;
    return resolveCloudComposerPlaceholder(target, hasFollowup, '输入消息…');
  }

  private stopActiveGeneration(): void {
    if (this.presentation.sending) {
      this.presentation.requestStop();
      return;
    }
    if (!this.cloudDialogue.isActiveMode()) {
      const running = this.cloudDialogue.runningTasks();
      if (running.length > 0) {
        this.cloudDialogue.stopTask(running[running.length - 1].workItemId);
      }
    }
  }

  @Builder
  private SuggestionStrip(): void {
    Scroll() {
      Row({ space: 8 }) {
        ForEach(this.presentation.suggestions.slice(0, 3), (item: string): void => {
          Text(item)
            .fontSize(12.5)
            .fontColor(INK2)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .constraintSize({ maxWidth: 240 })
            .padding({ left: 12, right: 12, top: 7, bottom: 7 })
            .backgroundColor(SURFACE2)
            .borderRadius(999)
            .border({ width: 0.75, color: LINE })
            .onClick((): void => { this.composer.fillSuggestion(item); })
            .accessibilityText(`填入建议：${item}`)
        }, (item: string, idx: number): string => `comp-sg-${idx}-${item}`)
      }
      .padding({ left: 20, right: 20 })
    }
    .align(Alignment.TopStart)
    .scrollable(ScrollDirection.Horizontal)
    .scrollBar(BarState.Off)
    .width('100%')
    .margin({ bottom: 4 })
  }

  build(): void {
    Column() {
      if (this.presentation.completionNotice !== null && !this.presentation.sending) {
        JevCompletionNoticeView({
          onVerify: (): void => { this.composer.requestCompletionVerification(); },
          onDismiss: (): void => { this.composer.dismissCompletionNotice(); },
        }).margin({ left: 20, right: 20, top: 4, bottom: 4 })
      }

      // P4:错误提示可关闭条(Android ErrorCard 语义 — 紧凑行 + 右侧 ×,
      //   关闭后 errorMsg='',不改变既有 error 语义/设置点)
      if (this.presentation.errorMsg.length > 0) {
        Column() {
          Row({ space: 6 }) {
            Text(this.presentation.errorMsg)
              .fontSize(12.5)
              .fontWeight(FontWeight.Medium)
              .fontColor(ERROR)
              .lineHeight(18)
              .layoutWeight(1)
              .maxLines(2)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
            Row() {
              Icon({ name: 'close', iconSize: 14, color: INK2 })
            }
            .constraintSize({ minWidth: 44, minHeight: 44 })
            .justifyContent(FlexAlign.Center)
            .alignItems(VerticalAlign.Center)
            .onClick((): void => { this.presentation.errorMsg = ''; })
            .accessibilityText('关闭错误提示')
          }
          .width('100%')
          .alignItems(VerticalAlign.Center)
          .padding({ left: 12, right: 2, top: 2, bottom: 2 })
          .backgroundColor(ERROR_BG)
          .borderRadius(12)
          .border({ width: 0.75, color: ERROR })
        }
        .width('100%')
        .padding({ left: 20, right: 20, top: 4, bottom: 4 })
      }

      // D-050:重试状态(strings.xml:386 文案,重试等待期间显示)
      if (this.retryStatus.length > 0) {
        Text(this.retryStatus)
          .fontSize(12).fontColor(this.accentColorStore)
          .padding({ left: 20, right: 20, top: 4, bottom: 4 })
      }

      // D-038 + 音视频附件:待发图片 / 视频 / 音频 / 文档统一横滑预览槽(可移除)
      if (this.composer.pendingImages.length > 0
        || this.composer.pendingMedia.length > 0
        || this.composer.pendingDocs.length > 0) {
        Scroll() {
          Row({ space: 8 }) {
            ForEach(this.composer.pendingImages, (url: string, i: number): void => {
              Stack() {
                Image(url)
                  .width(64).height(64)
                  .objectFit(ImageFit.Cover)
                  .borderRadius(10)
                  .onClick((): void => { this.composer.inspectPendingImage(url); })
                  .accessibilityText(`查看第 ${i + 1} 张待发图片`)
                Text('✕')
                  .fontSize(10).fontColor('#FFFFFF')
                  .width(24).height(24)
                  .textAlign(TextAlign.Center)
                  .margin({ top: 3, right: 3 })
                  .backgroundColor(OVERLAY)
                  .borderRadius(12)
                  .onClick((): void => { this.composer.removePendingImage(i); })
                  .accessibilityText(`删除第 ${i + 1} 张待发图片`)
              }
              .alignContent(Alignment.TopEnd)
            }, (url: string, i: number): string => `img-${i}-${url}`)

            ForEach(this.composer.pendingMedia, (media: PendingMedia, i: number): void => {
              if (media.kind === 'video') {
                Stack({ alignContent: Alignment.TopEnd }) {
                  Row({ space: 8 }) {
                    Stack({ alignContent: Alignment.Center }) {
                      if (media.thumbnailPath !== undefined && media.thumbnailPath.length > 0) {
                        Image(media.thumbnailPath)
                          .width(48).height(48)
                          .objectFit(ImageFit.Cover)
                          .borderRadius(8)
                      } else {
                        Row() {
                          Text('▶').fontSize(16).fontColor('#FFFFFF')
                        }
                        .width(48).height(48)
                        .borderRadius(8)
                        .backgroundColor('#2C2C2E')
                        .justifyContent(FlexAlign.Center)
                        .alignItems(VerticalAlign.Center)
                      }
                      if (media.thumbnailPath !== undefined && media.thumbnailPath.length > 0) {
                        Text('▶')
                          .fontSize(12).fontColor('#FFFFFF')
                          .width(22).height(22).textAlign(TextAlign.Center)
                          .backgroundColor('#88000000').borderRadius(11)
                      }
                    }
                    .width(48).height(48)

                    Column({ space: 2 }) {
                      Text(media.fileName.length > 0 ? media.fileName : '视频')
                        .fontSize(12).fontColor(INK2).fontWeight(FontWeight.Medium)
                        .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                      Text(this.mediaMetaLabel(media))
                        .fontSize(11).fontColor(INK3)
                        .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                    }
                    .alignItems(HorizontalAlign.Start)
                    .constraintSize({ maxWidth: 112 })
                  }
                  .height(64)
                  .padding({ left: 8, right: 26, top: 6, bottom: 6 })
                  .backgroundColor(SURFACE2)
                  .borderRadius(10)
                  .border({ width: 0.75, color: LINE })
                  .alignItems(VerticalAlign.Center)
                  .onClick((): void => { this.composer.inspectPendingMedia(media); })
                  .accessibilityText(`待发视频 ${media.fileName}`)

                  Text('✕')
                    .fontSize(10).fontColor('#FFFFFF')
                    .width(22).height(22)
                    .textAlign(TextAlign.Center)
                    .margin({ top: 4, right: 4 })
                    .backgroundColor(OVERLAY)
                    .borderRadius(11)
                    .onClick((): void => { this.composer.removePendingMedia(i); })
                    .accessibilityText(`删除待发视频 ${media.fileName}`)
                }
              } else {
                Stack({ alignContent: Alignment.TopEnd }) {
                  Row({ space: 8 }) {
                    Row() {
                      Text('🎵').fontSize(18)
                    }
                    .width(40).height(40)
                    .borderRadius(8)
                    .backgroundColor(BG)
                    .border({ width: 0.75, color: LINE })
                    .justifyContent(FlexAlign.Center)
                    .alignItems(VerticalAlign.Center)

                    Column({ space: 2 }) {
                      Text(media.fileName.length > 0 ? media.fileName : '音频')
                        .fontSize(12).fontColor(INK2).fontWeight(FontWeight.Medium)
                        .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                      Text(this.mediaMetaLabel(media))
                        .fontSize(11).fontColor(INK3)
                        .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                    }
                    .alignItems(HorizontalAlign.Start)
                    .constraintSize({ maxWidth: 120 })
                  }
                  .height(64)
                  .padding({ left: 8, right: 26, top: 6, bottom: 6 })
                  .backgroundColor(SURFACE2)
                  .borderRadius(10)
                  .border({ width: 0.75, color: LINE })
                  .alignItems(VerticalAlign.Center)
                  .onClick((): void => { this.composer.inspectPendingMedia(media); })
                  .accessibilityText(`待发音频 ${media.fileName}`)

                  Text('✕')
                    .fontSize(10).fontColor('#FFFFFF')
                    .width(22).height(22)
                    .textAlign(TextAlign.Center)
                    .margin({ top: 4, right: 4 })
                    .backgroundColor(OVERLAY)
                    .borderRadius(11)
                    .onClick((): void => { this.composer.removePendingMedia(i); })
                    .accessibilityText(`删除待发音频 ${media.fileName}`)
                }
              }
            }, (media: PendingMedia, i: number): string => `media-${i}-${media.kind}-${media.url}`)

            ForEach(this.composer.pendingDocs, (doc: PendingDoc, i: number): void => {
              Stack({ alignContent: Alignment.TopEnd }) {
                Row({ space: 6 }) {
                  Text('📄').fontSize(16)
                  Column({ space: 2 }) {
                    Text(doc.fileName.length > 0 ? doc.fileName : '文件')
                      .fontSize(12).fontColor(INK2).fontWeight(FontWeight.Medium)
                      .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                    Text(doc.mime.length > 0 ? doc.mime : '文档')
                      .fontSize(11).fontColor(INK3)
                      .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                  }
                  .alignItems(HorizontalAlign.Start)
                  .constraintSize({ maxWidth: 112 })
                }
                .height(64)
                .padding({ left: 10, right: 26, top: 6, bottom: 6 })
                .backgroundColor(SURFACE2)
                .borderRadius(10)
                .border({ width: 0.75, color: LINE })
                .alignItems(VerticalAlign.Center)

                Text('✕')
                  .fontSize(10).fontColor('#FFFFFF')
                  .width(22).height(22)
                  .textAlign(TextAlign.Center)
                  .margin({ top: 4, right: 4 })
                  .backgroundColor(OVERLAY)
                  .borderRadius(11)
                  .onClick((): void => { this.composer.removePendingDoc(i); })
                  .accessibilityText(`删除待发文件 ${doc.fileName}`)
              }
            }, (doc: PendingDoc, i: number): string => `doc-${i}-${doc.fileName}`)
          }
          .padding({ left: 20, right: 20 })
        }
        .align(Alignment.TopStart)
        .scrollable(ScrollDirection.Horizontal)
        .scrollBar(BarState.Off)
        .width('100%')
        .margin({ bottom: 6 })
      }

      // D-122:沙盒活动 peek(ChatInputSandbox.kt SandboxStepPeek)—
      //   时间线非空才显示(:516-522 模式门已在 sandboxTimeline 内)
      this.sandboxContent()

      // D-110:上下文用量现位于服务商/模型面板顶部。

      // P4:输入区底部安全区(沉浸式全屏下不被导航条遮挡);
      //   Android ChatInput 沉浸式基准 = 安全区底部 + 10vp 呼吸
      // 悬浮输入与原位双态底栏（去通栏实色底与顶硬线，底部柔和渐隐衬底）
      Column() {
        this.InlineDockPanel()

        if (this.presentation.restoreReloadFailed) {
          Text('恢复后的会话读取失败，点击重试')
            .fontSize(13).fontColor(ERROR).width('100%').padding(12)
            .onClick((): void => {
              this.presentation.refreshRestoredConversation().catch((e: Error): void => { this.presentation.errorMsg = e.message; });
            })
        }
        if (this.storageDegraded) {
          Text('本地数据库暂不可用，无法保存新消息。点击重试。')
            .fontSize(13).fontColor(ERROR).width('100%').padding(12)
            .onClick((): void => {
              this.onRetryStorage();
            })
        }
        this.runtimeContent()
        ChatCloudDialogueStrip({ session: this.cloudDialogue })
        if (this.manualCompacting) {
          Text('正在压缩上下文…').fontSize(META).fontColor(INK3)
            .width('100%').padding({ left: 20, right: 20, top: 6, bottom: 4 })
        }

        // 点「任务」或「中心」时临时收起输入框，保持组件挂载以保留草稿不丢失；通话态原位变形为 TalkBar
        Column() {
          if (this.voiceCall.isCallSurfaceVisible()) {
            VoiceCallTalkBar({
              controller: this.voiceCall,
              onOpenVoiceSettings: (): void => { this.onOpenVoiceSettings(); },
            })
          } else {
            if (this.composer.replyDraft !== null && this.composer.editingNodeId.length === 0) {
              ComposerReplyDraftBar({
                draft: this.composer.replyDraft,
                isCloudMode: this.cloudDialogue.isActiveMode(),
                replyRefSupported: this.cloudDialogue.supportsCloudReplyRef(),
                agentDisplayName: this.agentSoulDisplayName,
                onCancel: (): void => { this.composer.clearReplyDraft(); },
              })
            }
            if (this.presentation.suggestions.length > 0
              && this.composer.inputText.trim().length === 0
              && !this.effectiveSending()
              && this.composer.editingNodeId.length === 0) {
              this.SuggestionStrip()
            }
            ChatInput({
              disabled: ((this.storageDegraded || !this.presentation.conversationLoaded) && !this.effectiveSending()) || this.manualCompacting,
              text: this.composer.inputText,
              placeholder: this.composerPlaceholder(),
              sending: this.effectiveSending(),
              editing: this.composer.editingNodeId.length > 0,
              hasImages: this.composer.pendingImages.length > 0
                || this.composer.pendingMedia.length > 0
                || this.composer.pendingDocs.length > 0,
              subAgentEnabled: this.composer.subAgentEnabled,
              subAgentMode: this.composer.subAgentMode,
              quickMessages: this.composer.quickMessages,
              mentionRoles: this.composer.mentionRoles,
              sendOnEnter: this.presentation.displaySettings.sendOnEnter,
              pasteLongTextAsFile: this.presentation.displaySettings.pasteLongTextAsFile,
              pasteLongTextThreshold: this.presentation.displaySettings.pasteLongTextThreshold,
              voiceCallAvailable: !this.cloudDialogue.isActiveMode(),
              horizontalPadding: this.horizontalPadding,
              onTextChange: (v: string): void => {
                this.composer.setInputText(v);
              },
              onSend: (): void => { this.composer.send(); },
              onStop: (): void => {
                this.stopActiveGeneration();
              },
              onStartVoiceCall: (): void => {
                this.voiceCall.startCall().catch((): void => {});
              },
              onSendWithoutAnswer: (): void => { this.composer.sendWithoutAnswer(); },
              onPickImage: (): void => { this.composer.pickImages(); },
              onTakePhoto: (): void => { this.composer.takePhoto(); },
              onPickFile: (): void => { this.composer.pickFiles(); },
              onPasteAsFile: (t: string): void => { this.composer.attachPastedText(t); },
              onCancelEdit: (): void => { this.composer.cancelEdit(); },
              onClearInput: (): void => { this.composer.setInputText(''); },
              onCompactContext: (): void => { this.onCompact(); },
              onInsertText: (t: string): void => { this.composer.setInputText(t); },
              onFocusChange: (focused: boolean): void => { this.composer.setInputFocused(focused); },
            })
          }
        }
        .width('100%')
        .opacity(this.stageMode !== 'sheet' || this.activeTab === 'chat' ? 1 : 0)
        .visibility(this.stageMode !== 'sheet' || this.activeTab === 'chat' ? Visibility.Visible : Visibility.None)

        AmberBottomModeBar({
          cloudDialogue: this.cloudDialogue,
          modelContext: this.modelContext,
          inputFocused: this.composer.inputFocused,
          hasDraftText: this.composer.inputText.trim().length > 0,
          activeTab: this.activeTab,
          attentionTaskCount: this.taskInbox.attentionCount,
          runningTaskCount: this.taskInbox.badgeCount - this.taskInbox.attentionCount,
          unreadNotesCount: this.unreadNotesCount,
          horizontalPadding: this.horizontalPadding,
          onSelectTab: (tab: BottomDockTab): void => { this.onSelectTab(tab); },
          onOpenGatewaySettings: (): void => { this.onOpenGatewaySettings(); },
        })
      }
      .width('100%')
      .padding({
        top: 14,
        bottom: this.keyboardVisible ? 8 : (this.navBarHeight > 0 ? this.navBarHeight + 6 : 14),
      })
      .linearGradient({
        direction: GradientDirection.Bottom,
        colors: [[BG_FADE_START, 0], [BG_FADE_END, 0.14], [BG_FADE_END, 1]],
      })
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
  }
}

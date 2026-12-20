// VoiceCallTalkBar.ets — 原位语音通话条（对齐 iOS Inline TalkBar）
// 通话激活或失败态时原位替换输入框，展示精细阶段态、实时字幕、静音/打断/挂断与失败一键切回全能模式。

import {
  voiceCallPhaseTitle, voiceCallEngineModeShortBadge, formatCallDuration,
  isRealtimeVoiceEngineMode,
} from '@amber/chat-domain';
import {
  ACCENT, ACCENT_INK, ERROR, ERROR_BG, HOME_GLASS_SHADOW, INK, INK2, INK3,
  LINE, SIGNAL, STATUS_AMBER, SURFACE, SURFACE2, accentEdge, accentSoftBg,
} from '../../design/tokens.ets';
import { FONT_MONO, FONT_SANS, FONT_SANS_SEMIBOLD } from '../../design/fonts.ets';
import { VoiceCallController } from '../../platform_impl/voice/VoiceCallController.ets';
import { Icon } from '../ui/Icon.ets';

@Component
export struct VoiceCallTalkBar {
  @ObjectLink controller: VoiceCallController;
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @State typingMode: boolean = false;
  @State draftText: string = '';
  onOpenVoiceSettings: () => void = (): void => {};

  private submitCallDraft(): void {
    const text: string = this.draftText;
    this.controller.sendCallText(text).then((sent: boolean): void => {
      if (sent && this.draftText === text) {
        this.draftText = '';
        this.typingMode = false;
      }
    }).catch((): void => {});
  }

  private phaseDotColor(): string {
    if (this.controller.phase === 'failed') return ERROR;
    if (this.controller.phase === 'listening' || this.controller.phase === 'hearing') return SIGNAL;
    if (this.controller.phase === 'interrupted' || this.controller.phase === 'acting') return STATUS_AMBER;
    return this.accentColorStore;
  }

  private subtitleText(): string {
    if (this.controller.statusLine.trim().length > 0) return this.controller.statusLine.trim();
    if (!this.controller.showLiveTranscript) return '';
    if (this.controller.phase === 'hearing' && this.controller.userTranscript.trim().length > 0) {
      return `我：${this.controller.userTranscript.trim()}`;
    }
    if (this.controller.assistantTranscript.trim().length > 0) {
      return this.controller.assistantTranscript.trim();
    }
    if (this.controller.userTranscript.trim().length > 0) {
      return `我：${this.controller.userTranscript.trim()}`;
    }
    return '';
  }

  private actionButtonLabel(): string {
    if (this.controller.canHoldToTalk()) {
      return this.controller.pushToTalkArmed ? '松开发送' : '按住说话';
    }
    if (this.controller.phase === 'speaking' || this.controller.phase === 'thinking' || this.controller.phase === 'acting') {
      return '打断';
    }
    return '说话';
  }

  build(): void {
    Column({ space: 8 }) {
      if (this.controller.fallbackNotice.length > 0 && this.controller.phase !== 'failed') {
        Row({ space: 7 }) {
          Column()
            .width(7)
            .height(7)
            .borderRadius(999)
            .backgroundColor(STATUS_AMBER)
          Text(this.controller.fallbackNotice)
            .fontSize(12)
            .fontFamily(FONT_SANS)
            .fontColor(STATUS_AMBER)
            .lineHeight(17)
            .maxLines(2)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
        }
        .width('100%')
        .padding({ left: 12, right: 12, top: 7, bottom: 7 })
        .borderRadius(14)
        .backgroundColor(SURFACE2)
        .border({ width: 0.75, color: LINE })
        .alignItems(VerticalAlign.Center)
      }

      if (this.controller.phase === 'failed') {
        // Inline failed surface with honest error, retry, one-tap switch to 全能模式, and close
        Column({ space: 10 }) {
          Row({ space: 8 }) {
            Column()
              .width(8).height(8).borderRadius(999).backgroundColor(ERROR)
            Text('通话中断')
              .fontSize(14)
              .fontWeight(FontWeight.Medium)
              .fontFamily(FONT_SANS_SEMIBOLD)
              .fontColor(ERROR)
            Blank()
            Text(voiceCallEngineModeShortBadge(this.controller.engineMode))
              .fontSize(11)
              .fontFamily(FONT_MONO)
              .fontColor(INK3)
              .padding({ left: 8, right: 8, top: 2, bottom: 2 })
              .borderRadius(999)
              .backgroundColor(SURFACE2)
          }
          .width('100%')
          .alignItems(VerticalAlign.Center)

          Text(this.controller.errorMessage)
            .fontSize(13)
            .fontFamily(FONT_SANS)
            .fontColor(INK2)
            .lineHeight(19)
            .width('100%')

          Row({ space: 8 }) {
            Text('重试')
              .fontSize(13)
              .fontWeight(FontWeight.Medium)
              .fontColor(ACCENT_INK)
              .padding({ left: 14, right: 14, top: 8, bottom: 8 })
              .borderRadius(999)
              .backgroundColor(this.accentColorStore)
              .onClick((): void => { this.controller.retryCall().catch((): void => {}); })

            if (isRealtimeVoiceEngineMode(this.controller.engineMode)) {
              Text('切回标准语音')
                .fontSize(13)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK)
                .padding({ left: 12, right: 12, top: 8, bottom: 8 })
                .borderRadius(999)
                .backgroundColor(SURFACE2)
                .border({ width: 0.75, color: LINE })
                .onClick((): void => { this.controller.switchToCascadedMode().catch((): void => {}); })
            }

            Text('语音设置')
              .fontSize(13)
              .fontColor(INK2)
              .padding({ left: 10, right: 10, top: 8, bottom: 8 })
              .onClick((): void => { this.onOpenVoiceSettings(); })

            Blank()

            Text('关闭')
              .fontSize(13)
              .fontColor(INK3)
              .padding({ left: 10, right: 10, top: 8, bottom: 8 })
              .onClick((): void => { this.controller.dismissFailedState(); })
          }
          .width('100%')
          .alignItems(VerticalAlign.Center)
        }
        .width('100%')
        .padding(14)
        .borderRadius(22)
        .backgroundColor(ERROR_BG)
        .border({ width: 0.9, color: ERROR })
      } else {
        // Active full-duplex TalkBar
        Column({ space: 8 }) {
          if (this.controller.readingProgress.length > 0) {
            Row({ space: 6 }) {
              Text(this.controller.readingProgress)
                .fontSize(12)
                .fontFamily(FONT_SANS)
                .fontColor(INK2)
                .maxLines(1)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
                .layoutWeight(1)

              if (this.controller.readingState === 'reading' || this.controller.readingState === 'pausedForChat') {
                Text(this.controller.readingState === 'reading' ? '暂停' : '继续')
                  .fontSize(11.5)
                  .fontFamily(FONT_SANS)
                  .fontColor(this.accentColorStore)
                  .padding({ left: 8, right: 8, top: 4, bottom: 4 })
                  .borderRadius(999)
                  .backgroundColor(accentSoftBg(this.accentColorStore))
                  .onClick((): void => { this.controller.toggleReadingPause(); })
              }

              if (this.controller.readingState === 'reading' || this.controller.readingState === 'pausedForChat') {
                Text('下一段')
                  .fontSize(11.5)
                  .fontFamily(FONT_SANS)
                  .fontColor(INK2)
                  .padding({ left: 8, right: 8, top: 4, bottom: 4 })
                  .borderRadius(999)
                  .backgroundColor(SURFACE2)
                  .onClick((): void => { this.controller.controlReading('skip'); })
              }

              Text('停止')
                .fontSize(11.5)
                .fontFamily(FONT_SANS)
                .fontColor(ERROR)
                .padding({ left: 8, right: 8, top: 4, bottom: 4 })
                .borderRadius(999)
                .backgroundColor(ERROR_BG)
                .onClick((): void => { this.controller.controlReading('stop'); })
            }
            .width('100%')
            .padding({ left: 12, right: 10, top: 6, bottom: 6 })
            .borderRadius(14)
            .backgroundColor(SURFACE2)
            .border({ width: 0.75, color: LINE })
            .alignItems(VerticalAlign.Center)
          }

          if (this.subtitleText().length > 0) {
            Text(this.subtitleText())
              .fontSize(13)
              .fontFamily(FONT_SANS)
              .fontColor(INK2)
              .lineHeight(19)
              .maxLines(3)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .width('100%')
              .padding({ left: 12, right: 12, top: 8, bottom: 8 })
              .borderRadius(14)
              .backgroundColor(SURFACE2)
          }

          if (this.typingMode) {
            Column({ space: 6 }) {
              if (this.controller.pendingCallDocName.length > 0) {
                Row({ space: 6 }) {
                  Text(`待朗读：${this.controller.pendingCallDocName}`)
                    .fontSize(12)
                    .fontFamily(FONT_SANS)
                    .fontColor(this.accentColorStore)
                    .maxLines(1)
                    .textOverflow({ overflow: TextOverflow.Ellipsis })
                    .layoutWeight(1)
                  Text('移除')
                    .fontSize(11.5)
                    .fontFamily(FONT_SANS)
                    .fontColor(INK3)
                    .onClick((): void => { this.controller.clearPendingDocumentDuringCall(); })
                }
                .width('100%')
                .padding({ left: 10, right: 10, top: 5, bottom: 5 })
                .borderRadius(12)
                .backgroundColor(accentSoftBg(this.accentColorStore))
                .alignItems(VerticalAlign.Center)
              }

              Row({ space: 6 }) {
                Row() {
                  Text('文件')
                    .fontSize(12)
                    .fontFamily(FONT_SANS)
                    .fontColor(INK2)
                }
                .height(38)
                .padding({ left: 10, right: 10 })
                .borderRadius(999)
                .backgroundColor(SURFACE2)
                .border({ width: 0.75, color: LINE })
                .justifyContent(FlexAlign.Center)
                .alignItems(VerticalAlign.Center)
                .onClick((): void => {
                  this.controller.pickDocumentDuringCall().catch((): void => {});
                })
                .accessibilityText('选择 Markdown 或 TXT 文件朗读')

                TextInput({ placeholder: '通话中发消息…', text: this.draftText })
                  .fontSize(14)
                  .fontFamily(FONT_SANS)
                  .fontColor(INK)
                  .placeholderColor(INK3)
                  .backgroundColor(SURFACE2)
                  .borderRadius(19)
                  .height(38)
                  .padding({ left: 12, right: 12 })
                  .layoutWeight(1)
                  .onChange((val: string): void => { this.draftText = val; })
                  .onSubmit((): void => { this.submitCallDraft(); })

                Row() {
                  Text('语音')
                    .fontSize(12)
                    .fontFamily(FONT_SANS)
                    .fontColor(INK2)
                }
                .height(38)
                .padding({ left: 10, right: 10 })
                .borderRadius(999)
                .backgroundColor(SURFACE2)
                .border({ width: 0.75, color: LINE })
                .justifyContent(FlexAlign.Center)
                .alignItems(VerticalAlign.Center)
                .onClick((): void => { this.typingMode = false; })
                .accessibilityText('返回语音通话条')

                Row() {
                  Text('发送')
                    .fontSize(12.5)
                    .fontFamily(FONT_SANS)
                    .fontWeight(FontWeight.Medium)
                    .fontColor(ACCENT_INK)
                }
                .height(38)
                .padding({ left: 12, right: 12 })
                .borderRadius(999)
                .backgroundColor(this.accentColorStore)
                .opacity((this.draftText.trim().length > 0 || this.controller.pendingCallDocName.length > 0)
                  && this.controller.phase !== 'connecting' && !this.controller.reconnecting ? 1 : 0.45)
                .enabled((this.draftText.trim().length > 0 || this.controller.pendingCallDocName.length > 0)
                  && this.controller.phase !== 'connecting' && !this.controller.reconnecting)
                .justifyContent(FlexAlign.Center)
                .alignItems(VerticalAlign.Center)
                .onClick((): void => { this.submitCallDraft(); })
                .accessibilityText('通话中发送文字消息')
              }
              .width('100%')
              .alignItems(VerticalAlign.Center)
            }
            .width('100%')
          } else {

          Row({ space: 8 }) {
            // Left: live state dot + phase title + mode badge + duration
            Row({ space: 7 }) {
              if ((this.controller.phase === 'connecting' || this.controller.phase === 'thinking' || this.controller.phase === 'acting')
                && this.controller.fallbackNotice.length === 0) {
                LoadingProgress()
                  .width(14)
                  .height(14)
                  .color(this.phaseDotColor())
              } else {
                Column()
                  .width(9)
                  .height(9)
                  .borderRadius(999)
                  .backgroundColor(this.phaseDotColor())
              }

              Column({ space: 1 }) {
                Row({ space: 6 }) {
                  Text(voiceCallPhaseTitle(this.controller.phase))
                    .fontSize(13.5)
                    .fontWeight(FontWeight.Medium)
                    .fontFamily(FONT_SANS_SEMIBOLD)
                    .fontColor(INK)
                    .maxLines(1)
                  Text(voiceCallEngineModeShortBadge(this.controller.engineMode))
                    .fontSize(10.5)
                    .fontFamily(FONT_MONO)
                    .fontColor(this.accentColorStore)
                    .padding({ left: 6, right: 6, top: 1, bottom: 1 })
                    .borderRadius(999)
                    .backgroundColor(accentSoftBg(this.accentColorStore))
                }
                .alignItems(VerticalAlign.Center)

                Text(formatCallDuration(this.controller.durationSeconds))
                  .fontSize(11)
                  .fontFamily(FONT_MONO)
                  .fontColor(INK3)
              }
              .alignItems(HorizontalAlign.Start)
            }
            .layoutWeight(1)
            .alignItems(VerticalAlign.Center)

            // Mute toggle
            Row() {
              Text(this.controller.muted ? '已静音' : '静音')
                .fontSize(12.5)
                .fontFamily(FONT_SANS)
                .fontColor(this.controller.muted ? ERROR : INK2)
            }
            .height(40)
            .padding({ left: 11, right: 11 })
            .borderRadius(999)
            .backgroundColor(this.controller.muted ? ERROR_BG : SURFACE2)
            .border({ width: 0.75, color: this.controller.muted ? ERROR : LINE })
            .justifyContent(FlexAlign.Center)
            .alignItems(VerticalAlign.Center)
            .onClick((): void => { this.controller.toggleMute(); })
            .accessibilityText(this.controller.muted ? '取消静音' : '静音麦克风')

            // Interrupt / Push-to-talk action
            if ((this.controller.usesCascadedHoldToTalk() && this.controller.phase !== 'connecting')
              || this.controller.phase === 'speaking' || this.controller.phase === 'thinking' || this.controller.phase === 'acting') {
              Row() {
                Text(this.actionButtonLabel())
                  .fontSize(12.5)
                  .fontFamily(FONT_SANS)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(this.accentColorStore)
              }
              .height(40)
              .padding({ left: 11, right: 11 })
              .borderRadius(999)
              .backgroundColor(accentSoftBg(this.accentColorStore))
              .border({ width: 0.75, color: accentEdge(this.accentColorStore) })
              .justifyContent(FlexAlign.Center)
              .alignItems(VerticalAlign.Center)
              .onTouch((event: TouchEvent): void => {
                if (!this.controller.canHoldToTalk()) return;
                if (event.type === TouchType.Down) this.controller.beginPushToTalk();
                if (event.type === TouchType.Up || event.type === TouchType.Cancel) this.controller.commitPushToTalk();
              })
              .onClick((): void => {
                if (this.controller.canHoldToTalk()) return;
                if (this.controller.usesCascadedHoldToTalk()) {
                  this.controller.beginPushToTalk();
                } else {
                  this.controller.interruptOrSpeakNow();
                }
              })
              .accessibilityText(this.actionButtonLabel())
            }

            // Hang up button
            Row() {
              Icon({ name: 'close', iconSize: 18, color: '#FFFFFF' })
            }
            .width(42)
            .height(42)
            .borderRadius(999)
            .backgroundColor(ERROR)
            .justifyContent(FlexAlign.Center)
            .alignItems(VerticalAlign.Center)
            .onClick((): void => { this.controller.hangUp(); })
            .accessibilityText('挂断语音通话')
          }
          .width('100%')
          .alignItems(VerticalAlign.Center)

          if (this.controller.phase !== 'connecting') {
            Row({ space: 8 }) {
              Row({ space: 5 }) {
                Text('打字')
                  .fontSize(12)
                  .fontFamily(FONT_SANS)
                  .fontColor(INK2)
                  .maxLines(1)
              }
              .height(32)
              .padding({ left: 11, right: 12 })
              .borderRadius(999)
              .backgroundColor(SURFACE2)
              .border({ width: 0.75, color: LINE })
              .alignItems(VerticalAlign.Center)
              .onClick((): void => { this.typingMode = true; })
              .accessibilityText('通话中打字发消息')

              Row({ space: 5 }) {
                Text('朗读文件')
                  .fontSize(12)
                  .fontFamily(FONT_SANS)
                  .fontColor(INK2)
                  .maxLines(1)
              }
              .height(32)
              .padding({ left: 11, right: 12 })
              .borderRadius(999)
              .backgroundColor(SURFACE2)
              .border({ width: 0.75, color: LINE })
              .alignItems(VerticalAlign.Center)
              .onClick((): void => {
                this.controller.pickDocumentDuringCall().then((picked: boolean): void => {
                  if (picked) {
                    this.controller.sendCallText('').catch((): void => {});
                  }
                }).catch((): void => {});
              })
              .accessibilityText('选择 Markdown 或 TXT 文件分段朗读')

              if (this.controller.hasVisualUploadSupport()) {
                Row({ space: 5 }) {
                  if (this.controller.uploadingImage) {
                    LoadingProgress()
                      .width(13)
                      .height(13)
                      .color(this.accentColorStore)
                  } else {
                    Icon({ name: 'hi_photos', iconSize: 14, color: INK2 })
                  }
                  Text(this.controller.uploadingImage ? '发送中…' : '选图')
                    .fontSize(12)
                    .fontFamily(FONT_SANS)
                    .fontColor(INK2)
                    .maxLines(1)
                }
                .height(32)
                .padding({ left: 11, right: 12 })
                .borderRadius(999)
                .backgroundColor(SURFACE2)
                .border({ width: 0.75, color: LINE })
                .alignItems(VerticalAlign.Center)
                .enabled(!this.controller.uploadingImage)
                .onClick((): void => {
                  this.controller.pickImageDuringCall().catch((): void => {});
                })
                .accessibilityText('通话中选图发送给助手查看')

                Row({ space: 5 }) {
                  Icon({ name: 'hi_camera', iconSize: 14, color: INK2 })
                  Text('拍照')
                    .fontSize(12)
                    .fontFamily(FONT_SANS)
                    .fontColor(INK2)
                    .maxLines(1)
                }
                .height(32)
                .padding({ left: 11, right: 12 })
                .borderRadius(999)
                .backgroundColor(SURFACE2)
                .border({ width: 0.75, color: LINE })
                .alignItems(VerticalAlign.Center)
                .enabled(!this.controller.uploadingImage)
                .onClick((): void => {
                  this.controller.takePhotoDuringCall().catch((): void => {});
                })
                .accessibilityText('通话中拍照发送给助手查看')
              }

              Blank()
            }
            .width('100%')
            .alignItems(VerticalAlign.Center)
          }
          }
        }
        .width('100%')
        .padding({ left: 14, right: 10, top: 10, bottom: 10 })
        .borderRadius(26)
        .backgroundColor(SURFACE)
        .border({ width: 1, color: accentEdge(this.accentColorStore) })
        .shadow({ radius: 14, color: HOME_GLASS_SHADOW, offsetY: 3 })
      }
    }
    .opacity(this.themeEpoch >= 0 && this.controller.uiTick >= 0 ? 1 : 1)
    .width('100%')
    .padding({ left: 20, right: 20, top: 4, bottom: 8 })
  }
}

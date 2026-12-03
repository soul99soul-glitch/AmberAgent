// VoiceCallTranscriptSheet.ets — 通话完整原文底部浮层内容（宿主 bindSheet 配 showClose: false）
// 按时间顺序列出单通语音通话内双方每句完整口语原文，头部使用统一自定义圆形关闭钮。

import type { VoiceCallCardModel, VoiceCallTranscriptEntry } from '@amber/chat-domain';
import {
  formatCallDuration, formatVoiceCallEntryTime, voiceCallEngineModeShortBadge,
} from '@amber/chat-domain';
import {
  ACCENT, BG, BODY, INK, INK2, INK3, LINE, META, SURFACE,
  accentEdge, accentSoftBg,
} from '../../design/tokens.ets';
import { FONT_MONO, FONT_SANS, FONT_SANS_SEMIBOLD } from '../../design/fonts.ets';
import { Icon } from '../ui/Icon.ets';

@Component
export struct VoiceCallTranscriptSheet {
  @Prop card: VoiceCallCardModel;
  @Prop agentDisplayName: string = 'Amber';
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  onClose: () => void = (): void => {};

  private subtitleText(): string {
    const duration: string = formatCallDuration(this.card.durationSeconds);
    const mode: string = voiceCallEngineModeShortBadge(this.card.engineMode);
    if (this.card.entries.length === 0) {
      return `${mode} · ${duration}`;
    }
    return `${mode} · ${duration} · ${this.card.turnCount} 轮 · ${this.card.entries.length} 条原文`;
  }

  private speakerLabel(entry: VoiceCallTranscriptEntry): string {
    if (entry.role === 'user') return '我';
    const trimmed: string = this.agentDisplayName.trim();
    return trimmed.length > 0 ? trimmed : 'Amber';
  }

  build(): void {
    Column() {
      Row() {
        Column({ space: 2 }) {
          Text('语音通话记录')
            .fontSize(17)
            .fontWeight(600)
            .fontFamily(FONT_SANS_SEMIBOLD)
            .fontColor(INK)
          Text(this.subtitleText())
            .fontSize(META)
            .fontFamily(FONT_MONO)
            .fontColor(INK3)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        Row() {
          Icon({ name: 'close', iconSize: 13, color: INK2 })
        }
        .width(34)
        .height(34)
        .borderRadius(17)
        .backgroundColor(SURFACE)
        .border({ width: 0.75, color: LINE })
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .accessibilityText('关闭语音通话记录')
        .onClick((): void => { this.onClose(); })
      }
      .width('100%')
      .padding({ left: 20, right: 16, top: 8, bottom: 12 })
      .alignItems(VerticalAlign.Center)

      Divider().color(LINE).strokeWidth(0.5)

      if (this.card.entries.length === 0) {
        Column({ space: 6 }) {
          Text('本次通话暂无语音转写内容')
            .fontSize(BODY)
            .fontFamily(FONT_SANS)
            .fontColor(INK2)
          Text('通话时长已记录，主脑委派产出的正式文字回复保留在对话流中。')
            .fontSize(12)
            .fontFamily(FONT_SANS)
            .fontColor(INK3)
            .textAlign(TextAlign.Center)
        }
        .width('100%')
        .layoutWeight(1)
        .padding({ left: 24, right: 24 })
        .justifyContent(FlexAlign.Center)
        .alignItems(HorizontalAlign.Center)
      } else {
        Scroll() {
          Column({ space: 10 }) {
            if (this.card.recapBullets.length > 0) {
              Column({ space: 6 }) {
                Text('通话纪要')
                  .fontSize(12.5)
                  .fontWeight(FontWeight.Medium)
                  .fontFamily(FONT_SANS_SEMIBOLD)
                  .fontColor(this.accentColorStore)
                ForEach(this.card.recapBullets, (bullet: string): void => {
                  Row({ space: 6 }) {
                    Column()
                      .width(4.5)
                      .height(4.5)
                      .borderRadius(999)
                      .backgroundColor(this.accentColorStore)
                      .margin({ top: 7 })
                    Text(bullet)
                      .fontSize(13)
                      .fontFamily(FONT_SANS)
                      .fontColor(INK)
                      .lineHeight(19)
                      .layoutWeight(1)
                  }
                  .width('100%')
                  .alignItems(VerticalAlign.Top)
                }, (bullet: string, index: number): string => `sheet-recap-${index}-${bullet}`)
              }
              .width('100%')
              .padding({ left: 14, right: 14, top: 11, bottom: 11 })
              .borderRadius(14)
              .backgroundColor(accentSoftBg(this.accentColorStore))
              .border({ width: 0.75, color: accentEdge(this.accentColorStore) })
              .alignItems(HorizontalAlign.Start)
            }
            ForEach(this.card.entries, (entry: VoiceCallTranscriptEntry): void => {
              Column({ space: 6 }) {
                Row() {
                  Text(this.speakerLabel(entry))
                    .fontSize(12)
                    .fontWeight(FontWeight.Medium)
                    .fontFamily(FONT_SANS_SEMIBOLD)
                    .fontColor(entry.role === 'user' ? this.accentColorStore : INK2)
                  Blank()
                  if (formatVoiceCallEntryTime(entry.createdAt).length > 0) {
                    Text(formatVoiceCallEntryTime(entry.createdAt))
                      .fontSize(11)
                      .fontFamily(FONT_MONO)
                      .fontColor(INK3)
                  }
                }
                .width('100%')
                .alignItems(VerticalAlign.Center)

                Text(entry.text)
                  .fontSize(14)
                  .fontFamily(FONT_SANS)
                  .fontColor(INK)
                  .lineHeight(21)
                  .copyOption(CopyOptions.LocalDevice)
                  .width('100%')
              }
              .width('100%')
              .padding({ left: 14, right: 14, top: 11, bottom: 11 })
              .borderRadius(14)
              .backgroundColor(entry.role === 'user' ? accentSoftBg(this.accentColorStore) : SURFACE)
              .border({
                width: 0.75,
                color: entry.role === 'user' ? accentEdge(this.accentColorStore) : LINE,
              })
              .alignItems(HorizontalAlign.Start)
            }, (entry: VoiceCallTranscriptEntry, index: number): string => `${entry.messageId}-${index}`)
          }
          .width('100%')
          .padding({ left: 18, right: 18, top: 14, bottom: 28 })
        }
        .layoutWeight(1)
        .scrollBar(BarState.Off)
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(BG)
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
  }
}

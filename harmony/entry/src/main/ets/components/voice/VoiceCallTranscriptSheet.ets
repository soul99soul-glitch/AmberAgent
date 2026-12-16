// VoiceCallTranscriptSheet.ets — 通话完整原文底部浮层内容（宿主 bindSheet 配 showClose: false）
// 按时间顺序列出单通语音通话内双方每句完整口语原文，头部使用统一自定义圆形关闭钮。

import { pasteboard } from '@kit.BasicServicesKit';
import { promptAction } from '@kit.ArkUI';
import type { VoiceCallCardModel, VoiceCallTranscriptEntry } from '@amber/chat-domain';
import {
  formatCallDuration, formatVoiceCallEntryTime, voiceCallEngineModeShortBadge,
} from '@amber/chat-domain';
import {
  ACCENT, ACCENT_INK, BG, BODY, INK, INK2, INK3, LINE, META, SURFACE,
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
  onRetry: (card: VoiceCallCardModel) => void = (_card: VoiceCallCardModel): void => {};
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

  private copyMinutes(): void {
    const lines = ['# ' + (this.card.title || '通话纪要')];
    if (this.card.overview) lines.push(this.card.overview);
    if (this.card.recapBullets.length) lines.push('## 核心要点\n- ' + this.card.recapBullets.join('\n- '));
    if (this.card.actionItems?.length) lines.push('## 待办与后续\n- ' + this.card.actionItems.join('\n- '));
    try {
      const data = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, lines.join('\n\n'));
      pasteboard.getSystemPasteboard().setDataSync(data);
      promptAction.showToast({ message: '已复制纪要' });
    } catch (_error) {
      promptAction.showToast({ message: '复制失败' });
    }
  }

  build(): void {
    Column() {
      Row() {
        Column({ space: 2 }) {
          Text(this.card.title || '语音通话')
            .fontSize(17)
            .fontWeight(600)
            .fontFamily(FONT_SANS_SEMIBOLD)
            .fontColor(INK)
          Text([formatVoiceCallEntryTime(this.card.startedAt), this.subtitleText()].filter((s: string) => s.length > 0).join(' · '))
            .fontSize(META)
            .fontFamily(FONT_MONO)
            .fontColor(INK3)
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

      Scroll() {
        Column({ space: 10 }) {
          if (this.card.entries.length > 0 || this.card.digestStatus === 'ready') {
            Column({ space: 10 }) {
              if (this.card.digestStatus === 'ready') {
                if (this.card.overview) {
                  Text(this.card.overview).fontSize(BODY).fontColor(INK).lineHeight(22)
                }
                if (this.card.recapBullets.length > 0) {
                  Text('核心要点').fontSize(13).fontWeight(FontWeight.Medium).fontColor(this.accentColorStore)
                  ForEach(this.card.recapBullets, (point: string): void => {
                    Text('• ' + point).width('100%').fontSize(14).lineHeight(21).fontColor(INK)
                  }, (point: string, index: number): string => index + '-' + point)
                }
                if ((this.card.actionItems?.length ?? 0) > 0) {
                  Text('待办与后续').fontSize(13).fontWeight(FontWeight.Medium).fontColor(this.accentColorStore)
                  ForEach(this.card.actionItems ?? [], (point: string): void => {
                    Text('• ' + point).width('100%').fontSize(14).lineHeight(21).fontColor(INK)
                  }, (point: string, index: number): string => index + '-' + point)
                }
              } else if (this.card.digestStatus === 'failed') {
                Text('纪要暂未生成').fontSize(13).fontColor(INK2)
              }
              Row({ space: 10 }) {
                if (this.card.digestStatus === 'ready') {
                  Button('复制纪要').fontColor(ACCENT_INK).height(34).fontSize(13).backgroundColor(this.accentColorStore)
                    .onClick((): void => { this.copyMinutes(); })
                }
                if (this.card.entries.length > 0) {
                  Button(this.card.digestStatus === 'generating' ? '正在整理…' :
                    (this.card.digestStatus === 'ready' ? '重新整理' : '整理纪要'))
                    .height(34).fontSize(13).fontColor(this.accentColorStore)
                    .backgroundColor(accentSoftBg(this.accentColorStore))
                    .enabled(this.card.digestStatus !== 'generating')
                    .onClick((): void => { this.onRetry(this.card); })
                }
              }
            }
            .width('100%')
            .padding(14)
            .borderRadius(14)
            .backgroundColor(SURFACE)
            .alignItems(HorizontalAlign.Start)
          }
          Text(this.card.entries.length ? '完整原文' : '本次通话暂无语音转写内容')
            .width('100%').fontSize(13).fontColor(INK2)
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
    .width('100%')
    .height('100%')
    .backgroundColor(BG)
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
  }
}

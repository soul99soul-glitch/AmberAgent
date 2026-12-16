// VoiceCallSummaryCard.ets — 时间线通话纪要与总结卡片
// 通话结束后展示时长、轮数、通话概览与顺口沉淀标记；点击卡片打开 bindSheet 查看全部原文。

import type { VoiceCallCardModel } from '@amber/chat-domain';
import { formatCallDuration, voiceCallEngineModeShortBadge } from '@amber/chat-domain';
import {
  ACCENT, INK, INK2, INK3, LINE, SURFACE, accentEdge, accentSoftBg,
} from '../../design/tokens.ets';
import { FONT_MONO, FONT_SANS, FONT_SANS_SEMIBOLD } from '../../design/fonts.ets';
import { Icon } from '../ui/Icon.ets';

@Component
export struct VoiceCallSummaryCard {
  @Prop card: VoiceCallCardModel;
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  onRetry: (card: VoiceCallCardModel) => void = (_card: VoiceCallCardModel): void => {};
  onOpen: () => void = (): void => {};

  private metaLine(): string {
    const duration: string = formatCallDuration(this.card.durationSeconds);
    if (this.card.turnCount > 0) {
      return `${duration} · ${this.card.turnCount} 轮`;
    }
    return `${duration} · 无语音转写`;
  }

  private savedHighlightsText(): string {
    const parts: string[] = [];
    const actions = this.card.actionItems?.length ?? 0;
    if (actions > 0) {
      parts.push('待办与后续 · ' + actions);
    } else if (this.card.savedTodosCount > 0) {
      parts.push(`已记 ${this.card.savedTodosCount} 条待办`);
    }
    if (this.card.savedMemoriesCount > 0) {
      parts.push(`已存 ${this.card.savedMemoriesCount} 条记忆`);
    }
    return parts.join(' · ');
  }

  build(): void {
    Column({ space: 10 }) {
      Row({ space: 10 }) {
        Row() {
          Icon({ name: 'waveform', iconSize: 16, color: this.accentColorStore })
        }
        .width(34)
        .height(34)
        .borderRadius(17)
        .backgroundColor(accentSoftBg(this.accentColorStore))
        .border({ width: 0.75, color: accentEdge(this.accentColorStore) })
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)

        Column({ space: 2 }) {
          Row({ space: 6 }) {
            Text(this.card.title || '语音通话')
              .fontSize(14.5)
              .fontWeight(FontWeight.Medium)
              .fontFamily(FONT_SANS_SEMIBOLD)
              .fontColor(INK)
              .layoutWeight(1)
            Text(voiceCallEngineModeShortBadge(this.card.engineMode))
              .fontSize(10.5)
              .fontFamily(FONT_MONO)
              .fontColor(this.accentColorStore)
              .padding({ left: 6, right: 6, top: 1, bottom: 1 })
              .borderRadius(999)
              .backgroundColor(accentSoftBg(this.accentColorStore))
          }
          .alignItems(VerticalAlign.Center)

          Text(this.metaLine())
            .fontSize(12)
            .fontFamily(FONT_MONO)
            .fontColor(INK3)
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        Row({ space: 2 }) {
          Text('原文')
            .fontSize(12)
            .fontFamily(FONT_SANS)
            .fontColor(INK3)
          Icon({ name: 'chevron_right', iconSize: 13, color: INK3 })
        }
        .alignItems(VerticalAlign.Center)
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)

      if (this.card.digestStatus === 'generating') {
        Row({ space: 7 }) {
          LoadingProgress().width(15).height(15).color(this.accentColorStore)
          Text('正在整理纪要…').fontSize(13).fontColor(INK2)
        }
      } else if (this.card.digestStatus === 'ready') {
        if (this.card.overview) {
          Text(this.card.overview).width('100%').fontSize(14).fontColor(INK).lineHeight(21)
        } else {
          ForEach(this.card.recapBullets, (point: string): void => {
            Text('• ' + point).width('100%').fontSize(13).fontColor(INK2).lineHeight(20)
          }, (point: string, index: number): string => index + '-' + point)
        }
        if (this.savedHighlightsText().length > 0) {
          Text(this.savedHighlightsText()).fontSize(12).fontColor(this.accentColorStore)
        }
      } else if (this.card.entries.length > 0) {
        Row({ space: 10 }) {
          if (this.card.digestStatus === 'failed') {
            Text('纪要暂未生成').fontSize(12).fontColor(INK3)
          }
          Button('整理纪要').height(32).fontSize(13).fontColor(this.accentColorStore)
            .backgroundColor(accentSoftBg(this.accentColorStore))
            .onClick((): void => { this.onRetry(this.card); })
        }
      }
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
    .padding({ left: 14, right: 14, top: 12, bottom: 12 })
    .margin({ top: 6, bottom: 6 })
    .borderRadius(18)
    .backgroundColor(SURFACE)
    .border({ width: 0.75, color: LINE })
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .onClick((): void => { this.onOpen(); })
    .accessibilityText(`语音通话记录，${this.metaLine()}，点击查看完整原文`)
  }
}

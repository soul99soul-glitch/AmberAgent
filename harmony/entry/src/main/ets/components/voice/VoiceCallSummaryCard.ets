// VoiceCallSummaryCard.ets — 时间线通话总结卡片
// 通话结束后替代平铺的口语转写气泡，展示通话时长、轮数与前 2 行原文预览；点击打开 bindSheet 查看全部原文。

import type { VoiceCallCardModel } from '@amber/chat-domain';
import { formatCallDuration, voiceCallEngineModeShortBadge } from '@amber/chat-domain';
import {
  ACCENT, INK, INK2, INK3, LINE, SURFACE, SURFACE2, accentEdge, accentSoftBg,
} from '../../design/tokens.ets';
import { FONT_MONO, FONT_SANS, FONT_SANS_SEMIBOLD } from '../../design/fonts.ets';
import { Icon } from '../ui/Icon.ets';

@Component
export struct VoiceCallSummaryCard {
  @Prop card: VoiceCallCardModel;
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  onOpen: () => void = (): void => {};

  private metaLine(): string {
    const duration: string = formatCallDuration(this.card.durationSeconds);
    if (this.card.turnCount > 0) {
      return `${duration} · ${this.card.turnCount} 轮`;
    }
    return `${duration} · 无语音转写`;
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
            Text('语音通话')
              .fontSize(14.5)
              .fontWeight(FontWeight.Medium)
              .fontFamily(FONT_SANS_SEMIBOLD)
              .fontColor(INK)
              .maxLines(1)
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
            .maxLines(1)
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        Row({ space: 2 }) {
          Text('查看')
            .fontSize(12)
            .fontFamily(FONT_SANS)
            .fontColor(INK3)
          Icon({ name: 'chevron_right', iconSize: 13, color: INK3 })
        }
        .alignItems(VerticalAlign.Center)
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)

      if (this.card.previewLines.length > 0) {
        Column({ space: 4 }) {
          ForEach(this.card.previewLines, (line: string): void => {
            Text(line)
              .fontSize(12.5)
              .fontFamily(FONT_SANS)
              .fontColor(INK2)
              .lineHeight(18)
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .width('100%')
          }, (line: string, index: number): string => `${this.card.callId}-p-${index}-${line.length}`)
        }
        .width('100%')
        .padding({ left: 11, right: 11, top: 8, bottom: 8 })
        .borderRadius(12)
        .backgroundColor(SURFACE2)
        .alignItems(HorizontalAlign.Start)
      }
    }
    .width('100%')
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

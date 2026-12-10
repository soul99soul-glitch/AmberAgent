// VoiceCallSummaryCard.ets — 时间线通话纪要与总结卡片
// 通话结束后展示时长、轮数、可折叠全量通话纪要（短通话 2–4 条 / 长通话 4–8 条）与顺口沉淀标记；点击卡片打开 bindSheet 查看全部原文。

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
  @State private recapExpanded: boolean = true;
  onOpen: () => void = (): void => {};

  private metaLine(): string {
    const duration: string = formatCallDuration(this.card.durationSeconds);
    if (this.card.turnCount > 0) {
      return `${duration} · ${this.card.turnCount} 轮`;
    }
    return `${duration} · 无语音转写`;
  }

  private hasRecapBullets(): boolean {
    return this.card.recapBullets.length > 0;
  }

  private savedHighlightsText(): string {
    const parts: string[] = [];
    if (this.card.savedTodosCount > 0) {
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

      if (this.hasRecapBullets()) {
        Column({ space: 6 }) {
          Row({ space: 6 }) {
            Text(`通话纪要（${this.card.recapBullets.length} 条）`)
              .fontSize(12)
              .fontWeight(FontWeight.Medium)
              .fontFamily(FONT_SANS_SEMIBOLD)
              .fontColor(INK2)
            if (this.savedHighlightsText().length > 0) {
              Text(this.savedHighlightsText())
                .fontSize(10.5)
                .fontFamily(FONT_SANS)
                .fontColor(this.accentColorStore)
                .padding({ left: 6, right: 6, top: 1, bottom: 1 })
                .borderRadius(999)
                .backgroundColor(accentSoftBg(this.accentColorStore))
                .maxLines(1)
            }
            Blank()
            Row({ space: 2 }) {
              Text(this.recapExpanded ? '收起' : '展开')
                .fontSize(11.5)
                .fontFamily(FONT_SANS)
                .fontColor(INK3)
              Icon({ name: this.recapExpanded ? 'chevron_down' : 'chevron_right', iconSize: 12, color: INK3 })
            }
            .padding({ left: 6, right: 2, top: 2, bottom: 2 })
            .alignItems(VerticalAlign.Center)
            .onClick((): void => {
              this.recapExpanded = !this.recapExpanded;
            })
            .accessibilityText(this.recapExpanded ? '收起通话纪要' : '展开通话纪要')
          }
          .width('100%')
          .alignItems(VerticalAlign.Center)

          if (this.recapExpanded) {
            Column({ space: 5 }) {
              ForEach(this.card.recapBullets, (bullet: string): void => {
                Row({ space: 6 }) {
                  Column()
                    .width(4.5)
                    .height(4.5)
                    .borderRadius(999)
                    .backgroundColor(this.accentColorStore)
                    .margin({ top: 7 })
                  Text(bullet)
                    .fontSize(12.5)
                    .fontFamily(FONT_SANS)
                    .fontColor(INK2)
                    .lineHeight(18)
                    .maxLines(3)
                    .textOverflow({ overflow: TextOverflow.Ellipsis })
                    .layoutWeight(1)
                }
                .width('100%')
                .alignItems(VerticalAlign.Top)
              }, (bullet: string, index: number): string => `recap-${index}-${bullet}`)
            }
            .width('100%')
            .alignItems(HorizontalAlign.Start)
          }
        }
        .width('100%')
        .padding({ left: 11, right: 11, top: 8, bottom: 9 })
        .borderRadius(12)
        .backgroundColor(SURFACE2)
        .alignItems(HorizontalAlign.Start)
      } else if (this.card.previewLines.length > 0) {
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
          }, (line: string, index: number): string => `${index}-${line}`)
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

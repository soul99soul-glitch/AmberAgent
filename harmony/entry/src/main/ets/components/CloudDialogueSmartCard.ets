// CloudDialogueSmartCard.ets — Contract v1 带来源只读差异稿 & L1-L3 结构化审批单原生卡片
// 复用 NativeSmartUiCard / VisualArtifactCard 暖纸面令牌体系：
//   - @StorageProp('themeEpoch') + ForEach 重建确保深浅色实时刷新
//   - 所有主/次文本、徽标与按钮严格满足 WCAG AA ≥ 4.5:1 对比度（不使用 INK3/INK4 承载关键文案）
//   - 所有可交互控件热区 ≥ 44vp
//   - requiresLocalApproval === true / riskLevel === 'L3' / 403 锁定场景严格隐藏远程批准按钮

import type {
  CloudDialogueCardModel,
  CloudDialogueRiskLevel,
  CloudDialogueSourceChip,
} from '@amber/chat-domain';
import {
  CLOUD_LOCAL_APPROVAL_NOTICE,
  isRemoteApprovalForbidden,
} from '@amber/chat-domain';
import {
  ACCENT, ACCENT_INK, CODE_BG, ERROR, ERROR_BG, INFO_BG, INFO_FG,
  INK, INK2, LINE, LINE2, SUCCESS_BG, SUCCESS_FG, SURFACE, SURFACE2,
  WARNING_BG, WARNING_FG,
} from '../design/tokens.ets';
import { FONT_MONO, FONT_SANS } from '../design/fonts.ets';

const COLLAPSED_DIFF_LINES: number = 10;

export interface CloudDiffLineItem {
  index: number;
  text: string;
  kind: 'add' | 'del' | 'hunk' | 'ctx';
}

export const parseReadonlyDiffLines = (diffPreview: string): CloudDiffLineItem[] => {
  const normalized: string = diffPreview.replace(/\r\n/g, '\n').trimEnd();
  if (normalized.length === 0) return [];
  const rawLines: string[] = normalized.split('\n');
  const result: CloudDiffLineItem[] = [];
  for (let i: number = 0; i < rawLines.length; i++) {
    const line: string = rawLines[i];
    let kind: 'add' | 'del' | 'hunk' | 'ctx' = 'ctx';
    if (line.startsWith('@@')) kind = 'hunk';
    else if (line.startsWith('+') && !line.startsWith('+++')) kind = 'add';
    else if (line.startsWith('-') && !line.startsWith('---')) kind = 'del';
    result.push({ index: i, text: line, kind: kind });
  }
  return result;
};

export const shouldHideRemoteApproveButton = (card: CloudDialogueCardModel): boolean => {
  return isRemoteApprovalForbidden(card.riskLevel, card.requiresLocalApproval, card.riskLevel === 'L3', false);
};

@Component
export struct CloudDialogueSmartCard {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @Prop card: CloudDialogueCardModel;
  @Prop busy: boolean = false;
  onApprove: (card: CloudDialogueCardModel) => void = (_card: CloudDialogueCardModel): void => {};
  onReject: (card: CloudDialogueCardModel) => void = (_card: CloudDialogueCardModel): void => {};
  onRequestRevision: (card: CloudDialogueCardModel) => void = (_card: CloudDialogueCardModel): void => {};

  @State private diffExpanded: boolean = false;

  private isLocalOnlyApproval(): boolean {
    return shouldHideRemoteApproveButton(this.card);
  }

  private riskBadgeFg(risk: CloudDialogueRiskLevel | null): string {
    if (risk === 'L3') return ERROR;
    if (risk === 'L2') return WARNING_FG;
    return INFO_FG;
  }

  private riskBadgeBg(risk: CloudDialogueRiskLevel | null): string {
    if (risk === 'L3') return ERROR_BG;
    if (risk === 'L2') return WARNING_BG;
    return INFO_BG;
  }

  private riskBadgeText(risk: CloudDialogueRiskLevel | null): string {
    if (risk === 'L3') return 'L3 高危';
    if (risk === 'L2') return 'L2 中风险';
    if (risk === 'L1') return 'L1 低风险';
    return '只读差异';
  }

  private cardBorderColor(): string {
    if (this.card.cardKind === 'approval' && this.card.status === 'pending') {
      if (this.isLocalOnlyApproval()) return ERROR;
      if (this.card.riskLevel === 'L2') return WARNING_FG;
    }
    return LINE;
  }

  private diffLineColor(kind: 'add' | 'del' | 'hunk' | 'ctx'): string {
    if (kind === 'add') return SUCCESS_FG;
    if (kind === 'del') return ERROR;
    if (kind === 'hunk') return INFO_FG;
    return INK;
  }

  private visibleDiffLines(): CloudDiffLineItem[] {
    const all: CloudDiffLineItem[] = parseReadonlyDiffLines(this.card.diffPreview);
    if (this.diffExpanded || all.length <= COLLAPSED_DIFF_LINES) return all;
    return all.slice(0, COLLAPSED_DIFF_LINES);
  }

  private totalDiffLineCount(): number {
    return parseReadonlyDiffLines(this.card.diffPreview).length;
  }

  private localApprovalNoticeText(): string {
    const custom: string = this.card.remoteApprovalBlockedReason.trim();
    return custom.length > 0 ? custom : CLOUD_LOCAL_APPROVAL_NOTICE;
  }

  private statusPillLabel(): string {
    if (this.card.status === 'approved') return '已批准';
    if (this.card.status === 'rejected') return '已驳回';
    if (this.card.status === 'revision_requested') return '已点名修改';
    return '';
  }

  @Builder
  private CardHeader(): void {
    Flex({ wrap: FlexWrap.Wrap, alignItems: ItemAlign.Center }) {
      Text(this.card.cardKind === 'approval' ? '结构化审批单' : '带来源差异稿')
        .fontSize(12)
        .fontWeight(FontWeight.Bold)
        .fontFamily(FONT_SANS)
        .fontColor(INK)
        .margin({ right: 8, bottom: 4 })

      Text(this.card.targetDevice.length > 0 ? this.card.targetDevice : 'Mac')
        .fontSize(11.5)
        .fontWeight(FontWeight.Medium)
        .fontFamily(FONT_SANS)
        .fontColor(INK2)
        .padding({ left: 8, right: 8, top: 3, bottom: 3 })
        .backgroundColor(SURFACE2)
        .borderRadius(999)
        .border({ width: 0.75, color: LINE2 })
        .margin({ right: 6, bottom: 4 })

      Text(this.riskBadgeText(this.card.riskLevel))
        .fontSize(11.5)
        .fontWeight(FontWeight.Bold)
        .fontFamily(FONT_SANS)
        .fontColor(this.riskBadgeFg(this.card.riskLevel))
        .padding({ left: 8, right: 8, top: 3, bottom: 3 })
        .backgroundColor(this.riskBadgeBg(this.card.riskLevel))
        .borderRadius(999)
        .margin({ right: 6, bottom: 4 })

      if (this.statusPillLabel().length > 0) {
        Text(this.statusPillLabel())
          .fontSize(11.5)
          .fontWeight(FontWeight.Medium)
          .fontFamily(FONT_SANS)
          .fontColor(this.card.status === 'approved' ? SUCCESS_FG : ERROR)
          .padding({ left: 8, right: 8, top: 3, bottom: 3 })
          .backgroundColor(this.card.status === 'approved' ? SUCCESS_BG : ERROR_BG)
          .borderRadius(999)
          .margin({ bottom: 4 })
      }
    }
    .width('100%')
  }

  @Builder
  private SourceCapsules(): void {
    if (this.card.sourceChips.length > 0) {
      Flex({ wrap: FlexWrap.Wrap, alignItems: ItemAlign.Center }) {
        ForEach(this.card.sourceChips, (chip: CloudDialogueSourceChip, idx: number): void => {
          Row({ space: 4 }) {
            Text(chip.label)
              .fontSize(12)
              .fontFamily(FONT_MONO)
              .fontColor(INK)
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
            if (chip.lineRange !== undefined && chip.lineRange.length > 0) {
              Text(chip.lineRange)
                .fontSize(11)
                .fontFamily(FONT_MONO)
                .fontColor(INK2)
            }
          }
          .padding({ left: 10, right: 10, top: 5, bottom: 5 })
          .backgroundColor(SURFACE2)
          .borderRadius(999)
          .border({ width: 0.75, color: LINE2 })
          .margin({ right: 6, bottom: 6 })
          .accessibilityText(`来源文件 ${chip.path}`)
        }, (chip: CloudDialogueSourceChip, idx: number): string => `${chip.path}:${chip.lineRange ?? ''}:${idx}`)
      }
      .width('100%')
    }
  }

  @Builder
  private ReadonlyDiffBlock(): void {
    if (this.card.diffPreview.trim().length > 0) {
      Column({ space: 2 }) {
        ForEach(this.visibleDiffLines(), (line: CloudDiffLineItem): void => {
          Text(line.text.length > 0 ? line.text : ' ')
            .fontSize(12)
            .fontFamily(FONT_MONO)
            .fontColor(this.diffLineColor(line.kind))
            .lineHeight(18)
            .width('100%')
        }, (line: CloudDiffLineItem): string => `${this.card.cardId}:diff:${line.index}`)

        if (this.totalDiffLineCount() > COLLAPSED_DIFF_LINES) {
          Row() {
            Text(this.diffExpanded
              ? '收起差异预览'
              : `展开完整只读差异（共 ${this.totalDiffLineCount()} 行）`)
              .fontSize(12.5)
              .fontWeight(FontWeight.Medium)
              .fontFamily(FONT_SANS)
              .fontColor(INK)
          }
          .width('100%')
          .constraintSize({ minHeight: 44 })
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .margin({ top: 6 })
          .backgroundColor(SURFACE)
          .borderRadius(10)
          .border({ width: 0.75, color: LINE2 })
          .onClick((): void => {
            this.diffExpanded = !this.diffExpanded;
          })
        }
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
      .padding({ left: 12, right: 12, top: 10, bottom: 10 })
      .backgroundColor(CODE_BG)
      .borderRadius(12)
      .border({ width: 0.75, color: LINE })
    }
  }

  @Builder
  private ActionFooter(): void {
    if (this.card.cardKind === 'approval' && this.card.status === 'pending') {
      Column({ space: 8 }) {
        if (this.isLocalOnlyApproval()) {
          Row({ space: 8 }) {
            Text(this.localApprovalNoticeText())
              .fontSize(13)
              .fontWeight(FontWeight.Medium)
              .fontFamily(FONT_SANS)
              .fontColor(ERROR)
              .lineHeight(19)
              .layoutWeight(1)
          }
          .width('100%')
          .padding({ left: 12, right: 12, top: 10, bottom: 10 })
          .backgroundColor(ERROR_BG)
          .borderRadius(12)
          .border({ width: 0.75, color: ERROR })
        }

        Row({ space: 8 }) {
          if (!this.isLocalOnlyApproval()) {
            Row() {
              Text(this.busy ? '处理中…' : '批准')
                .fontSize(13.5)
                .fontWeight(FontWeight.Bold)
                .fontFamily(FONT_SANS)
                .fontColor(ACCENT_INK)
            }
            .layoutWeight(1)
            .constraintSize({ minHeight: 44, minWidth: 44 })
            .justifyContent(FlexAlign.Center)
            .alignItems(VerticalAlign.Center)
            .padding({ left: 12, right: 12 })
            .backgroundColor(this.accentColorStore)
            .borderRadius(12)
            .enabled(!this.busy)
            .onClick((): void => {
              this.onApprove(this.card);
            })
          }

          Row() {
            Text('驳回')
              .fontSize(13.5)
              .fontWeight(FontWeight.Medium)
              .fontFamily(FONT_SANS)
              .fontColor(ERROR)
          }
          .layoutWeight(1)
          .constraintSize({ minHeight: 44, minWidth: 44 })
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .padding({ left: 12, right: 12 })
          .backgroundColor(SURFACE2)
          .borderRadius(12)
          .border({ width: 0.75, color: ERROR })
          .enabled(!this.busy)
          .onClick((): void => {
            this.onReject(this.card);
          })

          Row() {
            Text('点名修改')
              .fontSize(13.5)
              .fontWeight(FontWeight.Medium)
              .fontFamily(FONT_SANS)
              .fontColor(INK)
          }
          .layoutWeight(1)
          .constraintSize({ minHeight: 44, minWidth: 44 })
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .padding({ left: 12, right: 12 })
          .backgroundColor(SURFACE2)
          .borderRadius(12)
          .border({ width: 0.75, color: LINE2 })
          .enabled(!this.busy)
          .onClick((): void => {
            this.onRequestRevision(this.card);
          })
        }
        .width('100%')
      }
      .width('100%')
    } else {
      Row({ space: 8 }) {
        Row() {
          Text('点名修改')
            .fontSize(13)
            .fontWeight(FontWeight.Medium)
            .fontFamily(FONT_SANS)
            .fontColor(INK)
        }
        .constraintSize({ minHeight: 44, minWidth: 92 })
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .padding({ left: 14, right: 14 })
        .backgroundColor(SURFACE2)
        .borderRadius(12)
        .border({ width: 0.75, color: LINE2 })
        .enabled(!this.busy)
        .onClick((): void => {
          this.onRequestRevision(this.card);
        })
      }
      .width('100%')
      .justifyContent(FlexAlign.End)
    }
  }

  @Builder
  private CardBody(): void {
    Column({ space: 10 }) {
      this.CardHeader()

      if (this.card.targetSummary.length > 0 || this.card.title.length > 0) {
        Text(this.card.targetSummary.length > 0 ? this.card.targetSummary : this.card.title)
          .fontSize(14.5)
          .fontWeight(FontWeight.Medium)
          .fontFamily(FONT_SANS)
          .fontColor(INK)
          .lineHeight(21)
          .width('100%')
      }

      if (this.card.diffPreview.trim().length === 0 && this.card.bodyText.length > 0) {
        Text(this.card.bodyText)
          .fontSize(13)
          .fontFamily(FONT_SANS)
          .fontColor(INK2)
          .lineHeight(19)
          .maxLines(6)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .width('100%')
      }

      this.SourceCapsules()
      this.ReadonlyDiffBlock()
      this.ActionFooter()
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
  }

  build(): void {
    Column() {
      ForEach([this.themeEpoch], (_epoch: number): void => {
        this.CardBody();
      }, (epoch: number): string => `${this.card.cardId}:${epoch}:${this.card.status}:${this.card.requiresLocalApproval}`)
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
    .padding({ left: 16, right: 16, top: 12, bottom: 12 })
    .backgroundColor(SURFACE)
    .border({ width: 1, color: this.cardBorderColor() })
    .borderRadius(16)
    .margin({ top: 6, bottom: 8 })
  }
}

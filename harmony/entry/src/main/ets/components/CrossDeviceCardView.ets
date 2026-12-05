// CrossDeviceCardView.ets — 统一跨设备对话流五种卡片（§4 crossDeviceCard）
// 支持 kind: screen | result | file | approval | handoff
// 严格遵循 ArkTS V1 + strict mode 铁律：无 any/unknown、全人话文案、404 自动隐藏对应按钮。

import { FONT_SANS, FONT_SANS_MEDIUM, FONT_SANS_SEMIBOLD } from '../design/fonts.ets';
import {
  ACCENT, ACCENT_INK, accentEdge, accentSoftBg, ERROR, ERROR_BG, INK, INK2, INK3, INK4, LINE,
  SUCCESS_BG, SUCCESS_FG, SURFACE, SURFACE2, WARNING_BG, WARNING_FG, lineHeightForSize,
} from '../design/tokens.ets';
import { MediaImage } from './MediaImage.ets';
import { Icon } from './ui/Icon.ets';
import type {
  CrossDeviceCardAttachment,
  OrchestrationStep,
  OrchestrationStepStatus,
  UIMessagePartCrossDeviceCard,
} from '@amber/chat-domain';
import {
  canRefreshScreenCard,
  readApprovalCardPayload,
  readFileCardPayload,
  readHandoffCardPayload,
  readOrchestrationCardPayload,
  readResultCardPayload,
  readScreenCardPayload,
} from '@amber/chat-domain';
import { APP_STORAGE_XDEV_API_PEEK_SUPPORTED } from '../platform_impl/CrossDeviceWave2Runtime.ets';

export type CrossDeviceCardActionType =
  | 'peek_again'
  | 'preview_image'
  | 'play_video'
  | 'open_file'
  | 'send_file_to_agent'
  | 'approve_request'
  | 'deny_request'
  | 'answer_request'
  | 'continue_handoff'
  | 'dismiss_handoff'
  | 'return_handoff_result';

export interface CrossDeviceCardAction {
  type: CrossDeviceCardActionType;
  card: UIMessagePartCrossDeviceCard;
  imageUrl?: string;
  answerText?: string;
  attachment?: CrossDeviceCardAttachment;
}

const formatFileSize = (bytes: number): string => {
  if (bytes <= 0) return '0 B';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
};

const shortMimeLabel = (mime: string): string => {
  const clean: string = mime.trim().toLowerCase();
  if (clean.length === 0) return '';
  if (clean === 'application/pdf') return 'PDF';
  if (clean.startsWith('image/')) return '图片';
  if (clean.startsWith('text/')) return '文本';
  if (clean.includes('word') || clean.includes('document')) return '文档';
  if (clean.includes('sheet') || clean.includes('excel')) return '表格';
  if (clean.includes('presentation') || clean.includes('powerpoint')) return '演示文稿';
  if (clean.includes('zip') || clean.includes('archive')) return '压缩包';
  return '';
};

const statusLabelFor = (card: UIMessagePartCrossDeviceCard): string => {
  if (card.status === 'running') return '进行中';
  if (card.status === 'failed') return card.kind === 'approval' ? '已拒绝' : '未完成';
  if (card.status === 'expired') return '已过期';
  if (card.status === 'pending') {
    if (card.kind === 'approval') return '待确认';
    if (card.kind === 'handoff') return '待接续';
    return '等待中';
  }
  if (card.kind === 'approval') return '已批准';
  if (card.kind === 'handoff') return '已接力';
  return '已完成';
};

const statusFgFor = (card: UIMessagePartCrossDeviceCard): string => {
  if (card.status === 'running' || card.status === 'pending') return WARNING_FG;
  if (card.status === 'failed') return ERROR;
  if (card.status === 'expired') return INK3;
  return SUCCESS_FG;
};

const statusBgFor = (card: UIMessagePartCrossDeviceCard): string => {
  if (card.status === 'running' || card.status === 'pending') return WARNING_BG;
  if (card.status === 'failed') return ERROR_BG;
  if (card.status === 'expired') return SURFACE2;
  return SUCCESS_BG;
};

const cardKindIconFor = (card: UIMessagePartCrossDeviceCard): string => {
  if (card.kind === 'screen') return 'ph_laptop';
  if (card.kind === 'result') return 'check_circle';
  if (card.kind === 'file') return 'ph_files';
  if (card.kind === 'approval') return 'ph_shield';
  if (card.kind === 'orchestration') return 'ph_cpu';
  return 'share';
};

const formatDurationSec = (durationMs: number): string => {
  if (durationMs <= 0) return '';
  const secs: number = Math.max(1, Math.round(durationMs / 1000));
  return `${secs} 秒`;
};

const isPlayableVideoSource = (ref: string): boolean => {
  const clean: string = ref.trim();
  return clean.startsWith('file://') || clean.startsWith('/') || clean.startsWith('http://') || clean.startsWith('https://');
};

const stepStatusLabel = (status: OrchestrationStepStatus): string => {
  if (status === 'done') return '完成';
  if (status === 'running') return '执行中';
  if (status === 'waiting_approval') return '等你确认';
  if (status === 'failed') return '失败';
  if (status === 'skipped') return '已跳过';
  return '排队中';
};

const stepStatusFg = (status: OrchestrationStepStatus): string => {
  if (status === 'done') return SUCCESS_FG;
  if (status === 'running' || status === 'waiting_approval') return WARNING_FG;
  if (status === 'failed') return ERROR;
  return INK3;
};

const stepStatusBg = (status: OrchestrationStepStatus): string => {
  if (status === 'done') return SUCCESS_BG;
  if (status === 'running' || status === 'waiting_approval') return WARNING_BG;
  if (status === 'failed') return ERROR_BG;
  return SURFACE2;
};

@Component
export struct CrossDeviceCardView {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp(APP_STORAGE_XDEV_API_PEEK_SUPPORTED) apiPeekSupported: boolean = true;
  @Prop card: UIMessagePartCrossDeviceCard | null = null;
  @Prop busyCardId: string = '';
  onAction: (action: CrossDeviceCardAction) => void = (_a: CrossDeviceCardAction): void => {};
  @State private resultExpanded: boolean = false;
  @State private handoffExpanded: boolean = false;
  @State private answerDraft: string = '';
  @State private playingVideoCardId: string = '';
  @State private videoPlaybackFailed: boolean = false;

  private isBusy(): boolean {
    return this.card !== null && this.busyCardId.length > 0 && this.busyCardId === this.card.cardId;
  }

  private cardBorderColor(card: UIMessagePartCrossDeviceCard): string {
    if (card.kind === 'approval' && card.status === 'pending') {
      const payload = readApprovalCardPayload(card);
      if (payload.requiresLocalApproval || payload.riskLevel.toUpperCase() === 'L3') {
        return ERROR;
      }
      return accentEdge(this.accentColorStore);
    }
    return LINE;
  }

  private fileMetaLine(card: UIMessagePartCrossDeviceCard): string {
    const payload = readFileCardPayload(card);
    const parts: string[] = [];
    parts.push(card.sourceDeviceName || '其他设备');
    if (payload.sizeBytes > 0) parts.push(formatFileSize(payload.sizeBytes));
    const kindLabel: string = shortMimeLabel(payload.mimeType);
    if (kindLabel.length > 0) parts.push(kindLabel);
    return parts.join(' · ');
  }

  private fileHeaderTitle(card: UIMessagePartCrossDeviceCard): string {
    const payload = readFileCardPayload(card);
    const title: string = card.title.trim();
    if (title.length > 0 && title !== payload.name.trim()) return title;
    return payload.direction === 'out' ? '已发送文件' : '收到跨设备文件';
  }

  @Builder
  private CardHeader(badge: string, title: string, card: UIMessagePartCrossDeviceCard): void {
    Row({ space: 8 }) {
      Row() {
        Icon({ name: cardKindIconFor(card), iconSize: 15, color: this.accentColorStore })
      }
      .width(26).height(26).borderRadius(8)
      .backgroundColor(accentSoftBg(this.accentColorStore))
      .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)

      Column({ space: 1 }) {
        Text(title)
          .fontSize(14).fontFamily(FONT_SANS_SEMIBOLD).fontColor(INK)
          .lineHeight(lineHeightForSize(14))
          .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        if (badge.length > 0 && badge !== title) {
          Text(badge)
            .fontSize(11).fontFamily(FONT_SANS_MEDIUM).fontColor(INK3)
            .lineHeight(lineHeightForSize(11))
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        }
      }
      .layoutWeight(1).alignItems(HorizontalAlign.Start)

      Text(statusLabelFor(card))
        .fontSize(11).fontFamily(FONT_SANS_MEDIUM).fontColor(statusFgFor(card))
        .lineHeight(lineHeightForSize(11))
        .padding({ left: 8, right: 8, top: 3.5, bottom: 3.5 })
        .borderRadius(999).backgroundColor(statusBgFor(card))
        .maxLines(1)
    }
    .width('100%')
    .alignItems(VerticalAlign.Center)
  }

  private screenVisualImageRef(card: UIMessagePartCrossDeviceCard): string {
    const p = readScreenCardPayload(card);
    return p.imageRef.length > 0 ? p.imageRef : p.posterRef;
  }

  @Builder
  private ScreenCardBody(card: UIMessagePartCrossDeviceCard): void {
    Column({ space: 10 }) {
      this.CardHeader(
        card.sourceDeviceName || '远端设备',
        card.title || `${card.sourceDeviceName || '远端设备'} ${readScreenCardPayload(card).videoRef.length > 0 ? '屏幕录制' : '屏幕画面'}`,
        card,
      )
      if (readScreenCardPayload(card).videoRef.length > 0) {
        if (this.playingVideoCardId === card.cardId
          && isPlayableVideoSource(readScreenCardPayload(card).videoRef)
          && !this.videoPlaybackFailed) {
          Video({
            src: readScreenCardPayload(card).videoRef,
            previewUri: readScreenCardPayload(card).posterRef.length > 0
              ? readScreenCardPayload(card).posterRef : undefined,
          })
            .controls(true)
            .autoPlay(true)
            .loop(false)
            .objectFit(ImageFit.Contain)
            .width('100%')
            .height(210)
            .backgroundColor(Color.Black)
            .borderRadius(12)
            .onError((): void => {
              this.videoPlaybackFailed = true;
              this.playingVideoCardId = '';
            })
        } else {
          Stack({ alignContent: Alignment.Center }) {
            if (readScreenCardPayload(card).posterRef.length > 0) {
              MediaImage({
                url: readScreenCardPayload(card).posterRef,
                frameWidth: '100%',
                frameHeight: 200,
                fit: ImageFit.Contain,
                radius: 10,
              })
            } else {
              Column()
                .width('100%').height(168)
                .backgroundColor(SURFACE2)
            }
            Column({ space: 6 }) {
              Row() {
                Text('▶')
                  .fontSize(18).fontColor(ACCENT_INK)
              }
              .width(46).height(46).borderRadius(23)
              .backgroundColor(this.accentColorStore)
              .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)
              Text(this.isBusy() ? '准备播放…' : (formatDurationSec(readScreenCardPayload(card).durationMs).length > 0
                ? `点击播放 · ${formatDurationSec(readScreenCardPayload(card).durationMs)}`
                : '点击播放视频'))
                .fontSize(12).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
                .padding({ left: 10, right: 10, top: 4, bottom: 4 })
                .borderRadius(999).backgroundColor(SURFACE)
                .border({ width: 0.5, color: LINE })
            }
            .alignItems(HorizontalAlign.Center)
          }
          .width('100%')
          .borderRadius(12)
          .backgroundColor(SURFACE2)
          .border({ width: 0.5, color: LINE })
          .clip(true)
          .onClick((): void => {
            if (this.isBusy()) return;
            this.videoPlaybackFailed = false;
            const ref: string = readScreenCardPayload(card).videoRef;
            if (isPlayableVideoSource(ref)) {
              this.playingVideoCardId = card.cardId;
            } else {
              this.onAction({ type: 'play_video', card });
            }
          })
        }
      } else if (this.screenVisualImageRef(card).length > 0) {
        Column() {
          MediaImage({
            url: this.screenVisualImageRef(card),
            frameWidth: '100%',
            frameHeight: 200,
            fit: ImageFit.Contain,
            radius: 10,
            onOpen: (url: string): void => {
              this.onAction({ type: 'preview_image', card, imageUrl: url });
            },
          })
        }
        .width('100%')
        .borderRadius(12)
        .backgroundColor(SURFACE2)
        .border({ width: 0.5, color: LINE })
        .clip(true)
      } else {
        Row({ space: 8 }) {
          Icon({ name: 'ph_imageSquare', iconSize: 18, color: INK3 })
          Text('暂无可用画面')
            .fontSize(12.5).fontFamily(FONT_SANS).fontColor(INK3)
        }
        .width('100%').height(84)
        .borderRadius(12).backgroundColor(SURFACE2).border({ width: 0.5, color: LINE })
        .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)
      }

      if (this.screenVisualImageRef(card).length > 0 || (this.apiPeekSupported && canRefreshScreenCard(card))) {
        Row({ space: 8 }) {
          if (this.screenVisualImageRef(card).length > 0) {
            Text('查看大图')
              .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
              .lineHeight(lineHeightForSize(12.5))
              .padding({ left: 14, right: 14, top: 7, bottom: 7 })
              .constraintSize({ minHeight: 34 })
              .borderRadius(999).backgroundColor(SURFACE2).border({ width: 0.75, color: LINE })
              .onClick((): void => {
                this.onAction({ type: 'preview_image', card, imageUrl: this.screenVisualImageRef(card) });
              })
          }
          if (this.apiPeekSupported && canRefreshScreenCard(card)) {
            Text(this.isBusy() ? '获取中…' : '刷新画面')
              .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(ACCENT_INK)
              .lineHeight(lineHeightForSize(12.5))
              .padding({ left: 14, right: 14, top: 7, bottom: 7 })
              .constraintSize({ minHeight: 34 })
              .borderRadius(999).backgroundColor(this.accentColorStore)
              .opacity(this.isBusy() ? 0.65 : 1)
              .onClick((): void => {
                if (!this.isBusy()) this.onAction({ type: 'peek_again', card });
              })
          }
        }
        .width('100%')
      }
    }
    .width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  private ResultCardBody(card: UIMessagePartCrossDeviceCard): void {
    Column({ space: 10 }) {
      this.CardHeader(`${readResultCardPayload(card).targetLabel || '远端'} 执行`, card.title || '执行结果', card)
      Text(this.resultExpanded
        ? (readResultCardPayload(card).detailText || readResultCardPayload(card).summary)
        : (readResultCardPayload(card).summary || readResultCardPayload(card).detailText))
        .fontSize(13.5).fontFamily(FONT_SANS).fontColor(INK)
        .lineHeight(20)
        .maxLines(this.resultExpanded ? 100 : 3)
        .textOverflow({ overflow: TextOverflow.Ellipsis })
        .width('100%')

      if (readResultCardPayload(card).attachments.length > 0) {
        Column({ space: 8 }) {
          ForEach(readResultCardPayload(card).attachments, (att: CrossDeviceCardAttachment, idx: number): void => {
            if (att.mimeType.startsWith('image/') && (att.url !== undefined || att.localPath !== undefined)) {
              Column() {
                MediaImage({
                  url: att.url ?? `file://${att.localPath ?? ''}`,
                  frameWidth: '100%',
                  frameHeight: 168,
                  fit: ImageFit.Contain,
                  radius: 10,
                  onOpen: (url: string): void => {
                    this.onAction({ type: 'preview_image', card, imageUrl: url });
                  },
                })
              }
              .width('100%')
              .borderRadius(10).backgroundColor(SURFACE2).border({ width: 0.5, color: LINE })
              .clip(true)
            } else {
              Row({ space: 8 }) {
                Icon({ name: 'ph_files', iconSize: 15, color: this.accentColorStore })
                Text(att.name)
                  .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
                  .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                if (att.sizeBytes !== undefined && att.sizeBytes > 0) {
                  Text(formatFileSize(att.sizeBytes))
                    .fontSize(11).fontFamily(FONT_SANS).fontColor(INK3)
                }
                Icon({ name: 'chevron_right', iconSize: 14, color: INK4 })
              }
              .width('100%').padding({ left: 10, right: 10, top: 8, bottom: 8 })
              .borderRadius(10).backgroundColor(SURFACE2).border({ width: 0.5, color: LINE })
              .alignItems(VerticalAlign.Center)
              .onClick((): void => {
                this.onAction({ type: 'open_file', card, attachment: att });
              })
            }
          }, (att: CrossDeviceCardAttachment, idx: number): string => `${card.cardId}-att-${idx}-${att.name}`)
        }
        .width('100%').alignItems(HorizontalAlign.Start)
      }

      if (readResultCardPayload(card).detailText.length > readResultCardPayload(card).summary.length
        || readResultCardPayload(card).detailText.length > 90) {
        Row({ space: 4 }) {
          Text(this.resultExpanded ? '收起全文' : '展开全文')
            .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(this.accentColorStore)
          Icon({ name: 'chevron_down', iconSize: 12, color: this.accentColorStore })
            .rotate({ angle: this.resultExpanded ? 180 : 0 })
        }
        .constraintSize({ minHeight: 30 })
        .padding({ top: 2, bottom: 2, right: 10 })
        .alignItems(VerticalAlign.Center)
        .onClick((): void => { this.resultExpanded = !this.resultExpanded; })
      }
    }
    .width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  private FileCardBody(card: UIMessagePartCrossDeviceCard): void {
    Column({ space: 10 }) {
      this.CardHeader('文件传输', this.fileHeaderTitle(card), card)
      Row({ space: 10 }) {
        Row() {
          Icon({ name: 'ph_files', iconSize: 18, color: this.accentColorStore })
        }
        .width(38).height(38).borderRadius(10).backgroundColor(accentSoftBg(this.accentColorStore))
        .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)

        Column({ space: 2 }) {
          Text(readFileCardPayload(card).name)
            .fontSize(13.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
            .lineHeight(lineHeightForSize(13.5))
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          Text(this.fileMetaLine(card))
            .fontSize(11.5).fontFamily(FONT_SANS).fontColor(INK3)
            .lineHeight(lineHeightForSize(11.5))
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        }
        .layoutWeight(1).alignItems(HorizontalAlign.Start)
      }
      .width('100%').padding(10)
      .borderRadius(12).backgroundColor(SURFACE2).border({ width: 0.5, color: LINE })
      .alignItems(VerticalAlign.Center)

      Row({ space: 8 }) {
        Text(this.isBusy() ? '处理中…' : '打开')
          .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
          .lineHeight(lineHeightForSize(12.5))
          .padding({ left: 14, right: 14, top: 7, bottom: 7 })
          .constraintSize({ minHeight: 34 })
          .borderRadius(999).backgroundColor(SURFACE2).border({ width: 0.75, color: LINE })
          .opacity(this.isBusy() ? 0.65 : 1)
          .onClick((): void => {
            if (!this.isBusy()) this.onAction({ type: 'open_file', card });
          })
        Text(this.isBusy() ? '准备中…' : '交给 Agent 处理')
          .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(ACCENT_INK)
          .lineHeight(lineHeightForSize(12.5))
          .padding({ left: 14, right: 14, top: 7, bottom: 7 })
          .constraintSize({ minHeight: 34 })
          .borderRadius(999).backgroundColor(this.accentColorStore)
          .opacity(this.isBusy() ? 0.65 : 1)
          .onClick((): void => {
            if (!this.isBusy()) this.onAction({ type: 'send_file_to_agent', card });
          })
      }
      .width('100%')
    }
    .width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  private ApprovalCardBody(card: UIMessagePartCrossDeviceCard): void {
    Column({ space: 10 }) {
      this.CardHeader(card.sourceDeviceName || '远端设备', card.title || '需要你确认', card)
      if (readApprovalCardPayload(card).actionSummary.length > 0) {
        Text(readApprovalCardPayload(card).actionSummary)
          .fontSize(13.5).fontFamily(FONT_SANS).fontColor(INK)
          .lineHeight(20)
          .width('100%')
      }

      if (card.status === 'pending') {
        if (readApprovalCardPayload(card).kind === 'ask_user') {
          if (readApprovalCardPayload(card).options.length > 0) {
            Flex({ wrap: FlexWrap.Wrap }) {
              ForEach(readApprovalCardPayload(card).options, (opt: string): void => {
                Text(opt)
                  .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(this.accentColorStore)
                  .lineHeight(lineHeightForSize(12.5))
                  .padding({ left: 13, right: 13, top: 7, bottom: 7 })
                  .margin({ right: 8, bottom: 6 })
                  .borderRadius(999).backgroundColor(SURFACE2).border({ width: 0.75, color: LINE })
                  .onClick((): void => {
                    if (!this.isBusy()) this.onAction({ type: 'answer_request', card, answerText: opt });
                  })
              }, (opt: string): string => `${card.cardId}-opt-${opt}`)
            }
            .width('100%')
          } else {
            Row({ space: 8 }) {
              TextInput({ text: this.answerDraft, placeholder: '输入简短回复…' })
                .fontSize(13).fontColor(INK).placeholderColor(INK3)
                .backgroundColor(SURFACE2)
                .border({ width: 0.75, color: LINE })
                .borderRadius(999)
                .padding({ left: 12, right: 12 })
                .height(36).layoutWeight(1)
                .onChange((val: string): void => { this.answerDraft = val; })
              Text(this.isBusy() ? '发送中…' : '回复')
                .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(ACCENT_INK)
                .lineHeight(lineHeightForSize(12.5))
                .padding({ left: 14, right: 14, top: 7, bottom: 7 })
                .constraintSize({ minHeight: 34 })
                .borderRadius(999).backgroundColor(this.accentColorStore)
                .opacity(!this.isBusy() && this.answerDraft.trim().length > 0 ? 1 : 0.5)
                .onClick((): void => {
                  const ans: string = this.answerDraft.trim();
                  if (!this.isBusy() && ans.length > 0) {
                    this.answerDraft = '';
                    this.onAction({ type: 'answer_request', card, answerText: ans });
                  }
                })
            }
            .width('100%').alignItems(VerticalAlign.Center)
          }
        } else {
          // D6 拍板：L2 及 requiresLocalApproval=true 的 Mac 本机 L3 均可在前台通过生物识别直接远程批准
          Row({ space: 8 }) {
            Text(this.isBusy() ? '处理中…' : (readApprovalCardPayload(card).riskLevel.toUpperCase() === 'L2'
              || readApprovalCardPayload(card).riskLevel.toUpperCase() === 'L3'
              || readApprovalCardPayload(card).requiresLocalApproval
              || readApprovalCardPayload(card).highRisk ? '验证并批准' : '批准'))
              .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(ACCENT_INK)
              .lineHeight(lineHeightForSize(12.5))
              .padding({ left: 16, right: 16, top: 7, bottom: 7 })
              .constraintSize({ minHeight: 34 })
              .borderRadius(999).backgroundColor(this.accentColorStore)
              .opacity(this.isBusy() ? 0.65 : 1)
              .onClick((): void => {
                if (!this.isBusy()) this.onAction({ type: 'approve_request', card });
              })
            Text('拒绝')
              .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(ERROR)
              .lineHeight(lineHeightForSize(12.5))
              .padding({ left: 14, right: 14, top: 7, bottom: 7 })
              .constraintSize({ minHeight: 34 })
              .borderRadius(999).backgroundColor(SURFACE2).border({ width: 0.75, color: LINE })
              .opacity(this.isBusy() ? 0.65 : 1)
              .onClick((): void => {
                if (!this.isBusy()) this.onAction({ type: 'deny_request', card });
              })
          }
          .width('100%')
        }
      }
    }
    .width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  private HandoffCardBody(card: UIMessagePartCrossDeviceCard): void {
    Column({ space: 8 }) {
      this.CardHeader('对话接力', card.title || '跨设备接力', card)
      if (readHandoffCardPayload(card).direction === 'out') {
        Text(`已交给 ${readHandoffCardPayload(card).targetDeviceName || '其他设备'} · 共 ${readHandoffCardPayload(card).messageCount} 条上下文`)
          .fontSize(12).fontFamily(FONT_SANS_MEDIUM).fontColor(INK2)
          .lineHeight(lineHeightForSize(12))
          .width('100%')
      } else {
        Text(`来自 ${card.sourceDeviceName || '其他设备'} · 共 ${readHandoffCardPayload(card).messageCount} 条上下文`)
          .fontSize(12).fontFamily(FONT_SANS).fontColor(INK3)
          .lineHeight(lineHeightForSize(12))
          .width('100%')
      }
      if (readHandoffCardPayload(card).summary.length > 0) {
        Text(readHandoffCardPayload(card).summary)
          .fontSize(13.5).fontFamily(FONT_SANS).fontColor(INK)
          .lineHeight(20)
          .maxLines(4).textOverflow({ overflow: TextOverflow.Ellipsis })
          .width('100%')
      }
      if (readHandoffCardPayload(card).direction === 'in' && card.status === 'pending') {
        Row({ space: 8 }) {
          Text(this.isBusy() ? '准备中…' : '继续')
            .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(ACCENT_INK)
            .lineHeight(lineHeightForSize(12.5))
            .padding({ left: 16, right: 16, top: 7, bottom: 7 })
            .constraintSize({ minHeight: 34 })
            .borderRadius(999).backgroundColor(this.accentColorStore)
            .opacity(this.isBusy() ? 0.65 : 1)
            .onClick((): void => {
              if (!this.isBusy()) this.onAction({ type: 'continue_handoff', card });
            })
          Text('忽略')
            .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK2)
            .lineHeight(lineHeightForSize(12.5))
            .padding({ left: 14, right: 14, top: 7, bottom: 7 })
            .constraintSize({ minHeight: 34 })
            .borderRadius(999).backgroundColor(SURFACE2).border({ width: 0.75, color: LINE })
            .opacity(this.isBusy() ? 0.65 : 1)
            .onClick((): void => {
              if (!this.isBusy()) this.onAction({ type: 'dismiss_handoff', card });
            })
        }
        .width('100%').margin({ top: 2 })
      }
    }
    .width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  private OrchestrationCardBody(card: UIMessagePartCrossDeviceCard): void {
    Column({ space: 10 }) {
      this.CardHeader(
        `跨设备编排 · 共 ${readOrchestrationCardPayload(card).steps.length} 步`,
        card.title || '跨设备多步任务',
        card,
      )
      Column({ space: 8 }) {
        ForEach(readOrchestrationCardPayload(card).steps, (step: OrchestrationStep, idx: number): void => {
          Row({ space: 10 }) {
            Row() {
              Text(`${idx + 1}`)
                .fontSize(11).fontFamily(FONT_SANS_SEMIBOLD)
                .fontColor(stepStatusFg(step.status))
            }
            .width(22).height(22).borderRadius(11)
            .backgroundColor(stepStatusBg(step.status))
            .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)

            Column({ space: 2 }) {
              Row({ space: 6 }) {
                Text(step.title)
                  .fontSize(13).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
                  .lineHeight(lineHeightForSize(13))
                  .layoutWeight(1)
                  .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                Text(step.targetDeviceName || '远端设备')
                  .fontSize(11).fontFamily(FONT_SANS_MEDIUM).fontColor(INK3)
                  .padding({ left: 6, right: 6, top: 2, bottom: 2 })
                  .borderRadius(6).backgroundColor(SURFACE)
                  .border({ width: 0.5, color: LINE })
                  .maxLines(1)
              }
              .width('100%').alignItems(VerticalAlign.Center)

              if (step.outputSummary !== null && step.outputSummary.length > 0) {
                Text(step.outputSummary)
                  .fontSize(12).fontFamily(FONT_SANS).fontColor(INK2)
                  .lineHeight(17)
                  .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
                  .width('100%')
              }
            }
            .layoutWeight(1).alignItems(HorizontalAlign.Start)

            Text(stepStatusLabel(step.status))
              .fontSize(11).fontFamily(FONT_SANS_MEDIUM)
              .fontColor(stepStatusFg(step.status))
              .padding({ left: 7, right: 7, top: 2.5, bottom: 2.5 })
              .borderRadius(999).backgroundColor(stepStatusBg(step.status))
              .maxLines(1)
          }
          .width('100%')
          .padding({ left: 10, right: 10, top: 8, bottom: 8 })
          .borderRadius(12).backgroundColor(SURFACE2).border({ width: 0.5, color: LINE })
          .alignItems(VerticalAlign.Top)
        }, (step: OrchestrationStep, idx: number): string => `${card.cardId}-${step.stepId}-${idx}-${step.status}-${step.outputSummary ?? ''}`)
      }
      .width('100%')

      if (readOrchestrationCardPayload(card).finalResult !== null) {
        Column({ space: 8 }) {
          if ((readOrchestrationCardPayload(card).finalResult?.summary ?? '').length > 0) {
            Text(readOrchestrationCardPayload(card).finalResult?.summary ?? '')
              .fontSize(13.5).fontFamily(FONT_SANS).fontColor(INK)
              .lineHeight(20)
              .width('100%')
          }
          if ((readOrchestrationCardPayload(card).finalResult?.attachments.length ?? 0) > 0) {
            ForEach(readOrchestrationCardPayload(card).finalResult?.attachments ?? [], (att: CrossDeviceCardAttachment, idx: number): void => {
              Row({ space: 8 }) {
                Icon({ name: 'ph_files', iconSize: 15, color: this.accentColorStore })
                Text(att.name)
                  .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
                  .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                Icon({ name: 'chevron_right', iconSize: 14, color: INK4 })
              }
              .width('100%').padding({ left: 10, right: 10, top: 8, bottom: 8 })
              .borderRadius(10).backgroundColor(SURFACE2).border({ width: 0.5, color: LINE })
              .alignItems(VerticalAlign.Center)
              .onClick((): void => {
                this.onAction({ type: 'open_file', card, attachment: att });
              })
            }, (att: CrossDeviceCardAttachment, idx: number): string => `${card.cardId}-final-att-${idx}-${att.name}`)
          }
        }
        .width('100%').alignItems(HorizontalAlign.Start)
      }
    }
    .width('100%').alignItems(HorizontalAlign.Start)
  }

  private isCompactHandoffSourceCard(card: UIMessagePartCrossDeviceCard): boolean {
    if (card.kind !== 'handoff' || card.status !== 'done') return false;
    return readHandoffCardPayload(card).direction === 'in';
  }

  private compactHandoffHeadline(card: UIMessagePartCrossDeviceCard): string {
    const dev: string = (card.sourceDeviceName || '其他设备').trim() || '其他设备';
    const hp = readHandoffCardPayload(card);
    const topic: string = (hp.title || card.title || '').trim();
    if (topic.length > 0 && topic !== '跨设备接力' && topic !== '跨端接续对话') {
      return `来自 ${dev} · ${topic}`;
    }
    return `来自 ${dev}`;
  }

  private compactHandoffSummaryText(card: UIMessagePartCrossDeviceCard): string {
    const hp = readHandoffCardPayload(card);
    const whatRaw = hp.continuity !== undefined ? hp.continuity['whatJustHappened'] : undefined;
    if (typeof whatRaw === 'string' && whatRaw.trim().length > 0) return whatRaw.trim();
    return hp.summary.trim();
  }

  private compactHandoffOpenLoops(card: UIMessagePartCrossDeviceCard): string[] {
    const hp = readHandoffCardPayload(card);
    const out: string[] = [];
    if (hp.pendingTask.trim().length > 0) out.push(hp.pendingTask.trim());
    const rawLoops = hp.continuity !== undefined ? hp.continuity['openLoops'] : undefined;
    if (Array.isArray(rawLoops)) {
      for (let i: number = 0; i < rawLoops.length; i++) {
        const entry = rawLoops[i];
        if (typeof entry === 'string' && entry.trim().length > 0 && out.indexOf(entry.trim()) < 0) {
          out.push(entry.trim());
        }
      }
    }
    return out;
  }

  private canReturnHandoffResult(card: UIMessagePartCrossDeviceCard): boolean {
    const hp = readHandoffCardPayload(card);
    return card.sourceDeviceId.trim().length > 0 && hp.sourceConversationId.trim().length > 0;
  }

  @Builder
  private CompactHandoffSourceStrip(card: UIMessagePartCrossDeviceCard): void {
    Column({ space: 0 }) {
      Row({ space: 8 }) {
        Icon({ name: 'share', iconSize: 13, color: INK3 })
        Text(this.compactHandoffHeadline(card))
          .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK2)
          .lineHeight(lineHeightForSize(12.5))
          .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        Icon({ name: 'chevron_down', iconSize: 12, color: INK3 })
          .rotate({ angle: this.handoffExpanded ? 180 : 0 })
      }
      .width('100%')
      .constraintSize({ minHeight: 34 })
      .padding({ left: 12, right: 12, top: 6, bottom: 6 })
      .alignItems(VerticalAlign.Center)
      .onClick((): void => {
        this.getUIContext().animateTo({ duration: 190, curve: Curve.EaseInOut }, (): void => {
          this.handoffExpanded = !this.handoffExpanded;
        });
      })

      if (this.handoffExpanded) {
        Column({ space: 8 }) {
          if (this.compactHandoffSummaryText(card).length > 0) {
            Text(this.compactHandoffSummaryText(card))
              .fontSize(12.5).fontFamily(FONT_SANS).fontColor(INK2)
              .lineHeight(18)
              .maxLines(5).textOverflow({ overflow: TextOverflow.Ellipsis })
              .width('100%')
          }

          if (readHandoffCardPayload(card).localAttachments.length > 0) {
            Column({ space: 6 }) {
              ForEach(readHandoffCardPayload(card).localAttachments, (att: CrossDeviceCardAttachment, idx: number): void => {
                if (att.mimeType.startsWith('image/') && (att.url !== undefined || att.localPath !== undefined)) {
                  Column() {
                    MediaImage({
                      url: att.url ?? `file://${att.localPath ?? ''}`,
                      frameWidth: '100%',
                      frameHeight: 140,
                      fit: ImageFit.Contain,
                      radius: 8,
                      onOpen: (url: string): void => {
                        this.onAction({ type: 'preview_image', card, imageUrl: url });
                      },
                    })
                  }
                  .width('100%')
                  .borderRadius(8).backgroundColor(SURFACE).border({ width: 0.5, color: LINE })
                  .clip(true)
                } else {
                  Row({ space: 8 }) {
                    Icon({ name: 'ph_files', iconSize: 14, color: this.accentColorStore })
                    Text(att.name)
                      .fontSize(12).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
                      .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                    Icon({ name: 'chevron_right', iconSize: 13, color: INK4 })
                  }
                  .width('100%').padding({ left: 10, right: 10, top: 7, bottom: 7 })
                  .borderRadius(8).backgroundColor(SURFACE).border({ width: 0.5, color: LINE })
                  .alignItems(VerticalAlign.Center)
                  .onClick((): void => {
                    this.onAction({ type: 'open_file', card, attachment: att });
                  })
                }
              }, (att: CrossDeviceCardAttachment, idx: number): string => `${card.cardId}-ho-att-${idx}-${att.name}`)
            }
            .width('100%').alignItems(HorizontalAlign.Start)
          }

          if (this.compactHandoffOpenLoops(card).length > 0) {
            Column({ space: 3 }) {
              Text('待继续事项')
                .fontSize(11.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK3)
                .width('100%')
              ForEach(this.compactHandoffOpenLoops(card), (loop: string, idx: number): void => {
                Text(`· ${loop}`)
                  .fontSize(12).fontFamily(FONT_SANS).fontColor(INK2)
                  .lineHeight(17)
                  .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
                  .width('100%')
              }, (loop: string, idx: number): string => `${card.cardId}-loop-${idx}-${loop.length}`)
            }
            .width('100%').alignItems(HorizontalAlign.Start)
          }

          if (this.canReturnHandoffResult(card)) {
            Row() {
              Text(this.isBusy() ? '带回中…' : `把结果带回 ${card.sourceDeviceName || '原设备'}`)
                .fontSize(12).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
                .lineHeight(lineHeightForSize(12))
                .padding({ left: 12, right: 12, top: 6, bottom: 6 })
                .borderRadius(999)
                .backgroundColor(SURFACE)
                .border({ width: 0.75, color: LINE })
                .opacity(this.isBusy() ? 0.65 : 1)
                .onClick((): void => {
                  if (!this.isBusy()) this.onAction({ type: 'return_handoff_result', card });
                })
            }
            .width('100%').padding({ top: 2 })
          }
        }
        .width('100%')
        .padding({ left: 12, right: 12, bottom: 10, top: 2 })
        .alignItems(HorizontalAlign.Start)
      }
    }
    .width('100%')
    .borderRadius(12)
    .backgroundColor(SURFACE2)
    .border({ width: 0.5, color: LINE })
  }

  build(): void {
    if (this.card !== null) {
      Column() {
        ForEach([this.themeEpoch], (_epoch: number): void => {
          if (this.card !== null && this.isCompactHandoffSourceCard(this.card)) {
            this.CompactHandoffSourceStrip(this.card)
          } else {
            Column() {
              if (this.card !== null) {
                if (this.card.kind === 'screen') {
                  this.ScreenCardBody(this.card)
                } else if (this.card.kind === 'result') {
                  this.ResultCardBody(this.card)
                } else if (this.card.kind === 'file') {
                  this.FileCardBody(this.card)
                } else if (this.card.kind === 'approval') {
                  this.ApprovalCardBody(this.card)
                } else if (this.card.kind === 'orchestration') {
                  this.OrchestrationCardBody(this.card)
                } else {
                  this.HandoffCardBody(this.card)
                }
              }
            }
            .width('100%')
            .padding({ left: 14, right: 14, top: 13, bottom: 13 })
            .borderRadius(16)
            .backgroundColor(SURFACE)
            .border({ width: 0.75, color: this.card !== null ? this.cardBorderColor(this.card) : LINE })
          }
        }, (epoch: number): string => `xdev-card-theme-${epoch}`)
      }
      .width('100%')
      .margin({ top: 4, bottom: 6 })
    }
  }
}

// One stable card while the visual result grows; only prompt actions reach the host.
import type { GenerativeWidget, GenerativeWidgetAction } from '@amber/chat-domain';
import { widgetActionPrompt } from '@amber/chat-domain';
import { INK, INK3, LINE, META, LABEL, BODY, SURFACE, SURFACE2, ACCENT, accentSoftBg } from '../design/tokens.ets';
import { FONT_SANS } from '../design/fonts.ets';
import { VisualArtifactPreview } from './VisualArtifactPreview.ets';
import { DotLoading } from './ui/DotLoading.ets';

@Component
export struct GenerativeWidgetCard {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accent: string = ACCENT;
  @Prop widget: GenerativeWidget;
  @Prop revealKey: string = '';
  @Prop revealEligible: boolean = false;
  onAction: (prompt: string) => void = (_prompt: string): void => {};
  onContentGrow: () => void = (): void => {};
  @State deckModalOpen: boolean = false;
  @State deckPageIndex: number = 0;

  private deckSlides(): string[] {
    return this.widget.slides ?? [];
  }

  private hasOfflineDeckPaging(): boolean {
    return this.widget.complete && this.widget.isDeck === true && this.deckSlides().length > 0;
  }

  private inlineHtml(): string {
    if (!this.widget.complete && this.widget.isDeck === true) {
      return this.widget.coverHtml ?? this.widget.html;
    }
    if (this.hasOfflineDeckPaging()) {
      const cover: string = this.widget.coverHtml ?? '';
      return cover.length > 0 ? cover : this.deckSlides()[0];
    }
    return this.widget.html;
  }

  private currentSlideHtml(): string {
    const slides: string[] = this.deckSlides();
    if (slides.length === 0) return this.widget.html;
    const safeIdx: number = Math.min(Math.max(0, this.deckPageIndex), slides.length - 1);
    return slides[safeIdx];
  }

  private goToSlide(nextIndex: number): void {
    const total: number = this.deckSlides().length;
    if (total <= 0) return;
    this.deckPageIndex = Math.min(Math.max(0, nextIndex), total - 1);
  }

  @Builder
  private DeckPagerCover(): void {
    Column() {
      Row() {
        Text(this.widget.title)
          .fontSize(BODY).fontWeight(FontWeight.Medium).fontFamily(FONT_SANS).fontColor(INK)
          .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        Text(`${Math.min(this.deckPageIndex + 1, Math.max(1, this.deckSlides().length))} / ${Math.max(1, this.deckSlides().length)}`)
          .fontSize(META).fontColor(INK3).margin({ left: 10, right: 12 })
        Text('关闭')
          .fontSize(BODY).fontColor(this.accent)
          .constraintSize({ minHeight: 44, minWidth: 44 })
          .textAlign(TextAlign.Center)
          .padding({ left: 12, right: 8 })
          .onClick((): void => { this.deckModalOpen = false; })
          .accessibilityText('关闭演示文稿')
      }
      .width('100%')
      .padding({ left: 16, right: 12, top: 12, bottom: 8 })
      .border({ width: { bottom: 0.5 }, color: LINE })
      .alignItems(VerticalAlign.Center)

      Column() {
        VisualArtifactPreview({
          html: this.currentSlideHtml(),
          renderer: 'html',
          scene: null,
          complete: true,
          revealKey: '',
          revealEligible: false,
          onContentGrow: (): void => {},
        })
      }
      .width('100%')
      .layoutWeight(1)
      .padding({ left: 12, right: 12, top: 12, bottom: 12 })

      Row({ space: 12 }) {
        Text('上一页')
          .fontSize(META).fontColor(this.deckPageIndex > 0 ? this.accent : INK3)
          .layoutWeight(1)
          .height(44)
          .textAlign(TextAlign.Center)
          .backgroundColor(SURFACE2)
          .borderRadius(12)
          .onClick((): void => { this.goToSlide(this.deckPageIndex - 1); })
          .accessibilityText('上一页幻灯片')
        Text('下一页')
          .fontSize(META).fontColor(this.deckPageIndex + 1 < this.deckSlides().length ? this.accent : INK3)
          .layoutWeight(1)
          .height(44)
          .textAlign(TextAlign.Center)
          .backgroundColor(SURFACE2)
          .borderRadius(12)
          .onClick((): void => { this.goToSlide(this.deckPageIndex + 1); })
          .accessibilityText('下一页幻灯片')
      }
      .width('100%')
      .padding({ left: 16, right: 16, top: 8, bottom: 20 })
      .border({ width: { top: 0.5 }, color: LINE })
    }
    .width('100%')
    .height('100%')
    .backgroundColor(SURFACE)
  }

  build(): void {
    Column({ space: 6 }) {
      Row() {
        Text(this.widget.title).fontSize(META).fontFamily(FONT_SANS).fontColor(INK)
          .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        if (!this.widget.complete) {
          DotLoading({ color: this.accent, dotSize: 3 })
            .width(28).height(14).margin({ left: 8 })
          Text('生成中').fontSize(LABEL).fontColor(INK3).margin({ left: 6 })
        } else if (this.hasOfflineDeckPaging()) {
          Text(`共 ${this.deckSlides().length} 页`)
            .fontSize(LABEL).fontColor(INK3).margin({ left: 8 })
        }
      }
      .width('100%').padding({ left: 12, right: 12, top: 10 })
      if (this.inlineHtml().length > 0 || this.widget.renderer === 'threejs') {
        VisualArtifactPreview({ html: this.inlineHtml(), renderer: this.widget.renderer,
          scene: this.widget.scene ?? null, complete: this.widget.complete,
          revealKey: this.revealKey, revealEligible: this.revealEligible,
          onContentGrow: (): void => { this.onContentGrow(); } })
      } else {
        Row({ space: 8 }) {
          DotLoading({ color: this.accent, dotSize: 4 }).width(32).height(16)
          Text(this.widget.notice.length > 0 ? this.widget.notice : '正在生成预览…')
            .fontSize(META).fontColor(INK3)
        }
        .width('100%')
        .padding({ left: 12, right: 12, top: 14, bottom: 14 })
        .backgroundColor(SURFACE2)
      }
      if (this.hasOfflineDeckPaging()) {
        Row() {
          Text('展开离线翻页')
            .fontSize(META).fontFamily(FONT_SANS).fontColor(this.accent)
            .constraintSize({ minHeight: 44 })
            .padding({ left: 14, right: 14 })
            .borderRadius(22)
            .backgroundColor(accentSoftBg(this.accent))
            .textAlign(TextAlign.Center)
            .onClick((): void => {
              this.deckPageIndex = 0;
              this.deckModalOpen = true;
            })
            .accessibilityText('展开离线幻灯片翻页预览')
        }
        .width('100%')
        .padding({ left: 12, right: 12, bottom: 4 })
      }
      if (this.widget.notice.length > 0 && (this.inlineHtml().length > 0 || this.widget.renderer === 'threejs')) {
        Text(this.widget.notice)
          .fontSize(LABEL).fontColor(INK3).width('100%')
          .padding({ left: 12, right: 12, bottom: 6 })
      }
      if (this.widget.complete && this.widget.actions.length > 0) {
        Flex({ wrap: FlexWrap.Wrap }) {
          ForEach(this.widget.actions, (action: GenerativeWidgetAction, index: number): void => {
            Text(action.label).fontSize(META).fontFamily(FONT_SANS).fontColor(this.accent)
              .constraintSize({ minHeight: 44, minWidth: 44 })
              .padding({ left: 12, right: 12 })
              .borderRadius(22).backgroundColor(accentSoftBg(this.accent))
              .margin({ right: 6, bottom: 6 })
              .onClick((): void => { this.onAction(widgetActionPrompt(this.widget.title, action.instruction)); })
              .accessibilityText(`${action.label}，填入输入框`)
          }, (action: GenerativeWidgetAction, index: number): string => `${action.id}-${index}`)
        }
        .width('100%').padding({ left: 12, right: 12, bottom: 4 })
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%').backgroundColor(SURFACE).borderRadius(16)
    .border({ width: 1, color: this.widget.complete ? LINE : this.accent })
    .clip(true).margin({ bottom: 8 })
    .bindContentCover(this.deckModalOpen, this.DeckPagerCover(), {
      onWillDismiss: (): void => { this.deckModalOpen = false; },
    })
  }
}


import {
  ACCENT, BG, INK, INK2, INK3, LINE, SURFACE, SURFACE2, USER_BG, USER_INK,
  META, ERROR, SUCCESS_BG, SUCCESS_FG, TEXT_STYLES, OVERLAY, MOTION_OVERLAY, lineHeightForSize
} from '../../design/tokens.ets';

import { FONT_MONO } from '../../design/fonts.ets';
import { Icon } from '../ui/Icon.ets';

import { ProviderLoginSession } from '../../platform_impl/provider/ProviderLoginSession.ets';

@Component
export struct ProviderLoginOverlays {
  @ObjectLink login: ProviderLoginSession;
  @StorageProp('reduceMotion') reduceMotion: boolean = false;
  @StorageProp('appBackgrounded') appBackgrounded: boolean = false;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;

  private loginOverlayDuration(): number {
    return MOTION_OVERLAY;
  }

  private loginOverlayScale(): number {
    return 0.96;
  }

  @Builder
  GrokLoginOverlay(): void {
    Column() {
      Column() {
        Text('登录 xAI(Grok)')
          .fontSize(17).fontWeight(600).fontColor(INK).margin({ bottom: 12 })
        Text('已在浏览器打开授权页。登录完成后页面会跳转到一个打不开的本地地址,请把地址栏里的完整链接复制回来粘贴到下面:')
          .fontSize(TEXT_STYLES.secondary.size)
          .lineHeight(TEXT_STYLES.secondary.lineHeight)
          .fontColor(INK3).margin({ bottom: 12 })
        TextArea({ text: this.login.grokPasteUrl, placeholder: 'http://127.0.0.1:8787/callback?code=…' })
          .fontSize(TEXT_STYLES.meta.size).fontFamily(FONT_MONO).fontColor(INK)
          .backgroundColor(SURFACE2).borderRadius(8)
          .padding({ left: 12, right: 12, top: 10, bottom: 10 })
          .height(72)
          .onChange((v: string): void => { this.login.grokPasteUrl = v; })
        if (this.login.grokStatus.length > 0) {
          Text(this.login.grokStatus)
            .fontSize(META).fontColor(ERROR).width('100%').margin({ top: 8 })
        }
        Row() {
          Text('取消')
            .fontSize(14).fontColor(INK3)
            .layoutWeight(1).textAlign(TextAlign.Center)
            .padding({ top: 8, bottom: 8 })
            .onClick((): void => { this.login.cancelGrokLogin(); })
          Text(this.login.grokBusy ? '交换中…' : '完成登录')
            .fontSize(14).fontColor(this.login.grokBusy ? INK3 : this.accentColorStore)
            .layoutWeight(1).textAlign(TextAlign.Center)
            .padding({ top: 8, bottom: 8 })
            .onClick((): void => { this.login.confirmGrokLogin(); })
        }
        .width('100%').margin({ top: 12 })
      }
      .width('80%').padding(22).backgroundColor(SURFACE).borderRadius(16)
      .alignItems(HorizontalAlign.Start)
      .shadow({ radius: 24, color: OVERLAY, offsetY: 8 })
      .transition(TransitionEffect.scale({ x: this.loginOverlayScale(), y: this.loginOverlayScale() })
        .animation({ duration: this.loginOverlayDuration(), curve: Curve.EaseOut }))
    }
    .width('100%').height('100%').backgroundColor(OVERLAY)
    .justifyContent(FlexAlign.Center)
    .transition(TransitionEffect.OPACITY.animation({ duration: this.loginOverlayDuration(), curve: Curve.EaseOut }))
  }

  @Builder
  CodexLoginOverlay(): void {
    Column() {
      Column() {
        Text('登录 ChatGPT')
          .fontSize(17).fontWeight(600).fontColor(INK).margin({ bottom: 12 })
        Text('在浏览器中打开登录页,输入以下设备码完成授权:')
          .fontSize(TEXT_STYLES.secondary.size)
          .lineHeight(TEXT_STYLES.secondary.lineHeight)
          .fontColor(INK3).margin({ bottom: 12 })
        Text(this.login.codexUserCode)
          .fontSize(26).fontWeight(FontWeight.Bold).fontFamily(FONT_MONO)
          .fontColor(INK).letterSpacing(2)
          .margin({ bottom: 18 })
        Row() {
          Text('复制设备码')
            .fontSize(14).fontColor(this.accentColorStore)
            .layoutWeight(1).textAlign(TextAlign.Center)
            .padding({ top: 8, bottom: 8 })
            .onClick((): void => { this.login.copyCodexUserCode(); })
          Text('打开登录页')
            .fontSize(14).fontColor(this.accentColorStore)
            .layoutWeight(1).textAlign(TextAlign.Center)
            .padding({ top: 8, bottom: 8 })
            .onClick((): void => { this.login.openCodexVerification(); })
        }
        .width('100%')
        Row() {
          Text('取消登录')
            .fontSize(14).fontColor(INK3)
            .layoutWeight(1).textAlign(TextAlign.Center)
            .padding({ top: 8, bottom: 8 })
            .onClick((): void => { this.login.cancelCodexLogin(); })
        }
        .width('100%').margin({ top: 8 })
      }
      .width('80%').padding(22).backgroundColor(SURFACE).borderRadius(16)
      .alignItems(HorizontalAlign.Start)
      .shadow({ radius: 24, color: OVERLAY, offsetY: 8 })
      .transition(TransitionEffect.scale({ x: this.loginOverlayScale(), y: this.loginOverlayScale() })
        .animation({ duration: this.loginOverlayDuration(), curve: Curve.EaseOut }))
    }
    .width('100%').height('100%').backgroundColor(OVERLAY)
    .justifyContent(FlexAlign.Center)
    .transition(TransitionEffect.OPACITY.animation({ duration: this.loginOverlayDuration(), curve: Curve.EaseOut }))
  }

  @Builder
  SiwcFirstPlanConfirmOverlay(): void {
    Column() {
      Column() {
        Row({ space: 6 }) {
          Column().width(6).height(6).borderRadius(3).backgroundColor(SUCCESS_FG)
          Text('Using ChatGPT plan')
            .fontSize(11.5).fontWeight(FontWeight.Medium)
            .lineHeight(lineHeightForSize(11.5))
            .fontColor(SUCCESS_FG)
            .maxLines(1)
        }
        .padding({ left: 9, right: 9, top: 4, bottom: 4 })
        .backgroundColor(SUCCESS_BG)
        .borderRadius(8)
        .border({ width: 0.75, color: SUCCESS_FG })
        .margin({ bottom: 12 })
        .alignItems(VerticalAlign.Center)

        Text("You're using your ChatGPT plan")
          .fontSize(18).fontWeight(600)
          .lineHeight(lineHeightForSize(18))
          .fontColor(INK).margin({ bottom: 10 })
        Text('Amber will send requests for this OpenAI provider through your signed-in ChatGPT plan quota. You can review or manage your usage anytime in ChatGPT settings.')
          .fontSize(TEXT_STYLES.secondary.size)
          .lineHeight(TEXT_STYLES.secondary.lineHeight)
          .fontColor(INK2).margin({ bottom: 18 })

        Row({ space: 10 }) {
          Row({ space: 5 }) {
            Icon({ name: 'link', iconSize: 13, color: INK })
            Text('Manage usage')
              .fontSize(13.5).fontWeight(FontWeight.Medium)
              .lineHeight(lineHeightForSize(13.5))
              .fontColor(INK)
              .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          }
          .layoutWeight(1).constraintSize({ minHeight: 44 })
          .padding({ left: 10, right: 10 })
          .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)
          .backgroundColor(BG).borderRadius(10)
          .border({ width: 0.75, color: LINE })
          .onClick((): void => { this.login.openSiwcUsage(); })

          Row() {
            Text('Got it')
              .fontSize(13.5).fontWeight(FontWeight.Medium)
              .lineHeight(lineHeightForSize(13.5))
              .fontColor(USER_INK)
              .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          }
          .layoutWeight(1).constraintSize({ minHeight: 44 })
          .padding({ left: 10, right: 10 })
          .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)
          .backgroundColor(USER_BG).borderRadius(10)
          .onClick((): void => { this.login.dismissSiwcConfirm(); })
        }
        .width('100%')
      }
      .width('84%').constraintSize({ maxWidth: 400 })
      .padding(22).backgroundColor(SURFACE).borderRadius(16)
      .border({ width: 0.75, color: LINE })
      .alignItems(HorizontalAlign.Start)
      .shadow({ radius: 24, color: OVERLAY, offsetY: 8 })
      .onClick((): void => {})
      .transition(TransitionEffect.scale({ x: this.loginOverlayScale(), y: this.loginOverlayScale() })
        .animation({ duration: this.loginOverlayDuration(), curve: Curve.EaseOut }))
    }
    .width('100%').height('100%').backgroundColor(OVERLAY)
    .justifyContent(FlexAlign.Center)
    .onClick((): void => {})
    .transition(TransitionEffect.OPACITY.animation({ duration: this.loginOverlayDuration(), curve: Curve.EaseOut }))
  }

  build(): void {
    Stack() {
      if (this.login.codexLoginOpen) this.CodexLoginOverlay()
      if (this.login.grokLoginOpen) this.GrokLoginOverlay()
      if (this.login.siwcConfirmOpen) this.SiwcFirstPlanConfirmOverlay()
    }.width('100%').height('100%').hitTestBehavior(HitTestMode.Transparent)
  }
}

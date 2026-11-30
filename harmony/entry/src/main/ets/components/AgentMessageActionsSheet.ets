// Agent 回答长按操作；支持快捷表情反应、引用回复、选择文字、复制与重新生成。
import { ACCENT, accentSoftBg, BODY, INK, INK2, LINE, SURFACE, SURFACE2 } from '../design/tokens.ets';
import { Icon } from './ui/Icon.ets';

@Component
export struct AgentMessageActionsSheet {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @Prop canQuote: boolean = true;
  @Prop canReact: boolean = true;
  @Prop isSpeaking: boolean = false;
  @Prop reactionChoices: string[] = ['👍', '🫶', '🎉', '❤️'];
  @Prop userReactionEmoji: string = '';
  onQuote: () => void = (): void => {};
  onReact: (emoji: string | null) => void = (_e: string | null): void => {};
  onSpeak: () => void = (): void => {};
  onSelectText: () => void = (): void => {};
  onCopy: () => void = (): void => {};
  onRegenerate: () => void = (): void => {};
  onDismiss: () => void = (): void => {};

  build(): void {
    Column({ space: 10 }) {
      if (this.canReact && this.reactionChoices.length > 0) {
        Row({ space: 8 }) {
          ForEach(this.reactionChoices, (emoji: string): void => {
            Row() {
              Text(emoji).fontSize(20)
            }
            .width(44)
            .height(44)
            .justifyContent(FlexAlign.Center)
            .alignItems(VerticalAlign.Center)
            .borderRadius(22)
            .backgroundColor(this.userReactionEmoji === emoji ? accentSoftBg(this.accentColorStore) : SURFACE2)
            .border({
              width: this.userReactionEmoji === emoji ? 1 : 0.75,
              color: this.userReactionEmoji === emoji ? this.accentColorStore : LINE,
            })
            .accessibilityText(this.userReactionEmoji === emoji ? `撤回表情 ${emoji}` : `贴上表情 ${emoji}`)
            .onClick((): void => {
              const next: string | null = this.userReactionEmoji === emoji ? null : emoji;
              this.onDismiss();
              this.onReact(next);
            })
          }, (emoji: string): string => `agent-react-${emoji}-${this.userReactionEmoji === emoji}`)
        }
        .width('100%')
        .justifyContent(FlexAlign.SpaceEvenly)
        .padding({ left: 12, right: 12, top: 8, bottom: 8 })
        .backgroundColor(SURFACE)
        .borderRadius(12)
        .border({ width: 1, color: LINE })
      }
      Column() {
        if (this.canQuote) {
          this.actionRow('reply', '引用回复', (): void => { this.onQuote(); })
          Divider().color(LINE).strokeWidth(0.5).margin({ left: 48 })
        }
        this.actionRow('speaker', this.isSpeaking ? '停止朗读' : '朗读', (): void => { this.onSpeak(); })
        Divider().color(LINE).strokeWidth(0.5).margin({ left: 48 })
        this.actionRow('edit', '选择文字', (): void => { this.onSelectText(); })
        Divider().color(LINE).strokeWidth(0.5).margin({ left: 48 })
        this.actionRow('copy', '复制', (): void => { this.onCopy(); })
        Divider().color(LINE).strokeWidth(0.5).margin({ left: 48 })
        this.actionRow('retry', '重新生成', (): void => { this.onRegenerate(); })
      }
      .width('100%')
      .backgroundColor(SURFACE)
      .borderRadius(12)
      .border({ width: 1, color: LINE })
      .clip(true)
    }
    .enabled(this.themeEpoch >= 0)
    .width('100%')
    .padding({ left: 16, right: 16, top: 10, bottom: 24 })
  }

  @Builder
  private actionRow(iconName: string, label: string, action: () => void): void {
    Row() {
      if (iconName === 'reply') {
        Icon({ name: 'hi_message', iconSize: 18, color: INK2 }).margin({ right: 14 })
      } else {
        Icon({ name: iconName, iconSize: 18, color: INK2 }).margin({ right: 14 })
      }
      Text(label).fontSize(BODY).fontColor(INK).layoutWeight(1)
    }
    .width('100%').height(48)
    .padding({ left: 16, right: 16 })
    .alignItems(VerticalAlign.Center)
    .accessibilityText(label)
    .onClick((): void => {
      this.onDismiss();
      action();
    })
  }
}

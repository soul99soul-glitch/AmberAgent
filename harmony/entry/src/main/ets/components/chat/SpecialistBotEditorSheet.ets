// SpecialistBotEditorSheet — 专职 Bot 创建与编辑浮层（.bindSheet showClose:false + 自定义圆形关闭钮）

import type { SpecialistBot } from '@amber/chat-domain';
import {
  DEFAULT_SPECIALIST_BOT_EMOJI,
  SPECIALIST_BOT_MAX_INSTRUCTIONS_LENGTH,
  SPECIALIST_BOT_MAX_NAME_LENGTH,
  SPECIALIST_BOT_MAX_TAGLINE_LENGTH,
} from '@amber/chat-domain';
import {
  ACCENT, ACCENT_INK, BG, ERROR, ERROR_BG, INK, INK2, INK3, LINE, SURFACE, SURFACE2, accentEdge, accentSoftBg,
} from '../../design/tokens.ets';
import { FONT_SANS } from '../../design/fonts.ets';
import { Icon } from '../ui/Icon.ets';

const CURATED_BOT_EMOJIS: string[] = ['🤖', '💰', '📅', '📚', '✍️', '🔍', '🧠', '🛒', '💪', '🎨', '✈️', '🍳'];

export interface SpecialistBotDraft {
  id: string;
  name: string;
  avatarEmoji: string;
  tagline: string;
  instructions: string;
}

@Component
export struct SpecialistBotEditorSheet {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('navBarHeight') navBarHeight: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @Prop editingBot: SpecialistBot | null = null;
  onClose: () => void = (): void => {};
  onSave: (draft: SpecialistBotDraft) => Promise<void> = async (_d: SpecialistBotDraft): Promise<void> => {};
  onDelete: (bot: SpecialistBot) => Promise<void> = async (_b: SpecialistBot): Promise<void> => {};

  @State private nameText: string = '';
  @State private emojiText: string = DEFAULT_SPECIALIST_BOT_EMOJI;
  @State private taglineText: string = '';
  @State private instructionsText: string = '';
  @State private errorText: string = '';
  @State private saving: boolean = false;

  aboutToAppear(): void {
    const bot: SpecialistBot | null = this.editingBot;
    if (bot !== null) {
      this.nameText = bot.name;
      this.emojiText = bot.avatarEmoji;
      this.taglineText = bot.tagline;
      this.instructionsText = bot.instructions;
    } else {
      this.nameText = '';
      this.emojiText = DEFAULT_SPECIALIST_BOT_EMOJI;
      this.taglineText = '';
      this.instructionsText = '';
    }
    this.errorText = '';
  }

  private canSubmit(): boolean {
    return !this.saving
      && this.nameText.trim().length > 0
      && this.instructionsText.trim().length > 0;
  }

  private submit(): void {
    if (!this.canSubmit()) {
      this.errorText = '请填写 Bot 名称和职责说明';
      return;
    }
    this.saving = true;
    this.errorText = '';
    const draft: SpecialistBotDraft = {
      id: this.editingBot !== null ? this.editingBot.id : '',
      name: this.nameText.trim(),
      avatarEmoji: this.emojiText.trim().length > 0 ? this.emojiText.trim() : DEFAULT_SPECIALIST_BOT_EMOJI,
      tagline: this.taglineText.trim(),
      instructions: this.instructionsText.trim(),
    };
    this.onSave(draft)
      .then((): void => {
        this.saving = false;
        this.onClose();
      })
      .catch((err: Error): void => {
        this.saving = false;
        this.errorText = err.message || '保存失败，请重试';
      });
  }

  private confirmDelete(): void {
    const bot: SpecialistBot | null = this.editingBot;
    if (bot === null || this.saving) return;
    AlertDialog.show({
      title: '删除专职 Bot',
      message: `确定删除「${bot.name}」吗？删除后将自动回到主对话，已绑定的定时任务也会回退至主对话。`,
      primaryButton: { value: '取消', action: (): void => {} },
      secondaryButton: {
        value: '删除',
        fontColor: ERROR,
        action: (): void => {
          this.saving = true;
          this.onDelete(bot)
            .then((): void => {
              this.saving = false;
              this.onClose();
            })
            .catch((err: Error): void => {
              this.saving = false;
              this.errorText = err.message || '删除失败';
            });
        },
      },
    });
  }

  build(): void {
    if (this.themeEpoch >= 0) {
      Column() {
        // 顶栏（showClose: false + 自定义圆形关闭钮）
        Row() {
          Text(this.editingBot !== null ? '编辑专职 Bot' : '新建专职 Bot')
            .fontSize(17)
            .fontWeight(FontWeight.Bold)
            .fontFamily(FONT_SANS)
            .fontColor(INK)
            .layoutWeight(1)

          Row() {
            Icon({ name: 'close', iconSize: 15, color: INK2 })
          }
          .width(34)
          .height(34)
          .borderRadius(999)
          .backgroundColor(SURFACE2)
          .border({ width: 0.75, color: LINE })
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .accessibilityText('关闭')
          .onClick((): void => { this.onClose(); })
        }
        .width('100%')
        .padding({ left: 20, right: 20, top: 14, bottom: 10 })
        .alignItems(VerticalAlign.Center)

        Scroll() {
          Column({ space: 16 }) {
            if (this.errorText.length > 0) {
              Text(this.errorText)
                .fontSize(12.5)
                .fontColor(ERROR)
                .width('100%')
                .padding({ left: 12, right: 12, top: 8, bottom: 8 })
                .borderRadius(12)
                .backgroundColor(ERROR_BG)
            }

            // Emoji 头像选择
            Column({ space: 8 }) {
              Text('头像表情')
                .fontSize(12.5)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK2)
                .width('100%')

              Flex({ wrap: FlexWrap.Wrap, justifyContent: FlexAlign.Start }) {
                ForEach(CURATED_BOT_EMOJIS, (emoji: string): void => {
                  Row() {
                    Text(emoji).fontSize(20)
                  }
                  .width(40)
                  .height(40)
                  .borderRadius(999)
                  .margin({ right: 8, bottom: 8 })
                  .justifyContent(FlexAlign.Center)
                  .alignItems(VerticalAlign.Center)
                  .backgroundColor(this.emojiText === emoji ? accentSoftBg(this.accentColorStore) : SURFACE)
                  .border({
                    width: this.emojiText === emoji ? 1.25 : 0.75,
                    color: this.emojiText === emoji ? accentEdge(this.accentColorStore) : LINE,
                  })
                  .onClick((): void => { this.emojiText = emoji; })
                }, (emoji: string): string => `bot-emoji-${emoji}-${this.emojiText === emoji ? 1 : 0}`)
              }
              .width('100%')
            }
            .width('100%')

            // Bot 名称
            Column({ space: 6 }) {
              Text('名称')
                .fontSize(12.5)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK2)
                .width('100%')

              TextInput({ text: this.nameText, placeholder: '例如：管钱助手、英语陪练、日程助理' })
                .maxLength(SPECIALIST_BOT_MAX_NAME_LENGTH)
                .fontSize(14.5)
                .fontColor(INK)
                .placeholderColor(INK3)
                .height(44)
                .padding({ left: 14, right: 14 })
                .borderRadius(14)
                .backgroundColor(SURFACE)
                .border({ width: 0.75, color: LINE })
                .onChange((val: string): void => { this.nameText = val; })
            }
            .width('100%')

            // 一句话定位（可选）
            Column({ space: 6 }) {
              Text('一句话定位（可选）')
                .fontSize(12.5)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK2)
                .width('100%')

              TextInput({ text: this.taglineText, placeholder: '例如：只看实用性价比，帮你挑好物避坑' })
                .maxLength(SPECIALIST_BOT_MAX_TAGLINE_LENGTH)
                .fontSize(14)
                .fontColor(INK)
                .placeholderColor(INK3)
                .height(44)
                .padding({ left: 14, right: 14 })
                .borderRadius(14)
                .backgroundColor(SURFACE)
                .border({ width: 0.75, color: LINE })
                .onChange((val: string): void => { this.taglineText = val; })
            }
            .width('100%')

            // 职责与设定
            Column({ space: 6 }) {
              Text('职责与设定')
                .fontSize(12.5)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK2)
                .width('100%')

              TextArea({
                text: this.instructionsText,
                placeholder: '说明这个专职 Bot 负责什么、做事方式、专业边界与说话口吻。它会拥有独立对话，并与主化身共享核心记忆与工具。',
              })
                .maxLength(SPECIALIST_BOT_MAX_INSTRUCTIONS_LENGTH)
                .fontSize(14)
                .fontColor(INK)
                .placeholderColor(INK3)
                .height(150)
                .padding(12)
                .borderRadius(14)
                .backgroundColor(SURFACE)
                .border({ width: 0.75, color: LINE })
                .onChange((val: string): void => { this.instructionsText = val; })
            }
            .width('100%')

            // 操作区
            Column({ space: 10 }) {
              Row() {
                Text(this.saving ? '保存中…' : (this.editingBot !== null ? '保存修改' : '创建专职 Bot'))
                  .fontSize(15)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(ACCENT_INK)
              }
              .width('100%')
              .height(46)
              .borderRadius(14)
              .backgroundColor(this.accentColorStore)
              .opacity(this.canSubmit() ? 1 : 0.45)
              .justifyContent(FlexAlign.Center)
              .alignItems(VerticalAlign.Center)
              .onClick((): void => { this.submit(); })

              if (this.editingBot !== null) {
                Row() {
                  Text('删除该专职 Bot')
                    .fontSize(14)
                    .fontWeight(FontWeight.Medium)
                    .fontColor(ERROR)
                }
                .width('100%')
                .height(44)
                .borderRadius(14)
                .backgroundColor(SURFACE)
                .border({ width: 0.75, color: ERROR })
                .justifyContent(FlexAlign.Center)
                .alignItems(VerticalAlign.Center)
                .onClick((): void => { this.confirmDelete(); })
              }
            }
            .width('100%')
            .margin({ top: 4 })
          }
          .width('100%')
          .padding({ left: 20, right: 20, top: 6, bottom: this.navBarHeight + 28 })
        }
        .align(Alignment.TopStart)
        .layoutWeight(1)
        .scrollBar(BarState.Off)
      }
      .width('100%')
      .height('100%')
      .backgroundColor(BG)
    }
  }
}

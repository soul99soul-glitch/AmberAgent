// MessageInteractionParts.ets — M3 气泡引用卡片、表情反应角标与输入框引用草稿条（ArkTS V1）

import type {
  ComposerReplyDraft, GroupedReactionBadge, MessageReactions, MessageReplyTo,
} from '@amber/chat-domain';
import {
  describeMessageReactionsAccessibility, groupMessageReactions, LOCAL_ORIGIN_LEDGER_ID,
} from '@amber/chat-domain';
import {
  ACCENT, accentSoftBg, BG, ERROR, ERROR_BG, HOME_GLASS_SHADOW, INK, INK2, INK3, LABEL, LINE, META, SURFACE, SURFACE2,
} from '../../design/tokens.ets';
import { FONT_SANS } from '../../design/fonts.ets';
import {
  APP_STORAGE_SOUL_AVATAR_URI,
  APP_STORAGE_SOUL_STATE_AVATARS_JSON,
} from '../../platform_impl/AgentSoulSync.ets';
import { parsePersonaStateAvatarMap, resolveCustomStateAvatar } from '@amber/chat-domain';
import { Icon } from '../ui/Icon.ets';

@Component
export struct MessageReplyQuoteCard {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @Prop replyTo: MessageReplyTo;
  @Prop isUserBubble: boolean = false;
  @Prop agentDisplayName: string = 'Amber';
  // 返回 true 表示原消息已在当前窗口定位高亮；false 表示未载入，原地展开短预览
  onLocateReplyTarget: (reply: MessageReplyTo) => boolean = (_r: MessageReplyTo): boolean => false;
  @State private expandedInline: boolean = false;

  private senderLabel(): string {
    if (this.replyTo.role === 'user') return '你';
    const name: string = this.agentDisplayName.trim();
    return name.length > 0 ? name : 'Amber';
  }

  private quoteAccessibilityText(): string {
    if (this.replyTo.unavailable === true) return '引用原消息不可用';
    return `引用 ${this.senderLabel()}：${this.replyTo.preview}`;
  }

  build(): void {
    Column({ space: 4 }) {
      Row({ space: 8 }) {
        Column()
          .width(3)
          .height(this.expandedInline ? 36 : 26)
          .borderRadius(999)
          .backgroundColor(this.replyTo.unavailable === true ? INK3 : this.accentColorStore)

        Column({ space: 2 }) {
          if (this.replyTo.unavailable === true) {
            Text('原消息不可用')
              .fontSize(META)
              .fontColor(INK3)
              .fontFamily(FONT_SANS)
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
          } else {
            Text(`回复 ${this.senderLabel()}`)
              .fontSize(LABEL)
              .fontWeight(FontWeight.Medium)
              .fontColor(INK2)
              .fontFamily(FONT_SANS)
              .maxLines(1)
            Text(this.replyTo.preview.length > 0 ? this.replyTo.preview : '（空内容）')
              .fontSize(META)
              .fontColor(INK3)
              .fontFamily(FONT_SANS)
              .maxLines(this.expandedInline ? 4 : 1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
          }
          if (this.expandedInline && this.replyTo.unavailable !== true) {
            Text('原消息未在当前窗口载入，仅展示已授权预览')
              .fontSize(10.5)
              .fontColor(INK3)
              .fontFamily(FONT_SANS)
              .maxLines(1)
          }
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)
    }
    .constraintSize({ maxWidth: this.isUserBubble ? '78%' : '90%', minWidth: 120 })
    .padding({ left: 10, right: 12, top: 6, bottom: 6 })
    .backgroundColor(SURFACE2)
    .borderRadius(12)
    .border({ width: 0.75, color: LINE })
    .margin({ bottom: 4 })
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .accessibilityText(this.quoteAccessibilityText())
    .onClick((): void => {
      if (this.replyTo.unavailable === true) return;
      const jumped: boolean = this.onLocateReplyTarget(this.replyTo);
      if (!jumped) {
        this.expandedInline = !this.expandedInline;
      } else {
        this.expandedInline = false;
      }
    })
  }
}

@Component
export struct MessageReactionBadges {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('reduceMotion') reduceMotion: boolean = false;
  @StorageProp('darkMode') darkMode: boolean = false;
  @StorageProp(APP_STORAGE_SOUL_AVATAR_URI) avatarUriStore: string = '';
  @StorageProp(APP_STORAGE_SOUL_STATE_AVATARS_JSON) stateAvatarsJsonStore: string = '';
  @Prop reactions: MessageReactions;
  @Prop isUserBubble: boolean = false;
  @Prop canReact: boolean = true;
  @Prop animateArrival: boolean = false;
  @Prop agentDisplayName: string = 'Amber';
  @Prop specialistBotEmoji: string = '';
  @Prop overlappingBubble: boolean = true;
  onToggleUserReaction: (emoji: string | null) => void = (_e: string | null): void => {};
  onAnimationConsumed: () => void = (): void => {};

  @State private pillOpacity: number = 1;
  @State private pillScale: number = 1;

  aboutToAppear(): void {
    if (!this.animateArrival) {
      this.pillOpacity = 1;
      this.pillScale = 1;
      return;
    }
    this.pillOpacity = 0;
    this.pillScale = this.reduceMotion ? 1 : 0.86;
    animateTo({ duration: this.reduceMotion ? 160 : 210, curve: Curve.EaseOut }, (): void => {
      this.pillOpacity = 1;
      this.pillScale = 1;
    });
    this.onAnimationConsumed();
  }

  private agentShortName(): string {
    const clean: string = this.agentDisplayName.trim();
    return clean.length > 0 ? clean : 'Amber';
  }

  private agentInitial(): string {
    const clean: string = this.agentShortName();
    return Array.from(clean)[0]?.toUpperCase() ?? 'A';
  }

  private resolvedMiniAvatarUri(): string {
    const stateRes = resolveCustomStateAvatar(parsePersonaStateAvatarMap(this.stateAvatarsJsonStore), 'idle', 'idle');
    if (stateRes !== null && !stateRes.entry.isAnimated) return stateRes.entry.uri;
    return this.avatarUriStore.trim();
  }

  @Builder
  private AgentMiniAvatar(): void {
    Stack({ alignContent: Alignment.Center }) {
      if (this.specialistBotEmoji.trim().length > 0) {
        Text(this.specialistBotEmoji.trim())
          .fontSize(9.5)
          .maxLines(1)
      } else if (this.resolvedMiniAvatarUri().length > 0) {
        Image(this.resolvedMiniAvatarUri())
          .width(16)
          .height(16)
          .borderRadius(999)
          .objectFit(ImageFit.Cover)
          .autoResize(true)
      } else {
        Text(this.agentInitial())
          .fontSize(9)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.accentColorStore)
      }
    }
    .width(16)
    .height(16)
    .borderRadius(999)
    .clip(true)
    .backgroundColor(accentSoftBg(this.accentColorStore))
    .border({ width: 0.5, color: LINE })
  }

  build(): void {
    Row({ space: 6 }) {
      ForEach(groupMessageReactions(this.reactions), (group: GroupedReactionBadge): void => {
        Row({ space: 4 }) {
          Text(group.emoji)
            .fontSize(13)
          if (group.hasAgent) {
            this.AgentMiniAvatar()
          }
          if (group.count > 1) {
            Text(`${group.count}`)
              .fontSize(11)
              .fontWeight(FontWeight.Medium)
              .fontColor(group.hasUser ? this.accentColorStore : INK3)
              .fontFamily(FONT_SANS)
          }
        }
        .padding({
          left: 7,
          right: group.hasAgent && group.count <= 1 ? 5 : 7,
          top: 3,
          bottom: 3,
        })
        .backgroundColor(group.hasUser ? accentSoftBg(this.accentColorStore) : SURFACE)
        .borderRadius(999)
        .border({
          width: this.overlappingBubble ? 1.5 : 0.75,
          color: this.overlappingBubble ? BG : (group.hasUser ? this.accentColorStore : LINE),
        })
        .shadow(this.overlappingBubble && !this.darkMode
          ? { radius: 6, color: HOME_GLASS_SHADOW, offsetY: 1.5 }
          : { radius: 0, color: Color.Transparent })
        .accessibilityText(group.hasUser && group.hasAgent
          ? `你和${this.agentShortName()}都回应了 ${group.emoji}`
          : (group.hasAgent
            ? `${this.agentShortName()} 对这条消息回应了 ${group.emoji}`
            : `你对这条消息回应了 ${group.emoji}${this.canReact ? '，轻点可撤回' : ''}`))
        .onClick((): void => {
          if (group.hasUser && this.canReact) {
            this.onToggleUserReaction(null);
          }
        })
      }, (g: GroupedReactionBadge): string => `${g.emoji}-${g.hasUser ? 1 : 0}-${g.hasAgent ? 1 : 0}-${g.count}`)
    }
    .margin({
      top: this.overlappingBubble ? (this.isUserBubble ? -12 : -10) : 4,
      right: this.overlappingBubble && this.isUserBubble ? 10 : 0,
      left: this.overlappingBubble && !this.isUserBubble ? 10 : 0,
      bottom: 2,
    })
    .zIndex(2)
    .opacity(this.themeEpoch >= 0 ? this.pillOpacity : this.pillOpacity)
    .scale({ x: this.pillScale, y: this.pillScale })
    .accessibilityText(describeMessageReactionsAccessibility(this.reactions, this.agentDisplayName))
  }
}

@Component
export struct ComposerReplyDraftBar {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @Prop draft: ComposerReplyDraft;
  @Prop isCloudMode: boolean = false;
  @Prop replyRefSupported: boolean = true;
  @Prop agentDisplayName: string = 'Amber';
  onCancel: () => void = (): void => {};

  private senderLabel(): string {
    if (this.draft.role === 'user') return '你';
    const name: string = this.agentDisplayName.trim();
    return name.length > 0 ? name : 'Amber';
  }

  private warningText(): string {
    if (!this.isCloudMode) return '';
    if (!this.replyRefSupported) return '当前 Gateway 不支持云端引用，请先取消引用';
    if (!this.draft.isCloudAnchored || this.draft.originLedgerId === LOCAL_ORIGIN_LEDGER_ID) {
      return '本地离线消息未镜像到云端，发送到云端前请先取消引用';
    }
    return '';
  }

  build(): void {
    Column() {
      Row({ space: 8 }) {
        Column()
          .width(3)
          .height(this.warningText().length > 0 ? 40 : 30)
          .borderRadius(999)
          .backgroundColor(this.warningText().length > 0 ? ERROR : this.accentColorStore)

        Column({ space: 2 }) {
          Text(`引用回复 · ${this.senderLabel()}`)
            .fontSize(LABEL)
            .fontWeight(FontWeight.Medium)
            .fontColor(this.warningText().length > 0 ? ERROR : INK2)
            .fontFamily(FONT_SANS)
            .maxLines(1)
          Text(this.draft.preview)
            .fontSize(META)
            .fontColor(INK3)
            .fontFamily(FONT_SANS)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          if (this.warningText().length > 0) {
            Text(this.warningText())
              .fontSize(11)
              .fontColor(ERROR)
              .fontFamily(FONT_SANS)
              .maxLines(2)
          }
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        Row() {
          Icon({ name: 'close', iconSize: 14, color: INK2 })
        }
        .constraintSize({ minWidth: 44, minHeight: 44 })
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .accessibilityText('取消引用回复')
        .onClick((): void => { this.onCancel(); })
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)
      .padding({ left: 12, right: 2, top: 4, bottom: 4 })
      .backgroundColor(this.warningText().length > 0 ? ERROR_BG : SURFACE2)
      .borderRadius(12)
      .border({ width: 0.75, color: this.warningText().length > 0 ? ERROR : LINE })
    }
    .width('100%')
    .padding({ left: 20, right: 20, bottom: 6 })
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
  }
}

// ChatDrawer — 对齐新版跨端规范的「工作台」底部浮层面板
// 1. 顶栏：左「搜索」（进入历史会话存档与搜索）/ 中「工作台」/ 右「设置」
// 2. 主形象卡：单行不折行（无冗余 + 新话题），点卡片切回主对话，右侧「形象人设」按钮
// 3. 专职 Bot 列表：紧凑单行样式（仅小圆形 Emoji 头像 + Bot 名 + 当前标记 + 未读红点/运行中 + 箭头，严禁展示提示词或消息预览）
// 4. 常用功能与设置（历史话题已迁入「设置 → 历史会话存档」）+ 可折叠更多工具与主题配色

import type { SpecialistBot } from '@amber/chat-domain';
import { DEFAULT_SPECIALIST_BOT_EMOJI } from '@amber/chat-domain';
import {
  ACCENT, ACCENT_INK, BG, BODY, INK, INK2, INK3, LINE,
  SIGNAL, SURFACE, accentEdge, accentSoftBg,
} from '../design/tokens.ets';
import { BUILTIN_PACKS, applyThemePack, resolveThemeDark, themePackStore, type ThemePack } from '../design/theme_packs.ets';
import { FONT_SANS } from '../design/fonts.ets';
import { getChatKvStore } from '../di/AppContainer.ets';
import { applyWindowTheme } from '../entryability/EntryAbility.ets';
import { AmberPersonaMedallion } from './chat/AmberPersonaMedallion.ets';
import { UIAvatar } from './UIAvatar.ets';
import { Icon } from './ui/Icon.ets';

@Component
export struct ChatDrawer {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('navBarHeight') navBarHeight: number = 0;
  @StorageProp('darkMode') darkMode: boolean = false;
  @StorageProp('systemDarkMode') systemDarkMode: boolean = false;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('agentSoulDisplayName') agentSoulDisplayName: string = 'Amber';
  @StorageProp('agentSoulIsDefault') agentSoulIsDefault: boolean = true;
  @Prop show: boolean = false;
  @Prop userNickname: string = '用户';
  @Prop userAvatar: string = '';
  @Prop currentConversationId: string = '';
  @Prop isViewingMainConversation: boolean = true;
  @Prop gatewaySummaryText: string = '';
  @Prop specialistBots: SpecialistBot[] = [];
  @Prop runningIds: string[] = [];
  @State private moreToolsExpanded: boolean = false;
  onSelectMainConversation: () => void = (): void => {};
  onSelectBot: (bot: SpecialistBot) => void = (_bot: SpecialistBot): void => {};
  onCreateBot: () => void = (): void => {};
  onEditBot: (bot: SpecialistBot) => void = (_bot: SpecialistBot): void => {};
  onDeleteBot: (bot: SpecialistBot) => void = (_bot: SpecialistBot): void => {};
  onOpenPersona: () => void = (): void => {};
  onOpenTasks: () => void = (): void => {};
  onOpenCronTasks: () => void = (): void => {};
  onOpenGatewaySettings: () => void = (): void => {};
  onOpenArtifactShelf: () => void = (): void => {};
  onOpenHistory: () => void = (): void => {};
  onOpenSettings: () => void = (): void => {};
  onOpenCouncil: () => void = (): void => {};
  onOpenApps: () => void = (): void => {};
  onOpenWebMount: () => void = (): void => {};
  onOpenAppearance: () => void = (): void => {};
  onDismiss: () => void = (): void => {};
  onEditNickname: (name: string) => void = (_name: string): void => {};

  private resolvedUserLabel(): string {
    const trimmed: string = this.userNickname.trim();
    return trimmed.length > 0 ? trimmed : '用户';
  }

  private resolvedAgentName(): string {
    const trimmed: string = this.agentSoulDisplayName.trim();
    return trimmed.length > 0 ? trimmed : 'Amber';
  }

  private isBotRunning(bot: SpecialistBot): boolean {
    return this.runningIds.indexOf(bot.conversationId) >= 0;
  }

  private applyQuickThemePack(pack: ThemePack): void {
    const resolvedDark: boolean = resolveThemeDark(pack, this.darkMode || this.systemDarkMode);
    themePackStore.select(getChatKvStore(), pack).then((): void => {
      applyThemePack(pack, resolvedDark);
      applyWindowTheme(resolvedDark);
    }).catch((): void => {
      applyThemePack(pack, resolvedDark);
      applyWindowTheme(resolvedDark);
    });
  }

  @Builder
  private BotRowContextMenu(bot: SpecialistBot): void {
    Menu() {
      MenuItem({ content: '编辑 Bot' })
        .onClick((): void => {
          this.onDismiss();
          this.onEditBot(bot);
        })
      MenuItem({ content: '删除 Bot' })
        .onClick((): void => {
          this.onDeleteBot(bot);
        })
    }
  }

  @Builder
  private SpaceCardRow(icon: string, title: string, subtitle: string, onClick: () => void): void {
    Row({ space: 12 }) {
      Icon({ name: icon, iconSize: 17, color: INK2 })
      Text(title)
        .fontSize(15)
        .fontFamily(FONT_SANS)
        .fontColor(INK)
        .maxLines(1)
      Blank()
      if (subtitle.length > 0) {
        Text(subtitle)
          .fontSize(12.5)
          .fontColor(INK3)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .constraintSize({ maxWidth: 160 })
      }
      Icon({ name: 'chevron_right', iconSize: 12, color: INK3 })
    }
    .width('100%')
    .height(48)
    .padding({ left: 16, right: 16 })
    .alignItems(VerticalAlign.Center)
    .onClick((): void => {
      this.onDismiss();
      onClick();
    })
  }

  build(): void {
    if (this.themeEpoch >= 0 && this.show) {
      Column() {
        // 顶栏：左 搜索（进历史会话存档）/ 中 工作台 / 右 设置
        Stack({ alignContent: Alignment.Center }) {
          Text('工作台')
            .fontSize(17)
            .fontWeight(FontWeight.Bold)
            .fontFamily(FONT_SANS)
            .fontColor(INK)

          Row() {
            Row({ space: 4 }) {
              Icon({ name: 'search', iconSize: 14, color: INK })
              Text('搜索')
                .fontSize(14)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK)
            }
            .height(34)
            .padding({ left: 4, right: 10 })
            .alignItems(VerticalAlign.Center)
            .onClick((): void => {
              this.onDismiss();
              this.onOpenHistory();
            })

            Blank()

            Row({ space: 4 }) {
              Icon({ name: 'gear', iconSize: 14, color: this.accentColorStore })
              Text('设置')
                .fontSize(14)
                .fontWeight(FontWeight.Medium)
                .fontColor(this.accentColorStore)
            }
            .height(34)
            .padding({ left: 10, right: 4 })
            .alignItems(VerticalAlign.Center)
            .onClick((): void => {
              this.onDismiss();
              this.onOpenSettings();
            })
          }
          .width('100%')
          .alignItems(VerticalAlign.Center)
        }
        .width('100%')
        .height(44)
        .padding({ left: 18, right: 18, top: 4 })

        Scroll() {
          Column({ space: 18 }) {
            // 1. Agent 主形象卡（单行不折行，无冗余「+ 新话题」）
            Row({ space: 12 }) {
              Row({ space: 12 }) {
                Stack({ alignContent: Alignment.BottomEnd }) {
                  AmberPersonaMedallion({
                    medallionSize: 46,
                    displayName: this.agentSoulDisplayName,
                    isDefault: this.agentSoulIsDefault,
                    sending: false,
                    sheetOpen: true,
                  })
                  Stack({ alignContent: Alignment.Center }) {
                    Icon({ name: 'spark', iconSize: 9, color: ACCENT_INK })
                  }
                  .width(16)
                  .height(16)
                  .borderRadius(999)
                  .backgroundColor(this.accentColorStore)
                  .border({ width: 1.5, color: SURFACE })
                }

                Column({ space: 3 }) {
                  Text(`${this.resolvedAgentName()} · 主对话`)
                    .fontSize(15.5)
                    .fontWeight(FontWeight.Bold)
                    .fontFamily(FONT_SANS)
                    .fontColor(INK)
                    .maxLines(1)
                    .textOverflow({ overflow: TextOverflow.Ellipsis })
                  Text(this.gatewaySummaryText.length > 0 ? this.gatewaySummaryText : '主化身会话与记忆中心')
                    .fontSize(12)
                    .fontColor(INK3)
                    .maxLines(1)
                    .textOverflow({ overflow: TextOverflow.Ellipsis })
                }
                .layoutWeight(1)
                .alignItems(HorizontalAlign.Start)
              }
              .layoutWeight(1)
              .alignItems(VerticalAlign.Center)
              .onClick((): void => {
                this.onDismiss();
                this.onSelectMainConversation();
              })

              Row() {
                Text('形象人设')
                  .fontSize(12.5)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(this.accentColorStore)
                  .maxLines(1)
              }
              .height(32)
              .padding({ left: 12, right: 12 })
              .borderRadius(999)
              .backgroundColor(accentSoftBg(this.accentColorStore))
              .alignItems(VerticalAlign.Center)
              .onClick((): void => {
                this.onDismiss();
                this.onOpenPersona();
              })
              .accessibilityText('打开形象人设')
            }
            .width('100%')
            .padding({ left: 14, right: 14, top: 12, bottom: 12 })
            .borderRadius(18)
            .backgroundColor(SURFACE)
            .border({
              width: this.isViewingMainConversation ? 1 : 0.75,
              color: this.isViewingMainConversation ? accentEdge(this.accentColorStore) : LINE,
            })
            .alignItems(VerticalAlign.Center)

            // 2. 专职 Bot 列表（紧凑单行：小圆形 Emoji 头像 + 名称 + 当前标记 + 未读/运行中 + 箭头，严禁展示提示词或预览）
            Column({ space: 8 }) {
              Row() {
                Text('专职 Bot')
                  .fontSize(12.5)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(INK3)
                Blank()
                Row({ space: 3 }) {
                  Icon({ name: 'plus', iconSize: 12, color: this.accentColorStore })
                  Text('新建 Bot')
                    .fontSize(12.5)
                    .fontWeight(FontWeight.Medium)
                    .fontColor(this.accentColorStore)
                }
                .padding({ left: 6, right: 2, top: 2, bottom: 2 })
                .alignItems(VerticalAlign.Center)
                .onClick((): void => {
                  this.onDismiss();
                  this.onCreateBot();
                })
                .accessibilityText('新建专职 Bot')
              }
              .width('100%')
              .padding({ left: 4, right: 2 })
              .alignItems(VerticalAlign.Center)

              if (this.specialistBots.length === 0) {
                Row({ space: 10 }) {
                  Text('可按需创建专职小 Bot，独立对话并行处理')
                    .fontSize(12.5)
                    .fontColor(INK3)
                    .maxLines(1)
                    .textOverflow({ overflow: TextOverflow.Ellipsis })
                    .layoutWeight(1)
                  Icon({ name: 'plus', iconSize: 13, color: this.accentColorStore })
                }
                .width('100%')
                .height(44)
                .padding({ left: 14, right: 14 })
                .borderRadius(16)
                .backgroundColor(SURFACE)
                .border({ width: 0.75, color: LINE })
                .alignItems(VerticalAlign.Center)
                .onClick((): void => {
                  this.onDismiss();
                  this.onCreateBot();
                })
              } else {
                Column() {
                  ForEach(this.specialistBots, (bot: SpecialistBot, idx: number): void => {
                    Column() {
                      Row({ space: 10 }) {
                        // 小圆形 Emoji 头像（32vp）+ 可选绿色运行点
                        Stack({ alignContent: Alignment.BottomEnd }) {
                          Stack({ alignContent: Alignment.Center }) {
                            Text(bot.avatarEmoji.trim().length > 0 ? bot.avatarEmoji.trim() : DEFAULT_SPECIALIST_BOT_EMOJI)
                              .fontSize(16)
                              .maxLines(1)
                          }
                          .width(32)
                          .height(32)
                          .borderRadius(999)
                          .backgroundColor(BG)
                          .border({
                            width: bot.conversationId === this.currentConversationId ? 1.25 : 0.75,
                            color: bot.conversationId === this.currentConversationId
                              ? accentEdge(this.accentColorStore)
                              : LINE,
                          })

                          if (this.isBotRunning(bot)) {
                            Column()
                              .width(9)
                              .height(9)
                              .borderRadius(999)
                              .backgroundColor(SIGNAL)
                              .border({ width: 1.5, color: SURFACE })
                          }
                        }

                        // 仅 Bot 名称（含当前标记），严禁在名称下方加提示词或最后消息预览
                        Row({ space: 6 }) {
                          Text(bot.name)
                            .fontSize(14.5)
                            .fontFamily(FONT_SANS)
                            .fontWeight(bot.conversationId === this.currentConversationId ? FontWeight.Medium : FontWeight.Normal)
                            .fontColor(INK)
                            .maxLines(1)
                            .textOverflow({ overflow: TextOverflow.Ellipsis })
                            .constraintSize({ maxWidth: 180 })

                          if (bot.conversationId === this.currentConversationId) {
                            Text('当前')
                              .fontSize(10.5)
                              .fontWeight(FontWeight.Medium)
                              .fontColor(this.accentColorStore)
                              .padding({ left: 6, right: 6, top: 2, bottom: 2 })
                              .borderRadius(999)
                              .backgroundColor(accentSoftBg(this.accentColorStore))
                          }
                        }
                        .layoutWeight(1)
                        .alignItems(VerticalAlign.Center)

                        if (bot.unreadCount > 0 && bot.conversationId !== this.currentConversationId) {
                          Text(bot.unreadCount > 99 ? '99+' : `${bot.unreadCount}`)
                            .fontSize(10.5)
                            .fontWeight(FontWeight.Bold)
                            .fontColor('#FFFFFF')
                            .padding({ left: 6, right: 6, top: 2, bottom: 2 })
                            .borderRadius(999)
                            .backgroundColor('#E5484D')
                        } else if (this.isBotRunning(bot)) {
                          Text('运行中')
                            .fontSize(11)
                            .fontColor(SIGNAL)
                        }

                        Icon({ name: 'chevron_right', iconSize: 12, color: INK3 })
                      }
                      .width('100%')
                      .constraintSize({ minHeight: 44 })
                      .padding({ left: 14, right: 14, top: 8, bottom: 8 })
                      .alignItems(VerticalAlign.Center)
                      .onClick((): void => {
                        this.onDismiss();
                        this.onSelectBot(bot);
                      })
                      .bindContextMenu(this.BotRowContextMenu(bot), ResponseType.LongPress)

                      if (idx < this.specialistBots.length - 1) {
                        Divider().color(LINE).strokeWidth(0.5).margin({ left: 56 })
                      }
                    }
                    .width('100%')
                  }, (bot: SpecialistBot): string =>
                    `${bot.id}-${bot.name}-${bot.avatarEmoji}-${bot.unreadCount}-${bot.conversationId === this.currentConversationId ? 1 : 0}-${this.isBotRunning(bot) ? 1 : 0}`)
                }
                .width('100%')
                .borderRadius(16)
                .backgroundColor(SURFACE)
                .border({ width: 0.75, color: LINE })
                .clip(true)
              }
            }
            .width('100%')

            // 3. 常用功能与设置
            Column({ space: 8 }) {
              Text('常用功能与设置')
                .fontSize(12.5)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK3)
                .padding({ left: 4 })
                .width('100%')

              Column() {
                this.SpaceCardRow('ph_listChecks', '任务看板', '后台与云端任务', this.onOpenTasks)
                Divider().color(LINE).strokeWidth(0.5).margin({ left: 46 })
                this.SpaceCardRow('clock', '主动与定时任务', '本机定时与提醒', this.onOpenCronTasks)
                Divider().color(LINE).strokeWidth(0.5).margin({ left: 46 })
                this.SpaceCardRow('ph_laptop', '配对网关', this.gatewaySummaryText, this.onOpenGatewaySettings)
                Divider().color(LINE).strokeWidth(0.5).margin({ left: 46 })
                this.SpaceCardRow('box', '对话产物', '图片、文档与产物架', this.onOpenArtifactShelf)
              }
              .width('100%')
              .borderRadius(16)
              .backgroundColor(SURFACE)
              .border({ width: 0.75, color: LINE })
              .clip(true)
            }
            .width('100%')

            // 4. 可折叠「更多工具与主题配色」
            Column({ space: 10 }) {
              Row() {
                Text('更多工具与主题配色')
                  .fontSize(12.5)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(INK3)
                  .layoutWeight(1)
                Icon({ name: 'chevron_down', iconSize: 13, color: INK3 })
                  .rotate({ angle: this.moreToolsExpanded ? 180 : 0 })
              }
              .width('100%')
              .padding({ left: 4, right: 4, top: 4, bottom: 4 })
              .alignItems(VerticalAlign.Center)
              .onClick((): void => {
                animateTo({ duration: 200, curve: Curve.FastOutSlowIn }, (): void => {
                  this.moreToolsExpanded = !this.moreToolsExpanded;
                });
              })

              if (this.moreToolsExpanded) {
                Scroll() {
                  Row({ space: 8 }) {
                    ForEach(BUILTIN_PACKS, (pack: ThemePack): void => {
                      Row({ space: 6 }) {
                        Column()
                          .width(9)
                          .height(9)
                          .borderRadius(999)
                          .backgroundColor(pack.accent)
                        Text(pack.displayName)
                          .fontSize(12)
                          .fontWeight(themePackStore.current().id === pack.id ? FontWeight.Medium : FontWeight.Normal)
                          .fontColor(themePackStore.current().id === pack.id ? this.accentColorStore : INK)
                      }
                      .height(32)
                      .padding({ left: 11, right: 11 })
                      .borderRadius(999)
                      .backgroundColor(themePackStore.current().id === pack.id ? accentSoftBg(this.accentColorStore) : SURFACE)
                      .border({
                        width: 0.75,
                        color: themePackStore.current().id === pack.id ? accentEdge(this.accentColorStore) : LINE,
                      })
                      .onClick((): void => { this.applyQuickThemePack(pack); })
                    }, (pack: ThemePack): string => pack.id)
                  }
                }
                .scrollable(ScrollDirection.Horizontal)
                .scrollBar(BarState.Off)
                .width('100%')

                Column() {
                  this.SpaceCardRow('ph_quotes', '模型议会', '', this.onOpenCouncil)
                  Divider().color(LINE).strokeWidth(0.5).margin({ left: 46 })
                  this.SpaceCardRow('ph_squaresFour', '小应用', '', this.onOpenApps)
                  Divider().color(LINE).strokeWidth(0.5).margin({ left: 46 })
                  this.SpaceCardRow('ph_globe', '站点', '', this.onOpenWebMount)
                  Divider().color(LINE).strokeWidth(0.5).margin({ left: 46 })
                  this.SpaceCardRow('palette', '外观与主题包', '', this.onOpenAppearance)
                }
                .width('100%')
                .borderRadius(16)
                .backgroundColor(SURFACE)
                .border({ width: 0.75, color: LINE })
                .clip(true)
              }
            }
            .width('100%')

            // 5. 账户轻量卡
            Row({ space: 10 }) {
              UIAvatar({
                name: this.resolvedUserLabel(),
                imageUrl: this.userAvatar,
                avatarSize: 32,
                accentColor: this.accentColorStore,
              })
              Text(this.resolvedUserLabel())
                .fontSize(BODY)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK)
                .maxLines(1)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
                .layoutWeight(1)
              Icon({ name: 'chevron_right', iconSize: 12, color: INK3 })
            }
            .width('100%')
            .padding({ left: 14, right: 14, top: 10, bottom: 10 })
            .borderRadius(16)
            .backgroundColor(SURFACE)
            .border({ width: 0.75, color: LINE })
            .alignItems(VerticalAlign.Center)
            .onClick((): void => {
              this.onDismiss();
              this.onEditNickname(this.resolvedUserLabel());
            })
            .accessibilityText('账户与昵称设置')
          }
          .width('100%')
          .padding({ left: 20, right: 20, top: 10, bottom: this.navBarHeight + 28 })
        }
        .layoutWeight(1)
        .scrollBar(BarState.Off)
      }
      .width('100%')
      .height('100%')
      .backgroundColor(BG)
    }
  }
}

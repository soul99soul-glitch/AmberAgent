// AmberHostSwitcherPill — 底栏右侧「本机 / Mac / 云端」三端切换胶囊
// 严格直连现有 ChatCloudDialogueSession（不新建并行状态机）。

import type { CloudExecutionTarget } from '@amber/chat-domain';
import {
  ACCENT, INK, INK2, INK3, LINE, SURFACE, accentEdge, accentSoftBg,
} from '../../design/tokens.ets';
import { FONT_SANS } from '../../design/fonts.ets';
import { ChatCloudDialogueSession } from '../../platform_impl/chat/ChatCloudDialogueSession.ets';
import { Icon } from '../ui/Icon.ets';

@Component
export struct AmberHostSwitcherPill {
  @ObjectLink cloudDialogue: ChatCloudDialogueSession;
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('appBackgrounded') appBackgrounded: boolean = false;
  onOpenGatewaySettings: () => void = (): void => {};

  private isSpecialistBot(): boolean {
    return this.cloudDialogue.uiTick >= 0 && this.cloudDialogue.isCurrentConversationSpecialistBot();
  }

  private currentTarget(): CloudExecutionTarget {
    if (this.cloudDialogue.uiTick < 0) return 'local';
    return this.cloudDialogue.effectiveDialogueHost();
  }

  private isRemoteActive(): boolean {
    const target: CloudExecutionTarget = this.currentTarget();
    return target === 'cloud' || target === 'mac';
  }

  private targetLabel(): string {
    const target: CloudExecutionTarget = this.currentTarget();
    if (target === 'cloud') return '云端';
    if (target === 'mac') return 'Mac';
    return '本机';
  }

  private targetIconName(): string {
    const target: CloudExecutionTarget = this.currentTarget();
    if (target === 'cloud') return 'ph_globe';
    if (target === 'mac') return 'ph_laptop';
    return 'ph_cpu';
  }

  private handlePrimaryTap(): void {
    if (this.isSpecialistBot()) return;
    if (!this.cloudDialogue.paired) {
      this.onOpenGatewaySettings();
      return;
    }
    this.cloudDialogue.cycleActiveHost().catch((): void => {});
  }

  @Builder
  HostMenu(): void {
    Menu() {
      MenuItem({ content: this.currentTarget() === 'local' ? '✓ 本机直连' : '切到本机直连' })
        .onClick((): void => {
          this.cloudDialogue.setActiveHost('local').catch((): void => {});
        })
      MenuItem({
        content: this.currentTarget() === 'mac'
          ? '✓ Mac 终端'
          : (this.cloudDialogue.macPaired ? '切到 Mac 终端' : 'Mac 终端（未配对）'),
      })
        .enabled(this.cloudDialogue.macPaired)
        .onClick((): void => {
          if (this.cloudDialogue.macPaired) {
            this.cloudDialogue.setActiveHost('mac').catch((): void => {});
          }
        })
      MenuItem({
        content: this.currentTarget() === 'cloud'
          ? '✓ 云端终端'
          : (this.cloudDialogue.cloudPaired ? '切到云端终端' : '云端终端（未配对）'),
      })
        .enabled(this.cloudDialogue.cloudPaired)
        .onClick((): void => {
          if (this.cloudDialogue.cloudPaired) {
            this.cloudDialogue.setActiveHost('cloud').catch((): void => {});
          }
        })
      MenuItem({ content: 'Amber 多终端设置…' })
        .onClick((): void => {
          this.onOpenGatewaySettings();
        })
    }
  }

  build(): void {
    Row({ space: 6 }) {
      Column()
        .width(7)
        .height(7)
        .borderRadius(999)
        .backgroundColor(this.isRemoteActive() ? this.accentColorStore : INK3)

      Icon({
        name: this.targetIconName(),
        iconSize: 15,
        color: this.isRemoteActive() ? this.accentColorStore : INK2,
      })

      Text(this.targetLabel())
        .fontSize(12)
        .fontFamily(FONT_SANS)
        .fontWeight(FontWeight.Medium)
        .fontColor(this.isRemoteActive() ? INK : INK2)
        .maxLines(1)
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .height(36)
    .constraintSize({ minWidth: 74 })
    .padding({ left: 11, right: 12 })
    .borderRadius(999)
    .backgroundColor(this.isRemoteActive()
      ? accentSoftBg(this.accentColorStore)
      : SURFACE)
    .border({
      width: 0.9,
      color: this.isRemoteActive() ? accentEdge(this.accentColorStore) : LINE,
    })
    .justifyContent(FlexAlign.Center)
    .alignItems(VerticalAlign.Center)
    .enabled(!this.cloudDialogue.switchingMode && !this.isSpecialistBot())
    .onClick((): void => {
      this.handlePrimaryTap();
    })
    .bindContextMenu(this.HostMenu(), ResponseType.LongPress)
    .accessibilityText(this.isSpecialistBot()
      ? '专职 Bot 使用本机执行，切回主对话可恢复原终端设置'
      : (this.cloudDialogue.paired
        ? `当前为${this.targetLabel()}对话，点按切换终端，长按选择本机、Mac 或云端`
        : '尚未配对多终端，点按前往配对'))
  }
}

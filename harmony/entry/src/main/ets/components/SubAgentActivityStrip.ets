// SubAgentActivityStrip — 像素小分队活人白话实时活动条（对齐 iOS ChatSubAgentActivityBar）
//
// 数据源：SubAgentManager.listActive() + latestRunningToolName(runId)，1s 轮询计时；
// 显示 24vp 动态 DQ 像素头像 + 角色昵称 + 活人白话状态短语（正在查资料… / 翻网页核对中… / 刚交卷）；
// 无运行中子代理时自隐，结束后保留 4s 真实终态再自隐。

import { router } from '@kit.ArkUI';
import type {
  SubAgentManager,
  SubAgentResolvedPixelIdentity,
  SubAgentRun,
} from '@amber/chat-domain';
import {
  resolveSubAgentPixelIdentity,
  subAgentHumanStatusPhrase,
} from '@amber/chat-domain';
import { getSubAgentManager } from '../di/AppContainer.ets';
import {
  ACCENT, ERROR, INK, INK2, INK3, LINE, META, SUCCESS_FG, SURFACE, SURFACE2, WARNING_FG,
} from '../design/tokens.ets';
import { SubAgentAvatar } from './SubAgentAvatar.ets';
import { Icon } from './ui/Icon.ets';

interface ActivityStripItem {
  run: SubAgentRun;
  identity: SubAgentResolvedPixelIdentity;
  phrase: string;
}

@Component
export struct SubAgentActivityStrip {
  @StorageProp('themeEpoch') themeEpoch: number = 0; // 主题重建订阅(勿删):epoch 递增即重读令牌
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('reduceMotion') reduceMotion: boolean = false;
  @StorageProp('appBackgrounded') appBackgrounded: boolean = false;
  @State items: ActivityStripItem[] = [];
  @State nowMs: number = Date.now();
  // D5-2:结束时刻(>0 时保留真实终态 4s 再自隐)
  @State completedAtMs: number = 0;
  private timer: number = -1;
  private alive: boolean = false;

  aboutToAppear(): void {
    this.alive = true;
    this.refresh();
    this.timer = setInterval((): void => { this.refresh(); }, 1000);
  }

  aboutToDisappear(): void {
    this.alive = false;
    if (this.timer >= 0) {
      clearInterval(this.timer);
      this.timer = -1;
    }
  }

  private toItem(run: SubAgentRun, mgr: SubAgentManager): ActivityStripItem {
    const identity: SubAgentResolvedPixelIdentity = resolveSubAgentPixelIdentity({
      nickname: run.pixelNickname ?? null,
      roleName: run.definition.name,
      rawIdentifier: run.definition.id,
      fallbackIdentity: `run:${run.runId}`,
    });
    const latestTool: string | null = mgr.latestRunningToolName(run.runId);
    const phrase: string = subAgentHumanStatusPhrase(
      run.status,
      run.task.objective,
      latestTool,
      identity.avatarIdentity,
    );
    return { run, identity, phrase };
  }

  private refresh(): void {
    getSubAgentManager().then((mgr: SubAgentManager): void => {
      if (!this.alive) return;
      const next: SubAgentRun[] = mgr.listActive();
      if (next.length > 0) {
        this.completedAtMs = 0;
        this.items = next.map((run: SubAgentRun): ActivityStripItem => this.toItem(run, mgr));
      } else if (this.items.length > 0 && this.completedAtMs === 0) {
        const ended: ActivityStripItem[] = [];
        for (const prev of this.items) {
          const snapshot: SubAgentRun | null = mgr.snapshot(prev.run.runId);
          if (snapshot !== null) ended.push(this.toItem(snapshot, mgr));
        }
        this.items = ended;
        this.completedAtMs = ended.length > 0 ? Date.now() : 0;
      } else if (this.completedAtMs > 0 && Date.now() - this.completedAtMs >= 4000) {
        this.items = [];
        this.completedAtMs = 0;
      }
      this.nowMs = Date.now();
    }).catch((): void => {});
  }

  private elapsed(run: SubAgentRun): string {
    const endMs: number = run.status === 'running' ? this.nowMs : run.updatedAtMs;
    const s: number = Math.max(0, Math.floor((endMs - run.startedAtMs) / 1000));
    if (s < 60) return `${s}s`;
    return `${Math.floor(s / 60)}m${s % 60}s`;
  }

  private statusDotColor(status: string): string {
    if (status === 'completed') return SUCCESS_FG;
    if (status === 'failed' || status === 'timed_out') return ERROR;
    if (status === 'approval_required' || status === 'interrupted' || status === 'cancelled') return WARNING_FG;
    return this.accentColorStore;
  }

  private runningCount(): number {
    let count: number = 0;
    for (const item of this.items) {
      if (item.run.status === 'running') count += 1;
    }
    return count;
  }

  private openSource(run: SubAgentRun): void {
    if (run.parentConversationId.length === 0) return;
    const params: Record<string, string> = {};
    params['conversationId'] = run.parentConversationId;
    router.pushUrl({ url: 'pages/ChatPage', params: params });
  }

  @Builder
  private ActivityCapsule(item: ActivityStripItem): void {
    Row({ space: 8 }) {
      SubAgentAvatar({
        subagentId: item.identity.avatarIdentity,
        name: item.identity.displayName,
        avatarSize: 26,
        status: item.run.status,
      })

      Column({ space: 1 }) {
        Text(item.identity.displayName)
          .fontSize(12)
          .fontWeight(FontWeight.Medium)
          .fontColor(INK)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })

        Row({ space: 4 }) {
          Column()
            .width(5)
            .height(5)
            .borderRadius(3)
            .backgroundColor(this.statusDotColor(item.run.status))
            .opacity(item.run.status === 'running' && !this.reduceMotion && !this.appBackgrounded &&
              this.nowMs % 2000 >= 1000 ? 0.4 : 1)

          Text(item.run.status === 'completed'
            ? item.phrase
            : `${item.phrase} · ${this.elapsed(item.run)}`)
            .fontSize(11)
            .fontColor(INK3)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
        }
        .alignItems(VerticalAlign.Center)
      }
      .alignItems(HorizontalAlign.Start)
      .constraintSize({ maxWidth: this.items.length === 1 ? 220 : 140 })

      if (this.items.length === 1) {
        Icon({ name: 'chevron_right', iconSize: 12, color: INK3 })
      }
    }
    .height(42)
    .padding({ left: 8, right: 10 })
    .backgroundColor(SURFACE)
    .borderRadius(21)
    .border({ width: 0.75, color: LINE })
    .alignItems(VerticalAlign.Center)
    .onClick((): void => { this.openSource(item.run); })
    .accessibilityText(`${item.identity.displayName}，${item.phrase}，点击查看来源会话`)
  }

  build(): void {
    if (this.themeEpoch >= 0 && this.items.length > 0) {
      Row({ space: 6 }) {
        if (this.items.length > 1) {
          Row() {
            Text(`${this.runningCount() > 0 ? this.runningCount() : this.items.length}`)
              .fontSize(META)
              .fontWeight(FontWeight.Medium)
              .fontColor(INK2)
          }
          .width(30)
          .height(30)
          .borderRadius(15)
          .backgroundColor(SURFACE2)
          .border({ width: 0.75, color: LINE })
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
        }

        Scroll() {
          Row({ space: 6 }) {
            ForEach(this.items, (item: ActivityStripItem): void => {
              this.ActivityCapsule(item)
            }, (item: ActivityStripItem): string => `${item.run.runId}-${item.run.status}-${item.phrase}`)
          }
          .alignItems(VerticalAlign.Center)
        }
        .scrollable(ScrollDirection.Horizontal)
        .scrollBar(BarState.Off)
        .layoutWeight(1)
      }
      .width('100%')
      .padding({ left: 16, right: 16, top: 2, bottom: 4 })
      .alignItems(VerticalAlign.Center)
    }
  }
}

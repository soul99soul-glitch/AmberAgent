// ChatStageSession — 折叠屏/宽屏右侧统一联动舞台状态容器（ArkTS V1 @Observed）
//
// 职责：
// - 单一互斥管理右侧舞台内容：persona | tasks | notes | artifacts | recap | run | null
// - 严格遵守克制原则：Agent 新事件永不自动弹开舞台，只通过 markUnseen() 点亮右缘 2×28vp 琥珀缝
// - 支持 expanded (w >= 920) 专属图钉持久化（KV wide_stage_pinned，记住固定类型及 persona 子分段）
// - 处理 compact ↔ medium ↔ expanded 折叠/展开时的无损迁移；仅因图钉常驻的舞台折叠时静默收起

import type { StageMode } from '../../design/adaptive.ets';

export type StageContentKind = 'persona' | 'tasks' | 'notes' | 'artifacts' | 'recap' | 'run';
export type PersonaStageTab = 'tasks' | 'notes' | 'artifacts';
export type StageArtifactSubKind = 'shelf' | 'document' | 'diff';
export type StageRunSubKind = 'subagent' | 'council' | 'tool' | 'sandbox' | 'turn_steps' | '';
export type StageBottomTab = 'chat' | 'tasks' | 'notes';

export interface StageMigrationSnapshot {
  bottomDockTab: StageBottomTab;
  activeArtifactSubKind: StageArtifactSubKind | null;
  recapOpen: boolean;
  activeRunSubKind: StageRunSubKind;
}

export interface StageMigrationResult {
  nextBottomDockTab: StageBottomTab | null;
  clearPinOnlyOverlays: boolean;
  openedStage: StageContentKind | null;
}

function isPinnableStageKind(kind: StageContentKind | null): boolean {
  return kind === 'persona' || kind === 'tasks' || kind === 'notes' || kind === 'artifacts';
}

function parsePersonaTab(raw: string): PersonaStageTab | null {
  if (raw === 'tasks' || raw === 'notes' || raw === 'artifacts') return raw;
  return null;
}

@Observed
export class ChatStageSession {
  content: StageContentKind | null = null;
  openedByUser: boolean = false;
  pinnedOnExpanded: boolean = false;
  pinnedKind: StageContentKind = 'tasks';
  personaTab: PersonaStageTab = 'tasks';
  unseenCount: number = 0;
  unseenTarget: StageContentKind = 'artifacts';
  artifactSubKind: StageArtifactSubKind = 'shelf';
  runSubKind: StageRunSubKind = '';
  lastStageMode: StageMode = 'sheet';
  private pinHydrated: boolean = false;

  isOpen(): boolean {
    return this.content !== null;
  }

  open(kind: StageContentKind, byUser: boolean = true): void {
    this.content = kind;
    this.openedByUser = byUser;
    if (byUser) {
      this.unseenCount = 0;
    }
  }

  openPersona(tab?: PersonaStageTab, byUser: boolean = true): void {
    if (tab !== undefined) {
      this.personaTab = tab;
    }
    if (this.personaTab === 'artifacts') {
      this.artifactSubKind = 'shelf';
    }
    this.open('persona', byUser);
  }

  selectPersonaTab(tab: PersonaStageTab): void {
    this.personaTab = tab;
    this.artifactSubKind = 'shelf';
    this.openedByUser = true;
    this.unseenCount = 0;
  }

  openArtifact(subKind: StageArtifactSubKind, byUser: boolean = true): void {
    this.artifactSubKind = subKind;
    if (this.content === 'persona' && this.personaTab === 'artifacts') {
      this.openedByUser = byUser;
      if (byUser) this.unseenCount = 0;
      return;
    }
    this.open('artifacts', byUser);
  }

  openRun(subKind: StageRunSubKind, byUser: boolean = true): void {
    this.runSubKind = subKind;
    this.open('run', byUser);
  }

  close(): void {
    this.content = null;
    this.openedByUser = false;
    this.artifactSubKind = 'shelf';
    this.runSubKind = '';
  }

  /** 克制通知：永不自动弹开舞台，仅在舞台关闭时点亮右缘琥珀缝。 */
  markUnseen(kind: StageContentKind, countDelta: number = 1): void {
    if (countDelta <= 0) return;
    if (this.isOpen()) return;
    this.unseenTarget = kind;
    this.unseenCount += countDelta;
  }

  clearUnseen(): void {
    this.unseenCount = 0;
  }

  serializePinPreference(): string {
    if (!this.pinnedOnExpanded) return '0';
    if (this.pinnedKind === 'persona') return `persona:${this.personaTab}`;
    if (this.pinnedKind === 'tasks' || this.pinnedKind === 'notes' || this.pinnedKind === 'artifacts') {
      return this.pinnedKind;
    }
    return '1';
  }

  hydratePinned(rawValue: string | null, currentMode: StageMode): boolean {
    if (this.pinHydrated) return false;
    this.pinHydrated = true;
    const clean: string = rawValue !== null ? rawValue.trim() : '';
    let pinned: boolean = false;
    if (clean === '1' || clean === 'true') {
      pinned = true;
      this.pinnedKind = 'tasks';
    } else if (clean === 'persona') {
      pinned = true;
      this.pinnedKind = 'persona';
    } else if (clean.startsWith('persona:')) {
      pinned = true;
      this.pinnedKind = 'persona';
      const parsed: PersonaStageTab | null = parsePersonaTab(clean.substring('persona:'.length));
      if (parsed !== null && this.content !== 'persona') this.personaTab = parsed;
    } else if (clean === 'tasks' || clean === 'notes' || clean === 'artifacts') {
      pinned = true;
      this.pinnedKind = clean;
    }
    this.pinnedOnExpanded = pinned;
    this.lastStageMode = currentMode;
    if (pinned && currentMode === 'inline' && !this.isOpen()) {
      this.open(this.pinnedKind, false);
      return true;
    }
    return false;
  }

  togglePinnedOnExpanded(): boolean {
    this.pinHydrated = true;
    this.pinnedOnExpanded = !this.pinnedOnExpanded;
    this.rememberPinnedContent();
    return this.pinnedOnExpanded;
  }

  rememberPinnedContent(): void {
    if (this.pinnedOnExpanded && this.content !== null && isPinnableStageKind(this.content)) {
      this.pinnedKind = this.content;
    }
  }

  reconcileTransition(nextMode: StageMode, snapshot: StageMigrationSnapshot): StageMigrationResult {
    const prevMode: StageMode = this.lastStageMode;
    this.lastStageMode = nextMode;

    if (prevMode === nextMode) {
      return { nextBottomDockTab: null, clearPinOnlyOverlays: false, openedStage: null };
    }

    // 1. 折叠回 compact（sheet）：用户主动打开的内容无损回退到单屏浮层；仅图钉常驻的静默收起。
    if (nextMode === 'sheet') {
      if (this.content === null) {
        return { nextBottomDockTab: null, clearPinOnlyOverlays: false, openedStage: null };
      }
      const activeKind: StageContentKind = this.content;
      const activeArtifactSub: StageArtifactSubKind = this.artifactSubKind;
      const byUser: boolean = this.openedByUser;
      this.close();

      if (!byUser) {
        return { nextBottomDockTab: 'chat', clearPinOnlyOverlays: true, openedStage: null };
      }
      if (activeKind === 'persona') {
        // 正在人设舞台里预览文档/对比时保留底层预览，其余情况折叠回外屏静默收起，不突兀弹大遮罩。
        const keepArtifactDetail: boolean = activeArtifactSub === 'document' || activeArtifactSub === 'diff';
        return {
          nextBottomDockTab: 'chat',
          clearPinOnlyOverlays: !keepArtifactDetail,
          openedStage: null,
        };
      }
      if (activeKind === 'tasks' || activeKind === 'notes') {
        return { nextBottomDockTab: activeKind, clearPinOnlyOverlays: false, openedStage: null };
      }
      // artifacts / recap / run 对应的底层 session 布尔位仍为 true，切回 sheet 模式后自动无损呈现在原浮层中。
      return { nextBottomDockTab: null, clearPinOnlyOverlays: false, openedStage: null };
    }

    // 2. 从 compact 展开到 medium（overlay）或 expanded（inline）：把已打开的移动端浮层无缝抬升到舞台。
    if (prevMode === 'sheet') {
      if (snapshot.activeRunSubKind !== '') {
        this.openRun(snapshot.activeRunSubKind, true);
        return { nextBottomDockTab: null, clearPinOnlyOverlays: false, openedStage: 'run' };
      }
      if (snapshot.activeArtifactSubKind !== null) {
        const kind: StageContentKind = this.pinnedOnExpanded && this.pinnedKind === 'persona'
          && this.personaTab === 'artifacts' ? 'persona' : 'artifacts';
        this.artifactSubKind = snapshot.activeArtifactSubKind;
        this.open(kind);
        return { nextBottomDockTab: null, clearPinOnlyOverlays: false, openedStage: kind };
      }
      if (snapshot.recapOpen) {
        this.open('recap', true);
        return { nextBottomDockTab: null, clearPinOnlyOverlays: false, openedStage: 'recap' };
      }
      if (snapshot.bottomDockTab === 'tasks' || snapshot.bottomDockTab === 'notes') {
        this.open(snapshot.bottomDockTab, true);
        return { nextBottomDockTab: snapshot.bottomDockTab, clearPinOnlyOverlays: false, openedStage: snapshot.bottomDockTab };
      }
      if (nextMode === 'inline' && this.pinnedOnExpanded) {
        this.open(this.pinnedKind, false);
        const tab: StageBottomTab | null = this.pinnedKind === 'tasks' || this.pinnedKind === 'notes'
          ? this.pinnedKind : null;
        return { nextBottomDockTab: tab, clearPinOnlyOverlays: false, openedStage: this.pinnedKind };
      }
      return { nextBottomDockTab: null, clearPinOnlyOverlays: false, openedStage: null };
    }

    // 3. expanded（inline）↔ medium（overlay）之间切换
    if (prevMode === 'inline' && nextMode === 'overlay') {
      if (this.content !== null && !this.openedByUser) {
        this.close();
        return { nextBottomDockTab: 'chat', clearPinOnlyOverlays: true, openedStage: null };
      }
      return { nextBottomDockTab: null, clearPinOnlyOverlays: false, openedStage: null };
    }

    if (prevMode === 'overlay' && nextMode === 'inline') {
      if (this.content === null && this.pinnedOnExpanded) {
        this.open(this.pinnedKind, false);
        const tab: StageBottomTab | null = this.pinnedKind === 'tasks' || this.pinnedKind === 'notes'
          ? this.pinnedKind : null;
        return { nextBottomDockTab: tab, clearPinOnlyOverlays: false, openedStage: this.pinnedKind };
      }
    }

    return { nextBottomDockTab: null, clearPinOnlyOverlays: false, openedStage: null };
  }
}

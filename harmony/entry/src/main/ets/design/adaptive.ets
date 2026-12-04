// 折叠屏 / 宽屏三档布局引擎（Personal Agent「对谈 + 摊开」融合规格）
//
// 档位（全部按 4vp 取整）：
// - compact:  w < 600          手机单栏壳层 100% 保持原样，stageMode = 'sheet'
// - medium:   600 <= w < 920   近正方形大折叠（~750vp），居中阅读列 + 右侧浮层舞台（stageMode = 'overlay'）
// - expanded: w >= 920         Pura X Max（940×665vp）/ 平板，零重排固定阅读列 + 并排右侧舞台（stageMode = 'inline'）
// - compactHeader: h < 720 && tier !== 'compact'（矮屏横向折叠压缩顶栏为 statusBar + 64vp，省 ~50vp 正文高）
//
// EntryAbility 在 windowSizeChange / foldStatusChange 时写入 AppStorage，页面经 @StorageProp 订阅。

export const WINDOW_WIDTH_VP_KEY: string = 'windowWidthVp';
export const WINDOW_HEIGHT_VP_KEY: string = 'windowHeightVp';
export const FOLD_STATUS_KEY: string = 'foldStatus';
export const FOLD_TICK_KEY: string = 'foldTick';

export type ShellTier = 'compact' | 'medium' | 'expanded';
export type StageMode = 'sheet' | 'overlay' | 'inline';

export interface ShellLayout {
  tier: ShellTier;
  windowWidth: number;
  windowHeight: number;
  readingWidth: number;
  stageMode: StageMode;
  stageWidth: number;
  compactHeader: boolean;
}

export const COMPACT_MAX_WIDTH_VP: number = 600;
export const EXPANDED_MIN_WIDTH_VP: number = 920;
export const COMPACT_HEADER_MAX_HEIGHT_VP: number = 720;
export const WIDE_DRAWER_WIDTH_VP: number = 320;
export const WIDE_STAGE_PINNED_KV_KEY: string = 'wide_stage_pinned';

export function snap4(value: number): number {
  return Math.round(value / 4) * 4;
}

export function resolveShellLayout(w: number, h: number): ShellLayout {
  const safeW: number = Number.isFinite(w) && w > 0 ? Math.round(w) : 0;
  const safeH: number = Number.isFinite(h) && h > 0 ? Math.round(h) : 0;

  if (safeW < COMPACT_MAX_WIDTH_VP) {
    return {
      tier: 'compact',
      windowWidth: safeW,
      windowHeight: safeH,
      readingWidth: safeW,
      stageMode: 'sheet',
      stageWidth: 0,
      compactHeader: false,
    };
  }

  const compactHeader: boolean = safeH > 0 && safeH < COMPACT_HEADER_MAX_HEIGHT_VP;

  if (safeW < EXPANDED_MIN_WIDTH_VP) {
    const readingWidth: number = snap4(Math.min(safeW - 48, 600));
    const stageWidth: number = snap4(Math.min(480, Math.max(380, safeW * 0.58)));
    return {
      tier: 'medium',
      windowWidth: safeW,
      windowHeight: safeH,
      readingWidth,
      stageMode: 'overlay',
      stageWidth,
      compactHeader,
    };
  }

  // expanded (w >= 920): 对话列宽在舞台开/合前后严格不变（940 宽下 560 + 380），
  // 仅靠 translateX 平移实现零重排。
  const readingWidth: number = snap4(Math.min(560, Math.max(480, safeW - 380)));
  const stageWidth: number = Math.max(360, safeW - readingWidth);
  return {
    tier: 'expanded',
    windowWidth: safeW,
    windowHeight: safeH,
    readingWidth,
    stageMode: 'inline',
    stageWidth,
    compactHeader,
  };
}

/** 零重排水平偏移：compact 恒 0；expanded 并排舞台打开时平移至 0；其余保持居中。 */
export function conversationOffsetX(layout: ShellLayout, inlineStageOpen: boolean): number {
  if (layout.tier === 'compact') return 0;
  if (layout.stageMode === 'inline' && inlineStageOpen) return 0;
  return Math.max(0, Math.round((layout.windowWidth - layout.readingWidth) / 2));
}

/** 顶栏正文顶部让位高度：常规 statusBar + 114vp，矮屏紧凑顶栏 statusBar + 64vp。 */
export function headerTopSpacerHeight(statusBarHeight: number, compactHeader: boolean): number {
  const base: number = Number.isFinite(statusBarHeight) && statusBarHeight > 0 ? statusBarHeight : 44;
  return base + (compactHeader ? 64 : 114);
}

/** 顶部窄渐进模糊带高度。 */
export function headerEdgeBlurHeight(statusBarHeight: number, compactHeader: boolean): number {
  const base: number = Number.isFinite(statusBarHeight) && statusBarHeight > 0 ? statusBarHeight : 44;
  return base + (compactHeader ? 52 : 54);
}

/** 对话列内输入框与底栏水平内边距：非 compact 下对齐 readingWidth - 32（左右各 16vp）。 */
export function composerHorizontalPadding(tier: ShellTier): number {
  return tier === 'compact' ? 20 : 16;
}

export function publishWindowSize(widthPx: number, heightPx: number, density: number): void {
  if (widthPx <= 0 || heightPx <= 0 || density <= 0) return;
  AppStorage.setOrCreate<number>(WINDOW_WIDTH_VP_KEY, Math.round(widthPx / density));
  AppStorage.setOrCreate<number>(WINDOW_HEIGHT_VP_KEY, Math.round(heightPx / density));
}

export function publishFoldStatus(status: number): void {
  AppStorage.setOrCreate<number>(FOLD_STATUS_KEY, status);
  AppStorage.setOrCreate<number>(FOLD_TICK_KEY, (AppStorage.get<number>(FOLD_TICK_KEY) ?? 0) + 1);
}

/** @deprecated 保留仅供未清理的旧 ChatListPage 兼容，新代码请使用 resolveShellLayout。 */
export function isTwoPaneWindow(widthVp: number, heightVp: number): boolean {
  return heightVp >= 480 && (widthVp >= 840 || (widthVp >= 600 && widthVp > heightVp));
}

/** @deprecated 保留仅供未清理的旧 ChatListPage 兼容。 */
export function twoPaneListWidth(widthVp: number): number {
  return Math.min(400, Math.max(320, widthVp * 0.3));
}

// persona_medallion — Muse 形象圆章 4 态动效、防抖稳定器与 4x4 Sprite Sheet 切片纯逻辑

export type AmberPersonaMood = 'idle' | 'running' | 'needs_input' | 'blocked';

export type AmberPersonaCanvasPreset = 'fox' | 'crystal';

export const PERSONA_KEYFRAME_COUNT: number = 4;
export const PERSONA_FRAME_INTERVAL_MS: number = 550;
export const PERSONA_SETTLE_DEBOUNCE_MS: number = 400;
export const PERSONA_BLOCKED_DWELL_MS: number = 2000;

export interface AmberPersonaMoodSignals {
  running: boolean;
  awaitingApproval: boolean;
  hasBlockedError: boolean;
}

export const resolveRawPersonaMood = (signals: AmberPersonaMoodSignals): AmberPersonaMood => {
  if (signals.hasBlockedError) return 'blocked';
  if (signals.awaitingApproval) return 'needs_input';
  if (signals.running) return 'running';
  return 'idle';
};

export const shouldFreezeMedallionAnimation = (
  appBackgrounded: boolean,
  reduceMotion: boolean,
  sheetOpen: boolean,
): boolean => appBackgrounded || reduceMotion || sheetOpen;

/**
 * 确定性帧序选择：冻结或不足 2 帧时恒返回第 0 帧；4 帧采用 [0,1,2,3,2,1] 往返呼吸序。
 */
export const computeMedallionFrameIndex = (
  step: number,
  frameCount: number,
  frozen: boolean,
): number => {
  if (frozen || frameCount <= 1) return 0;
  const safeStep: number = Math.max(0, Math.floor(step));
  if (frameCount === 2) return safeStep % 2;
  const cycle: number[] = [];
  for (let i: number = 0; i < frameCount; i++) cycle.push(i);
  for (let i: number = frameCount - 2; i >= 1; i--) cycle.push(i);
  return cycle[safeStep % cycle.length];
};

export interface PersonaMoodUpdate {
  mood: AmberPersonaMood;
  pendingTarget: AmberPersonaMood | null;
  recheckAfterMs: number | null;
}

/**
 * 顶栏形象情绪防抖稳定器：
 * - 普通状态切换（idle / running / needs_input）与进入 blocked 需经过 0.4s 稳定窗口，避免瞬时抖动；
 * - 一旦进入 blocked，至少驻留 2.0s 再回落，确保异常可见但切换对话时可立即 reset。
 */
export class PersonaMoodStabilizer {
  private currentMood: AmberPersonaMood = 'idle';
  private blockedEnteredAtMs: number = -1;
  private candidateMood: AmberPersonaMood | null = null;
  private candidateSinceMs: number = -1;

  reset(initial: AmberPersonaMood = 'idle'): void {
    this.currentMood = initial;
    this.blockedEnteredAtMs = initial === 'blocked' ? 0 : -1;
    this.candidateMood = null;
    this.candidateSinceMs = -1;
  }

  getCurrentMood(): AmberPersonaMood {
    return this.currentMood;
  }

  update(signals: AmberPersonaMoodSignals, nowMs: number): PersonaMoodUpdate {
    const raw: AmberPersonaMood = resolveRawPersonaMood(signals);

    // blocked 最小驻留 2.0s，防止瞬时错误闪屏
    if (this.currentMood === 'blocked' && raw !== 'blocked' && this.blockedEnteredAtMs >= 0) {
      const elapsedDwell: number = Math.max(0, nowMs - this.blockedEnteredAtMs);
      if (elapsedDwell < PERSONA_BLOCKED_DWELL_MS) {
        const remaining: number = PERSONA_BLOCKED_DWELL_MS - elapsedDwell;
        return {
          mood: this.currentMood,
          pendingTarget: raw,
          recheckAfterMs: remaining,
        };
      }
    }

    if (raw === this.currentMood) {
      this.candidateMood = null;
      this.candidateSinceMs = -1;
      return { mood: this.currentMood, pendingTarget: null, recheckAfterMs: null };
    }

    if (this.candidateMood !== raw || this.candidateSinceMs < 0) {
      this.candidateMood = raw;
      this.candidateSinceMs = nowMs;
      return {
        mood: this.currentMood,
        pendingTarget: raw,
        recheckAfterMs: PERSONA_SETTLE_DEBOUNCE_MS,
      };
    }

    const elapsedSettle: number = Math.max(0, nowMs - this.candidateSinceMs);
    if (elapsedSettle < PERSONA_SETTLE_DEBOUNCE_MS) {
      return {
        mood: this.currentMood,
        pendingTarget: raw,
        recheckAfterMs: PERSONA_SETTLE_DEBOUNCE_MS - elapsedSettle,
      };
    }

    this.currentMood = raw;
    this.blockedEnteredAtMs = raw === 'blocked' ? nowMs : -1;
    this.candidateMood = null;
    this.candidateSinceMs = -1;
    return { mood: this.currentMood, pendingTarget: null, recheckAfterMs: null };
  }
}

export interface SpriteSheetLayoutSpec {
  kind: 'quad4x4' | 'static';
  cols: number;
  rows: number;
  cellWidth: number;
  cellHeight: number;
}

export interface SpriteSheetRegion {
  x: number;
  y: number;
  width: number;
  height: number;
}

/**
 * 识别 4x4 Sprite Sheet（每行对应一个情绪态：idle / running / needs_input / blocked，每行 4 帧）。
 * 非方阵或分辨率过小的图片降级为单张静态图。
 */
export const detectPersonaSpriteSheetLayout = (
  imageWidth: number,
  imageHeight: number,
): SpriteSheetLayoutSpec => {
  if (imageWidth < 256 || imageHeight < 256) {
    return { kind: 'static', cols: 1, rows: 1, cellWidth: Math.max(0, imageWidth), cellHeight: Math.max(0, imageHeight) };
  }
  const ratio: number = imageWidth / imageHeight;
  if (ratio < 0.85 || ratio > 1.18) {
    return { kind: 'static', cols: 1, rows: 1, cellWidth: imageWidth, cellHeight: imageHeight };
  }
  const cellWidth: number = Math.floor(imageWidth / 4);
  const cellHeight: number = Math.floor(imageHeight / 4);
  if (cellWidth < 64 || cellHeight < 64) {
    return { kind: 'static', cols: 1, rows: 1, cellWidth: imageWidth, cellHeight: imageHeight };
  }
  return {
    kind: 'quad4x4',
    cols: 4,
    rows: 4,
    cellWidth,
    cellHeight,
  };
};

export const moodRowIndex = (mood: AmberPersonaMood): number => {
  if (mood === 'running') return 1;
  if (mood === 'needs_input') return 2;
  if (mood === 'blocked') return 3;
  return 0;
};

export const spriteSheetRegionForMoodFrame = (
  spec: SpriteSheetLayoutSpec,
  mood: AmberPersonaMood,
  frameIndex: number,
): SpriteSheetRegion => {
  if (spec.kind !== 'quad4x4') {
    return { x: 0, y: 0, width: spec.cellWidth, height: spec.cellHeight };
  }
  const row: number = Math.min(spec.rows - 1, Math.max(0, moodRowIndex(mood)));
  const col: number = Math.max(0, Math.floor(frameIndex)) % Math.max(1, spec.cols);
  return {
    x: col * spec.cellWidth,
    y: row * spec.cellHeight,
    width: spec.cellWidth,
    height: spec.cellHeight,
  };
};

// ===== Muse 风格分状态用户自导 GIF / 动图头像（纯逻辑层） =====

export type PersonaAvatarSlotKey = 'idle' | 'working' | 'handoff' | 'searching';

export type PersonaAvatarActivityKind = 'idle' | 'working' | 'handoff' | 'searching';

export const PERSONA_AVATAR_SLOT_KEYS: PersonaAvatarSlotKey[] = [
  'idle',
  'working',
  'handoff',
  'searching',
];

export const MUSE_IDLE_REST_MIN_MS: number = 6000;
export const MUSE_IDLE_REST_MAX_MS: number = 12000;
export const GIF_MIN_FRAME_DELAY_MS: number = 20;
export const GIF_DEFAULT_FRAME_DELAY_MS: number = 80;
export const GIF_MAX_FRAME_DELAY_MS: number = 2000;
export const PERSONA_STATE_CROSSFADE_MS: number = 150;
const MAX_STATE_AVATAR_FRAME_EDGE_PX: number = 384;

export interface PersonaStateAvatarEntry {
  uri: string;
  fileName: string;
  mimeType: string;
  frameCount: number;
  isAnimated: boolean;
  cycleDurationMs: number;
  updatedAtMs: number;
}

export interface PersonaStateAvatarMap {
  idle?: PersonaStateAvatarEntry;
  working?: PersonaStateAvatarEntry;
  handoff?: PersonaStateAvatarEntry;
  searching?: PersonaStateAvatarEntry;
}

export interface PersonaActivitySignals {
  mood: AmberPersonaMood;
  sending: boolean;
  activeToolName: string;
  crossDeviceActive: boolean;
}

export interface PersonaStateAvatarResolution {
  slot: PersonaAvatarSlotKey;
  entry: PersonaStateAvatarEntry;
  isFallback: boolean;
}

export interface DetectedImageFileType {
  ext: string;
  mimeType: string;
}

export interface AspectPreservingSize {
  width: number;
  height: number;
}

export const createEmptyPersonaStateAvatarMap = (): PersonaStateAvatarMap => ({});

export const clonePersonaStateAvatarEntry = (entry: PersonaStateAvatarEntry): PersonaStateAvatarEntry => ({
  uri: entry.uri,
  fileName: entry.fileName,
  mimeType: entry.mimeType,
  frameCount: entry.frameCount,
  isAnimated: entry.isAnimated,
  cycleDurationMs: entry.cycleDurationMs,
  updatedAtMs: entry.updatedAtMs,
});

export const clonePersonaStateAvatarMap = (source: PersonaStateAvatarMap): PersonaStateAvatarMap => {
  const next: PersonaStateAvatarMap = {};
  if (source.idle !== undefined) next.idle = clonePersonaStateAvatarEntry(source.idle);
  if (source.working !== undefined) next.working = clonePersonaStateAvatarEntry(source.working);
  if (source.handoff !== undefined) next.handoff = clonePersonaStateAvatarEntry(source.handoff);
  if (source.searching !== undefined) next.searching = clonePersonaStateAvatarEntry(source.searching);
  return next;
};

export const getPersonaStateAvatarEntry = (
  map: PersonaStateAvatarMap,
  slot: PersonaAvatarSlotKey,
): PersonaStateAvatarEntry | null => {
  if (slot === 'idle') return map.idle !== undefined && map.idle.uri.trim().length > 0 ? map.idle : null;
  if (slot === 'working') return map.working !== undefined && map.working.uri.trim().length > 0 ? map.working : null;
  if (slot === 'handoff') return map.handoff !== undefined && map.handoff.uri.trim().length > 0 ? map.handoff : null;
  return map.searching !== undefined && map.searching.uri.trim().length > 0 ? map.searching : null;
};

export const withPersonaStateAvatarEntry = (
  map: PersonaStateAvatarMap,
  slot: PersonaAvatarSlotKey,
  entry: PersonaStateAvatarEntry | null,
): PersonaStateAvatarMap => {
  const next: PersonaStateAvatarMap = clonePersonaStateAvatarMap(map);
  const normalized: PersonaStateAvatarEntry | undefined =
    entry !== null && entry.uri.trim().length > 0 ? clonePersonaStateAvatarEntry(entry) : undefined;
  if (slot === 'idle') next.idle = normalized;
  else if (slot === 'working') next.working = normalized;
  else if (slot === 'handoff') next.handoff = normalized;
  else next.searching = normalized;
  return next;
};

export const countConfiguredPersonaStateAvatars = (map: PersonaStateAvatarMap): number => {
  let count: number = 0;
  for (const key of PERSONA_AVATAR_SLOT_KEYS) {
    if (getPersonaStateAvatarEntry(map, key) !== null) count += 1;
  }
  return count;
};

export const hasAnyPersonaStateAvatar = (map: PersonaStateAvatarMap): boolean =>
  countConfiguredPersonaStateAvatars(map) > 0;

interface RawStateAvatarEntryJson {
  uri?: string;
  fileName?: string;
  mimeType?: string;
  frameCount?: number;
  isAnimated?: boolean;
  cycleDurationMs?: number;
  updatedAtMs?: number;
}

interface RawStateAvatarMapJson {
  idle?: RawStateAvatarEntryJson;
  working?: RawStateAvatarEntryJson;
  handoff?: RawStateAvatarEntryJson;
  searching?: RawStateAvatarEntryJson;
}

const normalizeStateAvatarEntry = (raw: RawStateAvatarEntryJson | undefined): PersonaStateAvatarEntry | undefined => {
  if (raw === null || raw === undefined || typeof raw.uri !== 'string') return undefined;
  const uri: string = raw.uri.trim();
  if (!uri.startsWith('file:///')) return undefined;
  const frameCountRaw: number = typeof raw.frameCount === 'number' && Number.isFinite(raw.frameCount)
    ? Math.max(1, Math.floor(raw.frameCount))
    : 1;
  const mimeType: string = typeof raw.mimeType === 'string' && raw.mimeType.trim().length > 0
    ? raw.mimeType.trim().toLowerCase()
    : detectImageFileTypeFromName(uri).mimeType;
  const isAnimated: boolean = raw.isAnimated === true || frameCountRaw > 1;
  const cycleRaw: number = typeof raw.cycleDurationMs === 'number' && Number.isFinite(raw.cycleDurationMs)
    ? Math.max(0, Math.round(raw.cycleDurationMs))
    : (isAnimated ? frameCountRaw * GIF_DEFAULT_FRAME_DELAY_MS : 0);
  const updatedAtMs: number = typeof raw.updatedAtMs === 'number' && Number.isFinite(raw.updatedAtMs)
    ? Math.max(0, Math.floor(raw.updatedAtMs))
    : 0;
  const fileName: string = typeof raw.fileName === 'string' ? raw.fileName.trim() : '';
  return {
    uri,
    fileName,
    mimeType,
    frameCount: frameCountRaw,
    isAnimated,
    cycleDurationMs: cycleRaw,
    updatedAtMs,
  };
};

export const normalizePersonaStateAvatarMap = (raw: PersonaStateAvatarMap | null | undefined): PersonaStateAvatarMap => {
  if (raw === null || raw === undefined) return {};
  const next: PersonaStateAvatarMap = {};
  const idle: PersonaStateAvatarEntry | undefined = normalizeStateAvatarEntry(raw.idle);
  const working: PersonaStateAvatarEntry | undefined = normalizeStateAvatarEntry(raw.working);
  const handoff: PersonaStateAvatarEntry | undefined = normalizeStateAvatarEntry(raw.handoff);
  const searching: PersonaStateAvatarEntry | undefined = normalizeStateAvatarEntry(raw.searching);
  if (idle !== undefined) next.idle = idle;
  if (working !== undefined) next.working = working;
  if (handoff !== undefined) next.handoff = handoff;
  if (searching !== undefined) next.searching = searching;
  return next;
};

export const serializePersonaStateAvatarMap = (map: PersonaStateAvatarMap): string => {
  const clean: PersonaStateAvatarMap = normalizePersonaStateAvatarMap(map);
  if (!hasAnyPersonaStateAvatar(clean)) return '';
  return JSON.stringify(clean);
};

export const parsePersonaStateAvatarMap = (raw: string): PersonaStateAvatarMap => {
  const trimmed: string = raw.trim();
  if (trimmed.length === 0) return {};
  try {
    const parsed = JSON.parse(trimmed) as RawStateAvatarMapJson;
    if (parsed === null || typeof parsed !== 'object') return {};
    const next: PersonaStateAvatarMap = {};
    const idle: PersonaStateAvatarEntry | undefined = normalizeStateAvatarEntry(parsed.idle);
    const working: PersonaStateAvatarEntry | undefined = normalizeStateAvatarEntry(parsed.working);
    const handoff: PersonaStateAvatarEntry | undefined = normalizeStateAvatarEntry(parsed.handoff);
    const searching: PersonaStateAvatarEntry | undefined = normalizeStateAvatarEntry(parsed.searching);
    if (idle !== undefined) next.idle = idle;
    if (working !== undefined) next.working = working;
    if (handoff !== undefined) next.handoff = handoff;
    if (searching !== undefined) next.searching = searching;
    return next;
  } catch (_e) {
    return {};
  }
};

export const detectImageFileTypeFromName = (nameOrUri: string): DetectedImageFileType => {
  const clean: string = nameOrUri.split('?')[0].split('#')[0].trim().toLowerCase();
  if (clean.endsWith('.gif')) return { ext: 'gif', mimeType: 'image/gif' };
  if (clean.endsWith('.webp')) return { ext: 'webp', mimeType: 'image/webp' };
  if (clean.endsWith('.png')) return { ext: 'png', mimeType: 'image/png' };
  if (clean.endsWith('.jpg') || clean.endsWith('.jpeg')) return { ext: 'jpg', mimeType: 'image/jpeg' };
  return { ext: 'png', mimeType: 'image/png' };
};

export const detectImageFileTypeFromHeader = (
  headerBytes: Uint8Array,
  fallbackNameOrUri: string = '',
): DetectedImageFileType => {
  // GIF87a / GIF89a
  if (
    headerBytes.length >= 6 &&
    headerBytes[0] === 0x47 &&
    headerBytes[1] === 0x49 &&
    headerBytes[2] === 0x46 &&
    headerBytes[3] === 0x38 &&
    (headerBytes[4] === 0x37 || headerBytes[4] === 0x39) &&
    headerBytes[5] === 0x61
  ) {
    return { ext: 'gif', mimeType: 'image/gif' };
  }
  // RIFF....WEBP
  if (
    headerBytes.length >= 12 &&
    headerBytes[0] === 0x52 &&
    headerBytes[1] === 0x49 &&
    headerBytes[2] === 0x46 &&
    headerBytes[3] === 0x46 &&
    headerBytes[8] === 0x57 &&
    headerBytes[9] === 0x45 &&
    headerBytes[10] === 0x42 &&
    headerBytes[11] === 0x50
  ) {
    return { ext: 'webp', mimeType: 'image/webp' };
  }
  // PNG
  if (
    headerBytes.length >= 8 &&
    headerBytes[0] === 0x89 &&
    headerBytes[1] === 0x50 &&
    headerBytes[2] === 0x4e &&
    headerBytes[3] === 0x47
  ) {
    return { ext: 'png', mimeType: 'image/png' };
  }
  // JPEG
  if (
    headerBytes.length >= 3 &&
    headerBytes[0] === 0xff &&
    headerBytes[1] === 0xd8 &&
    headerBytes[2] === 0xff
  ) {
    return { ext: 'jpg', mimeType: 'image/jpeg' };
  }
  return detectImageFileTypeFromName(fallbackNameOrUri);
};

const HANDOFF_EXACT_TOOLS: string[] = [
  'handoff_to_device',
  'delegate_to',
  'relay_send_to_device',
  'relay_send_file',
  'device_send_file',
  'device_call',
  'device_screen_snapshot',
  'device_screen_record',
  'device_list',
  'amber_drop_send',
  'mac_run_task',
  'remote_exec',
];

const SEARCHING_EXACT_TOOLS: string[] = [
  'search_web',
  'web_search',
  'scrape_web',
  'search_sources_status',
  'search_strategy_explain',
  'deepread',
  'memory_search',
  'memory_query',
  'memory_read',
  'memory_explore',
  'memory_recent',
  'memory_briefing',
  'read_file',
  'file_search',
  'code_search',
  'find_files',
  'list_files',
  'grep',
  'glob',
  'feishu_docs_search',
  'feishu_docs_read',
  'wm_find',
  'wm_read_page',
  'wm_extract',
  'wm_visual_read',
  'mail_search',
  'calendar_search',
  'weather_read',
];

/**
 * 将当前运行中的工具名归类为形象活动槽位：
 * - 跨端接力/远端委派/传文件/看屏 → handoff
 * - 搜索/记忆检索/读文件/邮件日历检索 → searching
 * - 其他工具执行 → working
 */
export const classifyPersonaActivityFromToolName = (toolName: string): PersonaAvatarActivityKind | null => {
  const normalized: string = toolName.trim().toLowerCase();
  if (normalized.length === 0) return null;
  if (
    HANDOFF_EXACT_TOOLS.indexOf(normalized) >= 0 ||
    normalized.startsWith('handoff_') ||
    normalized.startsWith('relay_') ||
    normalized.startsWith('device_') ||
    normalized.startsWith('cross_device_') ||
    normalized.startsWith('amber_drop') ||
    normalized.indexOf('handoff') >= 0 ||
    normalized.indexOf('delegate_to') >= 0
  ) {
    return 'handoff';
  }
  if (
    SEARCHING_EXACT_TOOLS.indexOf(normalized) >= 0 ||
    normalized.startsWith('search_') ||
    normalized.endsWith('_search') ||
    normalized.indexOf('_search_') >= 0 ||
    normalized.startsWith('find_') ||
    normalized.endsWith('_find') ||
    normalized.startsWith('query_') ||
    normalized.endsWith('_query') ||
    normalized.startsWith('memory_') ||
    normalized.indexOf('grep') >= 0 ||
    normalized.indexOf('glob') >= 0 ||
    normalized.indexOf('lookup') >= 0 ||
    normalized === 'search'
  ) {
    return 'searching';
  }
  return 'working';
};

/**
 * 综合当前情绪、工具调用与跨端接力态，解析形象圆章应表现的语义活动态。
 */
export const resolvePersonaAvatarActivity = (signals: PersonaActivitySignals): PersonaAvatarActivityKind => {
  if (signals.crossDeviceActive) return 'handoff';
  if (signals.mood === 'needs_input' || signals.mood === 'blocked') return 'idle';
  if (signals.mood === 'running' || signals.sending) {
    const toolKind: PersonaAvatarActivityKind | null = classifyPersonaActivityFromToolName(signals.activeToolName);
    if (toolKind !== null) return toolKind;
    return 'working';
  }
  return 'idle';
};

/**
 * 根据语义活动态与情绪态解析应展示的用户自定义分状态头像（带确定性回退链）：
 * - handoff → handoff → working → idle
 * - searching → searching → working → idle
 * - working → working → idle
 * - idle / needs_input / blocked → idle → working
 */
export const resolveCustomStateAvatar = (
  map: PersonaStateAvatarMap,
  activity: PersonaAvatarActivityKind,
  mood: AmberPersonaMood,
): PersonaStateAvatarResolution | null => {
  if (!hasAnyPersonaStateAvatar(map)) return null;
  let order: PersonaAvatarSlotKey[];
  let preferred: PersonaAvatarSlotKey;
  if (mood === 'needs_input' || mood === 'blocked') {
    preferred = 'idle';
    order = ['idle', 'working'];
  } else if (activity === 'handoff') {
    preferred = 'handoff';
    order = ['handoff', 'working', 'idle'];
  } else if (activity === 'searching') {
    preferred = 'searching';
    order = ['searching', 'working', 'idle'];
  } else if (activity === 'working') {
    preferred = 'working';
    order = ['working', 'idle'];
  } else {
    preferred = 'idle';
    order = ['idle', 'working'];
  }
  for (const key of order) {
    const entry: PersonaStateAvatarEntry | null = getPersonaStateAvatarEntry(map, key);
    if (entry !== null) {
      return {
        slot: key,
        entry,
        isFallback: key !== preferred,
      };
    }
  }
  return null;
};

/**
 * 判断当前是否走 Muse 待机「静息首帧 + 6–12s 播一次完整循环」节律。
 * - idle / needs_input / blocked：静息节律（避免待机无限机械循环）
 * - working / handoff / searching：连续流畅循环
 */
export const shouldUseMuseIdleRhythm = (
  activity: PersonaAvatarActivityKind,
  mood: AmberPersonaMood,
): boolean => mood === 'needs_input' || mood === 'blocked' || activity === 'idle';

/**
 * 保留 GIF 真实可变帧间隔（如 40–500ms），绝不强制拉长到 >=300ms。
 */
export const normalizeGifFrameDelayMs = (rawDelayMs: number): number => {
  if (!Number.isFinite(rawDelayMs) || rawDelayMs <= 0) return GIF_DEFAULT_FRAME_DELAY_MS;
  const rounded: number = Math.round(rawDelayMs);
  if (rounded < GIF_MIN_FRAME_DELAY_MS) return GIF_MIN_FRAME_DELAY_MS;
  if (rounded > GIF_MAX_FRAME_DELAY_MS) return GIF_MAX_FRAME_DELAY_MS;
  return rounded;
};

/**
 * 计算单次完整循环时长（毫秒）。
 */
export const computeGifCycleDurationMs = (
  delayTimeListMs: number[],
  frameCount: number,
): number => {
  const safeFrames: number = Math.max(0, Math.floor(frameCount));
  if (safeFrames <= 1 && delayTimeListMs.length <= 1) return 0;
  let total: number = 0;
  if (delayTimeListMs.length > 0) {
    const len: number = safeFrames > 0 ? Math.min(safeFrames, delayTimeListMs.length) : delayTimeListMs.length;
    for (let i: number = 0; i < len; i++) {
      total += normalizeGifFrameDelayMs(delayTimeListMs[i]);
    }
    if (safeFrames > delayTimeListMs.length) {
      total += (safeFrames - delayTimeListMs.length) * GIF_DEFAULT_FRAME_DELAY_MS;
    }
  } else {
    total = safeFrames * GIF_DEFAULT_FRAME_DELAY_MS;
  }
  return total;
};

/**
 * Muse 待机静息间隔（6–12s 随机分布，确定性由调用方传入 randomUnit ∈ [0,1]）。
 */
export const computeNextMuseIdleRestMs = (randomUnit: number): number => {
  const clamped: number = Number.isFinite(randomUnit) ? Math.min(1, Math.max(0, randomUnit)) : 0.5;
  return Math.round(MUSE_IDLE_REST_MIN_MS + clamped * (MUSE_IDLE_REST_MAX_MS - MUSE_IDLE_REST_MIN_MS));
};

/**
 * 短边尽量贴合头像尺寸，长边也受限，避免极端宽高比占用过多内存。
 */
export const computeAspectPreservingDecodeSize = (
  srcWidth: number,
  srcHeight: number,
  targetMinSidePx: number,
): AspectPreservingSize => {
  const w: number = Math.max(1, Math.round(srcWidth));
  const h: number = Math.max(1, Math.round(srcHeight));
  const target: number = Math.max(32, Math.round(targetMinSidePx));
  const scale: number = Math.min(1, target / Math.min(w, h), MAX_STATE_AVATAR_FRAME_EDGE_PX / Math.max(w, h));
  return {
    width: Math.max(1, Math.round(w * scale)),
    height: Math.max(1, Math.round(h * scale)),
  };
};

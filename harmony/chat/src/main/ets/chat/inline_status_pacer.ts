// inline_status_pacer — 单行工作状态 3s leading + trailing 节流状态机（纯 ArkTS，零 SDK 依赖）
// 对齐 Android ChatListIndicators.kt InlineStatusPacerState（InlineStatusMinUpdateIntervalMs = 3_000L）。

export const INLINE_STATUS_MIN_UPDATE_INTERVAL_MS: number = 3000;

export interface InlineStatusPacerState {
  isActive: boolean;
  displayedText: string | null;
  lastDisplayedAtMs: number | null;
  pendingText: string | null;
}

export const INITIAL_INLINE_STATUS_PACER_STATE: InlineStatusPacerState = {
  isActive: false,
  displayedText: null,
  lastDisplayedAtMs: null,
  pendingText: null,
};

const makeState = (
  isActive: boolean,
  displayedText: string | null,
  lastDisplayedAtMs: number | null,
  pendingText: string | null,
): InlineStatusPacerState => ({
  isActive,
  displayedText,
  lastDisplayedAtMs,
  pendingText,
});

/**
 * Pure leading + trailing throttle transition for single-line inline status updates:
 * - First status of an active turn displays immediately (0ms delay).
 * - Rapid updates arriving within `minIntervalMs` (default 3000ms) coalesce to the latest status
 *   without resetting the dwell clock, then commit once the dwell window expires.
 * - Oscillating back to the currently displayed status cancels any stale pending update.
 * - Mid-turn empty/blank status holds current text and clears stale pending instead of flickering.
 * - Terminal / stopped (`active = false`) clears displayed/pending state and dwell clock immediately.
 */
export const reduceInlineStatusInput = (
  state: InlineStatusPacerState,
  active: boolean,
  rawStatus: string | null | undefined,
  fallbackStatus: string,
  nowMs: number,
  minIntervalMs: number = INLINE_STATUS_MIN_UPDATE_INTERVAL_MS,
): InlineStatusPacerState => {
  const trimmedRaw: string = typeof rawStatus === 'string' ? rawStatus.trim() : '';
  const normalizedRaw: string | null = trimmedRaw.length > 0 ? trimmedRaw : null;
  const trimmedFallback: string = fallbackStatus.trim();
  const normalizedFallback: string = trimmedFallback.length > 0 ? trimmedFallback : fallbackStatus;
  const clampedMinIntervalMs: number = Math.max(0, minIntervalMs);

  if (!active) {
    if (!state.isActive && state.displayedText === null && state.lastDisplayedAtMs === null && state.pendingText === null) {
      return state;
    }
    return INITIAL_INLINE_STATUS_PACER_STATE;
  }

  if (!state.isActive || state.displayedText === null) {
    const initial: string | null = normalizedRaw !== null
      ? normalizedRaw
      : (normalizedFallback.length > 0 ? normalizedFallback : null);
    if (initial === null) {
      return makeState(true, null, null, null);
    }
    return makeState(true, initial, nowMs, null);
  }

  if (normalizedRaw === null) {
    return state.pendingText === null
      ? state
      : makeState(true, state.displayedText, state.lastDisplayedAtMs, null);
  }

  if (normalizedRaw === state.displayedText) {
    return state.pendingText === null
      ? state
      : makeState(true, state.displayedText, state.lastDisplayedAtMs, null);
  }

  const elapsedMs: number = state.lastDisplayedAtMs === null
    ? clampedMinIntervalMs
    : Math.max(0, nowMs - state.lastDisplayedAtMs);
  if (elapsedMs >= clampedMinIntervalMs) {
    return makeState(true, normalizedRaw, nowMs, null);
  }
  if (state.pendingText === normalizedRaw) {
    return state;
  }
  return makeState(true, state.displayedText, state.lastDisplayedAtMs, normalizedRaw);
};

export const nextInlineStatusUpdateDelayMs = (
  state: InlineStatusPacerState,
  nowMs: number,
  minIntervalMs: number = INLINE_STATUS_MIN_UPDATE_INTERVAL_MS,
): number | null => {
  if (!state.isActive) return null;
  if (state.pendingText === null || state.pendingText === state.displayedText) return null;
  const clampedMinIntervalMs: number = Math.max(0, minIntervalMs);
  if (state.lastDisplayedAtMs === null) return 0;
  const elapsedMs: number = Math.max(0, nowMs - state.lastDisplayedAtMs);
  return Math.max(0, clampedMinIntervalMs - elapsedMs);
};

export const reduceInlineStatusTimerElapsed = (
  state: InlineStatusPacerState,
  nowMs: number,
  minIntervalMs: number = INLINE_STATUS_MIN_UPDATE_INTERVAL_MS,
): InlineStatusPacerState => {
  if (!state.isActive) {
    return state.pendingText === null
      ? state
      : makeState(false, state.displayedText, state.lastDisplayedAtMs, null);
  }
  if (state.pendingText === null) return state;
  if (state.pendingText === state.displayedText) {
    return makeState(true, state.displayedText, state.lastDisplayedAtMs, null);
  }
  const remainingMs: number | null = nextInlineStatusUpdateDelayMs(state, nowMs, minIntervalMs);
  if (remainingMs === null) {
    return makeState(true, state.displayedText, state.lastDisplayedAtMs, null);
  }
  if (remainingMs > 0) return state;
  return makeState(true, state.pendingText, nowMs, null);
};

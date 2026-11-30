import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  INLINE_STATUS_MIN_UPDATE_INTERVAL_MS,
  INITIAL_INLINE_STATUS_PACER_STATE,
  nextInlineStatusUpdateDelayMs,
  reduceInlineStatusInput,
  reduceInlineStatusTimerElapsed,
} from '../main/ets/chat/inline_status_pacer.ts';
import type { InlineStatusPacerState } from '../main/ets/chat/inline_status_pacer.ts';

test('inline status pacer uses 3000ms minimum dwell interval with leading + trailing throttling', () => {
  assert.equal(INLINE_STATUS_MIN_UPDATE_INTERVAL_MS, 3000);

  const fallback = '正在思考';
  let state: InlineStatusPacerState = INITIAL_INLINE_STATUS_PACER_STATE;

  // Leading edge: first active status displays immediately (0ms delay)
  state = reduceInlineStatusInput(state, true, '正在思考', fallback, 10_000);
  assert.equal(state.isActive, true);
  assert.equal(state.displayedText, '正在思考');
  assert.equal(state.lastDisplayedAtMs, 10_000);
  assert.equal(state.pendingText, null);
  assert.equal(nextInlineStatusUpdateDelayMs(state, 10_000), null);

  // Rapid burst inside 3000ms window coalesces to latest status without resetting deadline
  state = reduceInlineStatusInput(state, true, '正在搜索「资料」…', fallback, 10_400);
  assert.equal(state.displayedText, '正在思考');
  assert.equal(state.pendingText, '正在搜索「资料」…');
  assert.equal(nextInlineStatusUpdateDelayMs(state, 10_400), 2600);

  state = reduceInlineStatusInput(state, true, '正在阅读网页内容…', fallback, 11_200);
  assert.equal(state.displayedText, '正在思考');
  assert.equal(state.pendingText, '正在阅读网页内容…');
  assert.equal(state.lastDisplayedAtMs, 10_000);
  // Must NOT switch early at old 1200ms threshold
  assert.equal(nextInlineStatusUpdateDelayMs(state, 11_200), 1800);

  state = reduceInlineStatusTimerElapsed(state, 12_000);
  assert.equal(state.displayedText, '正在思考');
  assert.equal(state.pendingText, '正在阅读网页内容…');
  assert.equal(nextInlineStatusUpdateDelayMs(state, 12_000), 1000);

  // Trailing edge commits latest coalesced status once 3000ms window expires
  state = reduceInlineStatusTimerElapsed(state, 13_000);
  assert.equal(state.displayedText, '正在阅读网页内容…');
  assert.equal(state.lastDisplayedAtMs, 13_000);
  assert.equal(state.pendingText, null);
  assert.equal(nextInlineStatusUpdateDelayMs(state, 13_000), null);

  // Subsequent update after >= 3000ms idle commits immediately
  state = reduceInlineStatusInput(state, true, '正在回复', fallback, 16_200);
  assert.equal(state.displayedText, '正在回复');
  assert.equal(state.lastDisplayedAtMs, 16_200);
  assert.equal(state.pendingText, null);
  assert.equal(nextInlineStatusUpdateDelayMs(state, 16_200), null);
});

test('oscillating back to displayed status and mid-turn blank status cancel stale pending updates', () => {
  const fallback = '正在思考';
  let state: InlineStatusPacerState = reduceInlineStatusInput(
    INITIAL_INLINE_STATUS_PACER_STATE, true, '正在思考', fallback, 100,
  );
  state = reduceInlineStatusInput(state, true, '正在查资料…', fallback, 300);
  assert.equal(state.pendingText, '正在查资料…');

  // Returning to currently displayed text cancels pending transition
  state = reduceInlineStatusInput(state, true, '正在思考', fallback, 450);
  assert.equal(state.displayedText, '正在思考');
  assert.equal(state.pendingText, null);
  assert.equal(nextInlineStatusUpdateDelayMs(state, 450), null);

  // Late timer fire must never revive the stale status
  state = reduceInlineStatusTimerElapsed(state, 3500);
  assert.equal(state.displayedText, '正在思考');
  assert.equal(state.pendingText, null);

  // Mid-turn blank status holds current displayed text and clears stale pending
  state = reduceInlineStatusInput(state, true, '正在帮你查资料', fallback, 3600);
  assert.equal(state.displayedText, '正在帮你查资料');
  state = reduceInlineStatusInput(state, true, '正在整理回复', fallback, 3800);
  assert.equal(state.pendingText, '正在整理回复');
  state = reduceInlineStatusInput(state, true, '   ', fallback, 3900);
  assert.equal(state.displayedText, '正在帮你查资料');
  assert.equal(state.pendingText, null);
  assert.equal(nextInlineStatusUpdateDelayMs(state, 3900), null);
});

test('terminal or stop immediately clears state and resets dwell clock for next turn', () => {
  const fallback = '正在思考';
  let state: InlineStatusPacerState = reduceInlineStatusInput(
    INITIAL_INLINE_STATUS_PACER_STATE, true, '正在思考', fallback, 5000,
  );
  state = reduceInlineStatusInput(state, true, '正在查资料…', fallback, 5500);
  assert.equal(state.pendingText, '正在查资料…');

  // Terminal / stop clears everything immediately
  state = reduceInlineStatusInput(state, false, '', fallback, 5600);
  assert.equal(state.isActive, false);
  assert.equal(state.displayedText, null);
  assert.equal(state.lastDisplayedAtMs, null);
  assert.equal(state.pendingText, null);
  assert.equal(nextInlineStatusUpdateDelayMs(state, 5600), null);

  // Stale timer after stop is a no-op
  state = reduceInlineStatusTimerElapsed(state, 9000);
  assert.equal(state.isActive, false);
  assert.equal(state.displayedText, null);

  // Next turn displays immediately (0ms) even right after previous turn ended
  state = reduceInlineStatusInput(state, true, '新一轮思考', fallback, 5700);
  assert.equal(state.isActive, true);
  assert.equal(state.displayedText, '新一轮思考');
  assert.equal(state.lastDisplayedAtMs, 5700);
  assert.equal(state.pendingText, null);
});

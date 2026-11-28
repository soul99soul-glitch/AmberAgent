import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { AbortSignalLike } from '@amber/deepread-domain';
import {
  buildPersonaStatusPrompt, cleanPersonaStatus, makeAssistantMessage, makeUserMessage, PersonaStatusRequest,
} from '../main/ets/index.ts';

test('status prompt keeps recent turns and the original interjection within a small context', () => {
  const prompt = buildPersonaStatusPrompt('赵大哥', '甲'.repeat(300) + '乙', [
    makeUserMessage('过早的消息'), makeAssistantMessage('过早的回复'),
    makeUserMessage('聊聊点茶'), makeAssistantMessage('来挨着坐'),
    makeUserMessage('赵大哥赵大哥'),
  ], '哄我', true);
  assert.match(prompt, /角色：赵大哥/);
  assert.match(prompt, /人设：甲{300}\n/);
  assert.match(prompt, /中途追加：哄我$/);
  assert.match(prompt, /user: 赵大哥赵大哥/);
  assert.doesNotMatch(prompt, /乙|过早的消息/);
  assert.match(buildPersonaStatusPrompt('Amber', '', [], 'hello', false), /最新消息：hello$/);
});

test('status cleanup accepts plain short phrases and discards structured or multiline output', () => {
  assert.equal(cleanPersonaStatus(' \n「在哄着呢」。\n'), '在哄着呢');
  assert.equal(cleanPersonaStatus('"Taking a look."'), 'Taking a look');
  for (const invalid of ['', '嗯', '真的正在认真地想着呢', '先抱抱\n再说', '<think>在哄着呢</think>',
    '{"status":"在哄着呢"}', 'null', 'thinking', 'This is much too long to display']) {
    assert.equal(cleanPersonaStatus(invalid), '', invalid);
  }
});

function controlledStatus(timeoutMs = 1000, debounceMs = 10) {
  const requests: Array<{ prompt: string; signal: AbortSignalLike; resolve: (raw: string) => void }> = [];
  const changes: string[] = [];
  const status = new PersonaStatusRequest(() => new AbortController(), (prompt, signal) =>
    new Promise<string>((resolve) => { requests.push({ prompt, signal, resolve }); }),
    () => { changes.push(status.headline); }, timeoutMs, debounceMs);
  return { requests, changes, status };
}

const delay = (ms: number): Promise<void> => new Promise((resolve) => setTimeout(resolve, ms));

test('the newest interjection aborts and supersedes pending work without a blank frame', async () => {
  const { status, requests, changes } = controlledStatus();
  status.refresh('赵大哥赵大哥', false);
  await delay(5);
  requests[0].resolve('听着呢');
  await Promise.resolve();
  status.refresh('先等一下', true);
  await delay(20);
  status.refresh('哄我', true);
  assert.equal(requests[1].signal.aborted, true);
  assert.equal(status.headline, '听着呢');
  requests[1].resolve('等着呢');
  await delay(20);
  assert.equal(requests[2].prompt, '哄我');
  requests[2].resolve('在哄着呢');
  await Promise.resolve();
  assert.deepEqual(changes, ['听着呢', '在哄着呢']);
  status.dispose();
});

test('failures and timeouts silently return to the default status and discard late results', async () => {
  let signal: AbortSignalLike | null = null;
  let finishLate: (text: string) => void = () => {};
  const status = new PersonaStatusRequest(() => new AbortController(), async (prompt, nextSignal) => {
    if (prompt === 'offline') throw new Error('offline');
    if (prompt === 'ok') return '在听呢';
    signal = nextSignal;
    return new Promise<string>((resolve) => { finishLate = resolve; });
  }, () => {}, 25, 0);
  status.refresh('ok', false);
  await delay(5);
  assert.equal(status.headline, '在听呢');
  status.refresh('offline', true);
  await delay(5);
  assert.equal(status.headline, '');
  status.refresh('slow', false);
  await delay(45);
  assert.equal((signal as AbortSignalLike | null)?.aborted, true);
  finishLate('来晚了');
  await Promise.resolve();
  assert.equal(status.headline, '');
});

test('active tools hide a pending replan status and the first new reply cancels it', async () => {
  const { status, requests } = controlledStatus();
  status.refresh('initial', false);
  await delay(5);
  status.setStage('executing_tools');
  assert.equal(requests[0].signal.aborted, true);
  status.refresh('哄我', true);
  await delay(20);
  requests[1].resolve('在哄着呢');
  await Promise.resolve();
  assert.equal(status.headline, '');
  status.setStage('thinking');
  assert.equal(status.headline, '在哄着呢');
  status.setStage('streaming');
  assert.equal(status.headline, '');
  status.refresh('再抱抱我', true);
  await delay(20);
  status.dispose();
  assert.equal(requests[2].signal.aborted, true);
});

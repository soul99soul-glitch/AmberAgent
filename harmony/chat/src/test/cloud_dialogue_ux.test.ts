import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  formatAssistantSenderLabel,
  formatTargetModelPillLabel,
  isMacExecutorKind,
  makeAssistantMessage,
  makeUIMessage,
  resolveAssistantMessageSource,
  resolveCloudComposerPlaceholder,
  sortCloudDialogueEventsAscending,
} from '../main/ets/index.ts';

test('formatAssistantSenderLabel tags local, cloud, and Mac assistant replies per unified UX spec', () => {
  const localMsg = makeAssistantMessage('本机回复');
  const cloudMsg = makeUIMessage('assistant', [{ type: 'text', text: '云端回复', metadata: null }], {
    id: 'cloud-reply-1',
    modelId: 'cloud-gateway',
  });
  const macMsg = makeUIMessage('assistant', [{ type: 'text', text: 'Mac 回复', metadata: null }], {
    id: 'cloud-reply-2',
    modelId: 'mac-gateway',
  });
  const legacyCloudMsg = makeUIMessage('assistant', [{ type: 'text', text: '旧云端消息', metadata: null }], {
    id: 'cloud-result-9',
    modelId: null,
  });

  assert.equal(resolveAssistantMessageSource(localMsg), 'local');
  assert.equal(resolveAssistantMessageSource(cloudMsg), 'cloud');
  assert.equal(resolveAssistantMessageSource(macMsg), 'mac');
  assert.equal(resolveAssistantMessageSource(legacyCloudMsg), 'cloud');

  assert.equal(formatAssistantSenderLabel('赵匡胤', localMsg), '赵匡胤');
  assert.equal(formatAssistantSenderLabel('赵匡胤', cloudMsg), '赵匡胤·云端');
  assert.equal(formatAssistantSenderLabel('赵匡胤', macMsg), '赵匡胤·Mac');
  assert.equal(formatAssistantSenderLabel('   ', cloudMsg), 'Amber·云端');
  assert.equal(formatAssistantSenderLabel('', macMsg), 'Amber·Mac');
  assert.equal(formatAssistantSenderLabel('', localMsg), 'Amber');
});

test('resolveCloudComposerPlaceholder returns concise non-truncated placeholders for local, cloud, and Mac', () => {
  assert.equal(resolveCloudComposerPlaceholder('local', false), '输入消息…');
  assert.equal(resolveCloudComposerPlaceholder('cloud', false), '发消息给 云端...');
  assert.equal(resolveCloudComposerPlaceholder('mac', false), '发消息给 Mac...');
  assert.equal(resolveCloudComposerPlaceholder('cloud', true), '补充给 云端任务...');
  assert.equal(resolveCloudComposerPlaceholder('mac', true), '补充给 Mac任务...');
});

test('formatTargetModelPillLabel binds model capsule display to execution target without leaking local model', () => {
  assert.equal(formatTargetModelPillLabel('local', 'OpenAI / gpt-5', 'claude-sonnet-4', false), 'gpt-5');
  assert.equal(formatTargetModelPillLabel('local', '', 'claude-sonnet-4', false), '选择模型');

  assert.equal(formatTargetModelPillLabel('cloud', 'OpenAI / gpt-5', '', true), '云端模型…');
  assert.equal(formatTargetModelPillLabel('cloud', 'OpenAI / gpt-5', '', false), '未配置云端模型');
  assert.equal(formatTargetModelPillLabel('cloud', 'OpenAI / gpt-5', 'anthropic/claude-sonnet-4', false), 'claude-sonnet-4');

  assert.equal(formatTargetModelPillLabel('mac', 'OpenAI / gpt-5', 'claude-sonnet-4', false), 'Mac 端模型');
  assert.equal(formatTargetModelPillLabel('mac', 'OpenAI / gpt-5', 'claude-sonnet-4', false, 'openai/gpt-5.4'), 'gpt-5.4');
});

test('sortCloudDialogueEventsAscending enforces strict chronological seq order and isMacExecutorKind classifies executors', () => {
  const ordered = sortCloudDialogueEventsAscending([
    { id: 'e3', seq: 12, kind: 'assistant_reply', role: 'assistant', text: '第三条' },
    { id: 'e1', seq: 10, kind: 'assistant_reply', role: 'assistant', text: '第一条' },
    { id: 'e2', seq: 11, kind: 'assistant_reply', role: 'assistant', text: '第二条' },
  ]);
  assert.deepEqual(ordered.map((e) => e.id), ['e1', 'e2', 'e3']);

  assert.equal(isMacExecutorKind('mac'), true);
  assert.equal(isMacExecutorKind('mac_gateway'), true);
  assert.equal(isMacExecutorKind('cloud'), false);
  assert.equal(isMacExecutorKind(undefined), false);
});

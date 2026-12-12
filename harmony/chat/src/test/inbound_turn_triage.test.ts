import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import {
  classifyInboundTurnFastLocal,
  triageInboundTurn,
  resolveLiveInterjection,
  buildFastInterjectionPrompt,
  parseFastInterjectionResponse,
  normalizeProviderMessages,
  withInterjectionMetadata,
  readInterjectionKind,
} from '../main/ets/chat/inbound_turn_triage.ts';
import type { ActiveTaskStatusSummary } from '../main/ets/chat/inbound_turn_triage.ts';
import { makeAssistantMessage, makeUIMessage, makeUserMessage, toText } from '../main/ets/chat/message.ts';

const sampleSummary = (overrides: Partial<ActiveTaskStatusSummary> = {}): ActiveTaskStatusSummary => ({
  taskId: 'task-1',
  title: '排查构建失败',
  phase: 'executing_tools',
  stageText: '正在执行 file_search',
  activeToolName: 'file_search',
  elapsedSeconds: 18,
  activeTaskCount: 1,
  ...overrides,
});

describe('inbound_turn_triage 快通道分流与回退', () => {
  it('明确停止与显式独立新任务前缀走零延迟本地快通道，不触发辅助请求', async () => {
    let llmCalls = 0;
    const classifier = {
      classify: async (): Promise<string> => {
        llmCalls++;
        return '{"route":"steer","reply":"不应被调用"}';
      },
    };

    const stopOne = await resolveLiveInterjection({
      rawText: '先停一下！',
      hasAttachments: false,
      summary: sampleSummary(),
      classifier,
    });
    assert.equal(stopOne.route, 'stop');
    assert.equal(stopOne.stopAll, false);
    assert.equal(stopOne.source, 'local_fast');

    const stopAll = await resolveLiveInterjection({
      rawText: '全部停下',
      hasAttachments: false,
      summary: sampleSummary(),
      classifier,
    });
    assert.equal(stopAll.route, 'stop');
    assert.equal(stopAll.stopAll, true);
    assert.equal(stopAll.source, 'local_fast');

    const independent = await resolveLiveInterjection({
      rawText: '独立问题：今天周几？',
      hasAttachments: false,
      summary: sampleSummary(),
      classifier,
    });
    assert.equal(independent.route, 'independent');
    assert.equal(independent.source, 'local_fast');
    assert.equal(independent.replyText, '');
    assert.equal(llmCalls, 0);
  });

  it('自然语言状态追问与改向消息走轻量快速请求，并带入阶段/工具/耗时摘要', async () => {
    let capturedPrompt = '';
    const classifier = {
      classify: async (prompt: string): Promise<string> => {
        capturedPrompt = prompt;
        return JSON.stringify({
          route: 'status',
          stop_all: false,
          reply: '正在执行 file_search（已运行 18 秒），没有卡住，完成后立刻回复你。',
        });
      },
    };

    const decision = await resolveLiveInterjection({
      rawText: '怎么了，卡住了吗？',
      hasAttachments: false,
      summary: sampleSummary(),
      classifier,
      timeoutMs: 1600,
    });
    assert.equal(decision.route, 'status');
    assert.equal(decision.source, 'llm_fast');
    assert.match(decision.replyText, /file_search/);
    assert.match(capturedPrompt, /executing_tools/);
    assert.match(capturedPrompt, /file_search/);
    assert.match(capturedPrompt, /18s/);
  });

  it('轻量请求超时或离线异常时自动回退本地真实状态/确认回复', async () => {
    const slowClassifier = {
      classify: (): Promise<string> => new Promise<string>(() => {}),
    };
    const timedOut = await resolveLiveInterjection({
      rawText: '卡住了吗',
      hasAttachments: false,
      summary: sampleSummary({ elapsedSeconds: 25 }),
      classifier: slowClassifier,
      timeoutMs: 100,
    });
    assert.equal(timedOut.route, 'status');
    assert.equal(timedOut.source, 'local_fallback');
    assert.match(timedOut.replyText, /25 秒/);
    assert.doesNotMatch(timedOut.replyText, /file_search/);

    const failingClassifier = {
      classify: async (): Promise<string> => { throw new Error('network offline'); },
    };
    const steerFallback = await resolveLiveInterjection({
      rawText: '改成只看鸿蒙模块',
      hasAttachments: false,
      summary: sampleSummary({ phase: 'executing_tools', activeToolName: 'file_search', stageText: '正在执行 file_search' }),
      classifier: failingClassifier,
    });
    assert.equal(steerFallback.route, 'steer');
    assert.equal(steerFallback.source, 'local_fallback');
    assert.match(steerFallback.replyText, /收到/);
  });

  it('无工具运行期（纯思考/等待首字/纯聊天）普通连发与疑似问进度直接静默 steer，不调用分类器、不回机器人模板文案', async () => {
    let llmCalls = 0;
    const classifier = {
      classify: async (): Promise<string> => {
        llmCalls++;
        return '{"route":"status","reply":"我正在准备你刚才的请求，目前还没有开始执行任何工具"}';
      },
    };
    for (const phase of ['thinking', 'streaming', 'queued'] as const) {
      for (const text of ['哄我', '怎么了', '在吗', '改成只看鸿蒙模块']) {
        const decision = await resolveLiveInterjection({
          rawText: text,
          hasAttachments: false,
          summary: sampleSummary({ phase, activeToolName: '', stageText: '正在思考分析' }),
          classifier,
        });
        assert.equal(decision.route, 'steer', `${phase}:${text}`);
        assert.equal(decision.replyText, '', `${phase}:${text}`);
        assert.equal(decision.source, 'local_fast', `${phase}:${text}`);
      }
    }
    assert.equal(llmCalls, 0);
  });

  it('parseFastInterjectionResponse 支持 markdown fence 与非法 JSON 降级', () => {
    const summary = sampleSummary();
    const parsed = parseFastInterjectionResponse(
      '```json\n{"route":"steer","stop_all":false,"reply":"收到，改用新方案。"}\n```',
      summary,
    );
    assert.ok(parsed !== null);
    assert.equal(parsed?.route, 'steer');
    assert.equal(parsed?.replyText, '收到，改用新方案。');
    assert.equal(parseFastInterjectionResponse('not valid json', summary), null);
    assert.equal(classifyInboundTurnFastLocal('怎么了', false, false).decided, false);
    assert.equal(triageInboundTurn('卡住了吗', false, false).route, 'status');
    assert.match(buildFastInterjectionPrompt('顺便加上测试', true, summary), /用户是否附带图片\/文件：是/);
  });

  it('normalizeProviderMessages 去除瞬时 ack 并合并连续 user 消息，保护工具消息配对', () => {
    const u1 = makeUserMessage('分析一下架构');
    const u2 = makeUIMessage('user', [
      { type: 'text', text: '改成聚焦性能', metadata: null },
      { type: 'image', url: 'file:///a.png', metadata: null },
    ]);
    const ack = makeUIMessage(
      'assistant',
      withInterjectionMetadata([{ type: 'text', text: '收到，马上调整。', metadata: null }], 'ack'),
    );
    assert.equal(readInterjectionKind(ack), 'ack');
    const realReply = makeAssistantMessage('这是聚焦性能的分析结果。');
    const u3 = makeUserMessage('继续');

    const normalized = normalizeProviderMessages([u1, u2, ack, realReply, u3]);
    assert.deepEqual(normalized.map((m) => m.role), ['user', 'assistant', 'user']);
    assert.match(toText(normalized[0]), /分析一下架构/);
    assert.match(toText(normalized[0]), /改成聚焦性能/);
    assert.equal(normalized[0].parts.some((p) => p.type === 'image'), true);
    assert.equal(toText(normalized[1]), '这是聚焦性能的分析结果。');
    assert.equal(toText(normalized[2]), '继续');
  });
});

it('local status reports human-readable progress without appending the tool identifier', async () => {
  for (const stageText of ['正在查看文件', '', 'file_read', '正在执行 file_read']) {
    const decision = await resolveLiveInterjection({
      rawText: '现在到哪了？', hasAttachments: false, classifier: null,
      summary: sampleSummary({ stageText, activeToolName: 'file_read' }),
    });
    assert.equal(decision.route, 'status');
    assert.equal(decision.replyText, (stageText === '正在查看文件' ? stageText : '正在处理任务') + '，已运行 18 秒。');
  }
});

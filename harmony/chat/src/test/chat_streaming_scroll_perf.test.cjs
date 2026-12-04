// Real production-code streaming + concurrent tools + continuous scroll benchmark for HarmonyOS.
// Executes actual ChatTimelineSession, ChatTimelineDataSource, buildChatTimelineRows,
// projectAssistantTurns, MarkdownCache, parseMarkdown, tokenizeCode, and NativeInlineRenderer
// with an ArkUI @Observed mutation tracker and V8 CPU profiler.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const inspector = require('node:inspector');
const { performance } = require('node:perf_hooks');
const ts = require('typescript');

const chatDomainRoot = path.resolve(__dirname, '../main/ets/index.ts');
const entryBase = path.resolve(__dirname, '../../../entry/src/main/ets');

const chatDomain = require(chatDomainRoot);
const { NativeInlineRenderer } = require(path.join(entryBase, 'components/NativeMarkdownInline.ts'));

function compileEts(filePath) {
  const source = fs.readFileSync(filePath, 'utf8');
  return ts.transpileModule(source, {
    compilerOptions: {
      target: ts.ScriptTarget.ES2022,
      module: ts.ModuleKind.CommonJS,
      experimentalDecorators: true,
    },
  }).outputText;
}

function createObservedTracker() {
  const sessionWritesByProp = new Map();
  const itemWritesByKey = new Map();
  let sessionWritesTotal = 0;
  let itemWritesHistory = 0;
  let itemWritesActive = 0;
  let activeMessageIds = new Set();

  function ObservedDecorator(TargetClass) {
    const className = TargetClass.name;
    return new Proxy(TargetClass, {
      construct(target, args, newTarget) {
        const instance = Reflect.construct(target, args, newTarget);
        return new Proxy(instance, {
          set(obj, prop, value, receiver) {
            const isOwnObservedProp = typeof prop === 'string' && Object.prototype.hasOwnProperty.call(obj, prop);
            const prev = isOwnObservedProp ? Reflect.get(obj, prop, receiver) : undefined;
            const result = Reflect.set(obj, prop, value, receiver);
            if (isOwnObservedProp && !Object.is(prev, value)) {
              if (className === 'ChatTimelineSession') {
                sessionWritesTotal++;
                sessionWritesByProp.set(prop, (sessionWritesByProp.get(prop) || 0) + 1);
              } else if (className === 'ChatTimelineItem') {
                const msgId = obj.message && obj.message.id ? obj.message.id : obj.key;
                if (activeMessageIds.has(msgId)) itemWritesActive++;
                else itemWritesHistory++;
                itemWritesByKey.set(prop, (itemWritesByKey.get(prop) || 0) + 1);
              }
            }
            return result;
          },
        });
      },
    });
  }

  return {
    ObservedDecorator,
    setActiveIds(ids) { activeMessageIds = new Set(ids); },
    reset() {
      sessionWritesByProp.clear();
      itemWritesByKey.clear();
      sessionWritesTotal = 0;
      itemWritesHistory = 0;
      itemWritesActive = 0;
    },
    snapshot() {
      return {
        sessionWritesTotal,
        sessionWritesByProp: Object.fromEntries([...sessionWritesByProp.entries()].sort((a, b) => b[1] - a[1])),
        itemWritesHistory,
        itemWritesActive,
        itemWritesByProp: Object.fromEntries([...itemWritesByKey.entries()].sort((a, b) => b[1] - a[1])),
      };
    },
  };
}

function loadHarmonyTimelineModules(tracker) {
  const viewStateExports = {};
  new Function('exports', compileEts(path.join(entryBase, 'components/MessageRowViewState.ets')))(viewStateExports);

  const dataSourceExports = {};
  new Function('exports', 'require', 'Observed',
    compileEts(path.join(entryBase, 'platform_impl/chat/ChatTimelineDataSource.ets')))(
    dataSourceExports,
    (spec) => {
      if (spec === '@amber/chat-domain') return chatDomain;
      if (spec.endsWith('/MessageRowViewState.ets')) return viewStateExports;
      throw new Error(`Unexpected ChatTimelineDataSource dep: ${spec}`);
    },
    tracker.ObservedDecorator,
  );

  const sessionExports = {};
  class MockScroller {
    constructor() { this._y = 0; this._atEnd = true; }
    isAtEnd() { return this._atEnd; }
    currentOffset() { return { xOffset: 0, yOffset: this._y }; }
    getItemRect() { return { x: 0, y: 0, width: 390, height: 120 }; }
    scrollEdge() {}
    scrollToIndex() {}
    scrollTo() {}
  }
  class MockNativeFollow {
    constructor() { this._running = false; }
    request() { this._running = true; }
    cancel() { this._running = false; }
    isRunning() { return this._running; }
  }
  new Function('exports', 'require', 'Observed', 'Scroller', 'LengthMetrics',
    compileEts(path.join(entryBase, 'platform_impl/chat/ChatTimelineSession.ets')))(
    sessionExports,
    (spec) => {
      if (spec === '@amber/chat-domain') return chatDomain;
      if (spec.endsWith('/ChatTimelineDataSource.ets')) return dataSourceExports;
      if (spec.endsWith('/NativeTimelineFollow.ets')) return { NativeTimelineFollow: MockNativeFollow };
      if (spec === '@kit.ArkUI') return { window: {}, KeyboardAvoidMode: { OFFSET: 0, RESIZE: 1 }, LengthMetrics: { vp: (v) => v } };
      if (spec === '@kit.IMEKit') return { inputMethod: {} };
      if (spec === '@kit.PerformanceAnalysisKit') return { hilog: { warn() {}, info() {}, debug() {} } };
      throw new Error(`Unexpected ChatTimelineSession dep: ${spec}`);
    },
    tracker.ObservedDecorator,
    MockScroller,
    { vp: (v) => v },
  );

  return {
    ChatTimelineDataSource: dataSourceExports.ChatTimelineDataSource,
    ChatTimelineSession: sessionExports.ChatTimelineSession,
    buildRows: sessionExports.buildRows,
  };
}

function makeToolPart(index, running, rev) {
  const payload = `tool stdout line ${index} rev ${rev} `.repeat(30);
  return {
    type: 'tool',
    toolCallId: `perf-tool-${index}`,
    toolName: index % 2 === 0 ? 'web_search' : 'terminal_execute',
    input: JSON.stringify({ query: `perf test ${index}` }),
    output: running ? [] : [{ type: 'text', text: JSON.stringify({ ok: true, status: 'completed', stdout: payload }), metadata: null }],
    approvalState: { type: 'auto' },
    metadata: null,
  };
}

function richHistory(turns) {
  const md = [
    '## 历史章节分析',
    '',
    '这是一段包含 **加粗强调**、`inline_code` 与说明文字的历史正文，模拟真实长对话在上下滑动时的布局与投影开销。',
    '',
    '```typescript',
    'export function renderFrame(delta: string, step: number): number {',
    '  const budget = 8.33;',
    '  return delta.length + step * budget;',
    '}',
    '```',
    '',
    '| 模块 | 帧预算 | 现状 |',
    '| --- | --- | --- |',
    '| Timeline | `8.33ms` | **需排查** |',
    '| Markdown | `16.67ms` | 持续监测 |',
    '',
    '- 检查项一：流式增量与工具调用并行',
    '- 检查项二：持续上下滑动浏览历史',
  ].join('\n');

  const nodes = [];
  for (let t = 0; t < turns; t++) {
    nodes.push({
      id: `hist-user-node-${t}`,
      selectIndex: 0,
      messages: [{
        id: `hist-user-msg-${t}`,
        role: 'user',
        parts: [{ type: 'text', text: `历史问题 #${t}：请分析流式回复与滑动掉帧瓶颈。`, metadata: null }],
        annotations: [],
        createdAt: `2026-12-04T10:${String(t).padStart(2, '0')}:00.000Z`,
        finishedAt: `2026-12-04T10:${String(t).padStart(2, '0')}:01.000Z`,
        modelId: null,
        usage: null,
        translation: null,
        originRef: null,
        replyTo: null,
        reactions: {},
      }],
    });
    const parts = [];
    if (t % 3 === 0) {
      parts.push(makeToolPart(100 + t, false, 0));
      parts.push(makeToolPart(200 + t, false, 0));
    }
    parts.push({ type: 'text', text: `第 ${t} 轮分析\n\n${md}`, metadata: null });
    nodes.push({
      id: `hist-asst-node-${t}`,
      selectIndex: 0,
      messages: [{
        id: `hist-asst-msg-${t}`,
        role: 'assistant',
        parts,
        annotations: [],
        createdAt: `2026-12-04T10:${String(t).padStart(2, '0')}:02.000Z`,
        finishedAt: `2026-12-04T10:${String(t).padStart(2, '0')}:10.000Z`,
        modelId: 'model-1',
        usage: null,
        translation: null,
        originRef: null,
        replyTo: null,
        reactions: {},
      }],
    });
  }
  return nodes;
}

function streamingChunk(step) {
  switch (step % 6) {
    case 0: return `\n\n### 第 ${step} 步结论\n\n这段流式正文包含 **重点标记** 与 \`metric_${step}\`，`;
    case 1: return '继续逐句补充技术细节，确保每一拍都会触发真实换行、增量解析与淡入。';
    case 2: return '\n\n- 检查项 A：120Hz 帧预算 8.33ms\n- 检查项 B：流式增量与并发工具共存\n';
    case 3: return `\n\`\`\`typescript\nconst step${step}: number = measure(${step}, 8.33);\n// verify code highlight cost\nfor (let i = 0; i < 4; i++) total += step${step};\n\`\`\`\n`;
    case 4: return '\n普通连续中文叙述，检验流式渲染、表格与列表滚动在真实长内容下的性能。';
    default: return '进一步补充上下文说明与边界条件，保证文本长度持续增长并触发增量更新。';
  }
}

test('HarmonyOS streaming + concurrent tools + continuous scroll benchmark', async () => {
  const tracker = createObservedTracker();
  const { ChatTimelineSession, buildRows } = loadHarmonyTimelineModules(tracker);

  const historyNodes = richHistory(25);
  const userPromptNode = {
    id: 'prompt-node',
    selectIndex: 0,
    messages: [{
      id: 'prompt-msg',
      role: 'user',
      parts: [{ type: 'text', text: '请并发执行工具并持续输出长篇性能分析报告。', metadata: null }],
      annotations: [],
      createdAt: '2026-12-04T11:00:00.000Z',
      finishedAt: '2026-12-04T11:00:01.000Z',
      modelId: null,
      usage: null,
      translation: null,
      originRef: null,
      replyTo: null,
      reactions: {},
    }],
  };

  let toolParts = [0, 1, 2, 3, 4].map((i) => makeToolPart(i, false, 0)).concat([makeToolPart(5, true, 0)]);
  let prose = '连续正文开始。正在结合工具输出撰写长篇技术报告。\n\n';

  const makeToolMsg = () => ({
    id: 'live-tool-msg',
    role: 'assistant',
    parts: toolParts,
    annotations: [],
    createdAt: '2026-12-04T11:00:02.000Z',
    finishedAt: null,
    modelId: 'model-1',
    usage: null,
    translation: null,
    originRef: null,
    replyTo: null,
    reactions: {},
  });
  const makeReplyMsg = () => ({
    id: 'live-reply-msg',
    role: 'assistant',
    parts: [{ type: 'text', text: prose, metadata: null }],
    annotations: [],
    createdAt: '2026-12-04T11:00:03.000Z',
    finishedAt: null,
    modelId: 'model-1',
    usage: null,
    translation: null,
    originRef: null,
    replyTo: null,
    reactions: {},
  });

  let conversation = {
    id: 'conv-perf-1',
    assistantId: 'asst-1',
    title: 'Perf Bench',
    messageNodes: [...historyNodes, userPromptNode],
  };
  let streamingTail = [makeToolMsg(), makeReplyMsg()];

  const session = new ChatTimelineSession();
  session.start({}, {}, {
    currentConversation: () => conversation,
    currentStreamingTail: () => streamingTail,
    currentRegenTail: () => null,
    currentRegenNodeId: () => '',
    isSending: () => true,
    currentSuggestions: () => [],
    headerHeight: () => 56,
    statusBarHeight: () => 44,
    activeArtifactInteraction: () => '',
    compactBoundaryCount: () => 0,
    currentCompacts: () => [],
    episodeLedger: () => null,
    activeStreamingMessageIds: () => new Set(['live-tool-msg', 'live-reply-msg']),
    personaHeadlines: () => new Map([['live-tool-msg', '正在执行工具'], ['live-reply-msg', '正在整理回复']]),
    waitingHeadline: () => '',
    activeVoiceCallId: () => '',
    agentDisplayName: () => 'Amber',
  });
  session.listReady = true;
  session.listViewportHeight = 780;
  session.setRows(buildRows(conversation, []));
  session.syncDataSource();

  // Warm up MarkdownCache + NativeInlineRenderer
  const mdCache = new chatDomain.MarkdownCache();
  let inlinePublishCount = 0;
  let inlineReplaceCount = 0;
  let inlineAppendCount = 0;
  const renderer = new NativeInlineRenderer({
    append() { inlineAppendCount++; },
    replace() { inlineReplaceCount++; },
    setOpacity() {},
    publish() { inlinePublishCount++; },
  });

  // Warmup
  mdCache.getOrParse('live-reply-msg', 0, prose);
  tracker.setActiveIds(['live-tool-msg', 'live-reply-msg']);
  tracker.reset();
  inlinePublishCount = 0;
  inlineReplaceCount = 0;
  inlineAppendCount = 0;

  // Start V8 CPU Profiler
  const inspectorSession = new inspector.Session();
  inspectorSession.connect();
  const post = (method, params) => new Promise((resolve, reject) =>
    inspectorSession.post(method, params, (err, res) => (err ? reject(err) : resolve(res))));
  await post('Profiler.enable');
  await post('Profiler.setSamplingInterval', { interval: 200 });
  await post('Profiler.start');

  const totalSteps = 120;
  let nextToolIdx = 6;
  let prevProseLen = prose.length;
  let buildRowsMs = 0;
  let syncMs = 0;
  let scrollMs = 0;
  let markdownMs = 0;
  let highlightMs = 0;
  let inlineMs = 0;
  let historyScrollMarkdownMs = 0;
  const stepTimes = [];

  const cpuStart = process.cpuUsage();
  const wallStart = performance.now();

  for (let step = 1; step <= totalSteps; step++) {
    const s0 = performance.now();

    // 1. Streaming prose chunk + interleaved concurrent tool updates (every 6 steps)
    if (step % 6 === 0) {
      toolParts = toolParts.slice(0, -1).concat([
        makeToolPart(nextToolIdx - 1, false, step),
        makeToolPart(nextToolIdx, true, step),
      ]);
      nextToolIdx++;
      // Also simulate persisted tool node refresh (conversation change during multi-step tool loop)
      const toolNode = { id: 'live-tool-node', selectIndex: 0, messages: [makeToolMsg()] };
      const prevConv = conversation;
      conversation = {
        ...conversation,
        messageNodes: [...historyNodes, userPromptNode, toolNode],
      };
      const t0 = performance.now();
      session.refreshRowsAfterConversationChange(prevConv, conversation);
      buildRowsMs += performance.now() - t0;
      streamingTail = [makeReplyMsg()];
    } else {
      prose += streamingChunk(step);
      streamingTail = [makeToolMsg(), makeReplyMsg()];
    }

    const tSync0 = performance.now();
    session.syncDataSource();
    syncMs += performance.now() - tSync0;

    // 2. Active tail Markdown incremental parse + code highlight + NativeInlineRenderer
    const tMd0 = performance.now();
    const mdResult = mdCache.getOrParse('live-reply-msg', prevProseLen, prose);
    prevProseLen = prose.length;
    markdownMs += performance.now() - tMd0;

    const tHl0 = performance.now();
    for (const block of mdResult.blocks) {
      if (block.kind === 'code_block' && block.lang) {
        chatDomain.tokenizeCode(block.code, block.lang);
      }
    }
    highlightMs += performance.now() - tHl0;

    const tInl0 = performance.now();
    const lastBlock = mdResult.blocks[mdResult.blocks.length - 1];
    if (lastBlock && (lastBlock.kind === 'paragraph' || lastBlock.kind === 'heading' || lastBlock.kind === 'blockquote')) {
      const runs = [];
      for (const tok of lastBlock.inlines) {
        if (tok.type !== 'image' && tok.type !== 'math' && tok.text.length > 0) {
          runs.push({ kind: tok.type, text: tok.text, url: tok.type === 'link' ? tok.url : '' });
        }
      }
      renderer.update(runs, true);
      renderer.frame(step * 48);
      renderer.frame(step * 48 + 16);
      renderer.frame(step * 48 + 32);
    }
    inlineMs += performance.now() - tInl0;

    // 3. Continuous up/down scrolling during active streaming (4 scroll frames per step)
    const tScr0 = performance.now();
    for (let f = 0; f < 4; f++) {
      const totalItems = session.dataSource.totalCount();
      const windowStart = Math.max(0, (step * 2 + f) % Math.max(1, totalItems - 6));
      const windowEnd = Math.min(totalItems - 1, windowStart + 5);
      session.scroller._atEnd = windowEnd >= totalItems - 1;
      session.scroller._y = windowStart * 140;
      session.firstVisibleListIndex = windowStart;
      session.lastVisibleListIndex = windowEnd;
      session.userTouchActive = f < 3;
      session.beginUserTimelineScroll();
      session.programmaticScrollPending = false;
      session.showScrollNavigation();
      session.handleUserScroll(session.isGenerationActive());
    }
    // Simulate historical MarkdownText appearing in LazyForEach as user scrolls through history
    const histIdx = (step * 3) % historyNodes.length;
    const histMsg = historyNodes[histIdx].messages[0];
    if (histMsg.role === 'assistant') {
      const textPart = histMsg.parts.find((p) => p.type === 'text');
      if (textPart) {
        const th0 = performance.now();
        mdCache.getOrParse(`${histMsg.id}:0`, 0, textPart.text);
        historyScrollMarkdownMs += performance.now() - th0;
      }
    }
    scrollMs += performance.now() - tScr0;

    stepTimes.push(performance.now() - s0);
  }

  // Cleanup scroll navigation timer so Node exits cleanly
  session.hideScrollNavigation();

  const wallMs = performance.now() - wallStart;
  const cpuDiff = process.cpuUsage(cpuStart);
  const cpuMs = (cpuDiff.user + cpuDiff.system) / 1000;

  const { profile } = await post('Profiler.stop');
  inspectorSession.disconnect();

  // Aggregate V8 CPU samples by function name
  const nodesById = new Map();
  for (const n of profile.nodes) nodesById.set(n.id, n);
  const selfHits = new Map();
  let totalHits = 0;
  for (const n of profile.nodes) {
    const hits = n.hitCount || 0;
    if (hits <= 0) continue;
    totalHits += hits;
    const cf = n.callFrame;
    const file = cf.url ? path.basename(cf.url) : '(native)';
    const label = `${cf.functionName || '(anon)'} @ ${file}:${cf.lineNumber + 1}`;
    selfHits.set(label, (selfHits.get(label) || 0) + hits);
  }

  const sorted = [...stepTimes].sort((a, b) => a - b);
  const p50 = sorted[Math.floor(sorted.length * 0.5)];
  const p95 = sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * 0.95))];
  const maxStep = sorted[sorted.length - 1];
  const obs = tracker.snapshot();
  const visibleRows = 6;
  const objectLinkFanout = obs.sessionWritesTotal * (1 + visibleRows);
  const cacheStats = mdCache.stats();

  console.log(
    `[HARMONY-PERF-STREAM-SCROLL] steps=${totalSteps} tools=${nextToolIdx} chars=${prose.length} ` +
    `cpuMs=${cpuMs.toFixed(2)} wallMs=${wallMs.toFixed(2)} perStepMs=${(wallMs / totalSteps).toFixed(3)} ` +
    `p50=${p50.toFixed(3)}ms p95=${p95.toFixed(3)}ms max=${maxStep.toFixed(3)}ms ` +
    `breakdown(buildRows=${buildRowsMs.toFixed(2)} sync=${syncMs.toFixed(2)} md=${markdownMs.toFixed(2)} ` +
    `hl=${highlightMs.toFixed(2)} inline=${inlineMs.toFixed(2)} scroll=${scrollMs.toFixed(2)} histMd=${historyScrollMarkdownMs.toFixed(2)})`
  );
  console.log(
    `[HARMONY-PERF-OBSERVED] sessionWrites=${obs.sessionWritesTotal} (objectLinkFanout@6rows=${objectLinkFanout}) ` +
    `itemWritesHistory=${obs.itemWritesHistory} itemWritesActive=${obs.itemWritesActive} ` +
    `mdCache(entries=${cacheStats.entries} exact=${cacheStats.exactHits} prefix=${cacheStats.prefixHits} full=${cacheStats.fullParses} parseCalls=${cacheStats.parseCalls}) ` +
    `inline(append=${inlineAppendCount} replace=${inlineReplaceCount} publish=${inlinePublishCount})`
  );
  console.log(`[HARMONY-PERF-SESSION-PROPS] ${JSON.stringify(obs.sessionWritesByProp)}`);
  console.log(`[HARMONY-PERF-ITEM-PROPS] ${JSON.stringify(obs.itemWritesByProp)}`);
  console.log('[HARMONY-PERF-TOP-V8-SELF]');
  [...selfHits.entries()]
    .sort((a, b) => b[1] - a[1])
    .slice(0, 20)
    .forEach(([k, v]) => {
      const pct = ((100 * v) / Math.max(1, totalHits)).toFixed(1);
      console.log(`  ${String(v).padStart(5)} (${pct.padStart(4)}%)  ${k}`);
    });

  assert.ok(prose.length > 2000);
});

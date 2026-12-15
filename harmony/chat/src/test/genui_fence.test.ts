import test from 'node:test';
import assert from 'node:assert/strict';
import {
  GenUiBlockContext,
  classifyStreamingFrontendArtifact,
  displayGenUiFallbackText,
  extractDeckSlideDocuments,
  extractStreamingWidgetBody,
  hasTopLevelGenUiOrWidgetFence,
  isGenUiClosingFence,
  parseGenUiOpeningFence,
  scanTopLevelFences,
  stripTopLevelGenUiFences,
  trailingLineMayBecomeClosingFence,
  utf8Prefix,
} from '../main/ets/chat/genui_fence.ts';
import { committedSegmentedReplyPrefix } from '../main/ets/chat/assistant_bubble_split.ts';
import { parseGenerativeWidgets, sanitizeWidgetHtml, widgetDocument } from '../main/ets/chat/generative_widget.ts';
import { parseResponseContent } from '../main/ets/chat/response_content.ts';
import { createMiniAppOutputTransformer, mightContainMiniApp } from '../main/ets/chat/miniapp/miniapp_output_transformer.ts';
import { createMemoryMiniAppRepository } from '../main/ets/chat/miniapp/miniapp_repository.ts';
import { makeUIMessage } from '../main/ets/chat/message.ts';
import { makeAssistant } from '../main/ets/chat/assistant.ts';

test('strict CommonMark opening and closing fence rules cover tags, indentation, backticks and whitespace', () => {
  for (const tag of ['task-ui', 'show-widget', 'widget', 'generative-ui', 'genui']) {
    const parsed = parseGenUiOpeningFence('   ``` \t ' + tag + ' \t ');
    assert.ok(parsed !== null, `should match ${tag}`);
    assert.equal(parsed.genUITag, tag);
    assert.equal(parsed.marker, '`');
    assert.equal(parsed.runLength, 3);

    const tilde = parseGenUiOpeningFence('~~~~' + tag);
    assert.ok(tilde !== null);
    assert.equal(tilde.genUITag, tag);
    assert.equal(tilde.marker, '~');
    assert.equal(tilde.runLength, 4);
  }

  // 4 leading spaces or leading tab -> indented code, never a fence
  assert.equal(parseGenUiOpeningFence('    ```show-widget'), null);
  assert.equal(parseGenUiOpeningFence('\t```show-widget'), null);
  // Backtick inside backtick info string -> rejected by CommonMark
  assert.equal(parseGenUiOpeningFence('```show-widget `extra`'), null);
  // Extra args or casing mismatch -> ordinary fence, not whitelisted tag
  assert.equal(parseGenUiOpeningFence('```Show-Widget')?.genUITag, null);
  assert.equal(parseGenUiOpeningFence('```genui extra')?.genUITag, null);
  assert.equal(parseGenUiOpeningFence('```json')?.genUITag, null);

  // Closing fence respects marker and minimum run length
  assert.equal(isGenUiClosingFence('```', '`', 3), true);
  assert.equal(isGenUiClosingFence('   ```` \t ', '`', 4), true);
  assert.equal(isGenUiClosingFence('```', '`', 4), false);
  assert.equal(isGenUiClosingFence('~~~', '`', 3), false);
  assert.equal(isGenUiClosingFence('``` extra', '`', 3), false);
  assert.equal(isGenUiClosingFence('    ```', '`', 3), false);

  // Trailing line closing fence candidate detection
  assert.equal(trailingLineMayBecomeClosingFence('`', '`'), true);
  assert.equal(trailingLineMayBecomeClosingFence('  ``', '`'), true);
  assert.equal(trailingLineMayBecomeClosingFence('{"a":1}', '`'), false);
});

test('block context ignores nested fences inside outer code, indented code, lists, blockquotes, HTML and math', () => {
  const counterExamples: string[] = [
    '````markdown\n```show-widget\n{"title":"Nested","widget_code":"<svg/>"}\n```\n````',
    '    ```show-widget\n    {"title":"Indented"}\n    ```',
    '> ```show-widget\n> {"title":"Quote"}\n> ```',
    '- item\n  ```show-widget\n  {"title":"List"}\n  ```',
    '$$\n```show-widget\n{"title":"Math"}\n```\n$$',
    '<div>\n```show-widget\n{"title":"Html"}\n```\n</div>',
  ];
  for (const example of counterExamples) {
    assert.equal(hasTopLevelGenUiOrWidgetFence(example), false, `must ignore: ${example}`);
    assert.equal(extractStreamingWidgetBody(example), null);
    assert.equal(parseGenerativeWidgets(example, false).every((s) => s.kind === 'text'), true);
  }
  const ctx = new GenUiBlockContext();
  assert.equal(ctx.isTopLevel('<!-- comment'), false);
  assert.equal(ctx.isTopLevel('```show-widget'), false);
  assert.equal(ctx.isTopLevel('-->'), false);
  assert.equal(ctx.isTopLevel('```show-widget'), true);
});

test('arbitrary chunk streaming splits prose + show-widget + post-prose with live SVG preview and single closed card', () => {
  const svg = '<svg viewBox="0 0 240 80"><rect width="240" height="80" fill="#eef"/><text x="12" y="42">流程🚀</text></svg>';
  const full = '前文说明🚀\r\n\r\n```show-widget\r\n' +
    JSON.stringify({ title: '流程', renderer: 'svg', widget_code: svg }) +
    '\r\n```\r\n后文总结';

  let sawPartialSvgPreview = false;
  let prevCommitted = 0;
  for (const step of [1, 3, 7, 13]) {
    prevCommitted = 0;
    for (let i = 1; i <= full.length; i += step) {
      const chunk = full.slice(0, i);
      const committed = committedSegmentedReplyPrefix(chunk, true, prevCommitted);
      assert.ok(committed.length >= prevCommitted, 'monotonic committed prefix');
      prevCommitted = committed.length;
      const segs = parseGenerativeWidgets(committed, true);
      if (segs.some((s) => s.kind === 'widget' && s.widget !== null && !s.widget.complete && s.widget.html.includes('<svg'))) {
        sawPartialSvgPreview = true;
      }
    }
  }
  assert.equal(sawPartialSvgPreview, true, 'unclosed SVG must preview incrementally during streaming');

  const finalSegments = parseGenerativeWidgets(full, false);
  assert.equal(finalSegments.filter((s) => s.kind === 'widget').length, 1);
  assert.equal(finalSegments[0].kind, 'text');
  assert.ok(finalSegments[0].content.includes('前文说明🚀'));
  assert.equal(finalSegments[2].kind, 'text');
  assert.ok(finalSegments[2].content.includes('后文总结'));
});

test('genui fence is isolated until closing fence, never pushing JSONL lines as prose, and handles prefix rewrite', () => {
  const pre = '先看结论。\n\n';
  const open = '```genui\n';
  const line1 = '{"v":2,"op":"open","mode":"native","fallback":"方案对比摘要"}\n';
  const line2 = '{"op":"patch","ops":[{"op":"add","path":"/nodes/root","value":{"type":"Text","text":"摘要"}}]}\n';
  const close = '{"op":"seal"}\n```\n';
  const post = '补充说明文字。';

  // Mid-stream inside genui fence: pre-prose commits, JSONL lines stay isolated
  const mid = pre + open + line1 + line2;
  const committedMid = committedSegmentedReplyPrefix(mid, true, 0);
  assert.equal(committedMid, '先看结论。');
  assert.equal(committedMid.includes('"op":"open"'), false);
  assert.equal(committedMid.includes('"op":"patch"'), false);

  const midSegs = parseResponseContent(mid, true);
  assert.equal(midSegs[0].type, 'text');
  assert.equal(midSegs[1].type, 'genui');
  assert.equal(midSegs[1].status, 'partial');
  assert.equal(midSegs[1].content, '');

  // After close: post-prose resumes and fallback is displayed cleanly
  const full = mid + close + post;
  const committedClosed = committedSegmentedReplyPrefix(full, true, committedMid.length);
  assert.ok(committedClosed.includes('```'));
  const finalSegs = parseResponseContent(full, false);
  assert.deepEqual(finalSegs.map((s) => s.type), ['text', 'genui', 'text']);
  assert.equal(finalSegs[1].content, '方案对比摘要');
  assert.equal(finalSegs[2].content, post);

  // displayGenUiFallbackText keeps surrounding text intact
  assert.equal(displayGenUiFallbackText(mid, true), pre);
  assert.equal(displayGenUiFallbackText(full, false), pre + '界面暂不可用。\n\n' + post);

  // Prefix rewrite resets cleanly without corrupting state
  const rewritten = '改写后的前文\n\n```show-widget\n{"title":"A","widget_code":"<svg><rect/></svg>"}\n```';
  const res = parseResponseContent(rewritten, false);
  assert.equal(res[0].content, '改写后的前文\n\n');
  assert.equal(res[1].type, 'widget');
});

test('IOSMiniAppChatMessageFactoryTests 393-427 vectors: decks, webpage, miniApp, ordinary HTML and nested examples', () => {
  const streamingDecks: string[] = [
    '{"title":"Launch","renderer":"full_html","spec":{"html":"<div id=\\"deck\\">',
    '{"renderer":"full_html","spec":{"html":"<section class=\\"slide intro\\">',
    '{"renderer":"full_html","spec":{"html":"<div class=\\"slides\\">',
    '{"renderer":"full_html","spec":{"source":"ppt-skill","html":"<!DOCTYPE html>',
    '{"renderer":"slides","spec":{"slides":[',
  ];
  for (const deck of streamingDecks) {
    assert.equal(classifyStreamingFrontendArtifact('```show-widget\n' + deck), 'presentation', deck);
  }

  const opening = '下面开始做。\n\n```show-widget\n{"renderer": "full_html","spec":{"html":"<html>';
  assert.equal(classifyStreamingFrontendArtifact(opening, 'presentation'), 'presentation');
  assert.equal(classifyStreamingFrontendArtifact('```show-widget\n', 'presentation'), null);
  assert.equal(classifyStreamingFrontendArtifact('```show-widget\n{"renderer":"chart"', 'presentation'), null);

  // Webpage vs MiniApp
  const webpage = '```show-widget\n{"title":"Preview","renderer":"full_html","spec":{"html":"<main>';
  assert.equal(classifyStreamingFrontendArtifact(webpage), 'webpage');
  assert.equal(classifyStreamingFrontendArtifact(webpage, 'miniApp'), 'webpage');

  const app = '```json\n{"title":"Budget","description":"Calculate total","html":"<main>';
  assert.equal(classifyStreamingFrontendArtifact(app), 'miniApp');
  assert.equal(classifyStreamingFrontendArtifact('{"title":"Budget"', 'miniApp'), 'miniApp');
  assert.equal(classifyStreamingFrontendArtifact('```html\n<!DOCTYPE html>', 'miniApp'), 'miniApp');
  assert.equal(classifyStreamingFrontendArtifact('我来写一个小应用。', 'miniApp'), null);

  // Ordinary HTML and nested widget example stay Markdown (null)
  assert.equal(classifyStreamingFrontendArtifact('这样书写：\n\n```html\n<!DOCTYPE html>\n<html>\n```'), null);
  assert.equal(classifyStreamingFrontendArtifact('每个文档都从 <html> 开始。'), null);
  const nestedWidgetExample = '````markdown\n```show-widget\n{"renderer":"full_html"}\n```\n````';
  assert.equal(classifyStreamingFrontendArtifact(nestedWidgetExample, 'presentation'), null);

  // 8192 UTF-8 byte boundary
  const longPadded = '中'.repeat(3000) + '\n```show-widget\n{"renderer":"slides"';
  assert.equal(utf8Prefix(longPadded, 8192).length < longPadded.length, true);
  assert.equal(classifyStreamingFrontendArtifact(longPadded), null);
});

test('a closed PPT leaves following prose visible while the same open deck stays a preview', () => {
  const payload = JSON.stringify({ title: '季度汇报', renderer: 'full_html',
    spec: { html: '<div id="deck"><section class="slide">封面</section></div>' } });
  const open = '先看结论。\r\n\r\n~~~~show-widget\r\n' + payload;
  const during = parseResponseContent(open, true);
  assert.equal(during[0].content.trim(), '先看结论。');
  assert.equal(during[1].widget?.complete, false);
  const after = parseResponseContent(open + '\r\n~~~~\r\n\r\n接下来看细节。', true);
  assert.deepEqual(after.map((p) => p.type), ['text', 'widget', 'text']);
  assert.equal(after[1].widget?.complete, true);
  assert.equal(after[2].content.trim(), '接下来看细节。');
});

test('PPT full_html deck never enters MiniApp repository and extracts slides for offline paging', async () => {
  const deckHtml = '<!DOCTYPE html><html><head><style>.slide{padding:16px}</style></head><body>' +
    '<div id="deck">' +
    '<section class="slide intro"><h1>封面</h1></section>' +
    '<section class="slide body"><h2>第二页</h2><p>要点</p></section>' +
    '<section class="slide end"><h2>结论</h2></section>' +
    '</div><script>alert(1)</script></body></html>';
  const widgetText = '```show-widget\n' + JSON.stringify({
    title: '季度汇报',
    description: '三页演示文稿',
    renderer: 'full_html',
    widget_code: '<svg viewBox="0 0 200 100"><text x="10" y="50">封面</text></svg>',
    spec: { html: deckHtml, source: 'ppt-skill' },
  }) + '\n```';

  // Must NOT trigger MiniApp detection or persistence even if user mentioned 小应用
  assert.equal(mightContainMiniApp(widgetText), false);
  assert.equal(stripTopLevelGenUiFences(widgetText).trim(), '');

  const repo = createMemoryMiniAppRepository({ sha256Hex: (s) => String(s.length) });
  const transformer = createMiniAppOutputTransformer({ enabled: () => true, repository: repo });
  const msgs = [
    makeUIMessage('user', [{ type: 'text', text: '帮我做一个 PPT 小应用演示', metadata: null }]),
    makeUIMessage('assistant', [{ type: 'text', text: widgetText, metadata: null }]),
  ];
  const out = await transformer.onGenerationFinish!({ assistant: makeAssistant() }, msgs);
  assert.equal(out, msgs);
  assert.equal((await repo.listAll()).length, 0);

  // Streaming incomplete deck only shows cover or loading progress, never raw partial deck HTML
  const partialDeck = '```show-widget\n{"title":"季度汇报","renderer":"full_html","widget_code":"<svg viewBox=\'0 0 100 50\'><text>封面</text></svg>","spec":{"html":"<div id=\\"deck\\"><section class=\\"slide\\">半截';
  const partialSeg = parseGenerativeWidgets(partialDeck, true)[0];
  assert.equal(partialSeg.widget?.complete, false);
  assert.equal(partialSeg.widget?.isDeck, true);
  assert.equal(partialSeg.widget?.html.includes('半截'), false);
  assert.ok(partialSeg.widget?.html.includes('封面'));

  // Complete deck extracts 3 slides and preserves sanitizeWidgetHtml
  const completeSeg = parseGenerativeWidgets(widgetText, false)[0];
  assert.equal(completeSeg.kind, 'widget');
  assert.equal(completeSeg.widget?.isDeck, true);
  assert.equal(completeSeg.widget?.slideCount, 3);
  assert.equal(completeSeg.widget?.slides?.length, 3);
  const slides = extractDeckSlideDocuments(deckHtml);
  assert.equal(slides.length, 3);
  for (const slide of slides) {
    const safe = sanitizeWidgetHtml(slide);
    assert.doesNotMatch(safe, /<script/i);
    const doc = widgetDocument(slide, false);
    assert.match(doc, /Content-Security-Policy/);
  }
});

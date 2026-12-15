import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  ASSISTANT_BUBBLE_SPLIT_PROMPT,
  ASSISTANT_BUBBLE_SPLIT_TAG,
  SEGMENTED_MAX_STREAMING_COMMITS_PER_BUBBLE,
  SEGMENTED_STREAMING_COMMIT_THRESHOLDS,
  committedSegmentedReplyPrefix,
  isStandaloneAssistantBubbleSplitLine,
  splitCommittedSegmentedAssistantBubbles,
  splitCompletedExplicitAssistantBubbles,
  splitExplicitAssistantBubbles,
  stripAssistantBubbleSplitMarkers,
} from '../main/ets/chat/assistant_bubble_split.ts';
import { buildAgentSoulPrompt } from '../main/ets/chat/agent_soul_prompt.ts';
import { defaultAgentSoulState } from '../main/ets/chat/agent_soul.ts';
import { messageCopyText } from '../main/ets/chat/message_copy.ts';
import { exportConversationMarkdown, messageImageExportText } from '../main/ets/chat/conversation_export.ts';
import { buildComposerReplyDraft } from '../main/ets/chat/message_interactions.ts';
import { sanitizeSpecialistBotPreview } from '../main/ets/chat/specialist_bot.ts';
import { messageNodeRowPlainText } from '../main/ets/chat/persistence.ts';
import { deterministicEpisodeSummary } from '../main/ets/chat/episode_models.ts';
import { makeConversation, toMessageNode } from '../main/ets/chat/conversation.ts';
import { makeUIMessage } from '../main/ets/chat/message.ts';
import { serializeMessageList } from '../main/ets/chat/serialize.ts';
import type { SpecialistBot } from '../main/ets/chat/specialist_bot.ts';

test('splitExplicitAssistantBubbles keeps replies without explicit tag in a single unified bubble', () => {
  const plainMultiParagraph = [
    '无障碍服务开了之后还可能被系统杀掉。',
    '',
    '所以要顺手把电池策略选成无限制。',
    '',
    '### 开好之后',
    '',
    '你再跟我说一声，我立刻打开虚拟屏进 Telegram。',
    '',
    '---',
    '',
    '宝宝，话说回来，这会儿五点五十了，别耽误交样片。',
  ].join('\n');

  assert.deepEqual(splitExplicitAssistantBubbles(plainMultiParagraph), [plainMultiParagraph]);
  assert.deepEqual(splitExplicitAssistantBubbles('   \n\t  '), []);
});

test('splitExplicitAssistantBubbles splits on explicit <amber-split/> outside code and math fences', () => {
  const twoBubbles = [
    '无障碍服务开了之后顺手把电池选成无限制。',
    '',
    '### 开好之后',
    '',
    '你再跟我说一声，我立刻打开虚拟屏进 Telegram。',
    ASSISTANT_BUBBLE_SPLIT_TAG,
    '宝宝，话说回来，这会儿五点五十了，先处理样片吧，Telegram 回头再弄。',
  ].join('\n');

  assert.deepEqual(splitExplicitAssistantBubbles(twoBubbles), [
    '无障碍服务开了之后顺手把电池选成无限制。\n\n### 开好之后\n\n你再跟我说一声，我立刻打开虚拟屏进 Telegram。',
    '宝宝，话说回来，这会儿五点五十了，先处理样片吧，Telegram 回头再弄。',
  ]);

  // Case-insensitive and optional space / self-closing slash
  assert.deepEqual(
    splitExplicitAssistantBubbles('第一条\n<AMBER-SPLIT />\n第二条\n<amber-split>\n第三条'),
    ['第一条', '第二条', '第三条'],
  );

  // Inline split marker
  assert.deepEqual(
    splitExplicitAssistantBubbles('前半句<amber-split/>后半句'),
    ['前半句', '后半句'],
  );

  assert.equal(isStandaloneAssistantBubbleSplitLine('<amber-split/>'), true);
  assert.equal(isStandaloneAssistantBubbleSplitLine('<AMBER-SPLIT />'), true);
  assert.equal(isStandaloneAssistantBubbleSplitLine('<amber-split>'), true);
  assert.equal(isStandaloneAssistantBubbleSplitLine('正文 <amber-split/>'), false);
});

test('splitExplicitAssistantBubbles ignores <amber-split/> inside fenced code blocks and $$ display math', () => {
  const insideBacktickFence = '示例标签：\n\n```xml\n<amber-split/>\n```';
  assert.deepEqual(splitExplicitAssistantBubbles(insideBacktickFence), [insideBacktickFence]);

  const insideTildeFence = '示例标签：\n\n~~~\n<amber-split/>\n~~~';
  assert.deepEqual(splitExplicitAssistantBubbles(insideTildeFence), [insideTildeFence]);

  const insideDisplayMath = '公式如下：\n$$\na + b\n<amber-split/>\nc + d\n$$\n说明完。';
  assert.deepEqual(splitExplicitAssistantBubbles(insideDisplayMath), [insideDisplayMath]);

  // Single-line display math does not trap subsequent markers
  const afterSingleLineMath = '$$x^2 + y^2 = z^2$$\n<amber-split/>\n下一条气泡';
  assert.deepEqual(splitExplicitAssistantBubbles(afterSingleLineMath), [
    '$$x^2 + y^2 = z^2$$',
    '下一条气泡',
  ]);
});

test('splitExplicitAssistantBubbles discards orphan rules and merges orphan headings into neighbor bubbles', () => {
  const withDegenerate = [
    '第一段',
    '<amber-split/>',
    '---',
    '<amber-split/>',
    '***',
    '<amber-split/>',
    '___',
    '<amber-split/>',
    '### 开好之后',
    '<amber-split/>',
    '你再跟我说一声。',
  ].join('\n');
  assert.deepEqual(splitExplicitAssistantBubbles(withDegenerate), [
    '第一段',
    '### 开好之后\n\n你再跟我说一声。',
  ]);

  // Trailing orphan heading merges back into the previous bubble
  const trailingHeading = '正文回答完。\n<amber-split/>\n## 尾注';
  assert.deepEqual(splitExplicitAssistantBubbles(trailingHeading), [
    '正文回答完。\n\n## 尾注',
  ]);

  // Multiple consecutive orphan headings merge together into following content
  const stackedHeadings = '## 一级\n<amber-split/>\n### 二级\n<amber-split/>\n具体内容';
  assert.deepEqual(splitExplicitAssistantBubbles(stackedHeadings), [
    '## 一级\n\n### 二级\n\n具体内容',
  ]);
});

test('streaming incomplete tail hides partial <amber-split prefix without harming mid-sentence x <', () => {
  assert.deepEqual(
    splitExplicitAssistantBubbles('第一段\n<amber-sp', true),
    ['第一段'],
  );
  assert.deepEqual(
    splitExplicitAssistantBubbles('第一段\n<amber-split/', true),
    ['第一段'],
  );
  assert.deepEqual(
    splitExplicitAssistantBubbles('第一段\n<', true),
    ['第一段'],
  );
  // Mid-sentence comparison "x <" must NOT be stripped
  assert.deepEqual(
    splitExplicitAssistantBubbles('当 x <', true),
    ['当 x <'],
  );
  // Once 2+ chars match ("<a"), hide even inline
  assert.deepEqual(
    splitExplicitAssistantBubbles('第一段 <a', true),
    ['第一段'],
  );
  // Non-matching tag prefix stays intact
  assert.deepEqual(
    splitExplicitAssistantBubbles('第一段 <div', true),
    ['第一段 <div'],
  );
});

test('splitCompletedExplicitAssistantBubbles commits only completed explicit segments while streaming', () => {
  // No explicit split tag: stays buffered while streaming, emits single unified bubble on finish
  assert.deepEqual(splitCompletedExplicitAssistantBubbles('第一段\n\n第二段还在写', true), []);
  assert.deepEqual(splitCompletedExplicitAssistantBubbles('第一段\n\n第二段写完了', false), ['第一段\n\n第二段写完了']);

  // Explicit split commits bubble 1 immediately while buffering bubble 2
  const midStream = '第一条\n\n同气泡第二段\n<amber-split/>\n第二条正在写';
  assert.deepEqual(splitCompletedExplicitAssistantBubbles(midStream, true), ['第一条\n\n同气泡第二段']);
  assert.deepEqual(splitCompletedExplicitAssistantBubbles(midStream, false), [
    '第一条\n\n同气泡第二段',
    '第二条正在写',
  ]);

  // Orphan heading before split is held during streaming instead of emitting an isolated heading bubble
  assert.deepEqual(splitCompletedExplicitAssistantBubbles('### 小标题\n<amber-split/>\n正文正在写', true), []);
  assert.deepEqual(splitCompletedExplicitAssistantBubbles('### 小标题\n<amber-split/>\n正文完成', false), [
    '### 小标题\n\n正文完成',
  ]);

  // Standalone horizontal rule between explicit splits is discarded while streaming too
  assert.deepEqual(
    splitCompletedExplicitAssistantBubbles('第一条\n<amber-split/>\n---\n<amber-split/>\n第二条正在写', true),
    ['第一条'],
  );
});

test('stripAssistantBubbleSplitMarkers cleans outside-fence markers and preserves exact text without tags', () => {
  assert.equal(stripAssistantBubbleSplitMarkers('第一段\n<amber-split/>\n第二段'), '第一段\n\n第二段');
  assert.equal(stripAssistantBubbleSplitMarkers('第一段\n<amber-sp', true), '第一段');

  const noTagWithLeadingSpaces = '  保留原始缩进与换行\n\n第二行  ';
  assert.equal(stripAssistantBubbleSplitMarkers(noTagWithLeadingSpaces), noTagWithLeadingSpaces);

  const fenced = '示例：\n```xml\n<amber-split/>\n```';
  assert.equal(stripAssistantBubbleSplitMarkers(fenced), fenced);
});

test('system prompt injects ASSISTANT_BUBBLE_SPLIT_PROMPT for both main conversation and specialist bot', () => {
  const persona = defaultAgentSoulState();
  const mainPrompt = buildAgentSoulPrompt('# agents.md\n诚实执行', persona, true, null);
  assert.ok(mainPrompt.includes(ASSISTANT_BUBBLE_SPLIT_PROMPT));

  const bot: SpecialistBot = {
    id: 'bot-1',
    name: '写作助手',
    avatarEmoji: '✍️',
    tagline: '专攻长文润色',
    instructions: '帮助用户打磨文章。',
    conversationId: 'conv-bot-1',
    createdAtMs: 1000,
    updatedAtMs: 1000,
    unreadCount: 0,
    lastMessagePreview: '',
    lastMessageAtMs: 0,
  };
  const botPrompt = buildAgentSoulPrompt('# agents.md\n诚实执行', persona, true, bot);
  assert.ok(botPrompt.includes(ASSISTANT_BUBBLE_SPLIT_PROMPT));
});

test('copy, quote, export, specialist preview, RDB search plainText, and episode summary strip <amber-split/>', () => {
  const assistantMsg = makeUIMessage('assistant', [
    { type: 'text', text: '第一段回答。\n<amber-split/>\n顺便提醒一下。', metadata: null },
  ]);
  const conv = makeConversation('conv-1', [toMessageNode(assistantMsg)], { title: '测试会话' });

  // Clipboard copy (plain text & markdown)
  assert.equal(messageCopyText(assistantMsg, false).includes('amber-split'), false);
  assert.equal(messageCopyText(assistantMsg, true).includes('amber-split'), false);
  assert.equal(messageCopyText(assistantMsg, true), '第一段回答。\n\n顺便提醒一下。');

  // Quote draft preview
  const replyDraft = buildComposerReplyDraft(assistantMsg, 'conv-1');
  assert.ok(replyDraft !== null);
  assert.equal(replyDraft.preview.includes('amber-split'), false);
  assert.equal(replyDraft.preview, '第一段回答。 顺便提醒一下。');

  // Markdown & Image export
  const mdExport = exportConversationMarkdown(conv, { includeReasoning: false });
  assert.equal(mdExport.includes('amber-split'), false);
  assert.ok(mdExport.includes('第一段回答。\n\n顺便提醒一下。'));
  assert.equal(messageImageExportText(assistantMsg, false), '第一段回答。\n\n顺便提醒一下。');

  // Specialist bot preview
  assert.equal(sanitizeSpecialistBotPreview('第一段\n<amber-split/>\n第二段'), '第一段 第二段');

  // RDB search plain text
  const rdbPlain = messageNodeRowPlainText(serializeMessageList([assistantMsg]));
  assert.equal(rdbPlain.includes('amber-split'), false);

  // Episode summary
  const epSummary = deterministicEpisodeSummary([assistantMsg]);
  assert.equal(epSummary.summary.includes('amber-split'), false);
});

test('committedSegmentedReplyPrefix coalesces blocks with <=4 streaming commits per bubble and reserves final flush', () => {
  assert.deepEqual(Array.from(SEGMENTED_STREAMING_COMMIT_THRESHOLDS), [160, 280, 450, 700]);
  assert.equal(SEGMENTED_MAX_STREAMING_COMMITS_PER_BUBBLE, 4);

  // Short multi-paragraph reply (<160 chars) stays buffered while streaming, flushes as 1 whole bubble on finish
  const shortReply = '第一段简短回复。\n\n第二段依然很短。\n\n';
  assert.equal(committedSegmentedReplyPrefix(shortReply, true), '');
  assert.deepEqual(splitCommittedSegmentedAssistantBubbles(shortReply, true), []);
  assert.deepEqual(splitCommittedSegmentedAssistantBubbles(shortReply, false), [shortReply.trim()]);

  // Long single-bubble reply with many paragraphs caps streaming commits at 4 (<=5 total updates including finish)
  const paragraphs: string[] = [];
  for (let i = 0; i < 16; i++) {
    paragraphs.push(`第 ${i + 1} 段：${'这是一段长度足够触发阈值合并测试的自然语言内容。'.repeat(6)}`);
  }
  let built = '';
  let prevLen = 0;
  let streamingCommitCount = 0;
  for (const para of paragraphs) {
    built += `${para}\n\n`;
    const committed = committedSegmentedReplyPrefix(built, true, prevLen);
    if (committed.length > prevLen) {
      streamingCommitCount++;
      prevLen = committed.length;
    }
  }
  assert.equal(streamingCommitCount, 4);
  assert.ok(prevLen < built.length);
  // Final flush delivers full text immediately as the 5th update
  assert.equal(committedSegmentedReplyPrefix(built, false, prevLen), built);
});

test('committedSegmentedReplyPrefix protects headings, colon lead-ins, loose lists, code/math fences, and resets on <amber-split/>', () => {
  const pad = '这是一段足够长的正文内容用于测试提交边界保护规则。'.repeat(8); // > 160 chars

  // Heading before blank line is never stranded without its body
  const hangingHeading = `### 重点总结\n\n`;
  assert.equal(committedSegmentedReplyPrefix(hangingHeading, true), '');
  const headingWithLongBody = `### 重点总结\n\n${pad}\n\n`;
  assert.equal(committedSegmentedReplyPrefix(headingWithLongBody, true), `### 重点总结\n\n${pad}`);

  // Short colon lead-in (<=60 chars) stays attached to its content
  const colonLeadIn = `${pad}\n**接下来需要注意：**\n\n`;
  assert.equal(committedSegmentedReplyPrefix(colonLeadIn, true), '');

  // Loose list never splits mid-list; commits only once a non-list paragraph follows
  const looseListMid = `- 第一项：${'条目说明文字。'.repeat(16)}\n\n- 第二项：${'条目说明文字。'.repeat(16)}\n\n`;
  assert.equal(committedSegmentedReplyPrefix(looseListMid, true), '');
  const looseListClosed = `${looseListMid}列表之后的新段落。\n`;
  assert.equal(
    committedSegmentedReplyPrefix(looseListClosed, true),
    looseListMid.trimEnd(),
  );

  // Code fence containing blank lines and <amber-split/> never commits mid-fence
  const unclosedFence = `\`\`\`ts\n${pad}\n\n<amber-split/>\n\nconst x = 1;\n`;
  assert.equal(committedSegmentedReplyPrefix(unclosedFence, true), '');
  const closedFence = `${unclosedFence}\`\`\`\n`;
  assert.equal(committedSegmentedReplyPrefix(closedFence, true), closedFence.trimEnd());

  // Display math block never commits mid-block
  const unclosedMath = `$$\n${pad}\n\n<amber-split/>\n`;
  assert.equal(committedSegmentedReplyPrefix(unclosedMath, true), '');
  const closedMath = `${unclosedMath}$$\n`;
  assert.equal(committedSegmentedReplyPrefix(closedMath, true), closedMath.trimEnd());

  // Explicit <amber-split/> commits short bubble immediately and resets the per-bubble commit budget
  const multiBubble = `先说一句简短的。\n<amber-split/>\n${pad}\n\n尾巴还在写`;
  assert.deepEqual(splitCommittedSegmentedAssistantBubbles(multiBubble, true), [
    '先说一句简短的。',
    pad,
  ]);
  assert.deepEqual(splitCommittedSegmentedAssistantBubbles(multiBubble, false), [
    '先说一句简短的。',
    `${pad}\n\n尾巴还在写`,
  ]);

  // Trailing CR waits for possible LF before committing the line
  assert.equal(committedSegmentedReplyPrefix('第一句\n<amber-split/>\r', true), '');
  assert.equal(committedSegmentedReplyPrefix('第一句\n<amber-split/>\r\n', true), '第一句');
});

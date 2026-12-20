import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import {
  VoiceReading,
  isVoiceReadableTextFileName,
  stripVoiceReadingExtension,
  parseVoiceReadingCommand,
  isVoiceReadingRecallRequest,
  extractLongTextReadingRequest,
  extractVoiceReadingAttachmentFromText,
  isPathWithinPreservedAttachmentDir,
  splitMarkdownForVoiceReading,
} from '../main/ets/voice/voice_reading.ts';

describe('§4 VoiceReading state machine, Markdown chunking, commands, and security boundary', () => {
  it('cleans markdown syntax and splits into sentence-aware 400-600 char chunks', () => {
    const md = [
      '# 第一章 启程',
      '---',
      '> *风起于青萍之末*，详情见 [说明](https://example.com) 和 ![图](img.png)。',
      '- 使用 `代码` 和 **加粗** 文本。',
      '',
      '这是一个测试句子。'.repeat(60),
      '第二段内容也很长！'.repeat(40),
    ].join('\n');

    const chunks = splitMarkdownForVoiceReading(md);
    assert.ok(chunks.length >= 2);
    for (const chunk of chunks) {
      assert.ok(Array.from(chunk).length <= 600, `Chunk exceeded 600 chars: ${Array.from(chunk).length}`);
      assert.equal(chunk.includes('---'), false);
      assert.equal(chunk.includes('https://example.com'), false);
      assert.equal(chunk.includes('`'), false);
      assert.equal(chunk.includes('*'), false);
    }
    assert.ok(chunks[0]!.includes('第一章 启程'));
    assert.ok(chunks[0]!.includes('说明'));
  });

  it('respects closing punctuation after sentence terminators and English period+whitespace boundaries', () => {
    const text = '他说：“今天天气真好！”然后走了。Hello world. Next sentence.';
    const chunks = splitMarkdownForVoiceReading(text);
    assert.equal(chunks.length, 1);
    assert.equal(chunks[0], text);

    const longQuotes = '“这一句非常长，用来测试引号归属！”'.repeat(45);
    const quoteChunks = splitMarkdownForVoiceReading(longQuotes);
    assert.ok(quoteChunks.length >= 2);
    for (const chunk of quoteChunks) {
      assert.equal(chunk.startsWith('”'), false, 'Closing quote must stay attached to preceding sentence');
    }
  });

  it('parses all Chinese reading commands ignoring whitespace and punctuation', () => {
    for (const phrase of ['继续念', ' 继续读！', '接着念。', '接着读', '「继续朗读」']) {
      assert.equal(parseVoiceReadingCommand(phrase), 'resume');
    }
    for (const phrase of ['重念这段', '重读这段？', '再念一遍！', '再读一遍']) {
      assert.equal(parseVoiceReadingCommand(phrase), 'repeatChunk');
    }
    for (const phrase of ['下一段', '跳过。', '跳过这段！']) {
      assert.equal(parseVoiceReadingCommand(phrase), 'skip');
    }
    for (const phrase of ['停止朗读', '别念了！', '别读了', '停止阅读。']) {
      assert.equal(parseVoiceReadingCommand(phrase), 'stop');
    }
    assert.equal(parseVoiceReadingCommand('这段写得真好，主角为什么这么做？'), null);
  });

  it('runs idle -> reading -> pausedForChat -> resume -> repeatChunk -> skip -> completed -> stop lifecycle with exact progress labels', () => {
    const reading = new VoiceReading();
    assert.equal(reading.state, 'idle');
    assert.equal(reading.current(), null);
    assert.equal(reading.progress(), null);

    reading.start('三体', ['第一段', '第二段', '第三段']);
    assert.equal(reading.state, 'reading');
    assert.equal(reading.currentIndex, 0);
    assert.equal(reading.current(), '第一段');
    assert.equal(reading.progress(), '朗读《三体》1/3 · 随时插话可暂停');

    // Barge-in pauses while preserving currentIndex
    reading.pause();
    assert.equal(reading.state, 'pausedForChat');
    assert.equal(reading.currentIndex, 0);
    assert.equal(reading.current(), null);
    assert.equal(reading.progress(), '朗读《三体》1/3 · 已暂停');

    // Resume continues from preserved index
    reading.apply('resume');
    assert.equal(reading.state, 'reading');
    assert.equal(reading.current(), '第一段');

    // Repeat stays on same chunk
    reading.apply('repeatChunk');
    assert.equal(reading.currentIndex, 0);
    assert.equal(reading.state, 'reading');

    // Skip advances and marks completed on last chunk
    reading.apply('skip');
    assert.equal(reading.currentIndex, 1);
    assert.equal(reading.current(), '第二段');
    reading.apply('skip');
    assert.equal(reading.currentIndex, 2);
    assert.equal(reading.current(), '第三段');
    reading.apply('skip');
    assert.equal(reading.state, 'completed');
    assert.equal(reading.current(), null);
    assert.equal(reading.progress(), '朗读《三体》3/3 · 已读完');

    // Stop resets to idle
    reading.apply('stop');
    assert.equal(reading.state, 'idle');
    assert.equal(reading.progress(), null);
  });

  it('detects readable extensions, long-text requests, recall prompts, and [文件上下文] blocks', () => {
    assert.equal(isVoiceReadableTextFileName('novel.md'), true);
    assert.equal(isVoiceReadableTextFileName('story.MARKDOWN'), true);
    assert.equal(isVoiceReadableTextFileName('chapter1.txt'), true);
    assert.equal(isVoiceReadableTextFileName('slide.pdf'), false);
    assert.equal(stripVoiceReadingExtension('第一章.md'), '第一章');

    assert.equal(isVoiceReadingRecallRequest('帮我念一下刚才发的小说'), true);
    assert.equal(isVoiceReadingRecallRequest('今天天气怎么样'), false);

    const longBody = '正文内容。'.repeat(50);
    assert.equal(extractLongTextReadingRequest(`帮我读一下：${longBody}`), longBody);
    assert.equal(extractLongTextReadingRequest(`总结一下：${longBody}`), null);

    const ctxMsg = '[文件上下文]\n来源文件：novel.md\n原始文件路径：/data/app/uploads/novel.md\n内容：\n第一章正文\n[/文件上下文]';
    const extracted = extractVoiceReadingAttachmentFromText(ctxMsg);
    assert.deepEqual(extracted, {
      name: 'novel.md',
      preview: '第一章正文',
      path: '/data/app/uploads/novel.md',
    });
  });

  it('enforces preserved selected-attachment directory security boundary strictly', () => {
    const root = '/data/storage/el2/base/haps/entry/files/uploads';
    assert.equal(isPathWithinPreservedAttachmentDir(`${root}/abc-123.md`, root), true);
    assert.equal(isPathWithinPreservedAttachmentDir(`${root}/sub/book.txt`, root), true);

    // Reject arbitrary paths, prefix collisions, traversal, relative paths, null bytes
    assert.equal(isPathWithinPreservedAttachmentDir('/etc/passwd', root), false);
    assert.equal(isPathWithinPreservedAttachmentDir(`${root}_evil/abc.md`, root), false);
    assert.equal(isPathWithinPreservedAttachmentDir(`${root}/../secrets.json`, root), false);
    assert.equal(isPathWithinPreservedAttachmentDir('uploads/abc.md', root), false);
    assert.equal(isPathWithinPreservedAttachmentDir(`${root}/a\0.md`, root), false);
  });

  it('wires mid-call text input and segmented reading controls in VoiceCallController and VoiceCallTalkBar', async () => {
    const controllerSrc = await readFile(
      new URL('../../../entry/src/main/ets/platform_impl/voice/VoiceCallController.ets', import.meta.url), 'utf8',
    );
    const talkBarSrc = await readFile(
      new URL('../../../entry/src/main/ets/components/voice/VoiceCallTalkBar.ets', import.meta.url), 'utf8',
    );
    assert.match(controllerSrc, /async sendCallText\(/);
    assert.match(controllerSrc, /pickDocumentDuringCall\(/);
    assert.match(controllerSrc, /tryHandleReadingCommand\(/);
    assert.match(controllerSrc, /splitMarkdownForVoiceReading\(/);
    assert.match(talkBarSrc, /readingProgress/);
    assert.match(talkBarSrc, /通话中发消息/);
    assert.match(talkBarSrc, /sendCallText\(/);
    assert.match(talkBarSrc, /pickDocumentDuringCall\(/);
  });
});

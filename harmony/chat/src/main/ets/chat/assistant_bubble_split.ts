// assistant_bubble_split — 方案 A：模型显式 <amber-split/> 助手气泡分条、护栏与全路径剥离（纯 ArkTS，零 SDK 依赖）
// 100% 对齐 Android AssistantBubbleSplit.kt（commit a227227f8）及 GenUI 2.0 顶层围栏分流。
import {
  GenUiBlockContext,
  isGenUiClosingFence,
  parseGenUiOpeningFence,
  supportsInlineStreamingPreview,
  trailingLineMayBecomeClosingFence,
} from './genui_fence.ts';
import type { GenUiFenceMarker, GenUiFenceTag, GenUiOpeningFence } from './genui_fence.ts';

export const ASSISTANT_BUBBLE_SPLIT_TAG: string = '<amber-split/>';

export const SEGMENTED_STREAMING_COMMIT_THRESHOLDS: ReadonlyArray<number> = [160, 280, 450, 700];
export const SEGMENTED_MAX_STREAMING_COMMITS_PER_BUBBLE: number = 4;
const SEGMENTED_LEAD_IN_MAX_LENGTH: number = 60;

export const ASSISTANT_BUBBLE_SPLIT_PROMPT: string =
  '气泡分条节奏：\n' +
  '- 讲同一件事（包含说明、步骤、小标题、列表、代码块、总结等）时，保持在同一个气泡里完整说完，正常用空行分段即可，不要拆条。\n' +
  '- 只有像真人在聊天里那样自然换气、顺嘴换话题，或补一句碎碎念/关心时，才在两段之间单独另起一行写 <amber-split/> 拆成下一条气泡。\n' +
  '- 宁少勿碎：大多数回复 1 条说完即可，确实需要拆时一般 2 条（最多不超过 3 条）；不要在代码块或公式内部使用 <amber-split/>，也不要把小标题或分隔线单独拆成一个气泡。';

const SPLIT_TAG_RE: RegExp = /<amber-split\s*\/?>/i;
const STANDALONE_SPLIT_TAG_RE: RegExp = /^<amber-split\s*\/?>$/i;
const HEADING_LINE_RE: RegExp = /^#{1,6}\s+\S/;
const RULE_LINE_RE: RegExp = /^(?:-{3,}|\*{3,}|_{3,})$/;
const SPLIT_TAG_LOWER: string = '<amber-split/>';
const SPLIT_TAG_ALT_LOWER: string = '<amber-split>';

interface ExplicitScanResult {
  completedSegments: string[];
  trailingSegment: string;
  sawTagOrTail: boolean;
}

const countLeadingChar = (text: string, ch: string): number => {
  let count: number = 0;
  while (count < text.length && text.charAt(count) === ch) {
    count++;
  }
  return count;
};

const isAllSameChar = (text: string, ch: string): boolean => {
  if (text.length === 0) return false;
  for (let i: number = 0; i < text.length; i++) {
    if (text.charAt(i) !== ch) return false;
  }
  return true;
};

const appendLine = (target: string, line: string): string =>
  target.length > 0 ? `${target}\n${line}` : line;

const stripIncompleteTagTail = (line: string): string => {
  const lt: number = line.lastIndexOf('<');
  if (lt < 0) return line;
  const tail: string = line.substring(lt);
  const tailLower: string = tail.toLowerCase();
  const matchesPrefix: boolean =
    SPLIT_TAG_LOWER.startsWith(tailLower) || SPLIT_TAG_ALT_LOWER.startsWith(tailLower);
  if (!matchesPrefix) return line;
  // Avoid stripping a lone trailing '<' mid-sentence (e.g. "x <"), only strip lone '<'
  // when it starts the line; once 2+ chars match ("<a", "<am", ...), always hide it.
  if (tail.length === 1 && line.substring(0, lt).trim().length > 0) return line;
  return line.substring(0, lt).trimEnd();
};

const isStandaloneRuleSegment = (segment: string): boolean => {
  const nonBlank: string[] = segment
    .split(/\r?\n/)
    .map((line: string): string => line.trim())
    .filter((line: string): boolean => line.length > 0);
  return nonBlank.length > 0 && nonBlank.every((line: string): boolean => RULE_LINE_RE.test(line));
};

const isStandaloneHeadingSegment = (segment: string): boolean => {
  const nonBlank: string[] = segment
    .split(/\r?\n/)
    .map((line: string): string => line.trim())
    .filter((line: string): boolean => line.length > 0);
  return nonBlank.length > 0 && nonBlank.every((line: string): boolean => HEADING_LINE_RE.test(line));
};

const scanExplicitStructure = (
  text: string,
  stripIncompleteStreamingTail: boolean,
): ExplicitScanResult => {
  let sawTagOrTail: boolean = false;
  const completedSegments: string[] = [];
  let current: string = '';
  let fenceChar: string = '';
  let fenceLen: number = 0;
  let insideMath: boolean = false;

  const flushCompleted = (): void => {
    const seg: string = current.trim();
    if (seg.length > 0) completedSegments.push(seg);
    current = '';
  };

  const lines: string[] = text.split('\n');
  for (let i: number = 0; i < lines.length; i++) {
    const isLastLine: boolean = i === lines.length - 1;
    const rawLine: string = lines[i].replace(/\r+$/, '');
    const lineTrimmed: string = rawLine.trim();

    if (!insideMath && fenceChar.length === 0) {
      const fc: string = lineTrimmed.length > 0 ? lineTrimmed.charAt(0) : '';
      if (fc === '`' || fc === '~') {
        const run: number = countLeadingChar(lineTrimmed, fc);
        if (run >= 3) {
          fenceChar = fc;
          fenceLen = run;
          current = appendLine(current, rawLine);
          continue;
        }
      }
      if (lineTrimmed.startsWith('$$')) {
        const singleLineMath: boolean = lineTrimmed.length >= 4 && lineTrimmed.endsWith('$$');
        if (!singleLineMath) insideMath = true;
        current = appendLine(current, rawLine);
        continue;
      }

      let lineToProcess: string = rawLine;
      if (isLastLine && stripIncompleteStreamingTail) {
        const stripped: string = stripIncompleteTagTail(rawLine);
        if (stripped.length !== rawLine.length) sawTagOrTail = true;
        lineToProcess = stripped;
      }

      if (SPLIT_TAG_RE.test(lineToProcess)) {
        sawTagOrTail = true;
        const parts: string[] = lineToProcess.split(SPLIT_TAG_RE);
        for (let idx: number = 0; idx < parts.length; idx++) {
          if (idx > 0) flushCompleted();
          const part: string = parts[idx];
          if (part.trim().length > 0) {
            current = appendLine(current, part.trimEnd());
          }
        }
        continue;
      }

      current = appendLine(current, lineToProcess);
    } else if (fenceChar.length > 0) {
      if (lineTrimmed.length >= fenceLen && isAllSameChar(lineTrimmed, fenceChar)) {
        fenceChar = '';
        fenceLen = 0;
      }
      current = appendLine(current, rawLine);
    } else {
      if (lineTrimmed.includes('$$')) {
        insideMath = false;
      }
      current = appendLine(current, rawLine);
    }
  }

  return {
    completedSegments,
    trailingSegment: current.trim(),
    sawTagOrTail,
  };
};

const applyBubbleGuardrails = (rawSegments: string[], flushTrailingHeading: boolean): string[] => {
  if (rawSegments.length === 0) return [];
  if (rawSegments.length === 1 && flushTrailingHeading) return rawSegments;

  const cleaned: string[] = [];
  let pendingHeading: string | null = null;
  for (let i: number = 0; i < rawSegments.length; i++) {
    const segment: string = rawSegments[i];
    if (isStandaloneRuleSegment(segment)) continue;
    if (isStandaloneHeadingSegment(segment)) {
      pendingHeading = pendingHeading === null ? segment : `${pendingHeading}\n\n${segment}`;
      continue;
    }
    const merged: string = pendingHeading !== null ? `${pendingHeading}\n\n${segment}` : segment;
    pendingHeading = null;
    cleaned.push(merged);
  }
  if (pendingHeading !== null && flushTrailingHeading) {
    if (cleaned.length > 0) {
      cleaned[cleaned.length - 1] = `${cleaned[cleaned.length - 1]}\n\n${pendingHeading}`;
    } else {
      cleaned.push(pendingHeading);
    }
  }
  return cleaned;
};

/**
 * Splits an assistant reply into multiple chat bubbles **only** at explicit `<amber-split/>`
 * markers emitted by the model outside fenced code blocks and `$$` display math blocks.
 *
 * Replies without `<amber-split/>` always remain a single unified bubble regardless of blank lines,
 * headings, lists, or horizontal rules — eliminating mid-stream shattering and post-stream snap-back.
 */
export const splitExplicitAssistantBubbles = (
  text: string,
  stripIncompleteStreamingTail: boolean = false,
): string[] => {
  if (text.trim().length === 0) return [];
  const scanned: ExplicitScanResult = scanExplicitStructure(text, stripIncompleteStreamingTail);
  const rawSegments: string[] = scanned.completedSegments.slice();
  if (scanned.trailingSegment.length > 0) {
    rawSegments.push(scanned.trailingSegment);
  }
  if (rawSegments.length === 0) return [];
  if (rawSegments.length === 1) return rawSegments;
  return applyBubbleGuardrails(rawSegments, true);
};

/**
 * Completed-bubble projection for `paragraphBubbleMode`（整段气泡回复）：
 * - While `streaming=true`, commits only bubbles explicitly closed by `<amber-split/>` outside
 *   code/math fences, applying orphan-rule / orphan-heading guardrails without guessing on `\n\n`.
 * - Once `streaming=false`, returns the exact same bubbles as `splitExplicitAssistantBubbles(text, false)`.
 */
export const splitCompletedExplicitAssistantBubbles = (
  text: string,
  streaming: boolean,
): string[] => {
  if (text.trim().length === 0) return [];
  if (!streaming) return splitExplicitAssistantBubbles(text, false);
  const scanned: ExplicitScanResult = scanExplicitStructure(text, false);
  if (scanned.completedSegments.length === 0) return [];
  return applyBubbleGuardrails(scanned.completedSegments, false);
};

/**
 * Replaces explicit `<amber-split/>` markers outside code/math fences with clean paragraph breaks
 * (`\n\n`) for non-bubble views, clipboard copy, quote blocks, export, previews, and notifications.
 */
export const stripAssistantBubbleSplitMarkers = (
  text: string,
  stripIncompleteStreamingTail: boolean = false,
): string => {
  if (text.length === 0) return text;
  if (!text.includes('<')) return text;
  const scanned: ExplicitScanResult = scanExplicitStructure(text, stripIncompleteStreamingTail);
  if (!scanned.sawTagOrTail) return text;
  const segments: string[] = scanned.completedSegments.slice();
  if (scanned.trailingSegment.length > 0) {
    segments.push(scanned.trailingSegment);
  }
  if (segments.length === 0) return '';
  if (segments.length === 1) return segments[0];
  return segments.join('\n\n');
};

/**
 * Returns true if `trimmedLine` is a standalone `<amber-split/>` marker line.
 */
export const isStandaloneAssistantBubbleSplitLine = (trimmedLine: string): boolean =>
  STANDALONE_SPLIT_TAG_RE.test(trimmedLine);

const isSegmentedMarkdownHeadingLine = (trimmed: string): boolean => {
  let hashes: number = 0;
  while (hashes < trimmed.length && hashes < 6 && trimmed.charAt(hashes) === '#') {
    hashes++;
  }
  if (hashes < 1 || hashes > 6 || hashes >= trimmed.length) return false;
  const ch: string = trimmed.charAt(hashes);
  return ch === ' ' || ch === '\t';
};

const isSegmentedHorizontalRuleLine = (trimmed: string): boolean => {
  if (trimmed.length < 3) return false;
  const marker: string = trimmed.charAt(0);
  if (marker !== '-' && marker !== '*' && marker !== '_') return false;
  let count: number = 0;
  for (let i: number = 0; i < trimmed.length; i++) {
    const ch: string = trimmed.charAt(i);
    if (ch === marker) {
      count++;
    } else if (ch !== ' ' && ch !== '\t') {
      return false;
    }
  }
  return count >= 3;
};

const isSegmentedHangingLeadInLine = (trimmed: string): boolean => {
  if (isSegmentedMarkdownHeadingLine(trimmed) || isSegmentedHorizontalRuleLine(trimmed)) {
    return true;
  }
  if (trimmed.length > SEGMENTED_LEAD_IN_MAX_LENGTH) return false;
  return trimmed.endsWith(':')
    || trimmed.endsWith('：')
    || trimmed.endsWith(':**')
    || trimmed.endsWith('：**');
};

const isSegmentedListItemLine = (trimmed: string): boolean => {
  if (trimmed.length < 2) return false;
  const first: string = trimmed.charAt(0);
  if (first === '-' || first === '*' || first === '+') {
    const second: string = trimmed.charAt(1);
    return second === ' ' || second === '\t';
  }
  if (first >= '0' && first <= '9') {
    let idx: number = 0;
    while (idx < trimmed.length && idx < 9) {
      const ch: string = trimmed.charAt(idx);
      if (ch < '0' || ch > '9') break;
      idx++;
    }
    if (idx >= 1 && idx < trimmed.length) {
      const sep: string = trimmed.charAt(idx);
      if ((sep === '.' || sep === ')') && idx + 1 < trimmed.length) {
        const after: string = trimmed.charAt(idx + 1);
        return after === ' ' || after === '\t';
      }
    }
  }
  return false;
};

const hasLeadingListIndentation = (text: string, lineStart: number, lineContentEnd: number): boolean => {
  if (lineStart >= lineContentEnd) return false;
  const first: string = text.charAt(lineStart);
  if (first === '\t') return true;
  return lineStart + 1 < lineContentEnd && first === ' ' && text.charAt(lineStart + 1) === ' ';
};

/**
 * Segmented reply streaming commit policy aligned with iOS `ChatSegmentedMarkdownCommitPolicy`
 * and Android `committedSegmentedReplyPrefix`:
 * - Hard cap of 4 active streaming commits per bubble (`<= 5` total visible updates including the
 *   immediate final flush when `streaming=false`), with escalating thresholds `[160, 280, 450, 700]`.
 * - Groups short Markdown blocks and keeps headings, horizontal rules, short colon lead-ins (`<= 60`
 *   chars), and loose lists attached to their content.
 * - Never splits mid-line or inside fenced code (` ``` ` / `~~~`) or `$$` display math blocks.
 * - Explicit `<amber-split/>` markers outside code/math immediately commit the preceding bubble
 *   and reset the per-bubble commit budget for the next bubble.
 */
// Native JSONL streams separately into the reducer. Never commit its wire text as Markdown.
const streamsAsMarkdown = (tag: GenUiFenceTag): boolean => tag !== 'genui' && supportsInlineStreamingPreview(tag);

export const committedSegmentedReplyPrefix = (
  text: string,
  streaming: boolean,
  previouslyCommittedLength: number = 0,
): string => {
  if (!streaming) return text;
  if (text.length === 0) return '';

  const scannedLimit: number = text.endsWith('\r') ? text.length - 1 : text.length;
  const safePrevious: number = Math.min(Math.max(0, Math.floor(previouslyCommittedLength)), scannedLimit);

  let fenceMarker: GenUiFenceMarker | null = null;
  let fenceLen: number = 0;
  let activeGenUiTag: GenUiFenceTag | null = null;
  let insideMath: boolean = false;
  const blockContext = new GenUiBlockContext();
  let lastNonBlankContentEnd: number = 0;
  let uncommittedVisibleLength: number = 0;
  let commitsInCurrentBubble: number = 0;
  let needsFollowingContent: boolean = false;
  let inList: boolean = false;
  let pendingListCommitEnd: number = -1;
  let pendingListVisibleLength: number = 0;
  let committedEnd: number = 0;

  const tryCommit = (candidateEnd: number, candidateVisibleLength: number): boolean => {
    if (candidateEnd <= committedEnd) return false;
    if (commitsInCurrentBubble >= SEGMENTED_MAX_STREAMING_COMMITS_PER_BUBBLE) return false;
    const threshold: number = SEGMENTED_STREAMING_COMMIT_THRESHOLDS[commitsInCurrentBubble];
    if (candidateVisibleLength < threshold) return false;
    committedEnd = candidateEnd;
    commitsInCurrentBubble++;
    uncommittedVisibleLength = 0;
    return true;
  };

  const resetBubbleState = (newCommittedEnd: number): void => {
    committedEnd = Math.max(committedEnd, newCommittedEnd);
    commitsInCurrentBubble = 0;
    uncommittedVisibleLength = 0;
    needsFollowingContent = false;
    inList = false;
    pendingListCommitEnd = -1;
    pendingListVisibleLength = 0;
  };

  let lineStart: number = 0;
  let processedEnd: number = 0;
  while (lineStart < text.length) {
    let lineContentEnd: number = lineStart;
    while (lineContentEnd < text.length) {
      const ch: string = text.charAt(lineContentEnd);
      if (ch === '\n' || ch === '\r') break;
      lineContentEnd++;
    }
    if (lineContentEnd >= text.length) {
      // Incomplete trailing line: never commit mid-line for ordinary Markdown,
      // but allow inline streaming preview inside whitelisted old 4 GenUI fences
      // unless the trailing line could still become their closing fence.
      break;
    }
    const breakChar: string = text.charAt(lineContentEnd);
    if (breakChar === '\r' && lineContentEnd + 1 >= text.length) {
      // Hold a trailing CR until we know whether LF follows in the next chunk.
      break;
    }
    const lineEnd: number = (breakChar === '\r' && lineContentEnd + 1 < text.length && text.charAt(lineContentEnd + 1) === '\n')
      ? lineContentEnd + 2
      : lineContentEnd + 1;
    const rawLine: string = text.substring(lineStart, lineContentEnd);
    const trimmed: string = rawLine.trim();
    processedEnd = lineEnd;

    // 1. Inside fenced code block
    if (fenceMarker !== null) {
      let closedFence: boolean = false;
      if (isGenUiClosingFence(rawLine, fenceMarker, fenceLen)) {
        const closedGenUi: GenUiFenceTag | null = activeGenUiTag;
        fenceMarker = null;
        fenceLen = 0;
        activeGenUiTag = null;
        closedFence = true;
        if (closedGenUi !== null) {
          committedEnd = streamsAsMarkdown(closedGenUi) ? lineContentEnd : lineEnd;
          uncommittedVisibleLength = 0;
          needsFollowingContent = false;
          lastNonBlankContentEnd = lineContentEnd;
          lineStart = lineEnd;
          continue;
        }
      }
      if (activeGenUiTag !== null) {
        if (streamsAsMarkdown(activeGenUiTag)) {
          committedEnd = Math.max(committedEnd, lineEnd);
        }
        // Isolated `genui` fence stays uncommitted until closing fence arrives.
        lastNonBlankContentEnd = lineContentEnd;
        lineStart = lineEnd;
        continue;
      }
      if (trimmed.length > 0) {
        lastNonBlankContentEnd = lineContentEnd;
        uncommittedVisibleLength += trimmed.length;
      }
      needsFollowingContent = false;
      if (closedFence && !insideMath && !inList) {
        tryCommit(lineContentEnd, uncommittedVisibleLength);
      }
      lineStart = lineEnd;
      continue;
    }

    // 2. Inside display math block
    if (insideMath) {
      if (trimmed.length > 0) {
        lastNonBlankContentEnd = lineContentEnd;
        uncommittedVisibleLength += trimmed.length;
      }
      needsFollowingContent = false;
      if (trimmed.includes('$$')) {
        insideMath = false;
        if (!inList) {
          tryCommit(lineContentEnd, uncommittedVisibleLength);
        }
      }
      lineStart = lineEnd;
      continue;
    }

    const isTopLevel: boolean = blockContext.isTopLevel(rawLine);

    // 3. Blank line at top level
    if (trimmed.length === 0) {
      if (!needsFollowingContent && lastNonBlankContentEnd > committedEnd) {
        if (inList) {
          pendingListCommitEnd = lastNonBlankContentEnd;
          pendingListVisibleLength = uncommittedVisibleLength;
        } else {
          tryCommit(lastNonBlankContentEnd, uncommittedVisibleLength);
        }
      }
      lineStart = lineEnd;
      continue;
    }

    // 4. Explicit standalone <amber-split/> line
    if (trimmed.charAt(0) === '<' && isStandaloneAssistantBubbleSplitLine(trimmed)) {
      resetBubbleState(lastNonBlankContentEnd);
      lineStart = lineEnd;
      continue;
    }

    // 5. Resolve pending loose-list boundary before counting the next non-blank line
    const isListItem: boolean = isSegmentedListItemLine(trimmed);
    const isIndentedCont: boolean = hasLeadingListIndentation(text, lineStart, lineContentEnd);
    if (pendingListCommitEnd >= 0) {
      if (isListItem || isIndentedCont) {
        pendingListCommitEnd = -1;
        pendingListVisibleLength = 0;
      } else {
        tryCommit(pendingListCommitEnd, pendingListVisibleLength);
        pendingListCommitEnd = -1;
        pendingListVisibleLength = 0;
        inList = false;
      }
    }

    // 6. Inline <amber-split/> inside a completed line
    if (rawLine.includes('<') && SPLIT_TAG_RE.test(rawLine)) {
      const globalRe: RegExp = /<amber-split\s*\/?>/gi;
      let match: RegExpExecArray | null = null;
      let lastTagEndInLine: number = 0;
      let lastContentEndBeforeTag: number = lastNonBlankContentEnd;
      let nextMatch: RegExpExecArray | null = globalRe.exec(rawLine);
      while (nextMatch !== null) {
        match = nextMatch;
        const beforePart: string = rawLine.substring(lastTagEndInLine, match.index);
        if (beforePart.trim().length > 0) {
          const trimmedBeforeEnd: number = lastTagEndInLine + beforePart.trimEnd().length;
          lastContentEndBeforeTag = lineStart + trimmedBeforeEnd;
        }
        lastTagEndInLine = match.index + match[0].length;
        nextMatch = globalRe.exec(rawLine);
      }
      resetBubbleState(lastContentEndBeforeTag);
      const afterLastTag: string = rawLine.substring(lastTagEndInLine).trim();
      if (afterLastTag.length > 0) {
        lastNonBlankContentEnd = lineContentEnd;
        uncommittedVisibleLength = afterLastTag.length;
        needsFollowingContent = isSegmentedHangingLeadInLine(afterLastTag);
        inList = isSegmentedListItemLine(afterLastTag);
      }
      lineStart = lineEnd;
      continue;
    }

    // 7. Opening fenced code block (``` or ~~~)
    const opening: GenUiOpeningFence | null = parseGenUiOpeningFence(rawLine);
    if (opening !== null) {
      fenceMarker = opening.marker;
      fenceLen = opening.runLength;
      if (isTopLevel && opening.genUITag !== null) {
        activeGenUiTag = opening.genUITag;
        // Commit preceding prose independently; old 4 tags stream inline immediately,
        // while `genui` stays isolated until its closing fence.
        committedEnd = streamsAsMarkdown(opening.genUITag)
          ? lineEnd
          : Math.max(committedEnd, lastNonBlankContentEnd);
        uncommittedVisibleLength = 0;
        needsFollowingContent = false;
        inList = false;
        lastNonBlankContentEnd = lineContentEnd;
        lineStart = lineEnd;
        continue;
      }
      activeGenUiTag = null;
      lastNonBlankContentEnd = lineContentEnd;
      uncommittedVisibleLength += trimmed.length;
      needsFollowingContent = false;
      inList = false;
      lineStart = lineEnd;
      continue;
    }

    // 8. Opening (or single-line) display math block ($$)
    if (trimmed.startsWith('$$')) {
      const singleLineMath: boolean = trimmed.length >= 4 && trimmed.endsWith('$$');
      lastNonBlankContentEnd = lineContentEnd;
      uncommittedVisibleLength += trimmed.length;
      needsFollowingContent = false;
      inList = false;
      if (!singleLineMath) {
        insideMath = true;
      } else {
        tryCommit(lineContentEnd, uncommittedVisibleLength);
      }
      lineStart = lineEnd;
      continue;
    }

    // 9. Regular non-blank Markdown line
    lastNonBlankContentEnd = lineContentEnd;
    uncommittedVisibleLength += trimmed.length;
    needsFollowingContent = isSegmentedHangingLeadInLine(trimmed);
    inList = isListItem || (inList && isIndentedCont);
    lineStart = lineEnd;
  }

  let effectiveCommitted: number = committedEnd;
  if (activeGenUiTag !== null && streamsAsMarkdown(activeGenUiTag) &&
    fenceMarker !== null && scannedLimit > processedEnd) {
    const trailing: string = text.substring(processedEnd, scannedLimit);
    if (trailingLineMayBecomeClosingFence(trailing, fenceMarker)) {
      effectiveCommitted = Math.max(effectiveCommitted, processedEnd);
    } else {
      effectiveCommitted = Math.max(effectiveCommitted, scannedLimit);
    }
  }

  const finalEnd: number = Math.min(Math.max(effectiveCommitted, safePrevious), scannedLimit);
  return finalEnd > 0 ? text.substring(0, finalEnd) : '';
};

/**
 * Splits assistant text into visible bubbles for `paragraphBubbleMode`:
 * - While `streaming=true`, reveals only the coalesced committed prefix (`<= 4` streaming commits
 *   per bubble + explicit `<amber-split/>` whole-bubble commits), keeping trailing orphan headings
 *   and standalone horizontal rules suppressed until following content commits.
 * - Once `streaming=false`, flushes the full text immediately (`<= 5` total updates per bubble).
 */
export const splitCommittedSegmentedAssistantBubbles = (
  text: string,
  streaming: boolean,
  previouslyCommittedLength: number = 0,
): string[] => {
  if (text.trim().length === 0) return [];
  if (!streaming) return splitExplicitAssistantBubbles(text, false);
  const committedPrefix: string = committedSegmentedReplyPrefix(text, true, previouslyCommittedLength);
  if (committedPrefix.trim().length === 0) return [];
  const scanned: ExplicitScanResult = scanExplicitStructure(committedPrefix, false);
  const rawSegments: string[] = scanned.completedSegments.slice();
  if (scanned.trailingSegment.length > 0) {
    rawSegments.push(scanned.trailingSegment);
  }
  if (rawSegments.length === 0) return [];
  return applyBubbleGuardrails(rawSegments, false);
};

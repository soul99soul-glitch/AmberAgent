// assistant_bubble_split — 方案 A：模型显式 <amber-split/> 助手气泡分条、护栏与全路径剥离（纯 ArkTS，零 SDK 依赖）
// 100% 对齐 Android AssistantBubbleSplit.kt（commit a227227f8）。

export const ASSISTANT_BUBBLE_SPLIT_TAG: string = '<amber-split/>';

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

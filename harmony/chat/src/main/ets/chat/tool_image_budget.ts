// tool_image_budget — 请求期的工具图片预算。
//
// 每个模型步骤都会重发整段历史;手机/网页截图是 data URL,不设预算会让
// 50 步任务每步重复上传全部截图。规则(对齐 iOS IOSToolImageRequestBudget):
//   - 只保留最近 keepRecent 个带真实图片的工具结果;
//   - 更早结果里的图片换成稳定文本占位,同一位置的文字输出保留;
//   - 缺失 blob(文件丢失)一律换成文本,不占保留窗口;
//   - 占位结果继续计入步号,保证前缀稳定,不会每轮重新编号;
//   - 用户附件/生成图片属于顶层 message part,不改。
//
// 只改请求副本,不写回持久化消息。

import type {
  UIMessage, UIMessagePart, UIMessagePartAudio, UIMessagePartImage, UIMessagePartTool, UIMessagePartVideo,
} from './message.ts';
import { cloneUIMessageWithParts } from './message.ts';
import { isMissingBlobImage, isMissingBlobMedia } from './conversation_blobs.ts';
import {
  KEEP_RECENT_MEDIA_USER_TURNS, MAX_LOCAL_MEDIA_BYTES, mediaPartFileSizeBytes,
  formatEarlierMediaPlaceholder, formatHistoricalMediaPlaceholder,
} from './media_attachment_utils.ts';

export const TOOL_IMAGE_KEEP_RECENT: number = 2;
export const SCREEN_OR_VOICE_TOOL_IMAGE_KEEP_RECENT: number = 1;
export const TOOL_IMAGE_PLACEHOLDER_PREFIX: string = '[较早的截图已省略';
export const MISSING_TOOL_IMAGE_TEXT: string = '[截图文件缺失]';

export const isScreenOrVisualControlToolName = (toolName: string): boolean => {
  const clean: string = toolName.trim().toLowerCase();
  return clean === 'device_call'
    || clean === 'device_screen_snapshot'
    || clean === 'screen_screenshot'
    || clean === 'screen.snapshot'
    || clean === 'android_virtual_screen_run'
    || clean === 'android_virtual_screen_screenshot'
    || clean === 'wm_screenshot'
    || clean === 'wm_visual_snapshot';
};

export const toolImagePlaceholderText = (step: number, compactSummary: string = ''): string => {
  const summary: string = compactSummary.replace(/[\r\n]+/g, ' ').replace(/\s+/g, ' ').trim();
  if (summary.length === 0) {
    return `${TOOL_IMAGE_PLACEHOLDER_PREFIX}：第 ${step} 步]`;
  }
  const clipped: string = summary.length > 96 ? `${summary.substring(0, 95)}…` : summary;
  return `${TOOL_IMAGE_PLACEHOLDER_PREFIX}：第 ${step} 步 · ${clipped}]`;
};

const extractCompactVisualStepSummary = (tool: UIMessagePartTool): string => {
  const details: string[] = [];
  if (tool.input.trim().length > 0) {
    try {
      const parsed = JSON.parse(tool.input) as Record<string, Object>;
      if (parsed !== null && typeof parsed === 'object' && !Array.isArray(parsed)) {
        const remoteTool: string = typeof parsed['tool'] === 'string' ? (parsed['tool'] as string).trim() : '';
        const action: string = typeof parsed['action'] === 'string' ? (parsed['action'] as string).trim() : '';
        const task: string = typeof parsed['task'] === 'string' ? (parsed['task'] as string).trim() : '';
        const stepTitle: string = typeof parsed['stepTitle'] === 'string' ? (parsed['stepTitle'] as string).trim() : '';
        const url: string = typeof parsed['url'] === 'string' ? (parsed['url'] as string).trim() : '';
        const argsObj = parsed['arguments'];
        let nestedTask: string = '';
        if (argsObj !== null && typeof argsObj === 'object' && !Array.isArray(argsObj)) {
          const rec = argsObj as Record<string, Object>;
          const tVal = rec['task'] ?? rec['action'] ?? rec['app'] ?? rec['prompt'];
          if (typeof tVal === 'string' && tVal.trim().length > 0) nestedTask = tVal.trim();
        }
        const label: string = stepTitle || nestedTask || task || action || remoteTool || url;
        if (label.length > 0) details.push(label);
      }
    } catch (_e) {
      // Ignore non-JSON input
    }
  }
  for (let i: number = 0; i < tool.output.length; i++) {
    const outPart: UIMessagePart = tool.output[i];
    if (outPart.type !== 'text') continue;
    const raw: string = outPart.text.trim();
    if (raw.length === 0 || raw.startsWith(TOOL_IMAGE_PLACEHOLDER_PREFIX)) continue;
    try {
      const parsed = JSON.parse(raw) as Record<string, Object>;
      if (parsed !== null && typeof parsed === 'object' && !Array.isArray(parsed)) {
        const resultObj = parsed['result'];
        let resultSummary: string = '';
        if (typeof resultObj === 'string' && resultObj.trim().length > 0) {
          resultSummary = resultObj.trim();
        } else if (resultObj !== null && typeof resultObj === 'object' && !Array.isArray(resultObj)) {
          const resRec = resultObj as Record<string, Object>;
          const s = resRec['summary'] ?? resRec['message'] ?? resRec['text'];
          if (typeof s === 'string' && s.trim().length > 0) resultSummary = s.trim();
        }
        const topSummary = parsed['summary'] ?? parsed['message'] ?? parsed['deviceName'] ?? parsed['title'];
        const picked: string = resultSummary || (typeof topSummary === 'string' ? topSummary.trim() : '');
        if (picked.length > 0) {
          details.push(picked);
          break;
        }
      }
    } catch (_e) {
      // Plain text output is already preserved as a sibling text part
    }
  }
  return details.join(' → ');
};

export const resolveToolImageKeepRecent = (
  messages: UIMessage[],
  isVoiceCallActive: boolean = false,
): number => {
  if (isVoiceCallActive) return SCREEN_OR_VOICE_TOOL_IMAGE_KEEP_RECENT;
  let screenImageCount: number = 0;
  for (let i: number = messages.length - 1; i >= 0; i--) {
    if (messages[i].role === 'user') break;
    const parts: UIMessagePart[] = messages[i].parts;
    for (let j: number = 0; j < parts.length; j++) {
      const part: UIMessagePart = parts[j];
      if (part.type !== 'tool') continue;
      if (!isScreenOrVisualControlToolName(part.toolName)) continue;
      const scan = scanToolImages(part.output);
      if (scan.real > 0 || scan.dropped) {
        screenImageCount += Math.max(1, scan.real);
        if (screenImageCount >= 2) return SCREEN_OR_VOICE_TOOL_IMAGE_KEEP_RECENT;
      }
    }
  }
  return TOOL_IMAGE_KEEP_RECENT;
};

const isPlaceholderText = (part: UIMessagePart): boolean =>
  part.type === 'text' && part.text.startsWith(TOOL_IMAGE_PLACEHOLDER_PREFIX);

const scanToolImages = (output: UIMessagePart[]): {
  real: number; missing: number; dropped: boolean;
} => {
  let real: number = 0;
  let missing: number = 0;
  let dropped: boolean = false;
  for (const part of output) {
    if (part.type === 'image') {
      if (isMissingBlobImage(part)) missing++;
      else real++;
    } else if (isPlaceholderText(part)) {
      dropped = true;
    }
  }
  return { real, missing, dropped };
};

interface LocatedToolResult {
  messageIndex: number;
  partIndex: number;
  imageCount: number;
  hasMissing: boolean;
}

const transformToolOutput = (
  output: UIMessagePart[], placeholder: string, keepImages: number,
): UIMessagePart[] => {
  let changed: boolean = false;
  let remaining: number = scanToolImages(output).real;
  const next: UIMessagePart[] = output.map((part: UIMessagePart): UIMessagePart => {
    if (part.type !== 'image') return part;
    if (isMissingBlobImage(part)) {
      changed = true;
      return { type: 'text', text: MISSING_TOOL_IMAGE_TEXT, metadata: null };
    }
    if (remaining-- <= keepImages) return part;
    changed = true;
    return { type: 'text', text: placeholder, metadata: null };
  });
  return changed ? next : output;
};

const budgetToolPart = (
  tool: UIMessagePartTool, step: number, keepImages: number, imageCount: number,
): UIMessagePartTool => {
  const summary: string = keepImages < imageCount ? extractCompactVisualStepSummary(tool) : '';
  const nextOutput: UIMessagePart[] = transformToolOutput(
    tool.output, toolImagePlaceholderText(step, summary), keepImages);
  if (nextOutput === tool.output) return tool;
  return {
    type: 'tool', toolCallId: tool.toolCallId, toolName: tool.toolName,
    input: tool.input, output: nextOutput, approvalState: tool.approvalState, metadata: tool.metadata,
  };
};

interface ToolImageReplacement {
  step: number;
  keepImages: number;
  imageCount: number;
}

export const applyToolImageRequestBudget = (
  messages: UIMessage[], keepRecent: number = TOOL_IMAGE_KEEP_RECENT,
): UIMessage[] => {
  const located: LocatedToolResult[] = [];
  for (let messageIndex: number = 0; messageIndex < messages.length; messageIndex++) {
    const parts: UIMessagePart[] = messages[messageIndex].parts;
    for (let partIndex: number = 0; partIndex < parts.length; partIndex++) {
      const part: UIMessagePart = parts[partIndex];
      if (part.type !== 'tool') continue;
      const scan = scanToolImages(part.output);
      if (scan.real > 0) {
        located.push({
          messageIndex, partIndex, imageCount: scan.real, hasMissing: scan.missing > 0,
        });
      } else if (scan.missing > 0) {
        located.push({
          messageIndex, partIndex, hasMissing: true, imageCount: 0,
        });
      } else if (scan.dropped) {
        located.push({
          messageIndex, partIndex, hasMissing: false, imageCount: 0,
        });
      }
    }
  }
  let remaining: number = Math.max(0, keepRecent);
  const replacements: Map<string, ToolImageReplacement> = new Map<string, ToolImageReplacement>();
  for (let index: number = located.length - 1; index >= 0; index--) {
    const entry: LocatedToolResult = located[index];
    const keepImages: number = Math.min(remaining, entry.imageCount);
    remaining -= keepImages;
    if (keepImages < entry.imageCount || entry.hasMissing) {
      replacements.set(`${entry.messageIndex}:${entry.partIndex}`, {
        step: index + 1, keepImages: keepImages, imageCount: entry.imageCount,
      });
    }
  }
  if (replacements.size === 0) return messages;
  return messages.map((message: UIMessage, messageIndex: number): UIMessage => {
    let changed: boolean = false;
    const parts: UIMessagePart[] = message.parts.map((part: UIMessagePart, partIndex: number): UIMessagePart => {
      if (part.type !== 'tool') return part;
      const key: string = `${messageIndex}:${partIndex}`;
      const replacement: ToolImageReplacement | undefined = replacements.get(key);
      if (replacement === undefined) return part;
      changed = true;
      return budgetToolPart(part, replacement.step, replacement.keepImages, replacement.imageCount);
    });
    if (!changed) return message;
    return cloneUIMessageWithParts(message, parts);
  });
};

export const countToolImageParts = (messages: UIMessage[]): number => {
  let count: number = 0;
  for (const message of messages) {
    for (const part of message.parts) {
      if (part.type !== 'tool') continue;
      for (const child of part.output) {
        if (child.type === 'image' && !isMissingBlobImage(child as UIMessagePartImage)) count++;
      }
    }
  }
  return count;
};

// Contract §3.3 跨轮媒体载荷裁剪：仅保留最近 keepRecentUserTurns（默认 2）轮用户消息中的音视频原始二进制；
// 更早轮次或缺失文件的音视频在出站请求副本中降级为轻量文本占位，绝不修改原始持久化历史。
export const applyUserMediaRequestBudget = (
  messages: UIMessage[],
  keepRecentUserTurns: number = KEEP_RECENT_MEDIA_USER_TURNS,
  isMediaAvailable?: (url: string) => boolean,
): UIMessage[] => {
  const userIndices: number[] = [];
  for (let i: number = 0; i < messages.length; i++) {
    if (messages[i].role === 'user') userIndices.push(i);
  }
  const keepCount: number = Math.max(0, keepRecentUserTurns);
  const keepSet: Set<number> = new Set<number>();
  // 本轮已由发送门控检查。只有剩余空间足够才随请求重传上一轮音视频。
  let remainingBytes: number = MAX_LOCAL_MEDIA_BYTES;
  for (let i: number = userIndices.length - 1; i >= Math.max(0, userIndices.length - keepCount); i--) {
    const index: number = userIndices[i];
    let mediaBytes: number = 0;
    for (const part of messages[index].parts) {
      if (part.type === 'video' || part.type === 'audio') {
        mediaBytes += mediaPartFileSizeBytes(part.url, part.metadata) ?? 0;
      } else if (part.type === 'image') {
        remainingBytes -= mediaPartFileSizeBytes(part.url, part.metadata) ?? 0;
      }
    }
    if (i === userIndices.length - 1 || mediaBytes <= remainingBytes) {
      keepSet.add(index);
      remainingBytes -= mediaBytes;
    }
  }
  let anyChanged: boolean = false;
  const result: UIMessage[] = messages.map((message: UIMessage, messageIndex: number): UIMessage => {
    const keepMediaInThisMessage: boolean = message.role === 'user' && keepSet.has(messageIndex);
    let msgChanged: boolean = false;
    const nextParts: UIMessagePart[] = message.parts.map((part: UIMessagePart): UIMessagePart => {
      if (part.type !== 'video' && part.type !== 'audio') return part;
      const mediaPart: UIMessagePartVideo | UIMessagePartAudio = part;
      const missing: boolean = isMissingBlobMedia(mediaPart)
        || (keepMediaInThisMessage && isMediaAvailable !== undefined && !isMediaAvailable(mediaPart.url));
      if (missing) {
        msgChanged = true;
        return { type: 'text', text: formatHistoricalMediaPlaceholder(mediaPart), metadata: null };
      }
      if (keepMediaInThisMessage) return part;
      msgChanged = true;
      return { type: 'text', text: formatEarlierMediaPlaceholder(mediaPart), metadata: null };
    });
    if (!msgChanged) return message;
    anyChanged = true;
    return cloneUIMessageWithParts(message, nextParts);
  });
  return anyChanged ? result : messages;
};

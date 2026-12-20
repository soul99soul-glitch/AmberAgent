// OpenAI Responses API 请求构建(纯逻辑,无 IO)
//
// Android 基准: ResponseAPI.kt
//   buildRequestBody(:605-717) / buildMessages(:727-850)
//   addAssistantItems / addUserItems / addContentItem
//   openAIResponsesReasoningEffort(:1391) / isOnlyTextPart(:1400)
//   resolveResponseProviderCapabilities(:1414) / supportsResponsesResume(:1438)
//   withoutSamplingParamsIfNeeded / withForcedStream
//
// 与 Chat Completions 的差异: input 数组、instructions、reasoning{summary,effort}、
// function_call / function_call_output item、store 门控。

import type { JsonObject, JsonValue } from './json.ts';
import type {
  MessageRole, UIMessage, UIMessagePart, UIMessagePartAudio, UIMessagePartCrossDeviceCard, UIMessagePartImage,
  UIMessagePartReasoning, UIMessagePartTool, UIMessagePartText, UIMessagePartVideo,
} from './message.ts';
import { isValidToUpload } from './message.ts';
import { formatCrossDeviceCardForModel } from './cross_device_card.ts';
import { formatHistoricalMediaPlaceholder } from './media_attachment_utils.ts';
import type {
  ChatModel, CustomBody, ProviderSettingOpenAI, ReasoningLevel, TextGenerationParams,
} from './provider_model.ts';
import { reasoningLevelIsEnabled } from './provider_model.ts';
import {
  groupPartsByToolBoundary, hostOf, isModelAllowTemperature, mergeCustomBody,
} from './openai_request.ts';
import type { ImageEncoder, PartGroup } from './openai_request.ts';

// ===== capabilities / resume 门控 =====

export interface ResponseProviderCapabilities {
  supportsReasoningSummary: boolean;
  supportEncryptedContent: boolean;
  supportsStoredResponses: boolean;
}

export const resolveResponseProviderCapabilities = (host: string): ResponseProviderCapabilities => {
  if (host === 'ark.cn-beijing.volces.com') {
    return { supportsReasoningSummary: false, supportEncryptedContent: false, supportsStoredResponses: false };
  }
  if (host === 'api.openai.com') {
    return { supportsReasoningSummary: true, supportEncryptedContent: true, supportsStoredResponses: true };
  }
  return { supportsReasoningSummary: true, supportEncryptedContent: true, supportsStoredResponses: false };
};

/** P6-01 严格适用:官方 api.openai.com + api_key + useResponseApi */
export const supportsResponsesResume = (setting: ProviderSettingOpenAI): boolean =>
  setting.useResponseApi === true &&
  setting.authMode === 'api_key' &&
  setting.baseUrl.startsWith('https://') &&
  resolveResponseProviderCapabilities(hostOf(setting.baseUrl)).supportsStoredResponses === true;

// openAIResponsesReasoningEffort(:1391) — AUTO→null; OFF→low; xhigh/max→high
export const openAIResponsesReasoningEffort = (level: ReasoningLevel): string | null => {
  switch (level) {
    case 'auto': return null;
    case 'off': return 'low';
    case 'low': return 'low';
    case 'medium': return 'medium';
    case 'high':
    case 'xhigh':
    case 'max': return 'high';
    default: return null;
  }
};

// ===== resume 类型 =====

export interface ResponseCursor {
  responseId: string;
  sequence: number;
  providerId: string;
  terminalStatus?: 'completed';
}

export interface ResponsesResumeRequest {
  runId: string;
  resumeFrom: ResponseCursor | null;
}

export interface ResponseResumeStore {
  save(runId: string, responseId: string, sequence: number, providerId: string): Promise<void>;
  load(runId: string): Promise<ResponseCursor | null>;
  clear(runId: string): Promise<void>;
}

export const responsesResumeUrl = (setting: ProviderSettingOpenAI, cursor: ResponseCursor): string => {
  if (!supportsResponsesResume(setting) || cursor.providerId !== setting.id) {
    throw new Error('Responses resume requires the original official OpenAI provider');
  }
  if (!/^resp_[A-Za-z0-9_-]+$/.test(cursor.responseId) || !Number.isSafeInteger(cursor.sequence) || cursor.sequence < 0) {
    throw new Error('Invalid Responses resume cursor');
  }
  return `${setting.baseUrl.replace(/\/$/, '')}/responses/${cursor.responseId}?stream=true&starting_after=${cursor.sequence}`;
};

export interface BuildResponsesRequestOpts {
  messages: UIMessage[];
  params: TextGenerationParams;
  setting: ProviderSettingOpenAI;
  stream: boolean;
  resume?: ResponsesResumeRequest | null;
  encodeImage?: ImageEncoder;
}

// ===== helpers =====

const isOnlyTextParts = (parts: UIMessagePart[]): boolean => {
  const gonnaSend = parts.filter((p: UIMessagePart): boolean =>
    p.type === 'text' || p.type === 'image' || p.type === 'video' || p.type === 'audio' || p.type === 'crossDeviceCard');
  const texts = parts.filter((p: UIMessagePart): boolean => p.type === 'text');
  return gonnaSend.length === texts.length && texts.length === 1;
};

const metaStr = (part: UIMessagePart, key: string): string | null => {
  const meta = (part as { metadata?: JsonObject }).metadata;
  if (meta === undefined || meta === null) return null;
  const v = meta[key];
  return typeof v === 'string' ? v : null;
};

// ===== input items =====

const addContentItem = (
  out: JsonValue[], role: MessageRole, parts: UIMessagePart[], encodeImage?: ImageEncoder,
): void => {
  if (parts.length === 0) return;
  if (isOnlyTextParts(parts)) {
    const textPart = parts[0] as UIMessagePartText;
    out.push({ role, content: textPart.text });
    return;
  }
  // Easy input messages retain their role but use input content types, including assistant image history.
  const content: JsonObject[] = [];
  for (const part of parts) {
    if (part.type === 'text') {
      content.push({
        type: 'input_text',
        text: part.text,
      });
    } else if (part.type === 'crossDeviceCard') {
      content.push({
        type: 'input_text',
        text: formatCrossDeviceCardForModel(part as UIMessagePartCrossDeviceCard),
      });
    } else if (part.type === 'image') {
      const img = part as UIMessagePartImage;
      const encode: ImageEncoder | undefined = encodeImage;
      if (encode === undefined) {
        throw new Error(`image encoding requires injected ImageEncoder (url: ${img.url})`);
      }
      const encoded = encode(img.url);
      content.push({
        type: 'input_image',
        image_url: encoded,
      });
    } else if (part.type === 'video' || part.type === 'audio') {
      // Contract §2.1 & §2.2(4): Responses API 不支持原生音视频，历史轮次温和降级为文本占位
      content.push({
        type: 'input_text',
        text: formatHistoricalMediaPlaceholder(part as UIMessagePartVideo | UIMessagePartAudio),
      });
    }
  }
  out.push({ role, content });
};

const addUserItems = (out: JsonValue[], message: UIMessage, encodeImage?: ImageEncoder): void => {
  const contentParts = message.parts.filter(
    (p: UIMessagePart): boolean =>
      p.type === 'text' || p.type === 'image' || p.type === 'video' || p.type === 'audio' || p.type === 'crossDeviceCard',
  );
  if (contentParts.length > 0) {
    addContentItem(out, 'user', contentParts, encodeImage);
  }
};

const functionCallOutput = (tool: UIMessagePartTool, encodeImage?: ImageEncoder): JsonValue => {
  if (!tool.output.some((part: UIMessagePart): boolean => part.type === 'image')) {
    return tool.output.filter((part: UIMessagePart): part is UIMessagePartText => part.type === 'text')
      .map((part: UIMessagePartText): string => part.text).join('\n');
  }
  const output: JsonValue[] = [];
  for (const part of tool.output) {
    if (part.type === 'text') output.push({ type: 'input_text', text: part.text });
    else if (part.type === 'image') {
      if (encodeImage === undefined) {
        throw new Error(`image encoding requires injected ImageEncoder (url: ${part.url})`);
      }
      output.push({ type: 'input_image', image_url: encodeImage(part.url) });
    }
  }
  return output;
};

const addAssistantItems = (out: JsonValue[], message: UIMessage, encodeImage?: ImageEncoder): void => {
  const groups = groupPartsByToolBoundary(message.parts);
  const contentBuffer: UIMessagePart[] = [];

  const flushContent = (): void => {
    if (contentBuffer.length > 0) {
      addContentItem(out, 'assistant', [...contentBuffer], encodeImage);
      contentBuffer.length = 0;
    }
  };

  for (const group of groups as PartGroup[]) {
    if (group.kind === 'content') {
      for (const part of group.parts) {
        if (part.type === 'reasoning') {
          const reasoningId = metaStr(part, 'reasoning_id');
          if (reasoningId === null || reasoningId.trim().length === 0) continue;
          flushContent();
          const r = part as UIMessagePartReasoning;
          const item: JsonObject = {
            type: 'reasoning',
            summary: [{ type: 'summary_text', text: r.reasoning }],
          };
          item['id'] = reasoningId;
          const encrypted = metaStr(part, 'encrypted_content');
          if (encrypted !== null) item['encrypted_content'] = encrypted;
          out.push(item);
        } else if (part.type === 'image') {
          const callId = metaStr(part, 'openai_image_call_id');
          if (callId !== null) {
            flushContent();
            out.push({ type: 'image_generation_call', id: callId });
          } else {
            contentBuffer.push(part);
          }
        } else if (part.type === 'text' || part.type === 'video' || part.type === 'audio') {
          contentBuffer.push(part);
        }
      }
    } else {
      flushContent();
      for (const tool of group.tools) {
        const callId: string = metaStr(tool, 'openai_call_id') ?? tool.toolCallId;
        out.push({
          type: 'function_call',
          call_id: callId,
          name: tool.toolName,
          arguments: tool.input,
        });
        out.push({
          type: 'function_call_output',
          call_id: callId,
          output: functionCallOutput(tool, encodeImage),
        });
      }
    }
  }
  flushContent();
};

export const buildResponsesInput = (
  messages: UIMessage[], encodeImage?: ImageEncoder,
): JsonValue[] => {
  const out: JsonValue[] = [];
  for (const message of messages) {
    if (!isValidToUpload(message) || message.role === 'system') continue;
    if (message.role === 'assistant') {
      addAssistantItems(out, message, encodeImage);
    } else {
      addUserItems(out, message, encodeImage);
    }
  }
  return out;
};

export const SIWC_PREVIEW_FORBIDDEN_FIELDS: ReadonlyArray<string> = [
  'background',
  'conversation',
  'max_output_tokens',
  'max_tool_calls',
  'metadata',
  'moderation',
  'multi_agent',
  'previous_response_id',
  'prompt',
  'prompt_cache_retention',
  'safety_identifier',
  'temperature',
  'top_logprobs',
  'top_p',
  'truncation',
  'user',
];

const SIWC_UNSUPPORTED_TOOL_TYPES: ReadonlyArray<string> = [
  'image_generation',
  'file_search',
  'code_interpreter',
  'computer',
  'mcp',
  'tool_search',
  'programmatic_tool_calling',
];

const isJsonObject = (v: JsonValue | undefined): v is JsonObject =>
  v !== undefined && v !== null && typeof v === 'object' && !Array.isArray(v);

const isSiwcUnsupportedToolType = (toolType: string): boolean =>
  SIWC_UNSUPPORTED_TOOL_TYPES.indexOf(toolType) >= 0 || toolType.startsWith('computer_use');

const normalizeSiwcFunctionTool = (tool: JsonObject): JsonObject | null => {
  const nameRaw: JsonValue | undefined = tool['name'];
  if (typeof nameRaw !== 'string' || nameRaw.trim().length === 0) return null;
  const out: JsonObject = {
    type: 'function',
    name: nameRaw.trim(),
  };
  const descRaw: JsonValue | undefined = tool['description'];
  if (typeof descRaw === 'string') {
    out['description'] = descRaw;
  }
  const paramsRaw: JsonValue | undefined = tool['parameters'];
  if (isJsonObject(paramsRaw)) {
    const normalizedParams: JsonObject = { ...paramsRaw };
    if (typeof normalizedParams['type'] !== 'string') {
      normalizedParams['type'] = 'object';
    }
    if (!isJsonObject(normalizedParams['properties'])) {
      normalizedParams['properties'] = {};
    }
    out['parameters'] = normalizedParams;
  } else {
    out['parameters'] = { type: 'object', properties: {} };
  }
  out['strict'] = typeof tool['strict'] === 'boolean' ? tool['strict'] : false;
  return out;
};

const sanitizeSiwcToolItem = (tool: JsonValue): JsonObject | null => {
  if (!isJsonObject(tool)) return null;
  const rawType: JsonValue | undefined = tool['type'];
  if (typeof rawType !== 'string' || rawType.trim().length === 0) return null;
  const toolType: string = rawType.trim();
  if (isSiwcUnsupportedToolType(toolType)) return null;
  if (toolType === 'function') {
    return normalizeSiwcFunctionTool(tool);
  }
  if (toolType === 'namespace') {
    const nestedRaw: JsonValue | undefined = tool['tools'];
    if (!Array.isArray(nestedRaw)) return null;
    const cleanedNested: JsonValue[] = [];
    for (const inner of nestedRaw) {
      const sanitized: JsonValue | null = sanitizeSiwcToolItem(inner);
      if (sanitized !== null) cleanedNested.push(sanitized);
    }
    if (cleanedNested.length === 0) return null;
    return { ...tool, tools: cleanedNested };
  }
  return tool;
};

const sanitizeSiwcInputItems = (inputVal: JsonValue | undefined): JsonValue[] => {
  if (typeof inputVal === 'string') return [{ role: 'user', content: inputVal }];
  if (!Array.isArray(inputVal)) return [];
  const out: JsonValue[] = [];
  for (const item of inputVal) {
    if (!isJsonObject(item)) {
      out.push(item);
      continue;
    }
    const itemType: string = typeof item['type'] === 'string' ? item['type'] as string : '';
    if (/^(image_generation|file_search|code_interpreter|computer|tool_search)_call(_output)?$/.test(itemType)
      || itemType === 'tool_search_output' || itemType.startsWith('mcp_')) continue;
    if (itemType === 'additional_tools') {
      const tools = Array.isArray(item.tools) ? item.tools.map(sanitizeSiwcToolItem).filter(isJsonObject) : [];
      if (tools.length > 0) out.push({ ...item, role: 'developer', tools });
      continue;
    }
    if (item['role'] === 'system') {
      // SIWC Preview 禁止 { type: 'message', role: 'system' }，转为 developer role
      const converted: JsonObject = { ...item, role: 'developer' };
      out.push(converted);
      continue;
    }
    out.push(item);
  }
  return out;
};

export const sanitizeSiwcResponsesRequestBody = (body: JsonObject): JsonObject => {
  const out: JsonObject = { ...body };
  for (const forbidden of SIWC_PREVIEW_FORBIDDEN_FIELDS) {
    delete out[forbidden];
  }
  delete out['programmatic_tool_calling'];
  out['store'] = false;
  out['stream'] = true;

  const input = sanitizeSiwcInputItems(out.input);
  const local: JsonObject[] = [];
  const topLevel: JsonObject[] = [];
  if (Array.isArray(out.tools)) {
    for (const tool of out.tools) {
      const cleaned = sanitizeSiwcToolItem(tool);
      if (cleaned === null) continue;
      if (cleaned.type === 'function' || cleaned.type === 'custom') local.push(cleaned);
      else topLevel.push(cleaned);
    }
    if (topLevel.length > 0) out.tools = topLevel;
    else delete out.tools;
  }
  // Preserve local function names in calls and outputs without inventing a namespace.
  if (local.length > 0) input.unshift({ type: 'additional_tools', role: 'developer', tools: local });
  out.input = input;
  const choice = out.tool_choice;
  if (isJsonObject(choice) && typeof choice.type === 'string' && isSiwcUnsupportedToolType(choice.type)) {
    delete out.tool_choice;
  } else if (choice === 'required' && topLevel.length === 0
    && !input.some(item => isJsonObject(item) && item.type === 'additional_tools')) {
    delete out.tool_choice;
  }
  return out;
};

// ===== buildRequestBody =====

export const buildResponsesRequestBody = (opts: BuildResponsesRequestOpts): JsonObject => {
  const { messages, params, setting, stream } = opts;
  const isSiwc: boolean = setting.authMode === 'chatgpt_siwc';
  const effectiveStream: boolean = isSiwc ? true : stream;
  const host = hostOf(isSiwc ? 'https://api.openai.com/v1' : setting.baseUrl);
  const capabilities = resolveResponseProviderCapabilities(host);
  const resume = isSiwc ? null : (opts.resume ?? null);
  const model: ChatModel = params.model;

  const body: JsonObject = {
    model: model.modelId,
    stream: effectiveStream,
  };

  // store 门控:SIWC 强制 false;resume → true;image_generation 无 resume 时省略(服务端拒绝
  // store=false);其余 → false(与 Android ResponseAPI.buildRequestBody 一致)
  const hasImageGeneration = !isSiwc && model.tools.indexOf('image_generation') >= 0;
  if (isSiwc) {
    body['store'] = false;
  } else if (resume !== null) {
    body['store'] = true;
  } else if (!hasImageGeneration) {
    body['store'] = false;
  }

  if (!isSiwc) {
    if (isModelAllowTemperature(model)) {
      if (params.temperature !== null) body['temperature'] = params.temperature;
      if (params.topP !== null) body['top_p'] = params.topP;
    }
    if (params.maxTokens !== null) body['max_output_tokens'] = params.maxTokens;
  }

  const systemMessages = messages.filter((m: UIMessage): boolean => m.role === 'system');
  if (systemMessages.length > 0) {
    const texts: string[] = [];
    const sources: UIMessage[] = isSiwc ? systemMessages : [systemMessages[0]];
    for (const sysMsg of sources) {
      for (const p of sysMsg.parts) {
        if (p.type === 'text') texts.push((p as UIMessagePartText).text);
      }
    }
    if (texts.length > 0) {
      body['instructions'] = texts.join('\n\n');
    }
  }

  body['input'] = buildResponsesInput(messages, opts.encodeImage);

  if (model.abilities.indexOf('reasoning') >= 0 && reasoningLevelIsEnabled(params.reasoningLevel)) {
    const reasoning: JsonObject = {};
    if (capabilities.supportsReasoningSummary) {
      reasoning['summary'] = 'auto';
    }
    const effort = openAIResponsesReasoningEffort(params.reasoningLevel);
    if (effort !== null) reasoning['effort'] = effort;
    body['reasoning'] = reasoning;
    if (capabilities.supportEncryptedContent) {
      body['include'] = ['reasoning.encrypted_content'];
    }
  }

  const toolDefinitions: JsonObject[] = [];
  if (model.abilities.indexOf('tool') >= 0) {
    for (const tool of params.tools) {
      toolDefinitions.push({
        type: 'function',
        name: tool.name,
        description: tool.description,
        parameters: tool.parameters,
        strict: false,
      });
    }
  }
  for (const builtIn of model.tools) {
    if (builtIn === 'search') {
      toolDefinitions.push({ type: 'web_search' });
    } else if (builtIn === 'image_generation' && !isSiwc) {
      toolDefinitions.push({ type: 'image_generation', model: 'gpt-image-2' });
    }
  }
  if (toolDefinitions.length > 0) {
    body['tools'] = toolDefinitions;
  }

  let out = mergeCustomBody(body, params.customBody);
  if (!isModelAllowTemperature(model)) {
    const clone: JsonObject = { ...out };
    delete clone['temperature'];
    delete clone['top_p'];
    out = clone;
  }
  out = { ...out, stream: effectiveStream };
  // An explicit resumable stream must keep running when its local connection drops.
  if (resume !== null && effectiveStream) {
    out['background'] = true;
    out['store'] = true;
  }
  if (isSiwc) {
    return sanitizeSiwcResponsesRequestBody(out);
  }
  return out;
};

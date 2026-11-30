// cloud_tts_protocol.ts — 云端流式 TTS 协议构造与解码（OpenAI 兼容 / MiniMax T2A v2 / CosyVoice）
// 纯 ArkTS，零 SDK 依赖，对齐 iOS CloudTTSProviders.swift。

import type { TtsEngineProfile } from './voice_settings.ts';
import {
  clampSpeechSpeed, ttsProviderDefaultModel, ttsProviderDefaultVoiceId, ttsProviderDisplayName,
} from './voice_settings.ts';

export type CloudTtsResponseMode = 'binary' | 'minimax_hex' | 'dashscope_url';

export interface CloudTtsHttpRequestSpec {
  url: string;
  headers: Record<string, string>;
  bodyJson: string;
  responseMode: CloudTtsResponseMode;
}

const KNOWN_V1_HOSTS: string[] = [
  'api.openai.com', 'api.minimax.io', 'api.minimaxi.com', 'api.siliconflow.cn',
];

const MINIMAX_EMOTIONS: string[] = [
  'happy', 'sad', 'angry', 'fearful', 'disgusted', 'surprised', 'neutral',
];

interface ParsedUrlParts {
  scheme: string;
  hostPort: string;
  host: string;
  path: string;
  query: string;
}

const parseHttpUrl = (rawUrl: string): ParsedUrlParts | null => {
  const trimmed: string = rawUrl.trim();
  if (trimmed.length === 0 || trimmed.indexOf('#') >= 0) return null;
  const schemeSep: number = trimmed.indexOf('://');
  if (schemeSep <= 0) return null;
  const scheme: string = trimmed.substring(0, schemeSep).toLowerCase();
  if (scheme !== 'https' && scheme !== 'http') return null;

  const afterScheme: string = trimmed.substring(schemeSep + 3);
  const slashIdx: number = afterScheme.indexOf('/');
  const queryIdx: number = afterScheme.indexOf('?');
  let authorityEnd: number = afterScheme.length;
  if (slashIdx >= 0 && slashIdx < authorityEnd) authorityEnd = slashIdx;
  if (queryIdx >= 0 && queryIdx < authorityEnd) authorityEnd = queryIdx;

  const authority: string = afterScheme.substring(0, authorityEnd);
  if (authority.length === 0 || authority.indexOf('@') >= 0) return null;
  const colonIdx: number = authority.indexOf(':');
  const host: string = (colonIdx >= 0 ? authority.substring(0, colonIdx) : authority).toLowerCase();
  if (host.length === 0) return null;

  const rest: string = afterScheme.substring(authorityEnd);
  const qPos: number = rest.indexOf('?');
  const path: string = qPos >= 0 ? rest.substring(0, qPos) : rest;
  const query: string = qPos >= 0 ? rest.substring(qPos + 1) : '';
  return { scheme, hostPort: authority, host, path, query };
};

export const buildCloudHttpEndpoint = (baseUrl: string, suffix: string): string | null => {
  const parsed: ParsedUrlParts | null = parseHttpUrl(baseUrl);
  if (parsed === null) return null;
  let path: string = parsed.path;
  while (path.endsWith('/')) {
    path = path.substring(0, path.length - 1);
  }
  if (suffix.length > 0 && !path.endsWith(suffix)) {
    if (path.length === 0 && KNOWN_V1_HOSTS.indexOf(parsed.host) >= 0) {
      path = '/v1';
    }
    path += suffix;
  }
  const queryPart: string = parsed.query.length > 0 ? `?${parsed.query}` : '';
  return `${parsed.scheme}://${parsed.hostPort}${path}${queryPart}`;
};

export const buildOpenAISpeechEndpoint = (baseUrl: string): string | null =>
  buildCloudHttpEndpoint(baseUrl, '/audio/speech');

export const buildMiniMaxEndpoint = (baseUrl: string, groupId: string): string | null => {
  const endpoint: string | null = buildCloudHttpEndpoint(baseUrl, '/t2a_v2');
  if (endpoint === null) return null;
  const gid: string = groupId.trim();
  if (gid.length === 0) return endpoint;
  if (endpoint.indexOf('GroupId=') >= 0) return endpoint;
  const sep: string = endpoint.indexOf('?') >= 0 ? '&' : '?';
  return `${endpoint}${sep}GroupId=${encodeURIComponent(gid)}`;
};

export const buildDashScopeSpeechEndpoint = (baseUrl: string): string | null => {
  const parsed: ParsedUrlParts | null = parseHttpUrl(baseUrl);
  if (parsed === null || parsed.scheme !== 'https') return null;
  if (parsed.host !== 'dashscope.aliyuncs.com' && !parsed.host.endsWith('.cn-beijing.maas.aliyuncs.com')) {
    return null;
  }
  return `https://${parsed.hostPort}/api/v1/services/audio/tts/SpeechSynthesizer`;
};

export const buildCloudTtsRequest = (
  text: string,
  profile: TtsEngineProfile,
  apiKey: string,
  resolvedBaseUrl: string,
): CloudTtsHttpRequestSpec => {
  const trimmedText: string = text.trim();
  if (trimmedText.length === 0) {
    throw new Error('语音合成文本为空');
  }
  const trimmedKey: string = apiKey.trim();
  if (trimmedKey.length === 0) {
    const label: string = profile.name.trim().length > 0
      ? profile.name.trim() : ttsProviderDisplayName(profile.provider);
    throw new Error(`${label} 尚未配置 API Key`);
  }
  if (profile.provider === 'system') {
    throw new Error('系统语音应直接走 CoreSpeechKit');
  }

  const headers: Record<string, string> = {
    'Authorization': `Bearer ${trimmedKey}`,
    'Content-Type': 'application/json',
  };
  const speed: number = clampSpeechSpeed(profile.speed);

  if (profile.provider === 'cosyvoice') {
    const dashScopeUrl: string | null = buildDashScopeSpeechEndpoint(resolvedBaseUrl);
    if (dashScopeUrl !== null) {
      const model: string = profile.model.trim().length === 0 || profile.model === ttsProviderDefaultModel('cosyvoice')
        ? 'cosyvoice-v2' : profile.model.trim();
      const voice: string = profile.voiceId.trim().length === 0 || profile.voiceId.startsWith('FunAudioLLM/')
        ? (model === 'cosyvoice-v2' ? 'longxiaochun_v2' : 'longanyang')
        : profile.voiceId.trim();
      const inputObj: Record<string, Object> = {
        'text': trimmedText,
        'voice': voice,
        'format': 'mp3',
        'rate': speed,
      };
      const payload: Record<string, Object> = {
        'model': model,
        'input': inputObj,
      };
      return {
        url: dashScopeUrl,
        headers: headers,
        bodyJson: JSON.stringify(payload),
        responseMode: 'dashscope_url',
      };
    }
  }

  if (profile.provider === 'minimax') {
    const minimaxUrl: string | null = buildMiniMaxEndpoint(resolvedBaseUrl, profile.groupId);
    if (minimaxUrl === null) {
      throw new Error(`语音服务地址无效：${resolvedBaseUrl}`);
    }
    const voiceSetting: Record<string, Object> = {
      'voice_id': profile.voiceId.trim().length > 0 ? profile.voiceId.trim() : ttsProviderDefaultVoiceId('minimax'),
      'speed': speed,
      'vol': 1.0,
      'pitch': 0,
    };
    const emotion: string = profile.instructions.trim().toLowerCase();
    if (emotion.length > 0 && MINIMAX_EMOTIONS.indexOf(emotion) >= 0) {
      voiceSetting['emotion'] = emotion;
    }
    const audioSetting: Record<string, Object> = {
      'sample_rate': 32000,
      'bitrate': 128000,
      'format': 'mp3',
      'channel': 1,
    };
    const payload: Record<string, Object> = {
      'model': profile.model.trim().length > 0 ? profile.model.trim() : ttsProviderDefaultModel('minimax'),
      'text': trimmedText,
      'stream': false,
      'output_format': 'hex',
      'voice_setting': voiceSetting,
      'audio_setting': audioSetting,
    };
    return {
      url: minimaxUrl,
      headers: headers,
      bodyJson: JSON.stringify(payload),
      responseMode: 'minimax_hex',
    };
  }

  // OpenAI-compatible & SiliconFlow CosyVoice (/audio/speech)
  const openAiUrl: string | null = buildOpenAISpeechEndpoint(resolvedBaseUrl);
  if (openAiUrl === null) {
    throw new Error(`语音服务地址无效：${resolvedBaseUrl}`);
  }
  const model: string = profile.model.trim().length > 0
    ? profile.model.trim() : ttsProviderDefaultModel(profile.provider);
  const voice: string = profile.voiceId.trim().length > 0
    ? profile.voiceId.trim() : ttsProviderDefaultVoiceId(profile.provider);
  const payload: Record<string, Object> = {
    'model': model,
    'input': trimmedText,
    'voice': voice,
    'speed': speed,
    'response_format': 'mp3',
  };
  const instructions: string = profile.instructions.trim();
  if (profile.provider === 'openai_compatible' && instructions.length > 0 && model !== 'tts-1' && model !== 'tts-1-hd') {
    payload['instructions'] = instructions;
  }
  return {
    url: openAiUrl,
    headers: headers,
    bodyJson: JSON.stringify(payload),
    responseMode: 'binary',
  };
};

export const decodeHexAudio = (hex: string): Uint8Array | null => {
  const cleaned: string = hex.trim();
  if (cleaned.length < 2 || cleaned.length % 2 !== 0) return null;
  const out: Uint8Array = new Uint8Array(cleaned.length / 2);
  for (let i: number = 0; i < cleaned.length; i += 2) {
    const hi: number = parseInt(cleaned.charAt(i), 16);
    const lo: number = parseInt(cleaned.charAt(i + 1), 16);
    if (Number.isNaN(hi) || Number.isNaN(lo)) return null;
    out[i / 2] = (hi << 4) | lo;
  }
  return out;
};

const redactKey = (message: string, apiKey: string): string => {
  if (apiKey.length === 0) return message;
  return message.split(apiKey).join('••••');
};

export const extractCloudTtsErrorMessage = (rawText: string, apiKey: string = ''): string => {
  const trimmed: string = rawText.trim();
  if (trimmed.length === 0) return '';
  try {
    const root = JSON.parse(trimmed) as Record<string, Object>;
    const errObj = root['error'] as Record<string, Object> | undefined;
    if (errObj !== undefined && errObj !== null && typeof errObj['message'] === 'string') {
      return redactKey((errObj['message'] as string).substring(0, 200), apiKey);
    }
    const baseResp = root['base_resp'] as Record<string, Object> | undefined;
    if (baseResp !== undefined && baseResp !== null && typeof baseResp['status_msg'] === 'string') {
      return redactKey((baseResp['status_msg'] as string).substring(0, 200), apiKey);
    }
    if (typeof root['message'] === 'string') {
      return redactKey((root['message'] as string).substring(0, 200), apiKey);
    }
  } catch (_e) {
    // Plain text error body
  }
  return redactKey(trimmed.substring(0, 200), apiKey);
};

export const decodeMiniMaxT2AResponse = (jsonText: string, apiKey: string = ''): Uint8Array => {
  let root: Record<string, Object>;
  try {
    root = JSON.parse(jsonText) as Record<string, Object>;
  } catch (_e) {
    throw new Error('无法解析 MiniMax 响应 JSON');
  }
  const baseResp = root['base_resp'] as Record<string, Object> | undefined;
  if (baseResp !== undefined && baseResp !== null && typeof baseResp['status_code'] === 'number') {
    const code: number = baseResp['status_code'] as number;
    if (code !== 0) {
      const msg: string = typeof baseResp['status_msg'] === 'string'
        ? baseResp['status_msg'] as string : `MiniMax 返回错误码 ${code}`;
      throw new Error(`语音合成失败（${code}）：${redactKey(msg, apiKey)}`);
    }
  }
  const dataObj = root['data'] as Record<string, Object> | undefined;
  const hexAudio: string = dataObj !== undefined && dataObj !== null && typeof dataObj['audio'] === 'string'
    ? dataObj['audio'] as string : '';
  if (hexAudio.length === 0) {
    throw new Error('语音合成返回了空音频');
  }
  const bytes: Uint8Array | null = decodeHexAudio(hexAudio);
  if (bytes === null || bytes.byteLength === 0) {
    throw new Error('MiniMax 音频 hex 解码失败');
  }
  return bytes;
};

export const extractDashScopeAudioUrl = (jsonText: string, apiKey: string = ''): string => {
  let root: Record<string, Object>;
  try {
    root = JSON.parse(jsonText) as Record<string, Object>;
  } catch (_e) {
    throw new Error('CosyVoice 响应 JSON 解析失败');
  }
  const output = root['output'] as Record<string, Object> | undefined;
  const audio = output !== undefined && output !== null
    ? output['audio'] as Record<string, Object> | undefined : undefined;
  const rawUrl: string = audio !== undefined && audio !== null && typeof audio['url'] === 'string'
    ? (audio['url'] as string).trim() : '';
  if (rawUrl.length === 0) {
    const detail: string = extractCloudTtsErrorMessage(jsonText, apiKey);
    throw new Error(detail.length > 0 ? detail : 'CosyVoice 未返回音频链接');
  }
  const parsed: ParsedUrlParts | null = parseHttpUrl(rawUrl);
  if (parsed === null) {
    throw new Error('CosyVoice 音频链接无效');
  }
  if (parsed.scheme === 'http' && parsed.host.endsWith('.aliyuncs.com')) {
    return `https://${rawUrl.substring(7)}`;
  }
  if (parsed.scheme !== 'https') {
    throw new Error('CosyVoice 音频链接无效');
  }
  return rawUrl;
};

// media_attachment_utils — 音视频附件跨模块纯工具（格式归一化、Token 预算、历史占位、大小校验）
// 对齐跨端统一合同 v1.0 (§1.2, §2.1, §2.2, §3.2, §3.3)。

import type { JsonObject, JsonValue } from './json.ts';
import type { UIMessagePartAudio, UIMessagePartVideo } from './message.ts';

export const MAX_LOCAL_MEDIA_BYTES: number = 15 * 1024 * 1024;
export const MAX_CLOUD_MEDIA_BYTES: number = 8 * 1024 * 1024;
export const MAX_MEDIA_ATTACHMENTS_PER_MESSAGE: number = 4;
export const KEEP_RECENT_MEDIA_USER_TURNS: number = 2;

export interface DecodedDataUrlParts {
  mimeType: string;
  base64: string;
}

const clampNumber = (value: number, min: number, max: number): number =>
  Math.max(min, Math.min(max, value));

export const stripDataUrlPrefix = (url: string): DecodedDataUrlParts | null => {
  if (!url.startsWith('data:')) return null;
  const commaIdx: number = url.indexOf(',');
  if (commaIdx < 0) return null;
  const header: string = url.substring(5, commaIdx);
  const lowerHeader: string = header.toLowerCase();
  if (!lowerHeader.includes(';base64')) return null;
  const semiIdx: number = header.indexOf(';');
  const mimeType: string = (semiIdx >= 0 ? header.substring(0, semiIdx) : header).trim();
  const base64: string = url.substring(commaIdx + 1).trim();
  if (base64.length === 0) return null;
  return { mimeType, base64 };
};

export const estimateDataUrlDecodedBytes = (url: string): number | null => {
  const parsed: DecodedDataUrlParts | null = stripDataUrlPrefix(url);
  if (parsed === null) return null;
  const clean: string = parsed.base64.replace(/[\r\n\s]/g, '');
  if (clean.length === 0) return 0;
  let pad: number = 0;
  if (clean.endsWith('==')) pad = 2;
  else if (clean.endsWith('=')) pad = 1;
  return Math.max(0, Math.floor((clean.length * 3) / 4) - pad);
};

export const formatMediaSizeMb = (bytes: number): string => {
  const mb: number = bytes / (1024 * 1024);
  return mb >= 10 ? mb.toFixed(1) : mb.toFixed(2).replace(/\.?0+$/, '');
};

export const formatMediaFileSize = (bytes: number | null): string => {
  if (bytes === null || !Number.isFinite(bytes) || bytes <= 0) return '';
  if (bytes >= 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  if (bytes >= 1024) return `${Math.max(1, Math.round(bytes / 1024))} KB`;
  return `${Math.round(bytes)} B`;
};

export const formatDurationClock = (seconds: number): string => {
  if (!Number.isFinite(seconds) || seconds <= 0) return '';
  const totalSec: number = Math.max(1, Math.round(seconds));
  const mins: number = Math.floor(totalSec / 60);
  const secs: number = totalSec % 60;
  const paddedSecs: string = secs < 10 ? `0${secs}` : `${secs}`;
  return `${mins}:${paddedSecs}`;
};

const readMetaString = (metadata: JsonObject | null, key: string): string => {
  if (metadata === null || typeof metadata !== 'object' || Array.isArray(metadata)) return '';
  const val: JsonValue | undefined = metadata[key];
  return typeof val === 'string' ? val.trim() : '';
};

const readMetaNumber = (metadata: JsonObject | null, key: string): number | null => {
  if (metadata === null || typeof metadata !== 'object' || Array.isArray(metadata)) return null;
  const val: JsonValue | undefined = metadata[key];
  if (typeof val === 'number' && Number.isFinite(val)) return val;
  if (typeof val === 'string') {
    const parsed: number = Number(val);
    if (Number.isFinite(parsed)) return parsed;
  }
  return null;
};

const urlPathBasename = (url: string): string => {
  if (url.length === 0 || url.startsWith('data:') || url.startsWith('blob://')) return '';
  const noQuery: string = url.split('?')[0].split('#')[0];
  const slash: number = noQuery.lastIndexOf('/');
  const raw: string = slash >= 0 ? noQuery.substring(slash + 1) : noQuery;
  if (raw.length === 0) return '';
  try {
    return decodeURIComponent(raw) || raw;
  } catch {
    return raw;
  }
};

export const mediaPartFileName = (part: UIMessagePartVideo | UIMessagePartAudio): string => {
  if (part.type === 'audio' && part.fileName.trim().length > 0) return part.fileName.trim();
  const metaName: string = readMetaString(part.metadata, 'fileName');
  if (metaName.length > 0) return metaName;
  const base: string = urlPathBasename(part.url);
  if (base.length > 0) return base;
  return part.type === 'video' ? 'video' : 'audio';
};

export const mediaPartDurationSeconds = (metadata: JsonObject | null): number | null => {
  const v: number | null = readMetaNumber(metadata, 'durationSeconds');
  return v !== null && v > 0 ? v : null;
};

export const mediaPartFileSizeBytes = (url: string, metadata: JsonObject | null): number | null => {
  const v: number | null = readMetaNumber(metadata, 'fileSizeBytes');
  if (v !== null && v >= 0) return Math.floor(v);
  return estimateDataUrlDecodedBytes(url);
};

export const normalizeAudioFormat = (mime: string, fileName: string = '', url: string = ''): string => {
  const cleanMime: string = mime.toLowerCase().split(';')[0].trim();
  if (cleanMime === 'audio/wav' || cleanMime === 'audio/wave' || cleanMime === 'audio/x-wav') return 'wav';
  if (cleanMime === 'audio/mpeg' || cleanMime === 'audio/mp3') return 'mp3';
  if (cleanMime === 'audio/mp4' || cleanMime === 'audio/m4a' || cleanMime === 'audio/x-m4a') return 'm4a';
  if (cleanMime === 'audio/aac' || cleanMime === 'audio/x-aac') return 'aac';
  if (cleanMime === 'audio/ogg' || cleanMime === 'audio/opus') return 'ogg';
  if (cleanMime === 'audio/flac' || cleanMime === 'audio/x-flac') return 'flac';
  if (cleanMime === 'audio/webm') return 'webm';
  const candidate: string = (fileName.trim().length > 0 ? fileName : urlPathBasename(url)).toLowerCase();
  const dot: number = candidate.lastIndexOf('.');
  if (dot >= 0) {
    const ext: string = candidate.substring(dot + 1);
    if (ext === 'wav' || ext === 'wave') return 'wav';
    if (ext === 'mp3') return 'mp3';
    if (ext === 'm4a' || ext === 'mp4') return 'm4a';
    if (ext === 'aac') return 'aac';
    if (ext === 'ogg' || ext === 'oga' || ext === 'opus') return 'ogg';
    if (ext === 'flac') return 'flac';
    if (ext === 'webm' || ext === 'weba') return 'webm';
  }
  return '';
};

export const isOpenAIOfficialAudioFormat = (format: string): boolean =>
  format === 'wav' || format === 'mp3';

export const formatHistoricalMediaPlaceholder = (part: UIMessagePartVideo | UIMessagePartAudio): string => {
  const name: string = mediaPartFileName(part);
  return part.type === 'video' ? `[历史视频附件: ${name}]` : `[历史音频附件: ${name}]`;
};

export const formatEarlierMediaPlaceholder = (part: UIMessagePartVideo | UIMessagePartAudio): string => {
  const name: string = mediaPartFileName(part);
  const dur: number | null = mediaPartDurationSeconds(part.metadata);
  const durText: string = dur !== null ? formatDurationClock(dur) : '';
  const suffix: string = durText.length > 0 ? `, ${durText}` : '';
  return part.type === 'video' ? `[早期视频附件: ${name}${suffix}]` : `[早期音频附件: ${name}${suffix}]`;
};

// Contract §3.2 unified token estimation (tokens; weighted-char estimator multiplies by 4)
export const estimateVideoTokens = (part: UIMessagePartVideo): number => {
  const duration: number | null = mediaPartDurationSeconds(part.metadata);
  if (duration !== null && duration > 0) {
    return clampNumber(Math.ceil(duration) * 260, 1200, 32000);
  }
  const sizeBytes: number | null = mediaPartFileSizeBytes(part.url, part.metadata);
  if (sizeBytes !== null && sizeBytes > 0) {
    return clampNumber(Math.max(2400, Math.floor(sizeBytes / 2048)), 2400, 32000);
  }
  return 2400;
};

export const estimateAudioTokens = (part: UIMessagePartAudio): number => {
  const duration: number | null = mediaPartDurationSeconds(part.metadata);
  if (duration !== null && duration > 0) {
    return clampNumber(Math.ceil(duration) * 32, 400, 16000);
  }
  const sizeBytes: number | null = mediaPartFileSizeBytes(part.url, part.metadata);
  if (sizeBytes !== null && sizeBytes > 0) {
    return clampNumber(Math.max(1125, Math.floor(sizeBytes / 4096)), 1125, 16000);
  }
  return 1125;
};

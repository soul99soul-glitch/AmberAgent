// image_attachment_guard — ImageAttachmentValidator.kt 全文移植(D-111)
// Android 基准:app/amber/core/ai/vision/ImageAttachmentValidator.kt(116 行全文)
//   - 四种附件态 + zh 文案逐字;blocksSend = kind == BLOCKED
//   - inspectImage:encode 校验 → chat 模型空 → chat IMAGE 直读 →
//     视觉模型三查(配置/模态/提供商)→ FALLBACK
//   - firstBlockingIssue:>4 张拦截 + 逐张首个 BLOCKED
//   - firstBlockingIssueForSend:有 FALLBACK → VisionModelHealthChecker.probe
//     不可用 → BLOCKED(健康标签原文)
// 端口化:encodeBase64(withPrefix=false) → 注入 encodeCheck(抛错即失败,
//   entry = EntryImageEncoder.encodeImageDetailed);VisionModelHealthChecker
//   探测以闭包注入(vision_health.probeVisionModelHealth 装配见 entry)
import type { ProviderModel, ProviderSetting, ProviderSettingOpenAIVariant } from './provider_settings.ts';
import { findProviderForModel } from './provider_settings.ts';
import type { UIMessagePart, UIMessagePartAudio, UIMessagePartVideo } from './message.ts';
import { ImageEncodingError } from './vision_fallback.ts';
import type { VisionModelHealth } from './vision_health.ts';
import { isVisionHealthAvailable } from './vision_health.ts';
import { hostOf } from './openai_request.ts';
import {
  MAX_CLOUD_MEDIA_BYTES, MAX_LOCAL_MEDIA_BYTES, formatMediaSizeMb,
  isOpenAIOfficialAudioFormat, mediaPartFileSizeBytes, normalizeAudioFormat,
} from './media_attachment_utils.ts';

// ImageAttachmentValidator.kt:13(逐字)
export const MAX_IMAGES_PER_MESSAGE: number = 4;

export type ImageAttachmentStatusKind = 'checking' | 'ready' | 'fallback' | 'blocked';

export interface ImageAttachmentStatus {
  kind: ImageAttachmentStatusKind;
  message: string;
}

// ImageAttachmentValidator.kt:26 — blocksSend = kind == BLOCKED
export const imageAttachmentBlocksSend = (status: ImageAttachmentStatus): boolean =>
  status.kind === 'blocked';

// ImageAttachmentValidator.kt:30-31(逐字)
export const checkingImageAttachment = (): ImageAttachmentStatus => ({
  kind: 'checking',
  message: '正在检查图片',
});

// settings 三元组(Settings 子集):getCurrentChatModel()/ocrModelId/providers
//   — 调用方快照解析(ChatProviderChoice + OcrSeed,D-071b 同口径)
// 扩展可选字段:chatProvider(Layer B 协议检查)、targetMode(local/cloud/mac 大小上限)
export interface ImageGuardSettings {
  chatModel: ProviderModel | null;
  ocrModelId: string;
  providers: ProviderSetting[];
  chatProvider?: ProviderSetting | null;
  targetMode?: 'local' | 'cloud' | 'mac';
}

export type MediaReadCheck = (url: string, kind: 'video' | 'audio') => number | null;

// PreferencesStore.kt:383-389 findModelById(全 providers 顺序扫;纯数据扫描,域内实现)
const findModelById = (providers: ProviderSetting[], id: string): ProviderModel | null => {
  for (const p of providers) {
    for (const m of p.models) {
      if (m.id === id) return m;
    }
  }
  return null;
};

// ImageAttachmentValidator.kt:102-114 readableImageError(关键词映射逐字);
//   :103 — ImageEncodingException → cause ?: error(ImageEncodingError.cause 同构)
export const readableImageError = (error: Error): string => {
  const cause: Error = error instanceof ImageEncodingError ? error.cause : error;
  const message: string = cause.message;
  if (message.includes('File does not exist')) return '图片文件不存在或已被删除';
  if (message.includes('Unsupported URL format')) return '图片来源暂不支持';
  if (message.includes('HEIC format requires Android 9')) return 'HEIC 格式需要 Android 9 或更高版本';
  if (message.includes('AVIF format requires Android 12')) return 'AVIF 格式需要 Android 12 或更高版本';
  if (message.includes('Failed to decode image')) return '图片格式无法解码（可能是不支持的格式或文件损坏）';
  if (message.includes('Failed to guess MIME type')) return '图片格式暂不支持（支持 JPEG/PNG/WebP/GIF/HEIC/AVIF）';
  // else → '图片不可读取：${message.ifBlank { simpleName ?: "未知错误" }}'(全角冒号逐字)
  return `图片不可读取：${message.length > 0 ? message : (cause.name.length > 0 ? cause.name : '未知错误')}`;
};

// 编码校验 Port:encodeBase64(withPrefix=false) 等价 — 抛错即不可读
export type ImageEncodeCheck = (imageUrl: string) => void;

// ImageAttachmentValidator.kt:33-61 inspectImage(判定顺序逐字)
export const inspectImageAttachment = (
  imageUrl: string,
  settings: ImageGuardSettings,
  encodeCheck: ImageEncodeCheck,
): ImageAttachmentStatus => {
  try {
    encodeCheck(imageUrl);
  } catch (e) {
    return {
      kind: 'blocked',
      message: readableImageError(e instanceof Error ? e : new Error(String(e))),
    };
  }
  const chatModel: ProviderModel | null = settings.chatModel;
  if (chatModel === null) {
    return { kind: 'blocked', message: '请先选择模型' };
  }
  if (chatModel.inputModalities.includes('image')) {
    return { kind: 'ready', message: '图片可由当前模型读取' };
  }
  const visionModel: ProviderModel | null = findModelById(settings.providers, settings.ocrModelId);
  if (visionModel === null) {
    return { kind: 'blocked', message: '请先配置视觉识别模型' };
  }
  if (!visionModel.inputModalities.includes('image')) {
    return { kind: 'blocked', message: '视觉识别模型不支持图片输入' };
  }
  // visionModel.findProvider(settings.providers) — checkOverwrite 默认 true(D-084 同)
  if (findProviderForModel(settings.providers, visionModel) === null) {
    return { kind: 'blocked', message: '视觉识别模型的提供商不可用' };
  }
  return { kind: 'fallback', message: '将先由视觉识别模型读取图片' };
};

const resolveChatProvider = (settings: ImageGuardSettings): ProviderSetting | null => {
  if (settings.chatProvider !== undefined) return settings.chatProvider;
  if (settings.chatModel === null) return null;
  return findProviderForModel(settings.providers, settings.chatModel);
};

const isOpenAIResponsesProtocol = (provider: ProviderSettingOpenAIVariant): boolean =>
  provider.useResponseApi === true
  || provider.authMode === 'chatgpt_siwc'
  || provider.authMode === 'codex_oauth';

const isOfficialOpenAIHost = (provider: ProviderSettingOpenAIVariant): boolean =>
  hostOf(provider.baseUrl) === 'api.openai.com';

const inspectMediaPartProtocolAndModel = (
  part: UIMessagePartVideo | UIMessagePartAudio,
  settings: ImageGuardSettings,
  mediaReadCheck?: MediaReadCheck,
): ImageAttachmentStatus | null => {
  const chatModel: ProviderModel | null = settings.chatModel;
  if (chatModel === null) {
    return { kind: 'blocked', message: '请先选择模型' };
  }
  const kind: 'video' | 'audio' = part.type;
  // Layer A — 模型能力声明检查
  if (kind === 'video' && !chatModel.inputModalities.includes('video')) {
    return {
      kind: 'blocked',
      message: '当前模型未开启视频输入能力，请切换支持视频的模型，或在「编辑模型」中勾选视频。',
    };
  }
  if (kind === 'audio' && !chatModel.inputModalities.includes('audio')) {
    return {
      kind: 'blocked',
      message: '当前模型未开启音频输入能力，请切换支持音频的模型，或在「编辑模型」中勾选音频。',
    };
  }
  // Layer B — 协议传输能力检查
  const provider: ProviderSetting | null = resolveChatProvider(settings);
  if (provider !== null) {
    if (provider.type === 'claude') {
      return {
        kind: 'blocked',
        message: '当前 Claude 协议暂不支持原生视频/音频附件，请切换 Gemini 或支持该能力的模型。',
      };
    }
    if (provider.type === 'openai') {
      const openai: ProviderSettingOpenAIVariant = provider as ProviderSettingOpenAIVariant;
      if (isOpenAIResponsesProtocol(openai)) {
        return {
          kind: 'blocked',
          message: '当前 OpenAI Responses 协议暂不支持原生视频/音频附件，请关闭 Responses 模式（仅音频）或切换 Gemini 模型。',
        };
      }
      if (isOfficialOpenAIHost(openai)) {
        if (kind === 'video') {
          return {
            kind: 'blocked',
            message: 'OpenAI 官方接口暂不支持直接发送视频文件，请切换 Gemini 等支持视频的模型。',
          };
        }
        const audioPart: UIMessagePartAudio = part as UIMessagePartAudio;
        const fmt: string = normalizeAudioFormat(audioPart.mime, audioPart.fileName, audioPart.url);
        if (!isOpenAIOfficialAudioFormat(fmt)) {
          return {
            kind: 'blocked',
            message: 'OpenAI 官方接口音频仅支持 MP3 / WAV 格式，请转换格式或切换 Gemini 模型。',
          };
        }
      }
    }
  }
  // 文件可读性与大小上限检查
  let measuredBytes: number | null = mediaPartFileSizeBytes(part.url, part.metadata);
  if (mediaReadCheck !== undefined) {
    try {
      const checked: number | null = mediaReadCheck(part.url, kind);
      if (checked !== null && checked >= 0) measuredBytes = checked;
    } catch (e) {
      const detail: string = e instanceof Error ? e.message : String(e);
      const label: string = kind === 'video' ? '视频' : '音频';
      return {
        kind: 'blocked',
        message: detail.length > 0 ? `${label}不可读取：${detail}` : `${label}文件不存在或已被删除`,
      };
    }
  }
  const isRelay: boolean = settings.targetMode === 'cloud' || settings.targetMode === 'mac';
  const itemLimit: number = isRelay ? MAX_CLOUD_MEDIA_BYTES : MAX_LOCAL_MEDIA_BYTES;
  if (measuredBytes !== null && measuredBytes > itemLimit) {
    const mb: string = formatMediaSizeMb(measuredBytes);
    if (isRelay) {
      return {
        kind: 'blocked',
        message: `云端/Mac 模式单次附件上限为 8 MB（当前 ${mb} MB），请压缩或切换本机模型发送。`,
      };
    }
    const label: string = kind === 'video' ? '视频' : '音频';
    return {
      kind: 'blocked',
      message: `单个${label}附件不能超过 15 MB（当前 ${mb} MB）`,
    };
  }
  return null;
};

// ImageAttachmentValidator.kt:63-77 firstBlockingIssue(>4 拦截 → 逐项双层 AND 校验)
export const firstMediaBlockingIssue = (
  parts: UIMessagePart[],
  settings: ImageGuardSettings,
  mediaReadCheck?: MediaReadCheck,
): ImageAttachmentStatus | null => {
  const images: UIMessagePart[] = parts.filter((p: UIMessagePart): boolean => p.type === 'image');
  const videos: UIMessagePartVideo[] = parts.filter(
    (p: UIMessagePart): p is UIMessagePartVideo => p.type === 'video');
  const audios: UIMessagePartAudio[] = parts.filter(
    (p: UIMessagePart): p is UIMessagePartAudio => p.type === 'audio');
  const totalMediaCount: number = images.length + videos.length + audios.length;
  if (totalMediaCount > MAX_IMAGES_PER_MESSAGE) {
    if (videos.length === 0 && audios.length === 0) {
      return { kind: 'blocked', message: `一次最多发送 ${MAX_IMAGES_PER_MESSAGE} 张图片` };
    }
    return { kind: 'blocked', message: `一次最多发送 ${MAX_IMAGES_PER_MESSAGE} 个媒体附件` };
  }
  // 混合附件严格 AND：视频 + 音频 + 图片全部校验通过才放行
  for (const video of videos) {
    const issue: ImageAttachmentStatus | null = inspectMediaPartProtocolAndModel(video, settings, mediaReadCheck);
    if (issue !== null) return issue;
  }
  for (const audio of audios) {
    const issue: ImageAttachmentStatus | null = inspectMediaPartProtocolAndModel(audio, settings, mediaReadCheck);
    if (issue !== null) return issue;
  }
  // 单条消息总内联媒体大小校验（含视频/音频时强制 ≤ 15 MB；云端/Mac 单项已在上方拦截）
  if (videos.length > 0 || audios.length > 0) {
    let totalBytes: number = 0;
    for (const part of parts) {
      if (part.type === 'image') {
        const b: number | null = mediaPartFileSizeBytes(part.url, part.metadata);
        if (b !== null) totalBytes += b;
      } else if (part.type === 'video' || part.type === 'audio') {
        let b: number | null = mediaPartFileSizeBytes(part.url, part.metadata);
        if (mediaReadCheck !== undefined) {
          try {
            const checked: number | null = mediaReadCheck(part.url, part.type);
            if (checked !== null && checked >= 0) b = checked;
          } catch {
            // 已在单项检查中处理
          }
        }
        if (b !== null) totalBytes += b;
      }
    }
    const isRelay: boolean = settings.targetMode === 'cloud' || settings.targetMode === 'mac';
    if (!isRelay && totalBytes > MAX_LOCAL_MEDIA_BYTES) {
      return {
        kind: 'blocked',
        message: `单条消息媒体附件总大小不能超过 15 MB（当前 ${formatMediaSizeMb(totalBytes)} MB）`,
      };
    }
  }
  return null;
};

export const firstImageBlockingIssue = (
  parts: UIMessagePart[],
  settings: ImageGuardSettings,
  encodeCheck: ImageEncodeCheck,
  mediaReadCheck?: MediaReadCheck,
): ImageAttachmentStatus | null => {
  const mediaIssue = firstMediaBlockingIssue(parts, settings, mediaReadCheck);
  if (mediaIssue !== null) return mediaIssue;
  for (const img of parts) {
    if (img.type !== 'image') continue;
    const status: ImageAttachmentStatus = inspectImageAttachment(img.url, settings, encodeCheck);
    if (imageAttachmentBlocksSend(status)) return status;
  }
  return null;
};

// ImageAttachmentValidator.kt:79-100 firstBlockingIssueForSend:
//   静态拦截先行;有 FALLBACK → 探测视觉健康,不可用 → BLOCKED(健康标签原文)
export const firstImageBlockingIssueForSend = async (
  parts: UIMessagePart[],
  settings: ImageGuardSettings,
  encodeCheck: ImageEncodeCheck,
  probeHealth: () => Promise<VisionModelHealth>,
  mediaReadCheck?: MediaReadCheck,
): Promise<ImageAttachmentStatus | null> => {
  const quick: ImageAttachmentStatus | null = firstImageBlockingIssue(parts, settings, encodeCheck, mediaReadCheck);
  if (quick !== null) return quick;
  const images: UIMessagePart[] = parts.filter((p: UIMessagePart): boolean => p.type === 'image');
  let needsVisionFallback: boolean = false;
  for (const img of images) {
    if (img.type !== 'image') continue;
    if (inspectImageAttachment(img.url, settings, encodeCheck).kind === 'fallback') {
      needsVisionFallback = true;
      break;
    }
  }
  if (!needsVisionFallback) return null;
  const health: VisionModelHealth = await probeHealth();
  if (isVisionHealthAvailable(health)) return null;
  return { kind: 'blocked', message: health.label };
};

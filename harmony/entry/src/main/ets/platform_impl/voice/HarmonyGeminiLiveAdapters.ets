// HarmonyGeminiLiveAdapters.ets — Gemini Live 鸿蒙凭据适配器（复用已配置 Gemini API Key / Base URL）

import type {
  GeminiLiveCredentials,
  GeminiLiveCredentialProvider,
} from '@amber/chat-domain';
import { GeminiLiveError } from '@amber/chat-domain';
import { resolveConfiguredGeminiLiveCredentials } from './VoiceSettingsStore.ets';

export class HarmonyGeminiLiveCredentialProvider implements GeminiLiveCredentialProvider {
  async resolveCredentials(preferredProviderId?: string): Promise<GeminiLiveCredentials> {
    const creds: GeminiLiveCredentials | null = await resolveConfiguredGeminiLiveCredentials(
      preferredProviderId ?? '',
    );
    if (creds === null) {
      throw new GeminiLiveError(
        'not_configured',
        '尚未配置可用的 Google Gemini API Key，请在「设置 › 模型服务商」中添加并填写 Gemini API Key，或切回标准语音。',
      );
    }
    return creds;
  }
}

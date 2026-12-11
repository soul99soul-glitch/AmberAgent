// VoiceSettingsStore.ets — 鸿蒙语音设置、加密 TTS Key 侧表与 Codex 语音账号解析
// 原则：明文 Key 绝不进 KV，统一落 ProviderKeyVault；独立槽位 __amber_codex_voice__ 不干扰官方 SIWC 服务商。

import type {
  VoiceSettings, TtsEngineProfile, CodexVoiceAccountSummary,
  ProviderSetting, ProviderSettingOpenAIVariant, ProviderSettingGoogle, SecretFieldStore,
  GeminiLiveCredentials,
} from '@amber/chat-domain';
import {
  CODEX_VOICE_AUTH_SLOT_ID, SYSTEM_TTS_PROFILE_ID, GEMINI_LIVE_DEFAULT_BASE_URL,
  loadVoiceSettings, saveVoiceSettings, makeVoiceSettings, resolveActiveTtsProfile,
  upsertVoiceTtsProfile, deleteVoiceTtsProfile, cloneTtsProfile,
  ttsProviderDefaultBaseUrl, loadProviders, isRedactedSecretPlaceholder,
} from '@amber/chat-domain';
import { resolveChatKvStore } from '../ChatKvStoreProvider.ets';
import { createEntrySecretFieldStore } from '../ProviderKeyVault.ets';
import { loadCodexTokens, clearCodexTokens, type CodexTokens } from '../CodexOAuthClient.ets';

export interface OpenAICompatibleProviderOption {
  id: string;
  name: string;
  baseUrl: string;
  hasApiKey: boolean;
}

export interface GeminiLiveProviderOption {
  id: string;
  name: string;
  enabled: boolean;
  hasApiKey: boolean;
}

export interface ResolvedTtsCredentials {
  profile: TtsEngineProfile;
  baseUrl: string;
  apiKey: string;
}

export interface ResolvedGeminiLiveCredentialSource {
  credentials: GeminiLiveCredentials | null;
  isDedicatedSlot: boolean;
  sourceLabel: string;
}

export const GEMINI_VOICE_API_KEY_SLOT: string = 'voice_gemini_live';

const secretStore: SecretFieldStore = createEntrySecretFieldStore();

const ttsKeyRefFor = (profileId: string): string => `voice_tts:${profileId}`;

export const readVoiceSettings = (): Promise<VoiceSettings> =>
  loadVoiceSettings(resolveChatKvStore());

export const writeVoiceSettings = (settings: VoiceSettings): Promise<void> =>
  saveVoiceSettings(resolveChatKvStore(), settings);

export const listOpenAICompatibleChatProviders = async (): Promise<OpenAICompatibleProviderOption[]> => {
  const providers: ProviderSetting[] | null = await loadProviders(resolveChatKvStore());
  if (providers === null) return [];
  const out: OpenAICompatibleProviderOption[] = [];
  for (let i: number = 0; i < providers.length; i++) {
    const p: ProviderSetting = providers[i];
    if (p.type !== 'openai') continue;
    const v: ProviderSettingOpenAIVariant = p as ProviderSettingOpenAIVariant;
    if (v.authMode === 'chatgpt_siwc' || v.authMode === 'codex_oauth') continue;
    const key: string = v.apiKey.trim();
    out.push({
      id: v.id,
      name: v.name.trim().length > 0 ? v.name.trim() : 'OpenAI 兼容',
      baseUrl: v.baseUrl.trim(),
      hasApiKey: key.length > 0 && !isRedactedSecretPlaceholder(key),
    });
  }
  return out;
};

const findOpenAIChatProviderById = async (id: string): Promise<ProviderSettingOpenAIVariant | null> => {
  const target: string = id.trim().toLowerCase();
  if (target.length === 0) return null;
  const providers: ProviderSetting[] | null = await loadProviders(resolveChatKvStore());
  if (providers === null) return null;
  for (let i: number = 0; i < providers.length; i++) {
    const p: ProviderSetting = providers[i];
    if (p.type === 'openai' && p.id.toLowerCase() === target) {
      return p as ProviderSettingOpenAIVariant;
    }
  }
  return null;
};

export const resolveTtsCredentials = async (
  profile: TtsEngineProfile,
  overrideApiKey: string = '',
): Promise<ResolvedTtsCredentials> => {
  if (profile.provider === 'system') {
    return { profile: cloneTtsProfile(profile), baseUrl: '', apiKey: '' };
  }

  let baseUrl: string = profile.baseUrl.trim();
  let apiKey: string = overrideApiKey.trim();

  if (profile.linkedChatProviderId.trim().length > 0 && profile.provider === 'openai_compatible') {
    const linked: ProviderSettingOpenAIVariant | null = await findOpenAIChatProviderById(profile.linkedChatProviderId);
    if (linked !== null) {
      if (linked.baseUrl.trim().length > 0) baseUrl = linked.baseUrl.trim();
      if (apiKey.length === 0) {
        const candidate: string = linked.apiKey.trim();
        if (candidate.length > 0 && !isRedactedSecretPlaceholder(candidate)) {
          apiKey = candidate;
        }
      }
    }
  } else if (apiKey.length === 0) {
    const ref: string = profile.apiKeyRef.trim().length > 0 ? profile.apiKeyRef.trim() : ttsKeyRefFor(profile.id);
    try {
      const stored: string | null = await secretStore.read(ref, 'apiKey');
      if (stored !== null && stored.trim().length > 0 && !isRedactedSecretPlaceholder(stored.trim())) {
        apiKey = stored.trim();
      }
    } catch (_e) {
      // Vault unavailable -> treat as empty key so UI prompts cleanly
    }
  }

  if (baseUrl.length === 0) {
    baseUrl = ttsProviderDefaultBaseUrl(profile.provider);
  }
  return { profile: cloneTtsProfile(profile), baseUrl: baseUrl, apiKey: apiKey };
};

export const hasStoredTtsApiKey = async (profile: TtsEngineProfile): Promise<boolean> => {
  if (profile.provider === 'system') return true;
  const resolved: ResolvedTtsCredentials = await resolveTtsCredentials(profile);
  return resolved.apiKey.length > 0;
};

export const saveVoiceTtsProfileWithSecret = async (
  profile: TtsEngineProfile,
  rawApiKey: string,
  activate: boolean = false,
): Promise<VoiceSettings> => {
  const updated: TtsEngineProfile = cloneTtsProfile(profile);
  const keyRef: string = ttsKeyRefFor(updated.id);
  const trimmedKey: string = rawApiKey.trim();

  if (updated.linkedChatProviderId.trim().length > 0 && updated.provider === 'openai_compatible') {
    updated.apiKeyRef = '';
  } else if (trimmedKey.length > 0 && !isRedactedSecretPlaceholder(trimmedKey)) {
    await secretStore.write(keyRef, 'apiKey', trimmedKey);
    updated.apiKeyRef = keyRef;
  } else if (updated.apiKeyRef.length === 0) {
    try {
      const existing: string | null = await secretStore.read(keyRef, 'apiKey');
      if (existing !== null && existing.trim().length > 0) {
        updated.apiKeyRef = keyRef;
      }
    } catch (_e) {
      // Ignore probe error
    }
  }

  const current: VoiceSettings = await readVoiceSettings();
  const next: VoiceSettings = upsertVoiceTtsProfile(current, updated, activate);
  await writeVoiceSettings(next);
  return next;
};

export const removeVoiceTtsProfileWithSecret = async (profileId: string): Promise<VoiceSettings> => {
  const current: VoiceSettings = await readVoiceSettings();
  const existing: TtsEngineProfile | undefined = current.profiles.find((p: TtsEngineProfile): boolean => p.id === profileId);
  if (existing !== undefined) {
    const keyRef: string = existing.apiKeyRef.length > 0 ? existing.apiKeyRef : ttsKeyRefFor(existing.id);
    try {
      await secretStore.remove(keyRef, 'apiKey');
    } catch (_e) {
      // Best-effort secret cleanup
    }
  }
  const next: VoiceSettings = deleteVoiceTtsProfile(current, profileId);
  await writeVoiceSettings(next);
  return next;
};

export const resolveActiveVoiceTtsCredentials = async (): Promise<ResolvedTtsCredentials> => {
  const settings: VoiceSettings = await readVoiceSettings();
  const active: TtsEngineProfile = resolveActiveTtsProfile(settings);
  return resolveTtsCredentials(active);
};

// Resolves a signed-in Codex / ChatGPT subscription account for Scheme B realtime voice.
// Checks enabled Codex providers first, then dedicated __amber_codex_voice__ slot.
// Never reads or modifies official chatgpt_siwc providers.
export const resolveSignedInCodexVoiceAccount = async (): Promise<CodexVoiceAccountSummary | null> => {
  const providers: ProviderSetting[] | null = await loadProviders(resolveChatKvStore());
  const codexProviders: ProviderSettingOpenAIVariant[] = [];
  if (providers !== null) {
    for (let i: number = 0; i < providers.length; i++) {
      const p: ProviderSetting = providers[i];
      if (p.type !== 'openai') continue;
      const v: ProviderSettingOpenAIVariant = p as ProviderSettingOpenAIVariant;
      if (v.authMode === 'codex_oauth') {
        codexProviders.push(v);
      }
    }
  }
  codexProviders.sort((a: ProviderSettingOpenAIVariant, b: ProviderSettingOpenAIVariant): number => {
    if (a.enabled === b.enabled) return 0;
    return a.enabled ? -1 : 1;
  });

  for (let i: number = 0; i < codexProviders.length; i++) {
    const p: ProviderSettingOpenAIVariant = codexProviders[i];
    const tokens: CodexTokens | null = await loadCodexTokens(p.id);
    if (tokens !== null && tokens.accessToken.trim().length > 0) {
      return {
        providerId: p.id,
        providerName: p.name.trim().length > 0 ? p.name.trim() : 'ChatGPT / Codex',
        email: tokens.email,
        planType: tokens.planType,
        accountId: tokens.accountId,
        isDedicatedSlot: false,
      };
    }
  }

  const slotTokens: CodexTokens | null = await loadCodexTokens(CODEX_VOICE_AUTH_SLOT_ID);
  if (slotTokens !== null && slotTokens.accessToken.trim().length > 0) {
    return {
      providerId: CODEX_VOICE_AUTH_SLOT_ID,
      providerName: 'ChatGPT 语音通道',
      email: slotTokens.email,
      planType: slotTokens.planType,
      accountId: slotTokens.accountId,
      isDedicatedSlot: true,
    };
  }
  return null;
};

export const signOutDedicatedCodexVoiceSlot = async (): Promise<void> => {
  await clearCodexTokens(CODEX_VOICE_AUTH_SLOT_ID);
};

export const listConfiguredGeminiLiveProviders = async (): Promise<GeminiLiveProviderOption[]> => {
  const providers: ProviderSetting[] | null = await loadProviders(resolveChatKvStore());
  if (providers === null) return [];
  const out: GeminiLiveProviderOption[] = [];
  for (let i: number = 0; i < providers.length; i++) {
    const p: ProviderSetting = providers[i];
    if (p.type !== 'google') continue;
    const g: ProviderSettingGoogle = p as ProviderSettingGoogle;
    if (g.authMode !== 'api_key' || g.vertexAI) continue;
    const key: string = g.apiKey.trim();
    const hasKey: boolean = key.length > 0 && !isRedactedSecretPlaceholder(key);
    out.push({
      id: g.id,
      name: g.name.trim().length > 0 ? g.name.trim() : 'Google Gemini',
      enabled: g.enabled,
      hasApiKey: hasKey,
    });
  }
  out.sort((a: GeminiLiveProviderOption, b: GeminiLiveProviderOption): number => {
    if (a.enabled !== b.enabled) return a.enabled ? -1 : 1;
    if (a.hasApiKey !== b.hasApiKey) return a.hasApiKey ? -1 : 1;
    return 0;
  });
  return out;
};

export const readInlineGeminiVoiceApiKey = async (): Promise<string> => {
  try {
    const stored: string | null = await secretStore.read(GEMINI_VOICE_API_KEY_SLOT, 'apiKey');
    if (stored === null) return '';
    const trimmed: string = stored.trim();
    if (trimmed.length === 0 || isRedactedSecretPlaceholder(trimmed)) return '';
    return trimmed;
  } catch (_e) {
    return '';
  }
};

export const saveInlineGeminiVoiceApiKey = async (apiKey: string): Promise<void> => {
  const trimmed: string = apiKey.trim();
  if (trimmed.length === 0) {
    await secretStore.remove(GEMINI_VOICE_API_KEY_SLOT, 'apiKey');
    return;
  }
  if (isRedactedSecretPlaceholder(trimmed)) {
    return;
  }
  await secretStore.write(GEMINI_VOICE_API_KEY_SLOT, 'apiKey', trimmed);
};

export const resolveConfiguredGeminiLiveCredentials = async (
  preferredProviderId: string = '',
): Promise<GeminiLiveCredentials | null> => {
  // Priority 1: Dedicated shared voice_gemini_live slot in ProviderKeyVault (never stored in plain KV)
  const dedicatedKey: string = await readInlineGeminiVoiceApiKey();
  if (dedicatedKey.length > 0) {
    return {
      apiKey: dedicatedKey,
      baseUrl: GEMINI_LIVE_DEFAULT_BASE_URL,
      providerId: GEMINI_VOICE_API_KEY_SLOT,
      providerName: 'Gemini API Key',
    };
  }

  // Priority 2: Configured Google Gemini chat provider (api_key mode, non-Vertex, enabled first)
  const providers: ProviderSetting[] | null = await loadProviders(resolveChatKvStore());
  if (providers === null) return null;
  const preferred: string = preferredProviderId.trim().toLowerCase();
  const candidates: ProviderSettingGoogle[] = [];
  for (let i: number = 0; i < providers.length; i++) {
    const p: ProviderSetting = providers[i];
    if (p.type !== 'google') continue;
    const g: ProviderSettingGoogle = p as ProviderSettingGoogle;
    if (g.authMode !== 'api_key' || g.vertexAI) continue;
    const key: string = g.apiKey.trim();
    if (key.length === 0 || isRedactedSecretPlaceholder(key)) continue;
    candidates.push(g);
  }
  if (candidates.length === 0) return null;
  if (preferred.length > 0) {
    for (let i: number = 0; i < candidates.length; i++) {
      if (candidates[i].id.toLowerCase() === preferred) {
        const picked: ProviderSettingGoogle = candidates[i];
        return {
          apiKey: picked.apiKey.trim(),
          baseUrl: picked.baseUrl.trim().length > 0 ? picked.baseUrl.trim() : GEMINI_LIVE_DEFAULT_BASE_URL,
          providerId: picked.id,
          providerName: picked.name.trim().length > 0 ? picked.name.trim() : 'Google Gemini',
        };
      }
    }
  }
  candidates.sort((a: ProviderSettingGoogle, b: ProviderSettingGoogle): number => {
    if (a.enabled === b.enabled) return 0;
    return a.enabled ? -1 : 1;
  });
  const first: ProviderSettingGoogle = candidates[0];
  return {
    apiKey: first.apiKey.trim(),
    baseUrl: first.baseUrl.trim().length > 0 ? first.baseUrl.trim() : GEMINI_LIVE_DEFAULT_BASE_URL,
    providerId: first.id,
    providerName: first.name.trim().length > 0 ? first.name.trim() : 'Google Gemini',
  };
};

export const resolveGeminiVoiceCredentialSource = async (
  preferredProviderId: string = '',
): Promise<ResolvedGeminiLiveCredentialSource> => {
  const creds: GeminiLiveCredentials | null = await resolveConfiguredGeminiLiveCredentials(preferredProviderId);
  if (creds === null) {
    return { credentials: null, isDedicatedSlot: false, sourceLabel: '' };
  }
  const isDedicated: boolean = creds.providerId === GEMINI_VOICE_API_KEY_SLOT;
  const sourceLabel: string = isDedicated
    ? '已复用 Gemini API Key'
    : `已复用「${creds.providerName}」密钥`;
  return {
    credentials: creds,
    isDedicatedSlot: isDedicated,
    sourceLabel: sourceLabel,
  };
};

export const selectActiveTtsProfileId = async (profileId: string): Promise<VoiceSettings> => {
  const current: VoiceSettings = await readVoiceSettings();
  const exists: boolean = profileId === SYSTEM_TTS_PROFILE_ID
    || current.profiles.some((p: TtsEngineProfile): boolean => p.id === profileId);
  if (!exists) return current;
  const next: VoiceSettings = makeVoiceSettings({
    activeTtsProfileId: profileId,
    systemSpeechSpeed: current.systemSpeechSpeed,
    profiles: current.profiles,
    callEngineMode: current.callEngineMode,
    asrMode: current.asrMode,
    codexRealtimeVoice: current.codexRealtimeVoice,
    geminiLiveVoice: current.geminiLiveVoice,
    geminiLiveModel: current.geminiLiveModel,
    geminiLiveProviderId: current.geminiLiveProviderId,
    callInterruptMode: current.callInterruptMode,
    showLiveTranscriptInCall: current.showLiveTranscriptInCall,
  });
  await writeVoiceSettings(next);
  return next;
};

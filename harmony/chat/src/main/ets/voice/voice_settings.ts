// voice_settings.ts — 统一 TTS 引擎配置与语音通话偏好模型（纯 ArkTS，零 SDK 依赖）
// 对齐 iOS TtsEngineProfile.swift：KV 中绝不存明文 API Key，真实 Key 统一走 SecretFieldStore。

import type { KeyValueStore } from '../chat/kv_store.ts';

export type TtsProviderKind = 'system' | 'openai_compatible' | 'minimax' | 'cosyvoice';

export interface TtsVoicePreset {
  id: string;
  label: string;
}

export interface TtsEngineProfile {
  id: string;
  name: string;
  provider: TtsProviderKind;
  baseUrl: string;
  apiKeyRef: string;
  linkedChatProviderId: string;
  groupId: string;
  model: string;
  voiceId: string;
  speed: number;
  instructions: string;
  streaming: boolean;
}

export type VoiceCallInterruptMode = 'auto' | 'headphones_only' | 'push_to_talk';
export type VoiceCallEngineMode = 'cascaded' | 'codex_realtime';
export type CodexRealtimeVoice =
  'cove' | 'juniper' | 'maple' | 'spruce' | 'ember' | 'vale' | 'breeze' | 'arbor' | 'sol';

export interface VoiceSettings {
  activeTtsProfileId: string;
  systemSpeechSpeed: number;
  profiles: TtsEngineProfile[];
  callEngineMode: VoiceCallEngineMode;
  codexRealtimeVoice: CodexRealtimeVoice;
  callInterruptMode: VoiceCallInterruptMode;
  showLiveTranscriptInCall: boolean;
}

export interface CodexVoiceAccountSummary {
  providerId: string;
  providerName: string;
  email: string;
  planType: string;
  accountId: string;
  isDedicatedSlot: boolean;
}

export const SYSTEM_TTS_PROFILE_ID: string = 'system';
export const VOICE_SETTINGS_KEY: string = 'amber_voice_settings_v1';
export const CODEX_VOICE_AUTH_SLOT_ID: string = '__amber_codex_voice__';

export const TTS_PROVIDER_KINDS: TtsProviderKind[] = [
  'system', 'openai_compatible', 'minimax', 'cosyvoice',
];

export const CLOUD_TTS_PROVIDER_KINDS: TtsProviderKind[] = [
  'openai_compatible', 'minimax', 'cosyvoice',
];

export const CODEX_REALTIME_VOICES: CodexRealtimeVoice[] = [
  'cove', 'juniper', 'maple', 'spruce', 'ember', 'vale', 'breeze', 'arbor', 'sol',
];

export const clampSpeechSpeed = (speed: number): number => {
  if (!Number.isFinite(speed)) return 1.0;
  if (speed < 0.5) return 0.5;
  if (speed > 2.0) return 2.0;
  return Math.round(speed * 100) / 100;
};

export const ttsProviderDisplayName = (kind: TtsProviderKind): string => {
  if (kind === 'openai_compatible') return 'OpenAI 兼容';
  if (kind === 'minimax') return 'MiniMax Speech';
  if (kind === 'cosyvoice') return 'CosyVoice';
  return '系统语音';
};

export const ttsProviderSubtitle = (kind: TtsProviderKind): string => {
  if (kind === 'openai_compatible') return '复用 OpenAI / 中转站 /v1/audio/speech';
  if (kind === 'minimax') return '中文情感与呼吸韵律顶配（T2A v2）';
  if (kind === 'cosyvoice') return '阿里云 DashScope / 硅基流动高性价比流式';
  return '离线零延迟兜底，无需网络和 Key';
};

export const ttsProviderDefaultBaseUrl = (kind: TtsProviderKind): string => {
  if (kind === 'openai_compatible') return 'https://api.openai.com/v1';
  if (kind === 'minimax') return 'https://api.minimaxi.com/v1';
  if (kind === 'cosyvoice') return 'https://api.siliconflow.cn/v1';
  return '';
};

export const ttsProviderDefaultModel = (kind: TtsProviderKind): string => {
  if (kind === 'openai_compatible') return 'gpt-4o-mini-tts';
  if (kind === 'minimax') return 'speech-2.6-turbo';
  if (kind === 'cosyvoice') return 'FunAudioLLM/CosyVoice2-0.5B';
  return 'system';
};

export const ttsProviderModelPresets = (kind: TtsProviderKind): string[] => {
  if (kind === 'openai_compatible') return ['gpt-4o-mini-tts', 'tts-1', 'tts-1-hd'];
  if (kind === 'minimax') return ['speech-2.6-turbo', 'speech-2.8-hd', 'speech-2.6-hd'];
  if (kind === 'cosyvoice') return ['FunAudioLLM/CosyVoice2-0.5B', 'cosyvoice-v2', 'cosyvoice-v3-flash'];
  return ['system'];
};

export const ttsProviderVoicePresets = (kind: TtsProviderKind): TtsVoicePreset[] => {
  if (kind === 'openai_compatible') {
    return [
      { id: 'coral', label: 'Coral（自然温暖）' },
      { id: 'alloy', label: 'Alloy（中性清晰）' },
      { id: 'nova', label: 'Nova（轻快女声）' },
      { id: 'shimmer', label: 'Shimmer（柔和女声）' },
      { id: 'echo', label: 'Echo（沉稳男声）' },
      { id: 'sage', label: 'Sage（知性沉静）' },
    ];
  }
  if (kind === 'minimax') {
    return [
      { id: 'female-shaonv', label: '少女音色' },
      { id: 'female-yujie', label: '御姐音色' },
      { id: 'female-tianmei', label: '甜美女声' },
      { id: 'male-qn-qingse', label: '青涩青年' },
      { id: 'male-qn-jingying', label: '精英青年' },
      { id: 'presenter_female', label: '播报女声' },
    ];
  }
  if (kind === 'cosyvoice') {
    return [
      { id: 'FunAudioLLM/CosyVoice2-0.5B:alex', label: 'Alex（硅基流动）' },
      { id: 'FunAudioLLM/CosyVoice2-0.5B:anna', label: 'Anna（硅基流动）' },
      { id: 'FunAudioLLM/CosyVoice2-0.5B:bella', label: 'Bella（硅基流动）' },
      { id: 'longxiaochun_v2', label: '龙小淳（DashScope v2）' },
      { id: 'longanyang', label: '龙安洋（DashScope v3）' },
    ];
  }
  return [{ id: 'system', label: '跟随系统语言' }];
};

export const ttsProviderDefaultVoiceId = (kind: TtsProviderKind): string => {
  const presets: TtsVoicePreset[] = ttsProviderVoicePresets(kind);
  return presets.length > 0 ? presets[0].id : '';
};

export const codexRealtimeVoiceLabel = (voice: CodexRealtimeVoice): string => {
  if (voice === 'juniper') return 'Juniper（清亮开朗）';
  if (voice === 'maple') return 'Maple（温暖亲切）';
  if (voice === 'spruce') return 'Spruce（温和低沉）';
  if (voice === 'ember') return 'Ember（明亮热情）';
  if (voice === 'vale') return 'Vale（柔和细腻）';
  if (voice === 'breeze') return 'Breeze（轻快灵动）';
  if (voice === 'arbor') return 'Arbor（从容稳重）';
  if (voice === 'sol') return 'Sol（阳光清晰）';
  return 'Cove（沉稳自然）';
};

export const voiceCallEngineModeTitle = (mode: VoiceCallEngineMode): string => {
  if (mode === 'codex_realtime') return 'ChatGPT 极速语音';
  return '全能模式（任意模型 + 流式 TTS）';
};

export const voiceCallEngineModeShortBadge = (mode: VoiceCallEngineMode): string => {
  return mode === 'codex_realtime' ? '极速' : '全能';
};

export const voiceCallEngineModeDetail = (mode: VoiceCallEngineMode): string => {
  if (mode === 'codex_realtime') {
    return 'WebRTC 直连 ChatGPT 语音通道（gpt-live-1.1-codex），超低延迟全双工真人语音，遇工具自动委派给 Amber 主脑';
  }
  return '兼容任意已配置聊天模型与流式 TTS，直接沿用当前对话与完整工具/记忆能力';
};

export const voiceCallInterruptModeTitle = (mode: VoiceCallInterruptMode): string => {
  if (mode === 'headphones_only') return '仅耳机自动打断';
  if (mode === 'push_to_talk') return '点按说话';
  return '自动打断（推荐）';
};

export const makeSystemTtsProfile = (speed: number = 1.0): TtsEngineProfile => ({
  id: SYSTEM_TTS_PROFILE_ID,
  name: '系统语音',
  provider: 'system',
  baseUrl: '',
  apiKeyRef: '',
  linkedChatProviderId: '',
  groupId: '',
  model: 'system',
  voiceId: 'system',
  speed: clampSpeechSpeed(speed),
  instructions: '',
  streaming: false,
});

export const makeTtsProfile = (
  provider: TtsProviderKind,
  id: string,
  name: string = '',
): TtsEngineProfile => ({
  id: id,
  name: name.trim().length > 0 ? name.trim() : ttsProviderDisplayName(provider),
  provider: provider,
  baseUrl: ttsProviderDefaultBaseUrl(provider),
  apiKeyRef: '',
  linkedChatProviderId: '',
  groupId: '',
  model: ttsProviderDefaultModel(provider),
  voiceId: ttsProviderDefaultVoiceId(provider),
  speed: 1.0,
  instructions: '',
  streaming: provider !== 'system',
});

export const makeVoiceSettings = (patch?: Partial<VoiceSettings>): VoiceSettings => {
  const profiles: TtsEngineProfile[] = [];
  if (patch !== undefined && patch.profiles !== undefined) {
    for (let i: number = 0; i < patch.profiles.length; i++) {
      profiles.push(cloneTtsProfile(patch.profiles[i]));
    }
  }
  return {
    activeTtsProfileId: patch !== undefined && patch.activeTtsProfileId !== undefined
      ? patch.activeTtsProfileId : SYSTEM_TTS_PROFILE_ID,
    systemSpeechSpeed: clampSpeechSpeed(
      patch !== undefined && patch.systemSpeechSpeed !== undefined ? patch.systemSpeechSpeed : 1.0),
    profiles: profiles,
    callEngineMode: patch !== undefined && patch.callEngineMode !== undefined
      ? patch.callEngineMode : 'cascaded',
    codexRealtimeVoice: patch !== undefined && patch.codexRealtimeVoice !== undefined
      ? patch.codexRealtimeVoice : 'cove',
    callInterruptMode: patch !== undefined && patch.callInterruptMode !== undefined
      ? patch.callInterruptMode : 'auto',
    showLiveTranscriptInCall: patch !== undefined && patch.showLiveTranscriptInCall !== undefined
      ? patch.showLiveTranscriptInCall : true,
  };
};

export const cloneTtsProfile = (p: TtsEngineProfile): TtsEngineProfile => ({
  id: p.id,
  name: p.name,
  provider: p.provider,
  baseUrl: p.baseUrl,
  apiKeyRef: p.apiKeyRef,
  linkedChatProviderId: p.linkedChatProviderId,
  groupId: p.groupId,
  model: p.model,
  voiceId: p.voiceId,
  speed: clampSpeechSpeed(p.speed),
  instructions: p.instructions,
  streaming: p.streaming,
});

export const resolveActiveTtsProfile = (settings: VoiceSettings): TtsEngineProfile => {
  if (settings.activeTtsProfileId !== SYSTEM_TTS_PROFILE_ID) {
    for (let i: number = 0; i < settings.profiles.length; i++) {
      if (settings.profiles[i].id === settings.activeTtsProfileId) {
        return cloneTtsProfile(settings.profiles[i]);
      }
    }
  }
  return makeSystemTtsProfile(settings.systemSpeechSpeed);
};

export const upsertVoiceTtsProfile = (
  settings: VoiceSettings, profile: TtsEngineProfile, activate: boolean = false,
): VoiceSettings => {
  const nextProfiles: TtsEngineProfile[] = [];
  let replaced: boolean = false;
  for (let i: number = 0; i < settings.profiles.length; i++) {
    if (settings.profiles[i].id === profile.id) {
      nextProfiles.push(cloneTtsProfile(profile));
      replaced = true;
    } else {
      nextProfiles.push(cloneTtsProfile(settings.profiles[i]));
    }
  }
  if (!replaced) {
    nextProfiles.push(cloneTtsProfile(profile));
  }
  return makeVoiceSettings({
    activeTtsProfileId: activate ? profile.id : settings.activeTtsProfileId,
    systemSpeechSpeed: settings.systemSpeechSpeed,
    profiles: nextProfiles,
    callEngineMode: settings.callEngineMode,
    codexRealtimeVoice: settings.codexRealtimeVoice,
    callInterruptMode: settings.callInterruptMode,
    showLiveTranscriptInCall: settings.showLiveTranscriptInCall,
  });
};

export const deleteVoiceTtsProfile = (settings: VoiceSettings, profileId: string): VoiceSettings => {
  const nextProfiles: TtsEngineProfile[] = [];
  for (let i: number = 0; i < settings.profiles.length; i++) {
    if (settings.profiles[i].id !== profileId) {
      nextProfiles.push(cloneTtsProfile(settings.profiles[i]));
    }
  }
  return makeVoiceSettings({
    activeTtsProfileId: settings.activeTtsProfileId === profileId
      ? SYSTEM_TTS_PROFILE_ID : settings.activeTtsProfileId,
    systemSpeechSpeed: settings.systemSpeechSpeed,
    profiles: nextProfiles,
    callEngineMode: settings.callEngineMode,
    codexRealtimeVoice: settings.codexRealtimeVoice,
    callInterruptMode: settings.callInterruptMode,
    showLiveTranscriptInCall: settings.showLiveTranscriptInCall,
  });
};

const isProviderKind = (v: string): boolean =>
  v === 'system' || v === 'openai_compatible' || v === 'minimax' || v === 'cosyvoice';

const isInterruptMode = (v: string): boolean =>
  v === 'auto' || v === 'headphones_only' || v === 'push_to_talk';

const isEngineMode = (v: string): boolean =>
  v === 'cascaded' || v === 'codex_realtime';

const isCodexVoice = (v: string): boolean =>
  CODEX_REALTIME_VOICES.indexOf(v as CodexRealtimeVoice) >= 0;

export const parseVoiceSettings = (raw: string | null): VoiceSettings => {
  if (raw === null || raw.trim().length === 0) return makeVoiceSettings();
  try {
    const obj = JSON.parse(raw) as Record<string, Object>;
    const rawProfiles = obj['profiles'];
    const profiles: TtsEngineProfile[] = [];
    if (Array.isArray(rawProfiles)) {
      for (let i: number = 0; i < rawProfiles.length; i++) {
        const p = rawProfiles[i] as Record<string, Object>;
        if (p === null || typeof p !== 'object') continue;
        const id: string = typeof p['id'] === 'string' ? (p['id'] as string).trim() : '';
        const providerRaw: string = typeof p['provider'] === 'string' ? p['provider'] as string : '';
        if (id.length === 0 || !isProviderKind(providerRaw)) continue;
        const provider: TtsProviderKind = providerRaw as TtsProviderKind;
        profiles.push({
          id: id,
          name: typeof p['name'] === 'string' ? p['name'] as string : ttsProviderDisplayName(provider),
          provider: provider,
          baseUrl: typeof p['baseUrl'] === 'string' ? p['baseUrl'] as string : ttsProviderDefaultBaseUrl(provider),
          apiKeyRef: typeof p['apiKeyRef'] === 'string' ? p['apiKeyRef'] as string : '',
          linkedChatProviderId: typeof p['linkedChatProviderId'] === 'string' ? p['linkedChatProviderId'] as string : '',
          groupId: typeof p['groupId'] === 'string' ? p['groupId'] as string : '',
          model: typeof p['model'] === 'string' ? p['model'] as string : ttsProviderDefaultModel(provider),
          voiceId: typeof p['voiceId'] === 'string' ? p['voiceId'] as string : ttsProviderDefaultVoiceId(provider),
          speed: clampSpeechSpeed(typeof p['speed'] === 'number' ? p['speed'] as number : 1.0),
          instructions: typeof p['instructions'] === 'string' ? p['instructions'] as string : '',
          streaming: typeof p['streaming'] === 'boolean' ? p['streaming'] as boolean : provider !== 'system',
        });
      }
    }
    const activeId: string = typeof obj['activeTtsProfileId'] === 'string'
      ? obj['activeTtsProfileId'] as string : SYSTEM_TTS_PROFILE_ID;
    const speed: number = typeof obj['systemSpeechSpeed'] === 'number'
      ? obj['systemSpeechSpeed'] as number : 1.0;
    const engineRaw: string = typeof obj['callEngineMode'] === 'string'
      ? obj['callEngineMode'] as string : 'cascaded';
    const voiceRaw: string = typeof obj['codexRealtimeVoice'] === 'string'
      ? obj['codexRealtimeVoice'] as string : 'cove';
    const interruptRaw: string = typeof obj['callInterruptMode'] === 'string'
      ? obj['callInterruptMode'] as string : 'auto';
    const showLive: boolean = typeof obj['showLiveTranscriptInCall'] === 'boolean'
      ? obj['showLiveTranscriptInCall'] as boolean : true;

    return makeVoiceSettings({
      activeTtsProfileId: activeId,
      systemSpeechSpeed: speed,
      profiles: profiles,
      callEngineMode: isEngineMode(engineRaw) ? engineRaw as VoiceCallEngineMode : 'cascaded',
      codexRealtimeVoice: isCodexVoice(voiceRaw) ? voiceRaw as CodexRealtimeVoice : 'cove',
      callInterruptMode: isInterruptMode(interruptRaw) ? interruptRaw as VoiceCallInterruptMode : 'auto',
      showLiveTranscriptInCall: showLive,
    });
  } catch (_e) {
    return makeVoiceSettings();
  }
};

export const serializeVoiceSettings = (settings: VoiceSettings): string => {
  return JSON.stringify(makeVoiceSettings(settings));
};

export const loadVoiceSettings = async (kv: KeyValueStore): Promise<VoiceSettings> => {
  const raw: string | null = await kv.get(VOICE_SETTINGS_KEY);
  if (raw !== null) return parseVoiceSettings(raw);
  // Migrate legacy tts_speed preference seamlessly if present
  const legacySpeedRaw: string | null = await kv.get('tts_speed');
  if (legacySpeedRaw !== null) {
    const parsed: number = parseFloat(legacySpeedRaw);
    if (Number.isFinite(parsed)) {
      return makeVoiceSettings({ systemSpeechSpeed: clampSpeechSpeed(parsed) });
    }
  }
  return makeVoiceSettings();
};

export const saveVoiceSettings = async (kv: KeyValueStore, settings: VoiceSettings): Promise<void> => {
  await kv.put(VOICE_SETTINGS_KEY, serializeVoiceSettings(settings));
};

export const formatCodexVoiceAccountLabel = (account: CodexVoiceAccountSummary): string => {
  const email: string = account.email.trim();
  const plan: string = account.planType.trim();
  if (email.length > 0) {
    return plan.length > 0 ? `${email} · ${plan}` : email;
  }
  return account.providerName.trim().length > 0 ? account.providerName.trim() : 'ChatGPT 语音通道';
};

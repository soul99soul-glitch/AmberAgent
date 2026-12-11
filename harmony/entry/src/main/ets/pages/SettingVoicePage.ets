// SettingVoicePage.ets — 「语音与朗读」设置页
// 三组卡片：语音通话 / 朗读声音 / 通话偏好；次级配置收拢至独立底部面板。

import { promptAction } from '@kit.ArkUI';
import { pasteboard } from '@kit.BasicServicesKit';
import type { common, Want } from '@kit.AbilityKit';
import type {
  VoiceSettings, TtsEngineProfile, TtsProviderKind, TtsVoicePreset, CodexRealtimeVoice,
  GeminiLiveVoice, GeminiLiveModelId, VoiceAsrMode,
  VoiceCallInterruptMode, CodexVoiceAccountSummary,
} from '@amber/chat-domain';
import {
  SYSTEM_TTS_PROFILE_ID, CODEX_VOICE_AUTH_SLOT_ID, CLOUD_TTS_PROVIDER_KINDS,
  CODEX_REALTIME_VOICES, GEMINI_LIVE_VOICES, GEMINI_LIVE_MODELS, VOICE_ASR_MODES,
  isRealtimeVoiceEngineMode,
  geminiLiveVoiceTrait, geminiLiveModelTitle, geminiLiveModelDetail,
  voiceAsrModeTitle, voiceAsrModeSubtitle,
  makeVoiceSettings, makeTtsProfile, cloneTtsProfile,
  resolveActiveTtsProfile, activeSpeechSpeed, updateActiveSpeechSpeed,
  resolveProfileNameOnProviderSwitch, clampSpeechSpeed, ttsProviderDisplayName, ttsProviderSubtitle,
  ttsProviderDefaultBaseUrl, ttsProviderDefaultModel, ttsProviderModelPresets,
  ttsProviderVoicePresets, ttsProviderDefaultVoiceId,
  voiceCallEngineModeTitle, voiceCallEngineModeDetail, voiceCallInterruptModeTitle,
  formatCodexVoiceAccountLabel, newId,
} from '@amber/chat-domain';
import {
  CenteredTitleBar, PlainSection, CardGroup, CardToggleRow, Seg, BtnFill, BtnGhost,
  PageSpacer,
} from '../components/PageTemplate.ets';
import { Icon } from '../components/ui/Icon.ets';
import {
  ACCENT, ACCENT_INK, BG, ERROR, GUTTER, INK, INK2, INK3, INK4, LINE, SURFACE2,
  TEXT_STYLES, lineHeightForSize,
} from '../design/tokens.ets';
import {
  FONT_MONO, FONT_MONO_MEDIUM, FONT_SANS_MEDIUM, FONT_SANS_SEMIBOLD,
} from '../design/fonts.ets';
import {
  readVoiceSettings, writeVoiceSettings, listOpenAICompatibleChatProviders,
  listConfiguredGeminiLiveProviders,
  readInlineGeminiVoiceApiKey, saveInlineGeminiVoiceApiKey, resolveGeminiVoiceCredentialSource,
  saveVoiceTtsProfileWithSecret, removeVoiceTtsProfileWithSecret,
  resolveSignedInCodexVoiceAccount, signOutDedicatedCodexVoiceSlot,
  type OpenAICompatibleProviderOption, type GeminiLiveProviderOption,
  type ResolvedGeminiLiveCredentialSource,
} from '../platform_impl/voice/VoiceSettingsStore.ets';
import { sharedUnifiedTtsEngine } from '../platform_impl/voice/UnifiedStreamingTtsEngine.ets';
import {
  requestCodexDeviceCode, pollCodexDeviceCode,
  type CodexDeviceAuthorization,
} from '../platform_impl/CodexOAuthClient.ets';

interface SpeedOption {
  value: number;
  label: string;
  desc: string;
}

interface InterruptOption {
  value: VoiceCallInterruptMode;
  label: string;
  desc: string;
}

const SPEED_OPTIONS: SpeedOption[] = [
  { value: 0.75, label: '0.75×', desc: '较慢' },
  { value: 1.0, label: '1.0×', desc: '标准' },
  { value: 1.25, label: '1.25×', desc: '较快' },
  { value: 1.5, label: '1.5×', desc: '快速' },
];

const INTERRUPT_OPTIONS: InterruptOption[] = [
  { value: 'auto', label: '自动', desc: '说话时自动暂停播报' },
  { value: 'headphones_only', label: '仅耳机', desc: '佩戴耳机时允许说话打断' },
  { value: 'push_to_talk', label: '按住说话', desc: '手动点击后再开始说话' },
];

const CLOUD_PROVIDER_LABELS: string[] = CLOUD_TTS_PROVIDER_KINDS.map(
  (kind: TtsProviderKind): string => ttsProviderDisplayName(kind),
);

const SAMPLE_TEXT: string = '你好，我是 Amber，很高兴认识你。';

const codexVoiceShortName = (voice: CodexRealtimeVoice): string => {
  if (voice === 'juniper') return 'Juniper';
  if (voice === 'maple') return 'Maple';
  if (voice === 'spruce') return 'Spruce';
  if (voice === 'ember') return 'Ember';
  if (voice === 'vale') return 'Vale';
  if (voice === 'breeze') return 'Breeze';
  if (voice === 'arbor') return 'Arbor';
  if (voice === 'sol') return 'Sol';
  return 'Cove';
};

const codexVoiceTrait = (voice: CodexRealtimeVoice): string => {
  if (voice === 'juniper') return '清亮开朗';
  if (voice === 'maple') return '温暖亲切';
  if (voice === 'spruce') return '温和低沉';
  if (voice === 'ember') return '明亮热情';
  if (voice === 'vale') return '柔和细腻';
  if (voice === 'breeze') return '轻快灵动';
  if (voice === 'arbor') return '从容稳重';
  if (voice === 'sol') return '阳光清晰';
  return '沉稳自然';
};

const formatSpeedLabel = (speed: number): string => {
  const clamped: number = clampSpeechSpeed(speed);
  if (Math.abs(clamped - Math.round(clamped)) < 0.001) {
    return `${clamped.toFixed(1)}×`;
  }
  return `${clamped}×`;
};

const formatVoicePresetShortLabel = (profile: TtsEngineProfile): string => {
  const presets: TtsVoicePreset[] = ttsProviderVoicePresets(profile.provider);
  for (let i: number = 0; i < presets.length; i++) {
    if (presets[i].id === profile.voiceId) {
      const raw: string = presets[i].label;
      const parenIdx: number = raw.indexOf('（');
      return parenIdx > 0 ? raw.substring(0, parenIdx) : raw;
    }
  }
  const trimmed: string = profile.voiceId.trim();
  return trimmed.length > 0 ? trimmed : profile.model;
};

// ── 统一卡片单选行（左对齐 14vp，右侧轻盈强调色对勾，无方底图标混搭）──
@Component
struct VoiceRadioRow {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @Prop label: string = '';
  @Prop desc: string = '';
  @Prop selected: boolean = false;
  @Prop trailingActionLabel: string = '';
  @Prop isLast: boolean = false;
  onSelect: () => void = (): void => {};
  onTrailingAction: () => void = (): void => {};
  @State private pressed: boolean = false;

  build(): void {
    Column() {
      Row() {
        Column() {
          Text(this.label)
            .fontSize(16)
            .fontWeight(FontWeight.Medium)
            .lineHeight(lineHeightForSize(16))
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          if (this.desc.length > 0) {
            Text(this.desc)
              .fontSize(12)
              .lineHeight(lineHeightForSize(12))
              .fontFamily(FONT_SANS_MEDIUM)
              .fontColor(INK3)
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .margin({ top: 3 })
          }
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)
        .onClick((): void => { this.onSelect(); })

        if (this.trailingActionLabel.length > 0) {
          Row() {
            Text(this.trailingActionLabel)
              .fontSize(13)
              .fontWeight(FontWeight.Medium)
              .lineHeight(lineHeightForSize(13))
              .fontFamily(FONT_SANS_MEDIUM)
              .fontColor(INK3)
              .maxLines(1)
          }
          .constraintSize({ minWidth: 44, minHeight: 44 })
          .padding({ left: 8, right: 4 })
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .onClick((): void => { this.onTrailingAction(); })
        }

        Row() {
          if (this.selected) {
            Icon({ name: 'check', iconSize: 16, color: this.accentColorStore })
          }
        }
        .width(24)
        .height(24)
        .justifyContent(FlexAlign.End)
        .alignItems(VerticalAlign.Center)
        .margin({ left: 8 })
        .onClick((): void => { this.onSelect(); })
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)
      .constraintSize({ minHeight: 54 })
      .padding({ left: 14, right: 14, top: 12, bottom: 12 })
      .backgroundColor(this.pressed ? SURFACE2 : Color.Transparent)
      .onTouch((e: TouchEvent): void => {
        const down: boolean = e.type === TouchType.Down;
        this.getUIContext().animateTo({ duration: 140, curve: Curve.EaseOut }, (): void => {
          this.pressed = down;
        });
      })
      .onClick((): void => {
        if (this.trailingActionLabel.length === 0) {
          this.onSelect();
        }
      })

      if (!this.isLast) {
        Row() {
          Row()
            .width('100%')
            .height(1)
            .backgroundColor(LINE)
        }
        .width('100%')
        .padding({ left: 14, right: 14 })
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
  }
}

// ── 统一卡片值/操作行（左对齐 14vp，右侧严格单行右对齐 + 尾部省略）──
@Component
struct VoiceValueRow {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @Prop label: string = '';
  @Prop valueText: string = '';
  @Prop valueMono: boolean = false;
  @Prop accentLabel: boolean = false;
  @Prop accentValue: boolean = false;
  @Prop showChevron: boolean = true;
  @Prop isLast: boolean = false;
  onRowClick: () => void = (): void => {};
  @State private pressed: boolean = false;

  build(): void {
    Column() {
      Row() {
        Text(this.label)
          .fontSize(16)
          .fontWeight(FontWeight.Medium)
          .lineHeight(lineHeightForSize(16))
          .fontFamily(FONT_SANS_MEDIUM)
          .fontColor(this.accentLabel ? this.accentColorStore : INK)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .flexShrink(0)

        if (this.valueText.length > 0) {
          Text(this.valueText)
            .fontSize(14)
            .fontWeight(FontWeight.Medium)
            .lineHeight(lineHeightForSize(14))
            .fontFamily(this.valueMono ? FONT_MONO_MEDIUM : FONT_SANS_MEDIUM)
            .fontColor(this.accentValue ? this.accentColorStore : INK3)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .textAlign(TextAlign.End)
            .layoutWeight(1)
            .margin({ left: 16, right: this.showChevron ? 6 : 0 })
        } else {
          Blank()
        }

        if (this.showChevron) {
          Icon({ name: 'chevron_right', iconSize: 16, color: INK4 })
        }
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)
      .constraintSize({ minHeight: 52 })
      .padding({ left: 14, right: 14, top: 12, bottom: 12 })
      .backgroundColor(this.pressed ? SURFACE2 : Color.Transparent)
      .onTouch((e: TouchEvent): void => {
        const down: boolean = e.type === TouchType.Down;
        this.getUIContext().animateTo({ duration: 140, curve: Curve.EaseOut }, (): void => {
          this.pressed = down;
        });
      })
      .onClick((): void => { this.onRowClick(); })

      if (!this.isLast) {
        Row() {
          Row()
            .width('100%')
            .height(1)
            .backgroundColor(LINE)
        }
        .width('100%')
        .padding({ left: 14, right: 14 })
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
  }
}

@Entry
@Component
struct SettingVoicePage {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;

  @State settings: VoiceSettings = makeVoiceSettings();
  @State loaded: boolean = false;
  @State speakingSample: boolean = false;
  @State codexAccount: CodexVoiceAccountSummary | null = null;
  @State codexLoginBusy: boolean = false;
  @State codexUserCode: string = '';
  @State codexVerificationUrl: string = '';
  @State codexLoginStatus: string = '';
  @State chatProviders: OpenAICompatibleProviderOption[] = [];
  @State geminiProviders: GeminiLiveProviderOption[] = [];
  @State inlineGeminiApiKey: string = '';
  @State hasResolvedGeminiKey: boolean = false;
  @State resolvedGeminiKeySourceLabel: string = '';
  @State asrInlineKeyExpanded: boolean = false;

  // Secondary sheet flags (each mounted on a dedicated invisible host node)
  @State realtimeEngineSheetOpen: boolean = false;
  @State voicePickerOpen: boolean = false;
  @State geminiVoicePickerOpen: boolean = false;
  @State geminiModelPickerOpen: boolean = false;
  @State geminiProviderPickerOpen: boolean = false;
  @State accountSheetOpen: boolean = false;
  @State speedPickerOpen: boolean = false;
  @State asrPickerOpen: boolean = false;
  @State interruptPickerOpen: boolean = false;
  @State editorOpen: boolean = false;

  // Cloud TTS Profile editor draft state
  @State editingExisting: boolean = false;
  @State draftId: string = '';
  @State draftProvider: TtsProviderKind = 'openai_compatible';
  @State draftName: string = '';
  @State draftBaseUrl: string = '';
  @State draftApiKey: string = '';
  @State draftLinkedChatProviderId: string = '';
  @State draftGroupId: string = '';
  @State draftModel: string = '';
  @State draftVoiceId: string = '';
  @State draftSpeed: number = 1.0;
  @State draftInstructions: string = '';

  private pageAlive: boolean = true;
  private codexCancelled: boolean = false;
  private unsubTts: (() => void) | null = null;
  private geminiKeySaveTimer: number = -1;
  private geminiKeyDirty: boolean = false;

  aboutToAppear(): void {
    this.pageAlive = true;
    this.unsubTts = sharedUnifiedTtsEngine.subscribe((): void => {
      if (this.pageAlive) {
        this.speakingSample = sharedUnifiedTtsEngine.activeMessageId() === '__sample__';
      }
    });
    this.reloadAll().catch((): void => {
      if (this.pageAlive) this.loaded = true;
    });
  }

  aboutToDisappear(): void {
    this.pageAlive = false;
    this.codexCancelled = true;
    this.clearGeminiKeySaveTimer();
    if (this.geminiKeyDirty) {
      this.geminiKeyDirty = false;
      saveInlineGeminiVoiceApiKey(this.inlineGeminiApiKey).catch((): void => {});
    }
    this.unsubTts?.();
    this.unsubTts = null;
    if (sharedUnifiedTtsEngine.activeMessageId() === '__sample__') {
      sharedUnifiedTtsEngine.stop();
    }
  }

  private async reloadAll(): Promise<void> {
    const loadedSettings: VoiceSettings = await readVoiceSettings();
    const account: CodexVoiceAccountSummary | null = await resolveSignedInCodexVoiceAccount();
    const providers: OpenAICompatibleProviderOption[] = await listOpenAICompatibleChatProviders();
    const geminiList: GeminiLiveProviderOption[] = await listConfiguredGeminiLiveProviders();
    const dedicatedKey: string = await readInlineGeminiVoiceApiKey();
    const credSource: ResolvedGeminiLiveCredentialSource = await resolveGeminiVoiceCredentialSource(
      loadedSettings.geminiLiveProviderId,
    );
    if (!this.pageAlive) return;
    this.settings = loadedSettings;
    this.codexAccount = account;
    this.chatProviders = providers;
    this.geminiProviders = geminiList;
    this.inlineGeminiApiKey = dedicatedKey;
    this.hasResolvedGeminiKey = credSource.credentials !== null;
    this.resolvedGeminiKeySourceLabel = credSource.sourceLabel;
    this.asrInlineKeyExpanded = loadedSettings.asrMode === 'gemini_transcribe_live'
      && !this.hasResolvedGeminiKey
      && loadedSettings.callEngineMode !== 'gemini_live';
    this.loaded = true;
  }

  private clearGeminiKeySaveTimer(): void {
    if (this.geminiKeySaveTimer !== -1) {
      clearTimeout(this.geminiKeySaveTimer);
      this.geminiKeySaveTimer = -1;
    }
  }

  private async refreshGeminiCredentialSource(): Promise<void> {
    const credSource: ResolvedGeminiLiveCredentialSource = await resolveGeminiVoiceCredentialSource(
      this.settings.geminiLiveProviderId,
    );
    if (!this.pageAlive) return;
    this.hasResolvedGeminiKey = credSource.credentials !== null;
    this.resolvedGeminiKeySourceLabel = credSource.sourceLabel;
  }

  private scheduleInlineGeminiKeySave(value: string): void {
    this.inlineGeminiApiKey = value;
    this.geminiKeyDirty = true;
    this.clearGeminiKeySaveTimer();
    this.geminiKeySaveTimer = setTimeout((): void => {
      this.geminiKeySaveTimer = -1;
      this.flushInlineGeminiKeySave();
    }, 350);
  }

  private flushInlineGeminiKeySave(): void {
    this.clearGeminiKeySaveTimer();
    if (!this.geminiKeyDirty) return;
    this.geminiKeyDirty = false;
    const toSave: string = this.inlineGeminiApiKey;
    saveInlineGeminiVoiceApiKey(toSave).then((): Promise<void> => {
      return this.refreshGeminiCredentialSource();
    }).catch((err: Error): void => {
      if (this.pageAlive) {
        promptAction.showToast({ message: `密钥保存失败：${err.message}`, duration: 2000 });
      }
    });
  }

  private shouldShowTopGeminiKeyInput(): boolean {
    return this.settings.callEngineMode === 'gemini_live';
  }

  private shouldShowAsrGeminiKeyInput(): boolean {
    if (this.settings.asrMode !== 'gemini_transcribe_live') return false;
    if (this.shouldShowTopGeminiKeyInput()) return false;
    return this.asrInlineKeyExpanded;
  }

  private persistSettings(next: VoiceSettings): void {
    this.settings = next;
    writeVoiceSettings(next).catch((err: Error): void => {
      promptAction.showToast({ message: `保存失败：${err.message}`, duration: 2000 });
    });
  }

  private updateSettingsField(patch: Partial<VoiceSettings>): void {
    const next: VoiceSettings = makeVoiceSettings({
      activeTtsProfileId: patch.activeTtsProfileId ?? this.settings.activeTtsProfileId,
      systemSpeechSpeed: patch.systemSpeechSpeed ?? this.settings.systemSpeechSpeed,
      profiles: patch.profiles ?? this.settings.profiles,
      callEngineMode: patch.callEngineMode ?? this.settings.callEngineMode,
      asrMode: patch.asrMode ?? this.settings.asrMode,
      codexRealtimeVoice: patch.codexRealtimeVoice ?? this.settings.codexRealtimeVoice,
      geminiLiveVoice: patch.geminiLiveVoice ?? this.settings.geminiLiveVoice,
      geminiLiveModel: patch.geminiLiveModel ?? this.settings.geminiLiveModel,
      geminiLiveProviderId: patch.geminiLiveProviderId ?? this.settings.geminiLiveProviderId,
      callInterruptMode: patch.callInterruptMode ?? this.settings.callInterruptMode,
      showLiveTranscriptInCall: patch.showLiveTranscriptInCall ?? this.settings.showLiveTranscriptInCall,
    });
    this.persistSettings(next);
    if (patch.geminiLiveProviderId !== undefined) {
      this.refreshGeminiCredentialSource().catch((): void => {});
    }
    if (patch.callEngineMode !== undefined) {
      if (next.callEngineMode === 'gemini_live') {
        this.asrInlineKeyExpanded = false;
      } else if (next.asrMode === 'gemini_transcribe_live' && !this.hasResolvedGeminiKey) {
        this.asrInlineKeyExpanded = true;
      }
    }
    if (patch.asrMode !== undefined) {
      this.asrInlineKeyExpanded = next.asrMode === 'gemini_transcribe_live'
        && !this.hasResolvedGeminiKey
        && next.callEngineMode !== 'gemini_live';
    }
  }

  private realtimeEngineLabel(): string {
    return this.settings.callEngineMode === 'gemini_live' ? 'Gemini Live' : 'Codex Realtime';
  }

  private activeGeminiProvider(): GeminiLiveProviderOption | null {
    const preferred: string = this.settings.geminiLiveProviderId.trim().toLowerCase();
    if (preferred.length > 0) {
      for (let i: number = 0; i < this.geminiProviders.length; i++) {
        if (this.geminiProviders[i].id.toLowerCase() === preferred && this.geminiProviders[i].hasApiKey) {
          return this.geminiProviders[i];
        }
      }
    }
    for (let i: number = 0; i < this.geminiProviders.length; i++) {
      if (this.geminiProviders[i].hasApiKey) {
        return this.geminiProviders[i];
      }
    }
    return null;
  }

  private geminiProviderRowValue(): string {
    if (this.inlineGeminiApiKey.trim().length > 0) return '专用密钥';
    const active: GeminiLiveProviderOption | null = this.activeGeminiProvider();
    if (active === null) return '未配置 Key';
    return active.name;
  }

  private accountRowValue(): string {
    if (this.codexAccount === null) return '去登录';
    return formatCodexVoiceAccountLabel(this.codexAccount);
  }

  private isSpeedSelected(target: number): boolean {
    return Math.abs(activeSpeechSpeed(this.settings) - target) < 0.05;
  }

  private profileRowDesc(profile: TtsEngineProfile): string {
    return `${ttsProviderDisplayName(profile.provider)} · ${formatVoicePresetShortLabel(profile)}`;
  }

  private toggleSamplePlayback(): void {
    if (this.speakingSample) {
      sharedUnifiedTtsEngine.stop();
      return;
    }
    const profile: TtsEngineProfile = resolveActiveTtsProfile(this.settings);
    sharedUnifiedTtsEngine.speakSample(profile, SAMPLE_TEXT, '', {
      onFallbackToSystem: (_reason: string): void => {
        promptAction.showToast({ message: '已改用系统声音试听', duration: 2000 });
      },
      onError: (msg: string): void => {
        promptAction.showToast({ message: `试听失败：${msg}`, duration: 2200 });
      },
    }).catch((err: Error): void => {
      promptAction.showToast({ message: `试听失败：${err.message}`, duration: 2200 });
    });
  }

  // ===== Codex Voice OAuth (Dedicated Slot __amber_codex_voice__) =====

  private startCodexVoiceLogin(): void {
    if (this.codexLoginBusy) return;
    this.codexLoginBusy = true;
    this.codexCancelled = false;
    this.codexLoginStatus = '正在获取授权码…';
    this.codexUserCode = '';

    requestCodexDeviceCode().then((auth: CodexDeviceAuthorization): void => {
      if (!this.pageAlive || this.codexCancelled) return;
      this.codexUserCode = auth.userCode;
      this.codexVerificationUrl = auth.verificationUrl;
      this.codexLoginStatus = '请在浏览器中粘贴授权码并完成登录';
      this.copyTextQuietly(auth.userCode);

      pollCodexDeviceCode(CODEX_VOICE_AUTH_SLOT_ID, auth, (): boolean => !this.pageAlive || this.codexCancelled)
        .then(async (): Promise<void> => {
          if (!this.pageAlive) return;
          this.codexLoginBusy = false;
          this.codexUserCode = '';
          this.codexLoginStatus = '';
          this.codexAccount = await resolveSignedInCodexVoiceAccount();
          this.accountSheetOpen = false;
          promptAction.showToast({ message: '登录成功', duration: 1800 });
        })
        .catch((err: Error): void => {
          if (!this.pageAlive) return;
          this.codexLoginBusy = false;
          this.codexUserCode = '';
          this.codexLoginStatus = err.message;
        });
    }).catch((err: Error): void => {
      if (!this.pageAlive) return;
      this.codexLoginBusy = false;
      this.codexLoginStatus = err.message;
    });
  }

  private cancelCodexVoiceLogin(): void {
    this.codexCancelled = true;
    this.codexLoginBusy = false;
    this.codexUserCode = '';
    this.codexLoginStatus = '';
  }

  private copyTextQuietly(text: string): void {
    try {
      const board: pasteboard.SystemPasteboard = pasteboard.getSystemPasteboard();
      board.setDataSync(pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, text));
    } catch (_e) {
      // Best-effort clipboard copy
    }
  }

  private openBrowserUrl(url: string): void {
    const ctx: common.UIAbilityContext | undefined = AppStorage.get<common.UIAbilityContext>('abilityContext');
    if (ctx === undefined) return;
    const want: Want = {
      action: 'ohos.want.action.viewData',
      entities: ['entity.system.browsable'],
      uri: url,
    };
    ctx.startAbility(want).catch((): void => {
      promptAction.showToast({ message: '无法打开浏览器，请手动访问授权页面', duration: 2200 });
    });
  }

  private signOutCodexVoice(): void {
    signOutDedicatedCodexVoiceSlot().then(async (): Promise<void> => {
      if (!this.pageAlive) return;
      this.codexAccount = await resolveSignedInCodexVoiceAccount();
      promptAction.showToast({ message: '已退出登录', duration: 1600 });
    }).catch((err: Error): void => {
      promptAction.showToast({ message: `退出失败：${err.message}`, duration: 2000 });
    });
  }

  // ===== Cloud TTS Profile Editor =====

  private applyProviderDefaults(kind: TtsProviderKind): void {
    const prevProvider: TtsProviderKind = this.draftProvider;
    const draft: TtsEngineProfile = makeTtsProfile(kind, this.draftId.length > 0 ? this.draftId : newId());
    this.draftProvider = draft.provider;
    this.draftName = resolveProfileNameOnProviderSwitch(this.draftName, prevProvider, kind);
    this.draftBaseUrl = draft.baseUrl;
    this.draftLinkedChatProviderId = '';
    this.draftGroupId = '';
    this.draftModel = draft.model;
    this.draftVoiceId = draft.voiceId;
    this.draftInstructions = '';
  }

  private openAddProfileEditor(kind: TtsProviderKind): void {
    this.editingExisting = false;
    this.draftId = newId();
    this.draftName = '';
    this.draftApiKey = '';
    this.draftSpeed = 1.0;
    this.applyProviderDefaults(kind);
    this.editorOpen = true;
  }

  private openEditProfileById(profileId: string, fallback: TtsEngineProfile): void {
    let target: TtsEngineProfile = fallback;
    for (let i: number = 0; i < this.settings.profiles.length; i++) {
      if (this.settings.profiles[i].id === profileId) {
        target = this.settings.profiles[i];
        break;
      }
    }
    this.openEditProfileEditor(target);
  }

  private openEditProfileEditor(profile: TtsEngineProfile): void {
    const copy: TtsEngineProfile = cloneTtsProfile(profile);
    this.editingExisting = true;
    this.draftId = copy.id;
    this.draftProvider = copy.provider;
    this.draftName = copy.name;
    this.draftBaseUrl = copy.baseUrl;
    this.draftApiKey = '';
    this.draftLinkedChatProviderId = copy.linkedChatProviderId;
    this.draftGroupId = copy.groupId;
    this.draftModel = copy.model;
    this.draftVoiceId = copy.voiceId;
    this.draftSpeed = copy.speed;
    this.draftInstructions = copy.instructions;
    this.editorOpen = true;
  }

  private draftProviderIndex(): number {
    const idx: number = CLOUD_TTS_PROVIDER_KINDS.indexOf(this.draftProvider);
    return idx >= 0 ? idx : 0;
  }

  private saveDraftProfile(): void {
    const profile: TtsEngineProfile = {
      id: this.draftId.length > 0 ? this.draftId : newId(),
      name: this.draftName.trim().length > 0 ? this.draftName.trim() : ttsProviderDisplayName(this.draftProvider),
      provider: this.draftProvider,
      baseUrl: this.draftBaseUrl.trim().length > 0
        ? this.draftBaseUrl.trim() : ttsProviderDefaultBaseUrl(this.draftProvider),
      apiKeyRef: '',
      linkedChatProviderId: this.draftProvider === 'openai_compatible' ? this.draftLinkedChatProviderId.trim() : '',
      groupId: this.draftGroupId.trim(),
      model: this.draftModel.trim().length > 0 ? this.draftModel.trim() : ttsProviderDefaultModel(this.draftProvider),
      voiceId: this.draftVoiceId.trim().length > 0
        ? this.draftVoiceId.trim() : ttsProviderDefaultVoiceId(this.draftProvider),
      speed: clampSpeechSpeed(this.draftSpeed),
      instructions: this.draftInstructions.trim(),
      streaming: true,
    };
    saveVoiceTtsProfileWithSecret(profile, this.draftApiKey, true).then((next: VoiceSettings): void => {
      if (!this.pageAlive) return;
      this.settings = next;
      this.editorOpen = false;
      promptAction.showToast({ message: `已启用「${profile.name}」`, duration: 1600 });
    }).catch((err: Error): void => {
      promptAction.showToast({ message: `保存失败：${err.message}`, duration: 2200 });
    });
  }

  private deleteDraftProfile(): void {
    if (!this.editingExisting || this.draftId.length === 0) return;
    removeVoiceTtsProfileWithSecret(this.draftId).then((next: VoiceSettings): void => {
      if (!this.pageAlive) return;
      this.settings = next;
      this.editorOpen = false;
      promptAction.showToast({ message: '已删除', duration: 1500 });
    }).catch((err: Error): void => {
      promptAction.showToast({ message: `删除失败：${err.message}`, duration: 2000 });
    });
  }

  // ===== Main Setting Cards (@Builder strictly for CardGroup) =====

  @Builder
  VoiceCallCard(): void {
    Column() {
      VoiceRadioRow({
        label: voiceCallEngineModeTitle('codex_realtime'),
        desc: this.settings.callEngineMode === 'gemini_live'
          ? voiceCallEngineModeDetail('gemini_live')
          : voiceCallEngineModeDetail('codex_realtime'),
        selected: isRealtimeVoiceEngineMode(this.settings.callEngineMode),
        isLast: false,
        onSelect: (): void => {
          if (!isRealtimeVoiceEngineMode(this.settings.callEngineMode)) {
            this.updateSettingsField({ callEngineMode: 'codex_realtime' });
          }
        },
      })

      VoiceRadioRow({
        label: voiceCallEngineModeTitle('cascaded'),
        desc: voiceCallEngineModeDetail('cascaded'),
        selected: this.settings.callEngineMode === 'cascaded',
        isLast: !isRealtimeVoiceEngineMode(this.settings.callEngineMode),
        onSelect: (): void => {
          this.updateSettingsField({ callEngineMode: 'cascaded' });
        },
      })

      if (isRealtimeVoiceEngineMode(this.settings.callEngineMode)) {
        VoiceValueRow({
          label: '极速引擎',
          valueText: this.realtimeEngineLabel(),
          showChevron: true,
          isLast: false,
          onRowClick: (): void => { this.realtimeEngineSheetOpen = true; },
        })

        if (this.settings.callEngineMode === 'codex_realtime') {
          VoiceValueRow({
            label: '音色',
            valueText: codexVoiceShortName(this.settings.codexRealtimeVoice),
            showChevron: true,
            isLast: false,
            onRowClick: (): void => { this.voicePickerOpen = true; },
          })

          VoiceValueRow({
            label: '账号',
            valueText: this.accountRowValue(),
            accentValue: this.codexAccount === null,
            showChevron: true,
            isLast: true,
            onRowClick: (): void => { this.accountSheetOpen = true; },
          })
        } else {
          VoiceValueRow({
            label: '音色',
            valueText: this.settings.geminiLiveVoice,
            showChevron: true,
            isLast: false,
            onRowClick: (): void => { this.geminiVoicePickerOpen = true; },
          })

          VoiceValueRow({
            label: '对话模式',
            valueText: geminiLiveModelTitle(this.settings.geminiLiveModel),
            showChevron: true,
            isLast: false,
            onRowClick: (): void => { this.geminiModelPickerOpen = true; },
          })

          VoiceValueRow({
            label: '服务商',
            valueText: this.geminiProviderRowValue(),
            accentValue: !this.hasResolvedGeminiKey,
            showChevron: true,
            isLast: false,
            onRowClick: (): void => { this.geminiProviderPickerOpen = true; },
          })

          this.InlineGeminiApiKeyRow(true)
        }
      }
    }
    .width('100%')
  }

  @Builder
  InlineGeminiApiKeyRow(isLast: boolean): void {
    Column() {
      Column({ space: 6 }) {
        Text('Gemini API Key')
          .fontSize(12)
          .fontWeight(FontWeight.Medium)
          .fontFamily(FONT_SANS_MEDIUM)
          .fontColor(INK3)
        TextInput({
          text: this.inlineGeminiApiKey,
          placeholder: this.activeGeminiProvider() !== null
            ? '留空复用已配置的服务商密钥'
            : '输入 Gemini API Key',
        })
          .type(InputType.Normal)
          .cancelButton({ style: CancelButtonStyle.INPUT })
          .backgroundColor(SURFACE2)
          .borderRadius(10)
          .padding({ left: 12, right: 12, top: 10, bottom: 10 })
          .fontSize(14)
          .fontFamily(FONT_MONO)
          .fontColor(INK)
          .placeholderColor(INK4)
          .onChange((v: string): void => {
            this.scheduleInlineGeminiKeySave(v);
          })
          .onBlur((): void => {
            this.flushInlineGeminiKeySave();
          })
          .onSubmit((): void => {
            this.flushInlineGeminiKeySave();
          })
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
      .padding({ left: 14, right: 14, top: 10, bottom: 12 })

      if (!isLast) {
        Row() {
          Row()
            .width('100%')
            .height(1)
            .backgroundColor(LINE)
        }
        .width('100%')
        .padding({ left: 14, right: 14 })
      }
    }
    .width('100%')
  }

  @Builder
  ReadingVoiceCard(): void {
    Column() {
      VoiceRadioRow({
        label: ttsProviderDisplayName('system'),
        desc: ttsProviderSubtitle('system'),
        selected: this.settings.activeTtsProfileId === SYSTEM_TTS_PROFILE_ID,
        isLast: false,
        onSelect: (): void => {
          this.updateSettingsField({ activeTtsProfileId: SYSTEM_TTS_PROFILE_ID });
        },
      })

      ForEach(this.settings.profiles, (profile: TtsEngineProfile): void => {
        VoiceRadioRow({
          label: profile.name,
          desc: this.profileRowDesc(profile),
          selected: this.settings.activeTtsProfileId === profile.id,
          trailingActionLabel: '编辑',
          isLast: false,
          onSelect: (): void => {
            this.updateSettingsField({ activeTtsProfileId: profile.id });
          },
          onTrailingAction: (): void => {
            this.openEditProfileById(profile.id, profile);
          },
        })
      }, (p: TtsEngineProfile): string => `tts-${p.id}-${this.settings.activeTtsProfileId === p.id}-${p.name}-${p.voiceId}-${p.speed}`)

      VoiceValueRow({
        label: '语速',
        valueText: formatSpeedLabel(activeSpeechSpeed(this.settings)),
        valueMono: true,
        showChevron: true,
        isLast: false,
        onRowClick: (): void => { this.speedPickerOpen = true; },
      })

      VoiceValueRow({
        label: this.speakingSample ? '停止试听' : '试听声音',
        valueText: this.speakingSample ? '播放中' : '',
        accentValue: this.speakingSample,
        showChevron: !this.speakingSample,
        isLast: false,
        onRowClick: (): void => { this.toggleSamplePlayback(); },
      })

      VoiceValueRow({
        label: '+ 添加声音',
        accentLabel: true,
        showChevron: false,
        isLast: true,
        onRowClick: (): void => { this.openAddProfileEditor('openai_compatible'); },
      })
    }
    .width('100%')
  }

  @Builder
  CallPreferenceCard(): void {
    Column() {
      VoiceValueRow({
        label: '语音识别',
        valueText: voiceAsrModeTitle(this.settings.asrMode),
        showChevron: true,
        isLast: false,
        onRowClick: (): void => { this.asrPickerOpen = true; },
      })

      if (this.shouldShowAsrGeminiKeyInput()) {
        this.InlineGeminiApiKeyRow(false)
      } else if (this.settings.asrMode === 'gemini_transcribe_live' && this.resolvedGeminiKeySourceLabel.length > 0) {
        Column() {
          Text(this.resolvedGeminiKeySourceLabel)
            .fontSize(12)
            .lineHeight(lineHeightForSize(12))
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK3)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .width('100%')
            .padding({ left: 14, right: 14, top: 8, bottom: 10 })
          Row() {
            Row()
              .width('100%')
              .height(1)
              .backgroundColor(LINE)
          }
          .width('100%')
          .padding({ left: 14, right: 14 })
        }
        .width('100%')
      }

      VoiceValueRow({
        label: '打断方式',
        valueText: voiceCallInterruptModeTitle(this.settings.callInterruptMode),
        showChevron: true,
        isLast: false,
        onRowClick: (): void => { this.interruptPickerOpen = true; },
      })

      CardToggleRow({
        label: '实时字幕',
        desc: '',
        checked: this.settings.showLiveTranscriptInCall,
        isLast: true,
        onToggle: (): void => {
          this.updateSettingsField({ showLiveTranscriptInCall: !this.settings.showLiveTranscriptInCall });
        },
      })
    }
    .width('100%')
  }

  // ===== Secondary Bottom Sheets =====

  @Builder
  SheetHeader(title: string, onClose: () => void): void {
    Row() {
      Text(title)
        .fontSize(18)
        .fontWeight(FontWeight.Bold)
        .lineHeight(lineHeightForSize(18))
        .fontFamily(FONT_SANS_SEMIBOLD)
        .fontColor(INK)
      Blank()
      Row() {
        Text('关闭')
          .fontSize(14)
          .fontWeight(FontWeight.Medium)
          .fontFamily(FONT_SANS_MEDIUM)
          .fontColor(INK3)
      }
      .constraintSize({ minWidth: 44, minHeight: 44 })
      .justifyContent(FlexAlign.End)
      .alignItems(VerticalAlign.Center)
      .onClick((): void => { onClose(); })
    }
    .width('100%')
    .alignItems(VerticalAlign.Center)
  }

  @Builder
  RealtimeEngineListCard(): void {
    Column() {
      VoiceRadioRow({
        label: 'Codex Realtime',
        desc: '使用 ChatGPT 订阅账号进行实时对话',
        selected: this.settings.callEngineMode === 'codex_realtime',
        isLast: false,
        onSelect: (): void => {
          this.updateSettingsField({ callEngineMode: 'codex_realtime' });
          this.realtimeEngineSheetOpen = false;
        },
      })
      VoiceRadioRow({
        label: 'Gemini Live',
        desc: '复用已配置的 Gemini 接口，超低延迟原生语音',
        selected: this.settings.callEngineMode === 'gemini_live',
        isLast: true,
        onSelect: (): void => {
          this.updateSettingsField({ callEngineMode: 'gemini_live' });
          this.realtimeEngineSheetOpen = false;
        },
      })
    }
    .width('100%')
  }

  @Builder
  RealtimeEnginePickerSheet(): void {
    Column({ space: 12 }) {
      this.SheetHeader('选择极速引擎', (): void => { this.realtimeEngineSheetOpen = false; })
      CardGroup({ radius: 18, stroke: true, content: (): void => { this.RealtimeEngineListCard(); } })
      Column().height(20)
    }
    .width('100%')
    .padding({ left: GUTTER, right: GUTTER, top: 12, bottom: 16 })
    .backgroundColor(BG)
  }

  @Builder
  GeminiVoiceListCard(): void {
    Column() {
      ForEach(GEMINI_LIVE_VOICES, (voice: GeminiLiveVoice, idx: number): void => {
        VoiceRadioRow({
          label: voice,
          desc: geminiLiveVoiceTrait(voice),
          selected: this.settings.geminiLiveVoice === voice,
          isLast: idx === GEMINI_LIVE_VOICES.length - 1,
          onSelect: (): void => {
            this.updateSettingsField({ geminiLiveVoice: voice });
            this.geminiVoicePickerOpen = false;
          },
        })
      }, (voice: GeminiLiveVoice): string => `gemini-voice-${voice}-${this.settings.geminiLiveVoice === voice}`)
    }
    .width('100%')
  }

  @Builder
  GeminiVoicePickerSheet(): void {
    Column({ space: 12 }) {
      this.SheetHeader('选择 Gemini 音色', (): void => { this.geminiVoicePickerOpen = false; })
      Scroll() {
        Column() {
          CardGroup({ radius: 18, stroke: true, content: (): void => { this.GeminiVoiceListCard(); } })
          Column().height(20)
        }
        .width('100%')
      }
      .align(Alignment.TopStart)
      .layoutWeight(1)
    }
    .width('100%')
    .height('100%')
    .padding({ left: GUTTER, right: GUTTER, top: 12, bottom: 12 })
    .backgroundColor(BG)
  }

  @Builder
  GeminiModelListCard(): void {
    Column() {
      ForEach(GEMINI_LIVE_MODELS, (model: GeminiLiveModelId, idx: number): void => {
        VoiceRadioRow({
          label: geminiLiveModelTitle(model),
          desc: geminiLiveModelDetail(model),
          selected: this.settings.geminiLiveModel === model,
          isLast: idx === GEMINI_LIVE_MODELS.length - 1,
          onSelect: (): void => {
            this.updateSettingsField({ geminiLiveModel: model });
            this.geminiModelPickerOpen = false;
          },
        })
      }, (model: GeminiLiveModelId): string => `gemini-model-${model}-${this.settings.geminiLiveModel === model}`)
    }
    .width('100%')
  }

  @Builder
  GeminiModelPickerSheet(): void {
    Column({ space: 12 }) {
      this.SheetHeader('选择对话模式', (): void => { this.geminiModelPickerOpen = false; })
      CardGroup({ radius: 18, stroke: true, content: (): void => { this.GeminiModelListCard(); } })
      Column().height(20)
    }
    .width('100%')
    .padding({ left: GUTTER, right: GUTTER, top: 12, bottom: 16 })
    .backgroundColor(BG)
  }

  @Builder
  GeminiProviderListCard(): void {
    Column() {
      if (this.geminiProviders.length === 0) {
        Column({ space: 6 }) {
          Text('未找到已配置的 Google Gemini 服务商')
            .fontSize(15)
            .fontWeight(FontWeight.Medium)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK)
          Text('请先在「设置 › 模型服务商」中添加 Google Gemini 并填入 API Key（支持官方地址与自定义代理），保存后会自动复用。')
            .fontSize(13)
            .lineHeight(19)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK3)
        }
        .width('100%')
        .padding({ left: 16, right: 16, top: 16, bottom: 16 })
        .alignItems(HorizontalAlign.Start)
      } else {
        VoiceRadioRow({
          label: '自动选择',
          desc: '优先使用已启用的 Google Gemini 服务商',
          selected: this.settings.geminiLiveProviderId.length === 0,
          isLast: this.geminiProviders.length === 0,
          onSelect: (): void => {
            this.updateSettingsField({ geminiLiveProviderId: '' });
            this.geminiProviderPickerOpen = false;
          },
        })
        ForEach(this.geminiProviders, (opt: GeminiLiveProviderOption, idx: number): void => {
          VoiceRadioRow({
            label: opt.name,
            desc: opt.hasApiKey ? '' : '未填写 API Key',
            selected: this.settings.geminiLiveProviderId === opt.id,
            isLast: idx === this.geminiProviders.length - 1,
            onSelect: (): void => {
              this.updateSettingsField({ geminiLiveProviderId: opt.id });
              this.geminiProviderPickerOpen = false;
            },
          })
        }, (opt: GeminiLiveProviderOption): string => `gprov-${opt.id}-${this.settings.geminiLiveProviderId === opt.id}-${opt.hasApiKey}`)
      }
    }
    .width('100%')
  }

  @Builder
  GeminiProviderPickerSheet(): void {
    Column({ space: 12 }) {
      this.SheetHeader('选择 Gemini 服务商', (): void => { this.geminiProviderPickerOpen = false; })
      CardGroup({ radius: 18, stroke: true, content: (): void => { this.GeminiProviderListCard(); } })
      Column().height(20)
    }
    .width('100%')
    .padding({ left: GUTTER, right: GUTTER, top: 12, bottom: 16 })
    .backgroundColor(BG)
  }

  @Builder
  CodexVoiceListCard(): void {
    Column() {
      ForEach(CODEX_REALTIME_VOICES, (voice: CodexRealtimeVoice, idx: number): void => {
        VoiceRadioRow({
          label: codexVoiceShortName(voice),
          desc: codexVoiceTrait(voice),
          selected: this.settings.codexRealtimeVoice === voice,
          isLast: idx === CODEX_REALTIME_VOICES.length - 1,
          onSelect: (): void => {
            this.updateSettingsField({ codexRealtimeVoice: voice });
            this.voicePickerOpen = false;
          },
        })
      }, (voice: CodexRealtimeVoice): string => `pick-voice-${voice}-${this.settings.codexRealtimeVoice === voice}`)
    }
    .width('100%')
  }

  @Builder
  VoicePickerSheet(): void {
    Column({ space: 12 }) {
      this.SheetHeader('选择音色', (): void => { this.voicePickerOpen = false; })
      Scroll() {
        Column() {
          CardGroup({ radius: 18, stroke: true, content: (): void => { this.CodexVoiceListCard(); } })
          Column().height(20)
        }
        .width('100%')
      }
      .align(Alignment.TopStart)
      .layoutWeight(1)
    }
    .width('100%')
    .height('100%')
    .padding({ left: GUTTER, right: GUTTER, top: 12, bottom: 12 })
    .backgroundColor(BG)
  }

  @Builder
  AccountDetailCard(): void {
    Column({ space: 14 }) {
      if (this.codexAccount !== null) {
        Column({ space: 4 }) {
          Text(formatCodexVoiceAccountLabel(this.codexAccount))
            .fontSize(16)
            .fontWeight(FontWeight.Medium)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Text(this.codexAccount.planType.trim().length > 0
            ? `已登录 · ${this.codexAccount.planType.trim()}`
            : '已登录')
            .fontSize(13)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK3)
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
      } else {
        Text('登录 ChatGPT 账号后即可使用极速语音')
          .fontSize(14)
          .lineHeight(20)
          .fontFamily(FONT_SANS_MEDIUM)
          .fontColor(INK2)
          .width('100%')
      }

      if (this.codexLoginBusy && this.codexUserCode.length > 0) {
        Column({ space: 8 }) {
          Text('授权码（已复制）')
            .fontSize(12)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK3)
          Text(this.codexUserCode)
            .fontSize(22)
            .fontWeight(FontWeight.Bold)
            .fontFamily(FONT_MONO_MEDIUM)
            .fontColor(this.accentColorStore)
            .letterSpacing(2)
          if (this.codexLoginStatus.length > 0) {
            Text(this.codexLoginStatus)
              .fontSize(12)
              .lineHeight(18)
              .fontColor(INK2)
          }
          Row({ space: 8 }) {
            BtnFill({
              label: '打开浏览器',
              onTap: (): void => {
                this.copyTextQuietly(this.codexUserCode);
                this.openBrowserUrl(this.codexVerificationUrl);
              },
            })
            BtnGhost({
              label: '取消',
              onTap: (): void => { this.cancelCodexVoiceLogin(); },
            })
          }
          .width('100%')
          .margin({ top: 4 })
        }
        .width('100%')
        .padding(12)
        .borderRadius(12)
        .backgroundColor(SURFACE2)
        .alignItems(HorizontalAlign.Start)
      } else {
        if (this.codexLoginStatus.length > 0) {
          Text(this.codexLoginStatus)
            .fontSize(12)
            .lineHeight(18)
            .fontColor(ERROR)
            .width('100%')
        }
        Row({ space: 8 }) {
          BtnFill({
            label: this.codexLoginBusy
              ? '正在获取授权码…'
              : (this.codexAccount !== null ? '重新登录' : '登录账号'),
            onTap: (): void => { this.startCodexVoiceLogin(); },
          })
          if (this.codexAccount !== null && this.codexAccount.isDedicatedSlot) {
            BtnGhost({
              label: '退出登录',
              onTap: (): void => { this.signOutCodexVoice(); },
            })
          }
        }
        .width('100%')
      }
    }
    .width('100%')
    .padding({ left: 16, right: 16, top: 16, bottom: 16 })
  }

  @Builder
  AccountSheet(): void {
    Column({ space: 12 }) {
      this.SheetHeader('语音账号', (): void => { this.accountSheetOpen = false; })
      CardGroup({ radius: 18, stroke: true, content: (): void => { this.AccountDetailCard(); } })
      Column().height(20)
    }
    .width('100%')
    .padding({ left: GUTTER, right: GUTTER, top: 12, bottom: 16 })
    .backgroundColor(BG)
  }

  @Builder
  SpeedListCard(): void {
    Column() {
      ForEach(SPEED_OPTIONS, (opt: SpeedOption, idx: number): void => {
        VoiceRadioRow({
          label: opt.label,
          desc: opt.desc,
          selected: this.isSpeedSelected(opt.value),
          isLast: idx === SPEED_OPTIONS.length - 1,
          onSelect: (): void => {
            this.persistSettings(updateActiveSpeechSpeed(this.settings, opt.value));
            this.speedPickerOpen = false;
          },
        })
      }, (opt: SpeedOption): string => `speed-${opt.value}-${this.isSpeedSelected(opt.value)}`)
    }
    .width('100%')
  }

  @Builder
  SpeedPickerSheet(): void {
    Column({ space: 12 }) {
      this.SheetHeader('朗读语速', (): void => { this.speedPickerOpen = false; })
      CardGroup({ radius: 18, stroke: true, content: (): void => { this.SpeedListCard(); } })
      Column().height(20)
    }
    .width('100%')
    .padding({ left: GUTTER, right: GUTTER, top: 12, bottom: 16 })
    .backgroundColor(BG)
  }

  @Builder
  AsrModeListCard(): void {
    Column() {
      ForEach(VOICE_ASR_MODES, (mode: VoiceAsrMode, idx: number): void => {
        VoiceRadioRow({
          label: voiceAsrModeTitle(mode),
          desc: voiceAsrModeSubtitle(mode),
          selected: this.settings.asrMode === mode,
          isLast: idx === VOICE_ASR_MODES.length - 1,
          onSelect: (): void => {
            this.updateSettingsField({ asrMode: mode });
            this.asrPickerOpen = false;
          },
        })
      }, (mode: VoiceAsrMode): string => `asr-${mode}-${this.settings.asrMode === mode}`)
    }
    .width('100%')
  }

  @Builder
  AsrPickerSheet(): void {
    Column({ space: 12 }) {
      this.SheetHeader('语音识别', (): void => { this.asrPickerOpen = false; })
      CardGroup({ radius: 18, stroke: true, content: (): void => { this.AsrModeListCard(); } })
      Column().height(20)
    }
    .width('100%')
    .padding({ left: GUTTER, right: GUTTER, top: 12, bottom: 16 })
    .backgroundColor(BG)
  }

  @Builder
  InterruptListCard(): void {
    Column() {
      ForEach(INTERRUPT_OPTIONS, (opt: InterruptOption, idx: number): void => {
        VoiceRadioRow({
          label: opt.label,
          desc: opt.desc,
          selected: this.settings.callInterruptMode === opt.value,
          isLast: idx === INTERRUPT_OPTIONS.length - 1,
          onSelect: (): void => {
            this.updateSettingsField({ callInterruptMode: opt.value });
            this.interruptPickerOpen = false;
          },
        })
      }, (opt: InterruptOption): string => `int-${opt.value}-${this.settings.callInterruptMode === opt.value}`)
    }
    .width('100%')
  }

  @Builder
  InterruptPickerSheet(): void {
    Column({ space: 12 }) {
      this.SheetHeader('打断方式', (): void => { this.interruptPickerOpen = false; })
      CardGroup({ radius: 18, stroke: true, content: (): void => { this.InterruptListCard(); } })
      Column().height(20)
    }
    .width('100%')
    .padding({ left: GUTTER, right: GUTTER, top: 12, bottom: 16 })
    .backgroundColor(BG)
  }

  @Builder
  ProfileEditorSheet(): void {
    Scroll() {
      Column({ space: 14 }) {
        this.SheetHeader(
          this.editingExisting ? '编辑声音' : '添加声音',
          (): void => { this.editorOpen = false; },
        )

        if (!this.editingExisting) {
          Column({ space: 6 }) {
            Text('服务商')
              .fontSize(12)
              .fontFamily(FONT_SANS_MEDIUM)
              .fontColor(INK3)
            Seg({
              options: CLOUD_PROVIDER_LABELS,
              selected: this.draftProviderIndex(),
              onSelect: (idx: number): void => {
                const nextKind: TtsProviderKind = CLOUD_TTS_PROVIDER_KINDS[idx] ?? 'openai_compatible';
                if (nextKind !== this.draftProvider) {
                  this.applyProviderDefaults(nextKind);
                }
              },
            })
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
        }

        Column({ space: 6 }) {
          Text('名称')
            .fontSize(12)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK3)
          TextInput({ text: this.draftName, placeholder: ttsProviderDisplayName(this.draftProvider) })
            .cancelButton({ style: CancelButtonStyle.INPUT })
            .backgroundColor(SURFACE2)
            .borderRadius(10)
            .padding(12)
            .fontColor(INK)
            .onChange((v: string): void => { this.draftName = v; })
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)

        if (this.draftProvider === 'openai_compatible' && this.chatProviders.length > 0) {
          Column({ space: 6 }) {
            Text('复用聊天服务商')
              .fontSize(12)
              .fontFamily(FONT_SANS_MEDIUM)
              .fontColor(INK3)
            Flex({ wrap: FlexWrap.Wrap }) {
              Text('单独填写')
                .fontSize(12)
                .fontFamily(FONT_SANS_MEDIUM)
                .fontColor(this.draftLinkedChatProviderId.length === 0 ? ACCENT_INK : INK2)
                .padding({ left: 10, right: 10, top: 6, bottom: 6 })
                .margin({ right: 6, bottom: 6 })
                .borderRadius(8)
                .backgroundColor(this.draftLinkedChatProviderId.length === 0 ? this.accentColorStore : SURFACE2)
                .onClick((): void => { this.draftLinkedChatProviderId = ''; })
              ForEach(this.chatProviders, (opt: OpenAICompatibleProviderOption): void => {
                Text(opt.name)
                  .fontSize(12)
                  .fontFamily(FONT_SANS_MEDIUM)
                  .fontColor(this.draftLinkedChatProviderId === opt.id ? ACCENT_INK : INK2)
                  .padding({ left: 10, right: 10, top: 6, bottom: 6 })
                  .margin({ right: 6, bottom: 6 })
                  .borderRadius(8)
                  .backgroundColor(this.draftLinkedChatProviderId === opt.id ? this.accentColorStore : SURFACE2)
                  .onClick((): void => {
                    this.draftLinkedChatProviderId = opt.id;
                    if (opt.baseUrl.length > 0) this.draftBaseUrl = opt.baseUrl;
                  })
              }, (opt: OpenAICompatibleProviderOption): string => `link-prov-${opt.id}-${this.draftLinkedChatProviderId === opt.id}`)
            }
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
        }

        if (this.draftLinkedChatProviderId.length === 0) {
          Column({ space: 6 }) {
            Text('接口地址')
              .fontSize(12)
              .fontFamily(FONT_SANS_MEDIUM)
              .fontColor(INK3)
            TextInput({ text: this.draftBaseUrl, placeholder: ttsProviderDefaultBaseUrl(this.draftProvider) })
              .cancelButton({ style: CancelButtonStyle.INPUT })
              .backgroundColor(SURFACE2)
              .borderRadius(10)
              .padding(12)
              .fontColor(INK)
              .onChange((v: string): void => { this.draftBaseUrl = v; })
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)

          Column({ space: 6 }) {
            Text('API Key')
              .fontSize(12)
              .fontFamily(FONT_SANS_MEDIUM)
              .fontColor(INK3)
            TextInput({
              text: this.draftApiKey,
              placeholder: this.editingExisting ? '留空保持不变' : '输入 API Key',
            })
              .cancelButton({ style: CancelButtonStyle.INPUT })
              .backgroundColor(SURFACE2)
              .borderRadius(10)
              .padding(12)
              .fontColor(INK)
              .onChange((v: string): void => { this.draftApiKey = v; })
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
        }

        if (this.draftProvider === 'minimax') {
          Column({ space: 6 }) {
            Text('GroupId（选填）')
              .fontSize(12)
              .fontFamily(FONT_SANS_MEDIUM)
              .fontColor(INK3)
            TextInput({ text: this.draftGroupId, placeholder: 'MiniMax GroupId' })
              .cancelButton({ style: CancelButtonStyle.INPUT })
              .backgroundColor(SURFACE2)
              .borderRadius(10)
              .padding(12)
              .fontColor(INK)
              .onChange((v: string): void => { this.draftGroupId = v; })
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
        }

        Column({ space: 6 }) {
          Text('模型')
            .fontSize(12)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK3)
          TextInput({ text: this.draftModel, placeholder: ttsProviderDefaultModel(this.draftProvider) })
            .cancelButton({ style: CancelButtonStyle.INPUT })
            .backgroundColor(SURFACE2)
            .borderRadius(10)
            .padding(12)
            .fontColor(INK)
            .onChange((v: string): void => { this.draftModel = v; })
          Flex({ wrap: FlexWrap.Wrap }) {
            ForEach(ttsProviderModelPresets(this.draftProvider), (m: string): void => {
              Text(m)
                .fontSize(11.5)
                .fontFamily(FONT_MONO)
                .fontColor(this.draftModel === m ? ACCENT_INK : INK2)
                .padding({ left: 10, right: 10, top: 6, bottom: 6 })
                .margin({ right: 6, bottom: 6 })
                .borderRadius(8)
                .backgroundColor(this.draftModel === m ? this.accentColorStore : SURFACE2)
                .onClick((): void => { this.draftModel = m; })
            }, (m: string): string => `m-${this.draftProvider}-${m}-${this.draftModel === m}`)
          }
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)

        Column({ space: 6 }) {
          Text('音色')
            .fontSize(12)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK3)
          TextInput({ text: this.draftVoiceId, placeholder: ttsProviderDefaultVoiceId(this.draftProvider) })
            .cancelButton({ style: CancelButtonStyle.INPUT })
            .backgroundColor(SURFACE2)
            .borderRadius(10)
            .padding(12)
            .fontColor(INK)
            .onChange((v: string): void => { this.draftVoiceId = v; })
          Flex({ wrap: FlexWrap.Wrap }) {
            ForEach(ttsProviderVoicePresets(this.draftProvider), (v: TtsVoicePreset): void => {
              Text(v.label)
                .fontSize(12)
                .fontFamily(FONT_SANS_MEDIUM)
                .fontColor(this.draftVoiceId === v.id ? ACCENT_INK : INK2)
                .padding({ left: 10, right: 10, top: 6, bottom: 6 })
                .margin({ right: 6, bottom: 6 })
                .borderRadius(8)
                .backgroundColor(this.draftVoiceId === v.id ? this.accentColorStore : SURFACE2)
                .onClick((): void => { this.draftVoiceId = v.id; })
            }, (v: TtsVoicePreset): string => `v-${this.draftProvider}-${v.id}-${this.draftVoiceId === v.id}`)
          }
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)

        Column({ space: 6 }) {
          Text(this.draftProvider === 'minimax' ? '情绪（选填）' : '声音风格（选填）')
            .fontSize(12)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK3)
          TextInput({
            text: this.draftInstructions,
            placeholder: this.draftProvider === 'minimax' ? '例如：happy、neutral' : '例如：自然亲切、语速稍慢',
          })
            .cancelButton({ style: CancelButtonStyle.INPUT })
            .backgroundColor(SURFACE2)
            .borderRadius(10)
            .padding(12)
            .fontColor(INK)
            .onChange((v: string): void => { this.draftInstructions = v; })
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)

        Row({ space: 10 }) {
          BtnFill({
            label: '保存',
            onTap: (): void => { this.saveDraftProfile(); },
          })
          if (this.editingExisting) {
            BtnGhost({
              label: '删除',
              onTap: (): void => { this.deleteDraftProfile(); },
            })
          }
        }
        .width('100%')
        .margin({ top: 4 })

        Column().height(24)
      }
      .width('100%')
      .padding({ left: GUTTER, right: GUTTER, top: 12, bottom: 20 })
    }
    .width('100%')
    .backgroundColor(BG)
  }

  build(): void {
    Column() {
      ForEach([this.themeEpoch], (_e: number): void => {
        // 独立宿主节点注册各次级面板，互不干扰收起状态
        Column() {}
          .width(0)
          .height(0)
          .hitTestBehavior(HitTestMode.None)
          .bindSheet(this.realtimeEngineSheetOpen, this.RealtimeEnginePickerSheet(), {
            height: SheetSize.FIT_CONTENT,
            dragBar: true,
            showClose: false,
            backgroundColor: BG,
            onDisappear: (): void => { this.realtimeEngineSheetOpen = false; },
          })

        Column() {}
          .width(0)
          .height(0)
          .hitTestBehavior(HitTestMode.None)
          .bindSheet(this.geminiVoicePickerOpen, this.GeminiVoicePickerSheet(), {
            height: SheetSize.MEDIUM,
            dragBar: true,
            showClose: false,
            backgroundColor: BG,
            onDisappear: (): void => { this.geminiVoicePickerOpen = false; },
          })

        Column() {}
          .width(0)
          .height(0)
          .hitTestBehavior(HitTestMode.None)
          .bindSheet(this.geminiModelPickerOpen, this.GeminiModelPickerSheet(), {
            height: SheetSize.FIT_CONTENT,
            dragBar: true,
            showClose: false,
            backgroundColor: BG,
            onDisappear: (): void => { this.geminiModelPickerOpen = false; },
          })

        Column() {}
          .width(0)
          .height(0)
          .hitTestBehavior(HitTestMode.None)
          .bindSheet(this.geminiProviderPickerOpen, this.GeminiProviderPickerSheet(), {
            height: SheetSize.FIT_CONTENT,
            dragBar: true,
            showClose: false,
            backgroundColor: BG,
            onDisappear: (): void => { this.geminiProviderPickerOpen = false; },
          })

        Column() {}
          .width(0)
          .height(0)
          .hitTestBehavior(HitTestMode.None)
          .bindSheet(this.voicePickerOpen, this.VoicePickerSheet(), {
            height: SheetSize.MEDIUM,
            dragBar: true,
            showClose: false,
            backgroundColor: BG,
            onDisappear: (): void => { this.voicePickerOpen = false; },
          })

        Column() {}
          .width(0)
          .height(0)
          .hitTestBehavior(HitTestMode.None)
          .bindSheet(this.accountSheetOpen, this.AccountSheet(), {
            height: SheetSize.FIT_CONTENT,
            dragBar: true,
            showClose: false,
            backgroundColor: BG,
            onDisappear: (): void => { this.accountSheetOpen = false; },
          })

        Column() {}
          .width(0)
          .height(0)
          .hitTestBehavior(HitTestMode.None)
          .bindSheet(this.speedPickerOpen, this.SpeedPickerSheet(), {
            height: SheetSize.FIT_CONTENT,
            dragBar: true,
            showClose: false,
            backgroundColor: BG,
            onDisappear: (): void => { this.speedPickerOpen = false; },
          })

        Column() {}
          .width(0)
          .height(0)
          .hitTestBehavior(HitTestMode.None)
          .bindSheet(this.asrPickerOpen, this.AsrPickerSheet(), {
            height: SheetSize.FIT_CONTENT,
            dragBar: true,
            showClose: false,
            backgroundColor: BG,
            onDisappear: (): void => { this.asrPickerOpen = false; },
          })

        Column() {}
          .width(0)
          .height(0)
          .hitTestBehavior(HitTestMode.None)
          .bindSheet(this.interruptPickerOpen, this.InterruptPickerSheet(), {
            height: SheetSize.FIT_CONTENT,
            dragBar: true,
            showClose: false,
            backgroundColor: BG,
            onDisappear: (): void => { this.interruptPickerOpen = false; },
          })

        Column() {}
          .width(0)
          .height(0)
          .hitTestBehavior(HitTestMode.None)
          .bindSheet(this.editorOpen, this.ProfileEditorSheet(), {
            height: SheetSize.LARGE,
            dragBar: true,
            showClose: false,
            backgroundColor: BG,
            onDisappear: (): void => { this.editorOpen = false; },
          })

        CenteredTitleBar({ title: '语音与朗读' })

        if (!this.loaded) {
          Text('加载中…')
            .fontSize(TEXT_STYLES.body.size)
            .fontColor(INK3)
            .padding({ top: 40 })
        } else {
          Scroll() {
            Column() {
              PlainSection({ label: '语音通话' })
              CardGroup({ radius: 18, stroke: true, content: (): void => { this.VoiceCallCard(); } })
                .margin({ left: GUTTER, right: GUTTER })

              PlainSection({ label: '朗读声音' })
              CardGroup({ radius: 18, stroke: true, content: (): void => { this.ReadingVoiceCard(); } })
                .margin({ left: GUTTER, right: GUTTER })

              PlainSection({ label: '通话偏好' })
              CardGroup({ radius: 18, stroke: true, content: (): void => { this.CallPreferenceCard(); } })
                .margin({ left: GUTTER, right: GUTTER })

              PageSpacer()
            }
            .width('100%')
          }
          .align(Alignment.TopStart)
          .layoutWeight(1)
        }
      }, (e: number): string => `voice-theme-${e}`)
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
    .height('100%')
    .backgroundColor(BG)
  }
}

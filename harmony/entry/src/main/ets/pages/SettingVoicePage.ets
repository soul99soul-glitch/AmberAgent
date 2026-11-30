// SettingVoicePage.ets — 独立的「语音与朗读」设置页
// 统一管理：
//   1. 通话引擎模式（全能模式 / ChatGPT 极速语音）
//   2. ChatGPT 极速语音（内嵌独立槽位 __amber_codex_voice__ 一键设备码授权 + 9 款官方音色，绝不干扰官方 SIWC 聊天服务商）
//   3. 统一流式 TTS 朗读引擎（系统语音 CoreSpeechKit + OpenAI 兼容 / MiniMax / CosyVoice，支持试听与复选聊天服务商）
//   4. 通话打断策略与实时字幕开关

import { promptAction } from '@kit.ArkUI';
import { pasteboard } from '@kit.BasicServicesKit';
import type { common, Want } from '@kit.AbilityKit';
import type {
  VoiceSettings, TtsEngineProfile, TtsProviderKind, TtsVoicePreset, CodexRealtimeVoice,
  VoiceCallEngineMode, VoiceCallInterruptMode, CodexVoiceAccountSummary,
} from '@amber/chat-domain';
import {
  SYSTEM_TTS_PROFILE_ID, CODEX_VOICE_AUTH_SLOT_ID, CLOUD_TTS_PROVIDER_KINDS,
  CODEX_REALTIME_VOICES, makeVoiceSettings, makeTtsProfile, cloneTtsProfile,
  resolveActiveTtsProfile, clampSpeechSpeed, ttsProviderDisplayName, ttsProviderSubtitle,
  ttsProviderDefaultBaseUrl, ttsProviderDefaultModel, ttsProviderModelPresets,
  ttsProviderVoicePresets, ttsProviderDefaultVoiceId, codexRealtimeVoiceLabel,
  voiceCallEngineModeDetail, formatCodexVoiceAccountLabel, newId,
} from '@amber/chat-domain';
import {
  CenteredTitleBar, PlainSection, CardGroup, CardToggleRow, Seg, BtnFill, BtnGhost,
  StatusChip, FooterNote,
} from '../components/PageTemplate.ets';
import {
  ACCENT, ACCENT_INK, BG, ERROR, GUTTER, INK, INK2, INK3, LINE, SURFACE, SURFACE2,
  TEXT_STYLES, accentSoftBg,
} from '../design/tokens.ets';
import { FONT_MONO, FONT_MONO_MEDIUM, FONT_SANS_MEDIUM, FONT_SANS_SEMIBOLD } from '../design/fonts.ets';
import {
  readVoiceSettings, writeVoiceSettings, listOpenAICompatibleChatProviders,
  saveVoiceTtsProfileWithSecret, removeVoiceTtsProfileWithSecret,
  resolveSignedInCodexVoiceAccount, signOutDedicatedCodexVoiceSlot,
  type OpenAICompatibleProviderOption,
} from '../platform_impl/voice/VoiceSettingsStore.ets';
import { sharedUnifiedTtsEngine } from '../platform_impl/voice/UnifiedStreamingTtsEngine.ets';
import {
  requestCodexDeviceCode, pollCodexDeviceCode,
  type CodexDeviceAuthorization,
} from '../platform_impl/CodexOAuthClient.ets';

const SPEED_LABELS: string[] = ['0.75×', '1.0×', '1.25×', '1.5×'];
const SPEED_VALUES: number[] = [0.75, 1.0, 1.25, 1.5];
const ENGINE_MODE_LABELS: string[] = ['全能模式', 'ChatGPT 极速语音'];
const ENGINE_MODE_VALUES: VoiceCallEngineMode[] = ['cascaded', 'codex_realtime'];
const INTERRUPT_LABELS: string[] = ['自动打断', '仅耳机', '点按说话'];
const INTERRUPT_VALUES: VoiceCallInterruptMode[] = ['auto', 'headphones_only', 'push_to_talk'];
const SAMPLE_TEXT: string = '你好，我是 Amber。这是一段统一流式语音引擎试听，支持实时自然断句播报。';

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

  // Cloud TTS Profile editor sheet state
  @State editorOpen: boolean = false;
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
    if (!this.pageAlive) return;
    this.settings = loadedSettings;
    this.codexAccount = account;
    this.chatProviders = providers;
    this.loaded = true;
  }

  private persistSettings(next: VoiceSettings): void {
    this.settings = next;
    writeVoiceSettings(next).catch((err: Error): void => {
      promptAction.showToast({ message: `保存失败：${err.message}`, duration: 2000 });
    });
  }

  private engineModeIndex(): number {
    const idx: number = ENGINE_MODE_VALUES.indexOf(this.settings.callEngineMode);
    return idx >= 0 ? idx : 0;
  }

  private interruptModeIndex(): number {
    const idx: number = INTERRUPT_VALUES.indexOf(this.settings.callInterruptMode);
    return idx >= 0 ? idx : 0;
  }

  private speedIndexOf(speed: number): number {
    let best: number = 1;
    let dist: number = Math.abs(speed - SPEED_VALUES[1]);
    for (let i: number = 0; i < SPEED_VALUES.length; i++) {
      const d: number = Math.abs(speed - SPEED_VALUES[i]);
      if (d < dist) {
        best = i;
        dist = d;
      }
    }
    return best;
  }

  private updateSettingsField(patch: Partial<VoiceSettings>): void {
    const next: VoiceSettings = makeVoiceSettings({
      activeTtsProfileId: patch.activeTtsProfileId ?? this.settings.activeTtsProfileId,
      systemSpeechSpeed: patch.systemSpeechSpeed ?? this.settings.systemSpeechSpeed,
      profiles: patch.profiles ?? this.settings.profiles,
      callEngineMode: patch.callEngineMode ?? this.settings.callEngineMode,
      codexRealtimeVoice: patch.codexRealtimeVoice ?? this.settings.codexRealtimeVoice,
      callInterruptMode: patch.callInterruptMode ?? this.settings.callInterruptMode,
      showLiveTranscriptInCall: patch.showLiveTranscriptInCall ?? this.settings.showLiveTranscriptInCall,
    });
    this.persistSettings(next);
  }

  private toggleSamplePlayback(): void {
    if (this.speakingSample) {
      sharedUnifiedTtsEngine.stop();
      return;
    }
    const profile: TtsEngineProfile = resolveActiveTtsProfile(this.settings);
    sharedUnifiedTtsEngine.speakSample(profile, SAMPLE_TEXT, '', {
      onFallbackToSystem: (reason: string): void => {
        promptAction.showToast({ message: `云端试听已降级系统语音：${reason}`, duration: 2400 });
      },
      onError: (msg: string): void => {
        promptAction.showToast({ message: `试听失败：${msg}`, duration: 2200 });
      },
    }).catch((err: Error): void => {
      promptAction.showToast({ message: `试听失败：${err.message}`, duration: 2200 });
    });
  }

  // ===== Embedded Codex Voice OAuth (Dedicated Slot __amber_codex_voice__) =====

  private startCodexVoiceLogin(): void {
    if (this.codexLoginBusy) return;
    this.codexLoginBusy = true;
    this.codexCancelled = false;
    this.codexLoginStatus = '正在获取设备授权码…';
    this.codexUserCode = '';

    requestCodexDeviceCode().then((auth: CodexDeviceAuthorization): void => {
      if (!this.pageAlive || this.codexCancelled) return;
      this.codexUserCode = auth.userCode;
      this.codexVerificationUrl = auth.verificationUrl;
      this.codexLoginStatus = '请在浏览器中粘贴授权码并完成 ChatGPT 登录…';
      this.copyTextQuietly(auth.userCode);

      pollCodexDeviceCode(CODEX_VOICE_AUTH_SLOT_ID, auth, (): boolean => !this.pageAlive || this.codexCancelled)
        .then(async (): Promise<void> => {
          if (!this.pageAlive) return;
          this.codexLoginBusy = false;
          this.codexUserCode = '';
          this.codexLoginStatus = '';
          this.codexAccount = await resolveSignedInCodexVoiceAccount();
          promptAction.showToast({ message: 'ChatGPT 极速语音授权成功', duration: 1800 });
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
      promptAction.showToast({ message: '无法拉起系统浏览器，请手动访问授权地址', duration: 2200 });
    });
  }

  private signOutCodexVoice(): void {
    signOutDedicatedCodexVoiceSlot().then(async (): Promise<void> => {
      if (!this.pageAlive) return;
      this.codexAccount = await resolveSignedInCodexVoiceAccount();
      promptAction.showToast({ message: '已退出语音通道授权', duration: 1600 });
    }).catch((err: Error): void => {
      promptAction.showToast({ message: `退出失败：${err.message}`, duration: 2000 });
    });
  }

  // ===== Cloud TTS Profile Editor =====

  private openAddProfileEditor(kind: TtsProviderKind): void {
    const draft: TtsEngineProfile = makeTtsProfile(kind, newId());
    this.editingExisting = false;
    this.draftId = draft.id;
    this.draftProvider = draft.provider;
    this.draftName = draft.name;
    this.draftBaseUrl = draft.baseUrl;
    this.draftApiKey = '';
    this.draftLinkedChatProviderId = '';
    this.draftGroupId = '';
    this.draftModel = draft.model;
    this.draftVoiceId = draft.voiceId;
    this.draftSpeed = draft.speed;
    this.draftInstructions = '';
    this.editorOpen = true;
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

  private saveDraftProfile(): void {
    const profile: TtsEngineProfile = {
      id: this.draftId.length > 0 ? this.draftId : newId(),
      name: this.draftName.trim().length > 0 ? this.draftName.trim() : ttsProviderDisplayName(this.draftProvider),
      provider: this.draftProvider,
      baseUrl: this.draftBaseUrl.trim().length > 0 ? this.draftBaseUrl.trim() : ttsProviderDefaultBaseUrl(this.draftProvider),
      apiKeyRef: '',
      linkedChatProviderId: this.draftProvider === 'openai_compatible' ? this.draftLinkedChatProviderId.trim() : '',
      groupId: this.draftGroupId.trim(),
      model: this.draftModel.trim().length > 0 ? this.draftModel.trim() : ttsProviderDefaultModel(this.draftProvider),
      voiceId: this.draftVoiceId.trim().length > 0 ? this.draftVoiceId.trim() : ttsProviderDefaultVoiceId(this.draftProvider),
      speed: clampSpeechSpeed(this.draftSpeed),
      instructions: this.draftInstructions.trim(),
      streaming: true,
    };
    saveVoiceTtsProfileWithSecret(profile, this.draftApiKey, true).then((next: VoiceSettings): void => {
      if (!this.pageAlive) return;
      this.settings = next;
      this.editorOpen = false;
      promptAction.showToast({ message: `已保存并启用「${profile.name}」`, duration: 1600 });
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
      promptAction.showToast({ message: '已删除朗读配置', duration: 1500 });
    }).catch((err: Error): void => {
      promptAction.showToast({ message: `删除失败：${err.message}`, duration: 2000 });
    });
  }

  // ===== Section Cards (@Builder strictly for CardGroup) =====

  @Builder
  EngineModeCard(): void {
    Column({ space: 10 }) {
      Seg({
        options: ENGINE_MODE_LABELS,
        selected: this.engineModeIndex(),
        onSelect: (idx: number): void => {
          this.updateSettingsField({ callEngineMode: ENGINE_MODE_VALUES[idx] });
        },
      })
      Text(voiceCallEngineModeDetail(this.settings.callEngineMode))
        .fontSize(12.5)
        .lineHeight(18)
        .fontColor(INK3)
        .width('100%')
    }
    .width('100%')
    .padding({ left: 14, right: 14, top: 12, bottom: 12 })
  }

  @Builder
  CodexRealtimeCard(): void {
    Column({ space: 12 }) {
      Row({ space: 8 }) {
        Column({ space: 2 }) {
          Text('ChatGPT 极速语音')
            .fontSize(16)
            .fontWeight(FontWeight.Medium)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK)
          Text(this.codexAccount !== null
            ? formatCodexVoiceAccountLabel(this.codexAccount)
            : '独立语音通道授权，不影响现有官方 ChatGPT 聊天服务商')
            .fontSize(12)
            .fontColor(INK3)
            .maxLines(2)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        StatusChip({
          text: this.codexAccount !== null ? '已授权' : '未登录',
          tone: this.codexAccount !== null ? 'success' : 'muted',
        })
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)

      if (this.codexLoginBusy && this.codexUserCode.length > 0) {
        Column({ space: 8 }) {
          Text('设备授权码（已自动复制）')
            .fontSize(12)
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
              .fontColor(INK2)
          }
          Row({ space: 8 }) {
            BtnFill({
              label: '打开浏览器登录',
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
        }
        .width('100%')
        .padding(12)
        .borderRadius(12)
        .backgroundColor(SURFACE2)
      } else {
        if (this.codexLoginStatus.length > 0) {
          Text(this.codexLoginStatus)
            .fontSize(12)
            .fontColor(ERROR)
            .width('100%')
        }
        Row({ space: 8 }) {
          BtnFill({
            label: this.codexLoginBusy
              ? '正在获取授权码…'
              : (this.codexAccount !== null ? '重新授权语音通道' : '一键授权 ChatGPT 语音'),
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

      Divider().color(LINE).strokeWidth(0.5)

      Column({ space: 8 }) {
        Row() {
          Text('极速语音音色')
            .fontSize(14)
            .fontWeight(FontWeight.Medium)
            .fontColor(INK)
          Blank()
          Text(codexRealtimeVoiceLabel(this.settings.codexRealtimeVoice))
            .fontSize(12)
            .fontColor(INK3)
        }
        .width('100%')

        Flex({ wrap: FlexWrap.Wrap }) {
          ForEach(CODEX_REALTIME_VOICES, (voice: CodexRealtimeVoice): void => {
            Text(voice.toUpperCase())
              .fontSize(11.5)
              .fontFamily(FONT_MONO)
              .fontColor(this.settings.codexRealtimeVoice === voice ? ACCENT_INK : INK2)
              .padding({ left: 10, right: 10, top: 6, bottom: 6 })
              .margin({ right: 6, bottom: 6 })
              .borderRadius(999)
              .backgroundColor(this.settings.codexRealtimeVoice === voice ? this.accentColorStore : SURFACE2)
              .border({ width: 0.75, color: this.settings.codexRealtimeVoice === voice ? this.accentColorStore : LINE })
              .onClick((): void => {
                this.updateSettingsField({ codexRealtimeVoice: voice });
              })
          }, (voice: CodexRealtimeVoice): string => `codex-voice-${voice}-${this.settings.codexRealtimeVoice === voice}`)
        }
        .width('100%')
      }
      .width('100%')
    }
    .width('100%')
    .padding({ left: 14, right: 14, top: 12, bottom: 12 })
  }

  @Builder
  TtsProfilesCard(): void {
    Column({ space: 10 }) {
      // Built-in System TTS row
      Row({ space: 10 }) {
        Column({ space: 2 }) {
          Text('系统语音（离线零延迟兜底）')
            .fontSize(15)
            .fontWeight(FontWeight.Medium)
            .fontColor(INK)
          Text(ttsProviderSubtitle('system'))
            .fontSize(12)
            .fontColor(INK3)
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        StatusChip({
          text: this.settings.activeTtsProfileId === SYSTEM_TTS_PROFILE_ID ? '当前使用' : '切换',
          tone: this.settings.activeTtsProfileId === SYSTEM_TTS_PROFILE_ID ? 'accent' : 'muted',
        })
      }
      .width('100%')
      .padding(10)
      .borderRadius(12)
      .backgroundColor(this.settings.activeTtsProfileId === SYSTEM_TTS_PROFILE_ID
        ? accentSoftBg(this.accentColorStore) : SURFACE2)
      .onClick((): void => {
        this.updateSettingsField({ activeTtsProfileId: SYSTEM_TTS_PROFILE_ID });
      })

      // User cloud TTS profiles
      ForEach(this.settings.profiles, (profile: TtsEngineProfile): void => {
        Row({ space: 10 }) {
          Column({ space: 2 }) {
            Text(profile.name)
              .fontSize(15)
              .fontWeight(FontWeight.Medium)
              .fontColor(INK)
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
            Text(`${ttsProviderDisplayName(profile.provider)} · ${profile.model} · ${profile.voiceId}`)
              .fontSize(12)
              .fontFamily(FONT_MONO)
              .fontColor(INK3)
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
          }
          .alignItems(HorizontalAlign.Start)
          .layoutWeight(1)
          .onClick((): void => {
            this.updateSettingsField({ activeTtsProfileId: profile.id });
          })

          Text('编辑')
            .fontSize(12.5)
            .fontColor(this.accentColorStore)
            .padding({ left: 8, right: 8, top: 6, bottom: 6 })
            .onClick((): void => { this.openEditProfileEditor(profile); })

          StatusChip({
            text: this.settings.activeTtsProfileId === profile.id ? '当前' : '启用',
            tone: this.settings.activeTtsProfileId === profile.id ? 'accent' : 'muted',
          })
            .onClick((): void => {
              this.updateSettingsField({ activeTtsProfileId: profile.id });
            })
        }
        .width('100%')
        .padding(10)
        .borderRadius(12)
        .backgroundColor(this.settings.activeTtsProfileId === profile.id
          ? accentSoftBg(this.accentColorStore) : SURFACE2)
      }, (p: TtsEngineProfile): string => `tts-prof-${p.id}-${this.settings.activeTtsProfileId === p.id}-${p.model}-${p.voiceId}`)

      // Quick add cloud TTS buttons
      Row({ space: 6 }) {
        ForEach(CLOUD_TTS_PROVIDER_KINDS, (kind: TtsProviderKind): void => {
          Text(`+ ${ttsProviderDisplayName(kind)}`)
            .fontSize(12)
            .fontColor(INK2)
            .padding({ left: 10, right: 10, top: 7, bottom: 7 })
            .borderRadius(999)
            .backgroundColor(SURFACE2)
            .border({ width: 0.75, color: LINE })
            .onClick((): void => { this.openAddProfileEditor(kind); })
        }, (kind: TtsProviderKind): string => `add-tts-${kind}`)
      }
      .width('100%')

      Divider().color(LINE).strokeWidth(0.5)

      // Speed + sample test
      Row() {
        Text('默认朗读语速')
          .fontSize(15)
          .fontWeight(FontWeight.Medium)
          .fontColor(INK)
        Blank()
        Text(`${this.settings.systemSpeechSpeed}×`)
          .fontSize(TEXT_STYLES.meta.size)
          .fontFamily(FONT_MONO_MEDIUM)
          .fontColor(INK3)
      }
      .width('100%')

      Seg({
        options: SPEED_LABELS,
        selected: this.speedIndexOf(this.settings.systemSpeechSpeed),
        onSelect: (idx: number): void => {
          this.updateSettingsField({ systemSpeechSpeed: SPEED_VALUES[idx] });
        },
      })

      Row({ space: 10 }) {
        Text('使用当前启用引擎试听（云端异常自动无感回退系统语音）')
          .fontSize(12)
          .fontColor(INK3)
          .layoutWeight(1)
        BtnFill({
          label: this.speakingSample ? '停止试听' : '试听',
          onTap: (): void => { this.toggleSamplePlayback(); },
        })
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)
    }
    .width('100%')
    .padding({ left: 14, right: 14, top: 12, bottom: 12 })
  }

  @Builder
  CallInteractionCard(): void {
    Column() {
      Column({ space: 8 }) {
        Text('通话打断策略')
          .fontSize(15)
          .fontWeight(FontWeight.Medium)
          .fontColor(INK)
          .width('100%')
        Seg({
          options: INTERRUPT_LABELS,
          selected: this.interruptModeIndex(),
          onSelect: (idx: number): void => {
            this.updateSettingsField({ callInterruptMode: INTERRUPT_VALUES[idx] });
          },
        })
      }
      .width('100%')
      .padding({ left: 14, right: 14, top: 12, bottom: 12 })

      Divider().color(LINE).strokeWidth(0.5).margin({ left: 14, right: 14 })

      CardToggleRow({
        label: '通话实时字幕',
        desc: '通话条内实时显示双方语音转写与任务状态',
        checked: this.settings.showLiveTranscriptInCall,
        isLast: true,
        onToggle: (): void => {
          this.updateSettingsField({ showLiveTranscriptInCall: !this.settings.showLiveTranscriptInCall });
        },
      })
    }
    .width('100%')
  }

  @Builder
  ProfileEditorSheet(): void {
    Scroll() {
      Column({ space: 12 }) {
        Row() {
          Text(this.editingExisting ? '编辑云端朗读引擎' : `添加 ${ttsProviderDisplayName(this.draftProvider)}`)
            .fontSize(18)
            .fontWeight(FontWeight.Bold)
            .fontFamily(FONT_SANS_SEMIBOLD)
            .fontColor(INK)
          Blank()
          Text('关闭')
            .fontSize(14)
            .fontColor(INK3)
            .onClick((): void => { this.editorOpen = false; })
        }
        .width('100%')

        Column({ space: 4 }) {
          Text('配置名称').fontSize(12).fontColor(INK3)
          TextInput({ text: this.draftName, placeholder: ttsProviderDisplayName(this.draftProvider) })
            .backgroundColor(SURFACE2).borderRadius(10).padding(12).fontColor(INK)
            .onChange((v: string): void => { this.draftName = v; })
        }.width('100%').alignItems(HorizontalAlign.Start)

        if (this.draftProvider === 'openai_compatible' && this.chatProviders.length > 0) {
          Column({ space: 6 }) {
            Text('可选：复用已有 OpenAI 兼容聊天服务商的端点与 Key').fontSize(12).fontColor(INK3)
            Flex({ wrap: FlexWrap.Wrap }) {
              Text('独立填写 Key')
                .fontSize(12)
                .fontColor(this.draftLinkedChatProviderId.length === 0 ? ACCENT_INK : INK2)
                .padding({ left: 10, right: 10, top: 6, bottom: 6 })
                .margin({ right: 6, bottom: 6 })
                .borderRadius(999)
                .backgroundColor(this.draftLinkedChatProviderId.length === 0 ? this.accentColorStore : SURFACE2)
                .onClick((): void => { this.draftLinkedChatProviderId = ''; })
              ForEach(this.chatProviders, (opt: OpenAICompatibleProviderOption): void => {
                Text(opt.name)
                  .fontSize(12)
                  .fontColor(this.draftLinkedChatProviderId === opt.id ? ACCENT_INK : INK2)
                  .padding({ left: 10, right: 10, top: 6, bottom: 6 })
                  .margin({ right: 6, bottom: 6 })
                  .borderRadius(999)
                  .backgroundColor(this.draftLinkedChatProviderId === opt.id ? this.accentColorStore : SURFACE2)
                  .onClick((): void => {
                    this.draftLinkedChatProviderId = opt.id;
                    if (opt.baseUrl.length > 0) this.draftBaseUrl = opt.baseUrl;
                  })
              }, (opt: OpenAICompatibleProviderOption): string => `link-prov-${opt.id}-${this.draftLinkedChatProviderId === opt.id}`)
            }
          }.width('100%').alignItems(HorizontalAlign.Start)
        }

        if (this.draftLinkedChatProviderId.length === 0) {
          Column({ space: 4 }) {
            Text('API Base URL').fontSize(12).fontColor(INK3)
            TextInput({ text: this.draftBaseUrl, placeholder: ttsProviderDefaultBaseUrl(this.draftProvider) })
              .backgroundColor(SURFACE2).borderRadius(10).padding(12).fontColor(INK)
              .onChange((v: string): void => { this.draftBaseUrl = v; })
          }.width('100%').alignItems(HorizontalAlign.Start)

          Column({ space: 4 }) {
            Text(this.editingExisting ? 'API Key（留空则保留已加密存储的 Key）' : 'API Key（加密存储，不进明文设置）')
              .fontSize(12).fontColor(INK3)
            TextInput({ text: this.draftApiKey, placeholder: 'sk-...' })
              .type(InputType.Password)
              .backgroundColor(SURFACE2).borderRadius(10).padding(12).fontColor(INK)
              .onChange((v: string): void => { this.draftApiKey = v; })
          }.width('100%').alignItems(HorizontalAlign.Start)
        }

        if (this.draftProvider === 'minimax') {
          Column({ space: 4 }) {
            Text('GroupId（可选）').fontSize(12).fontColor(INK3)
            TextInput({ text: this.draftGroupId, placeholder: 'MiniMax GroupId' })
              .backgroundColor(SURFACE2).borderRadius(10).padding(12).fontColor(INK)
              .onChange((v: string): void => { this.draftGroupId = v; })
          }.width('100%').alignItems(HorizontalAlign.Start)
        }

        Column({ space: 6 }) {
          Text('模型').fontSize(12).fontColor(INK3)
          TextInput({ text: this.draftModel, placeholder: ttsProviderDefaultModel(this.draftProvider) })
            .backgroundColor(SURFACE2).borderRadius(10).padding(12).fontColor(INK)
            .onChange((v: string): void => { this.draftModel = v; })
          Flex({ wrap: FlexWrap.Wrap }) {
            ForEach(ttsProviderModelPresets(this.draftProvider), (m: string): void => {
              Text(m)
                .fontSize(11.5).fontFamily(FONT_MONO)
                .fontColor(this.draftModel === m ? ACCENT_INK : INK2)
                .padding({ left: 8, right: 8, top: 5, bottom: 5 })
                .margin({ right: 6, bottom: 6 })
                .borderRadius(999)
                .backgroundColor(this.draftModel === m ? this.accentColorStore : SURFACE2)
                .onClick((): void => { this.draftModel = m; })
            }, (m: string): string => `m-${m}-${this.draftModel === m}`)
          }
        }.width('100%').alignItems(HorizontalAlign.Start)

        Column({ space: 6 }) {
          Text('音色 ID').fontSize(12).fontColor(INK3)
          TextInput({ text: this.draftVoiceId, placeholder: ttsProviderDefaultVoiceId(this.draftProvider) })
            .backgroundColor(SURFACE2).borderRadius(10).padding(12).fontColor(INK)
            .onChange((v: string): void => { this.draftVoiceId = v; })
          Flex({ wrap: FlexWrap.Wrap }) {
            ForEach(ttsProviderVoicePresets(this.draftProvider), (v: TtsVoicePreset): void => {
              Text(v.label)
                .fontSize(11.5)
                .fontColor(this.draftVoiceId === v.id ? ACCENT_INK : INK2)
                .padding({ left: 8, right: 8, top: 5, bottom: 5 })
                .margin({ right: 6, bottom: 6 })
                .borderRadius(999)
                .backgroundColor(this.draftVoiceId === v.id ? this.accentColorStore : SURFACE2)
                .onClick((): void => { this.draftVoiceId = v.id; })
            }, (v: TtsVoicePreset): string => `v-${v.id}-${this.draftVoiceId === v.id}`)
          }
        }.width('100%').alignItems(HorizontalAlign.Start)

        Column({ space: 4 }) {
          Text(this.draftProvider === 'minimax' ? '情绪词（可选：happy/neutral 等）' : '风格提示词（可选，适用于 gpt-4o-mini-tts）')
            .fontSize(12).fontColor(INK3)
          TextInput({ text: this.draftInstructions, placeholder: '例如：自然亲切、放慢语速' })
            .backgroundColor(SURFACE2).borderRadius(10).padding(12).fontColor(INK)
            .onChange((v: string): void => { this.draftInstructions = v; })
        }.width('100%').alignItems(HorizontalAlign.Start)

        Row({ space: 10 }) {
          BtnFill({
            label: '保存并启用',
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
        .margin({ top: 6 })

        Column().height(24)
      }
      .width('100%')
      .padding({ left: 16, right: 16, top: 14, bottom: 20 })
    }
    .width('100%')
    .backgroundColor(BG)
  }

  build(): void {
    Column() {
      ForEach([this.themeEpoch], (_e: number): void => {
        CenteredTitleBar({ title: '语音与朗读' })
        if (!this.loaded) {
          Text('加载中…')
            .fontSize(TEXT_STYLES.body.size)
            .fontColor(INK3)
            .padding({ top: 40 })
        } else {
          Scroll() {
            Column() {
              PlainSection({ label: '语音通话模式' })
              CardGroup({ radius: 18, stroke: true, content: (): void => { this.EngineModeCard(); } })
                .margin({ left: GUTTER, right: GUTTER })

              PlainSection({ label: 'CHATGPT 极速语音' })
              CardGroup({ radius: 18, stroke: true, content: (): void => { this.CodexRealtimeCard(); } })
                .margin({ left: GUTTER, right: GUTTER })
              FooterNote({ text: '直连 ChatGPT 订阅实时语音通道（Codex Realtime v3），遇工具调用自动委派给 Amber 主脑执行。' })

              PlainSection({ label: '统一流式朗读引擎' })
              CardGroup({ radius: 18, stroke: true, content: (): void => { this.TtsProfilesCard(); } })
                .margin({ left: GUTTER, right: GUTTER })

              PlainSection({ label: '通话交互' })
              CardGroup({ radius: 18, stroke: true, content: (): void => { this.CallInteractionCard(); } })
                .margin({ left: GUTTER, right: GUTTER })

              Column().height(40)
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
    .bindSheet(this.editorOpen, this.ProfileEditorSheet(), {
      height: SheetSize.LARGE,
      dragBar: true,
      showClose: false,
      backgroundColor: BG,
      onDisappear: (): void => { this.editorOpen = false; },
    })
  }
}

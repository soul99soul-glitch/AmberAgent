// HarmonyGeminiTranscribeRecognizer.ets — Gemini Transcribe Live 1 鸿蒙原生音频采集与识别适配器
// 严格遵循 API 12 基线：
// - 复用 @kit.AudioKit AudioCapturer（16kHz / Mono / S16LE / SOURCE_TYPE_VOICE_COMMUNICATION），不创建 AudioRenderer；
// - 保留 canIUse('SystemCapability.Multimedia.Audio.Capturer') 守卫与动态麦克风权限申请；
// - 桥接纯 ArkTS GeminiTranscribeSessionController 与 HarmonyCodexRealtimeWebSocketConnector，零 WebView 依赖。

import { audio } from '@kit.AudioKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import type {
  GeminiLiveCredentials,
  GeminiTranscribeSessionCallbacks,
  GeminiTranscribeSessionDeps,
  GeminiTranscribeSessionStartOptions,
} from '@amber/chat-domain';
import {
  GeminiTranscribeSessionController,
  GEMINI_TRANSCRIBE_MISSING_KEY_NOTICE,
  redactGeminiApiKey,
} from '@amber/chat-domain';
import { ensureMicrophonePermission } from './HarmonySpeechRecognizer.ets';
import { HarmonyCodexRealtimeWebSocketConnector } from './HarmonyCodexRealtimeAdapters.ets';
import { resolveConfiguredGeminiLiveCredentials } from './VoiceSettingsStore.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.GeminiTranscribe';

export interface HarmonyGeminiTranscribeStartOptions {
  preferredProviderId: string;
  customVocabulary: string[];
  pushToTalk: boolean;
  initiallyPaused: boolean;
}

export interface HarmonyGeminiTranscribeCallbacks {
  onPartialResult: (text: string) => void;
  onFinalResult: (text: string) => void;
  onAutoBargeIn: () => void;
  onHeadwornOutputChanged: (headworn: boolean) => void;
  onFallbackToSystem: (reason: string) => void;
}

export class HarmonyGeminiTranscribeRecognizer {
  private readonly wsConnector: HarmonyCodexRealtimeWebSocketConnector = new HarmonyCodexRealtimeWebSocketConnector();
  private readonly base64: util.Base64Helper = new util.Base64Helper();
  private controller: GeminiTranscribeSessionController | null = null;
  private capturer: audio.AudioCapturer | null = null;
  private capturerStarting: Promise<void> | null = null;
  private unsubscribeOutputRoute: (() => void) | null = null;
  private running: boolean = false;
  private epoch: number = 0;
  private stopping: Promise<void> = Promise.resolve();

  async start(
    options: HarmonyGeminiTranscribeStartOptions,
    callbacks: HarmonyGeminiTranscribeCallbacks,
  ): Promise<boolean> {
    const stopping: Promise<void> = this.teardown();
    const myEpoch: number = this.epoch;
    await stopping;
    if (this.epoch !== myEpoch) return false;

    const creds: GeminiLiveCredentials | null = await resolveConfiguredGeminiLiveCredentials(
      options.preferredProviderId,
    );
    if (this.epoch !== myEpoch) return false;
    if (creds === null || creds.apiKey.trim().length === 0) {
      callbacks.onFallbackToSystem(GEMINI_TRANSCRIBE_MISSING_KEY_NOTICE);
      return false;
    }

    if (!canIUse('SystemCapability.Multimedia.Audio.Capturer')) {
      callbacks.onFallbackToSystem('当前设备暂不支持实时语音采集，已切回系统识别');
      return false;
    }

    const granted: boolean = await ensureMicrophonePermission();
    if (this.epoch !== myEpoch) return false;
    if (!granted) {
      throw new Error('未授予麦克风权限，请在系统设置中允许 Amber 使用麦克风后重试。');
    }

    const sessionDeps: GeminiTranscribeSessionDeps = {
      webSocketConnector: this.wsConnector,
      encodeBase64: (bytes: Uint8Array): string => this.base64.encodeToStringSync(bytes),
    };
    const sessionCallbacks: GeminiTranscribeSessionCallbacks = {
      onPartialTranscript: (text: string): void => {
        if (this.epoch !== myEpoch || !this.running) return;
        callbacks.onPartialResult(text);
      },
      onFinalTranscript: (text: string): void => {
        if (this.epoch !== myEpoch || !this.running) return;
        callbacks.onFinalResult(text);
      },
      onAutoBargeIn: (): void => {
        if (this.epoch !== myEpoch || !this.running) return;
        callbacks.onAutoBargeIn();
      },
      onFallbackToSystem: (reason: string): void => {
        if (this.epoch !== myEpoch) return;
        this.teardown().catch((): void => {});
        callbacks.onFallbackToSystem(reason);
      },
      onSessionRolledOver: (usedHandle: boolean): void => {
        if (this.epoch !== myEpoch) return;
        hilog.info(DOMAIN, TAG, 'Gemini Transcribe Live rolled over (usedHandle=%{public}s)', String(usedHandle));
      },
    };
    const ctrl: GeminiTranscribeSessionController = new GeminiTranscribeSessionController(
      sessionDeps,
      sessionCallbacks,
    );
    this.controller = ctrl;

    const capturerOptions: audio.AudioCapturerOptions = {
      streamInfo: {
        samplingRate: audio.AudioSamplingRate.SAMPLE_RATE_16000,
        channels: audio.AudioChannel.CHANNEL_1,
        sampleFormat: audio.AudioSampleFormat.SAMPLE_FORMAT_S16LE,
        encodingType: audio.AudioEncodingType.ENCODING_TYPE_RAW,
      },
      capturerInfo: {
        source: audio.SourceType.SOURCE_TYPE_VOICE_COMMUNICATION,
        capturerFlags: 0,
      },
    };

    try {
      const createdCapturer: audio.AudioCapturer = await audio.createAudioCapturer(capturerOptions);
      if (this.epoch !== myEpoch) {
        await createdCapturer.release().catch((): void => {});
        return false;
      }
      this.capturer = createdCapturer;
      createdCapturer.on('readData', (buffer: ArrayBuffer): void => {
        if (this.epoch !== myEpoch || !this.running || buffer.byteLength === 0) return;
        // Copy buffer because AudioCapturer reuses the underlying ArrayBuffer across readData ticks.
        const copy: Uint8Array = new Uint8Array(buffer.slice(0));
        this.controller?.pushAudioPcm(copy);
      });
      this.capturerStarting = createdCapturer.start();
      await this.capturerStarting;
      if (this.epoch !== myEpoch) return false;
      this.capturerStarting = null;

      const startOpts: GeminiTranscribeSessionStartOptions = {
        credentials: creds,
        customVocabulary: options.customVocabulary,
        pushToTalk: options.pushToTalk,
        initiallyPaused: options.initiallyPaused,
      };
      this.running = true;
      ctrl.start(startOpts);
      if (!this.isRunning()) return false;
      this.watchHeadwornOutput(myEpoch, callbacks.onHeadwornOutputChanged);
      return true;
    } catch (err) {
      if (this.epoch !== myEpoch) return false;
      const rawMsg: string = err instanceof Error ? err.message : String(err);
      hilog.warn(DOMAIN, TAG, 'AudioCapturer start failed: %{public}s', redactGeminiApiKey(rawMsg, creds.apiKey));
      await this.teardown();
      callbacks.onFallbackToSystem('语音采集初始化失败，已临时切回系统识别');
      return false;
    }
  }

  isRunning(): boolean {
    return this.running && this.controller !== null && this.controller.isActive();
  }

  pauseListening(): void {
    this.controller?.pauseListening();
  }

  resumeListening(): boolean {
    return this.controller?.resumeListening() ?? false;
  }

  commitNow(): void {
    this.controller?.commitNow();
  }

  setPushToTalkMode(enabled: boolean): void {
    this.controller?.setPushToTalkMode(enabled);
  }

  setAgentSpeaking(speaking: boolean, allowAutoBargeIn: boolean): void {
    this.controller?.setAgentSpeaking(speaking, allowAutoBargeIn);
  }

  private watchHeadwornOutput(epoch: number, onChanged: (headworn: boolean) => void): void {
    if (!canIUse('SystemCapability.Multimedia.Audio.Device')) return;
    try {
      const routing: audio.AudioRoutingManager = audio.getAudioManager().getRoutingManager();
      // Also used by UnifiedStreamingTtsEngine for AVPlayer output.
      const rendererInfo: audio.AudioRendererInfo = {
        usage: audio.StreamUsage.STREAM_USAGE_VOICE_ASSISTANT,
        rendererFlags: 0,
      };
      const update = (devices: audio.AudioDeviceDescriptors): void => {
        if (this.epoch !== epoch) return;
        const type: audio.DeviceType | undefined = devices[0]?.deviceType;
        // A2DP can also be a loudspeaker. It provides no device category at this API level.
        onChanged(type === audio.DeviceType.WIRED_HEADSET || type === audio.DeviceType.WIRED_HEADPHONES
          || type === audio.DeviceType.USB_HEADSET || type === audio.DeviceType.BLUETOOTH_SCO);
      };
      routing.on('preferOutputDeviceChangeForRendererInfo', rendererInfo, update);
      this.unsubscribeOutputRoute = (): void => { routing.off('preferOutputDeviceChangeForRendererInfo', update); };
      update(routing.getPreferredOutputDeviceForRendererInfoSync(rendererInfo));
    } catch (_e) {
      // Keep the speaker-safe gate if the output route is unavailable.
    }
  }

  async teardown(): Promise<void> {
    this.epoch++;
    this.running = false;
    try { this.unsubscribeOutputRoute?.(); } catch (_e) { /* route already gone */ }
    this.unsubscribeOutputRoute = null;
    const ctrl: GeminiTranscribeSessionController | null = this.controller;
    this.controller = null;
    if (ctrl !== null) {
      ctrl.teardown();
    }
    const cap: audio.AudioCapturer | null = this.capturer;
    const starting: Promise<void> | null = this.capturerStarting;
    this.capturer = null;
    this.capturerStarting = null;
    this.stopping = this.stopping.then(async (): Promise<void> => {
      if (cap !== null) {
        try { cap.off('readData'); } catch (_e) { /* ignore */ }
        if (starting !== null) await starting.catch((): void => {});
        try { await cap.stop(); } catch (_e) { /* ignore */ }
        try { await cap.release(); } catch (_e) { /* ignore */ }
      }
    });
    await this.stopping;
  }

  dispose(): void {
    this.teardown().catch((): void => {});
  }
}

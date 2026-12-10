// HarmonyPcmAudioEngine.ets — 原生 @kit.AudioKit 全双工 PCM 采播引擎（16kHz 采集 + 24kHz 播放）
// 专为 Gemini Live 实时语音设计：
// - AudioCapturer（16kHz / Mono / S16LE / SOURCE_TYPE_VOICE_COMMUNICATION，开启系统硬件回声消除 AEC）
// - AudioRenderer（24kHz / Mono / S16LE / STREAM_USAGE_VOICE_COMMUNICATION，支持低延迟流式喂入与打断即刻清空 flush）
// - 严格 API 12 基线 + canIUse 守卫 + 零 WebView 依赖。

import { audio } from '@kit.AudioKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { GeminiLiveError } from '@amber/chat-domain';
import { ensureMicrophonePermission } from './HarmonySpeechRecognizer.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.PcmAudio';
const MAX_QUEUED_PLAYBACK_BYTES: number = 24000 * 2 * 12; // 12 seconds cap to guard unbounded memory

export interface PcmAudioEngineCallbacks {
  onCapturedPcmBase64: (base64: string) => void;
  onPlaybackDrained?: () => void;
  onError?: (message: string) => void;
}

export class HarmonyPcmAudioEngine {
  private capturer: audio.AudioCapturer | null = null;
  private renderer: audio.AudioRenderer | null = null;
  private callbacks: PcmAudioEngineCallbacks | null = null;
  private readonly base64: util.Base64Helper = new util.Base64Helper();

  private playbackQueue: Uint8Array[] = [];
  private playbackOffset: number = 0;
  private queuedBytes: number = 0;
  private playbackActive: boolean = false;
  private muted: boolean = false;
  private running: boolean = false;
  private epoch: number = 0;
  private flushPending: Promise<void> | null = null;
  private stopping: Promise<void> = Promise.resolve();

  async start(callbacks: PcmAudioEngineCallbacks, initialMuted: boolean = false): Promise<void> {
    const stopping: Promise<void> = this.stop();
    const myEpoch: number = this.epoch;
    await stopping;
    if (this.epoch !== myEpoch) return;
    this.callbacks = callbacks;
    this.muted = initialMuted;

    if (!canIUse('SystemCapability.Multimedia.Audio.Capturer')
      || !canIUse('SystemCapability.Multimedia.Audio.Renderer')) {
      throw new GeminiLiveError('audio_failure', '当前设备不支持实时语音音频采播能力。');
    }

    const granted: boolean = await ensureMicrophonePermission();
    if (this.epoch !== myEpoch) return;
    if (!granted) {
      throw new GeminiLiveError('audio_failure', '未授予麦克风权限，无法启动 Gemini Live 语音通话。');
    }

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

    const rendererOptions: audio.AudioRendererOptions = {
      streamInfo: {
        samplingRate: audio.AudioSamplingRate.SAMPLE_RATE_24000,
        channels: audio.AudioChannel.CHANNEL_1,
        sampleFormat: audio.AudioSampleFormat.SAMPLE_FORMAT_S16LE,
        encodingType: audio.AudioEncodingType.ENCODING_TYPE_RAW,
      },
      rendererInfo: {
        usage: audio.StreamUsage.STREAM_USAGE_VOICE_COMMUNICATION,
        rendererFlags: 0,
      },
    };

    try {
      const createdRenderer: audio.AudioRenderer = await audio.createAudioRenderer(rendererOptions);
      if (this.epoch !== myEpoch) {
        await createdRenderer.release().catch((): void => {});
        return;
      }
      createdRenderer.on('writeData', (buffer: ArrayBuffer): audio.AudioDataCallbackResult => {
        if (this.epoch !== myEpoch || this.flushPending !== null) {
          return audio.AudioDataCallbackResult.INVALID;
        }
        return this.fillPlaybackBuffer(buffer);
      });
      this.renderer = createdRenderer;
      await createdRenderer.start();
      if (this.epoch !== myEpoch) return;

      const createdCapturer: audio.AudioCapturer = await audio.createAudioCapturer(capturerOptions);
      if (this.epoch !== myEpoch) {
        await createdCapturer.release().catch((): void => {});
        return;
      }
      createdCapturer.on('readData', (buffer: ArrayBuffer): void => {
        if (this.epoch !== myEpoch || !this.running || this.muted || buffer.byteLength === 0) return;
        try {
          const encoded: string = this.base64.encodeToStringSync(new Uint8Array(buffer));
          if (encoded.length > 0) {
            this.callbacks?.onCapturedPcmBase64(encoded);
          }
        } catch (err) {
          const msg: string = err instanceof Error ? err.message : String(err);
          hilog.warn(DOMAIN, TAG, 'PCM capture encode failed: %{public}s', msg);
        }
      });
      this.capturer = createdCapturer;
      this.running = true;
      await createdCapturer.start();
    } catch (err) {
      if (this.epoch !== myEpoch) return;
      await this.stop();
      const msg: string = err instanceof Error ? err.message : String(err);
      throw new GeminiLiveError('audio_failure', `实时语音音频通道初始化失败：${msg}`);
    }
  }

  setMuted(muted: boolean): void {
    this.muted = muted;
  }

  enqueuePcmBase64(pcm24kBase64: string): void {
    if (!this.running || pcm24kBase64.length === 0) return;
    try {
      const bytes: Uint8Array = this.base64.decodeSync(pcm24kBase64);
      if (bytes.byteLength === 0) return;
      this.enqueuePcmBytes(bytes);
    } catch (err) {
      const msg: string = err instanceof Error ? err.message : String(err);
      hilog.warn(DOMAIN, TAG, 'PCM decode failed: %{public}s', msg);
    }
  }

  enqueuePcmBytes(bytes: Uint8Array): void {
    if (!this.running || bytes.byteLength === 0) return;
    // Trim oldest chunks if backlog exceeds cap to preserve real-time low latency
    while (this.queuedBytes + bytes.byteLength > MAX_QUEUED_PLAYBACK_BYTES && this.playbackQueue.length > 0) {
      const dropped: Uint8Array = this.playbackQueue.shift()!;
      this.queuedBytes = Math.max(0, this.queuedBytes - (dropped.byteLength - this.playbackOffset));
      this.playbackOffset = 0;
    }
    this.playbackQueue.push(bytes);
    this.queuedBytes += bytes.byteLength;
    this.playbackActive = true;
  }

  clearPlaybackQueue(): void {
    this.playbackQueue = [];
    this.playbackOffset = 0;
    this.queuedBytes = 0;
    this.playbackActive = false;
    if (this.renderer !== null && this.flushPending === null) {
      const pending: Promise<void> = this.renderer.flush().catch((): void => {});
      this.flushPending = pending;
      pending.then((): void => {
        if (this.flushPending === pending) this.flushPending = null;
      });
    }
  }

  hasPendingPlayback(): boolean {
    return this.queuedBytes > 0 || this.playbackActive;
  }

  // Synthesize a gentle 110ms 24kHz S16LE sine chime directly into the PCM queue
  playSoftTone(kind: 'reconnecting' | 'reconnected'): void {
    if (!this.running) return;
    const sampleRate: number = 24000;
    const freqHz: number = kind === 'reconnected' ? 660 : 440;
    const durationSamples: number = Math.floor(sampleRate * 0.11);
    const out: Uint8Array = new Uint8Array(durationSamples * 2);
    const view: DataView = new DataView(out.buffer);
    for (let i: number = 0; i < durationSamples; i++) {
      const env: number = Math.sin((Math.PI * i) / durationSamples);
      const sample: number = Math.sin((2 * Math.PI * freqHz * i) / sampleRate) * env * 0.14;
      const int16: number = Math.max(-32767, Math.min(32767, Math.round(sample * 32767)));
      view.setInt16(i * 2, int16, true);
    }
    this.enqueuePcmBytes(out);
  }

  private fillPlaybackBuffer(buffer: ArrayBuffer): audio.AudioDataCallbackResult {
    const dest: Uint8Array = new Uint8Array(buffer);
    let written: number = 0;
    const targetLen: number = dest.byteLength;

    while (written < targetLen && this.playbackQueue.length > 0) {
      const head: Uint8Array = this.playbackQueue[0];
      const available: number = head.byteLength - this.playbackOffset;
      const toCopy: number = Math.min(available, targetLen - written);
      dest.set(head.subarray(this.playbackOffset, this.playbackOffset + toCopy), written);
      written += toCopy;
      this.playbackOffset += toCopy;
      this.queuedBytes = Math.max(0, this.queuedBytes - toCopy);
      if (this.playbackOffset >= head.byteLength) {
        this.playbackQueue.shift();
        this.playbackOffset = 0;
      }
    }

    if (written < targetLen) {
      dest.fill(0, written, targetLen);
      if (this.playbackActive && this.queuedBytes === 0 && written === 0) {
        this.playbackActive = false;
        this.callbacks?.onPlaybackDrained?.();
      }
    }
    return audio.AudioDataCallbackResult.VALID;
  }

  async stop(): Promise<void> {
    this.epoch++;
    this.running = false;
    this.callbacks = null;
    this.playbackQueue = [];
    this.playbackOffset = 0;
    this.queuedBytes = 0;
    this.playbackActive = false;

    const cap: audio.AudioCapturer | null = this.capturer;
    const ren: audio.AudioRenderer | null = this.renderer;
    const flush: Promise<void> | null = this.flushPending;
    this.capturer = null;
    this.renderer = null;
    this.flushPending = null;
    this.stopping = this.stopping.then(async (): Promise<void> => {
      if (cap !== null) {
        try { cap.off('readData'); } catch (_e) { /* ignore */ }
        try { await cap.stop(); } catch (_e) { /* ignore */ }
        try { await cap.release(); } catch (_e) { /* ignore */ }
      }
      if (ren !== null) {
        try { ren.off('writeData'); } catch (_e) { /* ignore */ }
        if (flush !== null) await flush;
        try { await ren.stop(); } catch (_e) { /* ignore */ }
        try { await ren.release(); } catch (_e) { /* ignore */ }
      }
    });
    await this.stopping;
  }
}

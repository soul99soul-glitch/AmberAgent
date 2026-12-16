// UnifiedStreamingTtsEngine.ets — Phase 1 统一流式 TTS 引擎
// - 系统语音：@kit.CoreSpeechKit (textToSpeech) + canIUse 守卫
// - 云端语音：@kit.NetworkKit (http) 调 OpenAI 兼容 / MiniMax T2A v2 / CosyVoice + @kit.MediaKit (AVPlayer) 队列播放
// - prefetch = 2 预合成，云端异常自动无感降级系统语音（不中断播报）。

import { textToSpeech } from '@kit.CoreSpeechKit';
import { http } from '@kit.NetworkKit';
import { media } from '@kit.MediaKit';
import { audio } from '@kit.AudioKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import type { Context } from '@kit.AbilityKit';
import type { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import type { TtsEngineProfile, CloudTtsHttpRequestSpec } from '@amber/chat-domain';
import {
  StreamingSentenceChunker, normalizeForSpeech, clampSpeechSpeed,
  buildCloudTtsRequest, decodeMiniMaxT2AResponse, extractDashScopeAudioUrl,
  extractCloudTtsErrorMessage,
} from '@amber/chat-domain';
import {
  resolveActiveVoiceTtsCredentials, resolveTtsCredentials, type ResolvedTtsCredentials,
} from './VoiceSettingsStore.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.VoiceTTS';
const PREFETCH_CONCURRENCY: number = 2;

export interface TtsPlaybackCallbacks {
  onStart?: () => void;
  onFallbackToSystem?: (reason: string) => void;
  onComplete?: () => void;
  onError?: (message: string) => void;
}

interface QueuedTtsChunk {
  text: string;
  sessionGen: number;
  prefetchPromise: Promise<Uint8Array | null> | null;
  prefetched: boolean;
}

const utf8Decode = (buf: ArrayBuffer): string => {
  try {
    return util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
  } catch (_e) {
    return '';
  }
};

const fetchCloudAudioBytes = async (
  text: string,
  resolved: ResolvedTtsCredentials,
): Promise<Uint8Array> => {
  const spec: CloudTtsHttpRequestSpec = buildCloudTtsRequest(
    text, resolved.profile, resolved.apiKey, resolved.baseUrl);
  const client: http.HttpRequest = http.createHttp();
  try {
    const resp: http.HttpResponse = await client.request(spec.url, {
      method: http.RequestMethod.POST,
      header: spec.headers,
      extraData: spec.bodyJson,
      expectDataType: spec.responseMode === 'binary'
        ? http.HttpDataType.ARRAY_BUFFER : http.HttpDataType.STRING,
      connectTimeout: 15000,
      readTimeout: 20000,
    });
    const code: number = resp.responseCode;
    if (code < 200 || code >= 300) {
      const errText: string = resp.result instanceof ArrayBuffer
        ? utf8Decode(resp.result) : String(resp.result ?? '');
      const detail: string = extractCloudTtsErrorMessage(errText, resolved.apiKey);
      throw new Error(detail.length > 0 ? `HTTP ${code}：${detail}` : `语音合成失败（HTTP ${code}）`);
    }

    if (spec.responseMode === 'binary') {
      if (!(resp.result instanceof ArrayBuffer) || resp.result.byteLength === 0) {
        throw new Error('语音合成返回了空音频');
      }
      return new Uint8Array(resp.result);
    }

    const bodyText: string = typeof resp.result === 'string'
      ? resp.result : (resp.result instanceof ArrayBuffer ? utf8Decode(resp.result) : '');

    if (spec.responseMode === 'minimax_hex') {
      return decodeMiniMaxT2AResponse(bodyText, resolved.apiKey);
    }

    // DashScope returns a signed audio URL
    const audioUrl: string = extractDashScopeAudioUrl(bodyText, resolved.apiKey);
    const dlClient: http.HttpRequest = http.createHttp();
    try {
      const dlResp: http.HttpResponse = await dlClient.request(audioUrl, {
        method: http.RequestMethod.GET,
        expectDataType: http.HttpDataType.ARRAY_BUFFER,
        connectTimeout: 15000,
        readTimeout: 20000,
      });
      if (dlResp.responseCode < 200 || dlResp.responseCode >= 300) {
        throw new Error(`音频下载失败（HTTP ${dlResp.responseCode}）`);
      }
      if (!(dlResp.result instanceof ArrayBuffer) || dlResp.result.byteLength === 0) {
        throw new Error('CosyVoice 返回了空音频');
      }
      return new Uint8Array(dlResp.result);
    } finally {
      dlClient.destroy();
    }
  } finally {
    client.destroy();
  }
};

const tempAudioPath = (seq: number): string => {
  const ctx: Context | undefined = AppStorage.get<Context>('abilityContext');
  const baseDir: string = ctx !== undefined ? ctx.cacheDir : '/data/storage/el2/base/cache';
  const dir: string = `${baseDir}/amber_tts`;
  try {
    fileIo.mkdirSync(dir);
  } catch (_e) {
    // Already exists
  }
  return `${dir}/chunk_${Date.now()}_${seq}.mp3`;
};

const writeBytesToTempFile = (bytes: Uint8Array, seq: number): string => {
  const path: string = tempAudioPath(seq);
  const file: fileIo.File = fileIo.openSync(
    path, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
  try {
    fileIo.writeSync(file.fd, bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength));
  } finally {
    fileIo.closeSync(file);
  }
  return path;
};

const safeUnlink = (path: string): void => {
  try {
    fileIo.unlinkSync(path);
  } catch (_e) {
    // Best-effort cleanup
  }
};

export class UnifiedStreamingTtsEngine {
  private systemEngine: textToSpeech.TextToSpeechEngine | null = null;
  private activeSystemRequestId: string = '';
  private systemDoneResolve: (() => void) | null = null;
  private systemDoneReject: ((e: Error) => void) | null = null;

  private avPlayer: media.AVPlayer | null = null;
  private avDoneResolve: (() => void) | null = null;
  private avDoneReject: ((e: Error) => void) | null = null;
  private currentAudioFile: fileIo.File | null = null;
  private currentAudioPath: string = '';

  private chunker: StreamingSentenceChunker = new StreamingSentenceChunker();
  private queue: QueuedTtsChunk[] = [];
  private activeCredentials: ResolvedTtsCredentials | null = null;
  private callbacks: TtsPlaybackCallbacks = {};
  private sessionGen: number = 0;
  private requestGen: number = 0;
  private streamClosed: boolean = true;
  private draining: boolean = false;
  private notifiedStart: boolean = false;
  private notifiedFallback: boolean = false;
  private tempSeq: number = 0;
  private speakingMessageId: string = '';
  private stateListeners: Array<() => void> = [];

  subscribe(listener: () => void): () => void {
    this.stateListeners.push(listener);
    return (): void => {
      const idx: number = this.stateListeners.indexOf(listener);
      if (idx >= 0) this.stateListeners.splice(idx, 1);
    };
  }

  private emitState(): void {
    for (let i: number = 0; i < this.stateListeners.length; i++) {
      this.stateListeners[i]();
    }
  }

  isSpeaking(): boolean {
    return this.draining || this.queue.length > 0 || !this.streamClosed;
  }

  isPlayingSpeech(): boolean {
    return this.draining && this.notifiedStart;
  }

  activeMessageId(): string {
    return this.isSpeaking() ? this.speakingMessageId : '';
  }

  async speakMessage(messageId: string, rawText: string, callbacks?: TtsPlaybackCallbacks): Promise<void> {
    if (this.speakingMessageId === messageId && this.isSpeaking()) {
      this.stop();
      return;
    }
    const normalized: string = normalizeForSpeech(rawText);
    if (normalized.length === 0) {
      callbacks?.onError?.('没有可朗读的文本内容');
      return;
    }
    const request: number = ++this.requestGen;
    const resolved: ResolvedTtsCredentials = await resolveActiveVoiceTtsCredentials();
    if (request !== this.requestGen) return;
    this.startSession(resolved, messageId, callbacks ?? {});
    this.pushStreamDelta(rawText);
    this.finishStream();
  }

  async speakSample(
    profile: TtsEngineProfile,
    sampleText: string,
    overrideApiKey: string = '',
    callbacks?: TtsPlaybackCallbacks,
    isCurrent?: () => boolean,
  ): Promise<void> {
    const request: number = ++this.requestGen;
    const resolved: ResolvedTtsCredentials = await resolveTtsCredentials(profile, overrideApiKey);
    if (request !== this.requestGen || (isCurrent !== undefined && !isCurrent())) return;
    this.startSession(resolved, '__sample__', callbacks ?? {});
    this.pushStreamDelta(sampleText);
    this.finishStream();
  }

  async beginStream(callbacks?: TtsPlaybackCallbacks, isCurrent?: () => boolean): Promise<void> {
    const request: number = ++this.requestGen;
    const resolved: ResolvedTtsCredentials = await resolveActiveVoiceTtsCredentials();
    if (request !== this.requestGen || (isCurrent !== undefined && !isCurrent())) return;
    this.startSession(resolved, '__voice_call__', callbacks ?? {});
  }

  private startSession(
    resolved: ResolvedTtsCredentials,
    messageId: string,
    callbacks: TtsPlaybackCallbacks,
  ): void {
    this.stop();
    this.sessionGen++;
    this.activeCredentials = resolved;
    this.speakingMessageId = messageId;
    this.callbacks = callbacks;
    this.chunker.reset();
    this.queue = [];
    this.streamClosed = false;
    this.notifiedStart = false;
    this.notifiedFallback = false;
    this.emitState();
  }

  pushStreamDelta(delta: string): void {
    if (this.streamClosed || delta.length === 0) return;
    const ready: string[] = this.chunker.append(delta);
    this.enqueueChunks(ready);
  }

  finishStream(): void {
    if (this.streamClosed) return;
    const tail: string[] = this.chunker.finish();
    this.streamClosed = true;
    this.enqueueChunks(tail);
    if (!this.draining && this.queue.length === 0) {
      this.speakingMessageId = '';
      this.emitState();
      this.callbacks.onComplete?.();
    }
  }

  stop(): void {
    this.requestGen++;
    this.sessionGen++;
    this.streamClosed = true;
    this.queue = [];
    this.chunker.reset();
    this.speakingMessageId = '';

    this.activeSystemRequestId = '';
    if (this.systemEngine !== null) {
      try { this.systemEngine.stop(); } catch (_e) { /* already stopped */ }
    }
    if (this.systemDoneResolve !== null) {
      const res = this.systemDoneResolve;
      this.systemDoneResolve = null;
      this.systemDoneReject = null;
      res();
    }

    if (this.avPlayer !== null) {
      const player: media.AVPlayer = this.avPlayer;
      if (player.state === 'playing' || player.state === 'paused' || player.state === 'prepared') {
        player.stop().catch((): void => {});
      }
      player.reset().catch((): void => {});
    }
    if (this.avDoneResolve !== null) {
      const res = this.avDoneResolve;
      this.avDoneResolve = null;
      this.avDoneReject = null;
      res();
    }
    this.cleanupTempAudio();
    this.draining = false;
    this.emitState();
  }

  dispose(): void {
    this.stop();
    if (this.systemEngine !== null) {
      try { this.systemEngine.shutdown(); } catch (_e) { /* ignore */ }
      this.systemEngine = null;
    }
    if (this.avPlayer !== null) {
      this.avPlayer.release().catch((): void => {});
      this.avPlayer = null;
    }
  }

  private enqueueChunks(texts: string[]): void {
    if (texts.length === 0) return;
    const gen: number = this.sessionGen;
    for (let i: number = 0; i < texts.length; i++) {
      const t: string = texts[i].trim();
      if (t.length === 0) continue;
      this.queue.push({
        text: t,
        sessionGen: gen,
        prefetchPromise: null,
        prefetched: false,
      });
    }
    this.kickPrefetch(gen);
    if (!this.draining) {
      this.drainLoop(gen).catch((err: Error): void => {
        hilog.warn(DOMAIN, TAG, 'TTS drain error: %{public}s', err.message);
      });
    }
  }

  private kickPrefetch(gen: number): void {
    const resolved: ResolvedTtsCredentials | null = this.activeCredentials;
    if (resolved === null || resolved.profile.provider === 'system') return;
    let started: number = 0;
    for (let i: number = 0; i < this.queue.length && started < PREFETCH_CONCURRENCY; i++) {
      const item: QueuedTtsChunk = this.queue[i];
      if (item.sessionGen !== gen) continue;
      if (!item.prefetched) {
        item.prefetched = true;
        item.prefetchPromise = fetchCloudAudioBytes(item.text, resolved)
          .catch((err: Error): null => {
            if (this.sessionGen === gen && !this.notifiedFallback) {
              this.notifiedFallback = true;
              this.callbacks.onFallbackToSystem?.(err.message);
            }
            return null;
          });
      }
      started++;
    }
  }

  private notifyPlaybackStarted(): void {
    if (this.notifiedStart) return;
    this.notifiedStart = true;
    this.callbacks.onStart?.();
    this.emitState();
  }

  private async drainLoop(gen: number): Promise<void> {
    this.draining = true;
    this.emitState();
    try {
      while (this.sessionGen === gen && this.queue.length > 0) {
        this.kickPrefetch(gen);
        const item: QueuedTtsChunk = this.queue.shift()!;
        if (item.sessionGen !== gen) break;

        const resolved: ResolvedTtsCredentials | null = this.activeCredentials;
        if (resolved !== null && resolved.profile.provider !== 'system') {
          let bytes: Uint8Array | null = null;
          if (item.prefetchPromise !== null) {
            bytes = await item.prefetchPromise;
          } else {
            try {
              bytes = await fetchCloudAudioBytes(item.text, resolved);
            } catch (err) {
              const msg: string = err instanceof Error ? err.message : String(err);
              if (this.sessionGen === gen && !this.notifiedFallback) {
                this.notifiedFallback = true;
                this.callbacks.onFallbackToSystem?.(msg);
              }
              bytes = null;
            }
          }
          if (this.sessionGen !== gen) break;
          if (bytes !== null && bytes.byteLength > 0) {
            try {
              await this.playAudioBytes(bytes, gen);
              continue;
            } catch (err) {
              const msg: string = err instanceof Error ? err.message : String(err);
              if (this.sessionGen === gen && !this.notifiedFallback) {
                this.notifiedFallback = true;
                this.callbacks.onFallbackToSystem?.(`云端音频播放失败，已切换系统语音：${msg}`);
              }
            }
          }
        }

        if (this.sessionGen !== gen) break;
        const speed: number = resolved !== null ? clampSpeechSpeed(resolved.profile.speed) : 1.0;
        await this.speakWithSystemEngine(item.text, speed, gen);
      }
    } catch (err) {
      if (this.sessionGen === gen) {
        this.queue = [];
        this.chunker.reset();
        this.streamClosed = true;
        const msg: string = err instanceof Error ? err.message : String(err);
        this.callbacks.onError?.(msg);
      }
    } finally {
      if (this.sessionGen === gen) {
        this.draining = false;
        if (this.streamClosed && this.queue.length === 0) {
          this.speakingMessageId = '';
          this.emitState();
          this.callbacks.onComplete?.();
        } else {
          this.emitState();
        }
      }
    }
  }

  private async ensureSystemEngine(): Promise<textToSpeech.TextToSpeechEngine> {
    if (!canIUse('SystemCapability.AI.TextToSpeech')) {
      throw new Error('当前系统不支持语音合成');
    }
    if (this.systemEngine !== null) return this.systemEngine;
    const extraParam: Record<string, Object> = {
      'style': 'interaction-broadcast',
      'locate': 'CN',
      'name': 'amber_unified_tts',
    };
    const initParams: textToSpeech.CreateEngineParams = {
      language: 'zh-CN',
      person: 0,
      online: 1,
      extraParams: extraParam,
    };
    const engine: textToSpeech.TextToSpeechEngine = await textToSpeech.createEngine(initParams);
    const listener: textToSpeech.SpeakListener = {
      onStart: (requestId: string, _response: textToSpeech.StartResponse): void => {
        if (requestId === this.activeSystemRequestId && this.systemDoneResolve !== null) this.notifyPlaybackStarted();
      },
      onComplete: (requestId: string, _response: textToSpeech.CompleteResponse): void => {
        if (requestId === this.activeSystemRequestId && this.systemDoneResolve !== null) {
          const resolve = this.systemDoneResolve;
          this.systemDoneResolve = null;
          this.systemDoneReject = null;
          resolve();
        }
      },
      onStop: (requestId: string, _response: textToSpeech.StopResponse): void => {
        if (requestId === this.activeSystemRequestId && this.systemDoneResolve !== null) {
          const resolve = this.systemDoneResolve;
          this.systemDoneResolve = null;
          this.systemDoneReject = null;
          resolve();
        }
      },
      onData: (_requestId: string, _audio: ArrayBuffer, _response: textToSpeech.SynthesisResponse): void => {},
      onError: (requestId: string, errorCode: number, errorMessage: string): void => {
        if (requestId === this.activeSystemRequestId && this.systemDoneReject !== null) {
          const reject = this.systemDoneReject;
          this.systemDoneResolve = null;
          this.systemDoneReject = null;
          reject(new Error(`系统语音播报失败(${errorCode}): ${errorMessage}`));
        }
      },
    };
    engine.setListener(listener);
    this.systemEngine = engine;
    return engine;
  }

  private async speakWithSystemEngine(text: string, speed: number, gen: number): Promise<void> {
    if (this.sessionGen !== gen) return;
    const engine: textToSpeech.TextToSpeechEngine = await this.ensureSystemEngine();
    if (this.sessionGen !== gen) return;

    const reqId: string = `amber_tts_${Date.now()}_${++this.tempSeq}`;
    this.activeSystemRequestId = reqId;
    await new Promise<void>((resolve: () => void, reject: (e: Error) => void): void => {
      this.systemDoneResolve = resolve;
      this.systemDoneReject = reject;
      const speakExtra: Record<string, Object> = {
        'speed': clampSpeechSpeed(speed),
        'volume': 2,
        'pitch': 1,
        'languageContext': 'zh-CN',
        'audioType': 'pcm',
      };
      const params: textToSpeech.SpeakParams = {
        requestId: reqId,
        extraParams: speakExtra,
      };
      try {
        engine.speak(text, params);
      } catch (e) {
        this.systemDoneResolve = null;
        this.systemDoneReject = null;
        reject(e instanceof Error ? e : new Error(String(e)));
      }
    });
  }

  private async ensureAvPlayer(): Promise<media.AVPlayer> {
    if (this.avPlayer !== null) return this.avPlayer;
    const player: media.AVPlayer = await media.createAVPlayer();
    player.on('stateChange', (state: media.AVPlayerState): void => {
      if (state === 'initialized') {
        player.audioRendererInfo = {
          usage: audio.StreamUsage.STREAM_USAGE_VOICE_ASSISTANT,
          rendererFlags: 0,
        };
        player.prepare().catch((err: BusinessError): void => {
          this.failAvPlayback(new Error(err.message));
        });
      } else if (state === 'prepared') {
        player.play().catch((err: BusinessError): void => {
          this.failAvPlayback(new Error(err.message));
        });
      } else if (state === 'playing' && this.avDoneResolve !== null) {
        this.notifyPlaybackStarted();
      } else if (state === 'completed' || state === 'stopped') {
        this.finishAvPlayback();
      } else if (state === 'error') {
        this.failAvPlayback(new Error('AVPlayer 进入异常状态'));
      }
    });
    player.on('error', (err: BusinessError): void => {
      this.failAvPlayback(new Error(`AVPlayer 播放错误(${err.code}): ${err.message}`));
    });
    player.on('audioInterrupt', (info: audio.InterruptEvent): void => {
      if (info.forceType === audio.InterruptForceType.INTERRUPT_FORCE) {
        if (info.hintType === audio.InterruptHint.INTERRUPT_HINT_PAUSE
          || info.hintType === audio.InterruptHint.INTERRUPT_HINT_STOP) {
          this.stop();
        }
      }
    });
    this.avPlayer = player;
    return player;
  }

  private finishAvPlayback(): void {
    const res = this.avDoneResolve;
    this.avDoneResolve = null;
    this.avDoneReject = null;
    this.cleanupTempAudio();
    if (res !== null) res();
  }

  private failAvPlayback(err: Error): void {
    const rej = this.avDoneReject;
    this.avDoneResolve = null;
    this.avDoneReject = null;
    this.cleanupTempAudio();
    if (rej !== null) rej(err);
  }

  private cleanupTempAudio(): void {
    if (this.currentAudioFile !== null) {
      try { fileIo.closeSync(this.currentAudioFile); } catch (_e) { /* ignore */ }
      this.currentAudioFile = null;
    }
    if (this.currentAudioPath.length > 0) {
      safeUnlink(this.currentAudioPath);
      this.currentAudioPath = '';
    }
  }

  private async playAudioBytes(bytes: Uint8Array, gen: number): Promise<void> {
    if (this.sessionGen !== gen) return;
    const player: media.AVPlayer = await this.ensureAvPlayer();
    if (this.sessionGen !== gen) return;
    if (player.state !== 'idle') {
      await player.reset();
    }
    if (this.sessionGen !== gen) return;

    this.cleanupTempAudio();
    const path: string = writeBytesToTempFile(bytes, ++this.tempSeq);
    this.currentAudioPath = path;
    const file: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
    this.currentAudioFile = file;
    const stat: fileIo.Stat = fileIo.statSync(file.fd);

    await new Promise<void>((resolve: () => void, reject: (e: Error) => void): void => {
      this.avDoneResolve = resolve;
      this.avDoneReject = reject;
      try {
        player.fdSrc = {
          fd: file.fd,
          offset: 0,
          length: stat.size,
        };
      } catch (e) {
        this.failAvPlayback(e instanceof Error ? e : new Error(String(e)));
      }
    });
  }
}

export const sharedUnifiedTtsEngine: UnifiedStreamingTtsEngine = new UnifiedStreamingTtsEngine();

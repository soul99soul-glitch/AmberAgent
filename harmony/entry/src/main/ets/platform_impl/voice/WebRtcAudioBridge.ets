// WebRtcAudioBridge.ets — 方案 B 轻量 ArkWeb WebRTC 音频桥（1×1 隐藏宿主，零 C++ 膨胀，零 OAuth 暴露）
// 仅处理 createOffer / setRemoteAnswer / setMuted / ICE 状态上报；绝不触碰任何 Token 或信令地址。

import { webview } from '@kit.ArkWeb';
import { util } from '@kit.ArkTS';
import type { Context } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { CodexRealtimeError } from '@amber/chat-domain';
import { ensureMicrophonePermission } from './HarmonySpeechRecognizer.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.WebRtcBridge';
const BRIDGE_SECURE_ORIGIN: string = 'https://voice-bridge.amber.local/';

interface PendingRequest {
  id: number;
  resolve: (value: string) => void;
  reject: (err: Object) => void;
  timer: number;
}

interface BridgeProxy {
  onEvent: (rawJson: string) => void;
}

export class WebRtcAudioBridgeController {
  private readonly webController: webview.WebviewController = new webview.WebviewController();
  private ready: boolean = false;
  private readyWaiters: Array<() => void> = [];
  private nextReqId: number = 1;
  private pendingOffer: PendingRequest | null = null;
  private pendingAnswer: PendingRequest | null = null;
  private connectedWaiter: PendingRequest | null = null;
  private lastIceState: string = 'new';
  private lastConnState: string = 'new';
  private opened: boolean = false;
  private generation: number = 0;
  private desiredMuted: boolean = false;
  private onConnectionLostCallback: ((reason: string) => void) | null = null;

  getWebController(): webview.WebviewController {
    return this.webController;
  }

  setOnConnectionLost(handler: ((reason: string) => void) | null): void {
    this.onConnectionLostCallback = handler;
  }

  loadBridgeHtml(): void {
    const ctx: Context | undefined = AppStorage.get<Context>('abilityContext');
    if (ctx === undefined) return;
    ctx.resourceManager.getRawFileContent('voice/webrtc_bridge.html').then((bytes: Uint8Array): void => {
      const html: string = util.TextDecoder.create('utf-8').decodeToString(bytes);
      try {
        this.webController.loadData(html, 'text/html', 'UTF-8', BRIDGE_SECURE_ORIGIN);
      } catch (e) {
        const msg: string = e instanceof Error ? e.message : String(e);
        hilog.warn(DOMAIN, TAG, 'loadData failed: %{public}s', msg);
      }
    }).catch((err: Error): void => {
      hilog.warn(DOMAIN, TAG, 'read webrtc_bridge.html failed: %{public}s', err.message);
    });
  }

  handleProxyEvent(rawJson: string): void {
    let obj: Record<string, Object>;
    try {
      obj = JSON.parse(rawJson) as Record<string, Object>;
    } catch (_e) {
      return;
    }
    const evType: string = typeof obj['type'] === 'string' ? obj['type'] as string : '';

    if (evType === 'ready') {
      this.ready = true;
      const waiters: Array<() => void> = this.readyWaiters;
      this.readyWaiters = [];
      for (let i: number = 0; i < waiters.length; i++) waiters[i]();
      return;
    }

    if (evType === 'offer_ok') {
      const reqId: number = typeof obj['reqId'] === 'number' ? obj['reqId'] as number : -1;
      const sdp: string = typeof obj['sdp'] === 'string' ? obj['sdp'] as string : '';
      if (this.pendingOffer !== null && this.pendingOffer.id === reqId) {
        const pending: PendingRequest = this.pendingOffer;
        this.pendingOffer = null;
        clearTimeout(pending.timer);
        pending.resolve(sdp);
      }
      return;
    }

    if (evType === 'offer_error') {
      const reqId: number = typeof obj['reqId'] === 'number' ? obj['reqId'] as number : -1;
      const message: string = typeof obj['message'] === 'string' ? obj['message'] as string : 'Offer 生成失败';
      if (this.pendingOffer !== null && this.pendingOffer.id === reqId) {
        const pending: PendingRequest = this.pendingOffer;
        this.pendingOffer = null;
        clearTimeout(pending.timer);
        pending.reject(new CodexRealtimeError('webrtc_failure', message));
      }
      return;
    }

    if (evType === 'answer_ok') {
      const reqId: number = typeof obj['reqId'] === 'number' ? obj['reqId'] as number : -1;
      if (this.pendingAnswer !== null && this.pendingAnswer.id === reqId) {
        const pending: PendingRequest = this.pendingAnswer;
        this.pendingAnswer = null;
        clearTimeout(pending.timer);
        pending.resolve('ok');
      }
      return;
    }

    if (evType === 'answer_error') {
      const reqId: number = typeof obj['reqId'] === 'number' ? obj['reqId'] as number : -1;
      const message: string = typeof obj['message'] === 'string' ? obj['message'] as string : 'Answer 应用失败';
      if (this.pendingAnswer !== null && this.pendingAnswer.id === reqId) {
        const pending: PendingRequest = this.pendingAnswer;
        this.pendingAnswer = null;
        clearTimeout(pending.timer);
        pending.reject(new CodexRealtimeError('webrtc_failure', message));
      }
      return;
    }

    if (evType === 'state') {
      this.lastIceState = typeof obj['iceState'] === 'string' ? obj['iceState'] as string : this.lastIceState;
      this.lastConnState = typeof obj['connState'] === 'string' ? obj['connState'] as string : this.lastConnState;
      const connected: boolean = this.lastConnState === 'connected'
        || this.lastIceState === 'connected' || this.lastIceState === 'completed';
      const failed: boolean = this.lastConnState === 'failed' || this.lastIceState === 'failed';

      if (connected && this.connectedWaiter !== null) {
        const w: PendingRequest = this.connectedWaiter;
        this.connectedWaiter = null;
        clearTimeout(w.timer);
        this.opened = true;
        w.resolve('connected');
      } else if (failed) {
        if (this.connectedWaiter !== null) {
          const w: PendingRequest = this.connectedWaiter;
          this.connectedWaiter = null;
          clearTimeout(w.timer);
          w.reject(new CodexRealtimeError('webrtc_failure', `媒体路径握手失败（ICE ${this.lastIceState}）`));
        } else if (this.opened) {
          this.opened = false;
          this.onConnectionLostCallback?.(`实时语音媒体通道已断开（ICE ${this.lastIceState}）`);
        }
      }
    }
  }

  markDetached(): void {
    this.generation++;
    this.ready = false;
    this.opened = false;
    this.rejectAllPending(new CodexRealtimeError('webrtc_failure', 'WebRTC 音频桥已卸载'));
  }

  private waitForReady(timeoutMs: number = 6000): Promise<void> {
    if (this.ready) return Promise.resolve();
    return new Promise<void>((resolve: () => void, reject: (err: Object) => void): void => {
      let settled: boolean = false;
      const timer: number = setTimeout((): void => {
        if (settled) return;
        settled = true;
        reject(new CodexRealtimeError('webrtc_failure', 'WebRTC 音频桥加载超时，请重试或切回全能模式。'));
      }, timeoutMs);
      this.readyWaiters.push((): void => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        resolve();
      });
    });
  }

  async createOffer(initialMuted: boolean = false): Promise<string> {
    const generation: number = this.generation;
    this.desiredMuted = initialMuted;
    const granted: boolean = await ensureMicrophonePermission();
    if (!granted) {
      throw new CodexRealtimeError('webrtc_failure', '未授予麦克风权限，无法启动极速语音通话。');
    }
    await this.waitForReady();
    if (generation !== this.generation) throw new CodexRealtimeError('webrtc_failure', '通话已关闭');
    this.lastIceState = 'new';
    this.lastConnState = 'new';
    this.opened = false;

    const reqId: number = this.nextReqId++;
    return new Promise<string>((resolve: (sdp: string) => void, reject: (err: Object) => void): void => {
      const timer: number = setTimeout((): void => {
        if (this.pendingOffer !== null && this.pendingOffer.id === reqId) {
          this.pendingOffer = null;
          reject(new CodexRealtimeError('webrtc_failure', '本地 SDP Offer 生成超时，请确认设备支持麦克风与 WebRTC。'));
        }
      }, 10000);
      this.pendingOffer = { id: reqId, resolve, reject, timer };
      this.webController.runJavaScript(
        `window.__amberRtc && window.__amberRtc.createOffer(${reqId}, ${this.desiredMuted ? 'true' : 'false'})`)
        .catch((err: Error): void => {
          if (this.pendingOffer !== null && this.pendingOffer.id === reqId) {
            this.pendingOffer = null;
            clearTimeout(timer);
            reject(new CodexRealtimeError('webrtc_failure', `无法调用音频桥：${err.message}`));
          }
        });
    });
  }

  async setRemoteAnswerAndWaitConnected(answerSdp: string, timeoutMs: number = 14000): Promise<void> {
    const generation: number = this.generation;
    await this.waitForReady();
    if (generation !== this.generation) throw new CodexRealtimeError('webrtc_failure', '通话已关闭');
    const reqId: number = this.nextReqId++;

    await new Promise<string>((resolve: (v: string) => void, reject: (err: Object) => void): void => {
      const timer: number = setTimeout((): void => {
        if (this.pendingAnswer !== null && this.pendingAnswer.id === reqId) {
          this.pendingAnswer = null;
          reject(new CodexRealtimeError('webrtc_failure', '远端 Answer SDP 应用超时'));
        }
      }, 8000);
      this.pendingAnswer = { id: reqId, resolve, reject, timer };
      const jsCall: string = `window.__amberRtc && window.__amberRtc.setRemoteAnswer(${reqId}, ${JSON.stringify(answerSdp)})`;
      this.webController.runJavaScript(jsCall).catch((err: Error): void => {
        if (this.pendingAnswer !== null && this.pendingAnswer.id === reqId) {
          this.pendingAnswer = null;
          clearTimeout(timer);
          reject(new CodexRealtimeError('webrtc_failure', `远端 Answer SDP 投递失败：${err.message}`));
        }
      });
    });

    if (generation !== this.generation) throw new CodexRealtimeError('webrtc_failure', '通话已关闭');
    if (this.lastConnState === 'connected' || this.lastIceState === 'connected' || this.lastIceState === 'completed') {
      this.opened = true;
      return;
    }

    const waitId: number = this.nextReqId++;
    await new Promise<string>((resolve: (v: string) => void, reject: (err: Object) => void): void => {
      const timer: number = setTimeout((): void => {
        if (this.connectedWaiter !== null && this.connectedWaiter.id === waitId) {
          this.connectedWaiter = null;
          reject(new CodexRealtimeError('webrtc_failure', `媒体路径建立超时（ICE ${this.lastIceState}）`));
        }
      }, timeoutMs);
      this.connectedWaiter = { id: waitId, resolve, reject, timer };
    });
  }

  setMuted(muted: boolean): void {
    this.desiredMuted = muted;
    if (!this.ready) return;
    this.webController.runJavaScript(`window.__amberRtc && window.__amberRtc.setMuted(${muted ? 'true' : 'false'})`)
      .catch((): void => {});
  }

  playSoftTone(kind: 'reconnecting' | 'reconnected'): void {
    if (!this.ready) return;
    try {
      this.webController.runJavaScript(`window.__amberRtc && window.__amberRtc.playSoftTone(${JSON.stringify(kind)})`)
        .catch((): void => {});
    } catch (_err) {
      // The WebView can be detached while the transport is disconnecting.
    }
  }

  close(): void {
    this.generation++;
    this.opened = false;
    this.rejectAllPending(new CodexRealtimeError('webrtc_failure', '通话已关闭'));
    if (this.ready) {
      this.webController.runJavaScript('window.__amberRtc && window.__amberRtc.close()').catch((): void => {});
    }
  }

  private rejectAllPending(err: CodexRealtimeError): void {
    const list: Array<PendingRequest | null> = [this.pendingOffer, this.pendingAnswer, this.connectedWaiter];
    this.pendingOffer = null;
    this.pendingAnswer = null;
    this.connectedWaiter = null;
    for (let i: number = 0; i < list.length; i++) {
      const item: PendingRequest | null = list[i];
      if (item !== null) {
        clearTimeout(item.timer);
        item.reject(err);
      }
    }
  }
}

@Component
export struct VoiceWebRtcBridgeHost {
  bridge: WebRtcAudioBridgeController = new WebRtcAudioBridgeController();
  private proxyObj: BridgeProxy = {
    onEvent: (rawJson: string): void => {
      this.bridge.handleProxyEvent(rawJson);
    },
  };

  aboutToDisappear(): void {
    this.bridge.markDetached();
  }

  build(): void {
    Web({ src: 'about:blank', controller: this.bridge.getWebController() })
      .width(1)
      .height(1)
      .opacity(0.01)
      .hitTestBehavior(HitTestMode.None)
      .javaScriptAccess(true)
      .domStorageAccess(false)
      .fileAccess(false)
      .geolocationAccess(false)
      .mediaPlayGestureAccess(false)
      .javaScriptProxy({
        object: this.proxyObj,
        name: 'amberRtcBridge',
        methodList: ['onEvent'],
        controller: this.bridge.getWebController(),
      })
      .onControllerAttached((): void => {
        this.bridge.loadBridgeHtml();
      })
      .onPermissionRequest((event): void => {
        if (event === undefined || event === null) return;
        const resources: string[] = event.request.getAccessibleResource();
        const audioOnly: string[] = resources.filter((res: string): boolean =>
          res.toUpperCase().indexOf('AUDIO') >= 0);
        if (audioOnly.length > 0) {
          ensureMicrophonePermission().then((granted: boolean): void => {
            if (granted) event.request.grant(audioOnly);
            else event.request.deny();
          }).catch((): void => {
            event.request.deny();
          });
        } else {
          event.request.deny();
        }
      })
  }
}

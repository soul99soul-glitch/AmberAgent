import { GenUiMediaDocument } from '../platform_impl/GenUiMedia.ets';
// GenUiLiveSurface — Strictly offline ArkWeb Live widget host with MCP Apps Bridge,
// process-wide 4/2 pool discipline, and in-place fullscreen roundtrip preserving instance/generation/state.
// Pure ArkUI V1 (@Component/@Prop/@State/@StorageProp), API 12 compatible.

import { webview } from '@kit.ArkWeb';
import { util } from '@kit.ArkTS';
import {
  GENUI_LIVE_DEFAULT_HEIGHT_VP,
  GENUI_LIVE_INLINE_MAX_HEIGHT_VP,
  GENUI_MCP_HANDLER_NAME,
  GenUiLiveHeightPolicy,
  GenUiMcpAppsBridge,
  defaultGenUiLiveThemeTokens,
  genUiLiveThemeTokenMap,
  prepareGenUiLiveInlineDocument,
  genUiMediaRequestKey, allowedGenUiRuntime, GENUI_DEFAULT_MAX_LIVE_CHARS,
} from '@amber/chat-domain';
import type {
  GenUiLivePreparationOutcome,
  GenUiLivePreparedDocument,
  GenUiLiveThemeTokens,
  GenUiMcpDisplayMode,
  GenUiMcpHostContext,
  GenUiMcpOutboundNotification,
  GenUiMcpPendingMessageConfirmation,
  GenUiSurfaceSnapshot,
  JsonObject,
  JsonValue,
} from '@amber/chat-domain';
import {
  ACCENT,
  ACCENT_INK,
  BODY2,
  ERROR,
  INK,
  INK2,
  INK3,
  LABEL,
  LINE,
  META,
  SURFACE,
  SURFACE2,
  accentSoftBg,
} from '../design/tokens.ets';
import { FONT_SANS } from '../design/fonts.ets';
import { getGenUiLivePool } from '../platform_impl/GenUiLivePool.ets';

const STATE_EXPORT_TIMEOUT_MS: number = 350;

@Component
export struct GenUiLiveSurface {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('darkMode') @Watch('onThemeChanged') darkMode: boolean = false;
  @StorageProp('accentColor') @Watch('onThemeChanged') accent: string = ACCENT;
  @StorageProp('appBackgrounded') @Watch('onBackgroundChanged') backgrounded: boolean = false;
  @Prop @Watch('onSnapshotChanged') snapshot: GenUiSurfaceSnapshot;
  @Prop maxInlineHeightVp: number = GENUI_LIVE_INLINE_MAX_HEIGHT_VP;
  @Prop maxLiveChars: number = GENUI_DEFAULT_MAX_LIVE_CHARS;
  private images: GenUiMediaDocument = new GenUiMediaDocument();
  onSubmitLiveMessage: (text: string) => Promise<boolean> =
    (_text: string): Promise<boolean> => Promise.resolve(false);
  onContentGrow: () => void = (): void => {};

  @State private slotGranted: boolean = false;
  @State private degradedReason: string = '';
  @State private displayMode: GenUiMcpDisplayMode = 'inline';
  @State private inlineHeightVp: number = GENUI_LIVE_DEFAULT_HEIGHT_VP;
  @State private exceedsInlineCap: boolean = false;
  @State private pendingConfirmation: GenUiMcpPendingMessageConfirmation | null = null;
  @State private confirmingMessage: boolean = false;
  @State private webInstanceRevision: number = 1;

  private readonly instanceId: string = util.generateRandomUUID(false);
  private controller: webview.WebviewController = new webview.WebviewController();
  private alive: boolean = false;
  private visible: boolean = true;
  private controllerAttached: boolean = false;
  private preparedDoc: GenUiLivePreparedDocument | null = null;
  private channelToken: string = '';
  private activeGeneration: number = 0;
  private bridge: GenUiMcpAppsBridge | null = null;
  private heightPolicy: GenUiLiveHeightPolicy = new GenUiLiveHeightPolicy(GENUI_LIVE_INLINE_MAX_HEIGHT_VP);
  private viewportWidthVp: number = 360;
  private mountedSnapshotKey: string = '';

  private slotKey(): string {
    return this.instanceId;
  }

  private stateCacheKey(): string {
    return `${this.snapshot.sourceMessageId}:${this.snapshot.surfaceId}:${this.snapshot.revision}`;
  }

  private currentTheme(): GenUiLiveThemeTokens {
    return defaultGenUiLiveThemeTokens(this.darkMode, this.accent);
  }

  private currentHostContext(): GenUiMcpHostContext {
    const theme: GenUiLiveThemeTokens = this.currentTheme();
    return {
      theme: theme.isDark ? 'dark' : 'light',
      styles: genUiLiveThemeTokenMap(theme),
      viewportWidth: this.viewportWidthVp,
      safeAreaTop: 0,
      safeAreaBottom: 0,
      displayMode: this.displayMode,
      platform: 'harmony',
      surfaceId: this.snapshot.surfaceId,
      revision: this.snapshot.revision,
    };
  }

  private extractLiveHtml(): string {
    const live: JsonObject | null | undefined = this.snapshot.live;
    if (live === null || live === undefined) return '';
    const html: JsonValue | undefined = live['html'];
    return typeof html === 'string' ? html : '';
  }

  private extractLiveRuntimes(): string[] {
    const live: JsonObject | null | undefined = this.snapshot.live;
    if (live === null || live === undefined) return [];
    const rt: JsonValue | undefined = live['runtime'];
    if (!Array.isArray(rt)) return [];
    return rt.filter((v: JsonValue): boolean => typeof v === 'string').map((v: JsonValue): string => String(v));
  }

  aboutToAppear(): void {
    this.alive = true;
    this.heightPolicy = new GenUiLiveHeightPolicy(this.maxInlineHeightVp, this.snapshot.initialHeight ?? null);
    this.inlineHeightVp = this.heightPolicy.currentHeight;
    this.prepareAndAcquire();
  }

  aboutToDisappear(): void {
    this.alive = false;
    this.teardownActiveDocument();
    getGenUiLivePool().release(this.slotKey());
  }

  private onSnapshotChanged(): void {
    if (!this.alive) return;
    if (this.mountedSnapshotKey === this.snapshotKey()) return;
    this.teardownActiveDocument();
    this.heightPolicy = new GenUiLiveHeightPolicy(this.maxInlineHeightVp, this.snapshot.initialHeight ?? null);
    this.inlineHeightVp = this.heightPolicy.currentHeight;
    this.exceedsInlineCap = false;
    if (this.visible && !this.backgrounded) {
      this.prepareAndAcquire();
    } else {
      getGenUiLivePool().release(this.slotKey());
      this.preparedDoc = null;
      this.controllerAttached = false;
      this.controller = new webview.WebviewController();
      this.webInstanceRevision++;
      this.slotGranted = false;
      this.degradedReason = '';
    }
  }

  private snapshotKey(): string {
    return `${this.stateCacheKey()}:${JSON.stringify(this.snapshot.live)}`;
  }

  private onThemeChanged(): void {
    if (!this.alive || this.bridge === null) return;
    const nextCtx: GenUiMcpHostContext = this.currentHostContext();
    // Hot-swap CSS theme tokens without reloading Web instance.
    if (this.controllerAttached) {
      const tokensJson: string = JSON.stringify(nextCtx.styles)
        .replace(/\u2028/g, '\\u2028')
        .replace(/\u2029/g, '\\u2029');
      this.controller.runJavaScript(`window.__amberApplyThemeTokens && window.__amberApplyThemeTokens(${tokensJson});`)
        .catch((): void => {});
    }
    this.bridge.updateHostContext(nextCtx);
  }

  private onBackgroundChanged(): void {
    if (!this.alive) return;
    if (this.backgrounded) {
      this.exportAndCacheState();
      getGenUiLivePool().setVisible(this.slotKey(), false);
    } else if (this.visible) {
      if (!this.slotGranted && this.degradedReason.length === 0) {
        this.prepareAndAcquire();
      } else {
        getGenUiLivePool().setVisible(this.slotKey(), true);
      }
    }
  }

  private prepareAndAcquire(): void {
    this.mountedSnapshotKey = this.snapshotKey();
    const rawHtml: string = this.extractLiveHtml();
    const runtimes: string[] = this.extractLiveRuntimes();
    const nonce: string = util.generateRandomUUID(false).replace(/-/g, '');
    const token: string = util.generateRandomUUID(false).replace(/-/g, '');
    const docId: string = util.generateRandomUUID(false).replace(/-/g, '');

    const pool = getGenUiLivePool();
    const prep: GenUiLivePreparationOutcome = prepareGenUiLiveInlineDocument({
      rawHtml,
      runtimes,
      theme: this.currentTheme(),
      displayMode: this.displayMode,
      channelToken: token,
      nonce,
      documentId: docId,
      maxChars: this.maxLiveChars,
      availableRuntimes: pool.availableRuntimes(runtimes),
    });
    if (!prep.valid || prep.prepared === null) {
      pool.release(this.slotKey());
      this.preparedDoc = null;
      this.slotGranted = false;
      this.degradedReason = prep.reason ?? '实时交互页面未通过离线安全校验';
      return;
    }

    this.degradedReason = '';
    this.preparedDoc = prep.prepared;
    this.preparedDoc.html = this.images.prepare(this.preparedDoc.html, this.snapshot.sourceMessageId);
    this.channelToken = token;

    const granted: boolean = pool.acquire(this.slotKey(), 'live_interactive', {
      onEvicted: (): void => {
        if (!this.alive) return;
        this.exportAndCacheState();
        this.teardownActiveDocument();
        this.controllerAttached = false;
        this.controller = new webview.WebviewController();
        this.webInstanceRevision++;
        this.slotGranted = false;
      },
    }, this.displayMode === 'fullscreen');

    this.slotGranted = granted;
    if (!granted) return;

    this.initBridge(token);
    if (this.controllerAttached) {
      this.loadPreparedDocument();
    }
  }

  private initBridge(token: string): void {
    this.bridge = new GenUiMcpAppsBridge(this.currentHostContext(), {
      onInitialized: (): void => {
        if (!this.alive) return;
        const saved: string | null = getGenUiLivePool().loadState(this.stateCacheKey());
        if (saved !== null && this.controllerAttached) {
          const safeState: string = JSON.stringify(saved)
            .replace(/\u2028/g, '\\u2028')
            .replace(/\u2029/g, '\\u2029');
          this.controller.runJavaScript(`window.__amberLiveRestoreState && window.__amberLiveRestoreState(${safeState});`)
            .catch((): void => {});
        }
      },
      onSizeChanged: (height: number, hostGeneration: number): void => {
        if (!this.alive || this.displayMode === 'fullscreen') return;
        const updated: number | null = this.heightPolicy.applyReportedHeight(
          height, hostGeneration, this.activeGeneration,
        );
        this.exceedsInlineCap = this.heightPolicy.exceedsInlineCap;
        if (updated !== null && updated !== this.inlineHeightVp) {
          this.inlineHeightVp = updated;
          this.onContentGrow();
        }
      },
      onRequestDisplayMode: (requested: GenUiMcpDisplayMode): GenUiMcpDisplayMode => {
        this.setDisplayModeInPlace(requested);
        return this.displayMode;
      },
      onMessageRequested: (confirmation: GenUiMcpPendingMessageConfirmation): boolean => {
        if (!this.alive) return false;
        this.pendingConfirmation = confirmation;
        return true;
      },
      onLiveStateSynced: (stateJson: string): void => {
        getGenUiLivePool().saveState(this.stateCacheKey(), stateJson);
      },
      onDeliverNotification: (notification: GenUiMcpOutboundNotification): void => {
        if (!this.alive || !this.controllerAttached) return;
        const payload: string = JSON.stringify(notification)
          .replace(/\u2028/g, '\\u2028')
          .replace(/\u2029/g, '\\u2029');
        this.controller.runJavaScript(
          `window.__amberHostReceiveNotification && window.__amberHostReceiveNotification(${payload});`,
        ).catch((): void => {});
      },
    });
    this.activeGeneration = this.bridge.beginGeneration(token);
  }

  /**
   * 68f311d8: Switches inline <-> fullscreen IN PLACE on the exact same Web instance,
   * slot, document, and bridge generation. Device validation covers focus and scroll restoration.
   */
  private setDisplayModeInPlace(next: GenUiMcpDisplayMode): void {
    if (this.displayMode === next) return;
    this.displayMode = next;
    getGenUiLivePool().setProtected(this.slotKey(), next === 'fullscreen');
    if (this.controllerAttached) {
      this.controller.runJavaScript(
        `document.body.setAttribute('data-amber-display-mode','${next}');` +
        `window.__amberTrackLiveFullscreen && window.__amberTrackLiveFullscreen(${next === 'fullscreen'});` +
        (next === 'inline' ? 'window.__amberRestoreLiveInlineFocus && window.__amberRestoreLiveInlineFocus();' : ''),
      ).catch((): void => {});
    }
    this.bridge?.updateHostContext(this.currentHostContext());
    this.onContentGrow();
  }

  private loadPreparedDocument(): void {
    if (this.preparedDoc === null || !this.controllerAttached) return;
    try {
      this.controller.loadUrl(this.preparedDoc.documentUrl);
    } catch (_err) {
      this.degrade('离线沙箱加载失败');
    }
  }

  private exportAndCacheState(): void {
    if (!this.controllerAttached || this.bridge === null || !this.bridge.isInitializedForActiveGeneration) return;
    const cacheKey: string = this.stateCacheKey();
    const deadline: number = Date.now() + STATE_EXPORT_TIMEOUT_MS;
    this.controller.runJavaScript('window.__amberLiveExportState ? window.__amberLiveExportState() : ""')
      .then((raw: string): void => {
        if (Date.now() > deadline || typeof raw !== 'string' || raw.length === 0) return;
        const decoded: string = raw.startsWith('"') ? JSON.parse(raw) as string : raw;
        if (decoded.length > 0) {
          getGenUiLivePool().saveState(cacheKey, decoded);
        }
      })
      .catch((): void => {});
  }

  private teardownActiveDocument(): void {
    this.images.clear();
    if (this.bridge !== null) {
      this.bridge.sendResourceTeardown();
      this.bridge.invalidateCurrentGeneration();
      this.bridge = null;
    }
    this.pendingConfirmation = null;
    this.activeGeneration = 0;
  }

  private buildBlockedResponse(): WebResourceResponse {
    const response: WebResourceResponse = new WebResourceResponse();
    response.setResponseData('');
    response.setResponseEncoding('utf-8');
    response.setResponseMimeType('text/plain');
    response.setResponseCode(403);
    response.setReasonMessage('Forbidden');
    response.setResponseIsReady(true);
    return response;
  }

  private handleInterceptRequest(request: WebResourceRequest): WebResourceResponse {
    if (request.isRedirect() || request.getRequestMethod() !== 'GET') return this.buildBlockedResponse();
    const url: string = request.getRequestUrl();
    const doc: GenUiLivePreparedDocument | null = this.preparedDoc;
    if (request.isMainFrame() && doc !== null && url === doc.documentUrl) {
      const response: WebResourceResponse = new WebResourceResponse();
      response.setResponseData(doc.html);
      response.setResponseEncoding('utf-8');
      response.setResponseMimeType('text/html');
      response.setResponseCode(200);
      response.setReasonMessage('OK');
      response.setResponseHeader(doc.responseHeaders);
      response.setResponseIsReady(true);
      return response;
    }
    const key = genUiMediaRequestKey(request.getRequestMethod(), url, request.isMainFrame(), request.isRedirect(),
      (key: string): boolean => this.images.has(key));
    if (key !== null && doc !== null) {
      const image = this.images.read(key);
      if (!image) return this.buildBlockedResponse();
      const response = new WebResourceResponse();
      response.setResponseData(image.bytes);
      response.setResponseMimeType(image.mime);
      response.setResponseHeader([{ headerKey: 'X-Content-Type-Options', headerValue: 'nosniff' },
        { headerKey: 'Cache-Control', headerValue: 'no-store' }]);
      response.setResponseCode(200);
      response.setReasonMessage('OK');
      response.setResponseIsReady(true);
      return response;
    }
    const runtimeName = allowedGenUiRuntime(url, doc?.declaredRuntimes ?? []);
    if (!request.isMainFrame() && runtimeName !== null) {
      const scriptText: string | null = getGenUiLivePool().readRuntimeScript(runtimeName);
      if (scriptText !== null) {
        const response: WebResourceResponse = new WebResourceResponse();
        response.setResponseData(scriptText);
        response.setResponseEncoding('utf-8');
        response.setResponseMimeType('application/javascript');
        response.setResponseCode(200);
        response.setReasonMessage('OK');
        response.setResponseHeader([
          { headerKey: 'Content-Type', headerValue: 'application/javascript; charset=utf-8' },
          { headerKey: 'X-Content-Type-Options', headerValue: 'nosniff' },
          // The sandboxed document has an opaque origin. Module reads are limited to bundled bytes.
          { headerKey: 'Access-Control-Allow-Origin', headerValue: '*' },
        ]);
        response.setResponseIsReady(true);
        return response;
      }
    }
    return this.buildBlockedResponse();
  }

  private handleBridgeProxyMessage(token: string, payloadJson: string): string {
    if (!this.alive || this.bridge === null) return '';
    const reply: string | null = this.bridge.handleProxyEnvelope(token, payloadJson, this.activeGeneration);
    return reply ?? '';
  }

  private handleRenderCrash(): void {
    if (!this.alive) return;
    this.controllerAttached = false;
    this.teardownActiveDocument();
    const canRebuild: boolean = getGenUiLivePool().recordRendererCrash(this.slotKey());
    if (canRebuild) {
      this.controller = new webview.WebviewController();
      this.webInstanceRevision++;
      this.prepareAndAcquire();
    } else {
      this.degrade('实时页面渲染异常');
    }
  }

  private degrade(reason: string): void {
    this.teardownActiveDocument();
    this.controllerAttached = false;
    this.slotGranted = false;
    this.degradedReason = reason;
    getGenUiLivePool().release(this.slotKey());
  }

  private confirmPendingMessage(): void {
    const pending: GenUiMcpPendingMessageConfirmation | null = this.pendingConfirmation;
    if (pending === null || this.confirmingMessage) return;
    this.confirmingMessage = true;
    this.onSubmitLiveMessage(pending.text).then((ok: boolean): void => {
      this.confirmingMessage = false;
      if (ok) this.pendingConfirmation = null;
    }).catch((): void => {
      this.confirmingMessage = false;
    });
  }

  build(): void {
    Column({ space: 6 }) {
      Row() {
        Text(this.displayMode === 'fullscreen' ? '实时交互（全屏）' : '实时交互')
          .fontSize(LABEL).fontFamily(FONT_SANS).fontColor(INK3).layoutWeight(1)
        if (this.slotGranted && this.preparedDoc !== null && this.degradedReason.length === 0) {
          Text(this.displayMode === 'fullscreen' ? '退出全屏' : '全屏')
            .fontSize(LABEL).fontFamily(FONT_SANS).fontColor(this.accent)
            .constraintSize({ minHeight: 36, minWidth: 44 })
            .textAlign(TextAlign.Center)
            .padding({ left: 10, right: 10 })
            .borderRadius(18)
            .backgroundColor(accentSoftBg(this.accent))
            .onClick((): void => {
              this.setDisplayModeInPlace(this.displayMode === 'fullscreen' ? 'inline' : 'fullscreen');
            })
            .accessibilityText(this.displayMode === 'fullscreen' ? '退出实时交互全屏' : '展开实时交互全屏')
        }
      }
      .width('100%')
      .padding({ left: 12, right: 12, top: 8 })
      .alignItems(VerticalAlign.Center)

      if (this.degradedReason.length > 0) {
        Column({ space: 4 }) {
          Text(this.snapshot.fallback).fontSize(BODY2).fontColor(INK).width('100%')
          Text(this.degradedReason).fontSize(LABEL).fontColor(INK3).width('100%')
        }
        .width('100%')
        .padding({ left: 12, right: 12, bottom: 12 })
      } else if (!this.slotGranted || this.preparedDoc === null) {
        Column({ space: 8 }) {
          Text(this.snapshot.fallback).fontSize(BODY2).fontColor(INK).width('100%')
          Text('轻点恢复实时交互')
            .fontSize(META).fontColor(this.accent)
            .constraintSize({ minHeight: 44 })
            .padding({ left: 14, right: 14 })
            .borderRadius(22)
            .backgroundColor(accentSoftBg(this.accent))
            .textAlign(TextAlign.Center)
            .onClick((): void => { this.prepareAndAcquire(); })
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
        .padding({ left: 12, right: 12, bottom: 12 })
      } else {
        ForEach([this.webInstanceRevision], (_rev: number): void => {
          Web({
            src: '',
            controller: this.controller,
            incognitoMode: true,
          })
            .width('100%')
            .height(this.displayMode === 'fullscreen' ? '78%' : this.inlineHeightVp)
            .backgroundColor(Color.Transparent)
            .blockNetwork(true)
            .javaScriptAccess(true)
            .domStorageAccess(false)
            .fileAccess(false)
            .multiWindowAccess(false)
            .onlineImageAccess(false)
            .mixedMode(MixedMode.None)
            .cacheMode(CacheMode.None)
            .zoomAccess(false)
            .overScrollMode(OverScrollMode.NEVER)
            .nestedScroll({
              scrollForward: this.displayMode === 'fullscreen'
                ? NestedScrollMode.SELF_ONLY : NestedScrollMode.PARENT_FIRST,
              scrollBackward: this.displayMode === 'fullscreen'
                ? NestedScrollMode.SELF_ONLY : NestedScrollMode.PARENT_FIRST,
            })
            .javaScriptProxy({
              object: {
                postMessage: (token: string, payloadJson: string): string =>
                  this.handleBridgeProxyMessage(token, payloadJson),
              },
              name: GENUI_MCP_HANDLER_NAME,
              methodList: ['postMessage'],
              controller: this.controller,
            })
            .onControllerAttached((): void => {
              this.controllerAttached = true;
              this.loadPreparedDocument();
            })
            .onLoadIntercept((event: OnLoadInterceptEvent): boolean => {
              const url: string = event.data.getRequestUrl();
              if (event.data.isRedirect() || event.data.getRequestMethod() !== 'GET') return true;
              if (event.data.isMainFrame()) return url !== this.preparedDoc?.documentUrl;
              const key = genUiMediaRequestKey('GET', url, false, false, (id: string): boolean => this.images.has(id));
              if (key !== null) return false;
              return allowedGenUiRuntime(url, this.preparedDoc?.declaredRuntimes ?? []) === null;
            })
            .onInterceptRequest((event: OnInterceptRequestEvent): WebResourceResponse | null => {
              return this.handleInterceptRequest(event.request);
            })
            .onErrorReceive((event: OnErrorReceiveEvent): void => {
              if (event.request.isMainFrame() && event.request.getRequestUrl() === this.preparedDoc?.documentUrl) {
                this.degrade('离线沙箱加载失败');
              }
            })
            .onRenderExited((_event: OnRenderExitedEvent): void => {
              this.handleRenderCrash();
            })
        }, (rev: number): string => `${this.instanceId}-${rev}`)
      }

      if (this.exceedsInlineCap && this.displayMode === 'inline' && this.slotGranted && this.degradedReason.length === 0) {
        Text('内容较高 · 点按全屏查看完整交互')
          .fontSize(LABEL).fontColor(this.accent)
          .width('100%').height(36).textAlign(TextAlign.Center)
          .onClick((): void => { this.setDisplayModeInPlace('fullscreen'); })
      }

      if (this.pendingConfirmation !== null) {
        Column({ space: 8 }) {
          Text('确认发送此消息到对话？')
            .fontSize(META).fontWeight(FontWeight.Medium).fontColor(INK).width('100%')
          Text(this.pendingConfirmation.text)
            .fontSize(BODY2).fontColor(INK2).width('100%').maxLines(4)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Row({ space: 10 }) {
            Button('取消')
              .fontSize(META).fontColor(INK).backgroundColor(SURFACE2)
              .layoutWeight(1).constraintSize({ minHeight: 44 }).borderRadius(10)
              .onClick((): void => { this.pendingConfirmation = null; })
            Button(this.confirmingMessage ? '发送中…' : '确认发送')
              .fontSize(META).fontColor(ACCENT_INK).backgroundColor(this.accent)
              .layoutWeight(1).constraintSize({ minHeight: 44 }).borderRadius(10)
              .enabled(!this.confirmingMessage)
              .onClick((): void => { this.confirmPendingMessage(); })
          }.width('100%')
        }
        .width('100%')
        .padding(12)
        .backgroundColor(SURFACE2)
        .border({ width: { top: 0.5 }, color: LINE })
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
    .backgroundColor(SURFACE)
    .borderRadius(16)
    .border({ width: 1, color: this.displayMode === 'fullscreen' ? this.accent : LINE })
    .clip(true)
    .margin({ bottom: 8 })
    .onAreaChange((_old: Area, area: Area): void => {
      const w: number = Number(area.width);
      if (Number.isFinite(w) && w > 0) {
        this.viewportWidthVp = w;
        this.heightPolicy.updateWidth(w);
      }
    })
    .onVisibleAreaChange([0, 1], (_expanding: boolean, ratio: number): void => {
      const nextVisible: boolean = ratio > 0;
      if (nextVisible === this.visible) return;
      this.visible = nextVisible;
      if (!nextVisible && this.displayMode !== 'fullscreen') {
        this.exportAndCacheState();
        getGenUiLivePool().setVisible(this.slotKey(), false);
      } else if (nextVisible && !this.backgrounded) {
        if (!this.slotGranted && this.degradedReason.length === 0) {
          this.prepareAndAcquire();
        } else {
          getGenUiLivePool().setVisible(this.slotKey(), true);
        }
      }
    })
  }
}

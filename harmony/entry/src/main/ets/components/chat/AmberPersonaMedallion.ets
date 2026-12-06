// AmberPersonaMedallion — Muse 风格四态动画形象圆章（76vp 顶栏 / 64-72vp Hero / 48vp 抽屉）
// 支持 Built-in Canvas（灵狐 / 琥珀晶 4 态 × 4 关键帧）、自定义 4×4 Sprite Sheet 切片、
// 分状态用户自导 GIF/动图（Muse 待机 6–12s 单圈节律 + 工作/接力/搜索连续循环 + 150ms 淡入切换）与静态头像；
// 切后台、减弱动态效果或上层覆盖面板打开时冻结在第 0 帧并释放定时器。

import { image } from '@kit.ImageKit';
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { http } from '@kit.NetworkKit';
import type {
  AmberPersonaCanvasPreset,
  AmberPersonaMood,
  AspectPreservingSize,
  PersonaAvatarActivityKind,
  PersonaStateAvatarMap,
  PersonaStateAvatarResolution,
  SpriteSheetLayoutSpec,
  SpriteSheetRegion,
} from '@amber/chat-domain';
import {
  PERSONA_FRAME_INTERVAL_MS,
  PERSONA_KEYFRAME_COUNT,
  PERSONA_STATE_CROSSFADE_MS,
  computeAspectPreservingDecodeSize,
  computeMedallionFrameIndex,
  computeNextMuseIdleRestMs,
  detectPersonaSpriteSheetLayout,
  normalizeGifFrameDelayMs,
  parsePersonaStateAvatarMap,
  resolveCustomStateAvatar,
  shouldFreezeMedallionAnimation,
  shouldUseMuseIdleRhythm,
  spriteSheetRegionForMoodFrame,
} from '@amber/chat-domain';
import {
  ACCENT, ACCENT_INK, BG_GLASS, ERROR, HOME_GLASS_EDGE, HOME_GLASS_SHADOW,
  INK, INK2, SURFACE, SURFACE2, accentEdge, accentSoftBg,
} from '../../design/tokens.ets';
import { Icon } from '../ui/Icon.ets';
import { managedPersonaSlotPath } from '../../platform_impl/PersonaAvatarFileStore.ets';

import {
  APP_STORAGE_SOUL_AVATAR_PRESET,
  APP_STORAGE_SOUL_AVATAR_URI,
  APP_STORAGE_SOUL_AVATAR_SPRITE,
  APP_STORAGE_SOUL_STATE_AVATARS_JSON,
} from '../../platform_impl/AgentSoulSync.ets';

const SPRITE_MODES: AmberPersonaMood[] = ['idle', 'running', 'needs_input', 'blocked'];
type StateAvatarPlaybackMode = 'still' | 'idle' | 'loop';

// 模块级同步像素缓存：切到专职 Bot 再切回主头像时，首帧直接复用已解码 PixelMap，避免闪现默认头像。
class DecodedStaticAvatarCache {
  uri: string = '';
  pixelMap: image.PixelMap | null = null;
}

const staticAvatarCache: DecodedStaticAvatarCache = new DecodedStaticAvatarCache();

@Component
export struct AmberPersonaMedallion {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') @Watch('redrawCanvas') accentColorStore: string = ACCENT;
  @StorageProp('appBackgrounded') @Watch('onAnimationGateChanged') appBackgrounded: boolean = false;
  @StorageProp('reduceMotion') @Watch('onAnimationGateChanged') reduceMotion: boolean = false;
  @StorageProp(APP_STORAGE_SOUL_AVATAR_URI) @Watch('onAvatarUriChanged') avatarUriStore: string = '';
  @StorageProp(APP_STORAGE_SOUL_AVATAR_SPRITE) @Watch('onAvatarUriChanged') avatarSpriteStore: boolean = false;
  @StorageProp(APP_STORAGE_SOUL_AVATAR_PRESET) @Watch('onAnimationGateChanged') avatarPresetStore: string = 'muse';
  @StorageProp(APP_STORAGE_SOUL_STATE_AVATARS_JSON) @Watch('onStateAvatarSignalChanged') stateAvatarsJsonStore: string = '';
  @Prop medallionSize: number = 76;
  @Prop displayName: string = 'Amber';
  @Prop isDefault: boolean = true;
  @Prop @Watch('onAnimationGateChanged') sending: boolean = false;
  @Prop @Watch('onMoodChanged') mood: AmberPersonaMood = 'idle';
  @Prop @Watch('onStateAvatarSignalChanged') activity: PersonaAvatarActivityKind = 'idle';
  @Prop @Watch('onAnimationGateChanged') sheetOpen: boolean = false;
  @Prop @Watch('onAvatarUriChanged') customAvatarUri: string = '';
  @Prop @Watch('onAvatarUriChanged') previewPreset: string = '';
  @Prop @Watch('onAvatarUriChanged') previewSpriteSheet: boolean = false;
  @Prop @Watch('onStateAvatarSignalChanged') usePreviewStateAvatars: boolean = false;
  @Prop @Watch('onStateAvatarSignalChanged') previewStateAvatarsJson: string = '';
  @Prop @Watch('onStateAvatarPreviewTrigger') previewPlayNonce: number = 0;

  @State private pulseScale: number = 1.0;
  @State private pulseOpacity: number = 0.35;
  @State private frameIndex: number = 0;
  @State private spriteReady: boolean = false;
  @State private staticAvatarReady: boolean = false;
  @State private stateRestFrameTick: number = 0;
  @State private stateLayerOpacity: number = 1.0;

  private frameStep: number = 0;
  private frameTimer: number = -1;
  private stateDelayTimer: number = -1;
  private stateDelayResolve: ((current: boolean) => void) | null = null;
  private crossfadeCleanupTimer: number = -1;
  private pulsePhase: boolean = false;
  private loadedSpriteUri: string = '';
  private spriteGeneration: number = 0;
  private staticLoadGeneration: number = 0;
  private stateLoadGeneration: number = 0;
  private cachedStateJson: string = '';
  private cachedStateMap: PersonaStateAvatarMap = {};
  private requestedStateUri: string = '';
  private requestedStateMode: StateAvatarPlaybackMode = 'still';
  private requestedImmediateIdleBurst: boolean = false;
  private statePlaybackRunning: boolean = false;
  private displayedStateUri: string = '';
  private stateDecodeSize: AspectPreservingSize = { width: 96, height: 96 };
  private stateFirstFrame: image.PixelMap | null = null;
  private stateAnimationFrame: image.PixelMap | null = null;
  private outgoingStateFrame: image.PixelMap | null = null;
  // row-major 4x4: index = row * 4 + col
  private spritePixelMaps: image.PixelMap[] = [];
  private canvasSettings: RenderingContextSettings = new RenderingContextSettings(true);
  private canvasCtx: CanvasRenderingContext2D = new CanvasRenderingContext2D(this.canvasSettings);
  private canvasReady: boolean = false;
  private mounted: boolean = false;

  private effectiveMood(): AmberPersonaMood {
    return this.mood;
  }

  private effectiveActivity(): PersonaAvatarActivityKind {
    if (this.activity !== 'idle') return this.activity;
    if (this.mood === 'running' || this.sending) return 'working';
    return 'idle';
  }

  private effectiveStateAvatarMap(): PersonaStateAvatarMap {
    const raw: string = this.usePreviewStateAvatars ? this.previewStateAvatarsJson : this.stateAvatarsJsonStore;
    if (raw !== this.cachedStateJson) {
      this.cachedStateJson = raw;
      this.cachedStateMap = parsePersonaStateAvatarMap(raw);
    }
    return this.cachedStateMap;
  }

  private activeStateAvatarResolution(): PersonaStateAvatarResolution | null {
    return resolveCustomStateAvatar(
      this.effectiveStateAvatarMap(),
      this.effectiveActivity(),
      this.effectiveMood(),
    );
  }

  private effectivePreset(): string {
    const p: string = (this.previewPreset || this.avatarPresetStore).trim();
    return p.length > 0 ? p : 'muse';
  }

  private usesBuiltInCanvas(): boolean {
    if (this.visibleStateAvatarFrame() !== null) return false;
    if (this.activeAvatarUri().length > 0) return false;
    const p: string = this.effectivePreset();
    return p === 'fox' || p === 'crystal' || (p === 'muse' && this.isDefault);
  }

  private canvasPreset(): AmberPersonaCanvasPreset {
    return this.effectivePreset() === 'crystal' ? 'crystal' : 'fox';
  }

  private activeAvatarUri(): string {
    const propUri: string = this.customAvatarUri.trim();
    if (this.previewPreset.length > 0 || propUri.length > 0) return propUri;
    return this.avatarUriStore.trim();
  }

  private presetIconName(): string {
    const p: string = this.effectivePreset();
    if (p === 'fox') return 'ph_cat';
    if (p === 'crystal') return 'ph_snowflake';
    if (p === 'star') return 'ph_star';
    if (p === 'rocket') return 'ph_rocket';
    if (p === 'yinyang') return 'ph_yinYang';
    if (p === 'alien') return 'ph_alien';
    if (p === 'ghost') return 'ph_ghost';
    return 'spark';
  }

  private isFrozen(): boolean {
    return shouldFreezeMedallionAnimation(this.appBackgrounded, this.reduceMotion, this.sheetOpen);
  }

  private needsFrameLoop(): boolean {
    if (!this.mounted || this.isFrozen()) return false;
    const m: AmberPersonaMood = this.effectiveMood();
    if (this.visibleStateAvatarFrame() !== null) {
      return m === 'running' || m === 'needs_input';
    }
    if (this.usesBuiltInCanvas()) return true;
    if (this.spriteReady && this.spritePixelMaps.length >= 16) return true;
    return m === 'running' || m === 'needs_input';
  }

  private haloTint(): string {
    return this.effectiveMood() === 'blocked' ? ERROR : this.accentColorStore;
  }

  private ringStrokeColor(): string {
    const m: AmberPersonaMood = this.effectiveMood();
    if (m === 'blocked') return ERROR;
    if (m === 'running' || m === 'needs_input') return this.accentColorStore;
    return HOME_GLASS_EDGE;
  }

  private stopTimer(): void {
    if (this.frameTimer !== -1) {
      clearInterval(this.frameTimer);
      this.frameTimer = -1;
    }
  }

  private syncAnimationTimer(): void {
    if (!this.needsFrameLoop()) {
      this.stopTimer();
      this.frameStep = 0;
      this.frameIndex = 0;
      const resetPulse = (): void => {
        this.pulseScale = 1.0;
        this.pulseOpacity = 0.22;
      };
      if (this.reduceMotion || this.appBackgrounded) resetPulse();
      else animateTo({ duration: 280, curve: Curve.EaseInOut }, resetPulse);
      this.redrawCanvas();
      return;
    }
    if (this.frameTimer !== -1) return;
    this.frameTimer = setInterval((): void => {
      if (!this.needsFrameLoop()) {
        this.syncAnimationTimer();
        return;
      }
      this.frameStep += 1;
      const nextFrame: number = computeMedallionFrameIndex(this.frameStep, PERSONA_KEYFRAME_COUNT, false);
      if (nextFrame !== this.frameIndex) {
        this.frameIndex = nextFrame;
        this.redrawCanvas();
      }
      const m: AmberPersonaMood = this.effectiveMood();
      if (m === 'running' || m === 'needs_input') {
        this.pulsePhase = !this.pulsePhase;
        const nextScale: number = this.pulsePhase ? 1.045 : 0.995;
        const nextOpacity: number = this.pulsePhase ? 0.42 : 0.16;
        animateTo({ duration: PERSONA_FRAME_INTERVAL_MS, curve: Curve.EaseInOut }, (): void => {
          this.pulseScale = nextScale;
          this.pulseOpacity = nextOpacity;
        });
      } else if (this.pulseScale !== 1.0 || this.pulseOpacity !== 0.22) {
        animateTo({ duration: 280, curve: Curve.EaseInOut }, (): void => {
          this.pulseScale = 1.0;
          this.pulseOpacity = 0.22;
        });
      }
    }, PERSONA_FRAME_INTERVAL_MS);
  }

  private releaseAvatarFrame(frame: image.PixelMap | null): void {
    if (frame !== null) {
      try { frame.release().catch((): void => {}); } catch (_e) {}
    }
  }

  private visibleStateAvatarFrame(): image.PixelMap | null {
    if (this.stateRestFrameTick < 0) return null;
    return this.stateAnimationFrame ?? this.stateFirstFrame;
  }

  private fadingStateAvatarFrame(): image.PixelMap | null {
    return this.stateRestFrameTick >= 0 ? this.outgoingStateFrame : null;
  }

  private showStateAnimationFrame(frame: image.PixelMap | null): void {
    if (frame === this.stateAnimationFrame) return;
    const previous: image.PixelMap | null = this.stateAnimationFrame;
    this.stateAnimationFrame = frame;
    this.stateRestFrameTick += 1;
    this.releaseAvatarFrame(previous);
  }

  private clearStateCrossfade(): void {
    if (this.crossfadeCleanupTimer !== -1) {
      clearTimeout(this.crossfadeCleanupTimer);
      this.crossfadeCleanupTimer = -1;
    }
    const previous: image.PixelMap | null = this.outgoingStateFrame;
    this.outgoingStateFrame = null;
    this.stateLayerOpacity = 1.0;
    if (previous !== null) {
      this.stateRestFrameTick += 1;
      this.releaseAvatarFrame(previous);
    }
  }

  private showStateFirstFrame(uri: string, frame: image.PixelMap, size: AspectPreservingSize): void {
    this.clearStateCrossfade();
    const previous: image.PixelMap | null = this.stateAnimationFrame ?? this.stateFirstFrame;
    if (this.stateAnimationFrame !== null) this.releaseAvatarFrame(this.stateFirstFrame);
    this.stateFirstFrame = frame;
    this.stateAnimationFrame = null;
    this.displayedStateUri = uri;
    this.stateDecodeSize = size;
    if (previous !== null && !this.isFrozen()) {
      this.outgoingStateFrame = previous;
      this.stateLayerOpacity = 0.0;
    } else {
      this.releaseAvatarFrame(previous);
    }
    this.stateRestFrameTick += 1;
    this.syncAnimationTimer();

    if (this.outgoingStateFrame !== null) {
      animateTo({ duration: PERSONA_STATE_CROSSFADE_MS, curve: Curve.EaseInOut }, (): void => {
        this.stateLayerOpacity = 1.0;
      });
      this.crossfadeCleanupTimer = setTimeout((): void => {
        this.clearStateCrossfade();
      }, PERSONA_STATE_CROSSFADE_MS);
    }
  }

  private clearStateAvatarFrames(): void {
    this.clearStateCrossfade();
    this.showStateAnimationFrame(null);
    const first: image.PixelMap | null = this.stateFirstFrame;
    this.stateFirstFrame = null;
    this.displayedStateUri = '';
    if (first !== null) {
      this.stateRestFrameTick += 1;
      this.releaseAvatarFrame(first);
    }
  }

  private stateRequestIsCurrent(generation: number): boolean {
    return this.mounted && generation === this.stateLoadGeneration;
  }

  private cancelStateDelay(): void {
    if (this.stateDelayTimer !== -1) {
      clearTimeout(this.stateDelayTimer);
      this.stateDelayTimer = -1;
    }
    const resolve: ((current: boolean) => void) | null = this.stateDelayResolve;
    this.stateDelayResolve = null;
    if (resolve !== null) resolve(false);
  }

  private waitForStateFrame(ms: number, generation: number): Promise<boolean> {
    if (!this.stateRequestIsCurrent(generation)) return Promise.resolve(false);
    if (ms <= 0) return Promise.resolve(true);
    return new Promise<boolean>((resolve): void => {
      this.stateDelayResolve = resolve;
      this.stateDelayTimer = setTimeout((): void => {
        this.stateDelayTimer = -1;
        this.stateDelayResolve = null;
        resolve(this.stateRequestIsCurrent(generation));
      }, ms);
    });
  }

  private async playStateAvatar(
    uri: string, mode: StateAvatarPlaybackMode, immediateIdleBurst: boolean, generation: number,
  ): Promise<void> {
    if (uri === this.displayedStateUri && mode === 'still') return;
    const context: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    const localPath: string = managedPersonaSlotPath(context.filesDir, uri);
    if (localPath.length === 0) throw new Error('分状态头像路径无效');
    const source: image.ImageSource = image.createImageSource(localPath);
    try {
      if (uri !== this.displayedStateUri) {
        const info: image.ImageInfo = await source.getImageInfo();
        if (!this.stateRequestIsCurrent(generation)) return;
        const targetPx: number = Math.max(96, Math.round(vp2px(this.medallionSize)));
        const size: AspectPreservingSize = computeAspectPreservingDecodeSize(info.size.width, info.size.height, targetPx);
        const first: image.PixelMap = await source.createPixelMap({
          index: 0,
          desiredSize: { width: size.width, height: size.height },
        });
        if (!this.stateRequestIsCurrent(generation)) {
          this.releaseAvatarFrame(first);
          return;
        }
        this.showStateFirstFrame(uri, first, size);
      }
      if (mode === 'still' || !this.stateRequestIsCurrent(generation)) return;

      const frameCount: number = await source.getFrameCount();
      if (frameCount <= 1 || !this.stateRequestIsCurrent(generation)) return;
      let delays: number[] = [];
      try { delays = await source.getDelayTimeList(); } catch (_e) {}
      let skipRest: boolean = immediateIdleBurst;
      while (this.stateRequestIsCurrent(generation)) {
        if (mode === 'idle' && !skipRest) {
          const restMs: number = computeNextMuseIdleRestMs(Math.random());
          if (!await this.waitForStateFrame(restMs, generation)) return;
        }
        skipRest = false;
        // 保留首帧，逐张预解码下一帧；一轮结束后显示首帧，并重新开始静息计时。
        for (let index: number = 1; index < frameCount && this.stateRequestIsCurrent(generation); index++) {
          const dueAt: number = Date.now() + normalizeGifFrameDelayMs(delays[index - 1] ?? 0);
          const frame: image.PixelMap = await source.createPixelMap({
            index,
            desiredSize: { width: this.stateDecodeSize.width, height: this.stateDecodeSize.height },
          });
          if (!await this.waitForStateFrame(dueAt - Date.now(), generation) || !this.stateRequestIsCurrent(generation)) {
            this.releaseAvatarFrame(frame);
            return;
          }
          this.showStateAnimationFrame(frame);
        }
        if (!await this.waitForStateFrame(normalizeGifFrameDelayMs(delays[frameCount - 1] ?? 0), generation)) return;
        if (!this.stateRequestIsCurrent(generation)) return;
        this.showStateAnimationFrame(null);
      }
    } finally {
      try { await source.release(); } catch (_e) {}
    }
  }

  private async runStateAvatarPlayback(): Promise<void> {
    if (!this.mounted || this.statePlaybackRunning || this.requestedStateUri.length === 0) return;
    this.statePlaybackRunning = true;
    const generation: number = this.stateLoadGeneration;
    try {
      await this.playStateAvatar(
        this.requestedStateUri, this.requestedStateMode, this.requestedImmediateIdleBurst, generation,
      );
    } catch (_e) {
      if (this.stateRequestIsCurrent(generation)) {
        if (this.displayedStateUri !== this.requestedStateUri) this.clearStateAvatarFrames();
        else this.showStateAnimationFrame(null);
        this.syncAnimationTimer();
      }
    } finally {
      this.statePlaybackRunning = false;
      // 槽位快速切换时等旧解码归还资源，只启动最后一个请求。
      if (generation !== this.stateLoadGeneration) this.runStateAvatarPlayback().catch((): void => {});
    }
  }

  private syncStateGifPlayback(immediateIdleBurst: boolean): void {
    if (!this.mounted) return;
    const resolution: PersonaStateAvatarResolution | null = this.activeStateAvatarResolution();
    const uri: string = resolution?.entry.uri ?? '';
    const mode: StateAvatarPlaybackMode = this.isFrozen() || uri.length === 0 ? 'still'
      : shouldUseMuseIdleRhythm(this.effectiveActivity(), this.effectiveMood()) ? 'idle' : 'loop';
    if (uri === this.requestedStateUri && mode === this.requestedStateMode && !immediateIdleBurst) return;
    this.requestedStateUri = uri;
    this.requestedStateMode = mode;
    this.requestedImmediateIdleBurst = immediateIdleBurst;
    this.stateLoadGeneration += 1;
    this.cancelStateDelay();
    if (mode === 'still') this.clearStateCrossfade();
    if (uri.length === 0) {
      this.clearStateAvatarFrames();
      this.syncAnimationTimer();
      return;
    }
    if (mode === 'still' || uri === this.displayedStateUri) this.showStateAnimationFrame(null);
    this.runStateAvatarPlayback().catch((): void => {});
  }

  onAnimationGateChanged(): void {
    this.syncAnimationTimer();
    this.syncStateGifPlayback(false);
    this.redrawCanvas();
  }

  onMoodChanged(): void {
    this.redrawCanvas();
    this.syncAnimationTimer();
    this.syncStateGifPlayback(false);
  }

  onStateAvatarSignalChanged(): void {
    this.syncAnimationTimer();
    this.syncStateGifPlayback(false);
    this.redrawCanvas();
  }

  onStateAvatarPreviewTrigger(): void {
    this.syncStateGifPlayback(true);
  }

  onAvatarUriChanged(): void {
    this.syncStaticAvatarCacheAsync();
    this.reloadSpriteSheetAsync();
    this.syncAnimationTimer();
    this.syncStateGifPlayback(false);
  }

  aboutToAppear(): void {
    this.mounted = true;
    this.syncStaticAvatarCacheAsync();
    this.reloadSpriteSheetAsync();
    this.syncAnimationTimer();
    this.syncStateGifPlayback(false);
  }

  aboutToDisappear(): void {
    this.mounted = false;
    this.canvasReady = false;
    this.stopTimer();
    this.cancelStateDelay();
    this.requestedStateUri = '';
    this.spriteGeneration += 1;
    this.staticLoadGeneration += 1;
    this.stateLoadGeneration += 1;
    this.releaseSpriteFrames();
    this.clearStateAvatarFrames();
  }

  private cachedStaticAvatarPixelMap(): image.PixelMap | null {
    const uri: string = this.activeAvatarUri();
    if (uri.length === 0) return null;
    if (staticAvatarCache.uri === uri && staticAvatarCache.pixelMap !== null) {
      return staticAvatarCache.pixelMap;
    }
    return null;
  }

  private syncStaticAvatarCacheAsync(): void {
    const gen: number = ++this.staticLoadGeneration;
    const isPreview: boolean = this.previewPreset.length > 0 || this.customAvatarUri.trim().length > 0;
    const uri: string = this.avatarSpriteStore || isPreview ? '' : this.avatarUriStore.trim();
    if (uri.length === 0) {
      this.staticAvatarReady = false;
      return;
    }
    if (staticAvatarCache.uri === uri && staticAvatarCache.pixelMap !== null) {
      this.staticAvatarReady = true;
      return;
    }
    this.staticAvatarReady = false;
    this.decodeImageSource(uri).then(async (source: image.ImageSource | null): Promise<void> => {
      if (source === null) return;
      try {
        const pm: image.PixelMap = await source.createPixelMap();
        if (!this.mounted || gen !== this.staticLoadGeneration || this.avatarUriStore.trim() !== uri) {
          try { await pm.release(); } catch (_e) {}
          return;
        }
        const prev: image.PixelMap | null = staticAvatarCache.pixelMap;
        staticAvatarCache.uri = uri;
        staticAvatarCache.pixelMap = pm;
        if (prev !== null && prev !== pm) {
          try { prev.release().catch((): void => {}); } catch (_e) {}
        }
        this.staticAvatarReady = true;
      } finally {
        try { await source.release(); } catch (_e) {}
      }
    }).catch((): void => {});
  }

  private releaseSpriteFrames(): void {
    for (const pm of this.spritePixelMaps) {
      try { pm.release().catch((): void => {}); } catch (_e) {}
    }
    this.spritePixelMaps = [];
    this.spriteReady = false;
    this.loadedSpriteUri = '';
  }

  private async decodeImageSource(uri: string): Promise<image.ImageSource | null> {
    if (uri.startsWith('file://')) {
      return image.createImageSource(uri.substring('file://'.length));
    }
    if (uri.startsWith('/')) {
      return image.createImageSource(uri);
    }
    if (uri.startsWith('http://') || uri.startsWith('https://')) {
      const req: http.HttpRequest = http.createHttp();
      try {
        const res: http.HttpResponse = await req.request(uri, {
          method: http.RequestMethod.GET,
          expectDataType: http.HttpDataType.ARRAY_BUFFER,
          connectTimeout: 8000,
          readTimeout: 12000,
          maxLimit: 10 * 1024 * 1024,
        });
        if (res.responseCode >= 200 && res.responseCode < 300 && res.result instanceof ArrayBuffer) {
          return image.createImageSource(res.result as ArrayBuffer);
        }
      } finally {
        req.destroy();
      }
    }
    try {
      if (fileIo.accessSync(uri)) return image.createImageSource(uri);
    } catch (_e) {}
    return null;
  }

  private reloadSpriteSheetAsync(): void {
    if (!this.mounted) return;
    const sprite: boolean = this.previewPreset.length > 0 ? this.previewSpriteSheet : this.avatarSpriteStore;
    const uri: string = sprite ? this.activeAvatarUri() : '';
    if (uri.length === 0) {
      this.spriteGeneration++;
      this.releaseSpriteFrames();
      return;
    }
    if (uri === this.loadedSpriteUri) return;
    const gen: number = ++this.spriteGeneration;
    this.releaseSpriteFrames();
    this.loadedSpriteUri = uri;
    this.loadSpriteFramesForUri(uri, gen).catch((): void => {});
  }

  private async loadSpriteFramesForUri(uri: string, gen: number): Promise<void> {
    const source: image.ImageSource | null = await this.decodeImageSource(uri);
    if (source === null) return;
    const frames: image.PixelMap[] = [];
    let installed: boolean = false;
    try {
      const info: image.ImageInfo = await source.getImageInfo();
      const spec: SpriteSheetLayoutSpec = detectPersonaSpriteSheetLayout(info.size.width, info.size.height);
      if (spec.kind !== 'quad4x4' || gen !== this.spriteGeneration) return;
      for (const moodKey of SPRITE_MODES) {
        for (let f: number = 0; f < 4; f++) {
          if (gen !== this.spriteGeneration) return;
          const region: SpriteSheetRegion = spriteSheetRegionForMoodFrame(spec, moodKey, f);
          const pm: image.PixelMap = await source.createPixelMap({
            desiredRegion: {
              size: { width: region.width, height: region.height },
              x: region.x,
              y: region.y,
            },
          });
          frames.push(pm);
        }
      }
      if (gen !== this.spriteGeneration) return;
      this.spritePixelMaps = frames;
      installed = true;
      this.spriteReady = true;
      this.syncAnimationTimer();
    } finally {
      if (!installed) {
        for (const pm of frames) {
          try { await pm.release(); } catch (_e) {}
        }
      }
      try { await source.release(); } catch (_e) {}
    }
  }

  private currentSpritePixelMap(): image.PixelMap | null {
    if (!this.spriteReady || this.spritePixelMaps.length < 16) return null;
    const m: AmberPersonaMood = this.effectiveMood();
    const row: number = m === 'running' ? 1 : m === 'needs_input' ? 2 : m === 'blocked' ? 3 : 0;
    const col: number = this.isFrozen() ? 0 : (this.frameIndex % 4);
    return this.spritePixelMaps[row * 4 + col] ?? null;
  }

  private redrawCanvas(): void {
    if (!this.canvasReady || !this.usesBuiltInCanvas()) return;
    const size: number = Math.max(16, this.medallionSize - 8);
    const ctx: CanvasRenderingContext2D = this.canvasCtx;
    ctx.clearRect(0, 0, size, size);

    const m: AmberPersonaMood = this.effectiveMood();
    const kf: number = this.isFrozen() ? 0 : (this.frameIndex % PERSONA_KEYFRAME_COUNT);
    const tint: string = m === 'blocked' ? ERROR : this.accentColorStore;
    const cx: number = size * 0.5;
    const cy: number = size * 0.54;
    const bob: number = m === 'running'
      ? (kf === 1 ? -1.8 : kf === 2 ? -2.4 : kf === 3 ? -1.0 : 0)
      : (kf === 1 ? -0.6 : kf === 2 ? -0.9 : kf === 3 ? -0.4 : 0);
    const shakeX: number = m === 'blocked' ? (kf === 1 ? -1.6 : kf === 3 ? 1.6 : 0) : 0;
    const blink: boolean = m === 'idle' && kf === 2;

    ctx.save();
    ctx.translate(cx + shakeX, cy + bob);

    if (this.canvasPreset() === 'crystal') {
      const r: number = size * 0.30;
      const rot: number = m === 'running' ? (kf * 0.14 - 0.18) : (kf === 1 ? 0.05 : kf === 3 ? -0.05 : 0);
      ctx.rotate(rot);
      ctx.fillStyle = tint;
      ctx.beginPath();
      ctx.moveTo(0, -r * 1.15);
      ctx.lineTo(r * 0.78, -r * 0.2);
      ctx.lineTo(r * 0.52, r * 0.92);
      ctx.lineTo(-r * 0.52, r * 0.92);
      ctx.lineTo(-r * 0.78, -r * 0.2);
      ctx.closePath();
      ctx.fill();

      ctx.strokeStyle = 'rgba(255,255,255,0.65)';
      ctx.lineWidth = 1.3;
      ctx.beginPath();
      ctx.moveTo(0, -r * 1.15);
      ctx.lineTo(0, r * 0.92);
      ctx.moveTo(-r * 0.78, -r * 0.2);
      ctx.lineTo(r * 0.78, -r * 0.2);
      ctx.stroke();

      if (m === 'needs_input' || m === 'running') {
        ctx.fillStyle = '#FFFFFF';
        const orbY: number = -r * 0.48;
        ctx.beginPath();
        ctx.arc(0, orbY, kf % 2 === 0 ? 2.4 : 3.2, 0, Math.PI * 2);
        ctx.fill();
      }
      ctx.restore();
      return;
    }

    // 灵狐轮廓（4 态 × 4 关键帧）
    const r: number = size * 0.27;
    const tilt: number = m === 'needs_input' ? (kf === 1 || kf === 2 ? -0.09 : 0.03) : 0;
    ctx.rotate(tilt);

    const earLift: number = kf === 1 ? -1.4 : kf === 2 ? -2.0 : 0;
    ctx.fillStyle = tint;
    ctx.beginPath();
    ctx.moveTo(-r * 0.85, -r * 0.1);
    ctx.lineTo(-r * 1.05, -r * 1.15 + earLift);
    ctx.lineTo(-r * 0.2, -r * 0.65);
    ctx.closePath();
    ctx.fill();

    ctx.beginPath();
    ctx.moveTo(r * 0.85, -r * 0.1);
    ctx.lineTo(r * 1.05, -r * 1.15 + (m === 'needs_input' ? -earLift : earLift));
    ctx.lineTo(r * 0.2, -r * 0.65);
    ctx.closePath();
    ctx.fill();

    ctx.beginPath();
    ctx.moveTo(0, -r * 0.8);
    ctx.quadraticCurveTo(r * 1.15, -r * 0.3, r * 0.78, r * 0.55);
    ctx.lineTo(0, r * 0.96);
    ctx.lineTo(-r * 0.78, r * 0.55);
    ctx.quadraticCurveTo(-r * 1.15, -r * 0.3, 0, -r * 0.8);
    ctx.fill();

    ctx.fillStyle = 'rgba(255,255,255,0.82)';
    ctx.beginPath();
    ctx.moveTo(-r * 0.55, r * 0.25);
    ctx.lineTo(0, r * 0.94);
    ctx.lineTo(r * 0.55, r * 0.25);
    ctx.quadraticCurveTo(0, r * 0.45, -r * 0.55, r * 0.25);
    ctx.fill();

    ctx.strokeStyle = INK;
    ctx.fillStyle = INK;
    ctx.lineWidth = 1.6;
    const eyeY: number = -r * 0.05;
    const eyeX: number = r * 0.36;
    if (m === 'blocked') {
      ctx.beginPath();
      ctx.moveTo(-eyeX - 2.2, eyeY - 2.2); ctx.lineTo(-eyeX + 2.2, eyeY + 2.2);
      ctx.moveTo(-eyeX + 2.2, eyeY - 2.2); ctx.lineTo(-eyeX - 2.2, eyeY + 2.2);
      ctx.moveTo(eyeX - 2.2, eyeY - 2.2); ctx.lineTo(eyeX + 2.2, eyeY + 2.2);
      ctx.moveTo(eyeX + 2.2, eyeY - 2.2); ctx.lineTo(eyeX - 2.2, eyeY + 2.2);
      ctx.stroke();
    } else if (blink) {
      ctx.beginPath();
      ctx.moveTo(-eyeX - 2.5, eyeY); ctx.lineTo(-eyeX + 2.5, eyeY);
      ctx.moveTo(eyeX - 2.5, eyeY); ctx.lineTo(eyeX + 2.5, eyeY);
      ctx.stroke();
    } else {
      ctx.beginPath();
      ctx.arc(-eyeX, eyeY, m === 'running' ? 2.4 : 2.1, 0, Math.PI * 2);
      ctx.arc(eyeX, eyeY, m === 'running' ? 2.4 : 2.1, 0, Math.PI * 2);
      ctx.fill();
    }

    ctx.fillStyle = INK;
    ctx.beginPath();
    ctx.arc(0, r * 0.42, 1.8, 0, Math.PI * 2);
    ctx.fill();

    ctx.restore();
  }

  private coreInitial(): string {
    const trimmed: string = this.displayName.trim();
    if (trimmed.length === 0) return 'A';
    return Array.from(trimmed)[0].toUpperCase();
  }

  @Builder
  private StateGifAvatarLayer(): void {
    Stack({ alignContent: Alignment.Center }) {
      if (this.fadingStateAvatarFrame() !== null) {
        Image(this.fadingStateAvatarFrame()!)
          .width(this.medallionSize - 6)
          .height(this.medallionSize - 6)
          .objectFit(ImageFit.Cover)
          .syncLoad(true)
      }
      Image(this.visibleStateAvatarFrame()!)
        .width(this.medallionSize - 6)
        .height(this.medallionSize - 6)
        .objectFit(ImageFit.Cover)
        .syncLoad(true)
        .opacity(this.stateLayerOpacity)
    }
    .width(this.medallionSize - 6)
    .height(this.medallionSize - 6)
    .borderRadius(999)
    .clip(true)
  }

  build(): void {
    Stack({ alignContent: Alignment.Center }) {
      if (this.effectiveMood() === 'running' || this.effectiveMood() === 'needs_input' || this.effectiveMood() === 'blocked') {
        Column()
          .width(this.medallionSize + 8)
          .height(this.medallionSize + 8)
          .borderRadius(999)
          .border({ width: 1.25, color: accentEdge(this.haloTint()) })
          .backgroundColor(accentSoftBg(this.haloTint()))
          .scale({ x: this.pulseScale, y: this.pulseScale })
          .opacity(this.pulseOpacity)
          .transition(TransitionEffect.OPACITY.animation({ duration: 260, curve: Curve.EaseInOut }))
      }

      Stack({ alignContent: Alignment.Center }) {
        if (this.visibleStateAvatarFrame() !== null) {
          this.StateGifAvatarLayer()
        } else if (this.activeAvatarUri().length > 0 && this.currentSpritePixelMap() !== null) {
          Image(this.currentSpritePixelMap()!)
            .width(this.medallionSize - 6)
            .height(this.medallionSize - 6)
            .borderRadius(999)
            .objectFit(ImageFit.Cover)
            .syncLoad(true)
        } else if (this.activeAvatarUri().length > 0 && this.staticAvatarReady && this.cachedStaticAvatarPixelMap() !== null) {
          Image(this.cachedStaticAvatarPixelMap()!)
            .width(this.medallionSize - 6)
            .height(this.medallionSize - 6)
            .borderRadius(999)
            .objectFit(ImageFit.Cover)
            .syncLoad(true)
        } else if (this.activeAvatarUri().length > 0) {
          Image(this.activeAvatarUri())
            .width(this.medallionSize - 6)
            .height(this.medallionSize - 6)
            .borderRadius(999)
            .objectFit(ImageFit.Cover)
            .syncLoad(true)
        } else {
          Column()
            .width(this.medallionSize - 8)
            .height(this.medallionSize - 8)
            .borderRadius(999)
            .linearGradient({
              angle: 135,
              colors: this.isDefault
                ? [[SURFACE, 0], [SURFACE2, 0.55], [accentSoftBg(this.haloTint()), 1]]
                : [[accentSoftBg(this.haloTint()), 0], [this.haloTint(), 1]],
            })

          if (this.usesBuiltInCanvas()) {
            Canvas(this.canvasCtx)
              .width(this.medallionSize - 8)
              .height(this.medallionSize - 8)
              .onReady((): void => {
                this.canvasReady = true;
                this.redrawCanvas();
              })
          } else if (this.isDefault && this.effectivePreset() === 'muse') {
            Column()
              .width(this.medallionSize * 0.44)
              .height(this.medallionSize * 0.44)
              .borderRadius(999)
              .border({ width: 1.5, color: this.haloTint() })
              .opacity(0.6)
            Text(this.coreInitial())
              .fontSize(Math.round(this.medallionSize * 0.34))
              .fontWeight(FontWeight.Bold)
              .fontColor(INK)
          } else {
            Icon({
              name: this.presetIconName(),
              iconSize: Math.round(this.medallionSize * 0.42),
              color: this.isDefault ? INK2 : ACCENT_INK,
            })
          }
        }
      }
      .width(this.medallionSize)
      .height(this.medallionSize)
      .borderRadius(999)
      .backgroundColor(this.appBackgrounded ? BG_GLASS : SURFACE)
      .backgroundBlurStyle(
        this.appBackgrounded ? BlurStyle.NONE : BlurStyle.Thin,
        { colorMode: ThemeColorMode.SYSTEM, adaptiveColor: AdaptiveColor.DEFAULT, scale: 0.6 },
      )
      .border({
        width: 1.5,
        color: this.ringStrokeColor(),
      })
      .shadow({ radius: 14, color: HOME_GLASS_SHADOW, offsetY: 4 })
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width(this.medallionSize + 8)
    .height(this.medallionSize + 8)
  }
}

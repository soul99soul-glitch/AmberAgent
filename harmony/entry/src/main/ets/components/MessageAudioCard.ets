// MessageAudioCard — 时间线音频附件内联播放卡片（API 12 @kit.MediaKit AVPlayer）
// 懒创建播放器（仅点击播放时初始化），页面销毁时释放资源；缺文件/坏 blob 温和占位不崩溃。

import { fileIo } from '@kit.CoreFileKit';
import { media } from '@kit.MediaKit';
import { audio } from '@kit.AudioKit';
import { util } from '@kit.ArkTS';
import type { BusinessError } from '@kit.BasicServicesKit';
import type { JsonObject } from '@amber/chat-domain';
import {
  CHAT_BLOB_MISSING_METADATA_KEY, CHAT_BLOB_MISSING_URL,
  formatDurationClock, formatMediaFileSize, mediaPartDurationSeconds,
  mediaPartFileSizeBytes, stripDataUrlPrefix,
} from '@amber/chat-domain';
import { ACCENT, BG, INK, INK3, LINE, META, SURFACE2 } from '../design/tokens.ets';
import { FONT_MONO, FONT_SANS } from '../design/fonts.ets';
import { ContentAttachmentChip, urlBasename } from './ContentAttachmentChip.ets';

@Component
export struct MessageAudioCard {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @Prop @Watch('onUrlChange') url: string = '';
  @Prop fileName: string = '';
  @Prop mime: string = 'audio/mpeg';
  @Prop metadata: JsonObject | null = null;
  @State private playing: boolean = false;
  @State private preparing: boolean = false;
  @State private currentMs: number = 0;
  @State private durationMs: number = 0;
  @State private unavailable: boolean = false;
  private alive: boolean = true;
  private playbackGeneration: number = 0;
  private avPlayer: media.AVPlayer | null = null;
  private openedFile: fileIo.File | null = null;
  private tempFilePath: string = '';

  private label(): string {
    if (this.fileName.trim().length > 0) return this.fileName.trim();
    const base: string = urlBasename(this.url);
    return base.length > 0 ? base : '音频';
  }

  private isMarkedMissing(): boolean {
    if (this.url.length === 0 || this.url === CHAT_BLOB_MISSING_URL) return true;
    if (this.metadata !== null && this.metadata[CHAT_BLOB_MISSING_METADATA_KEY] === true) return true;
    return this.unavailable;
  }

  private checkLocalAvailability(): void {
    this.unavailable = false;
    const metaDur: number | null = mediaPartDurationSeconds(this.metadata);
    if (metaDur !== null && metaDur > 0) {
      this.durationMs = Math.round(metaDur * 1000);
    }
    if (!this.url.startsWith('file:///')) return;
    try {
      const localPath: string = this.url.substring('file://'.length);
      if (!fileIo.accessSync(localPath)) {
        this.unavailable = true;
      }
    } catch (_e) {
      this.unavailable = true;
    }
  }

  private progressRatio(): number {
    if (this.durationMs <= 0) return 0;
    const ratio: number = this.currentMs / this.durationMs;
    return Math.max(0, Math.min(1, ratio));
  }

  private timeLabel(): string {
    const totalSec: number = this.durationMs > 0 ? this.durationMs / 1000 : 0;
    const curSec: number = this.currentMs > 0 ? this.currentMs / 1000 : 0;
    const totalText: string = totalSec > 0 ? formatDurationClock(totalSec) : '';
    const sizeText: string = formatMediaFileSize(mediaPartFileSizeBytes(this.url, this.metadata));
    if (this.playing || this.currentMs > 0) {
      const curText: string = curSec > 0 ? formatDurationClock(curSec) : '0:00';
      return totalText.length > 0 ? `${curText} / ${totalText}` : curText;
    }
    const parts: string[] = [];
    if (totalText.length > 0) parts.push(totalText);
    if (sizeText.length > 0) parts.push(sizeText);
    if (parts.length > 0) return parts.join(' · ');
    return this.mime.length > 0 ? this.mime : 'audio/mpeg';
  }

  private onUrlChange(): void {
    this.releasePlayer();
    this.currentMs = 0;
    this.durationMs = 0;
    this.checkLocalAvailability();
  }

  aboutToAppear(): void {
    this.alive = true;
    this.checkLocalAvailability();
  }

  aboutToDisappear(): void {
    this.alive = false;
    this.releasePlayer();
  }

  private closeOpenedFile(): void {
    if (this.openedFile !== null) {
      try { fileIo.closeSync(this.openedFile); } catch (_e) { /* ignore */ }
      this.openedFile = null;
    }
    if (this.tempFilePath.length > 0) {
      try { fileIo.unlinkSync(this.tempFilePath); } catch (_e) { /* ignore */ }
      this.tempFilePath = '';
    }
  }

  private releasePlayer(): void {
    this.playbackGeneration++;
    const player: media.AVPlayer | null = this.avPlayer;
    this.avPlayer = null;
    this.playing = false;
    this.preparing = false;
    if (player !== null) {
      player.release().catch((): void => {});
    }
    this.closeOpenedFile();
  }

  private writeDataUrlToTempFile(url: string): string {
    const parsed = stripDataUrlPrefix(url);
    if (parsed === null) throw new Error('无效音频数据');
    const bytes: Uint8Array = new util.Base64Helper().decodeSync(parsed.base64);
    const ctx: Context | undefined = AppStorage.get<Context>('abilityContext');
    const baseDir: string = ctx !== undefined ? ctx.cacheDir : '/data/storage/el2/base/cache';
    const ext: string = this.mime.includes('wav') ? 'wav' : (this.mime.includes('m4a') || this.mime.includes('mp4') ? 'm4a' : 'mp3');
    const path: string = `${baseDir}/amber-audio-${Date.now()}-${Math.floor(Math.random() * 100000)}.${ext}`;
    const file: fileIo.File = fileIo.openSync(
      path,
      fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC,
    );
    this.tempFilePath = path;
    try {
      const buf: ArrayBuffer = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength) as ArrayBuffer;
      if (fileIo.writeSync(file.fd, buf) !== buf.byteLength) throw new Error('音频写入不完整');
    } finally {
      fileIo.closeSync(file);
    }
    return path;
  }

  private async togglePlayback(): Promise<void> {
    if (this.isMarkedMissing() || this.preparing) return;
    if (this.avPlayer !== null) {
      const state: string = this.avPlayer.state;
      if (state === 'playing') {
        await this.avPlayer.pause();
        return;
      }
      if (state === 'paused' || state === 'prepared' || state === 'completed') {
        if (state === 'completed') this.currentMs = 0;
        await this.avPlayer.play();
        return;
      }
      this.releasePlayer();
    }
    this.preparing = true;
    // 换源或离开页面时，迟到的创建结果和回调只属于原播放器。
    const generation: number = this.playbackGeneration;
    const current = (): boolean => this.alive && generation === this.playbackGeneration;
    try {
      const player: media.AVPlayer = await media.createAVPlayer();
      if (!current()) {
        await player.release();
        return;
      }
      this.avPlayer = player;
      player.on('durationUpdate', (dur: number): void => {
        if (current() && dur > 0) this.durationMs = dur;
      });
      player.on('timeUpdate', (time: number): void => {
        if (current() && time >= 0) this.currentMs = time;
      });
      player.on('stateChange', (state: media.AVPlayerState): void => {
        if (!current()) return;
        if (state === 'initialized') {
          player.audioRendererInfo = {
            usage: audio.StreamUsage.STREAM_USAGE_MEDIA,
            rendererFlags: 0,
          };
          player.prepare().catch((): void => {
            if (current()) {
              this.unavailable = true;
              this.releasePlayer();
            }
          });
        } else if (state === 'prepared') {
          this.preparing = false;
          if (player.duration > 0) this.durationMs = player.duration;
          player.play().catch((): void => {
            if (current()) this.releasePlayer();
          });
        } else if (state === 'playing') {
          this.preparing = false;
          this.playing = true;
        } else if (state === 'paused') {
          this.playing = false;
        } else if (state === 'completed' || state === 'stopped') {
          this.playing = false;
          this.currentMs = 0;
        } else if (state === 'error') {
          this.preparing = false;
          this.playing = false;
          this.unavailable = true;
          this.releasePlayer();
        }
      });
      player.on('error', (_err: BusinessError): void => {
        if (!current()) return;
        this.preparing = false;
        this.playing = false;
        this.unavailable = true;
        this.releasePlayer();
      });

      if (this.url.startsWith('http://') || this.url.startsWith('https://')) {
        player.url = this.url;
      } else {
        const localPath: string = this.url.startsWith('data:')
          ? this.writeDataUrlToTempFile(this.url)
          : (this.url.startsWith('file:///') ? this.url.substring('file://'.length) : this.url);
        const file: fileIo.File = fileIo.openSync(localPath, fileIo.OpenMode.READ_ONLY);
        this.openedFile = file;
        const stat: fileIo.Stat = fileIo.statSync(file.fd);
        if (stat.size <= 0) {
          throw new Error('音频文件为空');
        }
        player.fdSrc = { fd: file.fd, offset: 0, length: stat.size };
      }
    } catch (_e) {
      if (!current()) return;
      this.unavailable = true;
      this.releasePlayer();
    }
  }

  build(): void {
    Column() {
      if (this.isMarkedMissing()) {
        ContentAttachmentChip({
          icon: '🎵',
          label: '音频文件已不可用',
          sublabel: this.label(),
        });
      } else {
        Row({ space: 10 }) {
          Row() {
            if (this.preparing) {
              LoadingProgress().width(18).height(18).color(this.accentColorStore);
            } else {
              Text(this.playing ? '⏸' : '▶')
                .fontSize(15)
                .fontColor(this.accentColorStore);
            }
          }
          .width(38).height(38)
          .borderRadius(19)
          .backgroundColor(BG)
          .border({ width: 1, color: this.accentColorStore })
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center);

          Column({ space: 4 }) {
            Row() {
              Text(this.label())
                .fontSize(META).fontColor(INK).fontFamily(FONT_SANS)
                .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                .layoutWeight(1);
              Text(this.timeLabel())
                .fontSize(11).fontColor(INK3).fontFamily(FONT_MONO)
                .margin({ left: 8 });
            }
            .width('100%')
            .alignItems(VerticalAlign.Center);

            Row() {
              Row()
                .width(`${Math.round(this.progressRatio() * 100)}%`)
                .height(3)
                .borderRadius(2)
                .backgroundColor(this.accentColorStore);
            }
            .width('100%')
            .height(3)
            .borderRadius(2)
            .backgroundColor(LINE);
          }
          .layoutWeight(1)
          .alignItems(HorizontalAlign.Start);
        }
        .width('100%')
        .constraintSize({ minHeight: 56 })
        .padding({ left: 10, right: 12, top: 8, bottom: 8 })
        .backgroundColor(SURFACE2)
        .borderRadius(10)
        .border({ width: 1, color: LINE })
        .alignItems(VerticalAlign.Center)
        .accessibilityGroup(true)
        .accessibilityText(`${this.label()}，音频，${this.playing ? '点击暂停' : '点击播放'}`)
        .priorityGesture(TapGesture().onAction((): void => {
          this.togglePlayback().catch((): void => {});
        }));
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
    .margin({ bottom: 4 });
  }
}

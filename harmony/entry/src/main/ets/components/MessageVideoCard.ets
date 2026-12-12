import { fileIo } from '@kit.CoreFileKit';
import type { JsonObject, JsonValue } from '@amber/chat-domain';
import {
  CHAT_BLOB_MISSING_METADATA_KEY, CHAT_BLOB_MISSING_URL,
  formatDurationClock, formatMediaFileSize, mediaPartDurationSeconds, mediaPartFileSizeBytes,
} from '@amber/chat-domain';
import { ACCENT, INK, INK3, LINE, META, SURFACE2 } from '../design/tokens.ets';
import { FONT_SANS } from '../design/fonts.ets';
import { ContentAttachmentChip, urlBasename } from './ContentAttachmentChip.ets';
import { cachedMediaUrl, cachedMediaUrlIfPresent } from '../platform_impl/MediaCache.ets';

/** Lazy inline video: a bounded tap-to-play card instead of an eager player per history row. */
@Component
export struct MessageVideoCard {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @Prop @Watch('onUrlChange') url: string = '';
  @Prop mime: string = 'video/mp4';
  @Prop metadata: JsonObject | null = null;
  @State private playing: boolean = false;
  @State private preparing: boolean = false;
  @State private src: string = '';
  @State private failed: boolean = false;
  @State private missingLocalFile: boolean = false;
  private alive: boolean = true;

  private metaString(key: string): string {
    if (this.metadata === null) return '';
    const v: JsonValue | undefined = this.metadata[key];
    return typeof v === 'string' ? v.trim() : '';
  }

  private label(): string {
    const metaName: string = this.metaString('fileName');
    if (metaName.length > 0) return metaName;
    const name: string = urlBasename(this.url);
    return name.length > 0 ? name : '视频';
  }

  private thumbnailUrl(): string {
    const thumb: string = this.metaString('thumbnailPath');
    if (thumb.length === 0) return '';
    if (thumb.startsWith('file:///')) {
      try {
        const localPath: string = thumb.substring('file://'.length);
        if (!fileIo.accessSync(localPath)) return '';
      } catch (_e) {
        return '';
      }
    }
    return thumb;
  }

  private subtitle(): string {
    const parts: string[] = [];
    const dur: number | null = mediaPartDurationSeconds(this.metadata);
    if (dur !== null) {
      const clock: string = formatDurationClock(dur);
      if (clock.length > 0) parts.push(clock);
    }
    const size: number | null = mediaPartFileSizeBytes(this.url, this.metadata);
    const sizeText: string = formatMediaFileSize(size);
    if (sizeText.length > 0) parts.push(sizeText);
    if (parts.length > 0) return parts.join(' · ');
    return this.mime.length > 0 ? this.mime : 'video/mp4';
  }

  private isMarkedMissing(): boolean {
    if (this.url.length === 0 || this.url === CHAT_BLOB_MISSING_URL) return true;
    if (this.metadata !== null && this.metadata[CHAT_BLOB_MISSING_METADATA_KEY] === true) return true;
    return this.missingLocalFile;
  }

  private verifyLocalFile(): void {
    this.missingLocalFile = false;
    if (!this.url.startsWith('file:///')) return;
    try {
      const localPath: string = this.url.substring('file://'.length);
      if (!fileIo.accessSync(localPath)) {
        this.missingLocalFile = true;
      }
    } catch (_e) {
      this.missingLocalFile = true;
    }
  }

  private onUrlChange(): void {
    this.playing = false;
    this.preparing = false;
    this.src = '';
    this.failed = false;
    this.verifyLocalFile();
  }

  aboutToAppear(): void {
    this.alive = true;
    this.preparing = false;
    this.verifyLocalFile();
  }

  aboutToDisappear(): void { this.alive = false; }

  private async prepareAndPlay(): Promise<void> {
    if (this.preparing || this.playing || this.isMarkedMissing()) return;
    this.preparing = true;
    const known: string | null = await cachedMediaUrlIfPresent(this.url, 'video');
    if (!this.alive) { this.preparing = false; return; }
    this.preparing = false;
    this.playing = true;
    if (known !== null && known.length > 0) {
      this.src = known;
      return;
    }
    this.src = this.url;
    cachedMediaUrl(this.url, 'video').catch((): void => {});
  }

  build(): void {
    Column() {
      if (this.isMarkedMissing() || this.failed) {
        ContentAttachmentChip({
          icon: '🎬',
          label: '视频文件已不可用',
          sublabel: this.label(),
        });
      } else if (!this.playing) {
        if (this.preparing) {
          Row({ space: 8 }) {
            LoadingProgress().width(18).height(18).color(ACCENT);
            Text('正在准备视频…').fontSize(META).fontColor(INK3);
          }.width('100%').height(60).justifyContent(FlexAlign.Center)
            .backgroundColor(SURFACE2).borderRadius(10).border({ width: 1, color: LINE });
        } else {
          Row({ space: 10 }) {
            if (this.thumbnailUrl().length > 0) {
              Stack({ alignContent: Alignment.Center }) {
                Image(this.thumbnailUrl())
                  .width(56).height(44)
                  .objectFit(ImageFit.Cover)
                  .borderRadius(8);
                Text('▶')
                  .fontSize(13).fontColor('#FFFFFF')
                  .width(24).height(24).textAlign(TextAlign.Center)
                  .backgroundColor('#88000000').borderRadius(12);
              }
              .width(56).height(44);
            } else {
              Text('▶').fontSize(16).fontColor(ACCENT).width(36).height(36).textAlign(TextAlign.Center)
                .backgroundColor(Color.Transparent).borderRadius(18).border({ width: 1, color: ACCENT });
            }
            Column({ space: 2 }) {
              Text(this.label()).fontSize(META).fontColor(INK).width('100%')
                .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis }).fontFamily(FONT_SANS);
              Text(this.subtitle()).fontSize(META).fontColor(INK3).width('100%').maxLines(1);
            }.layoutWeight(1).alignItems(HorizontalAlign.Start);
            Text('播放').fontSize(META).fontColor(ACCENT).constraintSize({ minWidth: 44, minHeight: 44 })
              .textAlign(TextAlign.Center);
          }
          .width('100%').constraintSize({ minHeight: 60 }).padding({ left: 10, right: 6, top: 6, bottom: 6 })
          .backgroundColor(SURFACE2).borderRadius(10).border({ width: 1, color: LINE })
          .accessibilityGroup(true).accessibilityText(`${this.label()}，视频，点击播放`)
          .priorityGesture(TapGesture().onAction((): void => {
            this.prepareAndPlay().catch((): void => { this.preparing = false; });
          }));
        }
      } else {
        Column({ space: 4 }) {
          Video({ src: this.src.length > 0 ? this.src : this.url }).controls(true).autoPlay(true).loop(false)
            .width('100%').height(220).objectFit(ImageFit.Contain)
            .backgroundColor(Color.Black).borderRadius(10)
            .onError((): void => {
              if (this.src.length > 0 && this.src !== this.url) { this.src = this.url; return; }
              this.failed = true;
            });
          Row() {
            Text(this.label()).fontSize(META).fontColor(INK3).layoutWeight(1)
              .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis });
            Text(this.subtitle()).fontSize(META).fontColor(INK3).margin({ left: 8 });
          }.width('100%');
        }.width('100%').alignItems(HorizontalAlign.Start).margin({ bottom: 4 });
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
    .margin({ bottom: 4 });
  }
}

// ChatMediaMetadata — API 12 原生音视频元数据（时长）与视频首帧缩略图提取
// 使用 AVMetadataExtractor (API 11+) 与 AVImageGenerator (API 12+)，全程 canIUse + 容错降级。

import { fileIo } from '@kit.CoreFileKit';
import { image } from '@kit.ImageKit';
import { media } from '@kit.MediaKit';

export interface ExtractedMediaMetadata {
  durationSeconds?: number;
  thumbnailPath?: string;
}

const THUMB_SUBDIR: string = 'amberagent/chat-media/thumbs';

const openLocalReadOnly = (localPath: string): fileIo.File => {
  const clean: string = localPath.startsWith('file:///')
    ? localPath.substring('file://'.length)
    : localPath;
  return fileIo.openSync(clean, fileIo.OpenMode.READ_ONLY);
};

const extractDurationSeconds = async (localPath: string): Promise<number | undefined> => {
  if (!canIUse('SystemCapability.Multimedia.Media.AVMetadataExtractor')) return undefined;
  let file: fileIo.File | null = null;
  let extractor: media.AVMetadataExtractor | null = null;
  try {
    file = openLocalReadOnly(localPath);
    const stat: fileIo.Stat = fileIo.statSync(file.fd);
    if (stat.size <= 0) return undefined;
    extractor = await media.createAVMetadataExtractor();
    extractor.fdSrc = { fd: file.fd, offset: 0, length: stat.size };
    const meta: media.AVMetadata = await extractor.fetchMetadata();
    const rawDur: string | undefined = meta.duration;
    if (rawDur !== undefined && rawDur.trim().length > 0) {
      const ms: number = Number(rawDur.trim());
      if (Number.isFinite(ms) && ms > 0) {
        return Math.round((ms / 1000) * 10) / 10;
      }
    }
  } catch (_e) {
    // 降级：元数据提取失败不阻断选片/选音
  } finally {
    if (extractor !== null) {
      await extractor.release().catch((): void => {});
    }
    if (file !== null) {
      try { fileIo.closeSync(file); } catch (_e) { /* ignore */ }
    }
  }
  return undefined;
};

const extractVideoThumbnail = async (localPath: string, filesDir: string): Promise<string | undefined> => {
  if (!canIUse('SystemCapability.Multimedia.Media.AVImageGenerator')) return undefined;
  let file: fileIo.File | null = null;
  let generator: media.AVImageGenerator | null = null;
  let pixelMap: image.PixelMap | null = null;
  let packer: image.ImagePacker | null = null;
  let outFile: fileIo.File | null = null;
  try {
    file = openLocalReadOnly(localPath);
    const stat: fileIo.Stat = fileIo.statSync(file.fd);
    if (stat.size <= 0) return undefined;
    generator = await media.createAVImageGenerator();
    generator.fdSrc = { fd: file.fd, offset: 0, length: stat.size };
    const param: media.PixelMapParams = { width: 320, height: 320 };
    pixelMap = await generator.fetchFrameByTime(
      0,
      media.AVImageQueryOptions.AV_IMAGE_QUERY_NEXT_SYNC,
      param,
    );
    packer = image.createImagePacker();
    // packToData 从 API 13 才可用，API 12 使用 PixelMap 的 packing 重载。
    const packed: ArrayBuffer = await packer.packing(pixelMap, { format: 'image/jpeg', quality: 78 });
    if (packed.byteLength <= 0) return undefined;
    const thumbDir: string = `${filesDir}/${THUMB_SUBDIR}`;
    try { fileIo.mkdirSync(thumbDir, true); } catch (_e) { /* exists */ }
    const thumbPath: string = `${thumbDir}/thumb-${Date.now()}-${Math.floor(Math.random() * 1000000)}.jpg`;
    outFile = fileIo.openSync(
      thumbPath,
      fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC,
    );
    fileIo.writeSync(outFile.fd, packed);
    fileIo.closeSync(outFile);
    outFile = null;
    return `file://${thumbPath}`;
  } catch (_e) {
    // 降级：缩略图提取失败不阻断视频导入
  } finally {
    if (outFile !== null) {
      try { fileIo.closeSync(outFile); } catch (_e) { /* ignore */ }
    }
    if (packer !== null) {
      await packer.release().catch((): void => {});
    }
    if (pixelMap !== null) {
      await pixelMap.release().catch((): void => {});
    }
    if (generator !== null) {
      await generator.release().catch((): void => {});
    }
    if (file !== null) {
      try { fileIo.closeSync(file); } catch (_e) { /* ignore */ }
    }
  }
  return undefined;
};

export const extractMediaMetadata = async (
  localPath: string,
  kind: 'video' | 'audio',
  filesDir: string,
): Promise<ExtractedMediaMetadata> => {
  const out: ExtractedMediaMetadata = {};
  const durationSeconds: number | undefined = await extractDurationSeconds(localPath);
  if (durationSeconds !== undefined) out.durationSeconds = durationSeconds;
  if (kind === 'video' && filesDir.length > 0) {
    const thumbnailPath: string | undefined = await extractVideoThumbnail(localPath, filesDir);
    if (thumbnailPath !== undefined) out.thumbnailPath = thumbnailPath;
  }
  return out;
};

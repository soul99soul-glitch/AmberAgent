// PersonaAvatarFileStore — 本机沙盒分状态 GIF / 动图 / 静图导入、帧元数据读取与旧文件清理
// 严格仅写本机应用沙盒（filesDir），绝不上传云端。

import { fileIo } from '@kit.CoreFileKit';
import { image } from '@kit.ImageKit';
import type {
  DetectedImageFileType,
  PersonaAvatarSlotKey,
  PersonaStateAvatarEntry,
} from '@amber/chat-domain';
import {
  computeGifCycleDurationMs,
  detectImageFileTypeFromHeader,
  detectImageFileTypeFromName,
} from '@amber/chat-domain';

const MANAGED_SLOT_PREFIX: string = 'persona_state_';

const extractDisplayFileName = (sourceUri: string, ext: string, slot: PersonaAvatarSlotKey): string => {
  try {
    const decoded: string = decodeURIComponent(sourceUri);
    const stripped: string = decoded.split('?')[0].split('#')[0];
    const idx: number = stripped.lastIndexOf('/');
    const base: string = idx >= 0 ? stripped.substring(idx + 1).trim() : stripped.trim();
    if (base.length > 0 && base.length <= 80) {
      return base;
    }
  } catch (_e) {
    // 忽略解码失败，使用默认文件名
  }
  return `${slot}.${ext}`;
};

const sniffHeaderType = (fd: number, sourceUri: string): DetectedImageFileType => {
  const buf: ArrayBuffer = new ArrayBuffer(16);
  const readBytes: number = fileIo.readSync(fd, buf, { offset: 0, length: buf.byteLength });
  if (readBytes > 0) {
    return detectImageFileTypeFromHeader(new Uint8Array(buf, 0, readBytes), sourceUri);
  }
  return detectImageFileTypeFromName(sourceUri);
};

interface DecodedSlotProbe {
  frameCount: number;
  cycleDurationMs: number;
}

const probeAnimatedImageMetadata = async (filePath: string, mimeType: string): Promise<DecodedSlotProbe> => {
  const source: image.ImageSource = image.createImageSource(filePath);
  try {
    await source.getImageInfo();
    if (mimeType !== 'image/gif' && mimeType !== 'image/webp') {
      return { frameCount: 1, cycleDurationMs: 0 };
    }
    const frameCount: number = await source.getFrameCount();
    if (frameCount <= 1) return { frameCount: 1, cycleDurationMs: 0 };
    let delays: number[] = [];
    try {
      delays = await source.getDelayTimeList();
    } catch (_e) {
      delays = [];
    }
    return {
      frameCount,
      cycleDurationMs: computeGifCycleDurationMs(delays, frameCount),
    };
  } finally {
    try { await source.release(); } catch (_e) {}
  }
};

/**
 * 将用户选中的 GIF / 动图 WebP / 静图复制到应用沙盒，保留真实扩展名与动画帧元数据。
 */
export const importPersonaStateAvatarToSandbox = async (
  filesDir: string,
  sourceUri: string,
  slot: PersonaAvatarSlotKey,
): Promise<PersonaStateAvatarEntry> => {
  const src: fileIo.File = fileIo.openSync(sourceUri, fileIo.OpenMode.READ_ONLY);
  let uri: string = '';
  try {
    const detected: DetectedImageFileType = sniffHeaderType(src.fd, sourceUri);
    const ts: number = Date.now();
    const destPath: string = `${filesDir}/${MANAGED_SLOT_PREFIX}${slot}_${ts}.${detected.ext}`;
    uri = `file://${destPath}`;
    fileIo.lseek(src.fd, 0);
    await fileIo.copyFile(src.fd, destPath);
    const probe: DecodedSlotProbe = await probeAnimatedImageMetadata(destPath, detected.mimeType);
    return {
      uri,
      fileName: extractDisplayFileName(sourceUri, detected.ext, slot),
      mimeType: detected.mimeType,
      frameCount: probe.frameCount,
      isAnimated: probe.frameCount > 1,
      cycleDurationMs: probe.cycleDurationMs,
      updatedAtMs: ts,
    };
  } catch (error) {
    deleteManagedPersonaSlotFile(filesDir, uri);
    throw error as Error;
  } finally {
    try { fileIo.closeSync(src.fd); } catch (_e) {}
  }
};

export const managedPersonaSlotPath = (filesDir: string, uri: string): string => {
  const prefix: string = `file://${filesDir}/`;
  if (!uri.startsWith(prefix)) return '';
  const name: string = uri.substring(prefix.length);
  if (!/^persona_state_(idle|working|handoff|searching)_\d+\.(gif|webp|png|jpg)$/.test(name)) return '';
  return `${filesDir}/${name}`;
};

export const deleteManagedPersonaSlotFile = (filesDir: string, uri: string): void => {
  const path: string = managedPersonaSlotPath(filesDir, uri);
  if (path.length === 0) return;
  try {
    if (fileIo.accessSync(path)) {
      fileIo.unlinkSync(path);
    }
  } catch (_e) {
    // 忽略清理失败
  }
};

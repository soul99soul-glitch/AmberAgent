// EntryImageEncoder — chat ImageEncoder Port 的 entry 实现
// Android 基准:ai/util/FileEncoder.kt:68-103
//   - data: 直通(提取 mime)
//   - http(s): 直通
//   - file:// → 读文件 + mime 猜测 + base64(带 data: 前缀)
//   - :97-99 — 任意失败(非 ImageEncodingException)统一包 ImageEncodingException(url, cause)
// 裁剪(PARITY_DEBT 登记):Android 对 file:// 统一压缩(compressAndEncode);
//   鸿蒙 MVP 不压缩,直接原样编码。
// 失败语义:读不到/编码失败即抛 ImageEncodingError(对齐 "image encoding failure
//   should fail",D-014 missingEncoder 同口径);vision fallback 分类器(D-071a)
//   凭此类型直 true。

import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { ImageEncodingError } from '@amber/chat-domain';

const MAX_INLINE_ENCODE_BYTES: number = 15 * 1024 * 1024;
const ENCODE_CHUNK_BYTES: number = 64 * 1024;

const mimeFromPath = (path: string): string => {
  const clean: string = path.split('?')[0].split('#')[0].toLowerCase();
  if (clean.endsWith('.png')) return 'image/png';
  if (clean.endsWith('.jpg') || clean.endsWith('.jpeg')) return 'image/jpeg';
  if (clean.endsWith('.gif')) return 'image/gif';
  if (clean.endsWith('.webp')) return 'image/webp';
  if (clean.endsWith('.heic')) return 'image/heic';
  if (clean.endsWith('.heif')) return 'image/heif';
  // Video
  if (clean.endsWith('.mp4') || clean.endsWith('.m4v')) return 'video/mp4';
  if (clean.endsWith('.mov')) return 'video/quicktime';
  if (clean.endsWith('.webm')) return 'video/webm';
  if (clean.endsWith('.mkv')) return 'video/x-matroska';
  if (clean.endsWith('.mpeg') || clean.endsWith('.mpg')) return 'video/mpeg';
  if (clean.endsWith('.3gp') || clean.endsWith('.3gpp')) return 'video/3gpp';
  if (clean.endsWith('.avi')) return 'video/x-msvideo';
  // Audio
  if (clean.endsWith('.mp3')) return 'audio/mpeg';
  if (clean.endsWith('.wav') || clean.endsWith('.wave')) return 'audio/wav';
  if (clean.endsWith('.m4a')) return 'audio/mp4';
  if (clean.endsWith('.aac')) return 'audio/aac';
  if (clean.endsWith('.ogg') || clean.endsWith('.oga') || clean.endsWith('.opus')) return 'audio/ogg';
  if (clean.endsWith('.flac')) return 'audio/flac';
  if (clean.endsWith('.weba')) return 'audio/webm';
  if (clean.endsWith('.amr')) return 'audio/amr';
  return 'image/png'; // 图片兜底保持兼容
};

const openFileReadOnly = (url: string): fileIo.File => {
  try {
    return fileIo.openSync(url, fileIo.OpenMode.READ_ONLY);
  } catch (err) {
    if (url.startsWith('file:///')) {
      return fileIo.openSync(url.substring('file://'.length), fileIo.OpenMode.READ_ONLY);
    }
    throw err instanceof Error ? err : new Error(String(err));
  }
};

const readLocalBytesBounded = (url: string): Uint8Array => {
  const file: fileIo.File = openFileReadOnly(url);
  try {
    const stat: fileIo.Stat = fileIo.statSync(file.fd);
    if (stat.size <= 0) {
      throw new Error(`File is empty: ${url}`);
    }
    if (stat.size > MAX_INLINE_ENCODE_BYTES) {
      throw new Error(`媒体文件超过 15 MB 编码上限: ${stat.size} bytes`);
    }
    const buf: ArrayBuffer = new ArrayBuffer(stat.size);
    const firstRead: number | undefined = fileIo.readSync(file.fd, buf, {
      offset: 0,
      length: stat.size,
    }) as number | undefined;
    if (typeof firstRead !== 'number' || firstRead >= stat.size) {
      return new Uint8Array(buf);
    }
    if (firstRead <= 0) throw new Error(`File read empty: ${url}`);
    const out: Uint8Array = new Uint8Array(stat.size);
    out.set(new Uint8Array(buf, 0, firstRead), 0);
    let offset: number = firstRead;
    const chunkBuf: ArrayBuffer = new ArrayBuffer(ENCODE_CHUNK_BYTES);
    while (offset < stat.size) {
      const want: number = Math.min(ENCODE_CHUNK_BYTES, stat.size - offset);
      const readLen: number | undefined = fileIo.readSync(file.fd, chunkBuf, {
        offset,
        length: want,
      }) as number | undefined;
      if (typeof readLen !== 'number' || readLen <= 0) break;
      out.set(new Uint8Array(chunkBuf, 0, readLen), offset);
      offset += readLen;
    }
    if (offset !== stat.size) throw new Error('媒体文件读取不完整');
    return out;
  } finally {
    fileIo.closeSync(file);
  }
};

// FileEncoder.kt:97-99 recoverCatching — 已是 ImageEncodingError 原样,否则包装
//   (inline 实现:arkts-no-any-unknown 不允许 unknown 参数的 helper)
export const encodeImageForChat = (url: string): string => {
  try {
    if (url.startsWith('data:') || url.startsWith('http://') || url.startsWith('https://')) {
      return url;
    }
    if (url.startsWith('file://') || url.startsWith('/')) {
      const bytes: Uint8Array = readLocalBytesBounded(url);
      const base64: string = new util.Base64Helper().encodeToStringSync(bytes);
      return `data:${mimeFromPath(url)};base64,${base64}`;
    }
    throw new Error(`unsupported image url scheme: ${url}`);
  } catch (e) {
    if (e instanceof ImageEncodingError) throw e;
    const cause: Error = e instanceof Error ? e : new Error(String(e));
    throw new ImageEncodingError(url, cause);
  }
};

// Claude/Google 请求体需要的详细形态(无前缀 base64 + mime)。
export interface EntryEncodedImage {
  mimeType: string;
  base64: string;
}

export const encodeImageDetailed = (url: string): EntryEncodedImage => {
  try {
    if (url.startsWith('data:')) {
      const mimeType: string = url.substring('data:'.length, url.indexOf(';'));
      const base64: string = url.substring(url.indexOf('base64,') + 'base64,'.length);
      return { mimeType, base64 };
    }
    if (url.startsWith('file://') || url.startsWith('/')) {
      const bytes: Uint8Array = readLocalBytesBounded(url);
      const base64: string = new util.Base64Helper().encodeToStringSync(bytes);
      return { mimeType: mimeFromPath(url), base64 };
    }
    throw new Error(`unsupported image url scheme for inline encoding: ${url}`);
  } catch (e) {
    if (e instanceof ImageEncodingError) throw e;
    const cause: Error = e instanceof Error ? e : new Error(String(e));
    throw new ImageEncodingError(url, cause);
  }
};

// 选图物化链路(D-038)已迁至 ImageCompress.ets(D-079b,物化即压缩);
//   本文件仅保留 encode 期 Port 实现。PD-007 残余登记:file:// 私有目录存储、
//   file:// encode 期压缩(鸿蒙压缩在物化点完成,encode 期 file:// 原样)。

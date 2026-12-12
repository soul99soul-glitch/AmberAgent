import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import type { EditSourceImage } from '../ImageGenTool.ets';

const MIME_BY_EXT: Record<string, string> = {};
MIME_BY_EXT.pdf = 'application/pdf';
MIME_BY_EXT.txt = 'text/plain';
MIME_BY_EXT.md = 'text/markdown';
MIME_BY_EXT.csv = 'text/csv';
MIME_BY_EXT.json = 'application/json';
MIME_BY_EXT.xml = 'application/xml';
MIME_BY_EXT.html = 'text/html';
MIME_BY_EXT.htm = 'text/html';
MIME_BY_EXT.yaml = 'text/yaml';
MIME_BY_EXT.yml = 'text/yaml';
MIME_BY_EXT.log = 'text/plain';
MIME_BY_EXT.doc = 'application/msword';
MIME_BY_EXT.epub = 'application/epub+zip';
MIME_BY_EXT.png = 'image/png';
MIME_BY_EXT.jpg = 'image/jpeg';
MIME_BY_EXT.jpeg = 'image/jpeg';
MIME_BY_EXT.gif = 'image/gif';
MIME_BY_EXT.webp = 'image/webp';
MIME_BY_EXT.heic = 'image/heic';
MIME_BY_EXT.heif = 'image/heif';
MIME_BY_EXT.bmp = 'image/bmp';
MIME_BY_EXT.svg = 'image/svg+xml';
MIME_BY_EXT.zip = 'application/zip';
MIME_BY_EXT.docx = 'application/vnd.openxmlformats-officedocument.wordprocessingml.document';
MIME_BY_EXT.xlsx = 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet';
MIME_BY_EXT.pptx = 'application/vnd.openxmlformats-officedocument.presentationml.presentation';
// 视频 MIME 映射
MIME_BY_EXT.mp4 = 'video/mp4';
MIME_BY_EXT.m4v = 'video/mp4';
MIME_BY_EXT.mov = 'video/quicktime';
MIME_BY_EXT.webm = 'video/webm';
MIME_BY_EXT.mkv = 'video/x-matroska';
MIME_BY_EXT.mpeg = 'video/mpeg';
MIME_BY_EXT.mpg = 'video/mpeg';
MIME_BY_EXT['3gp'] = 'video/3gpp';
MIME_BY_EXT['3gpp'] = 'video/3gpp';
MIME_BY_EXT.avi = 'video/x-msvideo';
MIME_BY_EXT.flv = 'video/x-flv';
MIME_BY_EXT.ts = 'video/mp2t';
// 音频 MIME 映射
MIME_BY_EXT.mp3 = 'audio/mpeg';
MIME_BY_EXT.wav = 'audio/wav';
MIME_BY_EXT.wave = 'audio/wav';
MIME_BY_EXT.m4a = 'audio/mp4';
MIME_BY_EXT.aac = 'audio/aac';
MIME_BY_EXT.ogg = 'audio/ogg';
MIME_BY_EXT.oga = 'audio/ogg';
MIME_BY_EXT.opus = 'audio/ogg';
MIME_BY_EXT.flac = 'audio/flac';
MIME_BY_EXT.weba = 'audio/webm';
MIME_BY_EXT.amr = 'audio/amr';
MIME_BY_EXT.wma = 'audio/x-ms-wma';
MIME_BY_EXT.aiff = 'audio/aiff';
MIME_BY_EXT.aif = 'audio/aiff';

const STREAM_CHUNK_BYTES: number = 64 * 1024;
export const DEFAULT_DOCUMENT_MAX_BYTES: number = 10 * 1024 * 1024;
export const DEFAULT_MEDIA_MAX_BYTES: number = 15 * 1024 * 1024;
const CHAT_MEDIA_SUBDIR: string = 'amberagent/chat-media';

export interface ImportedSandboxMedia {
  url: string;
  localPath: string;
  fileName: string;
  mime: string;
  fileSizeBytes: number;
}

export const mimeByName = (name: string): string => {
  const dot: number = name.lastIndexOf('.');
  if (dot < 0) return 'application/octet-stream';
  const ext: string = name.substring(dot + 1).toLowerCase();
  const mime: string | undefined = MIME_BY_EXT[ext];
  return mime !== undefined ? mime : 'application/octet-stream';
};

// generate_image edit 源格式白名单(gpt-image 编辑上传口径)
const isAllowedEditMime = (mime: string): boolean =>
  mime === 'image/png' || mime === 'image/jpeg' || mime === 'image/webp';

const editMimeExt = (mime: string): string =>
  mime === 'image/jpeg' ? 'jpg' : (mime === 'image/webp' ? 'webp' : 'png');

const openUriReadOnly = (uri: string): fileIo.File => {
  try {
    return fileIo.openSync(uri, fileIo.OpenMode.READ_ONLY);
  } catch (err) {
    if (uri.startsWith('file:///')) {
      return fileIo.openSync(uri.substring('file://'.length), fileIo.OpenMode.READ_ONLY);
    }
    throw err instanceof Error ? err : new Error(String(err));
  }
};

const formatMbLimit = (bytes: number): string => {
  const mb: number = bytes / (1024 * 1024);
  return (mb >= 10 ? mb.toFixed(1) : mb.toFixed(2)).replace(/\.?0+$/, '');
};

const sanitizeSandboxFileName = (fileName: string, fallbackExt: string): string => {
  const cleaned: string = fileName.replace(/[^A-Za-z0-9._\u4e00-\u9fff-]/g, '_').trim();
  const base: string = cleaned.length > 0 ? cleaned.slice(-64) : `media.${fallbackExt}`;
  return base.includes('.') ? base : `${base}.${fallbackExt}`;
};

const defaultExtForMime = (mime: string, kind: 'video' | 'audio'): string => {
  const clean: string = mime.toLowerCase().split(';')[0].trim();
  if (clean === 'video/quicktime') return 'mov';
  if (clean === 'video/webm') return 'webm';
  if (clean === 'video/mpeg') return 'mpeg';
  if (clean === 'video/3gpp') return '3gp';
  if (clean === 'audio/wav' || clean === 'audio/wave' || clean === 'audio/x-wav') return 'wav';
  if (clean === 'audio/mp4' || clean === 'audio/m4a') return 'm4a';
  if (clean === 'audio/aac') return 'aac';
  if (clean === 'audio/ogg') return 'ogg';
  if (clean === 'audio/flac') return 'flac';
  if (clean === 'audio/webm') return 'weba';
  return kind === 'video' ? 'mp4' : 'mp3';
};

export function readUriBytes(uri: string, maxBytes: number = DEFAULT_DOCUMENT_MAX_BYTES): Uint8Array {
  const MAX: number = maxBytes;
  const maxLabel: string = Math.round(MAX / (1024 * 1024)).toString();
  const file: fileIo.File = openUriReadOnly(uri);
  try {
    let declaredSize: number = 0;
    try {
      const st: fileIo.Stat = fileIo.statSync(file.fd);
      declaredSize = st.size;
    } catch (_statErr) {
      declaredSize = 0;
    }
    if (declaredSize > MAX) {
      throw new Error(`文件超过 ${maxLabel}MB: ${declaredSize} bytes`);
    }
    if (declaredSize > 0) {
      const buf: ArrayBuffer = new ArrayBuffer(declaredSize);
      const firstRead: number | undefined = fileIo.readSync(file.fd, buf, {
        offset: 0,
        length: declaredSize,
      }) as number | undefined;
      // 兼容测试 mock 未返回读字节数，或一次读满的快路径
      if (typeof firstRead !== 'number' || firstRead >= declaredSize) {
        return new Uint8Array(buf);
      }
      if (firstRead <= 0) throw new Error('文件读取不完整');
      const out: Uint8Array = new Uint8Array(declaredSize);
      out.set(new Uint8Array(buf, 0, firstRead), 0);
      let offset: number = firstRead;
      const chunkBuf: ArrayBuffer = new ArrayBuffer(STREAM_CHUNK_BYTES);
      while (offset < declaredSize) {
        const want: number = Math.min(STREAM_CHUNK_BYTES, declaredSize - offset);
        const readLen: number | undefined = fileIo.readSync(file.fd, chunkBuf, {
          offset,
          length: want,
        }) as number | undefined;
        if (typeof readLen !== 'number' || readLen <= 0) break;
        out.set(new Uint8Array(chunkBuf, 0, readLen), offset);
        offset += readLen;
      }
      if (offset !== declaredSize) throw new Error('文件读取不完整');
      return out;
    }
    // 虚拟/云盘 URI 有时 stat.size === 0，按分块循环读至 EOF
    const chunks: Uint8Array[] = [];
    let total: number = 0;
    let offset: number = 0;
    while (true) {
      const chunkBuf: ArrayBuffer = new ArrayBuffer(STREAM_CHUNK_BYTES);
      const readLen: number | undefined = fileIo.readSync(file.fd, chunkBuf, {
        offset,
        length: STREAM_CHUNK_BYTES,
      }) as number | undefined;
      if (typeof readLen !== 'number' || readLen <= 0) break;
      total += readLen;
      if (total > MAX) {
        throw new Error(`文件超过 ${maxLabel}MB: ${total} bytes`);
      }
      chunks.push(new Uint8Array(chunkBuf, 0, readLen));
      offset += readLen;
    }
    const merged: Uint8Array = new Uint8Array(total);
    let cursor: number = 0;
    for (const c of chunks) {
      merged.set(c, cursor);
      cursor += c.byteLength;
    }
    return merged;
  } finally {
    fileIo.closeSync(file);
  }
}

// 流式拷贝音视频到应用沙盒持久化目录，前置校验大小上限，避免全量读入内存 OOM。
export function importMediaUriToSandbox(
  uri: string,
  kind: 'video' | 'audio',
  fileName: string,
  mime: string,
  filesDir: string,
  maxBytes: number = DEFAULT_MEDIA_MAX_BYTES,
): ImportedSandboxMedia {
  const kindLabel: string = kind === 'video' ? '视频' : '音频';
  const maxMbLabel: string = formatMbLimit(maxBytes);
  const srcFile: fileIo.File = openUriReadOnly(uri);
  let destPath: string = '';
  let destFile: fileIo.File | null = null;
  let totalWritten: number = 0;
  try {
    let declaredSize: number = 0;
    try {
      const st: fileIo.Stat = fileIo.statSync(srcFile.fd);
      declaredSize = st.size;
    } catch (_statErr) {
      declaredSize = 0;
    }
    if (declaredSize > maxBytes) {
      throw new Error(`${kindLabel}文件超过 ${maxMbLabel} MB 上限（当前 ${formatMbLimit(declaredSize)} MB）`);
    }
    const dir: string = `${filesDir}/${CHAT_MEDIA_SUBDIR}`;
    try {
      fileIo.mkdirSync(dir, true);
    } catch (_mkdirErr) {
      // 目录已存在
    }
    const safeName: string = sanitizeSandboxFileName(fileName, defaultExtForMime(mime, kind));
    const unique: string = `${Date.now()}-${Math.floor(Math.random() * 1000000)}`;
    destPath = `${dir}/${unique}-${safeName}`;
    destFile = fileIo.openSync(
      destPath,
      fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC,
    );
    const chunkBuf: ArrayBuffer = new ArrayBuffer(STREAM_CHUNK_BYTES);
    let offset: number = 0;
    while (true) {
      const readLen: number | undefined = fileIo.readSync(srcFile.fd, chunkBuf, {
        offset,
        length: STREAM_CHUNK_BYTES,
      }) as number | undefined;
      if (typeof readLen !== 'number' || readLen <= 0) break;
      totalWritten += readLen;
      if (totalWritten > maxBytes) {
        throw new Error(`${kindLabel}文件超过 ${maxMbLabel} MB 上限（当前 ${formatMbLimit(totalWritten)} MB）`);
      }
      const slice: ArrayBuffer = readLen === STREAM_CHUNK_BYTES ? chunkBuf : chunkBuf.slice(0, readLen);
      const written: number | undefined = fileIo.writeSync(destFile.fd, slice) as number | undefined;
      if (typeof written === 'number' && written < readLen) {
        throw new Error(`${kindLabel}写入不完整`);
      }
      offset += readLen;
    }
    if (totalWritten <= 0) {
      throw new Error(`${kindLabel}文件内容为空`);
    }
    if (declaredSize > 0 && totalWritten !== declaredSize) {
      throw new Error(`${kindLabel}文件读取不完整`);
    }
    fileIo.closeSync(destFile);
    destFile = null;
    return {
      url: `file://${destPath}`,
      localPath: destPath,
      fileName,
      mime,
      fileSizeBytes: totalWritten,
    };
  } catch (err) {
    if (destFile !== null) {
      try { fileIo.closeSync(destFile); } catch (_e) { /* ignore */ }
    }
    if (destPath.length > 0) {
      try { fileIo.unlinkSync(destPath); } catch (_e) { /* ignore */ }
    }
    throw err instanceof Error ? err : new Error(String(err));
  } finally {
    fileIo.closeSync(srcFile);
  }
}

// 轻量校验本地媒体文件存在且可读（不读入内容），返回字节数；非本地 URL 返回 null。
export function checkLocalMediaReadable(url: string, kind: 'video' | 'audio'): number | null {
  const label: string = kind === 'video' ? '视频' : '音频';
  if (url.startsWith('data:')) {
    const commaIdx: number = url.indexOf(',');
    if (commaIdx < 0) throw new Error(`${label}数据格式无效`);
    const b64: string = url.substring(commaIdx + 1).trim();
    if (b64.length === 0) throw new Error(`${label}内容为空`);
    return Math.floor((b64.length * 3) / 4);
  }
  if (url.startsWith('http://') || url.startsWith('https://')) {
    return null;
  }
  if (url.startsWith('file://') || url.startsWith('/')) {
    const file: fileIo.File = openUriReadOnly(url);
    try {
      const st: fileIo.Stat = fileIo.statSync(file.fd);
      if (st.size <= 0) throw new Error(`${label}文件为空`);
      return st.size;
    } finally {
      fileIo.closeSync(file);
    }
  }
  throw new Error(`${label}来源暂不支持`);
}

export async function loadEditSourceBytes(url: string): Promise<EditSourceImage | null> {
  try {
    if (url.startsWith('data:')) {
      const commaIdx: number = url.indexOf(',');
      if (commaIdx < 0) return null;
      const mime: string = url.substring(5, commaIdx).split(';')[0];
      if (!isAllowedEditMime(mime)) return null;
      const bytes: Uint8Array = new util.Base64Helper().decodeSync(url.substring(commaIdx + 1));
      return { bytes, mime, name: `source.${editMimeExt(mime)}` };
    }
    if (url.startsWith('file://')) {
      const mime: string = mimeByName(url);
      if (!isAllowedEditMime(mime)) return null;
      const bytes: Uint8Array = readUriBytes(url);
      const name: string = url.substring(url.lastIndexOf('/') + 1);
      return { bytes, mime, name: name.length > 0 ? name : `source.${editMimeExt(mime)}` };
    }
    return null;
  } catch (_e) {
    return null;
  }
}

export async function loadAttachDataUrl(url: string): Promise<string | null> {
  try {
    if (url.startsWith('data:')) return url;
    if (url.startsWith('file://')) {
      const mime: string = mimeByName(url);
      const bytes: Uint8Array = readUriBytes(url);
      const b64: string = new util.Base64Helper().encodeToStringSync(bytes);
      return `data:${mime};base64,${b64}`;
    }
    return null;
  } catch (_e) {
    return null;
  }
}

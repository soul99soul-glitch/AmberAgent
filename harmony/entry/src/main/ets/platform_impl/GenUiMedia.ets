// Only trusted current-turn attachments and generate_image outputs can mint a grant.
import type { Context } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import type { UIMessage } from '@amber/chat-domain';

interface ImageGrant {
  path: string;
  mime: string;
  size: number;
}

export interface LiveImage {
  bytes: ArrayBuffer;
  mime: string;
}

const token = (): string => util.generateRandomUUID(false).replace(/-/g, '');
const turns = new Map<string, GenUiMediaTurn>();

export function releaseGenUiMedia(conversationId: string): void {
  turns.get(conversationId)?.clear();
  turns.delete(conversationId);
}

function inspectImage(path: string): ImageGrant | null {
  try {
    const stat = fileIo.lstatSync(path);
    if (!stat.isFile() || stat.size < 12 || stat.size > 32 * 1024 * 1024) return null;
    const header = new ArrayBuffer(12);
    const file = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
    try {
      if (fileIo.readSync(file.fd, header) !== 12) return null;
    } finally { fileIo.closeSync(file.fd); }
    const bytes = new Uint8Array(header);
    const prefix = Array.from(bytes).join(',');
    let mime = '';
    if (prefix.startsWith('137,80,78,71,13,10,26,10,')) mime = 'image/png';
    else if (prefix.startsWith('255,216,255,')) mime = 'image/jpeg';
    else if (prefix.startsWith('71,73,70,56,55,97,') || prefix.startsWith('71,73,70,56,57,97,')) mime = 'image/gif';
    else if (prefix.startsWith('82,73,70,70,') && prefix.endsWith(',87,69,66,80')) mime = 'image/webp';
    return mime ? { path, mime, size: stat.size } : null;
  } catch { return null; }
}

export class GenUiMediaTurn {
  private conversation: string;
  private grants = new Map<string, ImageGrant>();
  private sources = new Set<string>();

  constructor(conversation: string) {
    this.conversation = conversation;
    releaseGenUiMedia(conversation);
    turns.set(conversation, this);
  }

  clear(): void {
    this.grants.clear();
    this.sources.clear();
  }

  private admit(uri: string, generated: boolean): void {
    const context = AppStorage.get<Context>('abilityContext');
    if (!context || !/^[\w-]+$/.test(this.conversation)) return;
    const root = context.filesDir;
    const path = uri.startsWith('file://') ? uri.slice(7) : uri;
    const directory = path.slice(0, path.lastIndexOf('/'));
    const name = path.slice(directory.length + 1);
    const chat = root + '/chat_images';
    if (directory !== chat + '/' + this.conversation &&
      (generated || (directory !== root + '/upload' && directory !== root + '/images'))) return;
    if (!/^[\w-][\w.-]*$/.test(name)) return;
    try {
      if (directory.startsWith(chat + '/') && !fileIo.lstatSync(chat).isDirectory()) return;
      if (!fileIo.lstatSync(directory).isDirectory()) return;
      for (const grant of this.grants.values()) if (grant.path === path) return;
      const grant = inspectImage(path);
      if (grant) this.grants.set(token(), grant);
    } catch { return; }
  }

  references(messages: UIMessage[]): string[] {
    let start = messages.length - 1;
    while (start >= 0 && messages[start].role !== 'user') start--;
    if (start < 0) return [];
    for (let i = start; i < messages.length; i++) {
      for (const part of messages[i].parts) {
        if (i === start && part.type === 'image') this.admit(part.url, false);
        if (i > start && part.type === 'tool' && part.toolName === 'generate_image') {
          for (const output of part.output) if (output.type === 'image') this.admit(output.url, true);
        }
      }
    }
    return Array.from(this.grants.keys());
  }

  bind(source: string): void {
    if (source && this.grants.size) this.sources.add(source);
  }

  resolve(source: string, ref: string): ImageGrant | undefined {
    return this.sources.has(source) ? this.grants.get(ref) : undefined;
  }
}

function resolve(source: string, ref: string): ImageGrant | undefined {
  for (const turn of turns.values()) {
    const grant = turn.resolve(source, ref);
    if (grant) return grant;
  }
  return undefined;
}

export function genUiImageUri(source: string, ref: string): string {
  const grant = resolve(source, ref);
  return grant && inspectImage(grant.path)?.mime === grant.mime ? 'file://' + grant.path : '';
}

// Never expose reusable turn IDs as document URLs. Each Web instance has a private table.
export class GenUiMediaDocument {
  private refs = new Map<string, string>();
  private source = '';

  prepare(html: string, source: string): string {
    this.clear();
    this.source = source;
    return html.replace(/\/media\/([a-f0-9]{32})(?![\w-])/g, (url: string, ref: string): string => {
      if (!resolve(source, ref)) return url;
      const key = token();
      this.refs.set(key, ref);
      return '/media/' + key;
    });
  }

  has(key: string): boolean { return this.refs.has(key); }

  read(key: string): LiveImage | null {
    const grant = resolve(this.source, this.refs.get(key) ?? '');
    if (!grant || inspectImage(grant.path)?.mime !== grant.mime) return null;
    try {
      const file = fileIo.openSync(grant.path, fileIo.OpenMode.READ_ONLY);
      try {
        const bytes = new ArrayBuffer(grant.size);
        if (fileIo.readSync(file.fd, bytes) !== grant.size) return null;
        return { bytes, mime: grant.mime };
      } finally { fileIo.closeSync(file.fd); }
    } catch { return null; }
  }

  clear(): void {
    this.refs.clear();
    this.source = '';
  }
}

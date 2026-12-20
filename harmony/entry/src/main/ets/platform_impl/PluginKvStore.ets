import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { util } from '@kit.ArkTS';
import { PLUGIN_KV_MAX_BYTES, validatePluginKvValueJson } from '@amber/chat-domain';
import type { PluginKvStorePort } from '@amber/chat-domain';
import { sharedKvMutex, writeTextFileAtomic } from './AtomicJsonFile.ets';

const isValidPluginId = (id: string): boolean => {
  const match: RegExpMatchArray | null = id.match(/^[a-z][a-z0-9_]{1,31}$/);
  return match !== null && match[0] === id && !id.includes('__');
};

const isValidKey = (key: string): boolean => key.length > 0 && key.length <= 256;

const readFileUtf8OrNull = (path: string, limit: number): string | null => {
  let stat: fileIo.Stat;
  try {
    stat = fileIo.lstatSync(path);
  } catch (error) {
    if ((error as BusinessError).code === 13900002) return null;
    throw error instanceof Error ? error : new Error(String(error));
  }
  if (stat.isSymbolicLink() || !stat.isFile() || stat.size > limit) throw new Error('storage: invalid KV file');
  const file: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  try {
    const buffer: ArrayBuffer = new ArrayBuffer(stat.size);
    let count: number = 0;
    while (count < stat.size) {
      const chunk: ArrayBuffer = new ArrayBuffer(stat.size - count);
      const read: number = fileIo.readSync(file.fd, chunk);
      if (read <= 0) break;
      new Uint8Array(buffer).set(new Uint8Array(chunk, 0, read), count);
      count += read;
    }
    if (count !== stat.size) throw new Error('storage: incomplete KV read');
    return util.TextDecoder.create('utf-8', { fatal: true }).decodeToString(new Uint8Array(buffer, 0, count));
  } finally {
    fileIo.closeSync(file);
  }
};

class EntryPluginKvStore implements PluginKvStorePort {
  private readonly root: string;

  constructor(root: string) {
    this.root = root;
  }

  private directory(pluginId: string): string {
    if (!isValidPluginId(pluginId)) throw new Error('storage: invalid plugin id');
    return `${this.root}/${pluginId}`;
  }

  private loadBucket(path: string): Record<string, string> {
    const dir: string = path.slice(0, path.lastIndexOf('/'));
    if (!fileIo.lstatSync(dir).isDirectory()) throw new Error('storage: invalid plugin directory');
    const raw: string | null = readFileUtf8OrNull(path, PLUGIN_KV_MAX_BYTES);
    if (raw === null) return {};
    const parsed: Record<string, string> = JSON.parse(raw) as Record<string, string>;
    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)
      || Object.keys(parsed).some((key: string): boolean => typeof parsed[key] !== 'string')) {
      throw new Error('storage: invalid KV file');
    }
    return parsed;
  }

  async get(pluginId: string, key: string): Promise<string | null> {
    if (!isValidKey(key)) return null;
    const dir: string = this.directory(pluginId);
    const path: string = dir + '/kv.json';
    return sharedKvMutex.withLock(dir, async (): Promise<string | null> => {
      const bucket: Record<string, string> = this.loadBucket(path);
      return Object.keys(bucket).includes(key) ? bucket[key] : null;
    });
  }

  async set(pluginId: string, key: string, valueJson: string): Promise<void> {
    if (!isValidKey(key)) throw new Error('storage.set: key must be a non-empty string');
    const normalized: string = validatePluginKvValueJson(valueJson);
    const dir: string = this.directory(pluginId);
    const path: string = dir + '/kv.json';
    await sharedKvMutex.withLock(dir, async (): Promise<void> => {
      const bucket: Record<string, string> = this.loadBucket(path);
      bucket[key] = normalized;
      const serialized: string = JSON.stringify(bucket);
      const byteLength: number = util.TextEncoder.create('utf-8').encodeInto(serialized).byteLength;
      if (byteLength > PLUGIN_KV_MAX_BYTES) {
        throw new Error('storage.set: plugin KV quota (1 MiB) exceeded');
      }
      await writeTextFileAtomic(path, serialized);
    });
  }

  async delete(pluginId: string, key: string): Promise<boolean> {
    if (!isValidKey(key)) return false;
    const dir: string = this.directory(pluginId);
    const path: string = dir + '/kv.json';
    return sharedKvMutex.withLock(dir, async (): Promise<boolean> => {
      const bucket: Record<string, string> = this.loadBucket(path);
      if (!Object.keys(bucket).includes(key)) return false;
      const next: Record<string, string> = {};
      for (const k of Object.keys(bucket)) {
        if (k !== key) next[k] = bucket[k];
      }
      await writeTextFileAtomic(path, JSON.stringify(next));
      return true;
    });
  }

  async keys(pluginId: string): Promise<string[]> {
    const dir: string = this.directory(pluginId);
    const path: string = dir + '/kv.json';
    return sharedKvMutex.withLock(dir, async (): Promise<string[]> => {
      const bucket: Record<string, string> = this.loadBucket(path);
      return Object.keys(bucket).sort();
    });
  }
}

let cachedEntryKvStore: PluginKvStorePort | null = null;

export const getEntryPluginKvStore = (): PluginKvStorePort => {
  if (cachedEntryKvStore !== null) return cachedEntryKvStore;
  const context: common.UIAbilityContext | undefined = AppStorage.get<common.UIAbilityContext>('abilityContext');
  if (context === undefined) throw new Error('storage: application context unavailable');
  const root: string = context.filesDir + '/plugins';
  cachedEntryKvStore = new EntryPluginKvStore(root);
  return cachedEntryKvStore;
};

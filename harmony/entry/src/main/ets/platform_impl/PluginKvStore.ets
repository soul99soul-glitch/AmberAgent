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
    stat = fileIo.statSync(path);
  } catch (error) {
    if ((error as BusinessError).code === 13900002) return null;
    throw error instanceof Error ? error : new Error(String(error));
  }
  if (!stat.isFile() || stat.size > limit) return null;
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
    return util.TextDecoder.create('utf-8', { fatal: false }).decodeToString(new Uint8Array(buffer, 0, count));
  } finally {
    fileIo.closeSync(file);
  }
};

class EntryPluginKvStore implements PluginKvStorePort {
  private readonly root: string;

  constructor(root: string) {
    this.root = root;
  }

  private filePath(pluginId: string): string {
    if (!isValidPluginId(pluginId)) throw new Error('storage: invalid plugin id');
    return `${this.root}/${pluginId}/kv.json`;
  }

  private loadBucket(path: string): Record<string, string> {
    const raw: string | null = readFileUtf8OrNull(path, PLUGIN_KV_MAX_BYTES + 4096);
    if (raw === null || raw.trim().length === 0) return {};
    try {
      const parsed: Object = JSON.parse(raw) as Object;
      if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
      const out: Record<string, string> = {};
      const record: Record<string, Object> = parsed as Record<string, Object>;
      for (const key of Object.keys(record)) {
        const val: Object = record[key];
        if (typeof val === 'string') out[key] = val;
      }
      return out;
    } catch {
      return {};
    }
  }

  async get(pluginId: string, key: string): Promise<string | null> {
    if (!isValidKey(key)) return null;
    const path: string = this.filePath(pluginId);
    return sharedKvMutex.withLock(path, async (): Promise<string | null> => {
      const bucket: Record<string, string> = this.loadBucket(path);
      return Object.keys(bucket).includes(key) ? bucket[key] : null;
    });
  }

  async set(pluginId: string, key: string, valueJson: string): Promise<void> {
    if (!isValidKey(key)) throw new Error('storage.set: key must be a non-empty string');
    const normalized: string = validatePluginKvValueJson(valueJson);
    const path: string = this.filePath(pluginId);
    await sharedKvMutex.withLock(path, async (): Promise<void> => {
      const bucket: Record<string, string> = this.loadBucket(path);
      bucket[key] = normalized;
      const serialized: string = JSON.stringify(bucket);
      const byteLength: number = util.TextEncoder.create('utf-8').encodeInto(serialized).byteLength;
      if (byteLength > PLUGIN_KV_MAX_BYTES) {
        throw new Error('storage.set: plugin KV quota (1 MiB) exceeded');
      }
      const dir: string = path.slice(0, path.lastIndexOf('/'));
      if (!fileIo.accessSync(dir)) fileIo.mkdirSync(dir, true);
      await writeTextFileAtomic(path, serialized);
    });
  }

  async delete(pluginId: string, key: string): Promise<boolean> {
    if (!isValidKey(key)) return false;
    const path: string = this.filePath(pluginId);
    return sharedKvMutex.withLock(path, async (): Promise<boolean> => {
      const bucket: Record<string, string> = this.loadBucket(path);
      if (!Object.keys(bucket).includes(key)) return false;
      const next: Record<string, string> = {};
      for (const k of Object.keys(bucket)) {
        if (k !== key) next[k] = bucket[k];
      }
      const dir: string = path.slice(0, path.lastIndexOf('/'));
      if (!fileIo.accessSync(dir)) fileIo.mkdirSync(dir, true);
      await writeTextFileAtomic(path, JSON.stringify(next));
      return true;
    });
  }

  async keys(pluginId: string): Promise<string[]> {
    const path: string = this.filePath(pluginId);
    return sharedKvMutex.withLock(path, async (): Promise<string[]> => {
      const bucket: Record<string, string> = this.loadBucket(path);
      return Object.keys(bucket).sort();
    });
  }
}

let cachedEntryKvStore: PluginKvStorePort | null = null;

export const getEntryPluginKvStore = (): PluginKvStorePort => {
  if (cachedEntryKvStore !== null) return cachedEntryKvStore;
  const context: common.UIAbilityContext | undefined = AppStorage.get<common.UIAbilityContext>('abilityContext');
  const root: string = context !== undefined ? `${context.filesDir}/plugins` : '/tmp/amber_plugins_kv';
  cachedEntryKvStore = new EntryPluginKvStore(root);
  return cachedEntryKvStore;
};

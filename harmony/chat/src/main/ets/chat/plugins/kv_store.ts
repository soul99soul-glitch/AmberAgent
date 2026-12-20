import type { JsonValue } from '../json.ts';
import { terminalUTF8Encode } from '../terminal/utf8.ts';

export const PLUGIN_KV_MAX_BYTES: number = 1024 * 1024;

export interface PluginKvStorePort {
  get(pluginId: string, key: string): Promise<string | null>;
  set(pluginId: string, key: string, valueJson: string): Promise<void>;
  delete(pluginId: string, key: string): Promise<boolean>;
  keys(pluginId: string): Promise<string[]>;
}

const isValidPluginKvKey = (key: string): boolean => key.length > 0 && key.length <= 256;

export const validatePluginKvValueJson = (valueJson: string): string => {
  let parsed: JsonValue;
  try {
    parsed = JSON.parse(valueJson) as JsonValue;
  } catch {
    throw new Error('storage.set: value must be JSON-serializable');
  }
  return JSON.stringify(parsed);
};

export const serializedKvBytes = (entries: Record<string, string>): number =>
  terminalUTF8Encode(JSON.stringify(entries)).byteLength;

export class InMemoryPluginKvStore implements PluginKvStorePort {
  private readonly store: Map<string, Record<string, string>> = new Map();

  async get(pluginId: string, key: string): Promise<string | null> {
    if (!isValidPluginKvKey(key)) return null;
    const bucket: Record<string, string> | undefined = this.store.get(pluginId);
    if (bucket === undefined || !Object.prototype.hasOwnProperty.call(bucket, key)) return null;
    return bucket[key] ?? null;
  }

  async set(pluginId: string, key: string, valueJson: string): Promise<void> {
    if (!isValidPluginKvKey(key)) throw new Error('storage.set: key must be a non-empty string');
    const normalized: string = validatePluginKvValueJson(valueJson);
    const existing: Record<string, string> = this.store.get(pluginId) ?? {};
    const next: Record<string, string> = { ...existing, [key]: normalized };
    if (serializedKvBytes(next) > PLUGIN_KV_MAX_BYTES) {
      throw new Error('storage.set: plugin KV quota (1 MiB) exceeded');
    }
    this.store.set(pluginId, next);
  }

  async delete(pluginId: string, key: string): Promise<boolean> {
    if (!isValidPluginKvKey(key)) return false;
    const bucket: Record<string, string> | undefined = this.store.get(pluginId);
    if (bucket === undefined || !Object.prototype.hasOwnProperty.call(bucket, key)) return false;
    delete bucket[key];
    return true;
  }

  async keys(pluginId: string): Promise<string[]> {
    const bucket: Record<string, string> | undefined = this.store.get(pluginId);
    return bucket === undefined ? [] : Object.keys(bucket).sort();
  }
}

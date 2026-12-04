import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import { describeCloudConfigErrorCode } from '../main/ets/chat/cloud_config';
import { AgentSoulStore } from '../main/ets/chat/agent_soul';
import type { KeyValueStore } from '../main/ets/chat/storage';

const makeMemoryKv = (): KeyValueStore => {
  const map: Map<string, string> = new Map<string, string>();
  return {
    async get(key: string): Promise<string | null> { return map.get(key) ?? null; },
    async put(key: string, value: string): Promise<void> { map.set(key, value); },
    async delete(key: string): Promise<void> { map.delete(key); },
  };
};

describe('Harmony chat polish guards', (): void => {
  it('describeCloudConfigErrorCode avoids raw HTTP status codes on fallback', (): void => {
    for (const status of [429, 500, 502, 504, 418]) {
      const msg: string = describeCloudConfigErrorCode(status, '');
      assert.ok(msg.length > 0, `expected non-empty message for ${status}`);
      assert.equal(msg.includes('HTTP '), false, `must not expose raw HTTP status: ${msg}`);
    }
    assert.ok(describeCloudConfigErrorCode(502, '').includes('暂时不可用'));
    assert.ok(describeCloudConfigErrorCode(429, '').includes('频繁'));
  });

  it('AgentSoulStore.updateLocal preserves existing fields when patch carries null values', async (): Promise<void> => {
    const store: AgentSoulStore = new AgentSoulStore(makeMemoryKv());
    await store.updateLocal({
      displayName: '小琥珀',
      tagline: '你的随身伙伴',
      userAddressing: '主人',
      source: 'harmony_ui',
    });
    const res = await store.updateLocal({
      displayName: null,
      tagline: '新签名',
      userAddressing: null,
      source: 'harmony_ui',
    });
    assert.equal(res.changed, true);
    assert.equal(res.state.displayName, '小琥珀');
    assert.equal(res.state.tagline, '新签名');
    assert.equal(res.state.userAddressing, '主人');
  });
});

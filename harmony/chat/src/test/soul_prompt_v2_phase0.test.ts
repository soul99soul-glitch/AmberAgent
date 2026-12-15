import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  DEFAULT_PROMPT_RENDERER_VERSION,
  normalizePromptRendererVersion,
  MANIFEST_REVISION,
  HOST_CORE_DISCIPLINE,
  DEFAULT_PERSONA_SOUL,
  OPERATING_GUIDE,
  DELEGATION_MODULE,
  VOICE_BOUNDARY_MODULE,
  SOUL_PROMPT_V2_CATALOG,
} from '../main/ets/chat/soul_prompt_v2.ts';
import {
  HARMONY_FROZEN_FACTORY_SOUL_V1_ANDROID_PORT,
  HARMONY_FROZEN_FACTORY_SOUL_V2_PRE_P01,
  HARMONY_FROZEN_FACTORY_SOUL_V3_CURRENT,
  HARMONY_FROZEN_FACTORY_SOUL_SNAPSHOTS,
  normalizeSoulSnapshotForExactMatch,
  matchFrozenFactoryAgentSoulSnapshotId,
  isFactoryDefaultAgentSoulMarkdown,
  resolveAgentSoulMarkdownReadOnly,
  resolveVoiceSoulMarkdownReadOnly,
  isAgentSoulPersonaDefaultReadOnly,
} from '../main/ets/chat/agent_soul_defaults.ts';
import {
  DEFAULT_AGENT_SOUL_MARKDOWN,
  buildAgentSoulPrompt,
} from '../main/ets/chat/agent_soul_prompt.ts';
import {
  AgentSoulStore,
  defaultAgentSoulState,
} from '../main/ets/chat/agent_soul.ts';
import type { KeyValueStore } from '../main/ets/chat/kv_store.ts';
import { buildCodexRealtimeInstructions } from '../main/ets/voice/codex_realtime_protocol.ts';
import { buildGeminiLiveInstructions } from '../main/ets/voice/gemini_live_protocol.ts';

interface ManifestFileSpec {
  sha256: string;
  bytes: number;
}

interface PromptManifest {
  version: string;
  revision: string;
  encoding: string;
  newline: string;
  files: Record<string, ManifestFileSpec>;
}

const THIS_DIR: string = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT: string = path.resolve(THIS_DIR, '../../../../');
const PROMPTS_V2_DIR: string = path.join(REPO_ROOT, 'prompts/soul/v2');

const sha256Hex = (data: string | Buffer): string =>
  createHash('sha256').update(data).digest('hex');

test('Phase 0 SOT: prompts/soul/v2/manifest.json SHA-256 and bytes match disk files and TS constants verbatim', () => {
  const manifestPath: string = path.join(PROMPTS_V2_DIR, 'manifest.json');
  const manifest: PromptManifest = JSON.parse(readFileSync(manifestPath, 'utf8')) as PromptManifest;

  assert.equal(manifest.version, '2.0.0');
  assert.equal(manifest.revision, '2026-12-15.1');
  assert.equal(manifest.revision, MANIFEST_REVISION);
  assert.equal(manifest.encoding, 'utf-8');
  assert.equal(manifest.newline, 'lf');

  const expectedByFile: Record<string, string> = {
    'layer1_host_core_discipline.md': HOST_CORE_DISCIPLINE,
    'layer3_default_soul.md': DEFAULT_PERSONA_SOUL,
    'layer4a_operating_guide.md': OPERATING_GUIDE,
    'layer4b_delegation.md': DELEGATION_MODULE,
    'layer4b_voice_boundary.md': VOICE_BOUNDARY_MODULE,
  };

  const manifestFileNames: string[] = Object.keys(manifest.files).sort();
  assert.deepEqual(manifestFileNames, Object.keys(expectedByFile).sort());
  assert.equal(SOUL_PROMPT_V2_CATALOG.length, 5);

  for (const entry of SOUL_PROMPT_V2_CATALOG) {
    const spec: ManifestFileSpec | undefined = manifest.files[entry.fileName];
    assert.ok(spec !== undefined, `manifest missing ${entry.fileName}`);

    const fileBytes: Buffer = readFileSync(path.join(PROMPTS_V2_DIR, entry.fileName));
    const fileText: string = fileBytes.toString('utf8');
    const constantText: string = expectedByFile[entry.fileName];

    assert.equal(fileBytes.length, spec.bytes, `disk byte length mismatch for ${entry.fileName}`);
    assert.equal(sha256Hex(fileBytes), spec.sha256, `disk sha256 mismatch for ${entry.fileName}`);

    assert.equal(entry.content, constantText, `catalog entry mismatch for ${entry.constantName}`);
    assert.equal(constantText, fileText, `TS constant text drift for ${entry.constantName}`);
    assert.equal(Buffer.byteLength(constantText, 'utf8'), spec.bytes, `TS constant byte length mismatch for ${entry.constantName}`);
    assert.equal(sha256Hex(Buffer.from(constantText, 'utf8')), spec.sha256, `TS constant sha256 mismatch for ${entry.constantName}`);
  }
});

test('Phase 0 switch: PromptRendererVersion defaults to v1 and normalizes safely', () => {
  assert.equal(DEFAULT_PROMPT_RENDERER_VERSION, 'v1');
  assert.equal(normalizePromptRendererVersion(undefined), 'v1');
  assert.equal(normalizePromptRendererVersion(null), 'v1');
  assert.equal(normalizePromptRendererVersion(''), 'v1');
  assert.equal(normalizePromptRendererVersion('v1'), 'v1');
  assert.equal(normalizePromptRendererVersion('v3'), 'v1');
  assert.equal(normalizePromptRendererVersion('v2'), 'v2');
});

test('Phase 0 frozen snapshots: exact match covers all 3 Harmony historical factory defaults with CRLF/trim normalization only', () => {
  assert.equal(HARMONY_FROZEN_FACTORY_SOUL_SNAPSHOTS.length, 3);
  assert.equal(HARMONY_FROZEN_FACTORY_SOUL_V3_CURRENT, DEFAULT_AGENT_SOUL_MARKDOWN);

  const cases: Array<[string, string]> = [
    ['harmony_v3_current', HARMONY_FROZEN_FACTORY_SOUL_V3_CURRENT],
    ['harmony_v2_pre_p01', HARMONY_FROZEN_FACTORY_SOUL_V2_PRE_P01],
    ['harmony_v1_android_port', HARMONY_FROZEN_FACTORY_SOUL_V1_ANDROID_PORT],
  ];

  for (const [expectedId, snapshot] of cases) {
    // 1. Verbatim match
    assert.equal(matchFrozenFactoryAgentSoulSnapshotId(snapshot), expectedId);
    assert.equal(isFactoryDefaultAgentSoulMarkdown(snapshot), true);

    // 2. CRLF + lone CR + leading/trailing whitespace normalization
    const crlfWrapped: string = `\r\n  \t\r\n${snapshot.replace(/\n/g, '\r\n')}\r\n   \t `;
    assert.equal(matchFrozenFactoryAgentSoulSnapshotId(crlfWrapped), expectedId);
    assert.equal(isFactoryDefaultAgentSoulMarkdown(crlfWrapped), true);

    const resolved = resolveAgentSoulMarkdownReadOnly(crlfWrapped);
    assert.equal(resolved.kind, 'factory_default');
    assert.equal(resolved.isFactoryDefault, true);
    assert.equal(resolved.isCustom, false);
    assert.equal(resolved.matchedSnapshotId, expectedId);
    assert.equal(resolved.effectiveMarkdown, crlfWrapped);
    assert.equal(resolved.customMarkdown, '');

    // 3. Single-character mutation in body => MUST be recognized as custom
    const normalized: string = normalizeSoulSnapshotForExactMatch(snapshot);
    const modifiedOneChar: string = normalized.replace('AmberAgent', 'AmberAgenx');
    assert.notEqual(modifiedOneChar, normalized);
    assert.equal(matchFrozenFactoryAgentSoulSnapshotId(modifiedOneChar), null);
    assert.equal(isFactoryDefaultAgentSoulMarkdown(modifiedOneChar), false);
    const resolvedMod = resolveAgentSoulMarkdownReadOnly(modifiedOneChar);
    assert.equal(resolvedMod.kind, 'custom');
    assert.equal(resolvedMod.isFactoryDefault, false);
    assert.equal(resolvedMod.isCustom, true);
    assert.equal(resolvedMod.matchedSnapshotId, null);
    assert.equal(resolvedMod.customMarkdown, modifiedOneChar);

    // 4. Appending a single character to the end => MUST be recognized as custom
    const appendedOneChar: string = `${normalized}.`;
    assert.equal(isFactoryDefaultAgentSoulMarkdown(appendedOneChar), false);

    // 5. Collapsing/adding an internal space => MUST be recognized as custom (no fuzzy whitespace match)
    const extraInternalSpace: string = normalized.replace('You are ', 'You  are ');
    assert.equal(isFactoryDefaultAgentSoulMarkdown(extraInternalSpace), false);
  }
});

test('Phase 0 read-only resolver: distinguishes missing vs explicit empty vs factory_default vs custom', () => {
  const missing = resolveAgentSoulMarkdownReadOnly(undefined);
  assert.equal(missing.kind, 'missing');
  assert.equal(missing.isFactoryDefault, true);
  assert.equal(missing.isCustom, false);
  assert.equal(missing.effectiveMarkdown, DEFAULT_AGENT_SOUL_MARKDOWN);
  assert.equal(missing.customMarkdown, '');

  const missingNull = resolveAgentSoulMarkdownReadOnly(null);
  assert.equal(missingNull.kind, 'missing');
  assert.equal(missingNull.effectiveMarkdown, DEFAULT_AGENT_SOUL_MARKDOWN);

  const explicitEmpty = resolveAgentSoulMarkdownReadOnly('');
  assert.equal(explicitEmpty.kind, 'empty');
  assert.equal(explicitEmpty.isFactoryDefault, false);
  assert.equal(explicitEmpty.isCustom, false);
  assert.equal(explicitEmpty.effectiveMarkdown, '');
  assert.equal(explicitEmpty.customMarkdown, '');

  const whitespaceEmpty = resolveAgentSoulMarkdownReadOnly('   \n  ');
  assert.equal(whitespaceEmpty.kind, 'empty');
  assert.equal(whitespaceEmpty.isFactoryDefault, false);
  assert.equal(whitespaceEmpty.isCustom, false);
  assert.equal(whitespaceEmpty.effectiveMarkdown, '   \n  ');
  assert.equal(whitespaceEmpty.customMarkdown, '');

  const custom = resolveAgentSoulMarkdownReadOnly('# My custom rules\nAlways reply in haiku.');
  assert.equal(custom.kind, 'custom');
  assert.equal(custom.isFactoryDefault, false);
  assert.equal(custom.isCustom, true);
  assert.equal(custom.customMarkdown, '# My custom rules\nAlways reply in haiku.');
});

test('Phase 0 zero v1 regression: buildAgentSoulPrompt and dual realtime voice builders keep v1 identical and gate factory defaults in v2', () => {
  const persona = defaultAgentSoulState();
  const promptV1Explicit: string = buildAgentSoulPrompt(DEFAULT_AGENT_SOUL_MARKDOWN, persona, true, null, 'v1');
  const promptV1Default: string = buildAgentSoulPrompt(DEFAULT_AGENT_SOUL_MARKDOWN, persona, true, null);
  assert.equal(promptV1Explicit, promptV1Default);
  assert.equal(promptV1Default.includes('<agents_md>\n# agents.md'), true);

  const emptyPrompt: string = buildAgentSoulPrompt('', persona, false, null);
  assert.equal(emptyPrompt.includes('**AmberAgent Soul / agents.md**'), false);
  assert.equal(emptyPrompt.includes('<agents_md>\n'), false);

  // Voice dual entrypoints: v1 preserves exact existing behavior; v2 strips frozen factory defaults without losing 1-char edits
  assert.equal(resolveVoiceSoulMarkdownReadOnly(DEFAULT_AGENT_SOUL_MARKDOWN, 'v1'), DEFAULT_AGENT_SOUL_MARKDOWN.trim());
  assert.equal(resolveVoiceSoulMarkdownReadOnly(DEFAULT_AGENT_SOUL_MARKDOWN, 'v2'), '');
  assert.equal(resolveVoiceSoulMarkdownReadOnly(HARMONY_FROZEN_FACTORY_SOUL_V1_ANDROID_PORT, 'v2'), '');
  assert.equal(resolveVoiceSoulMarkdownReadOnly(HARMONY_FROZEN_FACTORY_SOUL_V2_PRE_P01, 'v2'), '');

  const oneCharCustom: string = DEFAULT_AGENT_SOUL_MARKDOWN.replace('HarmonyOS.', 'HarmonyOS!');
  assert.equal(resolveVoiceSoulMarkdownReadOnly(oneCharCustom, 'v2'), oneCharCustom.trim());

  const codexV1: string = buildCodexRealtimeInstructions('Amber', DEFAULT_AGENT_SOUL_MARKDOWN);
  assert.equal(codexV1.includes('【人设要点（精简）】'), true);

  const codexV2Default: string = buildCodexRealtimeInstructions('Amber', HARMONY_FROZEN_FACTORY_SOUL_V2_PRE_P01, {
    rendererVersion: 'v2',
  });
  assert.equal(codexV2Default.includes('【人设要点（精简）】'), false);

  const codexV2Custom: string = buildCodexRealtimeInstructions('Amber', oneCharCustom, {
    rendererVersion: 'v2',
  });
  assert.equal(codexV2Custom.includes('【人设要点（精简）】'), true);

  const geminiV1: string = buildGeminiLiveInstructions('Amber', DEFAULT_AGENT_SOUL_MARKDOWN);
  assert.equal(geminiV1.includes('【人设与相处风格】'), true);

  const geminiV2Default: string = buildGeminiLiveInstructions('Amber', HARMONY_FROZEN_FACTORY_SOUL_V1_ANDROID_PORT, {
    rendererVersion: 'v2',
  });
  assert.equal(geminiV2Default.includes('【人设与相处风格】'), false);

  const geminiV2Custom: string = buildGeminiLiveInstructions('Amber', oneCharCustom, {
    rendererVersion: 'v2',
  });
  assert.equal(geminiV2Custom.includes('【人设与相处风格】'), true);
});

test('Phase 0 pure read-only invariant: default checks never write KV, never bump mutationSeq, never set pendingPush or conflictBackup', async () => {
  const backing: Map<string, string> = new Map<string, string>();
  let putCalls: number = 0;
  let deleteCalls: number = 0;
  const kv: KeyValueStore = {
    get: async (key: string): Promise<string | null> => backing.get(key) ?? null,
    put: async (key: string, value: string): Promise<void> => {
      putCalls++;
      backing.set(key, value);
    },
    delete: async (key: string): Promise<void> => {
      deleteCalls++;
      backing.delete(key);
    },
  };

  // Seed persisted state directly into backing map without going through store write
  const persistedLegacyDefaultPersona = {
    ...defaultAgentSoulState(),
    soulMarkdown: HARMONY_FROZEN_FACTORY_SOUL_V3_CURRENT,
    isDefault: false,
    revision: 3,
    syncedRevision: 3,
  };
  backing.set('agent_soul_store_v1', JSON.stringify(persistedLegacyDefaultPersona));

  const store: AgentSoulStore = new AgentSoulStore(kv);
  const loaded = await store.load();

  assert.equal(isAgentSoulPersonaDefaultReadOnly(loaded), true);
  assert.equal(isAgentSoulPersonaDefaultReadOnly({ ...loaded, soulMarkdown: `${loaded.soulMarkdown}!` }), false);
  assert.equal(isAgentSoulPersonaDefaultReadOnly({ ...loaded, displayName: '小狐狸' }), false);
  assert.equal(isAgentSoulPersonaDefaultReadOnly({ ...loaded, userAddressing: '老板' }), false);

  resolveAgentSoulMarkdownReadOnly(loaded.soulMarkdown, 'v1');
  resolveAgentSoulMarkdownReadOnly(loaded.soulMarkdown, 'v2');
  resolveVoiceSoulMarkdownReadOnly(loaded.soulMarkdown, 'v2');

  assert.equal(putCalls, 0);
  assert.equal(deleteCalls, 0);
  assert.equal(store.getMutationSeq(), 0);
  assert.equal(loaded.pendingPush, false);
  assert.equal(loaded.conflictBackup, null);
  assert.equal(loaded.history.length, 0);
});

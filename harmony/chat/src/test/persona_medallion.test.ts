import test from 'node:test';
import assert from 'node:assert/strict';
import {
  PERSONA_SETTLE_DEBOUNCE_MS,
  PERSONA_BLOCKED_DWELL_MS,
  MUSE_IDLE_REST_MIN_MS,
  MUSE_IDLE_REST_MAX_MS,
  resolveRawPersonaMood,
  shouldFreezeMedallionAnimation,
  computeMedallionFrameIndex,
  PersonaMoodStabilizer,
  detectPersonaSpriteSheetLayout,
  spriteSheetRegionForMoodFrame,
  classifyPersonaActivityFromToolName,
  resolvePersonaAvatarActivity,
  resolveCustomStateAvatar,
  shouldUseMuseIdleRhythm,
  normalizeGifFrameDelayMs,
  computeGifCycleDurationMs,
  computeNextMuseIdleRestMs,
  computeAspectPreservingDecodeSize,
  detectImageFileTypeFromHeader,
  createEmptyPersonaStateAvatarMap,
  withPersonaStateAvatarEntry,
  serializePersonaStateAvatarMap,
  parsePersonaStateAvatarMap,
  countConfiguredPersonaStateAvatars,
  type PersonaStateAvatarEntry,
} from '../main/ets/chat/persona_medallion.ts';

test('P1-4: resolveRawPersonaMood prioritizes blocked > needs_input > running > idle', () => {
  assert.equal(resolveRawPersonaMood({ running: true, awaitingApproval: true, hasBlockedError: true }), 'blocked');
  assert.equal(resolveRawPersonaMood({ running: true, awaitingApproval: true, hasBlockedError: false }), 'needs_input');
  assert.equal(resolveRawPersonaMood({ running: true, awaitingApproval: false, hasBlockedError: false }), 'running');
  assert.equal(resolveRawPersonaMood({ running: false, awaitingApproval: false, hasBlockedError: false }), 'idle');
});

test('P1-4: computeMedallionFrameIndex freezes to frame 0 under reduceMotion/background/sheetOpen', () => {
  assert.equal(shouldFreezeMedallionAnimation(false, false, false), false);
  assert.equal(shouldFreezeMedallionAnimation(true, false, false), true);
  assert.equal(shouldFreezeMedallionAnimation(false, true, false), true);
  assert.equal(shouldFreezeMedallionAnimation(false, false, true), true);

  assert.equal(computeMedallionFrameIndex(2, 4, true), 0);
  const cycle = [0, 1, 2, 3, 4, 5].map((step) => computeMedallionFrameIndex(step, 4, false));
  assert.deepEqual(cycle, [0, 1, 2, 3, 2, 1]);
});

test('P1-4: PersonaMoodStabilizer enforces 0.4s settle debounce and 2.0s blocked dwell', () => {
  const stabilizer = new PersonaMoodStabilizer();
  assert.equal(stabilizer.getCurrentMood(), 'idle');

  // Sub-400ms running spike stays idle
  const u1 = stabilizer.update({ running: true, awaitingApproval: false, hasBlockedError: false }, 1000);
  assert.equal(u1.mood, 'idle');
  assert.equal(u1.recheckAfterMs, PERSONA_SETTLE_DEBOUNCE_MS);

  const u2 = stabilizer.update({ running: true, awaitingApproval: false, hasBlockedError: false }, 1250);
  assert.equal(u2.mood, 'idle');

  // At 400ms settled -> running
  const u3 = stabilizer.update({ running: true, awaitingApproval: false, hasBlockedError: false }, 1400);
  assert.equal(u3.mood, 'running');

  // Transient flicker back to idle resets on return to running
  stabilizer.update({ running: false, awaitingApproval: false, hasBlockedError: false }, 1600);
  assert.equal(stabilizer.getCurrentMood(), 'running');
  const u4 = stabilizer.update({ running: true, awaitingApproval: false, hasBlockedError: false }, 1750);
  assert.equal(u4.mood, 'running');

  // Entering blocked requires 400ms settle
  stabilizer.update({ running: false, awaitingApproval: false, hasBlockedError: true }, 2000);
  assert.equal(stabilizer.getCurrentMood(), 'running');
  stabilizer.update({ running: false, awaitingApproval: false, hasBlockedError: true }, 2400);
  assert.equal(stabilizer.getCurrentMood(), 'blocked');

  // Blocked dwells at least 2000ms before clearing (even after 400ms idle)
  const u5 = stabilizer.update({ running: false, awaitingApproval: false, hasBlockedError: false }, 4000);
  assert.equal(u5.mood, 'blocked');
  assert.equal(u5.recheckAfterMs, 400);

  // Once 2000ms elapsed, starts 400ms settle to idle then transitions
  const u6 = stabilizer.update({ running: false, awaitingApproval: false, hasBlockedError: false }, 2400 + PERSONA_BLOCKED_DWELL_MS);
  assert.equal(u6.mood, 'blocked');
  const u7 = stabilizer.update({ running: false, awaitingApproval: false, hasBlockedError: false }, 2400 + PERSONA_BLOCKED_DWELL_MS + PERSONA_SETTLE_DEBOUNCE_MS);
  assert.equal(u7.mood, 'idle');
});

test('P1-4: detects 4x4 sprite sheet layout and extracts mood row/frame crops', () => {
  const sheet = detectPersonaSpriteSheetLayout(1024, 1024);
  assert.equal(sheet.kind, 'quad4x4');
  assert.equal(sheet.cellWidth, 256);
  assert.equal(sheet.cellHeight, 256);

  assert.deepEqual(spriteSheetRegionForMoodFrame(sheet, 'idle', 0), { x: 0, y: 0, width: 256, height: 256 });
  assert.deepEqual(spriteSheetRegionForMoodFrame(sheet, 'running', 2), { x: 512, y: 256, width: 256, height: 256 });
  assert.deepEqual(spriteSheetRegionForMoodFrame(sheet, 'needs_input', 1), { x: 256, y: 512, width: 256, height: 256 });
  assert.deepEqual(spriteSheetRegionForMoodFrame(sheet, 'blocked', 3), { x: 768, y: 768, width: 256, height: 256 });

  const portrait = detectPersonaSpriteSheetLayout(600, 1200);
  assert.equal(portrait.kind, 'static');
});

const makeSlotEntry = (slot: string, overrides?: Partial<PersonaStateAvatarEntry>): PersonaStateAvatarEntry => ({
  uri: `file:///sandbox/persona_state_${slot}.gif`,
  fileName: `${slot}.gif`,
  mimeType: 'image/gif',
  frameCount: 60,
  isAnimated: true,
  cycleDurationMs: 4200,
  updatedAtMs: 1733470000000,
  ...overrides,
});

test('State GIF: tool name classification routes handoff, searching, and working accurately', () => {
  // Handoff / cross-device tools
  assert.equal(classifyPersonaActivityFromToolName('handoff_to_device'), 'handoff');
  assert.equal(classifyPersonaActivityFromToolName('delegate_to'), 'handoff');
  assert.equal(classifyPersonaActivityFromToolName('relay_send_to_device'), 'handoff');
  assert.equal(classifyPersonaActivityFromToolName('device_send_file'), 'handoff');
  assert.equal(classifyPersonaActivityFromToolName('device_call'), 'handoff');
  assert.equal(classifyPersonaActivityFromToolName('device_screen_snapshot'), 'handoff');
  assert.equal(classifyPersonaActivityFromToolName('amber_drop_send'), 'handoff');

  // Search / memory / file lookup tools
  assert.equal(classifyPersonaActivityFromToolName('search_web'), 'searching');
  assert.equal(classifyPersonaActivityFromToolName('web_search'), 'searching');
  assert.equal(classifyPersonaActivityFromToolName('memory_search'), 'searching');
  assert.equal(classifyPersonaActivityFromToolName('memory_query'), 'searching');
  assert.equal(classifyPersonaActivityFromToolName('read_file'), 'searching');
  assert.equal(classifyPersonaActivityFromToolName('feishu_docs_search'), 'searching');
  assert.equal(classifyPersonaActivityFromToolName('wm_find'), 'searching');
  assert.equal(classifyPersonaActivityFromToolName('grep'), 'searching');

  // General working tools
  assert.equal(classifyPersonaActivityFromToolName('js_eval'), 'working');
  assert.equal(classifyPersonaActivityFromToolName('write_file'), 'working');
  assert.equal(classifyPersonaActivityFromToolName('generate_image'), 'working');
  assert.equal(classifyPersonaActivityFromToolName(''), null);
});

test('State GIF: resolvePersonaAvatarActivity respects crossDeviceActive, mood, and activeToolName', () => {
  assert.equal(resolvePersonaAvatarActivity({
    mood: 'idle', sending: false, activeToolName: '', crossDeviceActive: true,
  }), 'handoff');
  assert.equal(resolvePersonaAvatarActivity({
    mood: 'running', sending: true, activeToolName: 'search_web', crossDeviceActive: false,
  }), 'searching');
  assert.equal(resolvePersonaAvatarActivity({
    mood: 'running', sending: true, activeToolName: 'handoff_to_device', crossDeviceActive: false,
  }), 'handoff');
  assert.equal(resolvePersonaAvatarActivity({
    mood: 'running', sending: true, activeToolName: '', crossDeviceActive: false,
  }), 'working');
  assert.equal(resolvePersonaAvatarActivity({
    mood: 'needs_input', sending: true, activeToolName: 'search_web', crossDeviceActive: false,
  }), 'idle');
  assert.equal(resolvePersonaAvatarActivity({
    mood: 'blocked', sending: false, activeToolName: '', crossDeviceActive: false,
  }), 'idle');
});

test('State GIF: resolveCustomStateAvatar enforces exact fallback chains and default compatibility', () => {
  const empty = createEmptyPersonaStateAvatarMap();
  assert.equal(resolveCustomStateAvatar(empty, 'idle', 'idle'), null);
  assert.equal(resolveCustomStateAvatar(empty, 'working', 'running'), null);

  // Only idle + working configured: handoff and searching fall back to working
  let map = withPersonaStateAvatarEntry(empty, 'idle', makeSlotEntry('idle'));
  map = withPersonaStateAvatarEntry(map, 'working', makeSlotEntry('working'));

  const handoffFb = resolveCustomStateAvatar(map, 'handoff', 'running');
  assert.equal(handoffFb?.slot, 'working');
  assert.equal(handoffFb?.isFallback, true);

  const searchFb = resolveCustomStateAvatar(map, 'searching', 'running');
  assert.equal(searchFb?.slot, 'working');
  assert.equal(searchFb?.isFallback, true);

  // Only idle configured: handoff -> idle, searching -> idle, working -> idle
  const idleOnly = withPersonaStateAvatarEntry(empty, 'idle', makeSlotEntry('idle'));
  assert.equal(resolveCustomStateAvatar(idleOnly, 'handoff', 'running')?.slot, 'idle');
  assert.equal(resolveCustomStateAvatar(idleOnly, 'searching', 'running')?.slot, 'idle');
  assert.equal(resolveCustomStateAvatar(idleOnly, 'working', 'running')?.slot, 'idle');

  // All 4 configured: exact matches without fallback
  let full = withPersonaStateAvatarEntry(map, 'handoff', makeSlotEntry('handoff'));
  full = withPersonaStateAvatarEntry(full, 'searching', makeSlotEntry('searching'));
  assert.equal(resolveCustomStateAvatar(full, 'handoff', 'running')?.slot, 'handoff');
  assert.equal(resolveCustomStateAvatar(full, 'handoff', 'running')?.isFallback, false);
  assert.equal(resolveCustomStateAvatar(full, 'searching', 'running')?.slot, 'searching');
  assert.equal(resolveCustomStateAvatar(full, 'searching', 'running')?.isFallback, false);

  // needs_input / blocked fall back cleanly to idle (keeping halo/ring)
  assert.equal(resolveCustomStateAvatar(full, 'idle', 'needs_input')?.slot, 'idle');
  assert.equal(resolveCustomStateAvatar(full, 'idle', 'blocked')?.slot, 'idle');
});

test('State GIF: Muse idle rhythm preserves real GIF delays (40-500ms) and schedules 6-12s rest', () => {
  assert.equal(shouldUseMuseIdleRhythm('idle', 'idle'), true);
  assert.equal(shouldUseMuseIdleRhythm('idle', 'needs_input'), true);
  assert.equal(shouldUseMuseIdleRhythm('idle', 'blocked'), true);
  assert.equal(shouldUseMuseIdleRhythm('working', 'running'), false);
  assert.equal(shouldUseMuseIdleRhythm('handoff', 'running'), false);
  assert.equal(shouldUseMuseIdleRhythm('searching', 'running'), false);

  // Never clamp 40ms/50ms/60ms frame delays up to >=300ms
  assert.equal(normalizeGifFrameDelayMs(40), 40);
  assert.equal(normalizeGifFrameDelayMs(50), 50);
  assert.equal(normalizeGifFrameDelayMs(330), 330);
  assert.equal(normalizeGifFrameDelayMs(500), 500);
  assert.equal(normalizeGifFrameDelayMs(0), 80);

  // Real sample-like variable delays sum accurately
  assert.equal(computeGifCycleDurationMs([40, 40, 80, 330, 500], 5), 990);
  assert.equal(computeGifCycleDurationMs([40, 40], 2), 80);
  assert.equal(computeGifCycleDurationMs(Array<number>(100).fill(500), 100), 50000);
  assert.equal(computeGifCycleDurationMs([], 1), 0);

  // Rest interval stays strictly within 6000..12000ms
  assert.equal(computeNextMuseIdleRestMs(0), MUSE_IDLE_REST_MIN_MS);
  assert.equal(computeNextMuseIdleRestMs(1), MUSE_IDLE_REST_MAX_MS);
  assert.equal(computeNextMuseIdleRestMs(0.5), 9000);
});

test('State GIF: aspect-preserving downsampling, header sniffing, and local map serialization', () => {
  // 480x400 GIF downsampled to 228px short side preserves 1.2:1 ratio (274x228)
  assert.deepEqual(computeAspectPreservingDecodeSize(480, 400, 228), { width: 274, height: 228 });
  // Small image is never upscaled
  assert.deepEqual(computeAspectPreservingDecodeSize(120, 100, 228), { width: 120, height: 100 });
  assert.deepEqual(computeAspectPreservingDecodeSize(6000, 100, 228), { width: 384, height: 6 });

  // Magic-byte sniffing
  assert.deepEqual(
    detectImageFileTypeFromHeader(new Uint8Array([0x47, 0x49, 0x46, 0x38, 0x39, 0x61]), 'unknown'),
    { ext: 'gif', mimeType: 'image/gif' },
  );
  assert.deepEqual(
    detectImageFileTypeFromHeader(new Uint8Array([0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0x57, 0x45, 0x42, 0x50]), ''),
    { ext: 'webp', mimeType: 'image/webp' },
  );

  // Serialization roundtrip
  let map = createEmptyPersonaStateAvatarMap();
  map = withPersonaStateAvatarEntry(map, 'idle', makeSlotEntry('idle', { fileName: 'idle.gif', frameCount: 74, cycleDurationMs: 5040 }));
  map = withPersonaStateAvatarEntry(map, 'searching', makeSlotEntry('searching', { fileName: 'searching.gif', frameCount: 53, cycleDurationMs: 4130 }));
  const raw = serializePersonaStateAvatarMap(map);
  const parsed = parsePersonaStateAvatarMap(raw);
  assert.equal(countConfiguredPersonaStateAvatars(parsed), 2);
  assert.equal(parsed.idle?.fileName, 'idle.gif');
  assert.equal(parsed.idle?.cycleDurationMs, 5040);
  assert.equal(parsed.searching?.frameCount, 53);
  assert.equal(parsed.working, undefined);
  const invalid = parsePersonaStateAvatarMap(JSON.stringify({
    idle: null,
    working: { uri: 'https://example.com/remote.gif' },
    searching: parsed.searching,
  }));
  assert.equal(countConfiguredPersonaStateAvatars(invalid), 1);
  assert.equal(invalid.searching?.fileName, 'searching.gif');

  // Clearing a slot leaves others intact
  const cleared = withPersonaStateAvatarEntry(parsed, 'idle', null);
  assert.equal(countConfiguredPersonaStateAvatars(cleared), 1);
  assert.equal(cleared.idle, undefined);
  assert.equal(cleared.searching?.fileName, 'searching.gif');
});

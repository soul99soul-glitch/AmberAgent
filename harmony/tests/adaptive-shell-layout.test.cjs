// 定向单测：覆盖 design/adaptive.ets 三档断点、compactHeader、零重排平移及 ChatStageSession 折叠/展开迁移
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const ts = require('../chat/node_modules/typescript');

const root = path.resolve(__dirname, '../..');

function loadEtsModule(relativePath, dependencies = {}, globals = {}) {
  const source = fs.readFileSync(path.join(root, relativePath), 'utf8');
  const js = ts.transpileModule(source, {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
    reportDiagnostics: true,
  });
  assert.equal(js.diagnostics.length, 0, `Transpile diagnostics in ${relativePath}`);
  const exportsObj = {};
  const context = vm.createContext({
    exports: exportsObj,
    Observed: constructor => constructor,
    AppStorage: {
      store: new Map(),
      get(k) { return this.store.get(k); },
      setOrCreate(k, v) { this.store.set(k, v); },
    },
    ...globals,
    require: id => {
      assert.ok(Object.hasOwn(dependencies, id), `Unexpected dependency: ${id}`);
      return dependencies[id];
    },
  });
  vm.runInContext(js.outputText, context);
  return exportsObj;
}

const adaptive = loadEtsModule('harmony/entry/src/main/ets/design/adaptive.ets');
const stageMod = loadEtsModule('harmony/entry/src/main/ets/platform_impl/chat/ChatStageSession.ets', {
  '../../design/adaptive.ets': adaptive,
});

test('compact tier preserves mobile shell below 600vp (Pura X Max folded 460x672)', () => {
  const layout = adaptive.resolveShellLayout(460, 672);
  assert.equal(layout.tier, 'compact');
  assert.equal(layout.stageMode, 'sheet');
  assert.equal(layout.stageWidth, 0);
  assert.equal(layout.readingWidth, 460);
  assert.equal(layout.compactHeader, false);
  assert.equal(adaptive.conversationOffsetX(layout, false), 0);
  assert.equal(adaptive.headerTopSpacerHeight(44, layout.compactHeader), 158);
  assert.equal(adaptive.composerHorizontalPadding(layout.tier), 20);
});

test('medium tier uses centered reading column and right overlay stage (750x690)', () => {
  const layout = adaptive.resolveShellLayout(750, 690);
  assert.equal(layout.tier, 'medium');
  assert.equal(layout.stageMode, 'overlay');
  assert.equal(layout.readingWidth, 600);
  assert.equal(layout.readingWidth % 4, 0);
  assert.equal(layout.stageWidth, 436); // snap4(750 * 0.58 = 435 -> 436)
  assert.equal(layout.stageWidth % 4, 0);
  assert.equal(layout.compactHeader, true);
  assert.equal(adaptive.conversationOffsetX(layout, false), 75);
  assert.equal(adaptive.conversationOffsetX(layout, true), 75); // overlay never shifts conversation
  assert.equal(adaptive.headerTopSpacerHeight(44, layout.compactHeader), 108);
});

test('medium tier disables compactHeader when height >= 720', () => {
  const layout = adaptive.resolveShellLayout(640, 820);
  assert.equal(layout.tier, 'medium');
  assert.equal(layout.readingWidth, 592); // min(640 - 48, 600) = 592
  assert.equal(layout.stageWidth, 380); // clamp(371.2, 380, 480) = 380
  assert.equal(layout.compactHeader, false);
});

test('expanded tier matches Pura X Max 940x665 exact 560+380 zero-reflow geometry', () => {
  const layout = adaptive.resolveShellLayout(940, 665);
  assert.equal(layout.tier, 'expanded');
  assert.equal(layout.stageMode, 'inline');
  assert.equal(layout.readingWidth, 560);
  assert.equal(layout.stageWidth, 380);
  assert.equal(layout.readingWidth + layout.stageWidth, 940);
  assert.equal(layout.compactHeader, true);
  // 零重排：舞台关时居中偏移 190vp，舞台开时平移至 0vp，列宽严格维持 560vp 不变
  assert.equal(adaptive.conversationOffsetX(layout, false), 190);
  assert.equal(adaptive.conversationOffsetX(layout, true), 0);
  assert.equal(adaptive.composerHorizontalPadding(layout.tier), 16);
});

test('expanded tier clamps readingWidth to [480, 560] and fills remaining stageWidth', () => {
  const minExpanded = adaptive.resolveShellLayout(920, 740);
  assert.equal(minExpanded.tier, 'expanded');
  assert.equal(minExpanded.readingWidth, 540); // 920 - 380 = 540
  assert.equal(minExpanded.stageWidth, 380);
  assert.equal(minExpanded.compactHeader, false);

  const tablet = adaptive.resolveShellLayout(1200, 800);
  assert.equal(tablet.tier, 'expanded');
  assert.equal(tablet.readingWidth, 560);
  assert.equal(tablet.stageWidth, 640);
  assert.equal(adaptive.conversationOffsetX(tablet, false), 320);
  assert.equal(adaptive.conversationOffsetX(tablet, true), 0);
});

test('ChatStageSession amber seam never auto-opens stage', () => {
  const stage = new stageMod.ChatStageSession();
  stage.markUnseen('artifacts', 2);
  assert.equal(stage.isOpen(), false);
  assert.equal(stage.unseenCount, 2);
  assert.equal(stage.unseenTarget, 'artifacts');

  stage.open('artifacts', true);
  assert.equal(stage.isOpen(), true);
  assert.equal(stage.unseenCount, 0);

  // While open, new signals do not accumulate unseen seam
  stage.markUnseen('tasks', 1);
  assert.equal(stage.unseenCount, 0);
});

test('ChatStageSession migrates user-opened tasks across fold/unfold losslessly', () => {
  const stage = new stageMod.ChatStageSession();
  stage.lastStageMode = 'sheet';

  // Unfold with mobile tasks tab open -> lifts into stage
  const unfold = stage.reconcileTransition('inline', {
    bottomDockTab: 'tasks',
    activeArtifactSubKind: null,
    recapOpen: false,
    activeRunSubKind: '',
  });
  assert.equal(stage.content, 'tasks');
  assert.equal(stage.openedByUser, true);
  assert.equal(unfold.openedStage, 'tasks');

  // Fold back to compact -> preserves tasks bottom tab for InlineDockPanel
  const fold = stage.reconcileTransition('sheet', {
    bottomDockTab: 'tasks',
    activeArtifactSubKind: null,
    recapOpen: false,
    activeRunSubKind: '',
  });
  assert.equal(stage.isOpen(), false);
  assert.equal(fold.nextBottomDockTab, 'tasks');
  assert.equal(fold.clearPinOnlyOverlays, false);
});

test('ChatStageSession silently collapses pin-only expanded stage when folding to compact', () => {
  const stage = new stageMod.ChatStageSession();
  const opened = stage.hydratePinned('1', 'inline');
  assert.equal(opened, true);
  assert.equal(stage.content, 'tasks');
  assert.equal(stage.openedByUser, false);

  // Folding to compact must NOT pop InlineDockPanel on narrow outer screen
  const fold = stage.reconcileTransition('sheet', {
    bottomDockTab: 'tasks',
    activeArtifactSubKind: null,
    recapOpen: false,
    activeRunSubKind: '',
  });
  assert.equal(stage.isOpen(), false);
  assert.equal(fold.nextBottomDockTab, 'chat');
  assert.equal(fold.clearPinOnlyOverlays, true);

  // Unfolding back to expanded re-opens pinned stage
  const unfold = stage.reconcileTransition('inline', {
    bottomDockTab: 'chat',
    activeArtifactSubKind: null,
    recapOpen: false,
    activeRunSubKind: '',
  });
  assert.equal(stage.content, 'tasks');
  assert.equal(stage.openedByUser, false);
  assert.equal(unfold.openedStage, 'tasks');
});

test('an explicitly opened artifact detail survives rapid fold and unfold in both wide modes', () => {
  for (const subKind of ['document', 'diff']) {
    const stage = new stageMod.ChatStageSession();
    stage.hydratePinned(null, 'inline');
    stage.openArtifact(subKind);
    const snapshot = {
      bottomDockTab: 'chat',
      activeArtifactSubKind: subKind,
      recapOpen: false,
      activeRunSubKind: '',
    };
    for (const mode of ['sheet', 'overlay', 'inline', 'overlay', 'sheet', 'inline']) {
      const result = stage.reconcileTransition(mode, snapshot);
      assert.equal(result.clearPinOnlyOverlays, false);
      assert.equal(stage.content, mode === 'sheet' ? null : 'artifacts');
      if (mode !== 'sheet') assert.equal(stage.artifactSubKind, subKind);
    }
  }
});

test('pin restores the artifact shelf and ignores a stale hydration after a user toggle', () => {
  const stage = new stageMod.ChatStageSession();
  stage.lastStageMode = 'inline';
  stage.openArtifact('diff');
  stage.togglePinnedOnExpanded();
  assert.equal(stage.hydratePinned('0', 'inline'), false);
  assert.equal(stage.pinnedOnExpanded, true);
  stage.close();

  const snapshot = {
    bottomDockTab: 'chat',
    activeArtifactSubKind: null,
    recapOpen: false,
    activeRunSubKind: '',
  };
  stage.reconcileTransition('sheet', snapshot);
  stage.reconcileTransition('inline', snapshot);
  assert.equal(stage.content, 'artifacts');
  assert.equal(stage.artifactSubKind, 'shelf');
  assert.equal(stage.openedByUser, false);
});

test('a delayed artifact shelf read cannot reopen a closed surface', async () => {
  const { ChatArtifactSession } = loadEtsModule(
    'harmony/entry/src/main/ets/platform_impl/chat/ChatArtifactSession.ets',
    { '@amber/chat-domain': { collectConversationArtifacts: () => assert.fail('stale shelf read applied') } },
  );
  const session = new ChatArtifactSession();
  const conversation = { id: 'conversation' };
  let resolveRead;
  const read = new Promise(resolve => { resolveRead = resolve; });
  session.start({ getById: () => read }, { snapshot: () => null }, {
    currentConversation: () => conversation,
    fullyLoaded: () => false,
    error: assert.fail,
  }, null);

  const pending = session.openArtifactShelf();
  assert.equal(session.artifactShelfOpen, true);
  session.closeArtifactShelf();
  resolveRead(conversation);
  await pending;
  assert.equal(session.artifactShelfOpen, false);
});

test('persona stage opens, switches sub-tabs, and keeps artifact detail inside persona', () => {
  const stage = new stageMod.ChatStageSession();
  stage.lastStageMode = 'inline';

  stage.openPersona();
  assert.equal(stage.content, 'persona');
  assert.equal(stage.personaTab, 'tasks');
  assert.equal(stage.openedByUser, true);

  stage.selectPersonaTab('artifacts');
  assert.equal(stage.content, 'persona');
  assert.equal(stage.personaTab, 'artifacts');
  assert.equal(stage.artifactSubKind, 'shelf');

  // Opening a document from persona artifacts keeps user inside persona stage
  stage.openArtifact('document', true);
  assert.equal(stage.content, 'persona');
  assert.equal(stage.personaTab, 'artifacts');
  assert.equal(stage.artifactSubKind, 'document');

  // Switching to notes resets artifact subKind back to shelf
  stage.selectPersonaTab('notes');
  assert.equal(stage.personaTab, 'notes');
  assert.equal(stage.artifactSubKind, 'shelf');
});

test('persona stage pin persists sub-tab and silently collapses on fold to compact', () => {
  const stage = new stageMod.ChatStageSession();
  stage.lastStageMode = 'inline';

  stage.openPersona('notes', true);
  assert.equal(stage.togglePinnedOnExpanded(), true);
  assert.equal(stage.pinnedKind, 'persona');
  assert.equal(stage.serializePinPreference(), 'persona:notes');

  // Hydrating persisted pin in expanded mode automatically restores persona:notes
  const restored = new stageMod.ChatStageSession();
  const opened = restored.hydratePinned('persona:notes', 'inline');
  assert.equal(opened, true);
  assert.equal(restored.content, 'persona');
  assert.equal(restored.personaTab, 'notes');
  assert.equal(restored.openedByUser, false);

  // Folding to compact silently collapses pinned persona stage without popping sheets
  const snapshot = {
    bottomDockTab: 'chat',
    activeArtifactSubKind: null,
    recapOpen: false,
    activeRunSubKind: '',
  };
  const fold = restored.reconcileTransition('sheet', snapshot);
  assert.equal(restored.isOpen(), false);
  assert.equal(fold.nextBottomDockTab, 'chat');
  assert.equal(fold.clearPinOnlyOverlays, true);

  // Unfolding back to expanded restores pinned persona:notes
  const unfold = restored.reconcileTransition('inline', snapshot);
  assert.equal(restored.content, 'persona');
  assert.equal(restored.personaTab, 'notes');
  assert.equal(restored.openedByUser, false);
  assert.equal(unfold.openedStage, 'persona');
});

test('a pinned persona reclaims its artifact detail after folding without changing the pin', () => {
  for (const subKind of ['document', 'diff']) {
    const stage = new stageMod.ChatStageSession();
    stage.hydratePinned('persona:artifacts', 'inline');
    stage.openArtifact(subKind);
    const snapshot = {
      bottomDockTab: 'chat',
      activeArtifactSubKind: subKind,
      recapOpen: false,
      activeRunSubKind: '',
    };

    assert.equal(stage.reconcileTransition('sheet', snapshot).clearPinOnlyOverlays, false);
    assert.equal(stage.content, null);
    assert.equal(stage.reconcileTransition('inline', snapshot).openedStage, 'persona');
    assert.equal(stage.artifactSubKind, subKind);
    assert.equal(stage.serializePinPreference(), 'persona:artifacts');
  }
});

test('late pin hydration preserves the tab already selected in the open persona', () => {
  const stage = new stageMod.ChatStageSession();
  stage.openPersona('tasks');
  stage.selectPersonaTab('artifacts');
  assert.equal(stage.hydratePinned('persona:notes', 'inline'), false);
  assert.equal(stage.content, 'persona');
  assert.equal(stage.personaTab, 'artifacts');
});

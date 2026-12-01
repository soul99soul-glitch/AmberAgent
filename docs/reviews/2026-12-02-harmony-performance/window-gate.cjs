const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

async function measureWindowGate(harmony, dependencyRoot) {
  const ts = require(path.join(dependencyRoot, 'chat/node_modules/typescript'));
  function load(file) {
    const source = fs.readFileSync(path.join(harmony, file), 'utf8');
    const js = ts.transpileModule(source, {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    }).outputText;
    const evaluate = new Function('exports', 'require', js);
    return (imports = {}) => {
      const exports = {};
      evaluate(exports, name => imports[name] ?? {});
      return exports;
    };
  }
  const entry = 'entry/src/main/ets/';
  const newAbility = load(entry + 'entryability/EntryAbility.ets');
  const newTheme = load(entry + 'design/theme_packs.ets');
  const newTokens = load(entry + 'design/tokens.ets');
  const newDisplay = load('chat/src/main/ets/chat/display_setting.ts');

  const noop = () => {}, resolved = async () => {};
  const win = {
    getWindowAvoidArea: () => ({ bottomRect: { height: 0 }, topRect: { height: 80 } }),
    setWindowLayoutFullScreen: noop, setWindowSystemBarEnable: noop, on: noop,
    getWindowProperties: () => ({ windowRect: { width: 1000, height: 2000 } }),
    getUIContext: () => ({ getFont: () => ({}) }),
  };
  global.FontWeight = { Bold: 700, Medium: 500, Normal: 400 };
  const samples = [];
  let maxConcurrent = 0;
  for (let sample = 0; sample < 17; sample++) {
    const state = new Map();
    global.AppStorage = { get: key => state.get(key), setOrCreate: (key, value) => state.set(key, value) };
    const tokens = newTokens(), palette = newTheme({ './tokens.ets': tokens });
    let pending = 0, reads = 0;
    const kv = { get: async key => {
      reads++;
      maxConcurrent = Math.max(maxConcurrent, ++pending);
      await new Promise(resolve => setTimeout(resolve, 2));
      pending--;
      return key === 'ui_color_mode' ? 'dark' : null;
    } };
    const { default: Ability } = newAbility({
      '@kit.AbilityKit': { UIAbility: class {} },
      '@kit.PerformanceAnalysisKit': { hilog: { info: noop, warn: noop, error: noop } },
      '@kit.ArkUI': { window: { AvoidAreaType: { TYPE_SYSTEM: 0, TYPE_NAVIGATION_INDICATOR: 1 } },
        display: { getDefaultDisplaySync: () => ({ densityPixels: 3 }) } },
      '../di/AppContainer.ets': { getChatKvStore: () => kv },
      '../design/tokens.ets': tokens, '../design/theme_packs.ets': palette, '@amber/chat-domain': newDisplay(),
      '../platform_impl/DeepReadMotionPreferences.ets': { DeepReadMotionPreferences: class {} },
      '../platform_impl/WorkspaceStore.ets': { hydrateWorkspaceCustomDir: resolved, activateWorkspaceCustomDir: resolved,
        currentWorkspaceCustomDir: () => '' },
      '../platform_impl/ProductIdentity.ets': { productRootPage: () => 'pages/ChatPage' },
      '../design/fonts.ets': { registerAmberFontsFor: noop }, '../design/adaptive.ets': { publishWindowSize: noop },
    });
    const ability = new Ability(), start = performance.now();
    const page = await new Promise(resolve => ability.onWindowStageCreate({ getMainWindowSync: () => win, loadContent: resolve }));
    samples.push(performance.now() - start);
    assert.equal(page, 'pages/ChatPage');
    assert.equal(state.get('darkMode'), true);
    assert.equal(reads, 5);
  }
  return { loadContentMs: samples.sort((a, b) => a - b)[8], maxConcurrent };
}

module.exports = { measureWindowGate };

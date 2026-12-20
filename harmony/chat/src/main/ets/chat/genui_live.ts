// genui_live — Strictly offline Live widget document policy, CSP sandbox, height policy & pool budget
// 1:1 port of S/GenUILiveSandbox.swift + contract W3 (amber-macos@63c4d354). Pure ArkTS, zero SDK deps.

import { utf8ByteLength } from './miniapp/miniapp_models.ts';
import {
  GENUI_DEFAULT_MAX_LIVE_CHARS,
  GENUI_MAX_LIVE_BYTES,
} from './genui_contract.ts';
import { buildGenUiMcpPageBootstrapHtml } from './genui_mcp_apps.ts';

export type GenUiLiveRuntimeName = 'three' | 'motion' | 'lucide' | 'vchart';

export const GENUI_LIVE_DOC_BASE_URL: string = 'https://amberagent.local/live/';
export const GENUI_LIVE_RUNTIME_BASE_URL: string = 'https://amberagent.local/runtime/';
export const GENUI_LIVE_SCRIPT_SOURCE_POLICY: string =
  `script-src 'unsafe-inline' ${GENUI_LIVE_RUNTIME_BASE_URL}`;

export const GENUI_LIVE_INLINE_MAX_HEIGHT_VP: number = 440;
export const GENUI_LIVE_INLINE_MIN_HEIGHT_VP: number = 96;
export const GENUI_LIVE_DEFAULT_HEIGHT_VP: number = 220;
export const GENUI_LIVE_HEIGHT_DELTA_THRESHOLD_VP: number = 2;

export const GENUI_POOL_MAX_INLINE_WEB: number = 4;
export const GENUI_POOL_MAX_INTERACTIVE_LIVE: number = 2;
export const GENUI_POOL_OFFSCREEN_RECLAIM_MS: number = 2000;
export const GENUI_POOL_MAX_STATE_CACHE: number = 32;
export const GENUI_POOL_MAX_STATE_BYTES: number = 16 * 1024;
export const GENUI_POOL_MAX_CRASH_REBUILDS: number = 1;

export interface GenUiLiveThemeTokens {
  isDark: boolean;
  bg: string;
  fg: string;
  surface: string;
  sub: string;
  muted: string;
  primary: string;
  primaryInk: string;
  border: string;
  borderStrong: string;
  radiusSm: string;
  radiusMd: string;
  radiusLg: string;
  fontSans: string;
  fontMono: string;
  fontSizeBody: string;
}

export const defaultGenUiLiveThemeTokens = (isDark: boolean, accent: string = '#B8623A'): GenUiLiveThemeTokens => ({
  isDark,
  bg: isDark ? '#161512' : '#FAF8F3',
  fg: isDark ? '#F0EDE6' : '#191815',
  surface: isDark ? '#1E1C18' : '#FFFFFF',
  sub: isDark ? '#1B1916' : '#F3F0E8',
  muted: isDark ? '#9E998E' : '#68645C',
  primary: accent,
  primaryInk: '#FFFFFF',
  border: isDark ? 'rgba(255,248,235,0.10)' : 'rgba(25,24,21,0.09)',
  borderStrong: isDark ? 'rgba(255,248,235,0.18)' : 'rgba(25,24,21,0.16)',
  radiusSm: '8px',
  radiusMd: '12px',
  radiusLg: '16px',
  fontSans: 'HarmonyOS Sans, -apple-system, sans-serif',
  fontMono: 'JetBrainsMono, monospace',
  fontSizeBody: '14px',
});

export const genUiLiveThemeTokenMap = (theme: GenUiLiveThemeTokens): Record<string, string> => {
  const colorScheme: string = theme.isDark ? 'dark' : 'light';
  return {
    theme: colorScheme,
    isDark: theme.isDark ? 'true' : 'false',
    '--ok': theme.isDark ? '#8FCC9A' : '#2E7D32',
    '--warn': theme.isDark ? '#D19A66' : '#A64500',
    '--bg': theme.bg,
    '--fg': theme.fg,
    '--surface': theme.surface,
    '--sub': theme.sub,
    '--muted': theme.muted,
    '--primary': theme.primary,
    '--primary-ink': theme.primaryInk,
    '--border': theme.border,
    '--border-strong': theme.borderStrong,
    '--radius-sm': theme.radiusSm,
    '--radius-md': theme.radiusMd,
    '--radius-lg': theme.radiusLg,
    '--font-sans': theme.fontSans,
    '--font-mono': theme.fontMono,
    '--font-size-body': theme.fontSizeBody,
    '--amber-paper': theme.bg,
    '--amber-ink': theme.fg,
    '--amber-card': theme.surface,
    '--amber-accent': theme.primary,
    '--amber-accent-ink': theme.primaryInk,
    '--amber-hairline': theme.border,
  };
};

export const buildGenUiLiveThemeStyleBlock = (theme: GenUiLiveThemeTokens): string => {
  const scheme: string = theme.isDark ? 'dark' : 'light';
  return [
    '<style id="amber-live-host-theme">',
    `:root, :root[data-theme="${scheme}"] {`,
    `  color-scheme: ${scheme};`,
    `  --ok: ${theme.isDark ? '#8FCC9A' : '#2E7D32'};`,
    `  --warn: ${theme.isDark ? '#D19A66' : '#A64500'};`,
    `  --bg: ${theme.bg};`,
    `  --fg: ${theme.fg};`,
    `  --surface: ${theme.surface};`,
    `  --sub: ${theme.sub};`,
    `  --muted: ${theme.muted};`,
    `  --primary: ${theme.primary};`,
    `  --primary-ink: ${theme.primaryInk};`,
    `  --border: ${theme.border};`,
    `  --border-strong: ${theme.borderStrong};`,
    `  --radius-sm: ${theme.radiusSm};`,
    `  --radius-md: ${theme.radiusMd};`,
    `  --radius-lg: ${theme.radiusLg};`,
    `  --font-sans: ${theme.fontSans};`,
    `  --font-mono: ${theme.fontMono};`,
    `  --font-size-body: ${theme.fontSizeBody};`,
    `  --amber-paper: ${theme.bg};`,
    `  --amber-ink: ${theme.fg};`,
    `  --amber-card: ${theme.surface};`,
    `  --amber-accent: ${theme.primary};`,
    `  --amber-accent-ink: ${theme.primaryInk};`,
    `  --amber-hairline: ${theme.border};`,
    '}',
    'html, body {',
    '  margin: 0; padding: 0; background: transparent; color: var(--fg);',
    '  font-family: var(--font-sans); font-size: var(--font-size-body);',
    '  -webkit-font-smoothing: antialiased; overflow-x: hidden;',
    '}',
    'body[data-amber-display-mode="inline"],',
    'body[data-amber-display-mode="inline"] input[type="range"],',
    'body[data-amber-display-mode="inline"] [data-amber-horizontal-drag] { touch-action: pan-y; }',
    'body[data-amber-display-mode="fullscreen"] { touch-action: none; }',
    '</style>',
  ].join('\n');
};

// ===== Strict Runtime Allowlist & CSP Construction =====

export const resolveGenUiLiveRuntimeAsset = (rawUrl: string): GenUiLiveRuntimeName | null => {
  const lower: string = rawUrl.trim().toLowerCase();
  const match: RegExpMatchArray | null =
    /^(?:amber-full-html:\/\/runtime\/|https:\/\/amberagent\.local\/(?:full-html|guizang|runtime)\/)(three|motion|lucide|vchart)\.min\.js$/.exec(lower);
  if (match === null) return null;
  const name: string = match[1];
  if (name === 'three' || name === 'motion' || name === 'lucide' || name === 'vchart') return name;
  return null;
};

export const canonicalGenUiLiveRuntimeUrl = (name: GenUiLiveRuntimeName): string =>
  `${GENUI_LIVE_RUNTIME_BASE_URL}${name}.min.js`;

export const rewriteGenUiLiveRuntimeUrls = (html: string): string =>
  html
    .replace(/amber-full-html:\/\/runtime\/(three|motion|lucide|vchart)\.min\.js/gi,
      (_all: string, name: string): string => `${GENUI_LIVE_RUNTIME_BASE_URL}${name.toLowerCase()}.min.js`)
    .replace(/https:\/\/amberagent\.local\/(?:full-html|guizang|runtime)\/(three|motion|lucide|vchart)\.min\.js/gi,
      (_all: string, name: string): string => `${GENUI_LIVE_RUNTIME_BASE_URL}${name.toLowerCase()}.min.js`);

export const genUiMediaRequestKey = (method: string, url: string, main: boolean, redirect: boolean,
  registered: (token: string) => boolean): string | null => {
  if (method !== 'GET' || main || redirect) return null;
  const key = /^https:\/\/amberagent\.local\/media\/([a-f0-9]{32})$/.exec(url)?.[1] ?? null;
  return key && registered(key) ? key : null;
};

export const allowedGenUiRuntime = (url: string, declared: GenUiLiveRuntimeName[]): GenUiLiveRuntimeName | null => {
  const name = resolveGenUiLiveRuntimeAsset(url);
  return name && declared.includes(name) && url === canonicalGenUiLiveRuntimeUrl(name) ? name : null;
};

// amber-live-kit.css — bundled as text so the pure assembler and ArkWeb use identical CSS.
const LIVE_KIT = `<style id="amber-live-kit">
.a-shell,.a-stack,.a-card,.a-kpi{display:flex;flex-direction:column;gap:10px;min-width:0}
.a-shell{background:var(--bg);color:var(--fg);padding:12px}
.a-card{padding:14px;background:var(--surface);border:1px solid var(--border);border-radius:var(--radius-lg)}
.a-row,.a-tabs{display:flex;align-items:center;flex-wrap:wrap;gap:8px}
.a-grid-2,.a-grid-3{display:grid;gap:10px;grid-template-columns:repeat(2,minmax(0,1fr))}
.a-grid-3{grid-template-columns:repeat(3,minmax(0,1fr))}
.a-divider{height:1px;background:var(--border);border:0}
.a-title{font-size:1.2em;font-weight:650}.a-kpi{gap:3px}.a-kpi-val{font-size:1.8em;font-weight:650;font-variant-numeric:tabular-nums}
.a-sub,.a-kpi-label{font-size:.86em;color:var(--muted)}.a-muted{color:var(--muted)}
.a-pill,.a-btn,.a-tab{display:inline-flex;align-items:center;justify-content:center;font:inherit;color:var(--fg);border:0;background:var(--sub);padding:8px 12px;border-radius:var(--radius-md)}
.a-pill{padding:4px 9px;font-size:.86em;border-radius:999px}
.a-pill-accent{color:var(--primary)}.a-pill-ok{color:var(--ok)}.a-pill-warn{color:var(--warn)}
.a-btn-primary,.a-tab.is-active{background:var(--primary);color:var(--primary-ink)}
.a-range{accent-color:var(--primary);width:100%}
body:not([data-amber-display-mode="fullscreen"]) .a-fullscreen-only,body[data-amber-display-mode="fullscreen"] .a-inline-only{display:none!important}
</style>`;

export const buildGenUiLiveMetaCsp = (nonce: string): string =>
  `default-src 'none'; script-src 'nonce-${nonce}' ${GENUI_LIVE_RUNTIME_BASE_URL}; style-src 'unsafe-inline'; img-src data: https://amberagent.local/media/; font-src data:; connect-src 'none'; frame-src 'none'; worker-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'`;

export const buildGenUiLiveHeaderCsp = (nonce: string): string =>
  `${buildGenUiLiveMetaCsp(nonce)}; sandbox allow-scripts; webrtc 'block', ${GENUI_LIVE_SCRIPT_SOURCE_POLICY}`;

export interface GenUiLiveResponseHeader {
  headerKey: string;
  headerValue: string;
}

export const buildGenUiLiveResponseHeaders = (nonce: string): GenUiLiveResponseHeader[] => [
  { headerKey: 'Content-Type', headerValue: 'text/html; charset=utf-8' },
  { headerKey: 'Content-Security-Policy', headerValue: buildGenUiLiveHeaderCsp(nonce) },
  { headerKey: 'X-DNS-Prefetch-Control', headerValue: 'off' },
];

export interface GenUiLivePreparedDocument {
  html: string;
  nonce: string;
  contentSecurityPolicy: string;
  responseHeaders: GenUiLiveResponseHeader[];
  documentUrl: string;
  declaredRuntimes: GenUiLiveRuntimeName[];
}

export interface GenUiLivePreparationOutcome {
  valid: boolean;
  reason: string | null;
  prepared: GenUiLivePreparedDocument | null;
}

interface BlockedPattern {
  regex: RegExp;
  reason: string;
}

const INLINE_LIVE_BLOCKED_PATTERNS: ReadonlyArray<BlockedPattern> = [
  { regex: /file:\/\//i, reason: 'file:// is forbidden in inline live widgets' },
  { regex: /content:\/\//i, reason: 'content:// is forbidden in inline live widgets' },
  { regex: /intent:\/\//i, reason: 'intent:// is forbidden in inline live widgets' },
  { regex: /amber-full-html-resource:\/\//i, reason: 'remote resource proxy is disabled in inline live widgets' },
  { regex: /\baddJavascriptInterface\b/i, reason: 'native bridge access is forbidden' },
  { regex: /\bAmberWidget\b/i, reason: 'legacy AmberWidget bridge is forbidden' },
  { regex: /\bwindow\.open\s*\(/i, reason: 'popups are forbidden' },
  { regex: /\btarget\s*=\s*(['"])_blank\1/i, reason: 'new windows are forbidden' },
  { regex: /<a\b[^>]*\bdownload(?:\s|=|>)/i, reason: 'downloads are forbidden' },
  { regex: /<iframe\b|<object\b|<embed\b|<base\b/i, reason: 'embedded frames and base tags are forbidden' },
  { regex: /<form\b|<input\b[^>]*\btype\s*=\s*(['"])file\1/i, reason: 'forms and file inputs are forbidden' },
  { regex: /<meta\b(?:"[^"]*"|'[^']*'|[^'"<>])*\bhttp-equiv\s*=/i, reason: 'model-supplied HTTP metadata is forbidden' },
  { regex: /<link\b/i, reason: 'linked resources are forbidden' },
  { regex: /\bfetch\s*\(/i, reason: 'network fetch is forbidden' },
  { regex: /\bXMLHttpRequest\b/i, reason: 'XMLHttpRequest is forbidden' },
  { regex: /\bWebSocket\s*\(/i, reason: 'WebSocket is forbidden' },
  { regex: /\b(?:RTCPeerConnection|webkitRTCPeerConnection|RTCDataChannel)\b|\b(?:stuns?|turns?):/i, reason: 'WebRTC is forbidden' },
  { regex: /\b(?:EventSource|sendBeacon)\b/i, reason: 'network event streams and beacons are forbidden' },
  { regex: /\bnavigator\.serviceWorker\b/i, reason: 'service workers are forbidden' },
  { regex: /\bnavigator\.geolocation\b/i, reason: 'geolocation is forbidden' },
  { regex: /\bgetUserMedia\s*\(/i, reason: 'camera/microphone access is forbidden' },
  { regex: /\bNotification\.requestPermission\b/i, reason: 'notifications are forbidden' },
  { regex: /\bmodulepreload\b/i, reason: 'module preloads are forbidden' },
  { regex: /\bjavascript\s*:/i, reason: 'javascript: URLs are forbidden' },
  { regex: /<svg\b(?:(?!<\/svg\s*>)[\s\S])*?<script\b/i, reason: 'SVG scripts are forbidden' },
  { regex: /<[a-zA-Z][^>]*\s+on[a-zA-Z]{2,24}\s*=/i, reason: 'inline HTML event attributes are forbidden under nonce CSP' },
  { regex: /<(?:img|image|source|video|audio|track|link)\b[^>]*(?:src|href|srcset)\s*=\s*(['"]?)\s*(?:https?:|\/\/|blob:)/i, reason: 'remote or blob media/stylesheets are forbidden in offline live widgets' },
  { regex: /url\(\s*(['"]?)\s*(?:https?:|\/\/|blob:|amber-full-html-resource:)/i, reason: 'remote CSS url() is forbidden in offline live widgets' },
  { regex: /@import\b/i, reason: 'CSS @import is forbidden in offline live widgets' },
];

const EXTERNAL_URL_OUTSIDE_LOCAL_RUNTIME: RegExp =
  /(?:https?|wss?|ftp):\/\/(?!amberagent\.local\/runtime\/(?:three|motion|lucide|vchart)\.min\.js\b)[^\s"'<>`)]+/i;

const escapeAttr = (value: string): string =>
  value
    .replace(/&/g, '&amp;')
    .replace(/"/g, '&quot;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');

const normalizeLiveRuntimes = (runtimes: ReadonlyArray<string>): GenUiLiveRuntimeName[] => {
  const seen = new Set<GenUiLiveRuntimeName>();
  const out: GenUiLiveRuntimeName[] = [];
  for (const rt of runtimes) {
    const clean: string = rt.trim().toLowerCase();
    if ((clean === 'three' || clean === 'motion' || clean === 'lucide' || clean === 'vchart') && !seen.has(clean)) {
      seen.add(clean);
      out.push(clean);
    }
  }
  return out;
};

const validateScriptsAndImports = (
  html: string,
  referencedRuntimes: Set<GenUiLiveRuntimeName>,
): string | null => {
  const srcPattern: RegExp = /<script\b[^>]*\bsrc\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))/gi;
  let match: RegExpExecArray | null = srcPattern.exec(html);
  while (match !== null) {
    const url: string = match[1] ?? match[2] ?? match[3] ?? '';
    const asset: GenUiLiveRuntimeName | null = resolveGenUiLiveRuntimeAsset(url);
    if (asset === null) {
      return `external script src is not an allowed local runtime: ${url.slice(0, 64)}`;
    }
    referencedRuntimes.add(asset);
    match = srcPattern.exec(html);
  }
  const importPatterns: RegExp[] = [
    /\bimport\s*\(\s*(['"])(.*?)\1\s*\)/gi,
    /\bfrom\s*(['"])(.*?)\1/gi,
  ];
  for (const pat of importPatterns) {
    let im: RegExpExecArray | null = pat.exec(html);
    while (im !== null) {
      const spec: string = im[2] ?? '';
      const asset: GenUiLiveRuntimeName | null = resolveGenUiLiveRuntimeAsset(spec);
      if (asset === null) {
        return `module import is not an allowed local runtime: ${spec.slice(0, 64)}`;
      }
      referencedRuntimes.add(asset);
      im = pat.exec(html);
    }
  }
  return null;
};

const injectNonceIntoScripts = (html: string, nonce: string): string =>
  html.replace(/<script(?=[\t\n\f\r />])(?:"[^"]*"|'[^']*'|[^'"<>])*>/gi, (tag: string): string => {
    const stripped: string = tag.replace(/\s+nonce\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)/gi, '');
    const closeIdx: number = stripped.lastIndexOf('>');
    if (closeIdx < 0) return stripped;
    return `${stripped.slice(0, closeIdx)} nonce="${nonce}">`;
  });

const buildMissingRuntimeScriptTags = (
  html: string,
  runtimes: ReadonlyArray<GenUiLiveRuntimeName>,
  nonce: string,
): string => {
  const tags: string[] = [];
  for (const rt of runtimes) {
    if (rt === 'motion') continue;
    const url: string = canonicalGenUiLiveRuntimeUrl(rt);
    if (!html.includes(url)) {
      tags.push(`<script nonce="${nonce}" src="${url}"></script>`);
    }
  }
  return tags.join('\n');
};

const assembleLiveDocument = (html: string, headInjection: string, displayMode: string): string => {
  const headMatch: RegExpExecArray | null =
    /^(?:<!doctype\s+html\s*>\s*)?(?:<html(?:\s[^>]*)?>\s*)?<head(?:\s[^>]*)?>/i.exec(html);
  let out: string = html;
  if (headMatch !== null) {
    const pos: number = headMatch.index + headMatch[0].length;
    out = out.slice(0, pos) + '\n' + headInjection + '\n' + out.slice(pos);
  } else {
    const htmlMatch: RegExpExecArray | null = /^(?:<!doctype\s+html\s*>\s*)?<html(?:\s[^>]*)?>/i.exec(out);
    if (htmlMatch !== null) {
      const pos: number = htmlMatch.index + htmlMatch[0].length;
      out = out.slice(0, pos) + '\n<head>\n' + headInjection + '\n</head>\n' + out.slice(pos);
    } else {
      return [
        '<!DOCTYPE html>',
        '<html>',
        '<head>',
        headInjection,
        '</head>',
        `<body data-amber-display-mode="${displayMode}">`,
        out,
        '</body>',
        '</html>',
      ].join('\n');
    }
  }
  const bodyMatch: RegExpExecArray | null = /<body\b[^>]*>/i.exec(out);
  if (bodyMatch !== null && !bodyMatch[0].toLowerCase().includes('data-amber-display-mode')) {
    const closeIdx: number = bodyMatch[0].lastIndexOf('>');
    const updatedTag: string = `${bodyMatch[0].slice(0, closeIdx)} data-amber-display-mode="${displayMode}">`;
    out = out.slice(0, bodyMatch.index) + updatedTag + out.slice(bodyMatch.index + bodyMatch[0].length);
  }
  return out;
};

export interface PrepareGenUiLiveOptions {
  rawHtml: string;
  runtimes: ReadonlyArray<string>;
  theme: GenUiLiveThemeTokens;
  displayMode?: 'inline' | 'fullscreen';
  channelToken: string;
  nonce: string;
  documentId: string;
  maxChars?: number;
  availableRuntimes?: ReadonlySet<GenUiLiveRuntimeName>;
}

/**
 * Second-layer strict offline sandbox validator & document assembler (Contract W3).
 * Never relaxes network isolation or falls back to remote CDNs.
 */
export const prepareGenUiLiveInlineDocument = (opts: PrepareGenUiLiveOptions): GenUiLivePreparationOutcome => {
  const trimmed: string = opts.rawHtml.trim();
  if (trimmed.length === 0) {
    return { valid: false, reason: 'empty live html', prepared: null };
  }
  const effectiveMaxChars: number = Math.min(GENUI_MAX_LIVE_BYTES, Math.max(1000, Math.trunc(opts.maxChars ?? GENUI_DEFAULT_MAX_LIVE_CHARS)));
  if (trimmed.length > effectiveMaxChars) {
    return { valid: false, reason: `live html exceeds maxWidgetCodeChars (${effectiveMaxChars})`, prepared: null };
  }
  if (utf8ByteLength(trimmed) > GENUI_MAX_LIVE_BYTES) {
    return { valid: false, reason: 'live html exceeds 64 KiB cap', prepared: null };
  }

  const rewritten: string = rewriteGenUiLiveRuntimeUrls(trimmed);

  for (const rule of INLINE_LIVE_BLOCKED_PATTERNS) {
    if (rule.regex.test(rewritten)) {
      return { valid: false, reason: rule.reason, prepared: null };
    }
  }
  if (EXTERNAL_URL_OUTSIDE_LOCAL_RUNTIME.test(rewritten)) {
    return { valid: false, reason: 'external network URL is not allowed in offline live widget', prepared: null };
  }

  const normalizedRuntimes: GenUiLiveRuntimeName[] = normalizeLiveRuntimes(opts.runtimes);
  if (opts.runtimes.some(rt => !normalizedRuntimes.includes(rt.trim().toLowerCase() as GenUiLiveRuntimeName))) {
    return { valid: false, reason: 'unknown runtime', prepared: null };
  }
  const referencedRuntimes = new Set<GenUiLiveRuntimeName>(normalizedRuntimes);
  const scriptErr: string | null = validateScriptsAndImports(rewritten, referencedRuntimes);
  if (scriptErr !== null) {
    return { valid: false, reason: scriptErr, prepared: null };
  }

  for (const rt of referencedRuntimes) {
    // Legacy v2 full-html URLs were themselves declarations. Canonical paths require runtime[].
    if (!normalizedRuntimes.includes(rt) && (rt === 'vchart' || trimmed.includes(canonicalGenUiLiveRuntimeUrl(rt)))) {
      return { valid: false, reason: 'runtime requires explicit declaration', prepared: null };
    }
  }
  if (opts.availableRuntimes !== undefined) {
    let missing: GenUiLiveRuntimeName | null = null;
    referencedRuntimes.forEach((rt: GenUiLiveRuntimeName): void => {
      if (!opts.availableRuntimes!.has(rt) && missing === null) missing = rt;
    });
    if (missing !== null) {
      return { valid: false, reason: `missing bundled offline runtime: ${missing}`, prepared: null };
    }
  }

  const displayMode: 'inline' | 'fullscreen' = opts.displayMode ?? 'inline';
  const metaCsp: string = buildGenUiLiveMetaCsp(opts.nonce);
  const noncedHtml: string = injectNonceIntoScripts(rewritten, opts.nonce);
  const runtimeTags: string = buildMissingRuntimeScriptTags(noncedHtml, normalizedRuntimes, opts.nonce);

  const headInjection: string = [
    `<meta http-equiv="Content-Security-Policy" content="${escapeAttr(metaCsp)}">`,
    `<meta http-equiv="Content-Security-Policy" content="${escapeAttr(GENUI_LIVE_SCRIPT_SOURCE_POLICY)}">`,
    '<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">',
    buildGenUiLiveThemeStyleBlock(opts.theme),
    LIVE_KIT,
    buildGenUiMcpPageBootstrapHtml(opts.nonce, opts.channelToken, displayMode),
    runtimeTags,
  ].filter((s: string): boolean => s.length > 0).join('\n');

  const assembled: string = assembleLiveDocument(noncedHtml, headInjection, displayMode);
  const safeDocId: string = opts.documentId.replace(/[^A-Za-z0-9_-]/g, '') || 'doc';
  return {
    valid: true,
    reason: null,
    prepared: {
      html: assembled,
      nonce: opts.nonce,
      contentSecurityPolicy: buildGenUiLiveHeaderCsp(opts.nonce),
      responseHeaders: buildGenUiLiveResponseHeaders(opts.nonce),
      documentUrl: `${GENUI_LIVE_DOC_BASE_URL}${safeDocId}`,
      declaredRuntimes: Array.from(referencedRuntimes),
    },
  };
};

// ===== Deterministic Inline Height Policy (Contract W3 #5) =====

export class GenUiLiveHeightPolicy {
  readonly maxInlineHeight: number;
  private currentHeightValue: number;
  private exceedsCapValue: boolean = false;
  private widthBucket: number = 0;
  private recentHeightsAtWidth: number[] = [];
  private oscillationLockedHeight: number | null = null;

  constructor(
    configuredMaxHeight: number = GENUI_LIVE_INLINE_MAX_HEIGHT_VP,
    initialHeight: number | null = null,
  ) {
    this.maxInlineHeight = Math.min(
      Math.max(Math.trunc(configuredMaxHeight), GENUI_LIVE_INLINE_MIN_HEIGHT_VP),
      GENUI_LIVE_INLINE_MAX_HEIGHT_VP,
    );
    const seed: number = initialHeight !== null && Number.isFinite(initialHeight) && initialHeight > 0
      ? initialHeight
      : GENUI_LIVE_DEFAULT_HEIGHT_VP;
    this.currentHeightValue = Math.min(Math.max(Math.ceil(seed), GENUI_LIVE_INLINE_MIN_HEIGHT_VP), this.maxInlineHeight);
  }

  get currentHeight(): number { return this.currentHeightValue; }
  get exceedsInlineCap(): boolean { return this.exceedsCapValue; }

  updateWidth(width: number): void {
    if (!Number.isFinite(width) || width <= 0) return;
    const bucket: number = Math.round(width / 4) * 4;
    if (bucket !== this.widthBucket) {
      this.widthBucket = bucket;
      this.recentHeightsAtWidth = [];
      this.oscillationLockedHeight = null;
    }
  }

  applyReportedHeight(rawHeight: number, reportedGeneration: number, activeGeneration: number): number | null {
    if (reportedGeneration !== activeGeneration) return null;
    if (!Number.isFinite(rawHeight) || rawHeight <= 0) return null;

    if (rawHeight > this.maxInlineHeight + 1) {
      this.exceedsCapValue = true;
    }
    const clamped: number = Math.min(
      Math.max(Math.ceil(rawHeight), GENUI_LIVE_INLINE_MIN_HEIGHT_VP),
      this.maxInlineHeight,
    );

    if (this.oscillationLockedHeight !== null) {
      if (clamped > this.oscillationLockedHeight + GENUI_LIVE_HEIGHT_DELTA_THRESHOLD_VP) {
        this.oscillationLockedHeight = clamped;
        this.currentHeightValue = clamped;
        return clamped;
      }
      return null;
    }

    if (Math.abs(clamped - this.currentHeightValue) <= GENUI_LIVE_HEIGHT_DELTA_THRESHOLD_VP) {
      return null;
    }

    this.recentHeightsAtWidth.push(clamped);
    if (this.recentHeightsAtWidth.length > 6) {
      this.recentHeightsAtWidth.shift();
    }
    if (this.recentHeightsAtWidth.length >= 4) {
      const len: number = this.recentHeightsAtWidth.length;
      const t0: number = this.recentHeightsAtWidth[len - 4];
      const t1: number = this.recentHeightsAtWidth[len - 3];
      const t2: number = this.recentHeightsAtWidth[len - 2];
      const t3: number = this.recentHeightsAtWidth[len - 1];
      const reversedTwice: boolean = ((t1 - t0) * (t2 - t1) < 0) && ((t2 - t1) * (t3 - t2) < 0);
      if (reversedTwice) {
        const locked: number = Math.max(t0, t1, t2, t3);
        this.oscillationLockedHeight = locked;
        this.exceedsCapValue = true;
        if (Math.abs(locked - this.currentHeightValue) > 0.5) {
          this.currentHeightValue = locked;
          return locked;
        }
        return null;
      }
    }

    this.currentHeightValue = clamped;
    return clamped;
  }
}

// ===== Process-Wide Web & Live Pool Policy (Contract W3 #4) =====

export type GenUiPoolSlotKind = 'web_preview' | 'live_interactive';

export interface GenUiPoolSlotRecord {
  slotKey: string;
  kind: GenUiPoolSlotKind;
  visible: boolean;
  protected: boolean;
  lastTouchedAtMs: number;
  offscreenSinceMs: number | null;
  crashRebuilds: number;
}

export interface GenUiPoolAcquireResult {
  granted: boolean;
  evictedSlotKeys: string[];
}

export class GenUiLivePoolPolicy {
  private readonly maxInlineWeb: number;
  private readonly maxInteractiveLive: number;
  private readonly maxStateCache: number;
  private readonly slots: Map<string, GenUiPoolSlotRecord> = new Map<string, GenUiPoolSlotRecord>();
  private readonly stateCache: Map<string, string> = new Map<string, string>();
  private peakTotalWeb: number = 0;
  private peakInteractiveLive: number = 0;

  constructor(
    maxInlineWeb: number = GENUI_POOL_MAX_INLINE_WEB,
    maxInteractiveLive: number = GENUI_POOL_MAX_INTERACTIVE_LIVE,
    maxStateCache: number = GENUI_POOL_MAX_STATE_CACHE,
  ) {
    this.maxInlineWeb = maxInlineWeb;
    this.maxInteractiveLive = maxInteractiveLive;
    this.maxStateCache = maxStateCache;
  }

  activeTotalCount(): number { return this.slots.size; }
  activeLiveCount(): number {
    let n: number = 0;
    this.slots.forEach((slot: GenUiPoolSlotRecord): void => {
      if (slot.kind === 'live_interactive') n++;
    });
    return n;
  }
  getPeakTotalWeb(): number { return this.peakTotalWeb; }
  getPeakInteractiveLive(): number { return this.peakInteractiveLive; }
  hasSlot(slotKey: string): boolean { return this.slots.has(slotKey); }

  acquire(
    slotKey: string,
    kind: GenUiPoolSlotKind,
    nowMs: number,
    isProtected: boolean = false,
  ): GenUiPoolAcquireResult {
    const existing: GenUiPoolSlotRecord | undefined = this.slots.get(slotKey);
    if (existing !== undefined) {
      existing.visible = true;
      existing.offscreenSinceMs = null;
      existing.lastTouchedAtMs = nowMs;
      if (isProtected) existing.protected = true;
      return { granted: true, evictedSlotKeys: [] };
    }

    const evicted: string[] = [];
    const findVictim = (onlyLive: boolean): GenUiPoolSlotRecord | null => {
      let best: GenUiPoolSlotRecord | null = null;
      this.slots.forEach((candidate: GenUiPoolSlotRecord): void => {
        if (onlyLive && candidate.kind !== 'live_interactive') return;
        if (candidate.protected || candidate.visible) return;
        if (best === null || candidate.lastTouchedAtMs < best.lastTouchedAtMs) {
          best = candidate;
        }
      });
      return best;
    };

    if (kind === 'live_interactive') {
      while (this.activeLiveCount() >= this.maxInteractiveLive) {
        const victim: GenUiPoolSlotRecord | null = findVictim(true);
        if (victim === null) return { granted: false, evictedSlotKeys: evicted };
        this.slots.delete(victim.slotKey);
        evicted.push(victim.slotKey);
      }
    }

    while (this.activeTotalCount() >= this.maxInlineWeb) {
      const victim: GenUiPoolSlotRecord | null = findVictim(false);
      if (victim === null) return { granted: false, evictedSlotKeys: evicted };
      this.slots.delete(victim.slotKey);
      evicted.push(victim.slotKey);
    }

    this.slots.set(slotKey, {
      slotKey,
      kind,
      visible: true,
      protected: isProtected,
      lastTouchedAtMs: nowMs,
      offscreenSinceMs: null,
      crashRebuilds: 0,
    });
    this.peakTotalWeb = Math.max(this.peakTotalWeb, this.activeTotalCount());
    this.peakInteractiveLive = Math.max(this.peakInteractiveLive, this.activeLiveCount());
    return { granted: true, evictedSlotKeys: evicted };
  }

  setVisibility(slotKey: string, visible: boolean, nowMs: number): void {
    const slot: GenUiPoolSlotRecord | undefined = this.slots.get(slotKey);
    if (slot === undefined) return;
    slot.visible = visible;
    slot.lastTouchedAtMs = nowMs;
    slot.offscreenSinceMs = visible ? null : (slot.offscreenSinceMs ?? nowMs);
  }

  setProtected(slotKey: string, isProtected: boolean, nowMs: number): void {
    const slot: GenUiPoolSlotRecord | undefined = this.slots.get(slotKey);
    if (slot === undefined) return;
    slot.protected = isProtected;
    slot.lastTouchedAtMs = nowMs;
  }

  release(slotKey: string): void {
    this.slots.delete(slotKey);
  }

  reclaimExpiredOffscreen(nowMs: number, idleMs: number = GENUI_POOL_OFFSCREEN_RECLAIM_MS): string[] {
    const reclaimed: string[] = [];
    this.slots.forEach((slot: GenUiPoolSlotRecord): void => {
      if (!slot.visible && !slot.protected && slot.offscreenSinceMs !== null &&
        nowMs - slot.offscreenSinceMs >= idleMs) {
        reclaimed.push(slot.slotKey);
      }
    });
    for (const key of reclaimed) {
      this.slots.delete(key);
    }
    return reclaimed;
  }

  evictUnderMemoryPressure(): string[] {
    const evicted: string[] = [];
    this.slots.forEach((slot: GenUiPoolSlotRecord): void => {
      if (!slot.visible && !slot.protected) {
        evicted.push(slot.slotKey);
      }
    });
    for (const key of evicted) {
      this.slots.delete(key);
    }
    return evicted;
  }

  /**
   * Records a renderer crash for a slot. Returns true if a single rebuild is allowed,
   * false if the rebuild cap (1) is exhausted and the slot must degrade to fallback.
   */
  recordRendererCrash(slotKey: string): boolean {
    const slot: GenUiPoolSlotRecord | undefined = this.slots.get(slotKey);
    if (slot === undefined) return false;
    slot.crashRebuilds++;
    return slot.crashRebuilds <= GENUI_POOL_MAX_CRASH_REBUILDS;
  }

  saveState(cacheKey: string, stateJson: string): boolean {
    if (stateJson.length === 0 || utf8ByteLength(stateJson) > GENUI_POOL_MAX_STATE_BYTES) return false;
    try {
      JSON.parse(stateJson);
    } catch (_err) {
      return false;
    }
    if (this.stateCache.has(cacheKey)) {
      this.stateCache.delete(cacheKey);
    }
    this.stateCache.set(cacheKey, stateJson);
    while (this.stateCache.size > this.maxStateCache) {
      const oldest: IteratorResult<string> = this.stateCache.keys().next();
      if (oldest.done) break;
      this.stateCache.delete(oldest.value);
    }
    return true;
  }

  loadState(cacheKey: string): string | null {
    const val: string | undefined = this.stateCache.get(cacheKey);
    if (val === undefined) return null;
    // Refresh LRU order
    this.stateCache.delete(cacheKey);
    this.stateCache.set(cacheKey, val);
    return val;
  }
}

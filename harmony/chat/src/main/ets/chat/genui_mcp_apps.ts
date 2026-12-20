// genui_mcp_apps — Pure host-side MCP Apps SEP-1865 JSON-RPC 2.0 Bridge (13 methods)
// 1:1 port of S/GenUIMCPAppsBridge.swift (amber-macos@63c4d354). Pure ArkTS, zero SDK deps.

import type { JsonObject, JsonValue } from './json.ts';
import { checkGenUiJsonSafety } from './genui_validator.ts';
import { utf8ByteLength } from './miniapp/miniapp_models.ts';

export const GENUI_MCP_HANDLER_NAME: string = 'amberMcpAppsBridge';
export const GENUI_MCP_PROTOCOL_VERSION: string = '2026-01-26';
export const GENUI_MCP_MAX_INBOUND_BYTES: number = 32 * 1024;
export const GENUI_MCP_MAX_EXPORTED_STATE_BYTES: number = 16 * 1024;
export const GENUI_MCP_MAX_MODEL_CONTEXT_BYTES: number = 8 * 1024;
export const GENUI_MCP_MAX_MESSAGE_CHARS: number = 2000;

export type GenUiMcpDisplayMode = 'inline' | 'fullscreen';

export interface GenUiMcpHostContext {
  theme: string;
  styles: Record<string, string>;
  viewportWidth: number;
  safeAreaTop: number;
  safeAreaBottom: number;
  displayMode: GenUiMcpDisplayMode;
  platform: string;
  surfaceId: string;
  revision: number;
}

export interface GenUiMcpPendingMessageConfirmation {
  surfaceId: string;
  revision: number;
  text: string;
  stagedModelContext: Record<string, string | number | boolean>;
}

export interface GenUiMcpOutboundNotification {
  jsonrpc: '2.0';
  method: string;
  params: JsonObject;
}

export interface GenUiMcpBridgeCallbacks {
  onInitialized?: () => void;
  onSizeChanged?: (height: number, hostGeneration: number) => void;
  onRequestDisplayMode?: (requested: GenUiMcpDisplayMode) => GenUiMcpDisplayMode;
  onUpdateModelContext?: (filteredContext: Record<string, string | number | boolean>) => void;
  onMessageRequested?: (confirmation: GenUiMcpPendingMessageConfirmation) => boolean;
  onLiveStateSynced?: (stateJson: string) => void;
  onDeliverNotification?: (notification: GenUiMcpOutboundNotification) => void;
}

const FORBIDDEN_CONTEXT_KEYS: ReadonlySet<string> = new Set<string>([
  '__proto__', 'constructor', 'prototype',
  'token', 'cookie', 'dom', 'html', 'secret', 'password',
]);

const isJsonObj = (v: JsonValue | undefined): v is JsonObject =>
  v !== null && v !== undefined && typeof v === 'object' && !Array.isArray(v);

const jsStringLiteral = (value: string): string =>
  JSON.stringify(value).replace(/\u2028/g, '\\u2028').replace(/\u2029/g, '\\u2029');

export const hostContextToJsonObject = (ctx: GenUiMcpHostContext): JsonObject => ({
  theme: ctx.theme,
  styles: ctx.styles,
  viewport: { width: Math.round(ctx.viewportWidth) },
  safeAreaInsets: {
    top: Math.round(ctx.safeAreaTop),
    bottom: Math.round(ctx.safeAreaBottom),
  },
  displayMode: ctx.displayMode,
  platform: ctx.platform,
  surfaceId: ctx.surfaceId,
  revision: ctx.revision,
});

export const filterGenUiMcpModelContext = (
  raw: JsonValue | undefined,
): Record<string, string | number | boolean> | null => {
  if (!isJsonObj(raw)) return null;
  if (utf8ByteLength(JSON.stringify(raw)) > GENUI_MCP_MAX_MODEL_CONTEXT_BYTES) return null;
  const filtered: Record<string, string | number | boolean> = {};
  let count: number = 0;
  for (const key of Object.keys(raw)) {
    const trimmed: string = key.trim();
    if (trimmed.length === 0 || trimmed.length > 48 || FORBIDDEN_CONTEXT_KEYS.has(trimmed.toLowerCase())) {
      continue;
    }
    const val: JsonValue = raw[key];
    if (typeof val === 'string') {
      filtered[trimmed] = val.slice(0, 512);
      count++;
    } else if (typeof val === 'boolean') {
      filtered[trimmed] = val;
      count++;
    } else if (typeof val === 'number' && Number.isFinite(val)) {
      filtered[trimmed] = val;
      count++;
    }
    if (count >= 24) break;
  }
  return filtered;
};

export const extractGenUiMcpUserMessageText = (params: JsonObject): string | null => {
  const direct: JsonValue | undefined = params['text'];
  if (typeof direct === 'string') {
    const t: string = direct.trim();
    return t.length > 0 ? t.slice(0, GENUI_MCP_MAX_MESSAGE_CHARS) : null;
  }
  const content: JsonValue | undefined = params['content'];
  if (isJsonObj(content) && typeof content['text'] === 'string') {
    const t: string = content['text'].trim();
    return t.length > 0 ? t.slice(0, GENUI_MCP_MAX_MESSAGE_CHARS) : null;
  }
  if (Array.isArray(content)) {
    const parts: string[] = [];
    for (const item of content) {
      if (isJsonObj(item) && typeof item['text'] === 'string') {
        const t: string = item['text'].trim();
        if (t.length > 0) parts.push(t);
      }
    }
    const joined: string = parts.join('\n').trim();
    return joined.length > 0 ? joined.slice(0, GENUI_MCP_MAX_MESSAGE_CHARS) : null;
  }
  return null;
};

const rpcError = (id: JsonValue, code: number, message: string): JsonObject => ({
  jsonrpc: '2.0',
  id,
  error: { code, message },
});

const rpcResult = (id: JsonValue, result: JsonObject): JsonObject => ({
  jsonrpc: '2.0',
  id,
  result,
});

/**
 * Pure JSON-RPC 2.0 host bridge controller supporting all 13 MCP Apps Bridge methods/notifications.
 * Strictly enforces host-owned document generation, channel token, handshake order,
 * typed request ID deduplication, 32 KiB cap, and hard denial of `tools/call`.
 */
export class GenUiMcpAppsBridge {
  readonly surfaceId: string;
  readonly revision: number;
  private activeGenerationValue: number = 0;
  private initializedGenerationValue: number | null = null;
  private didNegotiate: boolean = false;
  private acceptsBusinessMessages: boolean = true;
  private channelToken: string = '';
  private hostContextValue: GenUiMcpHostContext;
  private stagedModelContextValue: Record<string, string | number | boolean> = {};
  private handledRequestIds: Set<string> = new Set<string>();
  private queuedOutbound: GenUiMcpOutboundNotification[] = [];
  private callbacks: GenUiMcpBridgeCallbacks;

  constructor(hostContext: GenUiMcpHostContext, callbacks: GenUiMcpBridgeCallbacks = {}) {
    this.surfaceId = hostContext.surfaceId;
    this.revision = hostContext.revision;
    this.hostContextValue = hostContext;
    this.callbacks = callbacks;
  }

  get activeGeneration(): number { return this.activeGenerationValue; }
  get hostContext(): GenUiMcpHostContext { return this.hostContextValue; }
  get stagedModelContext(): Record<string, string | number | boolean> { return this.stagedModelContextValue; }
  get isInitializedForActiveGeneration(): boolean {
    return this.initializedGenerationValue === this.activeGenerationValue && this.activeGenerationValue > 0;
  }

  beginGeneration(channelToken: string): number {
    this.activeGenerationValue++;
    this.channelToken = channelToken;
    this.resetDocumentState();
    return this.activeGenerationValue;
  }

  invalidateCurrentGeneration(): void {
    this.activeGenerationValue++;
    this.channelToken = '';
    this.resetDocumentState();
  }

  stopAcceptingBusinessMessages(): void {
    this.acceptsBusinessMessages = false;
  }

  private resetDocumentState(): void {
    this.initializedGenerationValue = null;
    this.didNegotiate = false;
    this.acceptsBusinessMessages = true;
    this.handledRequestIds.clear();
    this.stagedModelContextValue = {};
    this.queuedOutbound = [];
  }

  /**
   * Entry point for ArkWeb `javaScriptProxy`: verifies channel token and host generation before JSON-RPC dispatch.
   */
  handleProxyEnvelope(
    token: string,
    payloadJson: string,
    hostGeneration: number,
  ): string | null {
    if (token.length === 0 || token !== this.channelToken) {
      return JSON.stringify(rpcError(null, -32001, 'untrusted bridge channel token'));
    }
    if (utf8ByteLength(payloadJson) > GENUI_MCP_MAX_INBOUND_BYTES) {
      return JSON.stringify(rpcError(null, -32602, 'payload exceeds 32 KiB limit'));
    }
    if (checkGenUiJsonSafety(payloadJson) !== null) {
      return JSON.stringify(rpcError(null, -32600, 'invalid json-rpc envelope'));
    }
    let parsed: JsonValue;
    try {
      parsed = JSON.parse(payloadJson) as JsonValue;
    } catch (_err) {
      return JSON.stringify(rpcError(null, -32600, 'invalid json-rpc payload'));
    }
    if (!isJsonObj(parsed)) {
      return JSON.stringify(rpcError(null, -32600, 'invalid json-rpc payload'));
    }
    const response: JsonObject | null = this.handleInboundMessage(parsed, hostGeneration);
    return response !== null ? JSON.stringify(response) : null;
  }

  handleInboundMessage(body: JsonObject, fromGeneration: number): JsonObject | null {
    const hasId: boolean = 'id' in body && body['id'] !== undefined;
    const rawId: JsonValue = hasId ? body['id'] : null;
    const isRequest: boolean = hasId && rawId !== null;

    let requestIdKey: string | null = null;
    if (isRequest) {
      if (typeof rawId === 'string') {
        requestIdKey = `string:${rawId}`;
      } else if (typeof rawId === 'number' && Number.isFinite(rawId)) {
        requestIdKey = `number:${rawId}`;
      }
    }

    if (fromGeneration !== this.activeGenerationValue) {
      return isRequest ? rpcError(rawId, -32002, 'stale document generation') : null;
    }

    if (utf8ByteLength(JSON.stringify(body)) > GENUI_MCP_MAX_INBOUND_BYTES) {
      return isRequest ? rpcError(rawId, -32602, 'payload exceeds 32 KiB limit') : null;
    }

    const jsonrpc: JsonValue | undefined = body['jsonrpc'];
    const method: JsonValue | undefined = body['method'];
    if (jsonrpc !== '2.0' || typeof method !== 'string' || method.length === 0) {
      return isRequest ? rpcError(rawId, -32600, 'invalid json-rpc 2.0 envelope') : null;
    }

    if (isRequest) {
      if (requestIdKey === null) {
        return rpcError(null, -32600, 'invalid request id');
      }
      if (this.handledRequestIds.has(requestIdKey)) {
        return rpcError(rawId, -32600, 'duplicate request id');
      }
      this.handledRequestIds.add(requestIdKey);
    }

    const rawParams: JsonValue | undefined = body['params'];
    if (rawParams !== undefined && rawParams !== null && !isJsonObj(rawParams)) {
      return isRequest ? rpcError(rawId, -32602, 'params must be an object') : null;
    }
    const params: JsonObject = isJsonObj(rawParams) ? rawParams : {};

    if (
      method === 'ui/notifications/size-changed' ||
      method === 'ui/request-display-mode' ||
      method === 'ui/update-model-context' ||
      method === 'ui/message' ||
      method === 'amber/live-state-sync'
    ) {
      if (!this.isInitializedForActiveGeneration || !this.acceptsBusinessMessages) {
        return isRequest ? rpcError(rawId, -32001, 'document is not initialized') : null;
      }
    }

    switch (method) {
      case 'ui/initialize': {
        if (!isRequest) return null;
        if (this.didNegotiate || params['protocolVersion'] !== GENUI_MCP_PROTOCOL_VERSION) {
          return rpcError(rawId, -32602, 'unexpected initialization or protocol version');
        }
        this.didNegotiate = true;
        return rpcResult(rawId, {
          protocolVersion: GENUI_MCP_PROTOCOL_VERSION,
          hostInfo: { name: 'Amber', version: '2.0.0' },
          hostCapabilities: {
            availableDisplayModes: ['inline', 'fullscreen'],
            updateModelContext: true,
            message: true,
          },
          hostContext: hostContextToJsonObject(this.hostContextValue),
        });
      }

      case 'ui/notifications/initialized': {
        if (isRequest) return rpcError(rawId, -32600, 'initialized must be a notification');
        if (!this.didNegotiate || this.isInitializedForActiveGeneration) return null;
        this.initializedGenerationValue = fromGeneration;
        this.flushQueuedNotifications();
        this.callbacks.onInitialized?.();
        return null;
      }

      case 'ui/notifications/size-changed': {
        if (isRequest) return rpcError(rawId, -32600, 'size-changed must be a notification');
        const h: JsonValue | undefined = params['height'];
        if (typeof h === 'number' && Number.isFinite(h) && h > 0) {
          this.callbacks.onSizeChanged?.(h, fromGeneration);
        }
        return null;
      }

      case 'ui/request-display-mode': {
        if (!isRequest) return null;
        const modeVal: JsonValue | undefined = params['mode'];
        if (modeVal !== 'inline' && modeVal !== 'fullscreen') {
          return rpcError(rawId, -32602, "display mode must be 'inline' or 'fullscreen'");
        }
        const actual: GenUiMcpDisplayMode = this.callbacks.onRequestDisplayMode !== undefined
          ? this.callbacks.onRequestDisplayMode(modeVal)
          : this.hostContextValue.displayMode;
        return rpcResult(rawId, { mode: actual });
      }

      case 'ui/update-model-context': {
        if (!isRequest) return null;
        const filtered: Record<string, string | number | boolean> | null = filterGenUiMcpModelContext(params['content']);
        if (filtered === null) {
          return rpcError(rawId, -32602, 'invalid or oversized model context');
        }
        this.stagedModelContextValue = filtered;
        this.callbacks.onUpdateModelContext?.(filtered);
        return rpcResult(rawId, { accepted: true });
      }

      case 'ui/message': {
        if (!isRequest) return null;
        const text: string | null = extractGenUiMcpUserMessageText(params);
        if (text === null) {
          return rpcError(rawId, -32602, 'ui/message requires non-empty text content');
        }
        const confirmation: GenUiMcpPendingMessageConfirmation = {
          surfaceId: this.surfaceId,
          revision: this.revision,
          text,
          stagedModelContext: this.stagedModelContextValue,
        };
        const accepted: boolean = this.callbacks.onMessageRequested?.(confirmation) === true;
        if (!accepted) {
          return rpcError(rawId, -32001, 'native confirmation is unavailable');
        }
        return rpcResult(rawId, { status: 'pending_user_confirmation' });
      }

      case 'amber/live-state-sync': {
        const stateJson: JsonValue | undefined = params['stateJson'];
        if (typeof stateJson === 'string' && stateJson.length > 0 &&
          utf8ByteLength(stateJson) <= GENUI_MCP_MAX_EXPORTED_STATE_BYTES) {
          try {
            JSON.parse(stateJson);
            this.callbacks.onLiveStateSynced?.(stateJson);
          } catch (_err) {
            // Ignore malformed state JSON
          }
        }
        return null;
      }

      case 'tools/call':
        return isRequest ? rpcError(rawId, -32001, 'tools/call is disabled by host capability policy') : null;

      default:
        return isRequest ? rpcError(rawId, -32601, `method not found: ${method}`) : null;
    }
  }

  // ===== Outbound Host -> Page Notifications =====

  sendToolInputPartial(partial: JsonObject): void {
    this.enqueueOrSendNotification('ui/notifications/tool-input-partial', partial);
  }

  sendToolInput(input: JsonObject): void {
    this.enqueueOrSendNotification('ui/notifications/tool-input', input);
  }

  sendToolResult(sanitizedResult: JsonObject): void {
    this.enqueueOrSendNotification('ui/notifications/tool-result', sanitizedResult);
  }

  updateHostContext(next: GenUiMcpHostContext): void {
    this.hostContextValue = next;
    this.enqueueOrSendNotification('ui/notifications/host-context-changed', hostContextToJsonObject(next));
  }

  sendResourceTeardown(): void {
    this.stopAcceptingBusinessMessages();
    if (!this.isInitializedForActiveGeneration) return;
    this.callbacks.onDeliverNotification?.({
      jsonrpc: '2.0',
      method: 'ui/resource-teardown',
      params: { surfaceId: this.surfaceId },
    });
  }

  private enqueueOrSendNotification(method: string, params: JsonObject): void {
    const msg: GenUiMcpOutboundNotification = { jsonrpc: '2.0', method, params };
    if (!this.isInitializedForActiveGeneration) {
      if (this.queuedOutbound.length >= 16) this.queuedOutbound.shift();
      this.queuedOutbound.push(msg);
      return;
    }
    this.callbacks.onDeliverNotification?.(msg);
  }

  private flushQueuedNotifications(): void {
    if (this.queuedOutbound.length === 0) return;
    const pending: GenUiMcpOutboundNotification[] = this.queuedOutbound.slice();
    this.queuedOutbound = [];
    for (const msg of pending) {
      this.callbacks.onDeliverNotification?.(msg);
    }
  }
}

/**
 * Generates the page-world bootstrap script injected with the per-document nonce BEFORE user scripts:
 * 1. Hardens offline runtime by disabling WebRTC, EventSource, sendBeacon, fetch, XHR, WebSocket, ServiceWorker.
 * 2. Exposes frozen `window.amberMcpApps` JSON-RPC 2.0 transport bridged over `amberMcpAppsBridge`.
 * 3. Runs 120ms coalesced ResizeObserver, state export/restore hooks, and theme hot-swap without reload.
 */
export const buildGenUiMcpPageBootstrapHtml = (
  nonce: string,
  channelToken: string,
  displayMode: GenUiMcpDisplayMode,
): string => {
  const safeToken: string = jsStringLiteral(channelToken);
  const safeMode: string = jsStringLiteral(displayMode);
  return [
    `<script nonce="${nonce}">`,
    '(function(){',
    "  'use strict';",
    '  const disabled = { value: undefined, writable: false, configurable: false };',
    '  function disableProp(target, name) {',
    '    if (!target) return;',
    '    try {',
    '      for (let owner = Object.getPrototypeOf(target); owner; owner = Object.getPrototypeOf(owner)) {',
    '        if (Object.getOwnPropertyDescriptor(owner, name)) {',
    '          try { Object.defineProperty(owner, name, disabled); } catch (_) {}',
    '        }',
    '      }',
    '      Object.defineProperty(target, name, disabled);',
    '    } catch (_) {}',
    '  }',
    "  ['RTCPeerConnection','webkitRTCPeerConnection','RTCDataChannel','EventSource','XMLHttpRequest','WebSocket','fetch'].forEach(function(n){ disableProp(window, n); });",
    "  disableProp(navigator, 'sendBeacon');",
    "  disableProp(navigator, 'serviceWorker');",
    `  const TOKEN = ${safeToken};`,
    '  let nextRpcId = 1;',
    '  const pending = new Map();',
    '  const listeners = new Set();',
    '  let cleanup = null;',
    '  let closed = false;',
    '  let inlineFocus = null;',
    '  let isFullscreen = false;',
    "  document.addEventListener('focusin', function(ev) {",
    "    if (!isFullscreen && document.body && document.body.getAttribute('data-amber-display-mode') !== 'fullscreen' && ev.target instanceof HTMLElement) {",
    '      inlineFocus = ev.target;',
    '    }',
    '  });',
    '  window.__amberTrackLiveFullscreen = function(v) { isFullscreen = !!v; };',
    '  window.__amberRestoreLiveInlineFocus = function() {',
    '    if (!isFullscreen && inlineFocus && inlineFocus.isConnected) {',
    '      try { inlineFocus.focus({ preventScroll: true }); } catch (_) {}',
    '    }',
    '  };',
    '  function sendRaw(payload) {',
    `    const host = window['${GENUI_MCP_HANDLER_NAME}'];`,
    "    if (!host || typeof host.postMessage !== 'function') return;",
    '    try {',
    '      const replyStr = host.postMessage(TOKEN, JSON.stringify(payload));',
    "      if (typeof replyStr === 'string' && replyStr.length > 0) {",
    '        const reply = JSON.parse(replyStr);',
    '        if (reply && reply.id !== undefined && reply.id !== null && pending.has(reply.id)) {',
    '          const entry = pending.get(reply.id);',
    '          pending.delete(reply.id);',
    '          if (reply.error) entry.reject(reply.error); else entry.resolve(reply.result);',
    '        }',
    '      }',
    '    } catch (err) {',
    '      if (payload.id !== undefined && payload.id !== null && pending.has(payload.id)) {',
    '        const entry = pending.get(payload.id);',
    '        pending.delete(payload.id);',
    "        entry.reject({ code: -32603, message: String(err && err.message || err || 'bridge error') });",
    '      }',
    '    }',
    '  }',
    '  const api = {',
    '    request: function(method, params) {',
    '      return new Promise(function(resolve, reject) {',
    "        if (closed) { reject({ code: -32002, message: 'document closed' }); return; }",
    '        const id = nextRpcId++;',
    '        pending.set(id, { resolve: resolve, reject: reject });',
    "        sendRaw({ jsonrpc: '2.0', id: id, method: method, params: params || {} });",
    '      });',
    '    },',
    '    notify: function(method, params) {',
    "      if (!closed) sendRaw({ jsonrpc: '2.0', method: method, params: params || {} });",
    '    },',
    '    onNotification: function(fn) {',
    "      if (typeof fn === 'function') listeners.add(fn);",
    '      return function() { listeners.delete(fn); };',
    '    },',
    "    requestDisplayMode: function(mode) { return api.request('ui/request-display-mode', { mode: mode }); },",
    "    updateModelContext: function(ctx) { return api.request('ui/update-model-context', { content: ctx }); },",
    "    sendMessage: function(text) { return api.request('ui/message', { role: 'user', content: { type: 'text', text: String(text || '') } }); }",
    '  };',
    "  Object.defineProperty(window, 'amberMcpApps', { value: api, writable: false, configurable: false });",
    '  window.__amberApplyThemeTokens = function(tokens) {',
    "    if (!tokens || typeof tokens !== 'object') return;",
    '    const root = document.documentElement;',
    '    if (!root) return;',
    "    const theme = tokens.theme || (tokens.isDark === 'true' ? 'dark' : 'light');",
    "    root.setAttribute('data-theme', theme);",
    '    root.style.colorScheme = theme;',
    '    Object.keys(tokens).forEach(function(k) {',
    "      if (k.startsWith('--')) root.style.setProperty(k, String(tokens[k]));",
    '    });',
    "    try { window.dispatchEvent(new CustomEvent('amber:theme-change', { detail: { theme: theme, tokens: tokens } })); } catch (_) {}",
    '  };',
    '  window.__amberHostReceiveNotification = function(msg) {',
    "    if (!msg || typeof msg !== 'object') return;",
    "    if (msg.method === 'ui/resource-teardown') {",
    '      closed = true;',
    '      if (cleanup) cleanup();',
    "      pending.forEach(function(entry) { entry.reject({ code: -32002, message: 'document closed' }); });",
    '      pending.clear();',
    '      listeners.forEach(function(fn) { try { fn(msg); } catch (_) {} });',
    '      listeners.clear();',
    '      return;',
    '    }',
    "    if (msg.method === 'ui/notifications/host-context-changed' && msg.params) {",
    "      if (msg.params.styles && typeof msg.params.styles === 'object') window.__amberApplyThemeTokens(msg.params.styles);",
    "      if (msg.params.displayMode && document.body) document.body.setAttribute('data-amber-display-mode', String(msg.params.displayMode));",
    '    }',
    '    listeners.forEach(function(fn) { try { fn(msg); } catch (_) {} });',
    '  };',
    '  window.__amberLiveExportState = function() {',
    '    try {',
    "      if (typeof window.exportState === 'function') {",
    '        const custom = window.exportState();',
    '        return JSON.stringify(custom === undefined ? null : custom);',
    '      }',
    '      const state = {};',
    "      const inputs = document.querySelectorAll('input, select, textarea');",
    '      for (let i = 0; i < inputs.length && i < 64; i++) {',
    '        const el = inputs[i];',
    "        const key = el.id || el.name || ('input_' + i);",
    "        if (el.type === 'checkbox' || el.type === 'radio') state[key] = !!el.checked;",
    "        else if (el.type === 'range' || el.type === 'number') state[key] = Number(el.value);",
    "        else state[key] = String(el.value || '').slice(0, 512);",
    '      }',
    "      return Object.keys(state).length ? JSON.stringify({ __inputs: state }) : '';",
    "    } catch (_) { return ''; }",
    '  };',
    '  window.__amberLiveRestoreState = function(rawJson) {',
    "    if (!rawJson || typeof rawJson !== 'string') return false;",
    '    try {',
    '      const parsed = JSON.parse(rawJson);',
    "      if (typeof window.restoreState === 'function') { window.restoreState(parsed); return true; }",
    "      if (parsed && parsed.__inputs && typeof parsed.__inputs === 'object') {",
    '        const map = parsed.__inputs;',
    "        const inputs = document.querySelectorAll('input, select, textarea');",
    '        for (let i = 0; i < inputs.length && i < 64; i++) {',
    '          const el = inputs[i];',
    "          const key = el.id || el.name || ('input_' + i);",
    '          if (!(key in map)) continue;',
    "          if (el.type === 'checkbox' || el.type === 'radio') el.checked = !!map[key];",
    '          else el.value = String(map[key]);',
    "          el.dispatchEvent(new Event('input', { bubbles: true }));",
    "          el.dispatchEvent(new Event('change', { bubbles: true }));",
    '        }',
    '        return true;',
    '      }',
    '      return false;',
    '    } catch (_) { return false; }',
    '  };',
    '  function initLifecycle() {',
    `    if (document.body && !document.body.getAttribute('data-amber-display-mode')) document.body.setAttribute('data-amber-display-mode', ${safeMode});`,
    "    api.request('ui/initialize', {",
    `      protocolVersion: '${GENUI_MCP_PROTOCOL_VERSION}',`,
    "      appInfo: { name: 'amber-live-widget', version: '2.0.0' },",
    "      appCapabilities: { availableDisplayModes: ['inline', 'fullscreen'] }",
    "    }).then(function() { api.notify('ui/notifications/initialized', {}); }, function() {});",
    '    let resizeTimer = null;',
    '    let lastSentH = -1;',
    '    function measureAndSend() {',
    '      resizeTimer = null;',
    '      const body = document.body; const doc = document.documentElement;',
    '      if (!body || !doc) return;',
    '      const rect = body.getBoundingClientRect();',
    '      const h = Math.ceil(Math.max(rect.height || 0, body.scrollHeight || 0));',
    '      if (!Number.isFinite(h) || h <= 0) return;',
    '      if (Math.abs(h - lastSentH) > 2) {',
    '        lastSentH = h;',
    "        api.notify('ui/notifications/size-changed', { width: Math.ceil(rect.width || doc.clientWidth || 0), height: h });",
    '      }',
    '    }',
    '    function scheduleMeasure() {',
    '      if (resizeTimer !== null) clearTimeout(resizeTimer);',
    '      resizeTimer = setTimeout(measureAndSend, 120);',
    '    }',
    '    let resizeObserver = null;',
    "    if (typeof ResizeObserver === 'function' && document.body) {",
    '      try { resizeObserver = new ResizeObserver(scheduleMeasure); resizeObserver.observe(document.body); } catch (_) {}',
    '    }',
    '    let stateSyncTimer = null;',
    '    function scheduleStateSync() {',
    '      if (stateSyncTimer !== null) clearTimeout(stateSyncTimer);',
    '      stateSyncTimer = setTimeout(function() {',
    '        stateSyncTimer = null;',
    "        const raw = window.__amberLiveExportState ? window.__amberLiveExportState() : '';",
    `        if (raw && raw.length <= ${GENUI_MCP_MAX_EXPORTED_STATE_BYTES}) api.notify('amber/live-state-sync', { stateJson: raw });`,
    '      }, 180);',
    '    }',
    "    document.addEventListener('change', scheduleStateSync, true);",
    "    document.addEventListener('pointerup', scheduleStateSync, true);",
    '    cleanup = function() {',
    '      if (resizeObserver) resizeObserver.disconnect();',
    '      clearTimeout(resizeTimer); clearTimeout(stateSyncTimer);',
    "      document.removeEventListener('change', scheduleStateSync, true);",
    "      document.removeEventListener('pointerup', scheduleStateSync, true);",
    '    };',
    '    scheduleMeasure();',
    '  }',
    "  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', initLifecycle, { once: true });",
    '  else initLifecycle();',
    '})();',
    '</script>',
  ].join('\n');
};

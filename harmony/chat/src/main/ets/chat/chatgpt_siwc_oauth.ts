// OpenAI 官方 Sign in with ChatGPT (SIWC) 开源/本地套餐共享核心模块（纯逻辑，零平台 SDK 依赖）
// 协议参考：developers.openai.com/siwc/token-sharing-open-source

import type { HttpClient, HttpRequest } from '@amber/deepread-domain';
import type { JsonObject, JsonValue } from './json.ts';
import type { KeyValueStore } from './kv_store.ts';
import {
  base64UrlDecodeBytes,
  base64UrlEncodeBytes,
  utf8EncodeAsciiOrText,
} from './cloud_config.ts';
import { base64UrlDecodeUtf8 } from '../search/url_codec.ts';

// ===== 协议常量 =====

export const SIWC_ISSUER: string = 'https://auth.openai.com';
export const SIWC_AUTHORIZATION_ENDPOINT: string = 'https://auth.openai.com/api/accounts/authorize';
export const SIWC_TOKEN_ENDPOINT: string = 'https://auth.openai.com/api/accounts/oauth/token';
export const SIWC_OPENID_CONFIG_ENDPOINT: string = 'https://auth.openai.com/.well-known/openid-configuration';
export const SIWC_JWKS_ENDPOINT: string = 'https://auth.openai.com/.well-known/jwks.json';
export const SIWC_DEFAULT_REVOCATION_ENDPOINT: string = 'https://auth.openai.com/api/accounts/oauth/revoke';
export const SIWC_RESOURCE: string = 'https://api.openai.com/v1';
export const SIWC_MODELS_ENDPOINT: string = 'https://api.openai.com/v1/models';
export const SIWC_USAGE_SETTINGS_URL: string = 'https://chatgpt.com/settings/usage';
export const SIWC_CALLBACK_PATH: string = '/auth/callback';

export const SIWC_DYNAMIC_CLIENT_ID: string = 'dynamic_agent_client';
export const SIWC_AGENT_NAME_HINT: string = 'Amber';
export const SIWC_DIRECT_SCOPE: string = 'chatgpt.tokens.use.direct';
export const SIWC_SCOPES: ReadonlyArray<string> = [
  'openid',
  'profile',
  'email',
  'offline_access',
  'resource.invoke',
  SIWC_DIRECT_SCOPE,
];
export const SIWC_SCOPE_STRING: string = SIWC_SCOPES.join(' ');

export const SIWC_REFRESH_SKEW_MS: number = 2 * 60 * 1000;
export const SIWC_FALLBACK_TOKEN_LIFETIME_MS: number = 60 * 60 * 1000;
export const SIWC_JWT_CLOCK_SKEW_MS: number = 60 * 1000;
export const SIWC_JWKS_CACHE_TTL_MS: number = 15 * 60 * 1000;

export const SIWC_USAGE_LIMIT_EXCEEDED_CODE: string = 'subscription_sharing_usage_limit_exceeded';
export const SIWC_USAGE_UNAVAILABLE_CODE: string = 'subscription_sharing_usage_unavailable';

// 持久化键约定：
// - oauth_tokens/siwc/<providerId> 自动走 PreferencesStorage 加密仓（Asset 主密钥 + AES-GCM）
// - chatgpt_siwc_ext_agent_host_id 为设备级稳定标识，退出登录与删除 Provider 均不删除
// - chatgpt_siwc_client_id/<providerId> 保存服务端颁布的 oaiapp_...，退出登录保留以便重登复用
export const SIWC_HOST_ID_STORAGE_KEY: string = 'chatgpt_siwc_ext_agent_host_id';
export const siwcTokenStorageKey = (providerId: string): string => `oauth_tokens/siwc/${providerId}`;
export const siwcSubjectStorageKey = (providerId: string): string => `oauth_tokens/siwc_subject/${providerId}`;
export const siwcClientIdStorageKey = (providerId: string): string => `chatgpt_siwc_client_id/${providerId}`;
export const siwcFirstConfirmShownKey = (providerId: string): string => `chatgpt_siwc_first_confirm_shown/${providerId}`;

// ===== 错误与类型 =====

export type ChatGptSiwcAuthErrorCode =
  | 'not_signed_in'
  | 'missing_direct_scope'
  | 'token_expired'
  | 'refresh_failed'
  | 'id_token_invalid'
  | 'callback_invalid'
  | 'state_mismatch'
  | 'client_id_invalid'
  | 'oauth_error'
  | 'exchange_failed'
  | 'models_failed';

export class ChatGptSiwcAuthError extends Error {
  readonly code: ChatGptSiwcAuthErrorCode;

  constructor(code: ChatGptSiwcAuthErrorCode, message: string) {
    super(message);
    this.name = 'ChatGptSiwcAuthError';
    this.code = code;
  }
}

export interface ChatGptSiwcTokens {
  accessToken: string;
  refreshToken: string;
  idToken: string;
  expiresAtMillis: number;
  issuedClientId: string;
  scopes: string[];
  hasDirectScope: boolean;
  sub: string;
  email: string;
  name: string;
}

export interface SiwcModelItem {
  slug: string;
  displayName: string;
}

export interface SiwcJwk {
  kty: string;
  kid?: string;
  use?: string;
  alg?: string;
  n?: string;
  e?: string;
  crv?: string;
  x?: string;
  y?: string;
}

export interface SiwcJwtSignatureVerifyInput {
  alg: string;
  jwk: SiwcJwk;
  signingInputBytes: Uint8Array;
  signatureBytes: Uint8Array;
}

export type SiwcJwtSignatureVerifier = (input: SiwcJwtSignatureVerifyInput) => Promise<boolean>;

export interface SiwcAuthorizationBuildOpts {
  redirectUri: string;
  hostId: string;
  issuedClientId: string | null;
  codeChallenge: string;
  state: string;
  nonce: string;
  idTokenHint?: string | null;
  loginHint?: string | null;
  agentNameHint?: string;
}

export interface SiwcAuthorizationRequest {
  url: string;
  clientId: string;
  isDynamicRegistration: boolean;
  redirectUri: string;
  state: string;
  nonce: string;
}

export interface SiwcCallbackParseResult {
  kind: 'callback' | 'ignore' | 'error';
  httpStatus: number;
  code: string | null;
  issuedClientId: string | null;
  errorCode: string | null;
  errorMessage: string | null;
}

export interface LoopbackHttpParseResult {
  status: 'incomplete' | 'complete' | 'invalid';
  method: string;
  target: string;
}

export interface VerifiedSiwcIdTokenClaims {
  sub: string;
  email: string;
  name: string;
  aud: string[];
  iss: string;
  exp: number;
  nonce: string | null;
}

export interface SiwcSignOutResult {
  localCleared: boolean;
  remoteRevoked: boolean;
  warning: string;
}

export interface SiwcExchangeParams {
  code: string;
  codeVerifier: string;
  redirectUri: string;
  issuedClientId: string;
  expectedNonce: string;
  cancelled?: () => boolean;
}

export interface SiwcSessionManagerDeps {
  http: HttpClient;
  kv: KeyValueStore;
  verifyJwtSignature: SiwcJwtSignatureVerifier;
  randomBytes: (length: number) => Uint8Array;
  nowMillis?: () => number;
}

// ===== 基础工具 =====

const isJsonObj = (v: JsonValue | undefined): v is JsonObject =>
  v !== undefined && v !== null && typeof v === 'object' && !Array.isArray(v);

const strOf = (o: JsonObject, key: string): string => {
  const v: JsonValue | undefined = o[key];
  return typeof v === 'string' ? v : '';
};

const numOf = (o: JsonObject, key: string): number | null => {
  const v: JsonValue | undefined = o[key];
  return typeof v === 'number' && Number.isFinite(v) ? v : null;
};

export const formEncodeFields = (fields: Record<string, string>): string => {
  const keys: string[] = Object.keys(fields);
  const parts: string[] = [];
  for (const key of keys) {
    parts.push(`${encodeURIComponent(key)}=${encodeURIComponent(fields[key])}`);
  }
  return parts.join('&');
};

export const parseSiwcScopes = (rawScope: string | null | undefined): string[] => {
  if (rawScope === null || rawScope === undefined) return [];
  const parts: string[] = rawScope.trim().split(/\s+/);
  const out: string[] = [];
  for (const part of parts) {
    if (part.length > 0 && out.indexOf(part) < 0) {
      out.push(part);
    }
  }
  return out;
};

export const hasSiwcDirectScope = (scopes: ReadonlyArray<string>): boolean =>
  scopes.indexOf(SIWC_DIRECT_SCOPE) >= 0;

export const isIssuedSiwcClientId = (value: string | null | undefined): boolean => {
  if (value === null || value === undefined) return false;
  const trimmed: string = value.trim();
  if (trimmed.length === 0) return false;
  if (trimmed === SIWC_DYNAMIC_CLIENT_ID) return false;
  if (/\s/.test(trimmed)) return false;
  return true;
};

// ===== 设备级稳定 ext_agent_host_id (urn:uuid:<uuidv4>) =====

const UUID_V4_URN_RE: RegExp = /^urn:uuid:[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

export const isValidSiwcHostId = (value: string | null | undefined): boolean =>
  typeof value === 'string' && UUID_V4_URN_RE.test(value.trim());

export const generateSiwcHostId = (randomBytes: (length: number) => Uint8Array): string => {
  const bytes: Uint8Array = randomBytes(16);
  if (bytes.length < 16) {
    throw new Error('randomBytes returned fewer than 16 bytes for UUIDv4');
  }
  const copy: Uint8Array = new Uint8Array(16);
  for (let i = 0; i < 16; i++) copy[i] = bytes[i];
  copy[6] = (copy[6] & 0x0f) | 0x40;
  copy[8] = (copy[8] & 0x3f) | 0x80;
  let hex: string = '';
  for (let i = 0; i < 16; i++) {
    hex += copy[i].toString(16).padStart(2, '0');
  }
  return `urn:uuid:${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20, 32)}`;
};

export const ensureSiwcHostId = async (
  kv: KeyValueStore,
  randomBytes: (length: number) => Uint8Array,
): Promise<string> => {
  const existing: string | null = await kv.get(SIWC_HOST_ID_STORAGE_KEY);
  if (existing !== null && isValidSiwcHostId(existing)) {
    return existing.trim();
  }
  const created: string = generateSiwcHostId(randomBytes);
  await kv.put(SIWC_HOST_ID_STORAGE_KEY, created);
  return created;
};

// ===== 授权 URL 构造（仅允许 127.0.0.1 回环，禁止 localhost） =====

const LOOPBACK_REDIRECT_RE: RegExp = /^http:\/\/127\.0\.0\.1:([0-9]{1,5})(\/auth\/callback)$/;

export const isValidSiwcLoopbackRedirectUri = (uri: string): boolean => {
  const match: RegExpMatchArray | null = uri.match(LOOPBACK_REDIRECT_RE);
  if (match === null) return false;
  const port: number = Number(match[1]);
  return Number.isInteger(port) && port >= 1 && port <= 65535;
};

export const buildSiwcAuthorizationRequest = (
  opts: SiwcAuthorizationBuildOpts,
): SiwcAuthorizationRequest => {
  if (!isValidSiwcLoopbackRedirectUri(opts.redirectUri)) {
    throw new ChatGptSiwcAuthError(
      'callback_invalid',
      'SIWC 回调地址必须为 http://127.0.0.1:<port>/auth/callback（禁止使用 localhost）。',
    );
  }
  if (!isValidSiwcHostId(opts.hostId)) {
    throw new ChatGptSiwcAuthError('callback_invalid', 'ext_agent_host_id 格式无效。');
  }
  const hasIssued: boolean = isIssuedSiwcClientId(opts.issuedClientId);
  const clientId: string = hasIssued ? (opts.issuedClientId as string).trim() : SIWC_DYNAMIC_CLIENT_ID;

  const queryFields: Record<string, string> = {
    'response_type': 'code',
    'client_id': clientId,
    'redirect_uri': opts.redirectUri,
    'scope': SIWC_SCOPE_STRING,
    'resource': SIWC_RESOURCE,
    'ext_agent_host_id': opts.hostId.trim(),
    'code_challenge': opts.codeChallenge,
    'code_challenge_method': 'S256',
    'state': opts.state,
    'nonce': opts.nonce,
  };
  if (!hasIssued) {
    const hint: string = (opts.agentNameHint ?? SIWC_AGENT_NAME_HINT).trim();
    if (hint.length > 0) {
      queryFields['agent_name_hint'] = hint;
    }
  } else {
    const idTokenHint: string = (opts.idTokenHint ?? '').trim();
    if (idTokenHint.length > 0) {
      queryFields['id_token_hint'] = idTokenHint;
    }
    const loginHint: string = (opts.loginHint ?? '').trim();
    if (loginHint.length > 0) {
      queryFields['login_hint'] = loginHint;
    }
  }
  return {
    url: `${SIWC_AUTHORIZATION_ENDPOINT}?${formEncodeFields(queryFields)}`,
    clientId,
    isDynamicRegistration: !hasIssued,
    redirectUri: opts.redirectUri,
    state: opts.state,
    nonce: opts.nonce,
  };
};

// ===== 本地回环 HTTP 请求头解析与回调校验 =====

const MAX_LOOPBACK_HEADER_CHARS: number = 16384;

export const parseLoopbackHttpRequest = (raw: string): LoopbackHttpParseResult => {
  if (raw.length > MAX_LOOPBACK_HEADER_CHARS) {
    return { status: 'invalid', method: '', target: '' };
  }
  const headerEnd: number = raw.indexOf('\r\n\r\n');
  const altEnd: number = headerEnd >= 0 ? headerEnd : raw.indexOf('\n\n');
  if (altEnd < 0) {
    return { status: 'incomplete', method: '', target: '' };
  }
  const lineEnd: number = raw.indexOf('\r\n');
  const firstLine: string = lineEnd >= 0 ? raw.slice(0, lineEnd) : raw.slice(0, raw.indexOf('\n'));
  const parts: string[] = firstLine.trim().split(/\s+/);
  if (parts.length < 2) {
    return { status: 'invalid', method: '', target: '' };
  }
  const method: string = parts[0].toUpperCase();
  const target: string = parts[1];
  if (target.length === 0 || !target.startsWith('/') || target.startsWith('//') || /[\r\n\x00]/.test(target)) {
    return { status: 'invalid', method, target: '' };
  }
  return { status: 'complete', method, target };
};

const parseQueryParams = (queryString: string): Map<string, string[]> => {
  const map: Map<string, string[]> = new Map<string, string[]>();
  if (queryString.length === 0) return map;
  const pairs: string[] = queryString.split('&');
  for (const pair of pairs) {
    if (pair.length === 0) continue;
    const eq: number = pair.indexOf('=');
    const rawKey: string = eq >= 0 ? pair.slice(0, eq) : pair;
    const rawVal: string = eq >= 0 ? pair.slice(eq + 1) : '';
    let key: string;
    let val: string;
    try {
      key = decodeURIComponent(rawKey.replace(/\+/g, '%20'));
      val = decodeURIComponent(rawVal.replace(/\+/g, '%20'));
    } catch (_e) {
      key = rawKey;
      val = rawVal;
    }
    const existing: string[] | undefined = map.get(key);
    if (existing === undefined) {
      map.set(key, [val]);
    } else {
      existing.push(val);
    }
  }
  return map;
};

export const parseSiwcCallbackTarget = (
  requestTarget: string,
  expectedState: string,
  expectedClientId: string | null,
  expectedPath: string = SIWC_CALLBACK_PATH,
): SiwcCallbackParseResult => {
  if (!requestTarget.startsWith('/') || requestTarget.startsWith('//') || /[\r\n\x00]/.test(requestTarget)) {
    return { kind: 'ignore', httpStatus: 400, code: null, issuedClientId: null, errorCode: null, errorMessage: null };
  }
  const hashIdx: number = requestTarget.indexOf('#');
  if (hashIdx >= 0) {
    return { kind: 'ignore', httpStatus: 400, code: null, issuedClientId: null, errorCode: null, errorMessage: null };
  }
  const qIdx: number = requestTarget.indexOf('?');
  const pathname: string = qIdx >= 0 ? requestTarget.slice(0, qIdx) : requestTarget;
  if (pathname !== expectedPath) {
    // 忽略 /favicon.ico 等浏览器附带请求，不终止监听
    return { kind: 'ignore', httpStatus: 404, code: null, issuedClientId: null, errorCode: null, errorMessage: null };
  }
  const query: string = qIdx >= 0 ? requestTarget.slice(qIdx + 1) : '';
  const params: Map<string, string[]> = parseQueryParams(query);
  const states: string[] = params.get('state') ?? [];
  const errors: string[] = params.get('error') ?? [];
  const errorDescs: string[] = params.get('error_description') ?? [];
  const codes: string[] = params.get('code') ?? [];
  const clientIds: string[] = params.get('client_id') ?? [];

  if (states.length !== 1 || states[0] !== expectedState) {
    return {
      kind: 'ignore',
      httpStatus: 400,
      code: null,
      issuedClientId: null,
      errorCode: 'state_mismatch',
      errorMessage: 'OAuth state 校验失败，请重新发起登录。',
    };
  }
  if (errors.length > 0) {
    const errCode: string = errors[0];
    const desc: string = errorDescs.length > 0 && errorDescs[0].trim().length > 0
      ? errorDescs[0].trim() : errCode;
    return {
      kind: 'error',
      httpStatus: 200,
      code: null,
      issuedClientId: null,
      errorCode: errCode,
      errorMessage: errCode === 'access_denied' ? '已取消 ChatGPT 授权。' : `ChatGPT 授权失败：${desc}`,
    };
  }
  if (codes.length !== 1 || codes[0].trim().length === 0) {
    return {
      kind: 'error',
      httpStatus: 400,
      code: null,
      issuedClientId: null,
      errorCode: 'callback_invalid',
      errorMessage: '回调缺少有效的授权码（code）。',
    };
  }

  let resolvedClientId: string | null = null;
  if (clientIds.length > 1) {
    return {
      kind: 'error',
      httpStatus: 400,
      code: null,
      issuedClientId: null,
      errorCode: 'client_id_invalid',
      errorMessage: '回调包含多个 client_id 参数。',
    };
  }
  if (clientIds.length === 1) {
    if (!isIssuedSiwcClientId(clientIds[0]) || (expectedClientId !== null && clientIds[0] !== expectedClientId)) {
      return {
        kind: 'error',
        httpStatus: 400,
        code: null,
        issuedClientId: null,
        errorCode: 'client_id_invalid',
        errorMessage: '回调返回的 client_id 无效或与本次登录不匹配。',
      };
    }
    resolvedClientId = clientIds[0].trim();
  } else if (isIssuedSiwcClientId(expectedClientId)) {
    resolvedClientId = (expectedClientId as string).trim();
  }

  if (resolvedClientId === null) {
    return {
      kind: 'error',
      httpStatus: 400,
      code: null,
      issuedClientId: null,
      errorCode: 'client_id_invalid',
      errorMessage: '动态注册回调未返回颁布的 client_id。',
    };
  }

  return {
    kind: 'callback',
    httpStatus: 200,
    code: codes[0].trim(),
    issuedClientId: resolvedClientId,
    errorCode: null,
    errorMessage: null,
  };
};

const escapeHtml = (input: string): string =>
  input
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');

export const buildSiwcCallbackHtmlResponse = (
  httpStatus: number,
  title: string,
  subtitle: string,
): string => {
  const statusText: string = httpStatus === 200 ? 'OK' : (httpStatus === 404 ? 'Not Found' : 'Bad Request');
  const html: string =
    '<!doctype html><html lang="en"><head><meta charset="utf-8">' +
    '<meta name="viewport" content="width=device-width,initial-scale=1">' +
    `<title>${escapeHtml(title)}</title>` +
    '<style>body{font-family:-apple-system,system-ui,sans-serif;background:#f7f7f8;color:#111;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:24px;}' +
    '.card{max-width:420px;background:#fff;border:1px solid #e5e5e7;border-radius:16px;padding:24px 22px;box-shadow:0 6px 24px rgba(0,0,0,.06);}' +
    'h1{font-size:18px;margin:0 0 8px;}p{font-size:14px;line-height:1.5;color:#555;margin:0;}</style>' +
    `</head><body><div class="card"><h1>${escapeHtml(title)}</h1><p>${escapeHtml(subtitle)}</p></div></body></html>`;
  const byteLen: number = utf8EncodeAsciiOrText(html).length;
  return `HTTP/1.1 ${httpStatus} ${statusText}\r\n` +
    'Content-Type: text/html; charset=utf-8\r\n' +
    `Content-Length: ${byteLen}\r\n` +
    'Cache-Control: no-store\r\n' +
    'Connection: close\r\n\r\n' +
    html;
};

// ===== JWT / JWK / ASN.1 DER 编码工具（供平台 CryptoArchitectureKit 与单测共用） =====

export interface DecodedJwtParts {
  header: JsonObject;
  payload: JsonObject;
  signingInput: string;
  signingInputBytes: Uint8Array;
  signatureBytes: Uint8Array;
}

export const decodeJwtParts = (jwt: string): DecodedJwtParts => {
  const parts: string[] = jwt.trim().split('.');
  if (parts.length !== 3) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'ID Token JWT 结构无效。');
  }
  const headerStr: string | null = base64UrlDecodeUtf8(parts[0]);
  const payloadStr: string | null = base64UrlDecodeUtf8(parts[1]);
  if (headerStr === null || payloadStr === null) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'ID Token Base64URL 解码失败。');
  }
  let headerRaw: unknown;
  let payloadRaw: unknown;
  try {
    headerRaw = JSON.parse(headerStr);
    payloadRaw = JSON.parse(payloadStr);
  } catch (_e) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'ID Token JSON 解析失败。');
  }
  if (!isJsonObj(headerRaw as JsonValue) || !isJsonObj(payloadRaw as JsonValue)) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'ID Token Header/Payload 必须是 JSON 对象。');
  }
  let sigBytes: Uint8Array;
  try {
    sigBytes = base64UrlDecodeBytes(parts[2]);
  } catch (_e) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'ID Token 签名段编码无效。');
  }
  const signingInput: string = `${parts[0]}.${parts[1]}`;
  return {
    header: headerRaw as JsonObject,
    payload: payloadRaw as JsonObject,
    signingInput,
    signingInputBytes: utf8EncodeAsciiOrText(signingInput),
    signatureBytes: sigBytes,
  };
};

const derEncodeLength = (len: number): Uint8Array => {
  if (len < 0x80) return new Uint8Array([len]);
  const bytes: number[] = [];
  let n: number = len;
  while (n > 0) {
    bytes.unshift(n & 0xff);
    n >>= 8;
  }
  return new Uint8Array([0x80 | bytes.length, ...bytes]);
};

const derConcat = (parts: Uint8Array[]): Uint8Array => {
  let total: number = 0;
  for (const p of parts) total += p.length;
  const out: Uint8Array = new Uint8Array(total);
  let offset: number = 0;
  for (const p of parts) {
    out.set(p, offset);
    offset += p.length;
  }
  return out;
};

const derTag = (tag: number, content: Uint8Array): Uint8Array =>
  derConcat([new Uint8Array([tag]), derEncodeLength(content.length), content]);

const derUnsignedInteger = (raw: Uint8Array): Uint8Array => {
  let start: number = 0;
  while (start < raw.length - 1 && raw[start] === 0) start++;
  const trimmed: Uint8Array = raw.slice(start);
  const needsZeroPad: boolean = trimmed.length === 0 || (trimmed[0] & 0x80) !== 0;
  const body: Uint8Array = needsZeroPad ? derConcat([new Uint8Array([0x00]), trimmed]) : trimmed;
  return derTag(0x02, body);
};

// RFC 3279 rsaEncryption AlgorithmIdentifier: SEQUENCE { OID 1.2.840.113549.1.1.1, NULL }
const RSA_ALG_ID_DER: Uint8Array = new Uint8Array([
  0x30, 0x0d,
  0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x01,
  0x05, 0x00,
]);

export interface RsaSpkiResult {
  spkiDer: Uint8Array;
  modulusBits: number;
}

export const jwkRsaToSpkiDer = (nB64Url: string, eB64Url: string): RsaSpkiResult => {
  const nBytes: Uint8Array = base64UrlDecodeBytes(nB64Url);
  const eBytes: Uint8Array = base64UrlDecodeBytes(eB64Url);
  let nStart: number = 0;
  while (nStart < nBytes.length - 1 && nBytes[nStart] === 0) nStart++;
  const modulusLen: number = nBytes.length - nStart;
  if (modulusLen < 128) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'JWKS RSA 公钥模数长度不足。');
  }
  const rsaPubKeySeq: Uint8Array = derTag(0x30, derConcat([derUnsignedInteger(nBytes), derUnsignedInteger(eBytes)]));
  const bitString: Uint8Array = derTag(0x03, derConcat([new Uint8Array([0x00]), rsaPubKeySeq]));
  const spkiDer: Uint8Array = derTag(0x30, derConcat([RSA_ALG_ID_DER, bitString]));
  return { spkiDer, modulusBits: modulusLen * 8 };
};

// RFC 5480 EC AlgorithmIdentifier: SEQUENCE { OID id-ecPublicKey, OID namedCurve }
const EC_P256_ALG_ID_DER: Uint8Array = new Uint8Array([
  0x30, 0x13,
  0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01,
  0x06, 0x08, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07,
]);
const EC_P384_ALG_ID_DER: Uint8Array = new Uint8Array([
  0x30, 0x10,
  0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01,
  0x06, 0x05, 0x2b, 0x81, 0x04, 0x00, 0x22,
]);
const EC_P521_ALG_ID_DER: Uint8Array = new Uint8Array([
  0x30, 0x10,
  0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01,
  0x06, 0x05, 0x2b, 0x81, 0x04, 0x00, 0x23,
]);

export interface EcSpkiResult {
  spkiDer: Uint8Array;
  curveBits: number;
  coordBytes: number;
}

const leftPadBytes = (src: Uint8Array, targetLen: number): Uint8Array => {
  let start: number = 0;
  while (start < src.length && src[start] === 0 && src.length - start > targetLen) start++;
  const slice: Uint8Array = src.slice(start);
  if (slice.length > targetLen) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'JWKS EC 坐标字节长度超限。');
  }
  if (slice.length === targetLen) return slice;
  const padded: Uint8Array = new Uint8Array(targetLen);
  padded.set(slice, targetLen - slice.length);
  return padded;
};

export const jwkEcToSpkiDer = (crv: string, xB64Url: string, yB64Url: string): EcSpkiResult => {
  let algId: Uint8Array;
  let curveBits: number;
  let coordBytes: number;
  if (crv === 'P-256') {
    algId = EC_P256_ALG_ID_DER;
    curveBits = 256;
    coordBytes = 32;
  } else if (crv === 'P-384') {
    algId = EC_P384_ALG_ID_DER;
    curveBits = 384;
    coordBytes = 48;
  } else if (crv === 'P-521') {
    algId = EC_P521_ALG_ID_DER;
    curveBits = 521;
    coordBytes = 66;
  } else {
    throw new ChatGptSiwcAuthError('id_token_invalid', `不支持的 JWKS EC 曲线：${crv}`);
  }
  const x: Uint8Array = leftPadBytes(base64UrlDecodeBytes(xB64Url), coordBytes);
  const y: Uint8Array = leftPadBytes(base64UrlDecodeBytes(yB64Url), coordBytes);
  const uncompressedPoint: Uint8Array = derConcat([new Uint8Array([0x04]), x, y]);
  const bitString: Uint8Array = derTag(0x03, derConcat([new Uint8Array([0x00]), uncompressedPoint]));
  const spkiDer: Uint8Array = derTag(0x30, derConcat([algId, bitString]));
  return { spkiDer, curveBits, coordBytes };
};

// JWS ECDSA 签名采用 IEEE P1363 raw (r || s)，转换为 OpenSSL/CryptoFramework 所需的 ASN.1 DER
export const ecdsaRawSignatureToDer = (rawSig: Uint8Array, coordBytes: number): Uint8Array => {
  if (rawSig.length !== coordBytes * 2) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'ECDSA JWT 签名长度与曲线不匹配。');
  }
  const r: Uint8Array = rawSig.slice(0, coordBytes);
  const s: Uint8Array = rawSig.slice(coordBytes);
  return derTag(0x30, derConcat([derUnsignedInteger(r), derUnsignedInteger(s)]));
};

// ===== ID Token 验签与 Claims 校验 =====

const ALLOWED_JWT_ALGS: ReadonlyArray<string> = [
  'RS256', 'RS384', 'RS512',
  'PS256', 'PS384', 'PS512',
  'ES256', 'ES384', 'ES512',
];

export const parseJwksDocument = (rawBody: string): SiwcJwk[] => {
  let parsed: unknown;
  try {
    parsed = JSON.parse(rawBody);
  } catch (_e) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'OpenAI JWKS 响应不是合法 JSON。');
  }
  if (!isJsonObj(parsed as JsonValue)) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'OpenAI JWKS 响应格式无效。');
  }
  const keysVal: JsonValue | undefined = (parsed as JsonObject)['keys'];
  if (!Array.isArray(keysVal)) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'OpenAI JWKS 缺少 keys 数组。');
  }
  const out: SiwcJwk[] = [];
  for (const item of keysVal) {
    if (!isJsonObj(item)) continue;
    const kty: string = strOf(item, 'kty');
    if (kty.length === 0) continue;
    const jwk: SiwcJwk = { kty };
    const kid: string = strOf(item, 'kid');
    if (kid.length > 0) jwk.kid = kid;
    const use: string = strOf(item, 'use');
    if (use.length > 0) jwk.use = use;
    const alg: string = strOf(item, 'alg');
    if (alg.length > 0) jwk.alg = alg;
    const n: string = strOf(item, 'n');
    if (n.length > 0) jwk.n = n;
    const e: string = strOf(item, 'e');
    if (e.length > 0) jwk.e = e;
    const crv: string = strOf(item, 'crv');
    if (crv.length > 0) jwk.crv = crv;
    const x: string = strOf(item, 'x');
    if (x.length > 0) jwk.x = x;
    const y: string = strOf(item, 'y');
    if (y.length > 0) jwk.y = y;
    out.push(jwk);
  }
  return out;
};

const jwkMatchesAlg = (jwk: SiwcJwk, alg: string): boolean => {
  if (jwk.use !== undefined && jwk.use !== 'sig') return false;
  if (jwk.alg !== undefined && jwk.alg !== alg) return false;
  if (alg.startsWith('RS') || alg.startsWith('PS')) {
    return jwk.kty === 'RSA' && jwk.n !== undefined && jwk.e !== undefined;
  }
  if (alg.startsWith('ES')) {
    if (jwk.kty !== 'EC' || jwk.x === undefined || jwk.y === undefined) return false;
    if (alg === 'ES256') return jwk.crv === 'P-256';
    if (alg === 'ES384') return jwk.crv === 'P-384';
    if (alg === 'ES512') return jwk.crv === 'P-521';
  }
  return false;
};

export interface VerifySiwcIdTokenOpts {
  idToken: string;
  expectedClientId: string;
  expectedNonce: string | null;
  nowMillis: number;
  loadJwks: (forceRefresh: boolean) => Promise<SiwcJwk[]>;
  verifySignature: SiwcJwtSignatureVerifier;
}

export const verifySiwcIdToken = async (
  opts: VerifySiwcIdTokenOpts,
): Promise<VerifiedSiwcIdTokenClaims> => {
  const decoded: DecodedJwtParts = decodeJwtParts(opts.idToken);
  const alg: string = strOf(decoded.header, 'alg');
  if (ALLOWED_JWT_ALGS.indexOf(alg) < 0) {
    throw new ChatGptSiwcAuthError('id_token_invalid', `不支持或被禁止的 ID Token 算法：${alg || 'empty'}`);
  }
  const kid: string = strOf(decoded.header, 'kid');

  const selectCandidates = (keys: SiwcJwk[]): SiwcJwk[] => {
    const filtered: SiwcJwk[] = keys.filter((k: SiwcJwk): boolean => {
      if (!jwkMatchesAlg(k, alg)) return false;
      if (kid.length > 0 && k.kid !== undefined && k.kid !== kid) return false;
      if (kid.length > 0 && k.kid === undefined) return false;
      return true;
    });
    return filtered;
  };

  let keys: SiwcJwk[] = await opts.loadJwks(false);
  let candidates: SiwcJwk[] = selectCandidates(keys);
  if (candidates.length === 0) {
    keys = await opts.loadJwks(true);
    candidates = selectCandidates(keys);
  }
  if (candidates.length === 0) {
    throw new ChatGptSiwcAuthError('id_token_invalid', '在 OpenAI JWKS 中未找到匹配的验签公钥。');
  }

  let signatureValid: boolean = false;
  for (const jwk of candidates) {
    try {
      const ok: boolean = await opts.verifySignature({
        alg,
        jwk,
        signingInputBytes: decoded.signingInputBytes,
        signatureBytes: decoded.signatureBytes,
      });
      if (ok) {
        signatureValid = true;
        break;
      }
    } catch (_e) {
      // 尝试下一个候选 key（如有）
    }
  }
  if (!signatureValid) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'ID Token JWKS 签名校验失败。');
  }

  const payload: JsonObject = decoded.payload;
  const iss: string = strOf(payload, 'iss');
  if (iss !== SIWC_ISSUER) {
    throw new ChatGptSiwcAuthError('id_token_invalid', `ID Token iss 不匹配：${iss}`);
  }

  const audRaw: JsonValue | undefined = payload['aud'];
  const audList: string[] = [];
  if (typeof audRaw === 'string' && audRaw.length > 0) {
    audList.push(audRaw);
  } else if (Array.isArray(audRaw)) {
    for (const item of audRaw) {
      if (typeof item === 'string' && item.length > 0) audList.push(item);
    }
  }
  if (audList.indexOf(opts.expectedClientId) < 0) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'ID Token aud 未包含颁布的 client_id。');
  }

  const expSec: number | null = numOf(payload, 'exp');
  if (expSec === null || expSec * 1000 <= opts.nowMillis - SIWC_JWT_CLOCK_SKEW_MS) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'ID Token 已过期或缺少 exp。');
  }
  const nbfSec: number | null = numOf(payload, 'nbf');
  if (payload['nbf'] !== undefined && (nbfSec === null || nbfSec * 1000 > opts.nowMillis + SIWC_JWT_CLOCK_SKEW_MS)) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'ID Token 尚未生效（nbf）。');
  }

  const nonce: string | null = strOf(payload, 'nonce').length > 0 ? strOf(payload, 'nonce') : null;
  if (opts.expectedNonce !== null && opts.expectedNonce.length > 0) {
    if (nonce !== opts.expectedNonce) {
      throw new ChatGptSiwcAuthError('id_token_invalid', 'ID Token nonce 校验失败。');
    }
  }

  const sub: string = strOf(payload, 'sub').trim();
  if (sub.length === 0) {
    throw new ChatGptSiwcAuthError('id_token_invalid', 'ID Token 缺少 sub。');
  }

  const profileObj: JsonObject | null = isJsonObj(payload['https://api.openai.com/profile'])
    ? payload['https://api.openai.com/profile'] as JsonObject : null;
  let email: string = strOf(payload, 'email').trim();
  if (email.length === 0 && profileObj !== null) {
    email = strOf(profileObj, 'email').trim();
  }
  let name: string = strOf(payload, 'name').trim();
  if (name.length === 0 && profileObj !== null) {
    name = strOf(profileObj, 'name').trim();
  }

  return { sub, email, name, aud: audList, iss, exp: expSec, nonce };
};

// ===== 动态模型发现（visibility === 'list'，保留服务端顺序，display_name + slug） =====

export const parseSiwcModelsResponse = (rawBody: string): SiwcModelItem[] => {
  let parsed: unknown;
  try {
    parsed = JSON.parse(rawBody);
  } catch (_e) {
    throw new ChatGptSiwcAuthError('models_failed', 'OpenAI 模型目录响应不是合法 JSON。');
  }
  if (!isJsonObj(parsed as JsonValue)) {
    throw new ChatGptSiwcAuthError('models_failed', 'OpenAI 模型目录响应格式无效。');
  }
  const obj: JsonObject = parsed as JsonObject;
  const listRaw: JsonValue | undefined = Array.isArray(obj['models']) ? obj['models'] : obj['data'];
  if (!Array.isArray(listRaw)) return [];

  const out: SiwcModelItem[] = [];
  const seen: Set<string> = new Set<string>();
  for (const entry of listRaw) {
    if (!isJsonObj(entry)) continue;
    if (strOf(entry, 'visibility') !== 'list') continue;
    const slug: string = strOf(entry, 'slug').trim();
    if (slug.length === 0 || seen.has(slug)) continue;
    seen.add(slug);
    const displayName: string = strOf(entry, 'display_name').trim();
    out.push({
      slug,
      displayName: displayName.length > 0 ? displayName : slug,
    });
  }
  return out;
};

// ===== 套餐额度/不可用错误识别（HTTP 429/503 与流内 response.failed 共用） =====

const extractErrorCodeDeep = (val: JsonValue | undefined): string | null => {
  if (val === undefined || val === null) return null;
  if (typeof val === 'string') {
    if (val.indexOf(SIWC_USAGE_LIMIT_EXCEEDED_CODE) >= 0) return SIWC_USAGE_LIMIT_EXCEEDED_CODE;
    if (val.indexOf(SIWC_USAGE_UNAVAILABLE_CODE) >= 0) return SIWC_USAGE_UNAVAILABLE_CODE;
    return null;
  }
  if (Array.isArray(val)) {
    for (const item of val) {
      const hit: string | null = extractErrorCodeDeep(item);
      if (hit !== null) return hit;
    }
    return null;
  }
  if (isJsonObj(val)) {
    const directKeys: string[] = ['code', 'type', 'error_code', 'message', 'detail'];
    for (const k of directKeys) {
      const v: JsonValue | undefined = val[k];
      if (typeof v === 'string') {
        if (v === SIWC_USAGE_LIMIT_EXCEEDED_CODE || v.indexOf(SIWC_USAGE_LIMIT_EXCEEDED_CODE) >= 0) {
          return SIWC_USAGE_LIMIT_EXCEEDED_CODE;
        }
        if (v === SIWC_USAGE_UNAVAILABLE_CODE || v.indexOf(SIWC_USAGE_UNAVAILABLE_CODE) >= 0) {
          return SIWC_USAGE_UNAVAILABLE_CODE;
        }
      }
    }
    const nestedKeys: string[] = ['error', 'response'];
    for (const k of nestedKeys) {
      const hit: string | null = extractErrorCodeDeep(val[k]);
      if (hit !== null) return hit;
    }
  }
  return null;
};

export const extractSiwcUsageErrorCode = (payload: JsonValue | undefined): string | null =>
  extractErrorCodeDeep(payload);

export const formatSiwcUsageErrorMessage = (
  code: string | null,
  httpStatus?: number,
): string | null => {
  if (code === SIWC_USAGE_LIMIT_EXCEEDED_CODE) {
    return `ChatGPT 套餐共享额度已达上限（${SIWC_USAGE_LIMIT_EXCEEDED_CODE}），请前往 ${SIWC_USAGE_SETTINGS_URL} 查看额度或切换为 API Key。`;
  }
  if (code === SIWC_USAGE_UNAVAILABLE_CODE) {
    return `ChatGPT 套餐额度服务暂时不可用（${SIWC_USAGE_UNAVAILABLE_CODE}），请稍后重试或前往 ${SIWC_USAGE_SETTINGS_URL} 查看状态。`;
  }
  if (httpStatus === 429 && code === null) {
    return `ChatGPT 套餐请求触发频率或额度限制（HTTP 429），请前往 ${SIWC_USAGE_SETTINGS_URL} 查看额度或稍后重试。`;
  }
  return null;
};

// ===== PKCE 辅助 =====

export const generatePkceRandomString = (
  randomBytes: (length: number) => Uint8Array,
  byteLength: number = 32,
): string => base64UrlEncodeBytes(randomBytes(byteLength));

// ===== 会话管理器（单飞滚动刷新、加密仓读写、撤销与模型拉取） =====

export const readSiwcTokens = async (kv: KeyValueStore, providerId: string): Promise<ChatGptSiwcTokens | null> => {
  const raw: string | null = await kv.get(siwcTokenStorageKey(providerId));
  if (raw === null || raw.trim().length === 0) return null;
  try {
    const parsed: unknown = JSON.parse(raw);
    if (!isJsonObj(parsed as JsonValue)) return null;
    const o: JsonObject = parsed as JsonObject;
    const accessToken: string = strOf(o, 'accessToken');
    const refreshToken: string = strOf(o, 'refreshToken');
    const idToken: string = strOf(o, 'idToken');
    const expiresAtMillis: number = numOf(o, 'expiresAtMillis') ?? 0;
    const issuedClientId: string = strOf(o, 'issuedClientId');
    const sub: string = strOf(o, 'sub');
    const email: string = strOf(o, 'email');
    const name: string = strOf(o, 'name');
    const rawScopes: JsonValue | undefined = o['scopes'];
    const scopes: string[] = [];
    if (Array.isArray(rawScopes)) {
      for (const item of rawScopes) {
        if (typeof item === 'string' && item.length > 0) scopes.push(item);
      }
    }
    const hasDirectScope: boolean = hasSiwcDirectScope(scopes);
    if (sub.length === 0 || !isIssuedSiwcClientId(issuedClientId)) return null;
    return {
      accessToken,
      refreshToken,
      idToken,
      expiresAtMillis,
      issuedClientId,
      scopes,
      hasDirectScope,
      sub,
      email,
      name,
    };
  } catch (_e) {
    return null;
  }
};

export class ChatGptSiwcSessionManager {
  private readonly http: HttpClient;
  private readonly kv: KeyValueStore;
  private readonly verifyJwtSignature: SiwcJwtSignatureVerifier;
  private readonly randomBytes: (length: number) => Uint8Array;
  private readonly nowMillis: () => number;

  private hostIdFlight: Promise<string> | null = null;
  private readonly sessionWrites = new Map<string, Promise<void>>();
  private readonly refreshFlights: Map<string, Promise<ChatGptSiwcTokens>> =
    new Map<string, Promise<ChatGptSiwcTokens>>();
  private cachedJwks: SiwcJwk[] | null = null;
  private cachedJwksAt: number = 0;
  private cachedRevocationEndpoint: string | null = null;

  constructor(deps: SiwcSessionManagerDeps) {
    this.http = deps.http;
    this.kv = deps.kv;
    this.verifyJwtSignature = deps.verifyJwtSignature;
    this.randomBytes = deps.randomBytes;
    this.nowMillis = deps.nowMillis ?? ((): number => Date.now());
  }

  ensureHostId(): Promise<string> {
    if (this.hostIdFlight === null) {
      this.hostIdFlight = ensureSiwcHostId(this.kv, this.randomBytes).finally(() => { this.hostIdFlight = null; });
    }
    return this.hostIdFlight;
  }

  // Refresh, reauthorization and sign-out all replace the same rotating grant.
  private withSession<T>(providerId: string, action: () => Promise<T>): Promise<T> {
    const previous = this.sessionWrites.get(providerId) ?? Promise.resolve();
    const result = previous.then(action);
    const tail = result.then(() => {}, () => {});
    this.sessionWrites.set(providerId, tail);
    return result.finally(() => {
      if (this.sessionWrites.get(providerId) === tail) this.sessionWrites.delete(providerId);
    });
  }

  private checkAccount(current: ChatGptSiwcTokens, expected?: ChatGptSiwcTokens): void {
    if (expected && (current.issuedClientId !== expected.issuedClientId || current.sub !== expected.sub)) {
      throw new ChatGptSiwcAuthError('id_token_invalid', 'ChatGPT 账号或注册信息已更改，请重新发起请求。');
    }
  }

  async loadIssuedClientId(providerId: string): Promise<string | null> {
    const raw: string | null = await this.kv.get(siwcClientIdStorageKey(providerId));
    return raw !== null && isIssuedSiwcClientId(raw) ? raw.trim() : null;
  }

  async saveIssuedClientId(providerId: string, clientId: string): Promise<void> {
    if (!isIssuedSiwcClientId(clientId)) {
      throw new ChatGptSiwcAuthError('client_id_invalid', '禁止持久化 dynamic_agent_client 或空 client_id。');
    }
    await this.kv.put(siwcClientIdStorageKey(providerId), clientId.trim());
  }

  loadTokens(providerId: string): Promise<ChatGptSiwcTokens | null> {
    return readSiwcTokens(this.kv, providerId);
  }

  async saveTokens(providerId: string, tokens: ChatGptSiwcTokens): Promise<void> {
    if (!isIssuedSiwcClientId(tokens.issuedClientId)) {
      throw new ChatGptSiwcAuthError('client_id_invalid', '不能保存未绑定正式 client_id 的 ChatGPT 凭据。');
    }
    await this.kv.put(siwcTokenStorageKey(providerId), JSON.stringify(tokens));
  }

  private async loadJwks(forceRefresh: boolean): Promise<SiwcJwk[]> {
    const now: number = this.nowMillis();
    if (!forceRefresh && this.cachedJwks !== null && now - this.cachedJwksAt < SIWC_JWKS_CACHE_TTL_MS) {
      return this.cachedJwks;
    }
    const req: HttpRequest = {
      url: SIWC_JWKS_ENDPOINT,
      method: 'GET',
      headers: { Accept: 'application/json' },
    };
    const resp = await this.http.fetch(req);
    if (resp.status < 200 || resp.status >= 300) {
      throw new ChatGptSiwcAuthError('id_token_invalid', `拉取 OpenAI JWKS 失败（HTTP ${resp.status}）。`);
    }
    const keys: SiwcJwk[] = parseJwksDocument(resp.body);
    this.cachedJwks = keys;
    this.cachedJwksAt = now;
    return keys;
  }

  private async resolveRevocationEndpoint(): Promise<string> {
    if (this.cachedRevocationEndpoint !== null) return this.cachedRevocationEndpoint;
    try {
      const resp = await this.http.fetch({
        url: SIWC_OPENID_CONFIG_ENDPOINT,
        method: 'GET',
        headers: { Accept: 'application/json' },
      });
      if (resp.status >= 200 && resp.status < 300) {
        const parsed: unknown = JSON.parse(resp.body);
        if (isJsonObj(parsed as JsonValue)) {
          const ep: string = strOf(parsed as JsonObject, 'revocation_endpoint').trim();
          if (ep.startsWith('https://')) {
            this.cachedRevocationEndpoint = ep;
            return ep;
          }
        }
      }
    } catch (_e) {
      // 回退默认撤销端点
    }
    return SIWC_DEFAULT_REVOCATION_ENDPOINT;
  }

  exchangeAuthorizationCode(providerId: string, params: SiwcExchangeParams): Promise<ChatGptSiwcTokens> {
    this.refreshFlights.delete(providerId);
    return this.withSession(providerId, () => this.exchangeCode(providerId, params));
  }

  private async exchangeCode(providerId: string, params: SiwcExchangeParams): Promise<ChatGptSiwcTokens> {
    const checkPending = (): void => {
      if (params.cancelled?.()) throw new ChatGptSiwcAuthError('oauth_error', '已取消登录');
    };
    if (!isIssuedSiwcClientId(params.issuedClientId)) {
      throw new ChatGptSiwcAuthError('client_id_invalid', '令牌交换缺少有效的颁布 client_id。');
    }
    const issuedClientId: string = params.issuedClientId.trim();
    const existing = await this.loadTokens(providerId);
    const registeredId = await this.loadIssuedClientId(providerId);
    if ((registeredId !== null && registeredId !== issuedClientId)
      || (existing !== null && existing.issuedClientId !== issuedClientId)) {
      throw new ChatGptSiwcAuthError('client_id_invalid', '回调与已有的 ChatGPT 注册信息不匹配。');
    }
    checkPending();
    if (registeredId === null) await this.saveIssuedClientId(providerId, issuedClientId);
    const expectedSub = existing?.sub ?? await this.kv.get(siwcSubjectStorageKey(providerId));
    const hostId: string = await this.ensureHostId();

    const formFields: Record<string, string> = {
      'grant_type': 'authorization_code',
      'code': params.code,
      'code_verifier': params.codeVerifier,
      'redirect_uri': params.redirectUri,
      'client_id': issuedClientId,
      'resource': SIWC_RESOURCE,
      'ext_agent_host_id': hostId,
    };
    const resp = await this.http.fetch({
      url: SIWC_TOKEN_ENDPOINT,
      method: 'POST',
      headers: {
        'Content-Type': 'application/x-www-form-urlencoded',
        'Accept': 'application/json',
      },
      body: formEncodeFields(formFields),
    });
    if (resp.status < 200 || resp.status >= 300) {
      throw new ChatGptSiwcAuthError('exchange_failed', `SIWC 令牌交换失败（HTTP ${resp.status}）。`);
    }
    let parsed: unknown;
    try {
      parsed = JSON.parse(resp.body);
    } catch (_e) {
      throw new ChatGptSiwcAuthError('exchange_failed', 'SIWC 令牌响应不是合法 JSON。');
    }
    if (!isJsonObj(parsed as JsonValue)) {
      throw new ChatGptSiwcAuthError('exchange_failed', 'SIWC 令牌响应格式无效。');
    }
    const obj: JsonObject = parsed as JsonObject;
    const accessToken: string = strOf(obj, 'access_token').trim();
    const refreshToken: string = strOf(obj, 'refresh_token').trim();
    const idToken: string = strOf(obj, 'id_token').trim();
    if (accessToken.length === 0 || idToken.length === 0) {
      throw new ChatGptSiwcAuthError('exchange_failed', 'SIWC 令牌响应缺少 access_token 或 id_token。');
    }

    // 校验 ID Token（iss/aud/exp/nonce/sub + JWKS 验签）
    const claims: VerifiedSiwcIdTokenClaims = await verifySiwcIdToken({
      idToken,
      expectedClientId: issuedClientId,
      expectedNonce: params.expectedNonce,
      nowMillis: this.nowMillis(),
      loadJwks: (force: boolean): Promise<SiwcJwk[]> => this.loadJwks(force),
      verifySignature: this.verifyJwtSignature,
    });

    const scopes: string[] = parseSiwcScopes(strOf(obj, 'scope'));
    const hasDirect: boolean = hasSiwcDirectScope(scopes);
    const expiresInSec: number | null = numOf(obj, 'expires_in');
    const expiresAtMillis: number = this.nowMillis() +
      (expiresInSec !== null && expiresInSec > 0 ? expiresInSec * 1000 : SIWC_FALLBACK_TOKEN_LIFETIME_MS);

    checkPending();
    if (expectedSub && claims.sub !== expectedSub) {
      throw new ChatGptSiwcAuthError('id_token_invalid', '重新登录的 ChatGPT 账号与原账号不匹配。');
    }
    const tokens: ChatGptSiwcTokens = {
      accessToken,
      refreshToken,
      idToken,
      expiresAtMillis,
      issuedClientId,
      scopes,
      hasDirectScope: hasDirect,
      sub: claims.sub,
      email: claims.email,
      name: claims.name,
    };
    await this.kv.put(siwcSubjectStorageKey(providerId), claims.sub);
    checkPending();
    await this.saveTokens(providerId, tokens);
    if (params.cancelled?.()) {
      if (existing !== null) await this.saveTokens(providerId, existing);
      else await this.kv.delete(siwcTokenStorageKey(providerId));
      throw new ChatGptSiwcAuthError('oauth_error', '已取消登录');
    }
    return tokens;
  }

  refreshTokens(providerId: string, expected?: ChatGptSiwcTokens): Promise<ChatGptSiwcTokens> {
    const existing: Promise<ChatGptSiwcTokens> | undefined = this.refreshFlights.get(providerId);
    if (existing !== undefined) return existing.then(tokens => {
      this.checkAccount(tokens, expected);
      return tokens;
    });

    const flight: Promise<ChatGptSiwcTokens> = this.withSession(providerId, () => this.runSingleRefresh(providerId, expected))
      .finally((): void => {
        if (this.refreshFlights.get(providerId) === flight) {
          this.refreshFlights.delete(providerId);
        }
      });
    this.refreshFlights.set(providerId, flight);
    return flight;
  }

  private async runSingleRefresh(providerId: string, expected?: ChatGptSiwcTokens): Promise<ChatGptSiwcTokens> {
    const current: ChatGptSiwcTokens | null = await this.loadTokens(providerId);
    if (current === null) {
      throw new ChatGptSiwcAuthError('not_signed_in', '尚未登录 ChatGPT 套餐账号。');
    }
    this.checkAccount(current, expected);
    if (expected && (current.refreshToken !== expected.refreshToken || current.accessToken !== expected.accessToken)) {
      return current;
    }
    if (current.refreshToken.trim().length === 0) {
      throw new ChatGptSiwcAuthError('refresh_failed', '缺少 refresh_token，请重新登录 ChatGPT。');
    }
    const storedClientId: string | null = await this.loadIssuedClientId(providerId);
    const clientId: string = isIssuedSiwcClientId(current.issuedClientId)
      ? current.issuedClientId.trim()
      : (storedClientId ?? '');
    if (!isIssuedSiwcClientId(clientId)) {
      throw new ChatGptSiwcAuthError('client_id_invalid', '缺少颁布的 client_id，请重新登录 ChatGPT。');
    }
    const hostId: string = await this.ensureHostId();

    const formFields: Record<string, string> = {
      'grant_type': 'refresh_token',
      'refresh_token': current.refreshToken,
      'client_id': clientId,
      'resource': SIWC_RESOURCE,
      'ext_agent_host_id': hostId,
    };
    const resp = await this.http.fetch({
      url: SIWC_TOKEN_ENDPOINT,
      method: 'POST',
      headers: {
        'Content-Type': 'application/x-www-form-urlencoded',
        'Accept': 'application/json',
      },
      body: formEncodeFields(formFields),
    });
    if (resp.status < 200 || resp.status >= 300) {
      throw new ChatGptSiwcAuthError('refresh_failed', `SIWC 令牌刷新失败（HTTP ${resp.status}）。`);
    }
    let parsed: unknown;
    try {
      parsed = JSON.parse(resp.body);
    } catch (_e) {
      throw new ChatGptSiwcAuthError('refresh_failed', 'SIWC 刷新响应不是合法 JSON。');
    }
    if (!isJsonObj(parsed as JsonValue)) {
      throw new ChatGptSiwcAuthError('refresh_failed', 'SIWC 刷新响应格式无效。');
    }
    const obj: JsonObject = parsed as JsonObject;
    const accessToken: string = strOf(obj, 'access_token').trim();
    if (accessToken.length === 0) {
      throw new ChatGptSiwcAuthError('refresh_failed', 'SIWC 刷新响应缺少 access_token。');
    }
    // 滚动 refresh_token：服务端返回新值时立即覆盖保存
    const nextRefreshToken: string = strOf(obj, 'refresh_token').trim().length > 0
      ? strOf(obj, 'refresh_token').trim()
      : current.refreshToken;

    const returnedIdToken: string = strOf(obj, 'id_token').trim();
    let email: string = current.email;
    let name: string = current.name;
    let idToken: string = current.idToken;
    if (returnedIdToken.length > 0) {
      const claims: VerifiedSiwcIdTokenClaims = await verifySiwcIdToken({
        idToken: returnedIdToken,
        expectedClientId: clientId,
        expectedNonce: null,
        nowMillis: this.nowMillis(),
        loadJwks: (force: boolean): Promise<SiwcJwk[]> => this.loadJwks(force),
        verifySignature: this.verifyJwtSignature,
      });
      if (claims.sub !== current.sub) {
        throw new ChatGptSiwcAuthError('id_token_invalid', '刷新返回的 ChatGPT 账号与原账号不匹配。');
      }
      if (claims.email.length > 0) email = claims.email;
      if (claims.name.length > 0) name = claims.name;
      idToken = returnedIdToken;
    }

    const returnedScopeStr: string = strOf(obj, 'scope');
    const scopes: string[] = obj['scope'] !== undefined
      ? parseSiwcScopes(returnedScopeStr)
      : current.scopes;
    const hasDirect: boolean = hasSiwcDirectScope(scopes);
    const expiresInSec: number | null = numOf(obj, 'expires_in');
    const expiresAtMillis: number = this.nowMillis() +
      (expiresInSec !== null && expiresInSec > 0 ? expiresInSec * 1000 : SIWC_FALLBACK_TOKEN_LIFETIME_MS);

    const next: ChatGptSiwcTokens = {
      accessToken,
      refreshToken: nextRefreshToken,
      idToken,
      expiresAtMillis,
      issuedClientId: clientId,
      scopes,
      hasDirectScope: hasDirect,
      sub: current.sub,
      email,
      name,
    };
    await this.saveTokens(providerId, next);
    return next;
  }

  async getValidTokens(
    providerId: string,
    opts: { forceRefresh?: boolean; requireDirectScope?: boolean; rejected?: ChatGptSiwcTokens } = {},
  ): Promise<ChatGptSiwcTokens> {
    const requireDirect: boolean = opts.requireDirectScope ?? true;
    const activeRefresh = this.refreshFlights.get(providerId);
    let current = await (activeRefresh ?? this.withSession(providerId, () => this.loadTokens(providerId)));
    if (current === null) {
      throw new ChatGptSiwcAuthError('not_signed_in', '尚未登录 ChatGPT 套餐账号。');
    }
    this.checkAccount(current, opts.rejected);
    const needsRefresh: boolean = (opts.forceRefresh ?? false)
      || (opts.rejected !== undefined && current.accessToken === opts.rejected.accessToken)
      || current.accessToken.trim().length === 0
      || current.expiresAtMillis - SIWC_REFRESH_SKEW_MS <= this.nowMillis();
    if (needsRefresh && activeRefresh === undefined) {
      current = await this.refreshTokens(providerId, current);
    }
    if (requireDirect && !current.hasDirectScope) {
      throw new ChatGptSiwcAuthError(
        'missing_direct_scope',
        '当前 ChatGPT 登录未授予 chatgpt.tokens.use.direct 套餐调用权限，请重新授权或切换为 API Key。',
      );
    }
    return current;
  }

  // 退出登录：撤销服务端会话，清理本地 token，但保留颁布 client_id 与设备 ext_agent_host_id
  signOut(providerId: string): Promise<SiwcSignOutResult> {
    this.refreshFlights.delete(providerId);
    return this.withSession(providerId, () => this.endSession(providerId));
  }

  private async endSession(providerId: string): Promise<SiwcSignOutResult> {
    const current: ChatGptSiwcTokens | null = await this.loadTokens(providerId);
    const storedClientId: string | null = await this.loadIssuedClientId(providerId);
    const clientId: string = current !== null && isIssuedSiwcClientId(current.issuedClientId)
      ? current.issuedClientId.trim()
      : (storedClientId ?? '');
    let remoteRevoked: boolean = false;
    let warning: string = '';

    if (current !== null && current.refreshToken.trim().length > 0 && isIssuedSiwcClientId(clientId)) {
      const endpoint: string = await this.resolveRevocationEndpoint();
      const body: string = formEncodeFields({
        'token': current.refreshToken,
        'token_type_hint': 'refresh_token',
        'client_id': clientId,
      });
      for (let attempt = 0; attempt < 2; attempt++) {
        try {
          const resp = await this.http.fetch({
            url: endpoint,
            method: 'POST',
            headers: {
              'Content-Type': 'application/x-www-form-urlencoded',
              'Accept': 'application/json',
            },
            body,
          });
          if (resp.status >= 200 && resp.status < 300) {
            remoteRevoked = true;
            warning = '';
            break;
          }
          if (resp.status < 500) {
            warning = `远端撤销未确认（HTTP ${resp.status}），已清理本地凭据。`;
            break;
          }
          warning = `远端撤销未确认（HTTP ${resp.status}），已清理本地凭据。`;
        } catch (_e) {
          warning = '网络异常导致远端撤销未确认，已清理本地凭据；可在 ChatGPT 设置中断开应用授权。';
        }
        if (attempt === 0) await new Promise<void>(resolve => setTimeout(resolve, 250));
      }
    } else {
      remoteRevoked = true;
    }

    try {
      // Older installations kept the subject only inside the token record.
      if (current?.sub && await this.kv.get(siwcSubjectStorageKey(providerId)) === null) {
        await this.kv.put(siwcSubjectStorageKey(providerId), current.sub);
      }
    } finally {
      await this.kv.delete(siwcTokenStorageKey(providerId));
    }
    return { localCleared: true, remoteRevoked, warning };
  }

  // 删除 Provider 时清理该 Provider 凭据与已颁布 client_id，绝不删除设备级 ext_agent_host_id
  async clearProviderCredentials(providerId: string): Promise<void> {
    this.refreshFlights.delete(providerId);
    await this.withSession(providerId, async () => {
      try {
        await this.endSession(providerId);
      } catch (_error) {
        await this.kv.delete(siwcTokenStorageKey(providerId));
      }
      await this.kv.delete(siwcSubjectStorageKey(providerId));
      await this.kv.delete(siwcClientIdStorageKey(providerId));
      await this.kv.delete(siwcFirstConfirmShownKey(providerId));
    });
  }

  // 动态模型发现：GET /v1/models，401 强刷重试一次，过滤 visibility === 'list' 并保留服务端顺序
  async fetchModels(providerId: string): Promise<SiwcModelItem[]> {
    let tokens: ChatGptSiwcTokens = await this.getValidTokens(providerId, { requireDirectScope: true });
    const requestWith = (accessToken: string): HttpRequest => ({
      url: SIWC_MODELS_ENDPOINT,
      method: 'GET',
      headers: {
        'Authorization': `Bearer ${accessToken}`,
        'Accept': 'application/json',
      },
    });
    let resp = await this.http.fetch(requestWith(tokens.accessToken));
    if (resp.status === 401) {
      tokens = await this.getValidTokens(providerId, { rejected: tokens });
      resp = await this.http.fetch(requestWith(tokens.accessToken));
    }
    if (resp.status < 200 || resp.status >= 300) {
      let detail: string = `拉取 ChatGPT 套餐模型列表失败（HTTP ${resp.status}）。`;
      try {
        const parsed: unknown = JSON.parse(resp.body);
        const usageMsg: string | null = formatSiwcUsageErrorMessage(
          extractSiwcUsageErrorCode(parsed as JsonValue),
          resp.status,
        );
        if (usageMsg !== null) detail = usageMsg;
      } catch (_e) {
        // ignore parse error
      }
      throw new ChatGptSiwcAuthError('models_failed', detail);
    }
    return parseSiwcModelsResponse(resp.body);
  }
}

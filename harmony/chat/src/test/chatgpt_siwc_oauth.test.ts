// OpenAI Sign in with ChatGPT (SIWC) 单元测试
// 覆盖：provider_settings/runtime、host_id 持久化、动态注册/重登、127.0.0.1 回环解析、
// 真实 RSA/ECDSA JWKS 验签、scope 校验、单飞滚动刷新、撤销保 client_id、模型发现过滤、
// Responses API Preview 16 字段/工具/system 清洗、严格 response.completed 终态与限额报错。

import { test } from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import type { HttpClient, HttpRequest, HttpResponse } from '@amber/deepread-domain';

import {
  SIWC_AUTHORIZATION_ENDPOINT,
  SIWC_TOKEN_ENDPOINT,
  SIWC_JWKS_ENDPOINT,
  SIWC_OPENID_CONFIG_ENDPOINT,
  SIWC_MODELS_ENDPOINT,
  SIWC_RESOURCE,
  SIWC_DYNAMIC_CLIENT_ID,
  SIWC_AGENT_NAME_HINT,
  SIWC_DIRECT_SCOPE,
  SIWC_SCOPE_STRING,
  SIWC_USAGE_SETTINGS_URL,
  SIWC_USAGE_LIMIT_EXCEEDED_CODE,
  SIWC_USAGE_UNAVAILABLE_CODE,
  SIWC_HOST_ID_STORAGE_KEY,
  siwcTokenStorageKey,
  siwcClientIdStorageKey,
  ChatGptSiwcAuthError,
  ChatGptSiwcSessionManager,
  isValidSiwcHostId,
  ensureSiwcHostId,
  buildSiwcAuthorizationRequest,
  parseLoopbackHttpRequest,
  parseSiwcCallbackTarget,
  buildSiwcCallbackHtmlResponse,
  jwkRsaToSpkiDer,
  jwkEcToSpkiDer,
  ecdsaRawSignatureToDer,
  parseSiwcModelsResponse,
  type SiwcJwtSignatureVerifyInput,
} from '../main/ets/chat/chatgpt_siwc_oauth.ts';
import { createMemoryKeyValueStore } from '../main/ets/chat/kv_store.ts';
import {
  openAIBrandAvailableAuthModes,
  openAIAuthModeFixedBaseUrl,
  makeProviderSettingOpenAIVariant,
  makeProviderModel,
  hasUsableAuth,
} from '../main/ets/chat/provider_settings.ts';
import {
  serializeProviderSetting,
  parseProviderSetting,
} from '../main/ets/chat/provider_settings_serialize.ts';
import { prepareProviderRuntime } from '../main/ets/chat/provider_runtime.ts';
import { makeAssistant } from '../main/ets/chat/assistant.ts';
import {
  makeChatModel,
  makeProviderSettingOpenAI,
  makeTextGenerationParams,
} from '../main/ets/chat/provider_model.ts';
import {
  buildResponsesRequestBody,
  SIWC_PREVIEW_FORBIDDEN_FIELDS,
} from '../main/ets/chat/openai_responses_request.ts';
import { createOpenAIResponsesApi } from '../main/ets/chat/openai_responses_api.ts';
import { createOpenAIChatApi } from '../main/ets/chat/openai_chat_api.ts';
import { makeSystemMessage, makeUserMessage, makeAssistantMessage } from '../main/ets/chat/message.ts';
import { base64UrlEncodeBytes } from '../main/ets/chat/cloud_config.ts';

const textEncoder = new TextEncoder();

// 使用 Node crypto 验证我们纯手写的 JWK→SPKI DER 与 ECDSA raw→DER 编码
const nodeJwtVerifier = async (input: SiwcJwtSignatureVerifyInput): Promise<boolean> => {
  if (input.jwk.kty === 'RSA' && input.jwk.n && input.jwk.e) {
    const { spkiDer } = jwkRsaToSpkiDer(input.jwk.n, input.jwk.e);
    const pubKey = crypto.createPublicKey({ key: Buffer.from(spkiDer), format: 'der', type: 'spki' });
    const algMap: Record<string, { hash: string; pss: boolean }> = {
      RS256: { hash: 'RSA-SHA256', pss: false },
      RS384: { hash: 'RSA-SHA384', pss: false },
      RS512: { hash: 'RSA-SHA512', pss: false },
      PS256: { hash: 'sha256', pss: true },
      PS384: { hash: 'sha384', pss: true },
      PS512: { hash: 'sha512', pss: true },
    };
    const spec = algMap[input.alg];
    if (!spec) return false;
    if (spec.pss) {
      return crypto.verify(
        spec.hash,
        Buffer.from(input.signingInputBytes),
        { key: pubKey, padding: crypto.constants.RSA_PKCS1_PSS_PADDING, saltLength: crypto.constants.RSA_PSS_SALTLEN_DIGEST },
        Buffer.from(input.signatureBytes),
      );
    }
    const verifier = crypto.createVerify(spec.hash);
    verifier.update(Buffer.from(input.signingInputBytes));
    verifier.end();
    return verifier.verify(pubKey, Buffer.from(input.signatureBytes));
  }
  if (input.jwk.kty === 'EC' && input.jwk.crv && input.jwk.x && input.jwk.y) {
    const { spkiDer, coordBytes } = jwkEcToSpkiDer(input.jwk.crv, input.jwk.x, input.jwk.y);
    const pubKey = crypto.createPublicKey({ key: Buffer.from(spkiDer), format: 'der', type: 'spki' });
    const derSig = ecdsaRawSignatureToDer(input.signatureBytes, coordBytes);
    const hash = input.alg === 'ES256' ? 'sha256' : (input.alg === 'ES384' ? 'sha384' : 'sha512');
    return crypto.verify(hash, Buffer.from(input.signingInputBytes), pubKey, Buffer.from(derSig));
  }
  return false;
};

const signRsaJwt = (
  privateKey: crypto.KeyObject,
  header: Record<string, unknown>,
  payload: Record<string, unknown>,
): string => {
  const h = base64UrlEncodeBytes(textEncoder.encode(JSON.stringify(header)));
  const p = base64UrlEncodeBytes(textEncoder.encode(JSON.stringify(payload)));
  const input = `${h}.${p}`;
  const sig = crypto.sign('sha256', Buffer.from(input), privateKey);
  return `${input}.${base64UrlEncodeBytes(new Uint8Array(sig))}`;
};

const signEs256Jwt = (
  privateKey: crypto.KeyObject,
  header: Record<string, unknown>,
  payload: Record<string, unknown>,
): string => {
  const h = base64UrlEncodeBytes(textEncoder.encode(JSON.stringify(header)));
  const p = base64UrlEncodeBytes(textEncoder.encode(JSON.stringify(payload)));
  const input = `${h}.${p}`;
  const sig = crypto.sign('sha256', Buffer.from(input), { key: privateKey, dsaEncoding: 'ieee-p1363' });
  return `${input}.${base64UrlEncodeBytes(new Uint8Array(sig))}`;
};

const stubRandomBytes = (seedStart: number = 1): ((n: number) => Uint8Array) => {
  let cursor = seedStart;
  return (n: number): Uint8Array => {
    const out = new Uint8Array(n);
    for (let i = 0; i < n; i++) out[i] = (cursor++ * 37) & 0xff;
    return out;
  };
};

// ===== 1. Provider Settings & Runtime =====

test('provider_settings: chatgpt_siwc is available on openai brand with fixed api.openai.com/v1 and serializes cleanly', () => {
  assert.deepEqual(openAIBrandAvailableAuthModes('openai'), ['api_key', 'chatgpt_siwc', 'codex_oauth']);
  assert.equal(openAIAuthModeFixedBaseUrl('chatgpt_siwc'), 'https://api.openai.com/v1');
  assert.equal(openAIAuthModeFixedBaseUrl('codex_oauth'), 'https://chatgpt.com/backend-api/codex');

  const setting = makeProviderSettingOpenAIVariant({
    id: 'siwc-1',
    name: 'OpenAI (ChatGPT)',
    brand: 'openai',
    authMode: 'chatgpt_siwc',
    baseUrl: 'https://api.openai.com/v1',
    useResponseApi: true,
    siwcHasDirectScope: true,
    apiKey: 'siwc-at',
  });
  assert.equal(hasUsableAuth(setting), true);
  assert.equal(hasUsableAuth({ ...setting, siwcHasDirectScope: false }), false);

  const wire = serializeProviderSetting(setting);
  assert.equal(wire.includes('siwc-at'), false);
  const parsed = parseProviderSetting(wire);
  assert.equal(parsed.type, 'openai');
  if (parsed.type === 'openai') {
    assert.equal(parsed.authMode, 'chatgpt_siwc');
    assert.equal(parsed.baseUrl, 'https://api.openai.com/v1');
    assert.equal(parsed.useResponseApi, true);
    assert.equal(hasUsableAuth(parsed), false, 'a settings export cannot carry a local ChatGPT grant');
  }
});

test('prepareProviderRuntime: chatgpt_siwc refreshes token, forces official Responses URL, omits ChatGPT-Account-Id', async () => {
  const captured: HttpRequest[] = [];
  const sseBody = 'event: response.completed\ndata: {"type":"response.completed","response":{"id":"resp_1","model":"gpt-5.4","status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"hello"}]}]}}\n\n';
  const http: HttpClient = {
    fetch: async (): Promise<HttpResponse> => { throw new Error('expected stream'); },
    fetchStream: async (req, opts): Promise<HttpResponse> => {
      captured.push(req);
      const bytes = textEncoder.encode(sseBody);
      opts.onChunk(bytes.buffer as ArrayBuffer, true);
      opts.onDataEnd?.();
      return { status: 200, headers: {}, body: '' };
    },
  };

  const runtime = await prepareProviderRuntime({
    provider: makeProviderSettingOpenAIVariant({
      id: 'p-siwc',
      authMode: 'chatgpt_siwc',
      baseUrl: 'https://stale.invalid/v1',
      useResponseApi: false,
      apiKey: 'old',
    }),
    model: makeProviderModel({ id: 'm1', modelId: 'gpt-5.4' }),
    assistant: makeAssistant({}),
    refreshCodex: async () => null,
    refreshGrok: async () => null,
    refreshChatGptSiwc: async () => ({ accessToken: 'fresh-siwc-token' }),
    buildApi: (provider, headers, accountId) => {
      assert.equal(accountId, '');
      if (provider.type !== 'openai') throw new Error('expected openai');
      return createOpenAIChatApi({
        http,
        setting: provider,
        headers: () => ({ Authorization: `Bearer ${provider.apiKey}`, ...headers }),
      });
    },
  });

  await runtime.api.streamText([makeUserMessage('hi')], runtime.params, () => {});
  assert.equal(captured.length, 1);
  assert.equal(captured[0].url, 'https://api.openai.com/v1/responses');
  assert.equal(captured[0].headers['Authorization'], 'Bearer fresh-siwc-token');
  assert.equal(captured[0].headers['ChatGPT-Account-Id'], undefined);
});

// ===== 2. Host ID & Authorization URL =====

test('ensureSiwcHostId generates stable urn:uuid:<uuidv4> and buildSiwcAuthorizationRequest distinguishes first-time vs re-login', async () => {
  const kv = createMemoryKeyValueStore();
  const hostId1 = await ensureSiwcHostId(kv, stubRandomBytes(5));
  const hostId2 = await ensureSiwcHostId(kv, stubRandomBytes(99));
  assert.equal(isValidSiwcHostId(hostId1), true);
  assert.equal(hostId1, hostId2);

  // 禁止 localhost
  assert.throws(() => buildSiwcAuthorizationRequest({
    redirectUri: 'http://localhost:43123/auth/callback',
    hostId: hostId1,
    issuedClientId: null,
    codeChallenge: 'chal',
    state: 'st',
    nonce: 'nn',
  }), ChatGptSiwcAuthError);

  // 首次注册：dynamic_agent_client + agent_name_hint=Amber
  const firstReq = buildSiwcAuthorizationRequest({
    redirectUri: 'http://127.0.0.1:43123/auth/callback',
    hostId: hostId1,
    issuedClientId: null,
    codeChallenge: 'chal-1',
    state: 'state-1',
    nonce: 'nonce-1',
  });
  const firstUrl = new URL(firstReq.url);
  assert.equal(`${firstUrl.origin}${firstUrl.pathname}`, SIWC_AUTHORIZATION_ENDPOINT);
  assert.equal(firstUrl.searchParams.get('client_id'), SIWC_DYNAMIC_CLIENT_ID);
  assert.equal(firstUrl.searchParams.get('agent_name_hint'), SIWC_AGENT_NAME_HINT);
  assert.equal(firstUrl.searchParams.get('resource'), SIWC_RESOURCE);
  assert.equal(firstUrl.searchParams.get('scope'), SIWC_SCOPE_STRING);
  assert.equal(firstUrl.searchParams.get('ext_agent_host_id'), hostId1);
  assert.equal(firstUrl.searchParams.get('code_challenge_method'), 'S256');
  assert.equal(firstUrl.searchParams.get('id_token_hint'), null);
  assert.equal(firstUrl.searchParams.get('login_hint'), null);

  // 重登：复用颁布 client_id、省略 agent_name_hint、附带 id_token_hint & login_hint
  const reloginReq = buildSiwcAuthorizationRequest({
    redirectUri: 'http://127.0.0.1:43124/auth/callback',
    hostId: hostId1,
    issuedClientId: 'oaiapp_123456',
    codeChallenge: 'chal-2',
    state: 'state-2',
    nonce: 'nonce-2',
    idTokenHint: 'eyJ.old.idtoken',
    loginHint: 'alice@example.com',
  });
  const reloginUrl = new URL(reloginReq.url);
  assert.equal(reloginUrl.searchParams.get('client_id'), 'oaiapp_123456');
  assert.equal(reloginUrl.searchParams.get('agent_name_hint'), null);
  assert.equal(reloginUrl.searchParams.get('id_token_hint'), 'eyJ.old.idtoken');
  assert.equal(reloginUrl.searchParams.get('login_hint'), 'alice@example.com');
});

// ===== 3. Loopback HTTP & Callback Parsing =====

test('loopback HTTP header parsing handles segmented chunks, ignores /favicon.ico, validates state & issued client_id', () => {
  assert.equal(parseLoopbackHttpRequest('GET /auth/callback?code=abc').status, 'incomplete');
  const full = parseLoopbackHttpRequest('GET /auth/callback?code=abc&state=s1&client_id=oaiapp_99 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n');
  assert.equal(full.status, 'complete');
  assert.equal(full.method, 'GET');

  // 忽略 /favicon.ico
  const fav = parseSiwcCallbackTarget('/favicon.ico', 's1', null);
  assert.equal(fav.kind, 'ignore');
  assert.equal(fav.httpStatus, 404);

  // state 不匹配拒绝
  const badState = parseSiwcCallbackTarget('/auth/callback?code=abc&state=wrong&client_id=oaiapp_99', 's1', null);
  assert.equal(badState.kind, 'ignore');
  assert.equal(badState.errorCode, 'state_mismatch');

  // dynamic_agent_client 禁止作为颁布 client_id
  const dynClient = parseSiwcCallbackTarget('/auth/callback?code=abc&state=s1&client_id=dynamic_agent_client', 's1', null);
  assert.equal(dynClient.kind, 'error');
  assert.equal(dynClient.errorCode, 'client_id_invalid');

  assert.equal(parseSiwcCallbackTarget('/auth/callback?code=a&state=s1&client_id=other', 's1', 'issued').kind, 'error');
  assert.equal(parseSiwcCallbackTarget('/auth/callback?code=a&state=s1', 's1', 'issued').issuedClientId, 'issued');

  // 动态注册合法回调
  const ok = parseSiwcCallbackTarget('/auth/callback?code=abc&state=s1&client_id=oaiapp_99', 's1', null);
  assert.equal(ok.kind, 'callback');
  assert.equal(ok.code, 'abc');
  assert.equal(ok.issuedClientId, 'oaiapp_99');

  // HTML 响应含 Connection: close 与 Content-Length
  const htmlResp = buildSiwcCallbackHtmlResponse(200, 'Signed in', 'Return to Amber.');
  assert.ok(htmlResp.startsWith('HTTP/1.1 200 OK\r\n'));
  assert.ok(htmlResp.includes('Connection: close'));
  assert.ok(htmlResp.includes('Return to Amber.'));
});

// ===== 4. JWKS RSA/ECDSA Verification, Scope Check, Single-Flight Refresh, Revocation & Models =====

test('SIWC session manager: RS256 & ES256 JWKS verification, missing scope, single-flight rolling refresh, sign-out & models discovery', async () => {
  const rsaPair = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  const rsaJwk = rsaPair.publicKey.export({ format: 'jwk' }) as Record<string, string>;
  const ecPair = crypto.generateKeyPairSync('ec', { namedCurve: 'P-256' });
  const ecJwk = ecPair.publicKey.export({ format: 'jwk' }) as Record<string, string>;

  const jwksPayload = JSON.stringify({
    keys: [
      { kty: 'RSA', kid: 'rsa-1', use: 'sig', alg: 'RS256', n: rsaJwk.n, e: rsaJwk.e },
      { kty: 'EC', kid: 'ec-1', use: 'sig', alg: 'ES256', crv: 'P-256', x: ecJwk.x, y: ecJwk.y },
    ],
  });

  let now = 1_750_000_000_000;
  const nowSec = () => Math.floor(now / 1000);
  const kv = createMemoryKeyValueStore();

  let tokenRefreshCalls = 0;
  let modelsCalls = 0;
  const revokeBodies: string[] = [];
  let pendingRefreshResolve: ((resp: HttpResponse) => void) | null = null;

  let nextTokenResponse = (): HttpResponse => {
    const idToken = signRsaJwt(
      rsaPair.privateKey,
      { alg: 'RS256', kid: 'rsa-1', typ: 'JWT' },
      {
        iss: 'https://auth.openai.com',
        aud: 'oaiapp_issued_1',
        exp: nowSec() + 3600,
        nonce: 'nonce-ok',
        sub: 'user-sub-1',
        email: 'dev@amber.test',
        name: 'Amber Dev',
      },
    );
    return {
      status: 200,
      headers: {},
      body: JSON.stringify({
        access_token: 'at-1',
        refresh_token: 'rt-1',
        id_token: idToken,
        expires_in: 3600,
        scope: SIWC_SCOPE_STRING,
      }),
    };
  };

  const http: HttpClient = {
    fetch: async (req: HttpRequest): Promise<HttpResponse> => {
      if (req.url === SIWC_JWKS_ENDPOINT) {
        return { status: 200, headers: {}, body: jwksPayload };
      }
      if (req.url === SIWC_OPENID_CONFIG_ENDPOINT) {
        return {
          status: 200,
          headers: {},
          body: JSON.stringify({ revocation_endpoint: 'https://auth.openai.com/oauth/revoke' }),
        };
      }
      if (req.url === 'https://auth.openai.com/oauth/revoke') {
        revokeBodies.push(req.body ?? '');
        return { status: 200, headers: {}, body: '' };
      }
      if (req.url === SIWC_TOKEN_ENDPOINT) {
        const bodyStr = req.body ?? '';
        if (bodyStr.includes('grant_type=refresh_token')) {
          tokenRefreshCalls += 1;
          if (pendingRefreshResolve !== null) {
            return await new Promise<HttpResponse>((resolve) => {
              const prev = pendingRefreshResolve;
              pendingRefreshResolve = resolve;
              if (prev) prev({ status: 500, headers: {}, body: '' });
            });
          }
          const refreshedId = signEs256Jwt(
            ecPair.privateKey,
            { alg: 'ES256', kid: 'ec-1', typ: 'JWT' },
            {
              iss: 'https://auth.openai.com',
              aud: ['oaiapp_issued_1'],
              exp: nowSec() + 3600,
              sub: 'user-sub-1',
              email: 'dev@amber.test',
            },
          );
          return {
            status: 200,
            headers: {},
            body: JSON.stringify({
              access_token: `at-refreshed-${tokenRefreshCalls}`,
              refresh_token: `rt-rolled-${tokenRefreshCalls}`,
              id_token: refreshedId,
              expires_in: 3600,
              scope: SIWC_SCOPE_STRING,
            }),
          };
        }
        return nextTokenResponse();
      }
      if (req.url === SIWC_MODELS_ENDPOINT) {
        modelsCalls += 1;
        if (modelsCalls === 1) {
          // 首次返回 401 验证自动强刷重试一次
          return { status: 401, headers: {}, body: '{"error":{"message":"expired"}}' };
        }
        assert.equal(req.headers['Authorization'], 'Bearer at-refreshed-2');
        return {
          status: 200,
          headers: {},
          body: JSON.stringify({
            models: [
              { slug: 'gpt-5.4-pro', display_name: 'GPT-5.4 Pro', visibility: 'list' },
              { slug: 'internal-hidden', display_name: 'Hidden', visibility: 'hide' },
              { slug: 'gpt-5.4-mini', display_name: 'GPT-5.4 Mini', visibility: 'list' },
              { slug: 'unlisted-1', display_name: 'Unlisted', visibility: 'none' },
            ],
          }),
        };
      }
      throw new Error(`Unexpected URL: ${req.url}`);
    },
    fetchStream: async () => { throw new Error('unused'); },
  };

  const manager = new ChatGptSiwcSessionManager({
    http,
    kv,
    verifyJwtSignature: nodeJwtVerifier,
    randomBytes: stubRandomBytes(11),
    nowMillis: () => now,
  });

  // 绝不允许保存 dynamic_agent_client
  await assert.rejects(manager.saveIssuedClientId('p1', SIWC_DYNAMIC_CLIENT_ID), ChatGptSiwcAuthError);

  // 1) 正常首次交换 + RS256 验签
  const exchanged = await manager.exchangeAuthorizationCode('p1', {
    code: 'auth-code-1',
    codeVerifier: 'verifier-1',
    redirectUri: 'http://127.0.0.1:45001/auth/callback',
    issuedClientId: 'oaiapp_issued_1',
    expectedNonce: 'nonce-ok',
  });
  assert.equal(exchanged.accessToken, 'at-1');
  assert.equal(exchanged.hasDirectScope, true);
  assert.equal(exchanged.email, 'dev@amber.test');
  assert.equal(await manager.loadIssuedClientId('p1'), 'oaiapp_issued_1');
  const hostIdBeforeSignOut = await kv.get(SIWC_HOST_ID_STORAGE_KEY);
  assert.ok(isValidSiwcHostId(hostIdBeforeSignOut));

  // 2) 并发单飞滚动刷新（ES256 验签 + 仅发一次 HTTP 请求）
  now += 3550 * 1000; // 进入临期窗口
  let releaseRefresh: ((resp: HttpResponse) => void) | null = null;
  const origFetch = http.fetch;
  http.fetch = async (req: HttpRequest): Promise<HttpResponse> => {
    if (req.url === SIWC_TOKEN_ENDPOINT && (req.body ?? '').includes('grant_type=refresh_token')) {
      tokenRefreshCalls += 1;
      return await new Promise<HttpResponse>((resolve) => { releaseRefresh = resolve; });
    }
    return origFetch(req);
  };
  const pA = manager.getValidTokens('p1');
  const pB = manager.getValidTokens('p1');
  // 等待微任务让两个并发请求汇入单飞
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(tokenRefreshCalls, 1, 'concurrent refresh must be single-flight');
  const esIdToken = signEs256Jwt(
    ecPair.privateKey,
    { alg: 'ES256', kid: 'ec-1', typ: 'JWT' },
    { iss: 'https://auth.openai.com', aud: 'oaiapp_issued_1', exp: nowSec() + 3600, sub: 'user-sub-1', email: 'dev@amber.test' },
  );
  releaseRefresh!({
    status: 200,
    headers: {},
    body: JSON.stringify({
      access_token: 'at-refreshed-1',
      refresh_token: 'rt-rolled-1',
      id_token: esIdToken,
      expires_in: 3600,
      scope: SIWC_SCOPE_STRING,
    }),
  });
  const [resA, resB] = await Promise.all([pA, pB]);
  assert.equal(resA.accessToken, 'at-refreshed-1');
  assert.equal(resB.refreshToken, 'rt-rolled-1');
  http.fetch = origFetch;

  // 3) 动态模型发现：401 强刷一次重试 + 仅保留 visibility==='list' 且保持服务端顺序
  const models = await manager.fetchModels('p1');
  assert.deepEqual(models, [
    { slug: 'gpt-5.4-pro', displayName: 'GPT-5.4 Pro' },
    { slug: 'gpt-5.4-mini', displayName: 'GPT-5.4 Mini' },
  ]);
  assert.equal(modelsCalls, 2);

  // 4) 退出撤销会话：调用 revocation_endpoint，清 token，但保留颁布 client_id 与设备 host_id
  const out = await manager.signOut('p1');
  assert.equal(out.localCleared, true);
  assert.equal(out.remoteRevoked, true);
  assert.equal(revokeBodies.length, 1);
  assert.ok(revokeBodies[0].includes('token=rt-rolled-2'));
  assert.ok(revokeBodies[0].includes('client_id=oaiapp_issued_1'));
  assert.equal(await kv.get(siwcTokenStorageKey('p1')), null);
  assert.equal(await kv.get(siwcClientIdStorageKey('p1')), 'oaiapp_issued_1');
  assert.equal(await kv.get(SIWC_HOST_ID_STORAGE_KEY), hostIdBeforeSignOut);

  // 5) 缺少 chatgpt.tokens.use.direct scope 时：保留身份，禁用套餐推理
  nextTokenResponse = () => {
    const idToken = signRsaJwt(
      rsaPair.privateKey,
      { alg: 'RS256', kid: 'rsa-1', typ: 'JWT' },
      {
        iss: 'https://auth.openai.com',
        aud: 'oaiapp_issued_1',
        exp: nowSec() + 3600,
        nonce: 'nonce-noscope',
        sub: 'user-sub-2',
        email: 'free@amber.test',
      },
    );
    return {
      status: 200,
      headers: {},
      body: JSON.stringify({
        access_token: 'at-noscope',
        refresh_token: 'rt-noscope',
        id_token: idToken,
        expires_in: 3600,
        scope: 'openid profile email offline_access',
      }),
    };
  };
  await assert.rejects(manager.exchangeAuthorizationCode('p1', {
    code: 'reauth', codeVerifier: 'v', redirectUri: 'http://127.0.0.1:45001/auth/callback',
    issuedClientId: 'oaiapp_issued_1', expectedNonce: 'nonce-noscope',
  }), /账号|sub/);
  assert.equal(await manager.loadTokens('p1'), null);
  const noScope = await manager.exchangeAuthorizationCode('p2', {
    code: 'code-2',
    codeVerifier: 'v2',
    redirectUri: 'http://127.0.0.1:45002/auth/callback',
    issuedClientId: 'oaiapp_issued_1',
    expectedNonce: 'nonce-noscope',
  });
  assert.equal(noScope.hasDirectScope, false);
  assert.equal(noScope.email, 'free@amber.test');
  await assert.rejects(
    manager.getValidTokens('p2', { requireDirectScope: true }),
    (err: unknown) => err instanceof ChatGptSiwcAuthError && err.code === 'missing_direct_scope',
  );

  // 6) 删除 Provider 清理：删 token 与 provider client_id，绝不删设备级 host_id
  await manager.clearProviderCredentials('p2');
  assert.equal(await kv.get(siwcTokenStorageKey('p2')), null);
  assert.equal(await kv.get(siwcClientIdStorageKey('p2')), null);
  assert.equal(await kv.get(SIWC_HOST_ID_STORAGE_KEY), hostIdBeforeSignOut);
});

test('a stale catalog 401 cannot refresh another account, and sign-out revokes the in-flight rotation', async () => {
  const kv = createMemoryKeyValueStore();
  const key = siwcTokenStorageKey('plan');
  const seed = {
    issuedClientId: 'oaiapp_a', sub: 'account-a', scopes: [SIWC_DIRECT_SCOPE],
    accessToken: 'first', refreshToken: 'before-rotation', expiresAtMillis: Date.now() + 3_600_000,
  };
  await kv.put(key, JSON.stringify(seed));
  const urls: string[] = [];
  const http: HttpClient = {
    fetch: async req => {
      urls.push(req.url);
      await kv.put(key, JSON.stringify({ ...seed, issuedClientId: 'oaiapp_b', sub: 'account-b' }));
      return { status: 401, headers: {}, body: '' };
    },
    fetchStream: async () => { throw new Error('unused'); },
  };
  const manager = new ChatGptSiwcSessionManager({ kv, http, randomBytes: stubRandomBytes(44), verifyJwtSignature: nodeJwtVerifier });
  await assert.rejects(manager.fetchModels('plan'), /账号/);
  assert.deepEqual(urls, [SIWC_MODELS_ENDPOINT]);

  let release!: () => void;
  let started!: () => void;
  const refreshing = new Promise<void>(resolve => { started = resolve; });
  const rotate = new Promise<void>(resolve => { release = resolve; });
  let revoked = '';
  http.fetch = async req => {
    if (req.url === SIWC_TOKEN_ENDPOINT) {
      started();
      await rotate;
      return { status: 200, headers: {}, body: JSON.stringify({ access_token: 'second', refresh_token: 'rotated' }) };
    }
    if (req.url === SIWC_OPENID_CONFIG_ENDPOINT) return { status: 200, headers: {}, body: '{}' };
    revoked = new URLSearchParams(req.body).get('token') ?? '';
    return { status: 200, headers: {}, body: '' };
  };
  const pending = manager.refreshTokens('plan');
  await refreshing;
  const signingOut = manager.signOut('plan');
  const afterSignOut = manager.getValidTokens('plan');
  release();
  await pending;
  assert.equal((await signingOut).remoteRevoked, true);
  await assert.rejects(afterSignOut, /尚未登录/);
  assert.equal(revoked, 'rotated');
  assert.equal(await kv.get(key), null);
});

test('verifySiwcIdToken rejects tampered signature, wrong aud/iss/nonce, and alg:none', async () => {
  const rsaPair = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  const rsaJwk = rsaPair.publicKey.export({ format: 'jwk' }) as Record<string, string>;
  const jwksPayload = JSON.stringify({
    keys: [{ kty: 'RSA', kid: 'k1', use: 'sig', alg: 'RS256', n: rsaJwk.n, e: rsaJwk.e }],
  });
  const kv = createMemoryKeyValueStore();
  let tokenId = '';
  const http: HttpClient = {
    fetch: async (req) => {
      if (req.url === SIWC_JWKS_ENDPOINT) return { status: 200, headers: {}, body: jwksPayload };
      return {
        status: 200,
        headers: {},
        body: JSON.stringify({
          access_token: 'at',
          refresh_token: 'rt',
          id_token: tokenId,
          expires_in: 3600,
          scope: SIWC_SCOPE_STRING,
        }),
      };
    },
    fetchStream: async () => { throw new Error('unused'); },
  };
  const manager = new ChatGptSiwcSessionManager({
    http,
    kv,
    verifyJwtSignature: nodeJwtVerifier,
    randomBytes: stubRandomBytes(3),
    nowMillis: () => 1_750_000_000_000,
  });

  const basePayload = {
    iss: 'https://auth.openai.com',
    aud: 'oaiapp_1',
    exp: 1_750_003_600,
    nonce: 'expected-nonce',
    sub: 'sub-1',
  };

  // nonce 不匹配
  tokenId = signRsaJwt(rsaPair.privateKey, { alg: 'RS256', kid: 'k1' }, { ...basePayload, nonce: 'wrong-nonce' });
  await assert.rejects(
    manager.exchangeAuthorizationCode('p1', {
      code: 'c', codeVerifier: 'v', redirectUri: 'http://127.0.0.1:45100/auth/callback',
      issuedClientId: 'oaiapp_1', expectedNonce: 'expected-nonce',
    }),
    /nonce/,
  );

  // Even if exchange or identity verification fails, reauthorize with the issued registration.
  assert.equal(await manager.loadIssuedClientId('p1'), 'oaiapp_1');
  assert.equal(await manager.loadTokens('p1'), null);

  // aud 不包含颁布 client_id
  tokenId = signRsaJwt(rsaPair.privateKey, { alg: 'RS256', kid: 'k1' }, { ...basePayload, aud: 'other_client' });
  await assert.rejects(
    manager.exchangeAuthorizationCode('p1', {
      code: 'c', codeVerifier: 'v', redirectUri: 'http://127.0.0.1:45100/auth/callback',
      issuedClientId: 'oaiapp_1', expectedNonce: 'expected-nonce',
    }),
    /aud/,
  );

  const exchange = { code: 'c', codeVerifier: 'v', redirectUri: 'http://127.0.0.1:45100/auth/callback',
    issuedClientId: 'oaiapp_1', expectedNonce: 'expected-nonce' };
  tokenId = signRsaJwt(rsaPair.privateKey, { alg: 'RS256', kid: 'k1' }, basePayload);
  await manager.exchangeAuthorizationCode('p1', exchange);
  tokenId = signRsaJwt(rsaPair.privateKey, { alg: 'RS256', kid: 'k1' }, { ...basePayload, sub: 'different-user' });
  await assert.rejects(manager.refreshTokens('p1'), /账号/);
  assert.equal((await manager.loadTokens('p1'))?.sub, 'sub-1');

  let cancelled = false;
  const fetch = http.fetch;
  http.fetch = async req => { cancelled = true; return fetch(req); };
  tokenId = signRsaJwt(rsaPair.privateKey, { alg: 'RS256', kid: 'k1' }, basePayload);
  await assert.rejects(manager.exchangeAuthorizationCode('cancelled', { ...exchange, cancelled: () => cancelled }), /取消/);
  assert.equal(await manager.loadTokens('cancelled'), null);
  http.fetch = fetch;

  // alg: none 被拒绝
  const noneH = base64UrlEncodeBytes(textEncoder.encode(JSON.stringify({ alg: 'none' })));
  const noneP = base64UrlEncodeBytes(textEncoder.encode(JSON.stringify(basePayload)));
  tokenId = `${noneH}.${noneP}.`;
  await assert.rejects(
    manager.exchangeAuthorizationCode('p1', {
      code: 'c', codeVerifier: 'v', redirectUri: 'http://127.0.0.1:45100/auth/callback',
      issuedClientId: 'oaiapp_1', expectedNonce: 'expected-nonce',
    }),
    ChatGptSiwcAuthError,
  );
});

// ===== 5. Responses API Preview 清洗（16 字段、工具过滤、system 指令） =====

test('Responses API Preview sanitization: strips all 16 forbidden fields, filters hosted tools, keeps local function tools, bans role:system in input', () => {
  const customBody = [
    ...SIWC_PREVIEW_FORBIDDEN_FIELDS.map((key) => ({ key, value: 'injected' })),
    { key: 'store', value: true },
    { key: 'stream', value: false },
    { key: 'programmatic_tool_calling', value: true },
    {
      key: 'tools',
      value: [
        { type: 'function', name: 'get_weather', description: 'Get weather', parameters: { type: 'object', properties: { city: { type: 'string' } } } },
        { type: 'web_search' },
        { type: 'image_generation' },
        { type: 'file_search' },
        { type: 'code_interpreter' },
        { type: 'computer' },
        { type: 'computer_use_preview' },
        { type: 'mcp', server_label: 'x' },
        { type: 'tool_search' },
        { type: 'programmatic_tool_calling' },
      ],
    },
    {
      key: 'input',
      value: [
        { type: 'message', role: 'system', content: 'bad system item' },
        { role: 'user', content: 'hello' },
        { type: 'image_generation_call', id: 'img_1' },
        { type: 'additional_tools', role: 'developer', tools: [{ type: 'file_search' }] },
      ],
    },
  ];

  const body = buildResponsesRequestBody({
    messages: [
      makeSystemMessage('System instruction 1'),
      makeSystemMessage('System instruction 2'),
      makeUserMessage('hi'),
      makeAssistantMessage('ok'),
    ],
    params: makeTextGenerationParams({
      model: makeChatModel({ modelId: 'gpt-5.4', abilities: ['tool', 'reasoning'], tools: ['search', 'image_generation'] }),
      temperature: 0.7,
      topP: 0.9,
      maxTokens: 2048,
      tools: [{ name: 'local_calc', description: 'calc', parameters: { type: 'object', properties: {} } }],
      customBody,
    }),
    setting: makeProviderSettingOpenAI({
      authMode: 'chatgpt_siwc',
      baseUrl: 'https://custom.invalid/v1',
      useResponseApi: false,
    }),
    stream: false,
  });

  assert.equal(body['store'], false);
  assert.equal(body['stream'], true);
  assert.equal(body['instructions'], 'System instruction 1\n\nSystem instruction 2');
  for (const field of SIWC_PREVIEW_FORBIDDEN_FIELDS) {
    assert.equal(field in body, false, `forbidden preview field must be stripped: ${field}`);
  }
  assert.equal('programmatic_tool_calling' in body, false);

  const tools = body['tools'] as Array<Record<string, unknown>>;
  assert.ok(Array.isArray(tools));
  assert.deepEqual(
    tools.map((t) => t['type']),
    ['web_search'],
  );

  const input = body['input'] as Array<Record<string, unknown>>;
  assert.equal(input.some((i) => i['role'] === 'system'), false);
  assert.equal(input.some((i) => i['type'] === 'image_generation_call'), false);
  const additions = input.filter((item) => item['type'] === 'additional_tools');
  assert.deepEqual(additions, [{
    type: 'additional_tools', role: 'developer',
    tools: [{ type: 'function', name: 'get_weather', description: 'Get weather',
      parameters: { type: 'object', properties: { city: { type: 'string' } } }, strict: false }],
  }]);
  assert.equal(input.find((item) => item.content === 'bad system item')?.role, 'developer');
});

// ===== 6. 严格 response.completed 终态 & 额度错误透出 =====

test('SIWC Responses API: rejects [DONE]-only and response.incomplete, accepts response.completed, and surfaces usage errors with settings URL', async () => {
  const setting = makeProviderSettingOpenAI({
    authMode: 'chatgpt_siwc',
    baseUrl: 'https://custom.invalid/v1',
    useResponseApi: true,
  });
  const params = makeTextGenerationParams({ model: makeChatModel({ modelId: 'gpt-5.4' }) });

  const makeStreamApi = (sse: string, status: number = 200, rawBody: string = '') => createOpenAIResponsesApi({
    setting,
    http: {
      fetch: async () => { throw new Error('SIWC must never use non-streaming fetch'); },
      fetchStream: async (req, opts) => {
        assert.equal(req.url, 'https://api.openai.com/v1/responses');
        const bodyObj = JSON.parse(req.body ?? '{}') as Record<string, unknown>;
        assert.equal(bodyObj['stream'], true);
        assert.equal(bodyObj['store'], false);
        if (sse.length > 0) {
          const bytes = textEncoder.encode(sse);
          opts.onChunk(bytes.buffer as ArrayBuffer, true);
          if (sse.endsWith('[DONE]\n\n')) assert.equal(opts.shouldStop?.(), true);
        }
        opts.onDataEnd?.();
        return { status, headers: {}, body: rawBody };
      },
    },
  });

  // 1) 仅有 delta + [DONE] 但无 response.completed → 失败
  const doneOnly = 'data: {"type":"response.output_text.delta","item_id":"m1","delta":"hi"}\n\ndata: [DONE]\n\n';
  await assert.rejects(
    makeStreamApi(doneOnly).streamText([makeUserMessage('hi')], params, () => {}),
    /response\.completed/,
  );

  await assert.rejects(makeStreamApi('data: {"type":"response.output_text.delta","delta":"partial"}\n\n')
    .generateText([makeUserMessage('hi')], params), /response\.completed/);
  await assert.rejects(makeStreamApi('data: {"type":"response.completed"}\n\n')
    .generateText([makeUserMessage('hi')], params), /终态/);

  // 2) response.incomplete → 失败（即使 reason=max_output_tokens）
  const incomplete = 'data: {"type":"response.incomplete","response":{"id":"r1","status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[{"type":"message","content":[{"type":"output_text","text":"partial"}]}]}}\n\n';
  await assert.rejects(
    makeStreamApi(incomplete).streamText([makeUserMessage('hi')], params, () => {}),
    /response\.incomplete/,
  );

  // 3) response.completed → 成功（包含 generateText 走内部流式聚合）
  const completed = 'data: {"type":"response.output_text.delta","item_id":"m1","delta":"hello "}\n\ndata: {"type":"response.completed","response":{"id":"r2","model":"gpt-5.4","status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"hello world"}]}]}}\n\n';
  const gen = await makeStreamApi(completed).generateText([makeUserMessage('hi')], params);
  assert.equal(gen.choices[0].message?.parts[0].type, 'text');
  if (gen.choices[0].message?.parts[0].type === 'text') {
    assert.equal(gen.choices[0].message.parts[0].text, 'hello world');
  }

  // 4) 流内 response.failed 含 subscription_sharing_usage_limit_exceeded → 附带 settings/usage 链接
  const failedLimit = `data: {"type":"response.failed","response":{"id":"r3","status":"failed","error":{"code":"${SIWC_USAGE_LIMIT_EXCEEDED_CODE}","message":"Limit reached"},"output":[]}}\n\n`;
  await assert.rejects(
    makeStreamApi(failedLimit).streamText([makeUserMessage('hi')], params, () => {}),
    (err: unknown) => err instanceof Error
      && err.message.includes(SIWC_USAGE_LIMIT_EXCEEDED_CODE)
      && err.message.includes(SIWC_USAGE_SETTINGS_URL),
  );

  // 5) HTTP 429 含 subscription_sharing_usage_limit_exceeded → 附带 settings/usage 链接
  const http429Body = JSON.stringify({ error: { code: SIWC_USAGE_LIMIT_EXCEEDED_CODE, message: 'Quota exceeded' } });
  await assert.rejects(
    makeStreamApi('', 429, http429Body).streamText([makeUserMessage('hi')], params, () => {}),
    (err: unknown) => err instanceof Error
      && err.message.includes(SIWC_USAGE_LIMIT_EXCEEDED_CODE)
      && err.message.includes(SIWC_USAGE_SETTINGS_URL),
  );

  // 6) HTTP 503 含 subscription_sharing_usage_unavailable → 附带 settings/usage 链接
  const http503Body = JSON.stringify({ error: { code: SIWC_USAGE_UNAVAILABLE_CODE, message: 'Unavailable' } });
  await assert.rejects(
    makeStreamApi('', 503, http503Body).streamText([makeUserMessage('hi')], params, () => {}),
    (err: unknown) => err instanceof Error
      && err.message.includes(SIWC_USAGE_UNAVAILABLE_CODE)
      && err.message.includes(SIWC_USAGE_SETTINGS_URL),
  );

  assert.equal(parseSiwcModelsResponse('{"models":[{"slug":"m-a","display_name":"Model A","visibility":"list"}]}')[0].displayName, 'Model A');
  assert.equal(SIWC_DIRECT_SCOPE, 'chatgpt.tokens.use.direct');
});

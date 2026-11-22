// ChatGptSiwcOAuthClient — 鸿蒙平台层 Sign in with ChatGPT (SIWC) 客户端
// 负责：
//   - CryptoArchitectureKit JWKS RSA/ECDSA ID Token 验签、PKCE SHA-256、安全随机数
//   - 127.0.0.1 临时端口本地回环监听 + UIAbilityContext.startAbility 拉起系统浏览器
//   - 加密安全仓凭据读写（oauth_tokens/siwc/<providerId> 自动走 PreferencesStorage AES-GCM）
//   - Provider apiKey 同步（仅在授予 chatgpt.tokens.use.direct 时写入，否则清零禁用套餐推理）
//   - 动态模型发现、单飞滚动刷新、退出撤销与首次套餐登录确认标记

import { cryptoFramework } from '@kit.CryptoArchitectureKit';
import type { common } from '@kit.AbilityKit';
import type {
  ProviderSetting,
  ProviderSettingOpenAIVariant,
  ProviderOAuthSnapshot,
  ChatGptSiwcTokens,
  SiwcModelItem,
  SiwcSignOutResult,
  SiwcJwtSignatureVerifyInput,
  SiwcAuthorizationRequest,
} from '@amber/chat-domain';
import {
  ChatGptSiwcSessionManager,
  ChatGptSiwcAuthError,
  SIWC_USAGE_SETTINGS_URL,
  siwcFirstConfirmShownKey,
  base64UrlEncodeBytes,
  utf8EncodeAsciiOrText,
  generatePkceRandomString,
  buildSiwcAuthorizationRequest,
  jwkRsaToSpkiDer,
  jwkEcToSpkiDer,
  ecdsaRawSignatureToDer,
  loadProviders,
  saveProviders,
} from '@amber/chat-domain';
import { getAppContainer, getChatKvStore } from '../di/AppContainer.ets';
import {
  startSiwcLoopbackCallback,
  type SiwcLoopbackServerHandle,
  type SiwcLoopbackCallbackResult,
} from './ChatGptSiwcLoopbackServer.ets';

// ===== CryptoArchitectureKit 实现 =====

const randomBytesCrypto = (length: number): Uint8Array => {
  const rnd: cryptoFramework.Random = cryptoFramework.createRandom();
  const blob: cryptoFramework.DataBlob = rnd.generateRandomSync(length);
  return new Uint8Array(blob.data);
};

const sha256Base64Url = (input: string): string => {
  const md: cryptoFramework.Md = cryptoFramework.createMd('SHA256');
  const raw: Uint8Array = utf8EncodeAsciiOrText(input);
  md.updateSync({ data: raw });
  const digest: cryptoFramework.DataBlob = md.digestSync();
  return base64UrlEncodeBytes(new Uint8Array(digest.data));
};

const rsaGeneratorAlgForBits = (bits: number): string => {
  if (bits <= 1024) return 'RSA1024';
  if (bits <= 2048) return 'RSA2048';
  if (bits <= 3072) return 'RSA3072';
  if (bits <= 4096) return 'RSA4096';
  return 'RSA8192';
};

const rsaVerifyAlgForJwt = (jwtAlg: string): string | null => {
  switch (jwtAlg) {
    case 'RS256': return 'RSA|PKCS1|SHA256';
    case 'RS384': return 'RSA|PKCS1|SHA384';
    case 'RS512': return 'RSA|PKCS1|SHA512';
    case 'PS256': return 'RSA|PSS|SHA256|MGF1_SHA256';
    case 'PS384': return 'RSA|PSS|SHA384|MGF1_SHA384';
    case 'PS512': return 'RSA|PSS|SHA512|MGF1_SHA512';
    default: return null;
  }
};

const ecVerifyAlgForJwt = (jwtAlg: string): string | null => {
  switch (jwtAlg) {
    case 'ES256': return 'ECC|SHA256';
    case 'ES384': return 'ECC|SHA384';
    case 'ES512': return 'ECC|SHA512';
    default: return null;
  }
};

export const verifySiwcJwtWithCryptoFramework = async (
  input: SiwcJwtSignatureVerifyInput,
): Promise<boolean> => {
  if (input.jwk.kty === 'RSA') {
    const verifyAlg: string | null = rsaVerifyAlgForJwt(input.alg);
    if (verifyAlg === null || input.jwk.n === undefined || input.jwk.e === undefined) return false;
    const spki = jwkRsaToSpkiDer(input.jwk.n, input.jwk.e);
    const generator: cryptoFramework.AsyKeyGenerator =
      cryptoFramework.createAsyKeyGenerator(rsaGeneratorAlgForBits(spki.modulusBits));
    const pubBlob: cryptoFramework.DataBlob = { data: spki.spkiDer };
    const keyPair: cryptoFramework.KeyPair = await generator.convertKey(pubBlob, null);
    const verifier: cryptoFramework.Verify = cryptoFramework.createVerify(verifyAlg);
    await verifier.init(keyPair.pubKey);
    const dataBlob: cryptoFramework.DataBlob = { data: input.signingInputBytes };
    const sigBlob: cryptoFramework.DataBlob = { data: input.signatureBytes };
    return await verifier.verify(dataBlob, sigBlob);
  }
  if (input.jwk.kty === 'EC') {
    const verifyAlg: string | null = ecVerifyAlgForJwt(input.alg);
    if (verifyAlg === null || input.jwk.crv === undefined
      || input.jwk.x === undefined || input.jwk.y === undefined) {
      return false;
    }
    const spki = jwkEcToSpkiDer(input.jwk.crv, input.jwk.x, input.jwk.y);
    const generator: cryptoFramework.AsyKeyGenerator =
      cryptoFramework.createAsyKeyGenerator(`ECC${spki.curveBits}`);
    const pubBlob: cryptoFramework.DataBlob = { data: spki.spkiDer };
    const keyPair: cryptoFramework.KeyPair = await generator.convertKey(pubBlob, null);
    const derSig: Uint8Array = ecdsaRawSignatureToDer(input.signatureBytes, spki.coordBytes);
    const verifier: cryptoFramework.Verify = cryptoFramework.createVerify(verifyAlg);
    await verifier.init(keyPair.pubKey);
    const dataBlob: cryptoFramework.DataBlob = { data: input.signingInputBytes };
    const sigBlob: cryptoFramework.DataBlob = { data: derSig };
    return await verifier.verify(dataBlob, sigBlob);
  }
  return false;
};

// ===== 单例 Manager =====

let managerInstance: ChatGptSiwcSessionManager | null = null;

const getSiwcManager = (): ChatGptSiwcSessionManager => {
  if (managerInstance === null) {
    managerInstance = new ChatGptSiwcSessionManager({
      http: getAppContainer().httpClient,
      kv: getChatKvStore(),
      verifyJwtSignature: verifySiwcJwtWithCryptoFramework,
      randomBytes: randomBytesCrypto,
    });
  }
  return managerInstance;
};

// ===== Provider apiKey 同步 =====

const syncSiwcAccessTokenToProvider = async (providerId: string, accessToken: string): Promise<void> => {
  const list: ProviderSetting[] | null = await loadProviders(getChatKvStore());
  if (list === null) return;
  let dirty: boolean = false;
  const next: ProviderSetting[] = list.map((p: ProviderSetting): ProviderSetting => {
    if (p.id !== providerId || p.type !== 'openai') return p;
    const v: ProviderSettingOpenAIVariant = p as ProviderSettingOpenAIVariant;
    if (v.authMode !== 'chatgpt_siwc' || v.apiKey === accessToken) return p;
    dirty = true;
    return {
      id: v.id,
      enabled: v.enabled,
      name: v.name,
      models: v.models,
      balanceOption: v.balanceOption,
      type: 'openai',
      apiKey: accessToken,
      baseUrl: 'https://api.openai.com/v1',
      chatCompletionsPath: v.chatCompletionsPath,
      useResponseApi: true,
      authMode: v.authMode,
      brand: v.brand,
    } as ProviderSettingOpenAIVariant;
  });
  if (dirty) await saveProviders(getChatKvStore(), next);
};

// ===== 对外平台接口 =====

export interface SiwcLoginOutcome {
  tokens: ChatGptSiwcTokens;
  showFirstPlanConfirm: boolean;
}

export interface SiwcInteractiveLoginHandle {
  promise: Promise<SiwcLoginOutcome>;
  cancel: () => void;
}

export const loadSiwcTokens = (providerId: string): Promise<ChatGptSiwcTokens | null> =>
  getSiwcManager().loadTokens(providerId);

export const getValidSiwcToken = async (
  providerId: string,
  forceRefresh: boolean = false,
): Promise<ProviderOAuthSnapshot | null> => {
  const manager: ChatGptSiwcSessionManager = getSiwcManager();
  try {
    const tokens: ChatGptSiwcTokens = await manager.getValidTokens(providerId, {
      forceRefresh,
      requireDirectScope: true,
    });
    await syncSiwcAccessTokenToProvider(providerId, tokens.accessToken);
    return { accessToken: tokens.accessToken };
  } catch (e) {
    if (e instanceof ChatGptSiwcAuthError && e.code === 'missing_direct_scope') {
      await syncSiwcAccessTokenToProvider(providerId, '');
      throw e;
    }
    return null;
  }
};

export const markSiwcFirstConfirmSeen = async (providerId: string): Promise<void> => {
  await getChatKvStore().put(siwcFirstConfirmShownKey(providerId), '1');
};

export const startSiwcInteractiveLogin = (
  providerId: string,
  abilityContext: common.UIAbilityContext,
): SiwcInteractiveLoginHandle => {
  let cancelled: boolean = false;
  let serverHandle: SiwcLoopbackServerHandle | null = null;

  const cancel = (): void => {
    cancelled = true;
    if (serverHandle !== null) {
      serverHandle.cancel().catch((): void => {});
      serverHandle = null;
    }
  };

  const run = async (): Promise<SiwcLoginOutcome> => {
    const manager: ChatGptSiwcSessionManager = getSiwcManager();
    const hostId: string = await manager.ensureHostId();
    const issuedClientId: string | null = await manager.loadIssuedClientId(providerId);
    const existingTokens: ChatGptSiwcTokens | null = await manager.loadTokens(providerId);
    if (cancelled) throw new ChatGptSiwcAuthError('oauth_error', '已取消登录');

    const codeVerifier: string = generatePkceRandomString(randomBytesCrypto, 48);
    const codeChallenge: string = sha256Base64Url(codeVerifier);
    const state: string = generatePkceRandomString(randomBytesCrypto, 24);
    const nonce: string = generatePkceRandomString(randomBytesCrypto, 24);

    const loopback: SiwcLoopbackServerHandle = await startSiwcLoopbackCallback(state, issuedClientId);
    serverHandle = loopback;
    if (cancelled) {
      await loopback.cancel();
      throw new ChatGptSiwcAuthError('oauth_error', '已取消登录');
    }

    const authReq: SiwcAuthorizationRequest = buildSiwcAuthorizationRequest({
      redirectUri: loopback.redirectUri,
      hostId,
      issuedClientId,
      codeChallenge,
      state,
      nonce,
      idTokenHint: existingTokens !== null && existingTokens.idToken.length > 0 ? existingTokens.idToken : null,
      loginHint: existingTokens !== null && existingTokens.email.length > 0 ? existingTokens.email : null,
    });

    try {
      await abilityContext.startAbility({
        action: 'ohos.want.action.viewData',
        entities: ['entity.system.browsable'],
        uri: authReq.url,
      });
    } catch (_e) {
      await loopback.cancel();
      throw new ChatGptSiwcAuthError('oauth_error', '无法拉起系统浏览器完成 ChatGPT 登录。');
    }

    const cb: SiwcLoopbackCallbackResult = await loopback.waitForCallback();
    serverHandle = null;
    if (cancelled) throw new ChatGptSiwcAuthError('oauth_error', '已取消登录');

    const tokens: ChatGptSiwcTokens = await manager.exchangeAuthorizationCode(providerId, {
      code: cb.code,
      codeVerifier,
      redirectUri: loopback.redirectUri,
      issuedClientId: cb.issuedClientId,
      expectedNonce: nonce,
    });
    if (cancelled) throw new ChatGptSiwcAuthError('oauth_error', '已取消登录');

    await syncSiwcAccessTokenToProvider(providerId, tokens.hasDirectScope ? tokens.accessToken : '');

    let showFirstPlanConfirm: boolean = false;
    if (tokens.hasDirectScope) {
      const seen: string | null = await getChatKvStore().get(siwcFirstConfirmShownKey(providerId));
      showFirstPlanConfirm = seen !== '1';
    }
    return { tokens, showFirstPlanConfirm };
  };

  return { promise: run(), cancel };
};

export const fetchSiwcModels = async (providerId: string): Promise<SiwcModelItem[]> =>
  getSiwcManager().fetchModels(providerId);

export const signOutSiwc = async (providerId: string): Promise<SiwcSignOutResult> => {
  const result: SiwcSignOutResult = await getSiwcManager().signOut(providerId);
  await syncSiwcAccessTokenToProvider(providerId, '');
  return result;
};

export const cleanupDeletedSiwcProvider = async (providerId: string): Promise<void> => {
  await getSiwcManager().clearProviderCredentials(providerId);
};

export const openSiwcUsagePage = async (abilityContext: common.UIAbilityContext): Promise<void> => {
  await abilityContext.startAbility({
    action: 'ohos.want.action.viewData',
    entities: ['entity.system.browsable'],
    uri: SIWC_USAGE_SETTINGS_URL,
  });
};

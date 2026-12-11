// HarmonyCodexRealtimeAdapters.ets — 方案 B 纯 ArkTS NetworkKit HTTP / WebSocket 与 Codex 凭据适配器
// 严禁把 OAuth Token 暴露给 ArkWeb；所有鉴权、Step 1 SDP 交换与 Step 2 Sideband WebSocket 均在原生 ArkTS 层完成。

import { http, webSocket } from '@kit.NetworkKit';
import { util } from '@kit.ArkTS';
import type { BusinessError } from '@kit.BasicServicesKit';
import type {
  CodexRealtimeCredentials,
  CodexRealtimeCredentialProvider,
  CodexRealtimeCreateCallRequestSpec,
  CodexRealtimeHttpResponse,
  CodexRealtimeHttpTransport,
  CodexRealtimeSidebandRequestSpec,
  CodexRealtimeWebSocketCallbacks,
  CodexRealtimeWebSocketConnection,
  CodexRealtimeWebSocketConnector,
  CodexVoiceAccountSummary,
} from '@amber/chat-domain';
import {
  CodexRealtimeError,
  CodexRealtimeWebSocketConnectError,
} from '@amber/chat-domain';
import { getValidCodexToken, type CodexTokens } from '../CodexOAuthClient.ets';
import { resolveSignedInCodexVoiceAccount } from './VoiceSettingsStore.ets';

const normalizeResponseHeaders = (raw: Object | undefined): Record<string, string> => {
  const out: Record<string, string> = {};
  if (raw === undefined || raw === null || typeof raw !== 'object') return out;
  const rec: Record<string, Object> = raw as Record<string, Object>;
  const keys: string[] = Object.keys(rec);
  for (let i: number = 0; i < keys.length; i++) {
    const k: string = keys[i];
    const v: Object = rec[k];
    if (typeof v === 'string') {
      out[k] = v as string;
    } else if (Array.isArray(v) && (v as Object[]).length > 0) {
      out[k] = String((v as Object[])[0]);
    } else if (v !== undefined && v !== null) {
      out[k] = String(v);
    }
  }
  return out;
};

const extractStatusCodeFromWsError = (headerObj: Record<string, string>, errMsg: string): number | null => {
  const keys: string[] = Object.keys(headerObj);
  for (let i: number = 0; i < keys.length; i++) {
    const k: string = keys[i].toLowerCase();
    if (k === ':status' || k === 'status' || k === 'statuscode') {
      const code: number = parseInt(headerObj[keys[i]], 10);
      if (!Number.isNaN(code) && code >= 100 && code < 600) return code;
    }
  }
  const m: RegExpMatchArray | null = errMsg.match(/\b(401|403|404|429|500|502|503)\b/);
  if (m !== null) return parseInt(m[1], 10);
  return null;
};

export class HarmonyCodexRealtimeCredentialProvider implements CodexRealtimeCredentialProvider {
  async resolveCredentials(forceRefresh: boolean): Promise<CodexRealtimeCredentials> {
    const account: CodexVoiceAccountSummary | null = await resolveSignedInCodexVoiceAccount();
    if (account === null) {
      throw new CodexRealtimeError(
        'not_signed_in',
        '尚未登录 ChatGPT 语音通道（Codex），请在「设置 → 语音与朗读」中登录，或切回全能模式。',
      );
    }
    const tokens: CodexTokens | null = await getValidCodexToken(account.providerId, forceRefresh);
    if (tokens === null || tokens.accessToken.trim().length === 0) {
      throw new CodexRealtimeError(
        'not_signed_in',
        'ChatGPT 语音通道登录已失效，请在「设置 → 语音与朗读」重新登录或切回全能模式。',
      );
    }
    const accountId: string = tokens.accountId.trim().length > 0
      ? tokens.accountId.trim() : account.accountId.trim();
    if (accountId.length === 0) {
      throw new CodexRealtimeError(
        'missing_account_id',
        'ChatGPT 语音通道缺少账户标识（ChatGPT-Account-Id），请在「设置 → 语音与朗读」重新登录。',
      );
    }
    return {
      accessToken: tokens.accessToken.trim(),
      accountId: accountId,
      providerId: account.providerId,
    };
  }
}

export class HarmonyCodexRealtimeHttpTransport implements CodexRealtimeHttpTransport {
  async send(request: CodexRealtimeCreateCallRequestSpec): Promise<CodexRealtimeHttpResponse> {
    const client: http.HttpRequest = http.createHttp();
    try {
      const resp: http.HttpResponse = await client.request(request.url, {
        method: http.RequestMethod.POST,
        header: request.headers,
        extraData: request.bodyJson,
        expectDataType: http.HttpDataType.STRING,
        connectTimeout: 20000,
        readTimeout: 20000,
      });
      const body: string = typeof resp.result === 'string'
        ? resp.result
        : (resp.result instanceof ArrayBuffer
          ? util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(resp.result))
          : String(resp.result ?? ''));
      return {
        statusCode: resp.responseCode,
        body: body,
        headers: normalizeResponseHeaders(resp.header as Object),
      };
    } finally {
      client.destroy();
    }
  }
}

class HarmonyWebSocketConnection implements CodexRealtimeWebSocketConnection {
  private readonly ws: webSocket.WebSocket;
  private closed: boolean = false;

  constructor(ws: webSocket.WebSocket) {
    this.ws = ws;
  }

  async sendText(text: string): Promise<void> {
    if (this.closed) {
      throw new CodexRealtimeError('sideband_not_connected', '实时语音控制通道尚未连接。');
    }
    await this.ws.send(text);
  }

  close(): void {
    if (this.closed) return;
    this.closed = true;
    this.ws.close({ code: 1000, reason: 'normal_closure' }).catch((): void => {});
  }
}

export class HarmonyCodexRealtimeWebSocketConnector implements CodexRealtimeWebSocketConnector {
  connect(
    request: CodexRealtimeSidebandRequestSpec,
    callbacks: CodexRealtimeWebSocketCallbacks,
  ): Promise<CodexRealtimeWebSocketConnection> {
    return new Promise<CodexRealtimeWebSocketConnection>(
      (resolve: (conn: CodexRealtimeWebSocketConnection) => void, reject: (err: Object) => void): void => {
        const ws: webSocket.WebSocket = webSocket.createWebSocket();
        let settled: boolean = false;
        let lastHeaders: Record<string, string> = {};

        const finishReject = (err: CodexRealtimeWebSocketConnectError): void => {
          if (settled) return;
          settled = true;
          ws.close().catch((): void => {});
          reject(err);
        };

        ws.on('headerReceive', (header: Object): void => {
          lastHeaders = normalizeResponseHeaders(header);
        });

        ws.on('open', (): void => {
          if (settled) return;
          settled = true;
          resolve(new HarmonyWebSocketConnection(ws));
        });

        ws.on('message', (err: BusinessError, value: string | ArrayBuffer): void => {
          if (err) return;
          if (typeof value === 'string') {
            callbacks.onMessage(value);
          } else if (value instanceof ArrayBuffer) {
            const text: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(value));
            callbacks.onMessage(text);
          }
        });

        ws.on('close', (_err: BusinessError, result: webSocket.CloseResult): void => {
          const reason: string = result !== undefined && result.reason !== undefined && result.reason.length > 0
            ? result.reason : `code=${result !== undefined ? result.code : 0}`;
          if (!settled) {
            const code: number | null = extractStatusCodeFromWsError(lastHeaders, reason);
            finishReject(new CodexRealtimeWebSocketConnectError(code, reason));
          } else {
            callbacks.onClose(reason, result?.code);
          }
        });

        ws.on('error', (err: BusinessError): void => {
          const msg: string = err !== undefined && err.message !== undefined ? err.message : 'WebSocket 传输错误';
          if (!settled) {
            const code: number | null = extractStatusCodeFromWsError(lastHeaders, msg);
            finishReject(new CodexRealtimeWebSocketConnectError(code, msg));
          } else {
            callbacks.onClose(msg);
          }
        });

        const options: webSocket.WebSocketRequestOptions = {
          header: request.headers,
        };
        ws.connect(request.url, options).catch((err: BusinessError): void => {
          const msg: string = err !== undefined && err.message !== undefined ? err.message : 'WebSocket 连接发起失败';
          const code: number | null = extractStatusCodeFromWsError(lastHeaders, msg);
          finishReject(new CodexRealtimeWebSocketConnectError(code, msg));
        });
      },
    );
  }
}

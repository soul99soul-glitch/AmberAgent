// ChatGptSiwcLoopbackServer — SIWC 本地回环回调服务（127.0.0.1 临时端口，绝不使用 localhost）
// 使用 @kit.NetworkKit socket.constructTCPSocketServerInstance()：
//   - listen({ address: '127.0.0.1', port: 0, family: 1 }) (API 10+)
//   - getLocalAddress() 获取临时端口 (API 12+)
//   - 强引用接入的 TCPSocketConnection 数组防止 GC 提前回收导致丢 message 回调（官方 FAQ faqs-network-44）
//   - close() 按 API 20+ 门控，低版本通过 off('connect')/off('error') + 关闭连接安全收口

import { socket } from '@kit.NetworkKit';
import { util } from '@kit.ArkTS';
import { deviceInfo, BusinessError } from '@kit.BasicServicesKit';
import {
  SIWC_CALLBACK_PATH,
  ChatGptSiwcAuthError,
  parseLoopbackHttpRequest,
  parseSiwcCallbackTarget,
  buildSiwcCallbackHtmlResponse,
  type LoopbackHttpParseResult,
  type SiwcCallbackParseResult,
} from '@amber/chat-domain';

export interface SiwcLoopbackCallbackResult {
  code: string;
  issuedClientId: string;
}

export interface SiwcLoopbackServerHandle {
  port: number;
  redirectUri: string;
  waitForCallback: () => Promise<SiwcLoopbackCallbackResult>;
  cancel: () => Promise<void>;
}

const DEFAULT_CALLBACK_TIMEOUT_MS: number = 180 * 1000;

const closeClientSafe = (client: socket.TCPSocketConnection): void => {
  try {
    client.off('message');
    client.off('close');
    client.off('error');
    client.close().catch((): void => {});
  } catch (_e) {
    // ignore close error
  }
};

const sendAndClose = (client: socket.TCPSocketConnection, responseText: string): Promise<void> => {
  const sendOpts: socket.TCPSendOptions = {
    data: responseText,
    encoding: 'utf-8',
  };
  return client.send(sendOpts)
    .catch((): void => {})
    .then((): void => {
      closeClientSafe(client);
    });
};

export const startSiwcLoopbackCallback = async (
  expectedState: string,
  expectedClientId: string | null,
  timeoutMs: number = DEFAULT_CALLBACK_TIMEOUT_MS,
): Promise<SiwcLoopbackServerHandle> => {
  const server: socket.TCPSocketServer = socket.constructTCPSocketServerInstance();
  const activeConnections: socket.TCPSocketConnection[] = [];
  const buffers: Map<number, string> = new Map<number, string>();
  const decoder: util.TextDecoder = util.TextDecoder.create('utf-8');

  let settled: boolean = false;
  let closed: boolean = false;
  let timerId: number = -1;
  let resolveCallback: (value: SiwcLoopbackCallbackResult) => void = (_v: SiwcLoopbackCallbackResult): void => {};
  let rejectCallback: (reason: Error) => void = (_e: Error): void => {};

  const callbackPromise: Promise<SiwcLoopbackCallbackResult> = new Promise<SiwcLoopbackCallbackResult>(
    (resolve, reject): void => {
      resolveCallback = resolve;
      rejectCallback = reject;
    },
  );
  // 防止调用方尚未 await 时取消产生未处理 rejection
  callbackPromise.catch((): void => {});

  const cleanupServer = async (): Promise<void> => {
    if (closed) return;
    closed = true;
    if (timerId !== -1) {
      clearTimeout(timerId);
      timerId = -1;
    }
    try {
      server.off('connect');
    } catch (_e) {
      // ignore
    }
    try {
      server.off('error');
    } catch (_e) {
      // ignore
    }
    for (const conn of activeConnections) {
      closeClientSafe(conn);
    }
    activeConnections.length = 0;
    buffers.clear();
    if (canIUse('SystemCapability.Communication.NetStack') && deviceInfo.sdkApiVersion >= 20) {
      try {
        await server.close();
      } catch (_e) {
        // ignore close errors on teardown
      }
    }
  };

  const finishSuccess = (result: SiwcLoopbackCallbackResult): void => {
    if (settled) return;
    settled = true;
    cleanupServer().finally((): void => {
      resolveCallback(result);
    });
  };

  const finishError = (err: ChatGptSiwcAuthError): void => {
    if (settled) return;
    settled = true;
    cleanupServer().finally((): void => {
      rejectCallback(err as Error);
    });
  };

  const removeConnection = (client: socket.TCPSocketConnection): void => {
    buffers.delete(client.clientId);
    const idx: number = activeConnections.indexOf(client);
    if (idx >= 0) activeConnections.splice(idx, 1);
  };

  const listenAddress: socket.NetAddress = {
    address: '127.0.0.1',
    port: 0,
    family: 1,
  };
  await server.listen(listenAddress);

  let port: number = 0;
  try {
    const bound: socket.NetAddress = await server.getLocalAddress();
    port = bound.port !== undefined ? bound.port : 0;
  } catch (e) {
    await cleanupServer();
    throw new ChatGptSiwcAuthError(
      'callback_invalid',
      `无法获取本地回环监听端口：${(e as BusinessError).message ?? String(e)}`,
    );
  }
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    await cleanupServer();
    throw new ChatGptSiwcAuthError('callback_invalid', '系统分配的回环端口无效。');
  }

  const redirectUri: string = `http://127.0.0.1:${port}${SIWC_CALLBACK_PATH}`;

  server.on('error', (err: BusinessError): void => {
    finishError(new ChatGptSiwcAuthError(
      'callback_invalid',
      `本地回调服务异常：${err.message ?? String(err.code)}`,
    ));
  });

  server.on('connect', (client: socket.TCPSocketConnection): void => {
    if (closed || settled) {
      closeClientSafe(client);
      return;
    }
    // 强引用客户端连接对象，避免 GC 回收导致收不到 message 回调
    activeConnections.push(client);
    buffers.set(client.clientId, '');

    client.on('close', (): void => {
      removeConnection(client);
    });
    client.on('error', (): void => {
      removeConnection(client);
      closeClientSafe(client);
    });

    client.on('message', (info: socket.SocketMessageInfo): void => {
      if (closed) {
        closeClientSafe(client);
        return;
      }
      const chunkText: string = decoder.decodeToString(new Uint8Array(info.message));
      const accumulated: string = (buffers.get(client.clientId) ?? '') + chunkText;
      buffers.set(client.clientId, accumulated);

      const parsedHttp: LoopbackHttpParseResult = parseLoopbackHttpRequest(accumulated);
      if (parsedHttp.status === 'incomplete') {
        return;
      }
      buffers.delete(client.clientId);

      if (parsedHttp.status === 'invalid' || parsedHttp.method !== 'GET') {
        const resp: string = buildSiwcCallbackHtmlResponse(400, 'Invalid Request', 'Unsupported HTTP request.');
        sendAndClose(client, resp);
        return;
      }

      const cb: SiwcCallbackParseResult = parseSiwcCallbackTarget(
        parsedHttp.target,
        expectedState,
        expectedClientId,
        SIWC_CALLBACK_PATH,
      );
      if (cb.kind === 'ignore') {
        // /favicon.ico 等浏览器附带请求：返回 404 关闭当前连接，保持监听
        const resp: string = buildSiwcCallbackHtmlResponse(
          cb.httpStatus,
          cb.httpStatus === 404 ? 'Not Found' : 'Bad Request',
          'Ignoring non-callback request.',
        );
        sendAndClose(client, resp);
        return;
      }

      if (cb.kind === 'error') {
        const resp: string = buildSiwcCallbackHtmlResponse(
          cb.httpStatus,
          'Sign-in Not Completed',
          cb.errorMessage ?? 'Please return to Amber and try again.',
        );
        const errCode = cb.errorCode === 'state_mismatch'
          ? 'state_mismatch'
          : (cb.errorCode === 'client_id_invalid' ? 'client_id_invalid' : 'oauth_error');
        const err = new ChatGptSiwcAuthError(errCode, cb.errorMessage ?? 'ChatGPT 授权未完成，请重试。');
        sendAndClose(client, resp).finally((): void => {
          finishError(err);
        });
        return;
      }

      const okResp: string = buildSiwcCallbackHtmlResponse(
        200,
        'Signed in to Amber',
        'You can close this tab and return to Amber.',
      );
      const code: string = cb.code as string;
      const issuedClientId: string = cb.issuedClientId as string;
      sendAndClose(client, okResp).finally((): void => {
        finishSuccess({ code, issuedClientId });
      });
    });
  });

  timerId = setTimeout((): void => {
    finishError(new ChatGptSiwcAuthError('callback_invalid', 'ChatGPT 登录超时，请重试。'));
  }, timeoutMs);

  return {
    port,
    redirectUri,
    waitForCallback: (): Promise<SiwcLoopbackCallbackResult> => callbackPromise,
    cancel: async (): Promise<void> => {
      finishError(new ChatGptSiwcAuthError('oauth_error', '已取消登录'));
      await cleanupServer();
    },
  };
};

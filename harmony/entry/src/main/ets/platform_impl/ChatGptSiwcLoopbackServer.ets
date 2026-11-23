// SIWC uses an ephemeral IPv4 loopback port. NetworkKit can close a listener from API 20.
import { socket } from '@kit.NetworkKit';
import { util } from '@kit.ArkTS';
import { deviceInfo, BusinessError } from '@kit.BasicServicesKit';
import native from 'libamber_native.so';
import type { GoogleLoopbackRequest } from 'libamber_native.so';
import {
  SIWC_CALLBACK_PATH, ChatGptSiwcAuthError, parseLoopbackHttpRequest, parseSiwcCallbackTarget,
  buildSiwcCallbackHtmlResponse,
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

interface Listener {
  port: number;
  close: () => Promise<void>;
}
type Reply = (status: number, title: string, text: string) => Promise<void>;
type Receive = (target: string, reply: Reply) => void;

const openNetworkListener = async (receive: Receive, fail: (err: ChatGptSiwcAuthError) => void): Promise<Listener> => {
  const server = socket.constructTCPSocketServerInstance();
  // NetworkKit needs a strong reference to each connection while its header is arriving.
  const buffers = new Map<socket.TCPSocketConnection, string>();
  const decoder = util.TextDecoder.create('utf-8');
  const closeClient = (client: socket.TCPSocketConnection): Promise<void> => {
    buffers.delete(client);
    client.off('message');
    client.off('error');
    client.off('close');
    return client.close().catch((): void => {});
  };
  const close = async (): Promise<void> => {
    server.off('connect');
    server.off('error');
    const closing: Promise<void>[] = [];
    buffers.forEach((_buffer: string, client: socket.TCPSocketConnection): void => {
      closing.push(closeClient(client));
    });
    closing.push(server.close());
    await Promise.all(closing);
  };
  await server.listen({ address: '127.0.0.1', port: 0, family: 1 });
  try {
    const port = (await server.getLocalAddress()).port;
    if (port === undefined || port < 1 || port > 65535) {
      throw new ChatGptSiwcAuthError('callback_invalid', '系统分配的回环端口无效。');
    }
    server.on('error', (err: BusinessError): void => {
      fail(new ChatGptSiwcAuthError('callback_invalid', `本地回调服务异常：${err.message}`));
    });
    server.on('connect', (client: socket.TCPSocketConnection): void => {
      buffers.set(client, '');
      client.on('close', (): void => { buffers.delete(client); });
      client.on('error', (): void => { closeClient(client); });
      client.on('message', (info: socket.SocketMessageInfo): void => {
        const header = (buffers.get(client) ?? '') + decoder.decodeToString(new Uint8Array(info.message));
        const parsed = parseLoopbackHttpRequest(header);
        if (parsed.status === 'incomplete') {
          buffers.set(client, header);
          return;
        }
        client.off('message');
        const reply: Reply = (status: number, title: string, text: string): Promise<void> =>
          client.send({ data: buildSiwcCallbackHtmlResponse(status, title, text), encoding: 'utf-8' })
            .finally((): Promise<void> => closeClient(client));
        if (parsed.status === 'invalid' || parsed.method !== 'GET') {
          reply(400, 'Bad Request', 'Unsupported HTTP request.').catch((): void => {});
          return;
        }
        receive(parsed.target, reply);
      });
    });
    return { port, close };
  } catch (error) {
    await close();
    throw error as Error;
  }
};

// API 12–19 use the existing native OAuth transport, which owns and closes its listening fd.
const openNativeListener = async (receive: Receive, fail: (err: ChatGptSiwcAuthError) => void): Promise<Listener> => {
  let id: string = '';
  const handle = await native.startGoogleLoopback(0, (request: GoogleLoopbackRequest): void => {
    if (request.errorCode !== null) {
      fail(new ChatGptSiwcAuthError('callback_invalid', '本地回调服务异常。'));
      return;
    }
    receive(request.requestTarget, (status: number): Promise<void> =>
      native.replyGoogleLoopback(id, request.connectionId, status));
  });
  id = handle.handleId;
  return { port: handle.port, close: (): Promise<void> => native.closeGoogleLoopback(id) };
};

export const startSiwcLoopbackCallback = async (
  expectedState: string,
  expectedClientId: string | null,
  timeoutMs: number = 180 * 1000,
): Promise<SiwcLoopbackServerHandle> => {
  let accept: (value: SiwcLoopbackCallbackResult) => void = (_value: SiwcLoopbackCallbackResult): void => {};
  let rejectCallback: (reason: Error) => void = (_error: Error): void => {};
  const callback = new Promise<SiwcLoopbackCallbackResult>((resolve, reject): void => {
    accept = resolve;
    rejectCallback = reject;
  });
  callback.catch((): void => {}); // Cancellation may precede waitForCallback().
  let listener: Listener | null = null;
  let closing: Promise<void> | null = null;
  let consumed: boolean = false;
  let timer: number = -1;
  const close = (): Promise<void> => {
    consumed = true;
    clearTimeout(timer);
    if (listener === null) return Promise.resolve();
    if (closing === null) closing = listener.close();
    return closing;
  };
  const fail = (error: ChatGptSiwcAuthError): Promise<void> => {
    const stopped = close();
    stopped.then((): void => rejectCallback(error as Error), rejectCallback);
    return stopped;
  };
  const receive: Receive = (target: string, reply: Reply): void => {
    const cb = parseSiwcCallbackTarget(target, expectedState, expectedClientId);
    if (consumed || cb.kind === 'ignore') {
      reply(consumed ? 400 : cb.httpStatus, 'Ignored', 'Ignoring non-callback request.').catch((): void => {});
      return;
    }
    consumed = true;
    const error = cb.kind === 'error' ? new ChatGptSiwcAuthError(
      cb.errorCode === 'client_id_invalid' ? 'client_id_invalid' : 'oauth_error', cb.errorMessage ?? '授权未完成。',
    ) : null;
    reply(cb.httpStatus, 'ChatGPT Sign-in', 'Return to Amber to finish signing in.')
      .catch((): void => {}) // A closed browser tab does not invalidate the received callback.
      .then(close)
      .then((): void => {
        if (error !== null) rejectCallback(error as Error);
        else accept({ code: cb.code as string, issuedClientId: cb.issuedClientId as string });
      }, rejectCallback);
  };
  listener = canIUse('SystemCapability.Communication.NetStack') && deviceInfo.sdkApiVersion >= 20
    ? await openNetworkListener(receive, fail) : await openNativeListener(receive, fail);
  timer = setTimeout((): void => {
    fail(new ChatGptSiwcAuthError('callback_invalid', 'ChatGPT 登录超时，请重试。'));
  }, timeoutMs);
  return {
    port: listener.port,
    redirectUri: `http://127.0.0.1:${listener.port}${SIWC_CALLBACK_PATH}`,
    waitForCallback: (): Promise<SiwcLoopbackCallbackResult> => callback,
    cancel: (): Promise<void> => fail(new ChatGptSiwcAuthError('oauth_error', '已取消登录')),
  };
};

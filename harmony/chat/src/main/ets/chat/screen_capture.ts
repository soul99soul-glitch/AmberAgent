import type { JsonObject, JsonValue } from './json.ts';
import type { AmberRelayItemMeta } from './cloud_dialogue_contract.ts';
import type { UIMessage, UIMessagePartCrossDeviceCard, UIMessagePartImage } from './message.ts';
import { readScreenCardPayload, readFileCardPayload } from './cross_device_card.ts';
import { toolOutputJson } from './tool_activity.ts';

// Reserved names used by old senders before they could identify a tool screenshot by relay ID.
export const isToolScreenRelayFile = (mimeType: string, filename?: string): boolean =>
  mimeType.trim().toLowerCase().startsWith('image/') &&
  /^(?:virtual-screen(?:-amber-tool|-[a-f0-9]{8}(?:-poster)?)?|remote-screen|mac-screen|amber-screen|screen-(?:[a-f0-9-]+|peek|snapshot|poster)|video-poster)\.(?:jpe?g|png|webp)$/i
    .test(filename?.trim() ?? '');

export const isScreenCaptureTool = (name: string): boolean =>
  name === 'screen.snapshot' || name === 'screen_screenshot' ||
  name === 'android_virtual_screen_screenshot' || name === 'android_virtual_screen_run';

const textValue = (value: JsonValue | undefined): string => typeof value === 'string' ? value.trim() : '';

export interface DeviceCallScreenshot {
  relayId: string;
  dataBase64: string;
  mimeType: string;
}

export const readDeviceCallScreenshot = (tool: string, result: JsonValue | null): DeviceCallScreenshot | null => {
  if (!isScreenCaptureTool(tool) || result === null || typeof result !== 'object' || Array.isArray(result)) return null;
  const nested: JsonValue | undefined = result['screenshot'];
  const shot: JsonObject = nested !== null && typeof nested === 'object' && !Array.isArray(nested) ? nested : result;
  const relayId: string = textValue(shot['relayId']);
  const dataBase64: string = textValue(shot['dataBase64']) || textValue(shot['thumbnailBase64']);
  const mimeType: string = textValue(shot['thumbnailMimeType']) || textValue(shot['mimeType']) || 'image/jpeg';
  return mimeType.startsWith('image/') && (relayId.length > 0 || dataBase64.length > 0)
    ? { relayId, dataBase64, mimeType } : null;
};

export const makeProcessScreenshot = (url: string, relayId: string = ''): UIMessagePartImage => ({
  type: 'image', url, metadata: { source_kind: 'remote_screen_capture', relay_id: relayId },
});

export const isProcessScreenshot = (part: UIMessagePartImage): boolean =>
  part.metadata?.['source_kind'] === 'remote_screen_capture' ||
  part.metadata?.['source_kind'] === 'remote_virtual_screen_capture';

export const canRefreshScreenCard = (card: UIMessagePartCrossDeviceCard): boolean => {
  if (card.kind !== 'screen') return false;
  const payload = readScreenCardPayload(card);
  return payload.liveSessionId.trim().length > 0 && payload.targetDeviceId.trim().length > 0 && payload.videoRef.length === 0;
};

export const isProcessScreenCard = (card: UIMessagePartCrossDeviceCard): boolean =>
  card.kind === 'screen' && !canRefreshScreenCard(card) && readScreenCardPayload(card).videoRef.length === 0
  && readScreenCardPayload(card).imageRef.length > 0;

export const isToolScreenFileCard = (card: UIMessagePartCrossDeviceCard): boolean => {
  if (card.kind !== 'file') return false;
  const file = readFileCardPayload(card);
  return file.direction === 'in' && isToolScreenRelayFile(file.mimeType, file.name);
};

export interface ProcessScreenshots {
  urls: string[];
  relayIds: string[];
}

export const collectProcessScreenshots = (messages: UIMessage[]): ProcessScreenshots => {
  const urls: Set<string> = new Set<string>();
  const relayIds: Set<string> = new Set<string>();
  const add = (url: string, relayId: string): void => {
    if (url.length === 0 || (relayId.length > 0 && relayIds.has(relayId))) return;
    if (relayId.length > 0) relayIds.add(relayId);
    urls.add(url);
  };
  for (const message of messages) {
    if (message.role !== 'assistant') continue;
    for (const part of message.parts) {
      if (part.type === 'image' && isProcessScreenshot(part)) {
        add(part.url, textValue(part.metadata?.['relay_id']));
      } else if (part.type === 'crossDeviceCard' && isProcessScreenCard(part)) {
        add(readScreenCardPayload(part).imageRef, textValue(part.payload['relayId']));
      } else if (part.type === 'tool') {
        const legacy: JsonObject = part.toolName === 'device_screen_snapshot' || part.toolName === 'relay_receive_item'
          ? toolOutputJson(part) : {};
        const legacyScreen: boolean = part.toolName === 'device_screen_snapshot' ||
          isToolScreenRelayFile(textValue(legacy['mimeType']), textValue(legacy['name']));
        for (const output of part.output) {
          if (output.type === 'image' && (isProcessScreenshot(output) || legacyScreen)) {
            add(output.url, textValue(output.metadata?.['relay_id']) || textValue(legacy['relayId']));
          } else if (output.type === 'crossDeviceCard' && isProcessScreenCard(output)) {
            add(readScreenCardPayload(output).imageRef, textValue(output.payload['relayId']) || textValue(legacy['relayId']));
          }
        }
      }
    }
  }
  return { urls: Array.from(urls), relayIds: Array.from(relayIds) };
};

interface PendingScreenRelay {
  sourceDeviceId: string;
  settled: Promise<void>;
}

export class ScreenRelayTracker {
  private readonly known: Set<string> = new Set<string>();
  private readonly pending: Set<PendingScreenRelay> = new Set<PendingScreenRelay>();

  remember(relayId: string): void {
    if (relayId.length === 0 || this.known.has(relayId)) return;
    if (this.known.size >= 512) {
      const oldest: string | undefined = this.known.values().next().value;
      if (oldest !== undefined) this.known.delete(oldest);
    }
    this.known.add(relayId);
  }

  has(relayId: string): boolean {
    return this.known.has(relayId);
  }

  isToolImage(item: AmberRelayItemMeta): boolean {
    return item.kind === 'image' && (this.known.has(item.id) || isToolScreenRelayFile(item.mimeType, item.filename));
  }

  async track<T>(sourceDeviceId: string, request: Promise<T>, relayIdOf: (value: T) => string): Promise<T> {
    const result: Promise<T> = request.then((value: T): T => {
      this.remember(relayIdOf(value));
      return value;
    });
    const pending: PendingScreenRelay = {
      sourceDeviceId,
      settled: result.then((): void => {}, (): void => {}),
    };
    this.pending.add(pending);
    try {
      return await result;
    } finally {
      this.pending.delete(pending);
    }
  }

  async shouldPresentInInbox(item: AmberRelayItemMeta): Promise<boolean> {
    if (item.kind === 'clipboard' || item.kind === 'video' || this.isToolImage(item)) return false;
    if (item.kind !== 'image') return true;
    // Older gateways may publish the image before returning its ID, without a filename.
    const waits: Promise<void>[] = [];
    for (const request of this.pending) {
      if (request.sourceDeviceId.length === 0 || request.sourceDeviceId === item.sourceDeviceId) waits.push(request.settled);
    }
    if (waits.length > 0) await Promise.all(waits);
    return !this.isToolImage(item);
  }
}

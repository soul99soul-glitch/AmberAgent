// VoiceCallHostWiring.ets — 鸿蒙 ChatPage 与 VoiceCallController 的宿主端口装配
// 职责：
// - 记忆召回（复用 recallMemoryRecords + MemoryStore，尊重运行时开关与字数预算）
// - 通话中选图/拍照（复用 PhotoViewPicker / cameraPicker + compressImageAsDataUrl，不挂断通话）
// - 跨端无感调度（读取已配对 MacGatewayConnection，单次派发不修改持久化默认宿主）
// - 挂断后去重沉淀顺口待办与长期记忆（写入 PersonalTodoStore 与 MemoryStore，失败静默降级）

import { camera, cameraPicker } from '@kit.CameraKit';
import { photoAccessHelper } from '@kit.MediaLibraryKit';
import type { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import type {
  KeyValueStore, MemoryRecord, PersonalTodoItem, PersonalTodoState, UIMessage,
  VoiceCallRecapResult, VoiceHostAvailability, VoiceHostTarget,
} from '@amber/chat-domain';
import {
  detectRequestedVoiceHost, newId, recallMemoryRecords,
  deduplicateVoiceTodos, deduplicateVoiceFacts, voiceHostDisplayName,
} from '@amber/chat-domain';
import { loadAgentRuntimeSnapshot, type AgentRuntimeSnapshot } from '../AgentRuntimePrefs.ets';
import { compressImageAsDataUrl } from '../ImageCompress.ets';
import { getMemoryLibraryOps, getMemoryReadRepository } from '../MemoryStore.ets';
import { getPersonalTodoStore } from '../PersonalTodoRuntime.ets';
import type { ChatCloudDialogueSession } from '../chat/ChatCloudDialogueSession.ets';
import {
  MacGatewayClient, sameApprovalPairing,
  type CloudDialogueReceipt, type MacGatewayConnection, type MacGatewayStatus,
} from '../MacGatewayClient.ets';
import type { VoiceCallRecapPersistOutcome } from './VoiceCallController.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.VoiceHost';
let recapPersistenceTail: Promise<void> = Promise.resolve();

export const loadVoiceCoreMemories = async (
  kvStore: KeyValueStore,
  messages: UIMessage[],
): Promise<string[]> => {
  try {
    const runtime: AgentRuntimeSnapshot = await loadAgentRuntimeSnapshot(kvStore);
    const records: MemoryRecord[] = await recallMemoryRecords(
      {
        enableCoreMemory: runtime.enableCoreMemory,
        enableShortTermMemory: runtime.enableShortTermMemory,
        enableLongTermMemory: runtime.enableLongTermMemory,
        memoryRecall: runtime.memoryRecall,
      },
      messages,
      getMemoryReadRepository(),
      Date.now(),
    );
    const out: string[] = [];
    for (let i: number = 0; i < records.length; i++) {
      const content: string = records[i].content.trim();
      if (content.length > 0) out.push(content);
    }
    return out;
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'loadVoiceCoreMemories failed: %{public}s', err instanceof Error ? err.message : String(err));
    return [];
  }
};

export const pickVoiceImagesFromGallery = async (): Promise<string[]> => {
  const options: photoAccessHelper.PhotoSelectOptions = new photoAccessHelper.PhotoSelectOptions();
  options.MIMEType = photoAccessHelper.PhotoViewMIMETypes.IMAGE_TYPE;
  options.maxSelectNumber = 2;
  const photoPicker: photoAccessHelper.PhotoViewPicker = new photoAccessHelper.PhotoViewPicker();
  const result: photoAccessHelper.PhotoSelectResult = await photoPicker.select(options);
  const uris: string[] = result.photoUris;
  if (uris.length === 0) return [];
  const dataUrls: string[] = [];
  for (let i: number = 0; i < uris.length; i++) {
    try {
      const compressed: string = await compressImageAsDataUrl(uris[i], false);
      if (compressed.length > 0) dataUrls.push(compressed);
    } catch (err) {
      hilog.warn(DOMAIN, TAG, 'voice pick image compress failed: %{public}s', err instanceof Error ? err.message : String(err));
    }
  }
  if (dataUrls.length === 0) throw new Error('无法读取所选图片，请换一张再试');
  return dataUrls;
};

export const takeVoicePhotoWithCamera = async (
  abilityContext: common.UIAbilityContext,
): Promise<string | null> => {
  const profile: cameraPicker.PickerProfile = {
    cameraPosition: camera.CameraPosition.CAMERA_POSITION_BACK,
  };
  const result: cameraPicker.PickerResult = await cameraPicker.pick(
    abilityContext,
    [cameraPicker.PickerMediaType.PHOTO],
    profile,
  );
  if (result.resultCode === 0 && result.resultUri.length > 0) {
    return await compressImageAsDataUrl(result.resultUri, false);
  }
  return null;
};

export const readVoiceHostAvailability = async (
  cloudDialogue: ChatCloudDialogueSession,
  prompt: string,
): Promise<VoiceHostAvailability> => {
  const conn: MacGatewayConnection | null = cloudDialogue.currentConnection();
  const requested: VoiceHostTarget | null = detectRequestedVoiceHost(prompt);
  const local: VoiceHostAvailability = {
    macPaired: false, cloudPaired: false, gatewayName: '', defaultHost: 'local',
  };
  if (!cloudDialogue.paired || conn === null || requested === 'local'
    || (requested === null && !cloudDialogue.isActiveMode())) return local;

  let status: MacGatewayStatus;
  try {
    status = await MacGatewayClient.of(conn).status();
  } catch (_err) {
    return local;
  }
  if (!sameApprovalPairing(cloudDialogue.currentConnection(), conn) || status.gateway?.id !== conn.gatewayId) return local;

  // amberd's status includes the memory high-water mark, including revision zero.
  const connectedHost: VoiceHostTarget = typeof status.memoryRev === 'number' ? 'cloud' : 'mac';
  return {
    macPaired: connectedHost === 'mac',
    cloudPaired: connectedHost === 'cloud',
    gatewayName: status.gateway.name,
    gatewayId: conn.gatewayId,
    defaultHost: cloudDialogue.isActiveMode() ? connectedHost : 'local',
  };
};

export const dispatchVoiceRemoteHostPrompt = async (
  cloudDialogue: ChatCloudDialogueSession,
  conversationId: string,
  target: 'mac' | 'cloud',
  prompt: string,
  gatewayId?: string,
): Promise<string> => {
  const conn: MacGatewayConnection | null = cloudDialogue.currentConnection();
  if (!cloudDialogue.paired || conn === null || conn.gatewayId !== gatewayId) {
    throw new Error('远端网关已切换，请重新发起');
  }
  const hostLabel: string = voiceHostDisplayName(target, cloudDialogue.gatewayName);
  const receipt: CloudDialogueReceipt = await cloudDialogue.sendMessage(prompt, newId(), conversationId);
  if (receipt.state === 'cancelled') throw new Error('远端已取消这次请求');
  return `${hostLabel} 已收到请求，进度和结果会同步到对话里。`;
};

export const persistVoiceCallRecapItems = (
  kvStore: KeyValueStore,
  conversationId: string,
  recap: VoiceCallRecapResult,
): Promise<VoiceCallRecapPersistOutcome> => {
  const operation: Promise<VoiceCallRecapPersistOutcome> = recapPersistenceTail.then(
    (): Promise<VoiceCallRecapPersistOutcome> => saveRecapItems(kvStore, conversationId, recap));
  recapPersistenceTail = operation.then((): void => {}, (): void => {});
  return operation;
};

const saveRecapItems = async (
  kvStore: KeyValueStore,
  conversationId: string,
  recap: VoiceCallRecapResult,
): Promise<VoiceCallRecapPersistOutcome> => {
  let todosSaved: number = 0;
  let memoriesSaved: number = 0;

  if (recap.extractedTodos.length > 0) {
    try {
      const todoStore = getPersonalTodoStore();
      const state: PersonalTodoState = await todoStore.ensureLoaded();
      const existingTitles: string[] = state.items.map((item: PersonalTodoItem): string => item.title);
      const uniqueTodos = deduplicateVoiceTodos(recap.extractedTodos, existingTitles);
      for (let i: number = 0; i < uniqueTodos.length; i++) {
        await todoStore.add({
          title: uniqueTodos[i].title,
          note: uniqueTodos[i].note,
          kind: 'todo',
          conversationId: conversationId,
          sourceLabel: '语音通话',
        });
        todosSaved++;
      }
    } catch (err) {
      hilog.warn(DOMAIN, TAG, 'persist voice todos failed: %{public}s', err instanceof Error ? err.message : String(err));
    }
  }

  if (recap.extractedFacts.length > 0) {
    try {
      const runtime: AgentRuntimeSnapshot = await loadAgentRuntimeSnapshot(kvStore);
      if (!runtime.enableLongTermMemory) return { todosSaved: todosSaved, memoriesSaved: 0 };
      const memOps = getMemoryLibraryOps();
      const existingRecords: MemoryRecord[] = await memOps.getAllRecords();
      const existingContents: string[] = existingRecords.map((r: MemoryRecord): string => r.content);
      const uniqueFacts = deduplicateVoiceFacts(recap.extractedFacts, existingContents);
      for (let i: number = 0; i < uniqueFacts.length; i++) {
        await memOps.addMemory({
          scope: 'long_term',
          kind: 'user',
          content: uniqueFacts[i].content,
          assistantId: '__long_term__',
          sourceConversationId: conversationId,
          confidence: 0.78,
        });
        memoriesSaved++;
      }
    } catch (err) {
      hilog.warn(DOMAIN, TAG, 'persist voice memories failed: %{public}s', err instanceof Error ? err.message : String(err));
    }
  }

  return {
    todosSaved: todosSaved,
    memoriesSaved: memoriesSaved,
  };
};

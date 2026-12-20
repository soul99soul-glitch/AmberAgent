// VoiceCallHostWiring.ets — 鸿蒙 ChatPage 与 VoiceCallController 的宿主端口装配
// 职责：
// - 记忆召回（复用 recallMemoryRecords + MemoryStore，尊重运行时开关与字数预算）
// - 通话中选图/拍照（复用 PhotoViewPicker / cameraPicker + compressImageAsDataUrl，不挂断通话）
// - 跨端无感调度（读取已配对 MacGatewayConnection，单次派发不修改持久化默认宿主）
// - 挂断后去重沉淀顺口待办与长期记忆（写入 PersonalTodoStore 与 MemoryStore，失败静默降级）

import { camera, cameraPicker } from '@kit.CameraKit';
import { photoAccessHelper } from '@kit.MediaLibraryKit';
import { fileIo, picker } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import type { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import type {
  Conversation, KeyValueStore, MemoryRecord, MessageChunk, PersonalTodoItem, PersonalTodoState, UIMessage,
  UIMessagePartDocument, VoiceCallRecapResult, VoiceHostAvailability, VoiceHostTarget,
  PendingApprovalItem, ApprovalResolveDecision, ApprovalResolveResponse,
} from '@amber/chat-domain';
import {
  detectRequestedVoiceHost, newId, recallMemoryRecords,
  deduplicateVoiceTodos, deduplicateVoiceFacts, voiceHostDisplayName,
  makeChatModel, makeTextGenerationParams, makeUserMessage, recapCustomBody, toText,
  FILE_FOLDERS_UPLOAD, isVoiceReadableTextFileName, isPathWithinPreservedAttachmentDir,
} from '@amber/chat-domain';
import {
  readTaskModelReference, resolveChatRuntime, resolveTaskModelReference, TASK_TITLE_MODEL_KEY,
  type ChatProviderChoice, type ChatRuntime,
} from '../../di/AppContainer.ets';
import { EntryAbortController } from '../EntryAbortController.ets';
import {
  fetchDualSlotPendingApprovals,
  resolveCrossDeviceApproval,
} from '../CrossDeviceWave2Runtime.ets';
import { loadAgentRuntimeSnapshot, type AgentRuntimeSnapshot } from '../AgentRuntimePrefs.ets';
import { compressImageAsDataUrl } from '../ImageCompress.ets';
import { getMemoryLibraryOps, getMemoryReadRepository } from '../MemoryStore.ets';
import { getPersonalTodoStore } from '../PersonalTodoRuntime.ets';
import type { ChatCloudDialogueSession } from '../chat/ChatCloudDialogueSession.ets';
import {
  MacGatewayClient, MacGatewayError, sameApprovalPairing,
  type CloudDialogueReceipt, type MacGatewayConnection, type MacGatewayStatus,
} from '../MacGatewayClient.ets';
import type { VoiceCallRecapPersistOutcome, VoiceCallTextDocument } from './VoiceCallController.ets';
import { materializeDocumentAttachment, MAX_DOCUMENT_ATTACHMENT_BYTES } from '../DocumentAttachmentSupport.ets';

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

const safeFileNameFromPickerUri = (uri: string): string => {
  const cleaned: string = uri.split('?')[0].split('#')[0];
  const slash: number = cleaned.lastIndexOf('/');
  const raw: string = slash >= 0 ? cleaned.slice(slash + 1) : cleaned;
  try {
    const decoded: string = decodeURIComponent(raw).trim();
    return decoded.length > 0 ? decoded : 'document.txt';
  } catch {
    return raw.trim().length > 0 ? raw.trim() : 'document.txt';
  }
};

const readBoundedBytesFromUri = (uri: string, maxBytes: number): Uint8Array => {
  const file: fileIo.File = fileIo.openSync(uri, fileIo.OpenMode.READ_ONLY);
  try {
    const chunks: Uint8Array[] = [];
    let total: number = 0;
    const bufSize: number = 64 * 1024;
    while (true) {
      const buf: ArrayBuffer = new ArrayBuffer(bufSize);
      const read: number = fileIo.readSync(file.fd, buf);
      if (read <= 0) break;
      total += read;
      if (total > maxBytes) throw new Error('文件超过 10MB 限制');
      chunks.push(new Uint8Array(buf, 0, read).slice());
    }
    const merged: Uint8Array = new Uint8Array(total);
    let offset: number = 0;
    for (const chunk of chunks) {
      merged.set(chunk, offset);
      offset += chunk.byteLength;
    }
    return merged;
  } finally {
    fileIo.closeSync(file);
  }
};

export const pickVoiceDocumentInCall = async (
  abilityContext: common.UIAbilityContext,
): Promise<VoiceCallTextDocument | null> => {
  let uris: string[];
  try {
    const docPicker: picker.DocumentViewPicker = new picker.DocumentViewPicker(abilityContext);
    const options: picker.DocumentSelectOptions = new picker.DocumentSelectOptions();
    options.maxSelectNumber = 1;
    uris = await docPicker.select(options);
  } catch {
    return null;
  }
  if (uris.length === 0) return null;
  const uri: string = uris[0];
  const fileName: string = safeFileNameFromPickerUri(uri);
  if (!isVoiceReadableTextFileName(fileName)) {
    throw new Error('仅支持选择 .md、.markdown 或 .txt 文本文件进行朗读');
  }
  const bytes: Uint8Array = readBoundedBytesFromUri(uri, MAX_DOCUMENT_ATTACHMENT_BYTES);
  const text: string = util.TextDecoder.create('utf-8', { fatal: false }).decodeToString(bytes);
  const mime: string = fileName.toLowerCase().endsWith('.txt') ? 'text/plain' : 'text/markdown';
  const b64: string = new util.Base64Helper().encodeToStringSync(bytes);
  let preservedPath: string | null = null;
  try {
    const materialized: UIMessagePartDocument = await materializeDocumentAttachment({
      type: 'document',
      url: `data:${mime};base64,${b64}`,
      fileName,
      mime,
      metadata: null,
    });
    if (materialized.url.startsWith('file://')) {
      preservedPath = materialized.url.slice('file://'.length);
    }
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'voice doc materialize failed: %{public}s', err instanceof Error ? err.message : String(err));
  }
  return { fileName, text, preservedPath, mime };
};

export const readPreservedVoiceAttachmentText = (
  abilityContext: common.UIAbilityContext,
  rawPath: string,
): string | null => {
  const cleanedPath: string = rawPath.startsWith('file://') ? rawPath.slice('file://'.length) : rawPath;
  const allowedRoot: string = `${abilityContext.filesDir}/${FILE_FOLDERS_UPLOAD}`;
  if (!isPathWithinPreservedAttachmentDir(cleanedPath, allowedRoot)) return null;
  try {
    const stat: fileIo.Stat = fileIo.lstatSync(cleanedPath);
    if (stat.isSymbolicLink() || !stat.isFile() || stat.size > MAX_DOCUMENT_ATTACHMENT_BYTES) return null;
    const bytes: Uint8Array = readBoundedBytesFromUri(cleanedPath, MAX_DOCUMENT_ATTACHMENT_BYTES);
    return util.TextDecoder.create('utf-8', { fatal: false }).decodeToString(bytes);
  } catch {
    return null;
  }
};

export const readVoiceHostAvailability = async (
  cloudDialogue: ChatCloudDialogueSession,
  prompt: string,
): Promise<VoiceHostAvailability> => {
  const macConn: MacGatewayConnection | null = cloudDialogue.connectionForSlot('mac');
  const cloudConn: MacGatewayConnection | null = cloudDialogue.connectionForSlot('cloud');
  const requested: VoiceHostTarget | null = detectRequestedVoiceHost(prompt);
  const defaultHost: VoiceHostTarget = cloudDialogue.effectiveDialogueHost();
  const local: VoiceHostAvailability = {
    macPaired: false,
    cloudPaired: false,
    gatewayName: '',
    defaultHost: 'local',
  };
  const target: VoiceHostTarget = requested ?? defaultHost;
  if (target === 'local') return local;
  const conn: MacGatewayConnection | null = target === 'mac' ? macConn : cloudConn;
  if (conn === null) return local;
  let status: MacGatewayStatus;
  try {
    status = await MacGatewayClient.of(conn).status();
  } catch (error) {
    if (error instanceof MacGatewayError && error.kind === 'unauthorized') {
      await cloudDialogue.handleRejectedPairing(conn);
    }
    return local;
  }
  if (status.gateway?.id !== conn.gatewayId || !sameApprovalPairing(cloudDialogue.connectionForSlot(target), conn)
    || (requested === null && cloudDialogue.effectiveDialogueHost() !== defaultHost)) return local;

  return {
    macPaired: target === 'mac',
    cloudPaired: target === 'cloud',
    gatewayName: status.gateway.name,
    gatewayId: conn.gatewayId,
    macGatewayName: target === 'mac' ? status.gateway.name : macConn?.name,
    macGatewayId: macConn?.gatewayId,
    cloudGatewayName: target === 'cloud' ? status.gateway.name : cloudConn?.name,
    cloudGatewayId: cloudConn?.gatewayId,
    defaultHost,
  };
};

export const dispatchVoiceRemoteHostPrompt = async (
  cloudDialogue: ChatCloudDialogueSession,
  conversationId: string,
  target: 'mac' | 'cloud',
  prompt: string,
  gatewayId?: string,
): Promise<string> => {
  const conn: MacGatewayConnection | null = cloudDialogue.connectionForSlot(target);
  if (conn === null || (gatewayId !== undefined && gatewayId.length > 0 && conn.gatewayId !== gatewayId)) {
    throw new Error('目标终端连接已变更，请重新发起');
  }
  const hostLabel: string = voiceHostDisplayName(target, conn.name);
  const receipt: CloudDialogueReceipt = await cloudDialogue.sendMessageToSlot(
    target,
    prompt,
    newId(),
    conversationId,
  );
  if (receipt.state === 'cancelled') throw new Error('远端已取消这次请求');
  return `${hostLabel} 已收到请求，结果会同步到对话里。`;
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

export const generateVoiceCallRecapText = async (
  conversation: Conversation,
  prompt: string,
): Promise<string> => {
  const current: ChatRuntime | null = await resolveChatRuntime(conversation.assistantId);
  const choice: ChatProviderChoice | null = await resolveTaskModelReference(
    await readTaskModelReference(TASK_TITLE_MODEL_KEY),
    current === null ? undefined : current.resolvedChoice,
  );
  if (choice === null) throw new Error('未配置可用的纪要模型');
  const runtime: ChatRuntime | null = current !== null
    && choice.model.id === current.resolvedChoice.model.id
    && choice.providerContainerId === current.resolvedChoice.providerContainerId
    ? current
    : await resolveChatRuntime(conversation.assistantId, choice.model.id, choice.providerContainerId);
  if (runtime === null) throw new Error('纪要模型当前不可用');
  const abort: EntryAbortController = new EntryAbortController();
  let timer: number = -1;
  const deadline: Promise<MessageChunk> = new Promise<MessageChunk>(
    (_resolve: (chunk: MessageChunk) => void, reject: (error: Error) => void): void => {
      timer = setTimeout((): void => {
        reject(new Error('语音纪要生成超时'));
        abort.abort();
      }, 25000);
    },
  );
  const generation: Promise<MessageChunk> = runtime.api.generateText(
    [makeUserMessage(prompt)],
    makeTextGenerationParams({
      model: makeChatModel({
        modelId: runtime.params.model.modelId,
        displayName: runtime.params.model.displayName,
        abilities: runtime.params.model.abilities,
        inputModalities: runtime.params.model.inputModalities,
        outputModalities: runtime.params.model.outputModalities,
        tools: [],
      }),
      temperature: 0.2,
      maxTokens: 1400,
      topP: runtime.params.topP,
      customBody: recapCustomBody(runtime.params.customBody),
      tools: [],
      reasoningLevel: 'off',
    }),
    { signal: abort.signal },
  );
  try {
    generation.catch((): void => {});
    const chunk: MessageChunk = await Promise.race([generation, deadline]);
    return chunk.choices.length === 0 ? '' : toText(chunk.choices[0].message);
  } finally {
    clearTimeout(timer);
  }
};

export const fetchVoiceRemotePendingApprovals = (
  kvStore: KeyValueStore,
): Promise<PendingApprovalItem[]> => fetchDualSlotPendingApprovals(kvStore);

export const resolveVoiceRemotePendingApproval = (
  kvStore: KeyValueStore,
  item: PendingApprovalItem,
  decision: ApprovalResolveDecision,
  answer?: string,
  reason?: string,
): Promise<ApprovalResolveResponse> => resolveCrossDeviceApproval(item, decision, answer, reason, kvStore, true);

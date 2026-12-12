import { promptAction } from '@kit.ArkUI';
import { picker } from '@kit.CoreFileKit';
import { camera, cameraPicker } from '@kit.CameraKit';
import { photoAccessHelper } from '@kit.MediaLibraryKit';
import { util } from '@kit.ArkTS';
import type { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import type { ActiveTaskStatusSummary, Conversation, FastInterjectionClassifier, JsonObject, LiveInterjectionDecision, UIMessage, UIMessagePart, UIMessagePartAudio, UIMessagePartVideo, PendingUserMessage, PendingUserMessageMode, KeyValueStore, ChatTimelineRow, ImageGuardSettings, VisionModelHealth, DeepReadOpenEvent, MentionRoleItem, JevCompletionNotice, JevCompletionFacts, JevVerificationComposerAction, ComposerReplyDraft, MessageReplyTo, CloudDialogueAttachmentInput } from '@amber/chat-domain';
import { currentMessages, toText, loadSearchPrefs, SearchSettings, firstImageBlockingIssue, firstImageBlockingIssueForSend, inspectImageAttachment, imageAttachmentBlocksSend, appendSmartUiContinuation, isExplicitSmartUiContinuation, appendSmartUiDraft, jevUnverifiedChanges, jevVerificationComposerAction, resolveLiveInterjection, withInterjectionMetadata, makeUIMessage, toMessageNode, nowIso, buildLocalReplyToFromDraft, AMBER_RELAY_MAX_BYTES, MAX_LOCAL_MEDIA_BYTES, MAX_MEDIA_ATTACHMENTS_PER_MESSAGE, estimateBase64DecodedBytes, formatMediaSizeMb, mediaPartDurationSeconds, mediaPartFileName, mediaPartFileSizeBytes } from '@amber/chat-domain';
import type { ChatProviderChoice } from '../../di/ChatRuntimeContracts.ets';
import type { ConversationRunService, ConversationRunCommand, ConversationRunSnapshot, ConversationEditCommand, ConversationSendCommand } from '../ConversationRunService.ets';
import type { SmartUiContinuationCapture } from './ChatSmartUiSession.ets';
import type { ChatCloudDialogueSession } from './ChatCloudDialogueSession.ets';
import type { OcrSeed } from '../OcrSupport.ets';
import type { QuickMessage } from '../../components/SlashCommandPanel.ets';
import { compressImageAsDataUrl } from '../ImageCompress.ets';
import { encodeImageDetailed } from '../EntryImageEncoder.ets';
import { mimeByName, readUriBytes, loadAttachDataUrl, importMediaUriToSandbox, checkLocalMediaReadable } from './ChatAttachmentIO.ets';
import type { ImportedSandboxMedia } from './ChatAttachmentIO.ets';
import { extractMediaMetadata } from './ChatMediaMetadata.ets';
import type { ExtractedMediaMetadata } from './ChatMediaMetadata.ets';
type MsgRow = ChatTimelineRow;
// 待发文件附件(选取时一次性读入并转 data: URL)
export interface PendingDoc {
  url: string;
  fileName: string;
  mime: string;
}

// 待发视频/音频附件（文件优先：仅保存沙盒 file:// 路径与元数据，不常驻大 Base64）
export interface PendingMedia {
  kind: 'video' | 'audio';
  url: string;
  fileName: string;
  mime: string;
  fileSizeBytes: number;
  durationSeconds?: number;
  thumbnailPath?: string;
}

const QUICK_MESSAGES_KEY: string = 'quick_messages';

function decodeQuickMessages(raw: string | null): QuickMessage[] {
  if (raw === null) return [];
  try {
    const parsed: QuickMessage[] = JSON.parse(raw) as QuickMessage[];
    if (!Array.isArray(parsed)) return [];
    const out: QuickMessage[] = [];
    for (const item of parsed) {
      if (typeof item.id !== 'string' || typeof item.title !== 'string' || typeof item.content !== 'string') {
        continue;
      }
      if (item.content.trim().length === 0) continue;
      out.push({ id: item.id, title: item.title, content: item.content });
    }
    return out;
  } catch (_e) {
    return [];
  }
}

export interface ChatComposerPorts {
  kvStore: KeyValueStore;
  runService: ConversationRunService;
  currentConversation: () => Conversation | null;
  isSending: () => boolean;
  currentQueue: () => PendingUserMessage[];
  currentCompletionNotice: () => JevCompletionNotice | null;
  setCompletionNotice: (notice: JevCompletionNotice | null) => void;
  error: (message: string) => void;
  resolveChoice: (assistantId?: string) => Promise<ChatProviderChoice | null>;
  loadOcrSeed: () => Promise<OcrSeed>;
  probeOcrHealth: (seed: OcrSeed) => Promise<VisionModelHealth>;
  submit: (command: ConversationRunCommand) => boolean;
  dismissKeyboard: () => void;
  autoScrollEnabled: () => boolean;
  jumpToBottom: () => void;
  openDeepRead?: (event: DeepReadOpenEvent) => void;
  captureContinuation: (text: string) => SmartUiContinuationCapture | null;
  continuationAvailable: () => boolean;
  continuationCurrent: (capture: SmartUiContinuationCapture | null) => boolean;
  loadMentionRoles: () => Promise<MentionRoleItem[]>;
  abilityContext: () => common.UIAbilityContext;
  cloudDialogue?: () => ChatCloudDialogueSession | null;
  sealIdleEpisode?: (conversation: Conversation) => Promise<void>;
  clearSuggestions?: () => void;
  requestInputFocus?: () => void;
}

@Observed
export class ChatComposerSession {
  inputText: string = '';
  pendingImages: string[] = [];
  pendingMedia: PendingMedia[] = [];
  pendingDocs: PendingDoc[] = [];
  editingNodeId: string = '';
  editingMessageId: string = '';
  replyDraft: ComposerReplyDraft | null = null;
  materializingImages: boolean = false;
  pickerToken: number = 0;
  sendPrechecking: boolean = false;
  sendPreflightSeq: number = 0;
  draftSaveTimer: number = -1;
  initialImagePickerConsumed: boolean = false;
  quickMessages: QuickMessage[] = [];
  searchSettings: SearchSettings | null = null;
  mentionRoles: MentionRoleItem[] = [];
  quickMessagesSeq: number = 0;
  searchSettingsSeq: number = 0;
  subAgentEnabled: boolean = false;
  subAgentMode: string = 'roster';
  imageGenConfigured: boolean = false;
  ocrSeed: OcrSeed | null = null;
  inputFocused: boolean = false;
  private ports: ChatComposerPorts | null = null;
  private pageAlive: boolean = false;
  private pageVisible: boolean = false;
  private existingConversationDraft: boolean = false;
  private get deps(): ChatComposerPorts { return this.ports as ChatComposerPorts; }
  private get conversation(): Conversation | null { return this.deps.currentConversation(); }
  private get sending(): boolean { return this.deps.isSending(); }
  private get pendingQueue(): PendingUserMessage[] { return this.deps.currentQueue(); }
  private get completionNotice(): JevCompletionNotice | null { return this.deps.currentCompletionNotice(); }
  private set completionNotice(value: JevCompletionNotice | null) { this.deps.setCompletionNotice(value); }
  private set errorMsg(value: string) { this.deps.error(value); }
  start(ports: ChatComposerPorts): void { this.ports = ports; this.pageAlive = true; this.pageVisible = true; }
  show(): void { this.pageVisible = true; }
  hide(): void { this.pageVisible = false; this.inputFocused = false; this.sendPreflightSeq++; this.sendPrechecking = false; this.flushInputDraft(); }
  dispose(): void { this.hide(); this.pageAlive = false; this.invalidatePicker(true); }
  setInputFocused(focused: boolean): void { this.inputFocused = focused; }
  setReplyDraft(draft: ComposerReplyDraft | null): void {
    if (draft !== null) {
      this.editingNodeId = '';
      this.editingMessageId = '';
    }
    this.replyDraft = draft;
    if (draft !== null && this.ports?.requestInputFocus !== undefined) {
      this.ports.requestInputFocus();
    }
  }
  clearReplyDraft(): void { this.replyDraft = null; }
  setInputText(value: string): void {
    this.inputText = value;
    if (value.trim().length > 0 && this.ports?.clearSuggestions !== undefined) {
      this.ports.clearSuggestions();
    }
    this.onInputTextDraftChange();
  }
  appendSmartUiDraft(draft: string): void { this.setInputText(appendSmartUiDraft(this.inputText, draft)); }

  inputDraftKey(): string {
    const conv: Conversation | null = this.conversation;
    if (conv === null || (!this.existingConversationDraft && conv.messageNodes.length === 0)) {
      return 'chat_input_draft/__unsaved__';
    }
    return `chat_input_draft/${conv.id}`;
  }

  onInputTextDraftChange(): void {
    if (this.draftSaveTimer !== -1) clearTimeout(this.draftSaveTimer);
    this.draftSaveTimer = setTimeout((): void => {
      this.draftSaveTimer = -1;
      this.persistInputDraft();
    }, 600);
  }

  persistInputDraft(): void {
    if (this.conversation === null) return;
    this.deps.kvStore.put(this.inputDraftKey(), this.inputText).catch((): void => {});
    if (!this.existingConversationDraft && this.inputText.length === 0) {
      this.deps.kvStore.put('chat_input_draft/__unsaved__', '').catch((): void => {});
    }
  }

  flushInputDraft(): void {
    if (this.draftSaveTimer === -1) return;
    clearTimeout(this.draftSaveTimer);
    this.draftSaveTimer = -1;
    this.persistInputDraft();
  }

  restoreInputDraft(key: string): void {
    this.deps.kvStore.get(key)
      .then((raw: string | null): void => {
        if (!this.pageAlive || raw === null || raw.length === 0) return;
        // 页面已有更新的输入(如 initialText 直达发送)时不覆盖
        if (this.inputText.length > 0) return;
        this.setInputText(raw);
      })
      .catch((): void => {});
  }

  useExistingConversationDraft(): void { this.existingConversationDraft = true; }

  refreshQuickMessages(): void {
    const seq: number = ++this.quickMessagesSeq;
    this.deps.kvStore.get(QUICK_MESSAGES_KEY).then((raw: string | null): void => {
      if (!this.pageAlive || seq !== this.quickMessagesSeq) return;
      this.quickMessages = decodeQuickMessages(raw);
    }).catch((): void => {
      if (this.pageAlive && seq === this.quickMessagesSeq) this.quickMessages = [];
    });
  }

  refreshSearchSettings(): void {
    const seq: number = ++this.searchSettingsSeq;
    loadSearchPrefs(this.deps.kvStore).then((s: SearchSettings): void => {
      if (!this.pageAlive || seq !== this.searchSettingsSeq) return;
      this.searchSettings = s;
    }).catch((): void => {});
  }

  startEditMessage(row: MsgRow): void {
    if (this.conversation === null || this.sending) return;
    this.clearReplyDraft();
    this.editingNodeId = row.nodeId;
    this.editingMessageId = row.message.id;
    this.setInputText(toText(row.message));
  }

  cancelEdit(): void {
    this.editingNodeId = '';
    this.editingMessageId = '';
    this.setInputText('');
  }

  private safeFileNameFromUri(uri: string): string {
    const raw: string = uri.substring(uri.lastIndexOf('/') + 1).split('?')[0];
    if (raw.length === 0) return 'file';
    try {
      return decodeURIComponent(raw) || raw;
    } catch (_e) {
      return raw;
    }
  }

  private sandboxFilesDir(): string {
    if (this.deps.abilityContext !== undefined) {
      const ctx: common.UIAbilityContext = this.deps.abilityContext();
      if (typeof ctx.filesDir === 'string' && ctx.filesDir.length > 0) return ctx.filesDir;
    }
    return '';
  }

  private async importMediaFromUri(
    uri: string,
    kind: 'video' | 'audio',
    fileName: string,
    mime: string,
  ): Promise<PendingMedia> {
    const filesDir: string = this.sandboxFilesDir();
    if (filesDir.length === 0) {
      throw new Error('应用存储目录未就绪，请稍后重试');
    }
    const imported: ImportedSandboxMedia = importMediaUriToSandbox(
      uri, kind, fileName, mime, filesDir, MAX_LOCAL_MEDIA_BYTES,
    );
    const meta: ExtractedMediaMetadata = await extractMediaMetadata(imported.localPath, kind, filesDir);
    const out: PendingMedia = {
      kind,
      url: imported.url,
      fileName: imported.fileName,
      mime: imported.mime,
      fileSizeBytes: imported.fileSizeBytes,
    };
    if (meta.durationSeconds !== undefined) out.durationSeconds = meta.durationSeconds;
    if (meta.thumbnailPath !== undefined) out.thumbnailPath = meta.thumbnailPath;
    return out;
  }

  private pendingMediaToPart(media: PendingMedia): UIMessagePart {
    const metadata: JsonObject = {
      fileName: media.fileName,
      fileSizeBytes: media.fileSizeBytes,
    };
    if (media.durationSeconds !== undefined && media.durationSeconds > 0) {
      metadata['durationSeconds'] = media.durationSeconds;
    }
    if (media.kind === 'video' && media.thumbnailPath !== undefined && media.thumbnailPath.length > 0) {
      metadata['thumbnailPath'] = media.thumbnailPath;
    }
    if (media.kind === 'video') {
      const videoPart: UIMessagePartVideo = {
        type: 'video',
        url: media.url,
        mime: media.mime,
        metadata,
      };
      return videoPart;
    }
    const audioPart: UIMessagePartAudio = {
      type: 'audio',
      url: media.url,
      fileName: media.fileName,
      mime: media.mime,
      metadata,
    };
    return audioPart;
  }

  pickImages(): void {
    if (this.materializingImages) return;
    const token: number = ++this.pickerToken;
    const options: photoAccessHelper.PhotoSelectOptions = new photoAccessHelper.PhotoSelectOptions();
    options.MIMEType = photoAccessHelper.PhotoViewMIMETypes.IMAGE_VIDEO_TYPE;
    options.maxSelectNumber = 4;
    const photoPicker: photoAccessHelper.PhotoViewPicker = new photoAccessHelper.PhotoViewPicker();
    photoPicker.select(options).then(async (result: photoAccessHelper.PhotoSelectResult): Promise<void> => {
      if (token !== this.pickerToken) return;
      const uris: string[] = result.photoUris;
      if (uris.length === 0) return;
      this.materializingImages = true;
      try {
        const dataUrls: string[] = [];
        const addedMedia: PendingMedia[] = [];
        let failed: number = 0;
        let firstReason: string = '';
        for (const uri of uris) {
          if (token !== this.pickerToken) return;
          const fileName: string = this.safeFileNameFromUri(uri);
          const mime: string = mimeByName(fileName);
          try {
            if (mime.startsWith('video/')) {
              const imported: PendingMedia = await this.importMediaFromUri(uri, 'video', fileName, mime);
              if (token !== this.pickerToken) return;
              addedMedia.push(imported);
            } else {
              dataUrls.push(await compressImageAsDataUrl(uri));
            }
          } catch (e) {
            failed++;
            const reason: string = e instanceof Error ? e.message : String(e);
            if (firstReason.length === 0) firstReason = reason;
            hilog.warn(0x0001, 'ChatPage', `媒体读取失败(${fileName}): ${reason}`);
          }
        }
        if (token === this.pickerToken) {
          if (dataUrls.length > 0) {
            this.pendingImages = [...this.pendingImages, ...dataUrls];
          }
          if (addedMedia.length > 0) {
            this.pendingMedia = [...this.pendingMedia, ...addedMedia];
          }
          const okCount: number = dataUrls.length + addedMedia.length;
          if (failed > 0) {
            const detail: string = firstReason.length > 0 ? `（${firstReason}）` : '';
            this.errorMsg = okCount > 0
              ? `${failed} 个媒体读取失败${detail}，其余 ${okCount} 个已添加`
              : `媒体读取失败${detail}`;
          }
        }
      } catch (e) {
        if (token === this.pickerToken) {
          const err: Error = e as Error;
          hilog.warn(0x0001, 'ChatPage', `媒体读取失败: ${err.message}`);
          this.errorMsg = `媒体读取失败: ${err.message}`;
        }
      } finally {
        if (token === this.pickerToken) this.materializingImages = false;
      }
    }).catch((e: Error): void => {
      if (token === this.pickerToken) {
        hilog.info(0x0001, 'ChatPage', `媒体选择结束: ${e.message}`);
        this.materializingImages = false;
      }
    });
  }

  invalidatePicker(clearImages: boolean = false): void {
    this.pickerToken++;
    this.materializingImages = false;
    if (clearImages) {
      this.pendingImages = [];
      this.pendingMedia = [];
      this.pendingDocs = [];
    }
  }

  removePendingImage(index: number): void {
    const next: string[] = [...this.pendingImages];
    next.splice(index, 1);
    this.pendingImages = next;
  }

  removePendingMedia(index: number): void {
    const next: PendingMedia[] = [...this.pendingMedia];
    next.splice(index, 1);
    this.pendingMedia = next;
  }

  removePendingDoc(index: number): void {
    const next: PendingDoc[] = [...this.pendingDocs];
    next.splice(index, 1);
    this.pendingDocs = next;
  }

  async takePhoto(): Promise<void> {
    if (this.materializingImages) return;
    const token: number = ++this.pickerToken;
    try {
      const ctx: common.UIAbilityContext = this.deps.abilityContext();
      const profile: cameraPicker.PickerProfile = {
        cameraPosition: camera.CameraPosition.CAMERA_POSITION_BACK,
      };
      const result: cameraPicker.PickerResult = await cameraPicker.pick(
        ctx, [cameraPicker.PickerMediaType.PHOTO], profile);
      if (token !== this.pickerToken) return;
      if (result.resultCode === 0 && result.resultUri.length > 0) {
        this.materializingImages = true;
        const dataUrl: string = await compressImageAsDataUrl(result.resultUri);
        if (token === this.pickerToken) this.pendingImages = [...this.pendingImages, dataUrl];
      }
    } catch (error) {
      if (token === this.pickerToken) this.errorMsg = `拍照未完成：${error instanceof Error ? error.message : String(error)}`;
    } finally {
      if (token === this.pickerToken) this.materializingImages = false;
    }
  }

  async pickFiles(): Promise<void> {
    if (this.materializingImages) return;
    const token: number = ++this.pickerToken;
    let uris: string[];
    try {
      const ctx: common.UIAbilityContext | undefined =
        this.deps.abilityContext !== undefined ? this.deps.abilityContext() : undefined;
      const docPicker: picker.DocumentViewPicker = ctx !== undefined
        ? new picker.DocumentViewPicker(ctx)
        : new picker.DocumentViewPicker();
      const options: picker.DocumentSelectOptions =
        new picker.DocumentSelectOptions();
      options.maxSelectNumber = 3;
      uris = await docPicker.select(options);
    } catch (_e) {
      // 选择器取消，不影响当前附件和错误提示。
      return;
    }
    if (token !== this.pickerToken || uris.length === 0) return;
    this.materializingImages = true;
    const failures: string[] = [];
    try {
      for (const uri of uris) {
        if (token !== this.pickerToken) return;
        let fileName: string = 'file';
        try {
          fileName = this.safeFileNameFromUri(uri);
          const mime: string = mimeByName(fileName);
          if (mime.startsWith('image/')) {
            const dataUrl: string = await compressImageAsDataUrl(uri);
            if (token !== this.pickerToken) return;
            this.pendingImages = [...this.pendingImages, dataUrl];
            continue;
          }
          if (mime.startsWith('video/') || mime.startsWith('audio/')) {
            const kind: 'video' | 'audio' = mime.startsWith('video/') ? 'video' : 'audio';
            const imported: PendingMedia = await this.importMediaFromUri(uri, kind, fileName, mime);
            if (token !== this.pickerToken) return;
            this.pendingMedia = [...this.pendingMedia, imported];
            continue;
          }
          const bytes: Uint8Array = readUriBytes(uri);
          const b64: string = new util.Base64Helper().encodeToStringSync(bytes);
          this.pendingDocs = [...this.pendingDocs,
            { url: `data:${mime};base64,${b64}`, fileName: fileName, mime: mime } as PendingDoc];
        } catch (error) {
          const reason: string = error instanceof Error ? error.message : String(error);
          hilog.warn(0x0001, 'ChatPage', `文件读取失败(${fileName}): ${reason}`);
          failures.push(`${fileName}：${reason}`);
        }
      }
      if (token === this.pickerToken && failures.length > 0) {
        this.errorMsg = `文件读取失败：${failures.join('；')}`;
      }
    } finally {
      if (token === this.pickerToken) this.materializingImages = false;
    }
  }

  attachPastedText(text: string): void {
    const bytes: Uint8Array = util.TextEncoder.create('utf-8').encodeInto(text);
    const b64: string = new util.Base64Helper().encodeToStringSync(bytes);
    const fileName: string = `paste-${Date.now()}.txt`;
    this.pendingDocs = [...this.pendingDocs,
      { url: `data:text/plain;base64,${b64}`, fileName: fileName, mime: 'text/plain' } as PendingDoc];
    promptAction.showToast({ message: `已作为文件附件(${text.length} 字符)`, duration: 1800 });
  }

  async sendCrossDeviceFile(base64: string, fileName: string, mime: string): Promise<boolean> {
    if (this.conversation === null || this.sendPrechecking) return false;
    const owner: string = this.conversation.id;
    const mimeType: string = mime.trim() || 'application/octet-stream';
    const text: string = '请处理这个文件。';
    const url: string = `data:${mimeType};base64,${base64}`;
    const cloud: ChatCloudDialogueSession | null = this.deps.cloudDialogue?.() ?? null;
    if (cloud?.switchingMode) return false;
    if (cloud?.isActiveMode()) {
      return cloud.submitComposerText(text, null, [{ mimeType, filename: fileName, dataBase64: base64 }]);
    }
    const attachment: UIMessagePart = mimeType.startsWith('image/')
      ? { type: 'image', url, metadata: null }
      : (mimeType.startsWith('video/')
        ? { type: 'video', url, mime: mimeType, metadata: { fileName } }
        : (mimeType.startsWith('audio/')
          ? { type: 'audio', url, fileName, mime: mimeType, metadata: { fileName } }
          : { type: 'document', url, fileName, mime: mimeType, metadata: null }));
    const parts: UIMessagePart[] = [{ type: 'text', text, metadata: null }, attachment];
    this.sendPrechecking = true;
    const sequence: number = ++this.sendPreflightSeq;
    try {
      if (!await this.prepareComposerSend(parts, owner, sequence)) return false;
      if (this.deps.runService.isBusy(owner)) {
        await this.enqueuePendingParts(parts, true, 'FOLLOWUP');
        return true;
      }
      return this.sendParts(parts);
    } finally {
      this.finishComposerPreflight(sequence);
    }
  }

  modifyGeneratedImage(url: string): void {
    loadAttachDataUrl(url).then((dataUrl: string | null): void => {
      if (!this.pageAlive) return;
      if (dataUrl === null) {
        promptAction.showToast({ message: '读取图片失败,无法修改', duration: 1800 });
        return;
      }
      this.pendingImages = [...this.pendingImages, dataUrl];
      this.setInputText('修改这张图片：');
    }).catch((): void => {});
  }

  sendEdit(text: string, attachments: UIMessagePart[]): boolean {
    if (!this.pageAlive || this.conversation === null || this.sending) return false;
    const nodeId: string = this.editingNodeId;
    const messageId: string = this.editingMessageId;
    const command: ConversationEditCommand = { kind: 'edit', nodeId, messageId, text, attachments };
    if (this.deps.submit(command)) {
      this.editingNodeId = ''; this.editingMessageId = '';
      return true;
    }
    return false;
  }

  // 已移除排队消息 chips 展示；保留空方法兼容既有监听回调。
  syncPendingRows(): void {}

  restorePendingMessage(id: string): void {
    const owner: string = this.conversation?.id ?? '';
    if (owner.length === 0) return;
    if (this.pendingImages.length > 0 || this.pendingMedia.length > 0 || this.pendingDocs.length > 0) {
      this.errorMsg = '请先发送或移除输入框中的附件，再回填这条消息。';
      return;
    }
    this.deps.runService.takePending(owner, id, (pending: PendingUserMessage): boolean => {
      if (!this.pageAlive || !this.pageVisible || this.conversation?.id !== owner) return false;
      if (this.pendingImages.length > 0 || this.pendingMedia.length > 0 || this.pendingDocs.length > 0) {
        this.errorMsg = '请先发送或移除输入框中的附件，再回填这条消息。';
        return false;
      }
      const texts: string[] = [];
      for (const part of pending.parts) {
        if (part.type === 'text') texts.push(part.text);
        else if (part.type === 'image') this.pendingImages = [...this.pendingImages, part.url];
        else if (part.type === 'video' || part.type === 'audio') {
          const item: PendingMedia = {
            kind: part.type,
            url: part.url,
            fileName: mediaPartFileName(part),
            mime: part.mime,
            fileSizeBytes: mediaPartFileSizeBytes(part.url, part.metadata) ?? 0,
          };
          const dur: number | null = mediaPartDurationSeconds(part.metadata);
          if (dur !== null) item.durationSeconds = dur;
          const thumbVal = part.metadata?.['thumbnailPath'];
          if (typeof thumbVal === 'string' && thumbVal.length > 0) item.thumbnailPath = thumbVal;
          this.pendingMedia = [...this.pendingMedia, item];
        } else if (part.type === 'document') this.pendingDocs = [...this.pendingDocs,
          { url: part.url, fileName: part.fileName, mime: part.mime } as PendingDoc];
      }
      const existingDraft: string = this.inputText.trim();
      const restoredText: string = texts.join('\n');
      const nextText: string = existingDraft.length > 0
        ? [this.inputText, restoredText].filter((part: string): boolean => part.length > 0).join('\n')
        : restoredText;
      this.setInputText(nextText);
      return true;
    }).catch((error: Error): void => { if (this.pageAlive && this.conversation?.id === owner) this.errorMsg = error.message; });
  }

  cancelPendingById(id: string): Promise<void> {
    if (this.conversation === null) return Promise.resolve();
    return this.deps.runService.cancelPending(this.conversation.id, id);
  }

  drainPendingQueue(): void {
    if (this.conversation === null) return;
    const id: string = this.conversation.id;
    this.deps.runService.resumePending(id).catch((error: Error): void => {
      if (this.pageAlive && this.conversation?.id === id) this.errorMsg = error.message;
    });
  }

  enqueuePendingParts(
    parts: UIMessagePart[], answer: boolean, mode: PendingUserMessageMode = 'FOLLOWUP', replyTo?: MessageReplyTo): Promise<void> {
    if (this.conversation === null) return Promise.reject(new Error('会话不存在'));
    return this.deps.runService.enqueue(this.conversation.id, parts, answer, mode, replyTo);
  }

  async sendWithoutAnswer(): Promise<void> {
    if (this.materializingImages || this.sendPrechecking) return;
    const text: string = this.inputText.trim();
    if ((text.length === 0 && this.pendingImages.length === 0 && this.pendingMedia.length === 0
      && this.pendingDocs.length === 0) || this.conversation === null) return;
    const acceptedText: string = this.inputText;
    const acceptedImages: string[] = this.pendingImages.slice();
    const acceptedMedia: PendingMedia[] = this.pendingMedia.slice();
    const acceptedDocs: PendingDoc[] = this.pendingDocs.slice();
    const acceptedReplyDraft: ComposerReplyDraft | null = this.replyDraft;
    const owner: string = this.conversation.id;
    const editingNodeId: string = this.editingNodeId;
    const editingMessageId: string = this.editingMessageId;
    const localReplyTo: MessageReplyTo | undefined = editingNodeId.length === 0 && acceptedReplyDraft !== null
      ? buildLocalReplyToFromDraft(acceptedReplyDraft)
      : undefined;
    const continuation: SmartUiContinuationCapture | null = editingNodeId.length === 0
      ? this.deps.captureContinuation(text) : null;
    if (editingNodeId.length === 0 && isExplicitSmartUiContinuation(text) &&
      this.deps.continuationAvailable() && continuation === null) {
      this.errorMsg = '当前选择不完整或内容过长，请检查智能 UI 后再继续';
      return;
    }
    const sendText: string = appendSmartUiContinuation(text, continuation?.snapshot ?? null);
    const inputParts: UIMessagePart[] = [];
    if (sendText.length > 0) inputParts.push({ type: 'text', text: sendText, metadata: null });
    for (const url of acceptedImages) inputParts.push({ type: 'image', url, metadata: null });
    for (const media of acceptedMedia) inputParts.push(this.pendingMediaToPart(media));
    for (const doc of acceptedDocs) inputParts.push({ type: 'document', url: doc.url,
      fileName: doc.fileName, mime: doc.mime, metadata: null });
    const cloud: ChatCloudDialogueSession | null = this.deps.cloudDialogue !== undefined ? this.deps.cloudDialogue() : null;
    if (cloud?.switchingMode) return;
    const wasCloud: boolean = cloud?.isActiveMode() ?? false;
    const followupId: string = cloud?.followupTargetWorkItemId ?? '';
    this.ports?.clearSuggestions?.();
    this.sendPrechecking = true;
    const sequence: number = ++this.sendPreflightSeq;
    try {
      if (editingNodeId.length === 0 && wasCloud && cloud !== null) {
        await this.sendCloudText(
          cloud, sendText, owner, acceptedText, acceptedImages, acceptedMedia, acceptedDocs, acceptedReplyDraft);
        return;
      }
      if (!await this.prepareComposerSend(inputParts, owner, sequence) || this.editingNodeId !== editingNodeId ||
        this.editingMessageId !== editingMessageId || !this.deps.continuationCurrent(continuation)) return;
      if (!await this.prepareLocalEpisode(owner, sequence, cloud, wasCloud, followupId, editingNodeId) ||
        this.editingNodeId !== editingNodeId || this.editingMessageId !== editingMessageId || this.replyDraft !== acceptedReplyDraft ||
        !this.deps.continuationCurrent(continuation)) return;
      this.deps.dismissKeyboard();
      if (this.sending) await this.enqueuePendingParts(inputParts, true, 'STEER', localReplyTo);
      else if (this.deps.runService.isBusy(owner)) await this.enqueuePendingParts(inputParts, false, 'FOLLOWUP', localReplyTo);
      else await this.deps.runService.append(owner, inputParts, localReplyTo);
      if (this.pageAlive && this.conversation?.id === owner) {
        this.clearAcceptedComposer(acceptedText, acceptedImages, acceptedDocs, acceptedReplyDraft, acceptedMedia);
        if (editingNodeId.length > 0 && this.editingNodeId === editingNodeId && this.editingMessageId === editingMessageId) {
          this.editingNodeId = '';
          this.editingMessageId = '';
        }
      }
    } catch (error) {
      if (this.pageAlive && this.conversation?.id === owner) this.errorMsg = (error as Error).message;
    } finally {
      this.finishComposerPreflight(sequence);
    }
  }

  composerSendCurrent(owner: string, sequence: number): boolean {
    return this.pageAlive && this.pageVisible && this.conversation?.id === owner && sequence === this.sendPreflightSeq;
  }

  finishComposerPreflight(sequence: number): void {
    if (sequence === this.sendPreflightSeq) this.sendPrechecking = false;
  }

  private async prepareLocalEpisode(owner: string, sequence: number, cloud: ChatCloudDialogueSession | null,
    wasCloud: boolean, followupId: string, editingNodeId: string): Promise<boolean> {
    if (cloud?.switchingMode || (cloud?.isActiveMode() ?? false) !== wasCloud ||
      (cloud?.followupTargetWorkItemId ?? '') !== followupId) return false;
    const conversation: Conversation | null = this.conversation;
    if (editingNodeId.length === 0 && followupId.length === 0 && !this.sending &&
      conversation !== null && this.deps.sealIdleEpisode !== undefined) {
      await this.deps.sealIdleEpisode(conversation);
    }
    return this.composerSendCurrent(owner, sequence) && !cloud?.switchingMode &&
      (cloud?.isActiveMode() ?? false) === wasCloud && (cloud?.followupTargetWorkItemId ?? '') === followupId;
  }

  private parseDataUrlToAttachment(
    url: string,
    fallbackMime: string,
    filename?: string,
  ): CloudDialogueAttachmentInput | null {
    if (url.startsWith('data:')) {
      const comma: number = url.indexOf(',');
      if (comma < 0) return null;
      const header: string = url.substring(5, comma);
      if (!header.toLowerCase().endsWith(';base64')) return null;
      const semi: number = header.indexOf(';');
      const mimeType: string = (semi >= 0 ? header.substring(0, semi) : header).trim() || fallbackMime;
      const dataBase64: string = url.substring(comma + 1).trim();
      if (dataBase64.length === 0) return null;
      const decodedBytes: number = estimateBase64DecodedBytes(dataBase64);
      if (decodedBytes > AMBER_RELAY_MAX_BYTES) {
        throw new Error(`云端/Mac 模式单次附件上限为 8 MB（当前 ${formatMediaSizeMb(decodedBytes)} MB），请压缩或切换本机模型发送。`);
      }
      const item: CloudDialogueAttachmentInput = { mimeType, dataBase64 };
      if (filename !== undefined && filename.trim().length > 0) item.filename = filename.trim();
      return item;
    }
    if (url.startsWith('file://') || url.startsWith('/')) {
      const kind: 'video' | 'audio' = fallbackMime.toLowerCase().startsWith('video/') ? 'video' : 'audio';
      const preSize: number | null = checkLocalMediaReadable(url, kind);
      if (preSize !== null && preSize > AMBER_RELAY_MAX_BYTES) {
        throw new Error(`云端/Mac 模式单次附件上限为 8 MB（当前 ${formatMediaSizeMb(preSize)} MB），请压缩或切换本机模型发送。`);
      }
      const bytes: Uint8Array = readUriBytes(url, AMBER_RELAY_MAX_BYTES);
      if (bytes.byteLength === 0) return null;
      if (bytes.byteLength > AMBER_RELAY_MAX_BYTES) {
        throw new Error(`云端/Mac 模式单次附件上限为 8 MB（当前 ${formatMediaSizeMb(bytes.byteLength)} MB），请压缩或切换本机模型发送。`);
      }
      const b64: string = new util.Base64Helper().encodeToStringSync(bytes);
      const inferredName: string = filename !== undefined && filename.trim().length > 0
        ? filename.trim()
        : (url.substring(url.lastIndexOf('/') + 1) || 'attachment');
      const mimeType: string = fallbackMime.trim().length > 0 ? fallbackMime.trim() : mimeByName(inferredName);
      return { mimeType, filename: inferredName, dataBase64: b64 };
    }
    return null;
  }

  private async sendCloudText(cloud: ChatCloudDialogueSession, text: string, owner: string,
    acceptedText: string, acceptedImages: string[], acceptedMedia: PendingMedia[], acceptedDocs: PendingDoc[],
    acceptedReplyDraft: ComposerReplyDraft | null): Promise<void> {
    if (acceptedImages.length + acceptedMedia.length > MAX_MEDIA_ATTACHMENTS_PER_MESSAGE) {
      throw new Error(`一次最多发送 ${MAX_MEDIA_ATTACHMENTS_PER_MESSAGE} 个媒体附件`);
    }
    const attachments: CloudDialogueAttachmentInput[] = [];
    for (let i: number = 0; i < acceptedImages.length; i++) {
      const imgUrl: string = acceptedImages[i];
      const encoded: CloudDialogueAttachmentInput | null = this.parseDataUrlToAttachment(
        imgUrl,
        'image/jpeg',
        `image-${i + 1}.jpg`,
      );
      if (encoded === null) throw new Error('图片无法读取，请重新选择');
      attachments.push(encoded);
    }
    for (let i: number = 0; i < acceptedMedia.length; i++) {
      const media: PendingMedia = acceptedMedia[i];
      if (media.fileSizeBytes > AMBER_RELAY_MAX_BYTES) {
        throw new Error(`云端/Mac 模式单次附件上限为 8 MB（当前 ${formatMediaSizeMb(media.fileSizeBytes)} MB），请压缩或切换本机模型发送。`);
      }
      const encoded: CloudDialogueAttachmentInput | null = this.parseDataUrlToAttachment(
        media.url,
        media.mime || mimeByName(media.fileName),
        media.fileName,
      );
      if (encoded === null) {
        const label: string = media.kind === 'video' ? '视频' : '音频';
        throw new Error(`${label}「${media.fileName}」无法读取，请重新选择`);
      }
      attachments.push(encoded);
    }
    for (let i: number = 0; i < acceptedDocs.length; i++) {
      const doc: PendingDoc = acceptedDocs[i];
      const encoded: CloudDialogueAttachmentInput | null = this.parseDataUrlToAttachment(
        doc.url,
        doc.mime || mimeByName(doc.fileName),
        doc.fileName,
      );
      if (encoded === null) throw new Error(`文件「${doc.fileName}」无法读取，请重新选择`);
      attachments.push(encoded);
    }
    this.deps.dismissKeyboard();
    const sent: boolean = await cloud.submitComposerText(
      text,
      acceptedReplyDraft,
      attachments.length > 0 ? attachments : undefined,
    );
    if (sent && this.pageAlive && this.conversation?.id === owner) {
      this.clearAcceptedComposer(acceptedText, acceptedImages, acceptedDocs, acceptedReplyDraft, acceptedMedia);
    }
  }

  async prepareComposerSend(inputParts: UIMessagePart[], owner: string, sequence: number): Promise<boolean> {
    try {
      const choice: ChatProviderChoice | null = await this.deps.resolveChoice(this.conversation?.assistantId);
      if (!this.composerSendCurrent(owner, sequence)) return false;
      if (choice === null) {
        this.errorMsg = '请先选择模型';
        return false;
      }
      return await this.guardImagesForSend(inputParts, choice, owner, sequence);
    } catch (error) {
      if (this.composerSendCurrent(owner, sequence)) this.errorMsg = (error as Error).message;
      return false;
    }
  }

  gateModelConfigured(onConfigured: (choice: ChatProviderChoice) => void): void {
    this.deps.resolveChoice(this.conversation?.assistantId).then((choice: ChatProviderChoice | null): void => {
      if (choice === null) {
        this.errorMsg = '请先选择模型';
        return;
      }
      onConfigured(choice);
    }).catch((e: Error): void => {
      this.errorMsg = e.message;
    });
  }

  async reloadOcrSeed(): Promise<OcrSeed | null> {
    try {
      const seed: OcrSeed = await this.deps.loadOcrSeed();
      if (this.pageAlive) this.ocrSeed = seed;
      return seed;
    } catch (e) {
      return this.ocrSeed;
    }
  }

  async guardImagesForSend(
    inputParts: UIMessagePart[], choice: ChatProviderChoice, owner: string, sequence: number,
  ): Promise<boolean> {
    const seed: OcrSeed | null = await this.reloadOcrSeed();
    if (!this.composerSendCurrent(owner, sequence)) return false;
    const settings: ImageGuardSettings = {
      chatModel: choice.model,
      chatProvider: choice.provider,
      ocrModelId: seed !== null ? seed.ocrModelId : '',
      providers: seed !== null ? seed.providers : [],
      targetMode: 'local',
    };
    const encodeCheck = (url: string): void => { encodeImageDetailed(url); };
    const mediaReadCheck = (url: string, kind: 'video' | 'audio'): number | null =>
      checkLocalMediaReadable(url, kind);
    const probeHealth = (): Promise<VisionModelHealth> => {
      if (seed === null) return Promise.reject(new Error('视觉识别配置尚未加载'));
      return this.deps.probeOcrHealth(seed);
    };
    const issue = await firstImageBlockingIssueForSend(inputParts, settings, encodeCheck, probeHealth, mediaReadCheck);
    if (!this.composerSendCurrent(owner, sequence)) return false;
    if (issue !== null) {
      this.errorMsg = issue.message;
      return false;
    }
    return true;
  }

  inspectPendingImage(url: string): void {
    this.deps.resolveChoice(this.conversation?.assistantId).then(async (choice: ChatProviderChoice | null): Promise<void> => {
      const seed: OcrSeed | null = await this.reloadOcrSeed();
      const settings: ImageGuardSettings = {
        chatModel: choice !== null ? choice.model : null,
        chatProvider: choice !== null ? choice.provider : null,
        ocrModelId: seed !== null ? seed.ocrModelId : '',
        providers: seed !== null ? seed.providers : [],
      };
      const status = inspectImageAttachment(url, settings,
        (u: string): void => { encodeImageDetailed(u); });
      if (imageAttachmentBlocksSend(status)) {
        this.errorMsg = status.message;
      }
    }).catch((e: Error): void => { this.errorMsg = e.message; });
  }

  inspectPendingMedia(media: PendingMedia): void {
    this.deps.resolveChoice(this.conversation?.assistantId).then(async (choice: ChatProviderChoice | null): Promise<void> => {
      const seed: OcrSeed | null = await this.reloadOcrSeed();
      const cloud: ChatCloudDialogueSession | null = this.deps.cloudDialogue !== undefined ? this.deps.cloudDialogue() : null;
      const targetMode: 'local' | 'cloud' | 'mac' = cloud?.isActiveMode()
        ? (cloud.activeExecutionTarget() === 'mac' ? 'mac' : 'cloud')
        : 'local';
      const settings: ImageGuardSettings = {
        chatModel: choice !== null ? choice.model : null,
        chatProvider: choice !== null ? choice.provider : null,
        ocrModelId: seed !== null ? seed.ocrModelId : '',
        providers: seed !== null ? seed.providers : [],
        targetMode,
      };
      const issue = firstImageBlockingIssue(
        [this.pendingMediaToPart(media)],
        settings,
        (u: string): void => { encodeImageDetailed(u); },
        (u: string, kind: 'video' | 'audio'): number | null => checkLocalMediaReadable(u, kind),
      );
      if (issue !== null) {
        this.errorMsg = issue.message;
      }
    }).catch((e: Error): void => { this.errorMsg = e.message; });
  }

  dismissCompletionNotice(): void {
    if (this.conversation !== null && this.completionNotice !== null) {
      this.deps.runService.dismissCompletion(this.conversation.id, this.completionNotice.runId);
    }
    this.completionNotice = null;
  }

  requestCompletionVerification(): void {
    const notice: JevCompletionNotice | null = this.completionNotice;
    const conversation: Conversation | null = this.conversation;
    if (notice === null || conversation === null || this.sending || this.sendPrechecking || this.materializingImages) return;
    const snapshot: ConversationRunSnapshot | null = this.deps.runService.snapshot(conversation.id);
    const facts: JevCompletionFacts | null = jevUnverifiedChanges(currentMessages(conversation));
    if (snapshot?.completionNotice?.runId !== notice.runId || snapshot.sending || facts === null
      || facts.finalMessageId !== notice.finalMessageId || facts.finalContentFingerprint !== notice.finalContentFingerprint
      || facts.sourceFingerprint !== notice.sourceFingerprint) {
      this.dismissCompletionNotice();
      return;
    }
    const action: JevVerificationComposerAction = jevVerificationComposerAction(this.inputText,
      this.pendingImages.length > 0 || this.pendingMedia.length > 0 || this.pendingDocs.length > 0,
      this.editingNodeId.length > 0);
    this.setInputText(action.text);
    this.dismissCompletionNotice();
    if (action.send) this.send();
  }

  async send(): Promise<void> {
    if (this.materializingImages || this.sendPrechecking) return;
    const text: string = this.inputText.trim();
    if ((text.length === 0 && this.pendingImages.length === 0 && this.pendingMedia.length === 0
      && this.pendingDocs.length === 0) || this.conversation === null) return;
    const acceptedText: string = this.inputText;
    const acceptedImages: string[] = this.pendingImages.slice();
    const acceptedMedia: PendingMedia[] = this.pendingMedia.slice();
    const acceptedDocs: PendingDoc[] = this.pendingDocs.slice();
    const acceptedReplyDraft: ComposerReplyDraft | null = this.replyDraft;
    const owner: string = this.conversation.id;
    const editingNodeId: string = this.editingNodeId;
    const editingMessageId: string = this.editingMessageId;
    const localReplyTo: MessageReplyTo | undefined = editingNodeId.length === 0 && acceptedReplyDraft !== null
      ? buildLocalReplyToFromDraft(acceptedReplyDraft)
      : undefined;
    const continuation: SmartUiContinuationCapture | null = editingNodeId.length === 0
      ? this.deps.captureContinuation(text) : null;
    if (editingNodeId.length === 0 && isExplicitSmartUiContinuation(text) &&
      this.deps.continuationAvailable() && continuation === null) {
      this.errorMsg = '当前选择不完整或内容过长，请检查智能 UI 后再继续';
      return;
    }
    const sendText: string = appendSmartUiContinuation(text, continuation?.snapshot ?? null);
    const inputParts: UIMessagePart[] = [];
    if (sendText.length > 0) inputParts.push({ type: 'text', text: sendText, metadata: null });
    for (const url of acceptedImages) inputParts.push({ type: 'image', url, metadata: null });
    for (const media of acceptedMedia) inputParts.push(this.pendingMediaToPart(media));
    for (const doc of acceptedDocs) inputParts.push({ type: 'document', url: doc.url,
      fileName: doc.fileName, mime: doc.mime, metadata: null });
    const cloud: ChatCloudDialogueSession | null = this.deps.cloudDialogue !== undefined ? this.deps.cloudDialogue() : null;
    if (cloud?.switchingMode) return;
    const wasCloud: boolean = cloud?.isActiveMode() ?? false;
    const followupId: string = cloud?.followupTargetWorkItemId ?? '';
    this.ports?.clearSuggestions?.();
    this.sendPrechecking = true;
    const sequence: number = ++this.sendPreflightSeq;
    let clearedComposer: boolean = false;
    const clearComposerOnce = (): void => {
      if (clearedComposer) return;
      clearedComposer = true;
      if (this.pageAlive && this.conversation?.id === owner) {
        this.clearAcceptedComposer(acceptedText, acceptedImages, acceptedDocs, acceptedReplyDraft, acceptedMedia);
      }
    };
    try {
      if (editingNodeId.length === 0 && wasCloud && cloud !== null) {
        await this.sendCloudText(
          cloud, sendText, owner, acceptedText, acceptedImages, acceptedMedia, acceptedDocs, acceptedReplyDraft);
        return;
      }
      let checkedParts: UIMessagePart[] = inputParts;
      if (editingNodeId.length > 0) {
        const original = currentMessages(this.conversation).find((m: UIMessage): boolean => m.id === editingMessageId);
        if (original === undefined) {
          this.errorMsg = '待编辑消息已不存在';
          return;
        }
        checkedParts = original.parts.filter((part: UIMessagePart): boolean => part.type !== 'text').concat(inputParts);
      }
      if (!await this.prepareComposerSend(checkedParts, owner, sequence) || this.editingNodeId !== editingNodeId ||
        this.editingMessageId !== editingMessageId || !this.deps.continuationCurrent(continuation)) return;
      if (!await this.prepareLocalEpisode(owner, sequence, cloud, wasCloud, followupId, editingNodeId) ||
        this.editingNodeId !== editingNodeId || this.editingMessageId !== editingMessageId || this.replyDraft !== acceptedReplyDraft ||
        !this.deps.continuationCurrent(continuation)) return;
      this.deps.dismissKeyboard();
      if (this.sending && editingNodeId.length === 0) {
        const hasAttachments: boolean = acceptedImages.length > 0 || acceptedMedia.length > 0 || acceptedDocs.length > 0;
        const snap: ConversationRunSnapshot | null = this.deps.runService.snapshot(owner);
        const summary: ActiveTaskStatusSummary = this.deps.runService.activeRunStatusSummary?.(owner) ?? {
          taskId: snap?.runId ?? '',
          title: this.conversation?.title?.trim() || '当前任务',
          phase: snap?.phase === 'executing_tools' ? 'executing_tools'
            : (snap?.phase === 'awaiting_approval' ? 'awaiting_approval' : 'thinking'),
          stageText: snap?.liveActivity?.title || snap?.liveActivity?.toolName
            || (snap?.phase === 'executing_tools' ? '正在执行工具' : '正在思考分析'),
          activeToolName: snap?.liveActivity?.toolName ?? '',
          elapsedSeconds: 0,
          activeTaskCount: 1,
        };
        const execClassify = this.deps.runService.getExecution?.().classifyLiveInterjection;
        const classifier: FastInterjectionClassifier | null = execClassify !== undefined
          ? {
            classify: (prompt: string, timeoutMs: number): Promise<string> =>
              execClassify(owner, prompt, timeoutMs),
          }
          : null;
        const activeRunId: string = snap?.runId ?? '';
        const decision: LiveInterjectionDecision = await resolveLiveInterjection({
          rawText: sendText,
          hasAttachments,
          hasExplicitTarget: false,
          summary,
          classifier,
        });
        if (!this.composerSendCurrent(owner, sequence)) return;
        const current: ConversationRunSnapshot | null = this.deps.runService.snapshot(owner);
        if (activeRunId.length === 0 || !current?.sending || current.runId !== activeRunId) {
          this.errorMsg = '刚才的任务已结束或切换，请确认后重新发送。';
          return;
        }
        if (decision.route === 'stop' || decision.route === 'status') {
          if (decision.route === 'stop') this.deps.runService.cancel(owner, activeRunId);
          const replyText: string = decision.route === 'stop' ? decision.replyText || '已停止当前任务。' : decision.replyText;
          await this.deps.runService.appendRunInterjection(owner, activeRunId, [
            toMessageNode(makeUIMessage('user', inputParts, { replyTo: localReplyTo })),
            toMessageNode(makeUIMessage(
              'assistant',
              withInterjectionMetadata([{ type: 'text', text: replyText, metadata: null }], decision.route),
              { finishedAt: nowIso() },
            )),
          ]);
        } else if (decision.route === 'independent' && cloud !== null && cloud.isLocalAsyncReady()) {
          if (!await cloud.submitLocalComposer(owner, inputParts, sendText, clearComposerOnce, localReplyTo)) return;
        } else if (decision.route === 'independent') {
          await this.enqueuePendingParts(inputParts, true, 'FOLLOWUP', localReplyTo);
        } else {
          await this.deps.runService.submitLiveSteer(owner, inputParts, localReplyTo, activeRunId);
        }
        clearComposerOnce();
        return;
      }
      if (editingNodeId.length === 0 && cloud !== null && cloud.isLocalAsyncReady()) {
        const sent: boolean = await cloud.submitLocalComposer(owner, inputParts, sendText, clearComposerOnce, localReplyTo);
        if (sent) clearComposerOnce();
        return;
      }
      if (this.sending) await this.enqueuePendingParts(inputParts, true, 'FOLLOWUP', localReplyTo);
      else if (editingNodeId.length > 0) {
        if (!this.sendEdit(text, inputParts.filter((part: UIMessagePart): boolean => part.type !== 'text'))) return;
      } else if (!this.sendParts(inputParts, '', localReplyTo)) return;
      clearComposerOnce();
    } catch (error) {
      if (this.pageAlive && this.conversation?.id === owner) this.errorMsg = (error as Error).message;
    } finally {
      this.finishComposerPreflight(sequence);
    }
  }

  clearAcceptedComposer(
    text: string,
    images: string[],
    docs: PendingDoc[],
    replyDraft: ComposerReplyDraft | null = null,
    mediaItems: PendingMedia[] = [],
  ): void {
    if (this.inputText === text) this.setInputText('');
    if (replyDraft !== null && this.replyDraft === replyDraft) {
      this.replyDraft = null;
    }
    const remainingImages: string[] = this.pendingImages.slice();
    for (const url of images) {
      const index: number = remainingImages.indexOf(url);
      if (index >= 0) remainingImages.splice(index, 1);
    }
    this.pendingImages = remainingImages;
    if (mediaItems.length > 0) {
      const remainingMedia: PendingMedia[] = this.pendingMedia.slice();
      for (const item of mediaItems) {
        const index: number = remainingMedia.findIndex((candidate: PendingMedia): boolean =>
          candidate.url === item.url && candidate.fileName === item.fileName);
        if (index >= 0) remainingMedia.splice(index, 1);
      }
      this.pendingMedia = remainingMedia;
    }
    const remainingDocs: PendingDoc[] = this.pendingDocs.slice();
    for (const doc of docs) {
      const index: number = remainingDocs.findIndex((candidate: PendingDoc): boolean =>
        candidate.url === doc.url && candidate.fileName === doc.fileName);
      if (index >= 0) remainingDocs.splice(index, 1);
    }
    this.pendingDocs = remainingDocs;
  }

  sendParts(
    inputParts: UIMessagePart[], dispatchMessageId: string = '', replyTo?: MessageReplyTo,
  ): boolean {
    const command: ConversationSendCommand = {
      kind: 'send',
      parts: inputParts,
      dispatchMessageId: dispatchMessageId,
      replyTo: replyTo,
    };
    if (!this.deps.submit(command)) return false;
    if (this.deps.autoScrollEnabled()) this.deps.jumpToBottom();
    return true;
  }

  refreshMentionRoles(): void {
    this.deps.loadMentionRoles().then((roles: MentionRoleItem[]): void => { if (this.pageAlive) this.mentionRoles = roles; }).catch((): void => {});
  }
  clearPending(): void {
    if (this.conversation === null) return;
    this.deps.runService.clearPending(this.conversation.id).catch((error: Error): void => { this.errorMsg = error.message; });
  }

  fillSuggestion(text: string): void {
    this.setInputText(text);
    if (this.ports?.clearSuggestions !== undefined) {
      this.ports.clearSuggestions();
    }
    if (this.ports?.requestInputFocus !== undefined) {
      this.ports.requestInputFocus();
    }
  }

  sendSuggestion(text: string): void {
    this.fillSuggestion(text);
  }

}

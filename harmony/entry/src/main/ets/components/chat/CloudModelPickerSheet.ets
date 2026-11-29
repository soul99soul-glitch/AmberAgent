// CloudModelPickerSheet — 云端目标下聚焦底栏模型胶囊的底部切换面板
// 复用既有 /v2/configuration (JWE 单向加密导入) 协议，严禁修改本机聊天模型。

import { inputMethod } from '@kit.IMEKit';
import type {
  CloudConfigViewDto,
  CloudConfigViewModelDto,
  CloudConfigCredentialsPatch,
  ProviderSetting,
  ProviderSettingOpenAIVariant,
  ProviderSettingClaude,
} from '@amber/chat-domain';
import {
  loadProviders,
  newId,
  normalizedCloudModelBaseUrl,
  mapLocalProviderTypeToCloudKind,
} from '@amber/chat-domain';
import {
  ACCENT, BG, BODY, ERROR, ERROR_BG, INK, INK2, INK3, LINE, META, SURFACE, SURFACE2,
  accentEdge, accentSoftBg,
} from '../../design/tokens.ets';
import { FONT_MONO, FONT_SANS } from '../../design/fonts.ets';
import { getChatKvStore } from '../../di/AppContainer.ets';
import {
  applyCloudConfigurationWithJwe,
  resetCloudImportKeyTrust,
  MacGatewayError,
  describeMacGatewayError,
  type MacGatewayConnection,
} from '../../platform_impl/MacGatewayClient.ets';
import { createHarmonyCloudConfigCryptoPort } from '../../platform_impl/MacGatewayTrustAuth.ets';
import { ChatCloudDialogueSession } from '../../platform_impl/chat/ChatCloudDialogueSession.ets';
import { Icon } from '../ui/Icon.ets';

interface CloudImportCandidate {
  id: string;
  providerLabel: string;
  modelLabel: string;
  providerKind: 'openai' | 'claude';
  modelId: string;
  baseUrl: string;
  apiKey: string;
}

@Component
struct CloudModelPickerContent {
  @ObjectLink session: ChatCloudDialogueSession;
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @State private candidates: CloudImportCandidate[] = [];
  @State private modelDraft: string = '';
  @State private applying: boolean = false;
  @State private notice: string = '';
  @State private noticeIsError: boolean = false;
  @State private importKeyChanged: boolean = false;
  private alive: boolean = false;
  onClose: () => void = (): void => {};
  onOpenGatewaySettings: () => void = (): void => {};

  aboutToAppear(): void {
    this.alive = true;
    try {
      inputMethod.getController().stopInputSession().catch((_e: Error): void => {});
    } catch (_e) {}
    this.session.refreshCloudConfiguration(false).catch((): void => {});
    this.loadCandidates();
  }

  aboutToDisappear(): void {
    this.alive = false;
  }

  private async loadCandidates(): Promise<void> {
    try {
      const list: ProviderSetting[] = (await loadProviders(getChatKvStore())) ?? [];
      const opts: CloudImportCandidate[] = [];
      for (const p of list) {
        if (!p.enabled) continue;
        const kind = mapLocalProviderTypeToCloudKind(p.type);
        if (kind === null) continue;
        let apiKey: string = '';
        let baseUrl: string = '';
        if (p.type === 'openai') {
          const oa: ProviderSettingOpenAIVariant = p as ProviderSettingOpenAIVariant;
          if (oa.authMode !== 'api_key') continue;
          apiKey = oa.apiKey.trim();
          baseUrl = oa.baseUrl;
        } else if (p.type === 'claude') {
          const cl: ProviderSettingClaude = p as ProviderSettingClaude;
          apiKey = cl.apiKey.trim();
          baseUrl = cl.baseUrl;
        }
        const normalizedUrl: string | null = normalizedCloudModelBaseUrl(baseUrl);
        if (apiKey.length === 0 || normalizedUrl === null) continue;
        for (const m of p.models) {
          if (m.type !== 'chat' || m.modelId.trim().length === 0) continue;
          opts.push({
            id: `${p.id}:${m.modelId}`,
            providerLabel: p.name.trim().length > 0 ? p.name.trim() : kind.toUpperCase(),
            modelLabel: m.displayName.trim().length > 0 ? m.displayName.trim() : m.modelId,
            providerKind: kind,
            modelId: m.modelId,
            baseUrl: normalizedUrl,
            apiKey,
          });
        }
      }
      if (this.alive) this.candidates = opts.slice(0, 20);
    } catch (_e) {
      if (this.alive) this.candidates = [];
    }
  }

  private isSelectedCandidate(opt: CloudImportCandidate): boolean {
    const cur: CloudConfigViewModelDto | undefined = this.session.cloudConfig?.model;
    if (cur === undefined) return false;
    return cur.provider === opt.providerKind
      && cur.modelId === opt.modelId
      && cur.baseUrl === opt.baseUrl;
  }

  private async applyCloudModel(
    model: CloudConfigViewModelDto,
    credentials: CloudConfigCredentialsPatch | undefined,
    successLabel: string,
  ): Promise<void> {
    const conn: MacGatewayConnection | null = this.session.currentConnection();
    if (conn === null || this.applying) return;
    let cfg: CloudConfigViewDto | null = this.session.cloudConfig;
    if (cfg === null) {
      await this.session.refreshCloudConfiguration(true);
      cfg = this.session.cloudConfig;
      if (cfg === null) {
        if (this.alive) {
          this.notice = '无法读取云端配置版本，请稍后重试';
          this.noticeIsError = true;
        }
        return;
      }
    }
    this.applying = true;
    this.notice = '';
    this.noticeIsError = false;
    this.importKeyChanged = false;
    try {
      await applyCloudConfigurationWithJwe(
        getChatKvStore(),
        conn,
        newId(),
        cfg.revision,
        { model },
        credentials,
        createHarmonyCloudConfigCryptoPort(),
      );
      if (!this.alive) return;
      this.modelDraft = '';
      await this.session.refreshCloudConfiguration(true);
      if (!this.alive) return;
      this.notice = `${successLabel}，新任务生效`;
      this.noticeIsError = false;
    } catch (e) {
      if (!this.alive) return;
      const err: Error = e as Error;
      if (err instanceof MacGatewayError && err.errorCode === 'import_key_changed') {
        this.importKeyChanged = true;
      }
      if (err instanceof MacGatewayError && err.statusCode === 409) {
        await this.session.refreshCloudConfiguration(true);
      }
      this.notice = describeMacGatewayError(err);
      this.noticeIsError = true;
    } finally {
      if (this.alive) this.applying = false;
    }
  }

  private switchCurrentProviderModelId(): void {
    const cur: CloudConfigViewModelDto | undefined = this.session.cloudConfig?.model;
    const nextId: string = this.modelDraft.trim();
    if (cur === undefined || nextId.length === 0 || nextId === cur.modelId) return;
    this.applyCloudModel(
      { provider: cur.provider, baseUrl: cur.baseUrl, modelId: nextId },
      undefined,
      `已切换云端模型为 ${nextId}`,
    );
  }

  private selectCandidate(opt: CloudImportCandidate): void {
    this.applyCloudModel(
      { provider: opt.providerKind, modelId: opt.modelId, baseUrl: opt.baseUrl },
      { modelApiKey: { action: 'replace', value: opt.apiKey } },
      `已切换云端模型为 ${opt.modelLabel}`,
    );
  }

  private async resetImportTrust(): Promise<void> {
    const conn: MacGatewayConnection | null = this.session.currentConnection();
    if (conn === null) return;
    await resetCloudImportKeyTrust(getChatKvStore(), conn.gatewayId);
    if (!this.alive) return;
    this.importKeyChanged = false;
    this.notice = '已重置导入公钥信任，请重新点选模型';
    this.noticeIsError = false;
  }

  private currentSummaryText(): string {
    if (this.session.uiTick < 0) return '';
    if (this.session.cloudConfigUnsupported) return '当前网关版本暂未开放 /v2/configuration';
    if (this.session.cloudConfigLoading && this.session.cloudConfig === null) return '正在读取云端配置…';
    const cfg: CloudConfigViewDto | null = this.session.cloudConfig;
    if (cfg === null) return this.session.cloudConfigError.length > 0 ? this.session.cloudConfigError : '未读取到云端模型配置';
    const modelId: string = cfg.model.modelId.trim();
    if (modelId.length === 0) return '未配置云端模型';
    return `${cfg.model.provider} · ${modelId}`;
  }

  build(): void {
    Column() {
      Row() {
        Column({ space: 2 }) {
          Text('云端模型')
            .fontSize(17)
            .fontWeight(600)
            .fontColor(INK)
          Text('仅切换云端执行模型，不影响本机聊天模型')
            .fontSize(11.5)
            .fontFamily(FONT_SANS)
            .fontColor(INK3)
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        Row() {
          Icon({ name: 'close', iconSize: 13, color: INK2 })
        }
        .width(34)
        .height(34)
        .borderRadius(17)
        .backgroundColor(SURFACE)
        .border({ width: 0.75, color: LINE })
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .accessibilityText('关闭云端模型选择')
        .onClick((): void => { this.onClose(); })
      }
      .width('100%')
      .padding({ left: 20, right: 16, top: 8, bottom: 12 })
      .alignItems(VerticalAlign.Center)

      Divider().color(LINE).strokeWidth(0.5)

      Scroll() {
        Column({ space: 12 }) {
          // 当前云端模型摘要卡 + 刷新
          Row({ space: 10 }) {
            Column({ space: 4 }) {
              Text('当前云端配置')
                .fontSize(META)
                .fontFamily(FONT_SANS)
                .fontColor(INK3)
              Text(this.currentSummaryText())
                .fontSize(BODY)
                .fontFamily(FONT_MONO)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK)
                .maxLines(2)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
            }
            .alignItems(HorizontalAlign.Start)
            .layoutWeight(1)

            Text(this.session.cloudConfigLoading ? '刷新中…' : '刷新')
              .fontSize(12)
              .fontFamily(FONT_SANS)
              .fontWeight(FontWeight.Medium)
              .fontColor(this.accentColorStore)
              .padding({ left: 10, right: 10, top: 6, bottom: 6 })
              .borderRadius(999)
              .backgroundColor(accentSoftBg(this.accentColorStore))
              .border({ width: 0.75, color: accentEdge(this.accentColorStore) })
              .enabled(!this.session.cloudConfigLoading && !this.applying)
              .onClick((): void => {
                this.session.refreshCloudConfiguration(true).catch((): void => {});
              })
          }
          .width('100%')
          .padding({ left: 14, right: 14, top: 12, bottom: 12 })
          .backgroundColor(SURFACE)
          .borderRadius(14)
          .border({ width: 0.75, color: LINE })

          if (this.notice.length > 0) {
            Text(this.notice)
              .fontSize(12)
              .fontFamily(FONT_SANS)
              .fontColor(this.noticeIsError ? ERROR : this.accentColorStore)
              .width('100%')
              .padding({ left: 12, right: 12, top: 8, bottom: 8 })
              .backgroundColor(this.noticeIsError ? ERROR_BG : accentSoftBg(this.accentColorStore))
              .borderRadius(10)
          }

          if (this.importKeyChanged) {
            Row() {
              Text('云端导入公钥已变化，点击重新信任后重试')
                .fontSize(12)
                .fontFamily(FONT_SANS)
                .fontColor(ERROR)
                .layoutWeight(1)
              Text('重新信任')
                .fontSize(12)
                .fontWeight(FontWeight.Medium)
                .fontColor(ERROR)
                .padding({ left: 10, right: 10, top: 5, bottom: 5 })
                .borderRadius(999)
                .border({ width: 0.75, color: ERROR })
                .onClick((): void => { this.resetImportTrust(); })
            }
            .width('100%')
            .padding({ left: 12, right: 12, top: 8, bottom: 8 })
            .backgroundColor(ERROR_BG)
            .borderRadius(10)
            .alignItems(VerticalAlign.Center)
          }

          // 当前服务商内直接修改模型 ID
          if (this.session.cloudConfig !== null &&
            (this.session.cloudConfig.model.provider === 'openai' || this.session.cloudConfig.model.provider === 'claude')) {
            Row({ space: 8 }) {
              TextInput({ text: this.modelDraft, placeholder: '输入新云端模型 ID' })
                .layoutWeight(1)
                .height(38)
                .fontSize(13)
                .fontFamily(FONT_MONO)
                .backgroundColor(SURFACE)
                .borderRadius(10)
                .border({ width: 0.75, color: LINE })
                .onChange((value: string): void => { this.modelDraft = value; })
              Text(this.applying ? '应用中…' : '切换')
                .fontSize(12.5)
                .fontFamily(FONT_SANS)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK)
                .height(38)
                .padding({ left: 14, right: 14 })
                .textAlign(TextAlign.Center)
                .backgroundColor(SURFACE2)
                .borderRadius(10)
                .border({ width: 0.75, color: LINE })
                .opacity(!this.applying && this.modelDraft.trim().length > 0 &&
                  this.modelDraft.trim() !== this.session.cloudConfig?.model.modelId ? 1 : 0.45)
                .enabled(!this.applying && this.modelDraft.trim().length > 0 &&
                  this.modelDraft.trim() !== this.session.cloudConfig?.model.modelId)
                .onClick((): void => { this.switchCurrentProviderModelId(); })
            }
            .width('100%')
            .alignItems(VerticalAlign.Center)
          }

          // 从本机已启用的 OpenAI/Claude 服务商一键切换并 JWE 导入到云端
          if (!this.session.cloudConfigUnsupported) {
            Column({ space: 6 }) {
              Text('一键切换云端 Provider / 模型（JWE 加密同步）')
                .fontSize(META)
                .fontFamily(FONT_SANS)
                .fontColor(INK3)
                .width('100%')

              if (this.candidates.length === 0) {
                Text('暂无可同步的本机 OpenAI / Claude API Key 模型，可在下方前往 Mac Gateway 设置。')
                  .fontSize(12)
                  .fontFamily(FONT_SANS)
                  .fontColor(INK3)
                  .width('100%')
                  .padding({ left: 12, right: 12, top: 10, bottom: 10 })
                  .backgroundColor(SURFACE)
                  .borderRadius(12)
                  .border({ width: 0.75, color: LINE })
              } else {
                Column() {
                  ForEach(this.candidates, (opt: CloudImportCandidate, idx: number): void => {
                    Row({ space: 8 }) {
                      Column({ space: 2 }) {
                        Text(opt.modelLabel)
                          .fontSize(13.5)
                          .fontFamily(FONT_MONO)
                          .fontWeight(this.isSelectedCandidate(opt) ? FontWeight.Bold : FontWeight.Medium)
                          .fontColor(this.isSelectedCandidate(opt) ? this.accentColorStore : INK)
                          .maxLines(1)
                          .textOverflow({ overflow: TextOverflow.Ellipsis })
                        Text(`${opt.providerLabel} · ${opt.modelId}`)
                          .fontSize(11)
                          .fontFamily(FONT_SANS)
                          .fontColor(INK3)
                          .maxLines(1)
                          .textOverflow({ overflow: TextOverflow.Ellipsis })
                      }
                      .alignItems(HorizontalAlign.Start)
                      .layoutWeight(1)

                      if (this.isSelectedCandidate(opt)) {
                        Text('当前')
                          .fontSize(11)
                          .fontWeight(FontWeight.Medium)
                          .fontColor(this.accentColorStore)
                      }
                    }
                    .width('100%')
                    .padding({ left: 14, right: 14, top: 11, bottom: 11 })
                    .alignItems(VerticalAlign.Center)
                    .enabled(!this.applying)
                    .opacity(this.applying ? 0.55 : 1)
                    .onClick((): void => { this.selectCandidate(opt); })

                    if (idx < this.candidates.length - 1) {
                      Divider().color(LINE).strokeWidth(0.5).margin({ left: 14 })
                    }
                  }, (opt: CloudImportCandidate): string =>
                    `${opt.id}-${this.isSelectedCandidate(opt) ? '1' : '0'}-${this.applying ? '1' : '0'}`)
                }
                .width('100%')
                .backgroundColor(SURFACE)
                .borderRadius(14)
                .border({ width: 0.75, color: LINE })
              }
            }
            .width('100%')
          }

          Row() {
            Text('打开 Mac Gateway 完整设置…')
              .fontSize(12.5)
              .fontFamily(FONT_SANS)
              .fontWeight(FontWeight.Medium)
              .fontColor(INK2)
          }
          .width('100%')
          .height(42)
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .backgroundColor(SURFACE)
          .borderRadius(12)
          .border({ width: 0.75, color: LINE })
          .onClick((): void => {
            this.onClose();
            this.onOpenGatewaySettings();
          })
        }
        .width('100%')
        .padding({ left: 20, right: 20, top: 12, bottom: 24 })
      }
      .width('100%')
      .layoutWeight(1)
      .scrollBar(BarState.Off)
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
    .height('100%')
    .backgroundColor(BG)
  }
}

@Component
export struct CloudModelPickerOverlay {
  @ObjectLink session: ChatCloudDialogueSession;
  onOpenGatewaySettings: () => void = (): void => {};

  @Builder
  SheetBody(): void {
    CloudModelPickerContent({
      session: this.session,
      onClose: (): void => { this.session.closeCloudModelMenu(); },
      onOpenGatewaySettings: (): void => { this.onOpenGatewaySettings(); },
    })
  }

  build(): void {
    Column() {}
      .width(0)
      .height(0)
      .hitTestBehavior(HitTestMode.None)
      .bindSheet($$this.session.cloudModelMenuOpen, this.SheetBody(), {
        detents: [SheetSize.MEDIUM, SheetSize.LARGE],
        showClose: false,
        dragBar: true,
        backgroundColor: BG,
        onDisappear: (): void => {
          this.session.closeCloudModelMenu();
        },
      })
  }
}

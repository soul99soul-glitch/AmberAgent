// GenUiNativeSurface — ArkUI V1 native renderer for Amber GenUI 2.0 (16 primitives + read-only computed formulas)
// Pure V1 decorators (@Component/@Prop/@State/@StorageProp), API 12 compatible.

import { util } from '@kit.ArkTS';
import type {
  GenUiEvaluationResult,
  GenUiEventReceipt,
  GenUiSubmissionPayload,
  GenUiSurfaceSnapshot,
  JsonObject,
  JsonValue,
} from '@amber/chat-domain';
import {
  GENUI_FORMULA_ERROR_DISPLAY_TEXT,
  buildGenUiEventSubmission,
  collectVisibleGenUiBindings,
  evaluateGenUiFormulas,
} from '@amber/chat-domain';
import {
  ACCENT,
  ACCENT_INK,
  BODY,
  BODY2,
  ERROR,
  INK,
  INK2,
  INK3,
  LABEL,
  LINE,
  META,
  SURFACE,
  SURFACE2,
  accentSoftBg,
} from '../design/tokens.ets';
import { FONT_SANS } from '../design/fonts.ets';

interface GenUiOptionItem {
  id: string;
  label: string;
  detail: string;
}

interface GenUiTabItem {
  id: string;
  label: string;
  child: string;
}

interface GenUiChartPoint {
  label: string;
  value: number;
}

interface GenUiCompareTableData {
  columns: string[];
  rows: JsonObject[];
}

interface GenUiTimelineItem {
  title: string;
  startAt: string;
  endAt: string;
  allDay: boolean;
  source: string;
}

interface GenUiDisplayValue {
  text: string;
  isError: boolean;
}

const asObj = (v: JsonValue | undefined): JsonObject | null =>
  v !== null && v !== undefined && typeof v === 'object' && !Array.isArray(v) ? v as JsonObject : null;

const strOf = (v: JsonValue | undefined, fallback: string = ''): string =>
  typeof v === 'string' ? v : fallback;

const numOf = (v: JsonValue | undefined, fallback: number): number =>
  typeof v === 'number' && Number.isFinite(v) ? v : fallback;

const boolOf = (v: JsonValue | undefined, fallback: boolean = false): boolean =>
  typeof v === 'boolean' ? v : fallback;

@Component
export struct GenUiNativeSurface {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('accentColor') accent: string = ACCENT;
  @Prop @Watch('onSnapshotChanged') snapshot: GenUiSurfaceSnapshot;
  @Prop submittedReceipt: GenUiEventReceipt | null = null;
  @Prop fontSize: number = BODY;
  onSubmitEvent: (payload: GenUiSubmissionPayload) => Promise<boolean> =
    (_payload: GenUiSubmissionPayload): Promise<boolean> => Promise.resolve(false);
  onContentGrow: () => void = (): void => {};

  @State private draftData: Record<string, JsonValue> = {};
  @State private computedValues: Record<string, JsonValue> = {};
  @State private computedErrors: Record<string, string> = {};
  @State private selectedTabs: Record<string, string> = {};
  @State private openDateNodeId: string = '';
  @State private submitting: boolean = false;
  @State private submitError: string = '';
  @State private localSubmittedEventId: string = '';

  private activeSurfaceKey: string = '';
  private editedKeys: Set<string> = new Set<string>();
  private pendingEventId: string = '';
  private submittedActionKeys: Set<string> = new Set<string>();

  aboutToAppear(): void {
    this.syncFromSnapshot();
  }

  private onSnapshotChanged(): void {
    this.syncFromSnapshot();
  }

  private syncFromSnapshot(): void {
    const key: string = `${this.snapshot.sourceMessageId}:${this.snapshot.surfaceId}:${this.snapshot.revision}`;
    const isNewSurface: boolean = key !== this.activeSurfaceKey;
    if (isNewSurface) {
      this.activeSurfaceKey = key;
      this.editedKeys.clear();
      this.selectedTabs = {};
      this.openDateNodeId = '';
      this.submitError = '';
      this.localSubmittedEventId = '';
      this.pendingEventId = util.generateRandomUUID(false);
    }

    // Draft overrides defaults; late updates never overwrite user-edited keys.
    const nextDraft: Record<string, JsonValue> = {};
    for (const dk of Object.keys(this.snapshot.data)) {
      if (!isNewSurface && this.editedKeys.has(dk) && this.draftData[dk] !== undefined) {
        nextDraft[dk] = this.draftData[dk];
      } else {
        nextDraft[dk] = this.snapshot.data[dk];
      }
    }
    this.draftData = nextDraft;

    const evalRes: GenUiEvaluationResult = evaluateGenUiFormulas(
      nextDraft,
      this.snapshot.computed,
      {},
      {},
      null,
    );
    this.computedValues = evalRes.values;
    this.computedErrors = evalRes.errors;
  }

  private updateDataField(key: string, value: JsonValue): void {
    const nextDraft: Record<string, JsonValue> = {};
    for (const k of Object.keys(this.draftData)) {
      nextDraft[k] = this.draftData[k];
    }
    nextDraft[key] = value;
    this.editedKeys.add(key);
    this.pendingEventId = util.generateRandomUUID(false);
    this.submitError = '';
    this.draftData = nextDraft;

    const changed = new Set<string>([key]);
    const evalRes: GenUiEvaluationResult = evaluateGenUiFormulas(
      nextDraft,
      this.snapshot.computed,
      this.computedValues,
      this.computedErrors,
      changed,
    );
    this.computedValues = evalRes.values;
    this.computedErrors = evalRes.errors;
  }

  private resetDraft(): void {
    this.editedKeys.clear();
    const nextDraft: Record<string, JsonValue> = {};
    for (const dk of Object.keys(this.snapshot.data)) {
      nextDraft[dk] = this.snapshot.data[dk];
    }
    this.draftData = nextDraft;
    this.pendingEventId = util.generateRandomUUID(false);
    this.submitError = '';
    const evalRes: GenUiEvaluationResult = evaluateGenUiFormulas(
      nextDraft,
      this.snapshot.computed,
      {},
      {},
      null,
    );
    this.computedValues = evalRes.values;
    this.computedErrors = evalRes.errors;
  }

  private hasDisplayedFormulaError(): boolean {
    const bindings = collectVisibleGenUiBindings(this.snapshot);
    let hasErr: boolean = false;
    bindings.visibleComputedKeys.forEach((ck: string): void => {
      if (this.computedErrors[ck] !== undefined) hasErr = true;
    });
    return hasErr;
  }

  private isSubmitAlreadyDone(): boolean {
    if (this.submittedReceipt !== null && this.submittedReceipt.action === 'submit') return true;
    return this.submittedActionKeys.has(`submit:${this.snapshot.surfaceId}:${this.snapshot.revision}`);
  }

  private handleAction(action: string, label: string, fields: string[]): void {
    if (action === 'reset') {
      this.resetDraft();
      return;
    }
    if (action !== 'submit' && action !== 'ask') return;
    if (this.submitting || this.hasDisplayedFormulaError()) return;
    if (action === 'submit' && this.isSubmitAlreadyDone()) return;
    if (this.pendingEventId.length === 0) {
      this.pendingEventId = util.generateRandomUUID(false);
    }
    if (action === 'ask' && this.submittedActionKeys.has(`ask:${this.pendingEventId}`)) return;

    const evalRes: GenUiEvaluationResult = {
      values: this.computedValues,
      errors: this.computedErrors,
      affectedComputedKeys: [],
    };
    const payload: GenUiSubmissionPayload | null = buildGenUiEventSubmission(
      this.snapshot,
      action,
      label,
      fields,
      this.draftData,
      evalRes,
      this.pendingEventId,
    );
    if (payload === null) {
      this.submitError = GENUI_FORMULA_ERROR_DISPLAY_TEXT;
      return;
    }
    this.submitting = true;
    this.submitError = '';
    const currentEventId: string = this.pendingEventId;
    this.onSubmitEvent(payload).then((ok: boolean): void => {
      this.submitting = false;
      if (ok) {
        if (action === 'submit') {
          this.submittedActionKeys.add(`submit:${this.snapshot.surfaceId}:${this.snapshot.revision}`);
        } else {
          this.submittedActionKeys.add(`ask:${currentEventId}`);
        }
        this.localSubmittedEventId = currentEventId;
      } else {
        // Keep draft and eventId intact on failure so retry is idempotent.
        this.submitError = '提交失败，请重试';
      }
    }).catch((): void => {
      this.submitting = false;
      this.submitError = '提交失败，请重试';
    });
  }

  private nodeAt(nodeId: string): JsonObject | null {
    return this.snapshot.nodes[nodeId] ?? null;
  }

  private nodeType(node: JsonObject): string {
    return strOf(node['type']);
  }

  private nodeChildren(node: JsonObject): string[] {
    const raw: JsonValue | undefined = node['children'];
    if (!Array.isArray(raw)) return [];
    const out: string[] = [];
    for (const item of raw) {
      if (typeof item === 'string' && this.snapshot.nodes[item] !== undefined) {
        out.push(item);
      }
    }
    return out;
  }

  private bindKeyOf(node: JsonObject): string {
    const bind: string = strOf(node['bind']);
    if (bind.startsWith('/data/')) return bind.slice('/data/'.length);
    if (bind.startsWith('/computed/')) return bind.slice('/computed/'.length);
    return '';
  }

  private readBoundDisplayValue(node: JsonObject): GenUiDisplayValue {
    const bind: string = strOf(node['bind']);
    if (bind.startsWith('/computed/')) {
      const ck: string = bind.slice('/computed/'.length);
      if (this.computedErrors[ck] !== undefined) {
        return { text: this.computedErrors[ck], isError: true };
      }
      const val: JsonValue | undefined = this.computedValues[ck];
      return { text: this.formatDisplayScalar(val, strOf(node['format'])), isError: false };
    }
    if (bind.startsWith('/data/')) {
      const dk: string = bind.slice('/data/'.length);
      const val: JsonValue | undefined = this.draftData[dk];
      return { text: this.formatDisplayScalar(val, strOf(node['format'])), isError: false };
    }
    return { text: '', isError: false };
  }

  private formatDisplayScalar(val: JsonValue | undefined, format: string): string {
    if (val === undefined || val === null) return '—';
    if (typeof val === 'boolean') return val ? '是' : '否';
    if (typeof val === 'number') {
      if (format === 'percent') return `${Math.round(val * 100)}%`;
      if (format === 'currency') return val.toLocaleString('zh-CN');
      return Number.isInteger(val) ? String(val) : String(Number(val.toFixed(2)));
    }
    if (typeof val === 'string') return val;
    if (Array.isArray(val)) return `${val.length} 项`;
    return JSON.stringify(val);
  }

  private optionsOf(node: JsonObject): GenUiOptionItem[] {
    const raw: JsonValue | undefined = node['options'];
    if (!Array.isArray(raw)) return [];
    const out: GenUiOptionItem[] = [];
    for (const item of raw) {
      const obj: JsonObject | null = asObj(item);
      if (obj === null) continue;
      const id: string = strOf(obj['id']).trim();
      const label: string = strOf(obj['label']).trim();
      if (id.length > 0 && label.length > 0) {
        out.push({ id, label, detail: strOf(obj['detail']).trim() });
      }
    }
    return out;
  }

  private tabsOf(node: JsonObject): GenUiTabItem[] {
    const raw: JsonValue | undefined = node['tabs'];
    if (!Array.isArray(raw)) return [];
    const out: GenUiTabItem[] = [];
    for (const item of raw) {
      const obj: JsonObject | null = asObj(item);
      if (obj === null) continue;
      const id: string = strOf(obj['id']).trim();
      const label: string = strOf(obj['label']).trim();
      const child: string = strOf(obj['child']).trim();
      if (id.length > 0 && label.length > 0 && this.snapshot.nodes[child] !== undefined) {
        out.push({ id, label, child });
      }
    }
    return out;
  }

  private selectedTabIdFor(nodeId: string, node: JsonObject): string {
    const tabs: GenUiTabItem[] = this.tabsOf(node);
    if (tabs.length === 0) return '';
    const local: string | undefined = this.selectedTabs[nodeId];
    if (local !== undefined && tabs.some((t: GenUiTabItem): boolean => t.id === local)) return local;
    const bind: string = strOf(node['bind']);
    if (bind.startsWith('/data/')) {
      const boundVal: string = strOf(this.draftData[bind.slice('/data/'.length)]);
      if (tabs.some((t: GenUiTabItem): boolean => t.id === boundVal)) return boundVal;
    }
    return tabs[0].id;
  }

  private selectTab(nodeId: string, node: JsonObject, tabId: string): void {
    const nextTabs: Record<string, string> = {};
    for (const k of Object.keys(this.selectedTabs)) nextTabs[k] = this.selectedTabs[k];
    nextTabs[nodeId] = tabId;
    this.selectedTabs = nextTabs;
    const bind: string = strOf(node['bind']);
    if (bind.startsWith('/data/')) {
      this.updateDataField(bind.slice('/data/'.length), tabId);
    }
  }

  private chartPointsOf(node: JsonObject): GenUiChartPoint[] {
    const bind: string = strOf(node['bind']);
    if (!bind.startsWith('/data/')) return [];
    const raw: JsonValue | undefined = this.draftData[bind.slice('/data/'.length)];
    if (!Array.isArray(raw)) return [];
    const out: GenUiChartPoint[] = [];
    for (const item of raw) {
      const obj: JsonObject | null = asObj(item);
      if (obj === null) continue;
      const xRaw: JsonValue | undefined = obj['x'] !== undefined ? obj['x'] : obj['label'];
      const yRaw: JsonValue | undefined = obj['y'] !== undefined ? obj['y'] : obj['value'];
      if (typeof yRaw === 'number' && Number.isFinite(yRaw)) {
        out.push({ label: xRaw !== undefined && xRaw !== null ? String(xRaw) : '', value: yRaw });
      }
    }
    return out;
  }

  private compareTableOf(node: JsonObject): GenUiCompareTableData {
    const bind: string = strOf(node['bind']);
    if (!bind.startsWith('/data/')) return { columns: [], rows: [] };
    const raw: JsonObject | null = asObj(this.draftData[bind.slice('/data/'.length)]);
    if (raw === null) return { columns: [], rows: [] };
    const colsRaw: JsonValue | undefined = raw['columns'];
    const rowsRaw: JsonValue | undefined = raw['rows'];
    const columns: string[] = Array.isArray(colsRaw)
      ? colsRaw.filter((c: JsonValue): boolean => typeof c === 'string').map((c: JsonValue): string => String(c))
      : [];
    const rows: JsonObject[] = [];
    if (Array.isArray(rowsRaw)) {
      for (const r of rowsRaw) {
        const rowObj: JsonObject | null = asObj(r);
        if (rowObj !== null) rows.push(rowObj);
      }
    }
    return { columns, rows };
  }

  private timelineItemsOf(node: JsonObject): GenUiTimelineItem[] {
    const bind: string = strOf(node['bind']);
    if (!bind.startsWith('/data/')) return [];
    const raw: JsonValue | undefined = this.draftData[bind.slice('/data/'.length)];
    if (!Array.isArray(raw)) return [];
    const out: GenUiTimelineItem[] = [];
    for (const el of raw) {
      const obj: JsonObject | null = asObj(el);
      if (obj === null) continue;
      const title: string = strOf(obj['title']).trim();
      const startAt: string = strOf(obj['start_at']).trim();
      if (title.length === 0) continue;
      out.push({
        title,
        startAt,
        endAt: strOf(obj['end_at']).trim(),
        allDay: boolOf(obj['all_day'], false),
        source: strOf(obj['source']).trim(),
      });
    }
    return out;
  }

  private checklistSelectedIds(key: string): string[] {
    const raw: JsonValue | undefined = this.draftData[key];
    if (!Array.isArray(raw)) return [];
    return raw.filter((v: JsonValue): boolean => typeof v === 'string').map((v: JsonValue): string => String(v));
  }

  private toggleChecklistOption(key: string, optId: string): void {
    const cur: string[] = this.checklistSelectedIds(key);
    const exists: boolean = cur.includes(optId);
    const next: string[] = exists
      ? cur.filter((item: string): boolean => item !== optId)
      : cur.concat([optId]);
    this.updateDataField(key, next);
  }

  private actionFieldsOf(node: JsonObject): string[] {
    const raw: JsonValue | undefined = node['fields'];
    if (!Array.isArray(raw)) return [];
    return raw.filter((f: JsonValue): boolean => typeof f === 'string').map((f: JsonValue): string => String(f));
  }

  private parseIsoDate(raw: string): Date {
    const match: RegExpExecArray | null = /^(\d{4})-(\d{2})-(\d{2})/.exec(raw.trim());
    if (match !== null) {
      const y: number = parseInt(match[1], 10);
      const m: number = parseInt(match[2], 10) - 1;
      const d: number = parseInt(match[3], 10);
      return new Date(y, m, d);
    }
    return new Date();
  }

  private formatIsoDate(date: Date): string {
    const y: string = String(date.getFullYear());
    const m: string = String(date.getMonth() + 1).padStart(2, '0');
    const d: string = String(date.getDate()).padStart(2, '0');
    return `${y}-${m}-${d}`;
  }

  private chartBarPercent(value: number, points: GenUiChartPoint[]): string {
    let maxVal: number = 1;
    for (const p of points) {
      if (Math.abs(p.value) > maxVal) maxVal = Math.abs(p.value);
    }
    const pct: number = Math.min(100, Math.max(4, Math.round((Math.abs(value) / maxVal) * 100)));
    return `${pct}%`;
  }

  @Builder
  private RenderMetric(node: JsonObject): void {
    Column({ space: 2 }) {
      if (strOf(node['label']).length > 0) {
        Text(strOf(node['label'])).fontSize(LABEL).fontColor(INK3).fontFamily(FONT_SANS)
      }
      Row({ space: 4 }) {
        Text(this.readBoundDisplayValue(node).text)
          .fontSize(22).fontWeight(FontWeight.Bold).fontFamily(FONT_SANS)
          .fontColor(this.readBoundDisplayValue(node).isError ? ERROR : INK)
        if (!this.readBoundDisplayValue(node).isError && strOf(node['unit']).length > 0) {
          Text(strOf(node['unit'])).fontSize(META).fontColor(INK2).fontFamily(FONT_SANS)
        }
      }.alignItems(VerticalAlign.Bottom)
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
    .padding({ left: 10, right: 10, top: 8, bottom: 8 })
    .backgroundColor(SURFACE2)
    .borderRadius(12)
  }

  @Builder
  private RenderChartBasic(node: JsonObject): void {
    Column({ space: 6 }) {
      if (strOf(node['label']).length > 0) {
        Text(strOf(node['label'])).fontSize(META).fontWeight(FontWeight.Medium).fontColor(INK)
      }
      ForEach(this.chartPointsOf(node), (pt: GenUiChartPoint, idx: number): void => {
        Row({ space: 8 }) {
          Text(pt.label).fontSize(LABEL).fontColor(INK2).width(56).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          Row() {
            Row()
              .width(this.chartBarPercent(pt.value, this.chartPointsOf(node)))
              .height(strOf(node['kind']) === 'line' ? 6 : 12)
              .backgroundColor(this.accent)
              .borderRadius(6)
          }
          .layoutWeight(1)
          .height(14)
          .alignItems(VerticalAlign.Center)
          .backgroundColor(SURFACE2)
          .borderRadius(7)
          Text(String(pt.value)).fontSize(LABEL).fontColor(INK).width(44).textAlign(TextAlign.End)
        }.width('100%').alignItems(VerticalAlign.Center)
      }, (pt: GenUiChartPoint, idx: number): string => `chart-${idx}-${pt.label}`)
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
    .padding(10)
    .backgroundColor(SURFACE2)
    .borderRadius(12)
  }

  @Builder
  private RenderCompareTable(node: JsonObject): void {
    Column({ space: 6 }) {
      if (strOf(node['label']).length > 0) {
        Text(strOf(node['label'])).fontSize(META).fontWeight(FontWeight.Medium).fontColor(INK)
      }
      Scroll() {
        Column() {
          Row() {
            ForEach(this.compareTableOf(node).columns, (col: string, ci: number): void => {
              Text(col)
                .fontSize(LABEL).fontWeight(FontWeight.Medium).fontColor(INK3)
                .width(88).padding({ left: 6, right: 6, top: 6, bottom: 6 })
            }, (col: string, ci: number): string => `col-${ci}-${col}`)
          }
          .backgroundColor(SURFACE2)
          .border({ width: { bottom: 0.5 }, color: LINE })

          ForEach(this.compareTableOf(node).rows, (row: JsonObject, ri: number): void => {
            Row() {
              ForEach(this.compareTableOf(node).columns, (col: string, ci: number): void => {
                Text(row[col] !== undefined && row[col] !== null ? String(row[col]) : '—')
                  .fontSize(LABEL).fontColor(INK)
                  .width(88).padding({ left: 6, right: 6, top: 6, bottom: 6 })
              }, (col: string, ci: number): string => `cell-${ri}-${ci}-${col}`)
            }
            .border({ width: { bottom: 0.5 }, color: LINE })
          }, (_row: JsonObject, ri: number): string => `row-${ri}`)
        }
        .alignItems(HorizontalAlign.Start)
      }
      .scrollable(ScrollDirection.Horizontal)
      .scrollBar(BarState.Off)
      .width('100%')
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
    .padding(8)
    .border({ width: 0.75, color: LINE })
    .borderRadius(12)
  }

  @Builder
  private RenderTimeline(node: JsonObject): void {
    Column({ space: 6 }) {
      if (strOf(node['label']).length > 0) {
        Text(strOf(node['label'])).fontSize(META).fontWeight(FontWeight.Medium).fontColor(INK)
      }
      ForEach(this.timelineItemsOf(node), (ev: GenUiTimelineItem, idx: number): void => {
        Row({ space: 8 }) {
          Column()
            .width(6).height(6).borderRadius(3).backgroundColor(this.accent).margin({ top: 6 })
          Column({ space: 2 }) {
            Text(ev.title).fontSize(BODY2).fontWeight(FontWeight.Medium).fontColor(INK)
            Text(ev.allDay ? '全天' : (ev.endAt.length > 0 && ev.endAt !== ev.startAt ? `${ev.startAt} – ${ev.endAt}` : ev.startAt))
              .fontSize(LABEL).fontColor(INK3)
            if (ev.source.length > 0) {
              Text(ev.source).fontSize(LABEL).fontColor(INK3)
            }
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        }
        .width('100%')
        .alignItems(VerticalAlign.Top)
        .padding({ top: 4, bottom: 4 })
      }, (ev: GenUiTimelineItem, idx: number): string => `tl-${idx}-${ev.title}`)
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
    .padding(10)
    .backgroundColor(SURFACE2)
    .borderRadius(12)
  }

  @Builder
  private RenderPicker(nodeId: string, node: JsonObject): void {
    Column({ space: 6 }) {
      if (strOf(node['label']).length > 0) {
        Text(strOf(node['label'])).fontSize(META).fontWeight(FontWeight.Medium).fontColor(INK)
      }
      ForEach(this.optionsOf(node), (opt: GenUiOptionItem): void => {
        Row({ space: 8 }) {
          Text(strOf(this.draftData[this.bindKeyOf(node)]) === opt.id ? '●' : '○')
            .fontSize(15).fontColor(this.accent)
          Column({ space: 2 }) {
            Text(opt.label).fontSize(BODY2).fontColor(INK)
            if (opt.detail.length > 0) {
              Text(opt.detail).fontSize(LABEL).fontColor(INK3)
            }
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        }
        .width('100%')
        .constraintSize({ minHeight: 44 })
        .padding({ left: 10, right: 10, top: 8, bottom: 8 })
        .borderRadius(10)
        .backgroundColor(strOf(this.draftData[this.bindKeyOf(node)]) === opt.id ? accentSoftBg(this.accent) : SURFACE2)
        .border({
          width: strOf(this.draftData[this.bindKeyOf(node)]) === opt.id ? 1.25 : 0.75,
          color: strOf(this.draftData[this.bindKeyOf(node)]) === opt.id ? this.accent : LINE,
        })
        .onClick((): void => {
          this.updateDataField(this.bindKeyOf(node), opt.id);
        })
      }, (opt: GenUiOptionItem): string => `pick-${nodeId}-${opt.id}`)
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  private RenderChecklist(nodeId: string, node: JsonObject): void {
    Column({ space: 6 }) {
      if (strOf(node['label']).length > 0) {
        Text(strOf(node['label'])).fontSize(META).fontWeight(FontWeight.Medium).fontColor(INK)
      }
      ForEach(this.optionsOf(node), (opt: GenUiOptionItem): void => {
        Row({ space: 8 }) {
          Text(this.checklistSelectedIds(this.bindKeyOf(node)).includes(opt.id) ? '☑' : '☐')
            .fontSize(16).fontColor(this.accent)
          Column({ space: 2 }) {
            Text(opt.label).fontSize(BODY2).fontColor(INK)
            if (opt.detail.length > 0) {
              Text(opt.detail).fontSize(LABEL).fontColor(INK3)
            }
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        }
        .width('100%')
        .constraintSize({ minHeight: 44 })
        .padding({ left: 10, right: 10, top: 8, bottom: 8 })
        .borderRadius(10)
        .backgroundColor(this.checklistSelectedIds(this.bindKeyOf(node)).includes(opt.id) ? accentSoftBg(this.accent) : SURFACE2)
        .border({
          width: this.checklistSelectedIds(this.bindKeyOf(node)).includes(opt.id) ? 1.25 : 0.75,
          color: this.checklistSelectedIds(this.bindKeyOf(node)).includes(opt.id) ? this.accent : LINE,
        })
        .onClick((): void => {
          this.toggleChecklistOption(this.bindKeyOf(node), opt.id);
        })
      }, (opt: GenUiOptionItem): string => `chk-${nodeId}-${opt.id}`)
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  private RenderSlider(node: JsonObject): void {
    Column({ space: 4 }) {
      Row() {
        Text(strOf(node['label'])).fontSize(META).fontWeight(FontWeight.Medium).fontColor(INK).layoutWeight(1)
        Text(`${String(numOf(this.draftData[this.bindKeyOf(node)], numOf(node['min'], 0)))}${strOf(node['unit'])}`)
          .fontSize(META).fontWeight(FontWeight.Bold).fontColor(this.accent)
      }.width('100%')
      Slider({
        value: numOf(this.draftData[this.bindKeyOf(node)], numOf(node['min'], 0)),
        min: numOf(node['min'], 0),
        max: numOf(node['max'], 100),
        step: numOf(node['step'], 1),
      })
        .width('100%')
        .constraintSize({ minHeight: 44 })
        .selectedColor(this.accent)
        .trackColor(LINE)
        .onChange((value: number): void => {
          const step: number = numOf(node['step'], 1);
          const minVal: number = numOf(node['min'], 0);
          const maxVal: number = numOf(node['max'], 100);
          const snapped: number = step > 0
            ? Math.min(maxVal, Math.max(minVal, Number((minVal + Math.round((value - minVal) / step) * step).toPrecision(12))))
            : Math.min(maxVal, Math.max(minVal, value));
          this.updateDataField(this.bindKeyOf(node), snapped);
        })
      Row() {
        Text(String(numOf(node['min'], 0))).fontSize(LABEL).fontColor(INK3)
        Blank()
        Text(String(numOf(node['max'], 100))).fontSize(LABEL).fontColor(INK3)
      }.width('100%')
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  private RenderNode(nodeId: string, depth: number): void {
    if (depth <= 8 && this.nodeAt(nodeId) !== null) {
      if (this.nodeType(this.nodeAt(nodeId)!) === 'Card') {
        Column({ space: 10 }) {
          if (strOf(this.nodeAt(nodeId)!['title']).length > 0) {
            Text(strOf(this.nodeAt(nodeId)!['title']))
              .fontSize(BODY).fontWeight(FontWeight.Bold).fontFamily(FONT_SANS).fontColor(INK)
          }
          if (strOf(this.nodeAt(nodeId)!['subtitle']).length > 0) {
            Text(strOf(this.nodeAt(nodeId)!['subtitle']))
              .fontSize(LABEL).fontFamily(FONT_SANS).fontColor(INK3)
          }
          ForEach(this.nodeChildren(this.nodeAt(nodeId)!), (childId: string): void => {
            this.RenderNode(childId, depth + 1);
          }, (childId: string): string => `${nodeId}-c-${childId}`)
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'Stack') {
        if (strOf(this.nodeAt(nodeId)!['axis']) === 'horizontal') {
          Row({ space: 8 }) {
            ForEach(this.nodeChildren(this.nodeAt(nodeId)!), (childId: string): void => {
              Column() {
                this.RenderNode(childId, depth + 1);
              }.layoutWeight(1).alignItems(HorizontalAlign.Start)
            }, (childId: string): string => `${nodeId}-h-${childId}`)
          }.width('100%').alignItems(VerticalAlign.Top)
        } else {
          Column({ space: 8 }) {
            ForEach(this.nodeChildren(this.nodeAt(nodeId)!), (childId: string): void => {
              this.RenderNode(childId, depth + 1);
            }, (childId: string): string => `${nodeId}-v-${childId}`)
          }.width('100%').alignItems(HorizontalAlign.Start)
        }
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'Grid') {
        Flex({ wrap: FlexWrap.Wrap, justifyContent: FlexAlign.SpaceBetween }) {
          ForEach(this.nodeChildren(this.nodeAt(nodeId)!), (childId: string): void => {
            Column() {
              this.RenderNode(childId, depth + 1);
            }
            .width(numOf(this.nodeAt(nodeId)!['columns'], 2) === 1 ? '100%'
              : numOf(this.nodeAt(nodeId)!['columns'], 2) === 3 ? '31%' : '48%')
            .margin({ bottom: 8 })
            .alignItems(HorizontalAlign.Start)
          }, (childId: string): string => `${nodeId}-g-${childId}`)
        }.width('100%')
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'Text') {
        Text(strOf(this.nodeAt(nodeId)!['text']).length > 0
          ? strOf(this.nodeAt(nodeId)!['text'])
          : this.readBoundDisplayValue(this.nodeAt(nodeId)!).text)
          .fontSize(strOf(this.nodeAt(nodeId)!['style']) === 'muted' ? LABEL : BODY2)
          .fontColor(this.readBoundDisplayValue(this.nodeAt(nodeId)!).isError
            ? ERROR
            : (strOf(this.nodeAt(nodeId)!['style']) === 'muted' ? INK3 : INK))
          .width('100%')
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'Metric') {
        this.RenderMetric(this.nodeAt(nodeId)!);
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'ChartBasic') {
        this.RenderChartBasic(this.nodeAt(nodeId)!);
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'CompareTable') {
        this.RenderCompareTable(this.nodeAt(nodeId)!);
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'Timeline') {
        this.RenderTimeline(this.nodeAt(nodeId)!);
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'Picker') {
        this.RenderPicker(nodeId, this.nodeAt(nodeId)!);
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'Checklist') {
        this.RenderChecklist(nodeId, this.nodeAt(nodeId)!);
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'Toggle') {
        Row({ space: 12 }) {
          Text(strOf(this.nodeAt(nodeId)!['label'])).fontSize(BODY2).fontColor(INK).layoutWeight(1)
          Toggle({
            type: ToggleType.Switch,
            isOn: boolOf(this.draftData[this.bindKeyOf(this.nodeAt(nodeId)!)], false),
          })
            .selectedColor(this.accent)
            .onChange((val: boolean): void => {
              this.updateDataField(this.bindKeyOf(this.nodeAt(nodeId)!), val);
            })
        }.width('100%').constraintSize({ minHeight: 44 }).alignItems(VerticalAlign.Center)
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'Slider') {
        this.RenderSlider(this.nodeAt(nodeId)!);
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'Input') {
        Column({ space: 4 }) {
          if (strOf(this.nodeAt(nodeId)!['label']).length > 0) {
            Text(strOf(this.nodeAt(nodeId)!['label'])).fontSize(META).fontWeight(FontWeight.Medium).fontColor(INK)
          }
          TextInput({
            text: strOf(this.draftData[this.bindKeyOf(this.nodeAt(nodeId)!)]),
            placeholder: strOf(this.nodeAt(nodeId)!['placeholder'], '请输入…'),
          })
            .width('100%')
            .constraintSize({ minHeight: 44 })
            .fontSize(BODY2)
            .fontColor(INK)
            .placeholderColor(INK3)
            .backgroundColor(SURFACE2)
            .borderRadius(10)
            .maxLength(Math.max(1, Math.trunc(numOf(this.nodeAt(nodeId)!['maxLength'], 240))))
            .onChange((val: string): void => {
              this.updateDataField(this.bindKeyOf(this.nodeAt(nodeId)!), val);
            })
        }.width('100%').alignItems(HorizontalAlign.Start)
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'Date') {
        Column({ space: 6 }) {
          Row() {
            Text(strOf(this.nodeAt(nodeId)!['label'], '日期')).fontSize(META).fontWeight(FontWeight.Medium).fontColor(INK).layoutWeight(1)
            Text(strOf(this.draftData[this.bindKeyOf(this.nodeAt(nodeId)!)], '选择日期'))
              .fontSize(META).fontColor(this.accent)
          }
          .width('100%')
          .constraintSize({ minHeight: 44 })
          .padding({ left: 10, right: 10 })
          .backgroundColor(SURFACE2)
          .borderRadius(10)
          .alignItems(VerticalAlign.Center)
          .onClick((): void => {
            this.openDateNodeId = this.openDateNodeId === nodeId ? '' : nodeId;
          })
          if (this.openDateNodeId === nodeId) {
            DatePicker({
              start: new Date(1970, 0, 1),
              end: new Date(2100, 11, 31),
              selected: this.parseIsoDate(strOf(this.draftData[this.bindKeyOf(this.nodeAt(nodeId)!)])),
            })
              .width('100%').height(140)
              .onDateChange((date: Date): void => {
                this.updateDataField(this.bindKeyOf(this.nodeAt(nodeId)!), this.formatIsoDate(date));
              })
          }
        }.width('100%').alignItems(HorizontalAlign.Start)
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'Tabs') {
        Column({ space: 8 }) {
          Row({ space: 6 }) {
            ForEach(this.tabsOf(this.nodeAt(nodeId)!), (tab: GenUiTabItem): void => {
              Text(tab.label)
                .fontSize(META)
                .fontColor(this.selectedTabIdFor(nodeId, this.nodeAt(nodeId)!) === tab.id ? this.accent : INK2)
                .fontWeight(this.selectedTabIdFor(nodeId, this.nodeAt(nodeId)!) === tab.id ? FontWeight.Medium : FontWeight.Regular)
                .constraintSize({ minHeight: 36 })
                .padding({ left: 12, right: 12 })
                .backgroundColor(this.selectedTabIdFor(nodeId, this.nodeAt(nodeId)!) === tab.id ? accentSoftBg(this.accent) : SURFACE2)
                .borderRadius(18)
                .textAlign(TextAlign.Center)
                .onClick((): void => { this.selectTab(nodeId, this.nodeAt(nodeId)!, tab.id); })
            }, (tab: GenUiTabItem): string => `tab-${nodeId}-${tab.id}`)
          }.width('100%')
          ForEach(this.tabsOf(this.nodeAt(nodeId)!), (tab: GenUiTabItem): void => {
            if (this.selectedTabIdFor(nodeId, this.nodeAt(nodeId)!) === tab.id) {
              this.RenderNode(tab.child, depth + 1);
            }
          }, (tab: GenUiTabItem): string => `tabbody-${nodeId}-${tab.id}`)
        }.width('100%').alignItems(HorizontalAlign.Start)
      } else if (this.nodeType(this.nodeAt(nodeId)!) === 'ActionBar') {
        Row({ space: 8 }) {
          Button(this.submitting ? '提交中…' : strOf(this.nodeAt(nodeId)!['label'], '确认'))
            .fontSize(META)
            .fontColor(strOf(this.nodeAt(nodeId)!['action']) === 'reset' ? INK : ACCENT_INK)
            .backgroundColor(strOf(this.nodeAt(nodeId)!['action']) === 'reset' ? SURFACE2 : this.accent)
            .constraintSize({ minHeight: 44 })
            .borderRadius(12)
            .layoutWeight(1)
            .enabled(
              strOf(this.nodeAt(nodeId)!['action']) === 'reset' ||
              (!this.submitting && !this.hasDisplayedFormulaError() &&
                !(strOf(this.nodeAt(nodeId)!['action']) === 'submit' && this.isSubmitAlreadyDone())),
            )
            .onClick((): void => {
              const n: JsonObject = this.nodeAt(nodeId)!;
              this.handleAction(strOf(n['action']), strOf(n['label'], '确认'), this.actionFieldsOf(n));
            })
        }.width('100%')
      }
    }
  }

  build(): void {
    Column({ space: 8 }) {
      this.RenderNode(this.snapshot.root, 1);
      if (this.submittedReceipt !== null || this.localSubmittedEventId.length > 0) {
        Text('已确认提交')
          .fontSize(LABEL).fontColor(this.accent)
          .width('100%')
      }
      if (this.submitError.length > 0) {
        Text(this.submitError)
          .fontSize(LABEL).fontColor(ERROR)
          .width('100%')
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
    .padding(14)
    .backgroundColor(SURFACE)
    .borderRadius(16)
    .border({ width: 1, color: LINE })
    .margin({ bottom: 8 })
    .alignItems(HorizontalAlign.Start)
    .onSizeChange((): void => { this.onContentGrow(); })
  }
}

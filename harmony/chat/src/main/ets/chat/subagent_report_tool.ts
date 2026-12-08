// subagent_report_tool — internal structured result capture (D-132a Task 3)
// Android baseline: feature/subagent/.../SubAgentReportTool.kt (complete file).

import type { JsonObject, JsonValue } from './json.ts';
import type { UIMessagePart } from './message.ts';
import type { SubAgentResult } from './subagent_models.ts';
import { makeSubAgentResult } from './subagent_models.ts';
import type { AgentTool } from './tool.ts';
import { makeAgentTool, makeInputSchemaObj } from './tool.ts';

export const SUBAGENT_REPORT_TOOL_NAME: string = 'subagent_report';

const SUMMARY_MAX_CHARS: number = 4000;
const CONFIDENCE_MAX_CHARS: number = 64;
const ERROR_MAX_CHARS: number = 1000;
const LIST_MAX_ITEMS: number = 12;
const LIST_ITEM_MAX_CHARS: number = 1000;

const bounded = (value: string, maxChars: number): string =>
  value.length <= maxChars ? value : value.slice(0, maxChars).trimEnd();

interface RecoveredSubAgentReport {
  text: string;
  summary: string;
  findings: string[];
}

const DSML_PREFIX: RegExp = /<\/?[|｜]DSML[|｜]/i;
// Hide a partial protocol prefix at the end of streaming or truncated text.
const DSML_PARTIAL_PREFIX: RegExp = /<\/?[|｜](?:D|DS|DSM|DSML)?$/i;

const readDsmlFindings = (input: string): string[] => {
  const raw: string = input.trim();
  if (raw.length === 0) return [];
  if (!raw.startsWith('[')) return [raw];
  try {
    const parsed: unknown = JSON.parse(raw);
    if (Array.isArray(parsed)) return parsed.filter((item: unknown): item is string => typeof item === 'string');
  } catch { /* The provider can end the stream mid-array. */ }
  const findings: string[] = [];
  const quotedString: RegExp = /"(?:[^"\\]|\\.)*"/g;
  let end: number = 1;
  let match: RegExpExecArray | null;
  while ((match = quotedString.exec(raw)) !== null && findings.length < LIST_MAX_ITEMS) {
    try { findings.push(JSON.parse(match[0]) as string); } catch { /* Skip a corrupt entry. */ }
    end = quotedString.lastIndex;
  }
  const tail: string = raw.substring(end).trimStart().replace(/^,\s*/, '');
  if (findings.length < LIST_MAX_ITEMS && tail.startsWith('"') && !tail.endsWith('"')) {
    // Remove an unfinished JSON escape before closing the partial string.
    const partial: string = tail.replace(/\\(?:u[0-9a-f]{0,3})?$/i, '');
    try { findings.push(JSON.parse(partial + '"') as string); } catch { /* Keep already decoded entries. */ }
  }
  return findings;
};

/** Restore leaked report text without ever executing a tool from the model's prose. */
export const recoverSubAgentReportText = (raw: string): RecoveredSubAgentReport => {
  const source: string = raw.replace(DSML_PARTIAL_PREFIX, '');
  if (!DSML_PREFIX.test(source)) return { text: source, summary: '', findings: [] };

  const tags: RegExp = /<(\/?)[|｜]DSML[|｜]([^<>]*)(?:>|(?=<)|$)/gi;
  const visible: string[] = [];
  const findings: string[] = [];
  let summary: string = '';
  let insideInvoke: boolean = false;
  let reportInvoke: boolean = false;
  let parameter: string | null = null;
  const consume = (text: string): void => {
    if (reportInvoke && parameter === 'summary') {
      if (summary.length === 0) summary = bounded(text.trim(), SUMMARY_MAX_CHARS);
    } else if (reportInvoke && parameter === 'findings') {
      for (const finding of readDsmlFindings(text)) {
        const cleaned: string = bounded(finding.trim(), LIST_ITEM_MAX_CHARS);
        if (findings.length >= LIST_MAX_ITEMS) break;
        if (cleaned.length > 0 && !findings.includes(cleaned)) findings.push(cleaned);
      }
    } else if (!insideInvoke && parameter === null) {
      visible.push(text);
    }
  };

  let offset: number = 0;
  let match: RegExpExecArray | null;
  while ((match = tags.exec(source)) !== null) {
    consume(source.substring(offset, match.index));
    offset = tags.lastIndex;
    parameter = null;
    const closing: boolean = match[1].length > 0;
    const body: string = match[2].trim();
    const tag: string = (body.match(/^[a-z_][a-z0-9_-]*/i)?.[0] ?? '').toLowerCase();
    const attr: RegExpMatchArray | null = body.match(/(?:^|\s)name\s*=\s*(?:"([^"]*)"|'([^']*)')/i);
    const name: string = (attr?.[1] ?? attr?.[2] ?? '').trim().toLowerCase();
    if (tag === 'invoke') {
      insideInvoke = !closing;
      reportInvoke = !closing && name === SUBAGENT_REPORT_TOOL_NAME;
    } else if (tag === 'parameter' && !closing) {
      parameter = name;
    } else if (closing && (tag === 'calls' || tag === 'function_calls')) {
      insideInvoke = false;
      reportInvoke = false;
    }
  }
  consume(source.substring(offset));

  const prose: string = visible.join('').trim();
  const sections: string[] = prose.length > 0 ? [prose] : [];
  if (summary.length > 0 && !prose.includes(summary)) sections.push(summary);
  const bullets: string[] = findings.filter((item: string): boolean => !prose.includes(item))
    .map((item: string): string => '- ' + item);
  if (bullets.length > 0) sections.push(bullets.join('\n'));
  return { text: sections.join('\n\n'), summary, findings };
};

const primitiveContentOrNull = (value: JsonValue | undefined): string | null => {
  if (value === undefined || value === null || typeof value === 'object') return null;
  return String(value);
};

const jsonObjectOrEmpty = (value: JsonValue): JsonObject => {
  if (value !== null && typeof value === 'object' && !Array.isArray(value)) return value;
  return {};
};

const objectString = (object: JsonObject, name: string): string =>
  (primitiveContentOrNull(object[name]) ?? '').trim();

const objectStringList = (object: JsonObject, name: string): string[] => {
  const value: JsonValue | undefined = object[name];
  if (value === undefined) return [];
  const raw: string[] = [];
  if (Array.isArray(value)) {
    for (const item of value) {
      const content: string | null = primitiveContentOrNull(item);
      if (content !== null) raw.push(content);
    }
  } else {
    const content: string | null = primitiveContentOrNull(value);
    if (content !== null) raw.push(content);
  }
  const result: string[] = [];
  for (const item of raw) {
    const normalized: string = bounded(recoverSubAgentReportText(item).text.trim(), LIST_ITEM_MAX_CHARS);
    if (normalized.trim().length > 0) result.push(normalized);
    if (result.length === LIST_MAX_ITEMS) break;
  }
  return result;
};

const stringProperty = (description: string): JsonObject => ({
  type: 'string',
  description,
});

const arrayProperty = (description: string): JsonObject => ({
  type: 'array',
  description,
  items: { type: 'string' },
});

const reportProperties = (): JsonObject => {
  const properties: JsonObject = {};
  properties['summary'] = stringProperty('One concise answer for the supervisor. Required.');
  properties['findings'] = arrayProperty('Key findings or completed work items.');
  properties['evidence'] = arrayProperty(
    'Evidence, source ids, files, commands, or observations supporting the findings.');
  properties['risks'] = arrayProperty('Known risks, blockers, or uncertainty. Empty if none.');
  properties['recommended_next_steps'] = arrayProperty(
    'Concrete next steps for the supervisor. Empty if none.');
  properties['confidence'] = stringProperty(
    'Optional confidence label such as low, medium, or high.');
  properties['error'] = stringProperty(
    'Optional error or blocker text if the task could not be completed.');
  return properties;
};

const toSubAgentResult = (input: JsonValue): SubAgentResult => {
  const object: JsonObject = jsonObjectOrEmpty(input);
  const error: string = bounded(recoverSubAgentReportText(objectString(object, 'error')).text, ERROR_MAX_CHARS);
  const report: RecoveredSubAgentReport = recoverSubAgentReportText(objectString(object, 'summary'));
  const findings: string[] = objectStringList(object, 'findings');
  for (const item of report.findings) {
    if (findings.length >= LIST_MAX_ITEMS) break;
    if (!findings.includes(item)) findings.push(item);
  }
  return makeSubAgentResult({
    status: error.length > 0 ? 'failed' : 'completed',
    summary: bounded(report.summary || report.text, SUMMARY_MAX_CHARS),
    findings,
    evidence: objectStringList(object, 'evidence'),
    risks: objectStringList(object, 'risks'),
    confidence: bounded(objectString(object, 'confidence'), CONFIDENCE_MAX_CHARS),
    recommendedNextSteps: objectStringList(object, 'recommended_next_steps'),
    error,
  });
};

const textOutput = (payload: JsonObject): UIMessagePart[] => [{
  type: 'text',
  text: JSON.stringify(payload),
  metadata: null,
}];

export class SubAgentReportCapture {
  private latestResult: SubAgentResult | null = null;

  get latest(): SubAgentResult | null {
    return this.latestResult;
  }

  get hasReport(): boolean {
    return this.latestResult !== null;
  }

  recoverVisibleReport(raw: string): string {
    const report: RecoveredSubAgentReport = recoverSubAgentReportText(raw);
    if (this.latestResult === null && (report.summary.length > 0 || report.findings.length > 0)) {
      this.latestResult = toSubAgentResult({ summary: report.summary, findings: report.findings });
    }
    return report.text;
  }

  tool(): AgentTool {
    return makeAgentTool({
      name: SUBAGENT_REPORT_TOOL_NAME,
      description:
        'Record the structured result for the supervisor. Keep writing normal Markdown for the\n' +
        'human live panel; call this once near the end with the concise facts the main agent\n' +
        'should consume. Do not paste JSON or machine-only wrappers into visible text.',
      parameters: () => makeInputSchemaObj(reportProperties(), ['summary']),
      needsApproval: false,
      allowsAutoApproval: true,
      execute: (input: JsonValue): Promise<UIMessagePart[]> => {
        const result: SubAgentResult = toSubAgentResult(input);
        if (result.summary.trim().length === 0 && result.findings.length === 0) {
          const failure: JsonObject = {};
          failure['status'] = 'failed';
          failure['message'] = 'subagent_report requires a non-empty summary or findings.';
          return Promise.resolve(textOutput(failure));
        }
        this.latestResult = result;
        const acknowledgment: JsonObject = {};
        acknowledgment['status'] = 'ok';
        acknowledgment['message'] =
          'Structured subagent report recorded. Finish with normal human-readable text.';
        acknowledgment['summary_chars'] = result.summary.length;
        acknowledgment['findings_count'] = result.findings.length;
        acknowledgment['evidence_count'] = result.evidence.length;
        acknowledgment['risks_count'] = result.risks.length;
        acknowledgment['recommended_next_steps_count'] = result.recommendedNextSteps.length;
        return Promise.resolve(textOutput(acknowledgment));
      },
    });
  }

  resultOrFallback(displayText: string): SubAgentResult {
    const cleaned: string = this.recoverVisibleReport(displayText);
    if (this.latestResult !== null) return this.latestResult;
    const normalized: string = bounded(cleaned.trim(), SUMMARY_MAX_CHARS);
    return makeSubAgentResult({
      status: 'completed',
      summary: normalized.length > 0
        ? normalized
        : 'Subagent completed without structured report or text output.',
      risks: [
        'Subagent finished without calling subagent_report; summary was derived from visible text.',
      ],
    });
  }
}

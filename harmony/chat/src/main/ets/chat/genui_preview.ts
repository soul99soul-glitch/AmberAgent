// Visual projections only. Never rewrite provider input, durable parts or arbiter ownership.
import type { UIMessage, UIMessagePart } from './message.ts';
import { mergeGenUiSurfaceMetadata, RENDER_NATIVE_UI_TOOL_NAME, GENUI_MAX_NATIVE_BYTES,
  serializeGenUiSurfaceSnapshot } from './genui_contract.ts';
import type { GenUiSurfaceSnapshot } from './genui_contract.ts';
import { scanTopLevelFences, supportsInlineStreamingPreview } from './genui_fence.ts';
import { GenUiStreamReducer, fromRenderNativeToolInput } from './genui_reducer.ts';
import { utf8ByteLength } from './miniapp/miniapp_models.ts';

// Close only the outer envelope after a complete member or node. Strings and
// nested containers are never guessed, including during escaped quote splits.
const completePrefix = (raw: string): string => {
  const stack: string[] = [];
  let quoted = false;
  let last = 0;
  let suffix = '';
  for (let i = 0; i < raw.length; i++) {
    const ch = raw[i];
    if (quoted && ch === '\\') { i++; continue; }
    if (ch === '"') quoted = !quoted;
    if (quoted) continue;
    if (ch === '{' || ch === '[') stack.push(ch === '{' ? '}' : ']');
    if (ch === '}' || ch === ']') {
      if (stack.pop() !== ch) return '';
      if (stack.length === 0) return raw;
    }
    if (stack.length <= 2 && (ch === ',' || ch === '}' || ch === ']')) {
      last = ch === ',' ? i : i + 1;
      suffix = stack.slice().reverse().join('');
    }
  }
  return last > 0 ? raw.slice(0, last) + suffix : '';
};

export class GenUiPreview {
  private reducer: GenUiStreamReducer | null = null;
  private messageId = '';

  project(messages: UIMessage[], fenceAllowed: boolean, toolAllowed: boolean): UIMessage[] {
    const msg = messages[messages.length - 1];
    if (!msg || msg.role !== 'assistant') return messages;
    let partNumber = 0;
    for (let i = 0; i < msg.parts.length; i++) {
      const part = msg.parts[i];
      let snapshot: GenUiSurfaceSnapshot | null = null;
      let insertion = 0;
      const replacement: UIMessagePart[] = [];
      if (part.type === 'text' && fenceAllowed && part.text.includes('genui') && supportsInlineStreamingPreview('genui')) {
        partNumber++;
        const block = scanTopLevelFences(part.text).find(f => f.genUITag === 'genui');
        if (!block) continue;
        if (!this.reducer || this.messageId !== msg.id) {
          this.messageId = msg.id;
          const id = msg.id.replace(/-/g, '').slice(0, 8) || 'msg';
          this.reducer = new GenUiStreamReducer({ surfaceId: `fence_${id}_p${partNumber}_1`,
            sourceMessageId: msg.id, allowLiveMode: false });
        }
        snapshot = this.reducer.feedCumulativeText(part.text.slice(block.bodyStart, block.bodyEnd)).snapshot;
        const before = part.text.slice(0, block.fenceStart).trimEnd();
        if (before) replacement.push({ ...part, text: before });
        insertion = replacement.length;
        const after = part.text.slice(block.fenceEnd).trimStart();
        if (after) replacement.push({ ...part, text: after });
      } else if (toolAllowed && part.type === 'tool' && !part.output.length &&
        part.toolName === RENDER_NATIVE_UI_TOOL_NAME && part.toolCallId && utf8ByteLength(part.input) <= GENUI_MAX_NATIVE_BYTES) {
        const prefix = completePrefix(part.input);
        if (!prefix) return messages;
        snapshot = fromRenderNativeToolInput(prefix, 'native_' + part.toolCallId, msg.id, part.toolCallId, 1, false).snapshot;
      } else continue;
      if (!snapshot?.nodes.root) return messages;
      const metadata = mergeGenUiSurfaceMetadata(null, serializeGenUiSurfaceSnapshot(snapshot));
      metadata['amber.genui.open'] = true;
      const preview: UIMessagePart = { type: 'text', text: snapshot.fallback, metadata };
      if (part.type === 'tool') replacement.push({ ...part, output: [preview] });
      else replacement.splice(insertion, 0, preview);
      const parts = msg.parts.slice();
      parts.splice(i, 1, ...replacement);
      return [...messages.slice(0, -1), { ...msg, parts }];
    }
    return messages;
  }
}

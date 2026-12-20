import type { JsonValue } from '@amber/chat-domain';

export class GenUiRowDraft {
  key: string = '';
  edits: Record<string, JsonValue> = {};
  tabs: Record<string, string> = {};
  expanded: Record<string, boolean> = {};
}

// The timeline owns one snapshot per message; lazy row destruction only releases views.
// These values restore user choices and drafts, never provider or Smart UI state.
export class MessageRowViewState {
  genUiDraft?: GenUiRowDraft;
  reasoningStates: Record<string, string> = {};
  askAnswers: Record<string, string> = {};
  askMultiAnswers: Record<string, string[]> = {};
  sawStream: boolean = false;
  lastMiniAppStreamText: string = '';
  lastMiniAppStreamMessageId: string = '';
  private toolOutputExpandedValues?: Map<string, boolean>;
  get toolOutputExpanded(): Map<string, boolean> {
    return this.toolOutputExpandedValues ??= new Map<string, boolean>();
  }

  private councilObjectiveExpandedValues?: Map<string, boolean>;
  get councilObjectiveExpanded(): Map<string, boolean> {
    return this.councilObjectiveExpandedValues ??= new Map<string, boolean>();
  }

  private subAgentResultExpandedValues?: Map<string, boolean>;
  get subAgentResultExpanded(): Map<string, boolean> {
    return this.subAgentResultExpandedValues ??= new Map<string, boolean>();
  }

  private codeExpandedValues?: Map<string, Record<string, boolean>>;
  get codeExpanded(): Map<string, Record<string, boolean>> {
    return this.codeExpandedValues ??= new Map<string, Record<string, boolean>>();
  }

  private miniAppShowCodeValues?: Map<string, boolean>;
  get miniAppShowCode(): Map<string, boolean> {
    return this.miniAppShowCodeValues ??= new Map<string, boolean>();
  }

  private miniAppModifyRequestValues?: Map<string, string>;
  get miniAppModifyRequest(): Map<string, string> {
    return this.miniAppModifyRequestValues ??= new Map<string, string>();
  }

  private revealedBubbleKeyValues?: Set<string>;
  get revealedBubbleKeys(): Set<string> {
    return this.revealedBubbleKeyValues ??= new Set<string>();
  }

  private segmentedCommittedLengthValues?: Map<string, number>;
  get segmentedCommittedLengths(): Map<string, number> {
    return this.segmentedCommittedLengthValues ??= new Map<string, number>();
  }

  static copyTextValues(values: Record<string, string>): Record<string, string> {
    const copy: Record<string, string> = {};
    for (const key of Object.keys(values)) copy[key] = values[key];
    return copy;
  }

  static copySelections(values: Record<string, string[]>): Record<string, string[]> {
    const copy: Record<string, string[]> = {};
    for (const key of Object.keys(values)) copy[key] = values[key].slice();
    return copy;
  }
}

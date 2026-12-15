// agent_loop_budget — 工具循环预算提示(D-056)
//
// Harness 去护栏共识 Q4(2026-12-15):删除 12/6 步 WARN/TIGHT 催促与倒数第 2 步藏工具。
//   倒数第 2 步仍开放工具允许最后查证;仅最后 1 步中性收口(隐藏工具并要求给出答复)。

export type AgentLoopBudgetStage = 'final';

const remainingSteps = (stepIndex: number, maxSteps: number): number =>
  Math.max(maxSteps - stepIndex, 0);

export const agentLoopBudgetStage = (
  stepIndex: number, maxSteps: number,
): AgentLoopBudgetStage | null =>
  remainingSteps(stepIndex, maxSteps) <= 1 ? 'final' : null;

export const buildAgentLoopBudgetPrompt = (stepIndex: number, maxSteps: number): string =>
  agentLoopBudgetStage(stepIndex, maxSteps) === null ? ''
    : 'Agent loop budget: this is the last step and no more tool calls are available. '
      + 'Answer from the evidence gathered so far and note anything left unfinished.';

export const agentLoopShouldHideTools = (
  stepIndex: number, maxSteps: number, hasResumableTools: boolean,
): boolean =>
  !hasResumableTools && agentLoopBudgetStage(stepIndex, maxSteps) === 'final';

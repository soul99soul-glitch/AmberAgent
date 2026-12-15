// agent_loop_budget.test.ts — 工具循环预算提示(D-056;Q4 去护栏后仅最后 1 步收口)
import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import {
  agentLoopBudgetStage, agentLoopShouldHideTools, buildAgentLoopBudgetPrompt,
} from '../main/ets/chat/agent_loop_budget.ts';

describe('agentLoopBudgetStage', () => {
  it('仅最后 1 步(remaining<=1)为 FINAL,之前不催促', () => {
    assert.equal(agentLoopBudgetStage(0, 20), null);
    assert.equal(agentLoopBudgetStage(8, 20), null);   // 旧 WARN(remaining 12)
    assert.equal(agentLoopBudgetStage(14, 20), null);  // 旧 TIGHT(remaining 6)
    assert.equal(agentLoopBudgetStage(18, 20), null);  // 倒数第 2 步不再 FINAL
    assert.equal(agentLoopBudgetStage(19, 20), 'final');
    assert.equal(agentLoopBudgetStage(25, 20), 'final');
    assert.equal(agentLoopBudgetStage(1, 4), null);
    assert.equal(agentLoopBudgetStage(2, 4), null);
    assert.equal(agentLoopBudgetStage(3, 4), 'final');
  });
  it('非 FINAL 不注入预算提示;FINAL 文案中性', () => {
    assert.equal(buildAgentLoopBudgetPrompt(8, 20), '');
    assert.equal(buildAgentLoopBudgetPrompt(18, 20), '');
    assert.match(buildAgentLoopBudgetPrompt(19, 20), /^Agent loop budget: this is the last step/);
  });
});

describe('agentLoopShouldHideTools', () => {
  it('倒数第 2 步仍开放工具;最后 1 步且无 resumable 才隐藏', () => {
    assert.equal(agentLoopShouldHideTools(18, 20, false), false);
    assert.equal(agentLoopShouldHideTools(19, 20, false), true);
    assert.equal(agentLoopShouldHideTools(19, 20, true), false);
  });
});

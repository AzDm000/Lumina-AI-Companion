/**
 * Active multi-step user delegation latch & queued container-interaction summary buffer.
 * Enables event-driven self-wakeup follow-ups at zero idle token bloat.
 */

export const DELEGATION_ACTION_TOOLS = new Set([
  'goto', 'follow', 'break_block', 'place_block', 'interact_block',
  'use_item', 'drop_item', 'pillar_up'
]);

export const MAX_DELEGATION_TOKENS = 25_000;
export const DELEGATION_DEDUP_MS = 4_000;

export const DELEGATION_CALLBACK_EVENTS = new Set([
  'arrived', 'task_queue_done', 'block_broken', 'block_break_failed',
  'block_placed', 'block_place_failed', 'block_interacted', 'block_interact_failed', 'pillar_done', 'pillar_failed'
]);

export class DelegationTracker {
  constructor() {
    this.activeDelegation = null;
    this.queuedInteractionSummaries = [];
  }

  reset() {
    this.activeDelegation = null;
    this.queuedInteractionSummaries = [];
  }

  isActive(nowMs = Date.now()) {
    return Boolean(this.activeDelegation && nowMs < this.activeDelegation.expiresAtMs);
  }

  recordTokens(tokensUsed) {
    if (!this.activeDelegation) return;
    this.activeDelegation.tokensUsed = (this.activeDelegation.tokensUsed || 0) + Math.max(0, Number(tokensUsed || 0));
    if (this.activeDelegation.tokensUsed >= MAX_DELEGATION_TOKENS) {
      this.activeDelegation = null;
    }
  }

  onTurnCompleted({ allExecutedTools, isDelegationFollowUp, ambientMode, combatTacticalMode, focusPlayers, rawPlayerMessage, isAdminTurn, nowMs = Date.now() }) {
    const executedActionTool = (allExecutedTools || []).some(t => DELEGATION_ACTION_TOOLS.has(t));
    if (isDelegationFollowUp) {
      if (executedActionTool && this.activeDelegation) {
        this.activeDelegation.expiresAtMs = nowMs + 90_000;
      } else {
        this.activeDelegation = null;
      }
    } else if (!ambientMode && !combatTacticalMode && executedActionTool && focusPlayers?.length > 0 && rawPlayerMessage) {
      this.activeDelegation = {
        requester: focusPlayers[0],
        instruction: String(rawPlayerMessage).slice(0, 140),
        isAdmin: Boolean(isAdminTurn),
        expiresAtMs: nowMs + 90_000,
        followUps: 0,
        maxFollowUps: 3,
        tokensUsed: 0
      };
    }
  }

  /**
   * Evaluates an S1 action callback event.
   * Returns { kind: 'ignore' | 'buffered' | 'wake', turnTask? }.
   */
  handleCallbackEvent(ev, { pendingBlockTasks = 0, dedupCheck = () => false, nowMs = Date.now() } = {}) {
    if (!ev || !DELEGATION_CALLBACK_EVENTS.has(ev.event)) {
      return { kind: 'ignore' };
    }
    const isFailure = ev.event.endsWith('_failed');
    const hasLiveDelegation = Boolean(
      this.activeDelegation
      && nowMs < this.activeDelegation.expiresAtMs
      && this.activeDelegation.followUps < this.activeDelegation.maxFollowUps
      && (this.activeDelegation.tokensUsed || 0) < MAX_DELEGATION_TOKENS
    );
    if (this.activeDelegation && nowMs >= this.activeDelegation.expiresAtMs) {
      this.activeDelegation = null;
    }

    // Prefer S1 wire queueRemaining over potentially stale snapshot pendingBlockTasks.
    const remainingQueued = ev.queueRemaining != null
      ? Number(ev.queueRemaining)
      : Math.max(0, Number(pendingBlockTasks || 0) - 1);
    if ((ev.event === 'block_broken' || ev.event === 'block_interacted') && remainingQueued > 0) {
      if (ev.event === 'block_interacted' && ev.detail) {
        this.queuedInteractionSummaries.push(String(ev.detail));
        if (this.queuedInteractionSummaries.length > 12) this.queuedInteractionSummaries.shift();
      }
      return { kind: 'buffered' };
    }

    if ((hasLiveDelegation || isFailure) && !dedupCheck(`delegation:${ev.event}`, DELEGATION_DEDUP_MS)) {
      const del = hasLiveDelegation ? this.activeDelegation : null;
      if (del) del.followUps++;
      const delContext = del
        ? `原玩家(${del.requester})指令：「${del.instruction}」（第 ${del.followUps}/${del.maxFollowUps} 次进度跟进）。`
        : '近期方块/移动动作回调。';
      let batchSummaryBlock = '';
      if (this.queuedInteractionSummaries.length > 0 && (ev.event === 'task_queue_done' || ev.event === 'block_interacted' || isFailure)) {
        batchSummaryBlock = `\n本批次已逐个打开并观测到的容器明细：\n- ${this.queuedInteractionSummaries.join('\n- ')}`;
        this.queuedInteractionSummaries = [];
      }
      return {
        kind: 'wake',
        turnTask: {
          triggerLabel: `委托自唤醒(${ev.event})`,
          userPrompt: `[动作进度回调 ${ev.event}] ${ev.detail}。${batchSummaryBlock}\n${delContext}请核对当前坐标、背包与方块任务队列：若目标尚未全部完成请立刻调用下一步工具（如直接 break_block 排队拆完剩余目标）；若已全部完成请向玩家简短自然汇报（无需多说则回复 SILENT）。`,
          isAdminTurn: Boolean(del?.isAdmin),
          focusPlayers: del?.requester ? [del.requester] : [],
          ambientMode: false,
          isDelegationFollowUp: true,
          forceFreshState: true
        }
      };
    }

    return { kind: 'ignore' };
  }
}

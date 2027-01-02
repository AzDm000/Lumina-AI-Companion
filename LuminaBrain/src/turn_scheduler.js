/**
 * PIANO Priority Turn Queue (P0 > P1 > P2), Ambient Batching with Strict ADMIN/PLAYER Isolation,
 * and Event Deduplication Window.
 */

export const REFLEX_DEDUP_MS = 30_000;

export class TurnScheduler {
  constructor({ ambientBatchSize = 5, ambientFlushMs = 25_000 } = {}) {
    this.ambientBatchSize = ambientBatchSize;
    this.ambientFlushMs = ambientFlushMs;
    this.p0Queue = [];
    this.p1Queue = [];
    this.p2Queue = [];
    this.ambientQueue = [];
    this.ambientTimer = null;
    this.eventDedupMap = new Map();
    this.processing = false;
  }

  queueLengths() {
    return [this.p0Queue.length, this.p1Queue.length, this.p2Queue.length];
  }

  clearAll() {
    this.p0Queue.length = 0;
    this.p1Queue.length = 0;
    this.p2Queue.length = 0;
    this.ambientQueue.length = 0;
    if (this.ambientTimer) {
      clearTimeout(this.ambientTimer);
      this.ambientTimer = null;
    }
  }

  clearP1() {
    this.p1Queue.length = 0;
  }

  enqueue(priority, task) {
    if (priority === 0) {
      this.p0Queue.push(task);
      if (this.p0Queue.length > 6) this.p0Queue.shift();
    } else if (priority === 1) {
      if (this.p1Queue.length >= 2) this.p1Queue.shift();
      this.p1Queue.push(task);
    } else {
      if (this.p2Queue.length >= 1) this.p2Queue.shift();
      this.p2Queue.push(task);
    }
  }

  /**
   * Pops the next turn task with strict privilege boundary:
   * NEVER coalesces untrusted non-admin player messages into an admin turn!
   */
  dequeueNext() {
    if (this.p0Queue.length > 0) {
      const first = this.p0Queue.shift();
      if (first.isAdminTurn || this.p0Queue.length === 0 || this.p0Queue[0].isAdminTurn) {
        return first;
      }
      const batch = [first];
      while (this.p0Queue.length > 0 && !this.p0Queue[0].isAdminTurn) {
        batch.push(this.p0Queue.shift());
      }
      return {
        triggerLabel: '玩家连续对话',
        userPrompt: batch.map(b => b.userPrompt).join('\n'),
        isAdminTurn: false,
        adminTurnId: null,
        focusPlayers: batch.flatMap(b => b.focusPlayers || []),
        ambientMode: false
      };
    }
    if (this.p1Queue.length > 0) return this.p1Queue.shift();
    if (this.p2Queue.length > 0) return this.p2Queue.shift();
    return null;
  }

  /**
   * Partitions buffered ambient chat strictly by privilege (PLAYER vs ADMIN) so public-chat prompt injection
   * can never ride an adminTurnId into an admin-authorized turn.
   * Returns an array of { priority, task } items ready to enqueue.
   */
  flushAmbientTasks({ softLimited = false } = {}) {
    if (this.ambientQueue.length === 0) return [];
    if (softLimited) {
      this.ambientQueue = [];
      return [];
    }
    const batch = this.ambientQueue.splice(0, this.ambientQueue.length);
    const playerBatch = batch.filter(m => !m.isAdmin);
    const adminBatch = batch.filter(m => m.isAdmin);
    const out = [];

    if (playerBatch.length > 0) {
      const lines = playerBatch.map(m => `[PLAYER] ${m.senderName}: ${m.message}`).join('\n');
      out.push({
        priority: 2,
        task: {
          triggerLabel: '旁听公屏汇总',
          userPrompt: `以下是最近公屏聊天，如果你感兴趣就简短插嘴或调整策略，没必要说话就只回复 SILENT：\n${lines}`,
          isAdminTurn: false,
          adminTurnId: null,
          focusPlayers: playerBatch.map(m => m.senderName),
          ambientMode: true
        }
      });
    }
    if (adminBatch.length > 0) {
      const lines = adminBatch.map(m => `[ADMIN] ${m.senderName}: ${m.message}`).join('\n');
      const lastAdmin = [...adminBatch].reverse().find(m => m.adminTurnId);
      out.push({
        priority: 0,
        task: {
          triggerLabel: '旁听公屏汇总(管理员)',
          userPrompt: `以下是管理员刚才的公屏聊天，请按需回应或调整策略，没必要说话就只回复 SILENT：\n${lines}`,
          isAdminTurn: true,
          adminTurnId: lastAdmin ? lastAdmin.adminTurnId : null,
          focusPlayers: adminBatch.map(m => m.senderName),
          ambientMode: false
        }
      });
    }
    return out;
  }

  pushAmbient(ev, onFlush) {
    this.ambientQueue.push(ev);
    if (this.ambientQueue.length >= this.ambientBatchSize) {
      if (this.ambientTimer) {
        clearTimeout(this.ambientTimer);
        this.ambientTimer = null;
      }
      onFlush();
    } else if (!this.ambientTimer) {
      this.ambientTimer = setTimeout(() => {
        this.ambientTimer = null;
        onFlush();
      }, this.ambientFlushMs);
    }
  }

  shouldDedupe(dedupKey, windowMs = REFLEX_DEDUP_MS, nowMs = Date.now()) {
    if (!dedupKey) return false;
    const prev = this.eventDedupMap.get(dedupKey) || 0;
    if (nowMs - prev < windowMs) return true;
    this.eventDedupMap.set(dedupKey, nowMs);
    if (this.eventDedupMap.size > 64) {
      for (const [k, ts] of this.eventDedupMap) {
        if (nowMs - ts > 120_000) this.eventDedupMap.delete(k);
      }
    }
    return false;
  }
}

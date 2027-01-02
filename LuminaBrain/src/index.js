import { CONFIG } from './config.js';
import { BridgeClient } from './bridge.js';
import { MemoryStore } from './memory.js';
import { TokenBudget } from './budget.js';
import { SYSTEM_PROMPT, callDeepSeekFlash, syncDirectiveSchema } from './deepseek.js';
import {
  cleanPlainReply,
  computeStateFingerprint,
  findHabitsInState,
  summarizeState
} from './state_formatter.js';
import { DelegationTracker } from './delegation_tracker.js';
import { TurnScheduler } from './turn_scheduler.js';
import { executeToolCall } from './tool_executor.js';
import { createEventRouter } from './event_router.js';

const bridge = new BridgeClient();
const memory = new MemoryStore();
const budget = new TokenBudget();
const delegations = new DelegationTracker();
const scheduler = new TurnScheduler({
  ambientBatchSize: CONFIG.ambientBatchSize,
  ambientFlushMs: CONFIG.ambientFlushMs
});

let botOnline = false;
let botAlive = true;
let botEpoch = 1;
let latestState = null;
let lastStateTs = 0;

// StateFingerprintGate & Intra-Turn Read-Only Budget: kills spin-burning scan loops!
let lastReadonlyFingerprint = null;
let identicalReadonlyStreak = 0;
const READONLY_TOOLS = new Set(['find_blocks', 'scan_surface']);
const MAX_READONLY_CALLS_PER_TURN = 2;
const activeConvoPlayers = new Map();

function sendPlayerProfile(playerName, { historyMod = null, affinity = null, state = latestState, persistObserved = false } = {}) {
  if (!playerName) return;
  const payload = { playerName };
  if (historyMod != null) payload.playerHistoryMod = historyMod;
  const aff = affinity != null ? affinity : memory.getAffinity(playerName);
  payload.playerAffinity = aff;
  let habits = memory.getOpponentHabits(playerName);
  if (persistObserved) {
    const observed = findHabitsInState(state, playerName);
    if (observed) habits = memory.updateOpponentHabits(playerName, observed) || habits;
  }
  if (habits) payload.opponentHabits = habits;
  if (Object.keys(payload).length > 1) {
    bridge.sendCommand('update_blackboard', payload);
  }
}

function pushAllKnownHabits() {
  for (const [name, rec] of Object.entries(memory.players || {})) {
    if (!rec) continue;
    const payload = { playerName: name, playerAffinity: Number(rec.affinity || 0) };
    if (rec.habits) payload.opponentHabits = rec.habits;
    if (rec.historyMod != null) payload.playerHistoryMod = rec.historyMod;
    bridge.sendCommand('update_blackboard', payload);
  }
}

function applyState(st) {
  if (!st || st.type !== 'state') return false;
  if (latestState?.dimension && st.dimension && latestState.dimension !== st.dimension) {
    botEpoch++;
    console.log(`[Lifecycle] Dimension changed ${latestState.dimension} -> ${st.dimension}, epoch -> ${botEpoch}`);
  }
  if (st.alive === false || st.respawning === true) {
    botAlive = false;
  } else if (st.alive === true) {
    botAlive = true;
  }
  if (st.spatialContext?.skyExposed === true) {
    memory.purgeTransientNotes('sky_exposed');
  }
  latestState = st;
  lastStateTs = Date.now();
  return true;
}

async function refreshState(maxWaitMs = 1200) {
  const fresh = await bridge.request('get_state', {}, maxWaitMs);
  if (fresh && fresh.type === 'state') {
    applyState(fresh);
    return fresh;
  }
  return null;
}

function enqueueTurn(priority, task) {
  if (!botOnline) return;
  scheduler.enqueue(priority, task);
  drainQueues();
}

async function drainQueues() {
  if (scheduler.processing || !botOnline) return;
  scheduler.processing = true;
  try {
    while (botOnline) {
      const next = scheduler.dequeueNext();
      if (!next) break;
      await runDecisionTurn(next);
    }
  } finally {
    scheduler.processing = false;
  }
}

function flushAmbientQueue() {
  if (!botOnline) return;
  const tasks = scheduler.flushAmbientTasks({ softLimited: budget.isSoftLimited() });
  for (const { priority, task } of tasks) {
    enqueueTurn(priority, task);
  }
}

async function runDecisionTurn({
  triggerLabel,
  userPrompt,
  isAdminTurn = false,
  adminTurnId = null,
  focusPlayers = [],
  ambientMode = false,
  combatTacticalMode = false,
  socialMode = false,
  isDelegationFollowUp = false,
  forceFreshState = false,
  rawPlayerMessage = ''
}) {
  if (!botOnline) return;
  if (!botAlive && !isAdminTurn) {
    console.log(`[Turn] Skipped "${triggerLabel}" while bot is dead/respawning.`);
    return;
  }
  if ((!isAdminTurn || isDelegationFollowUp) && budget.isHardLimited()) {
    console.warn('[Budget] Hard token limit reached; skipping non-admin turn.');
    if (budget.consumeHardLimitNotice()) {
      const s = budget.summary();
      bridge.sendCommand('say', {
        text: `哎呀我的 Token 预算到上限啦（本小时 ${s.hourTokens}/${s.hourLimit}），先省电歇会儿，管理员还可以直接叫我~`
      });
    }
    return;
  }

  if (forceFreshState || isDelegationFollowUp) {
    await refreshState(800);
  } else if (!latestState || (Date.now() - lastStateTs > 2500)) {
    await refreshState(1200);
  }

  const startEpoch = botEpoch;
  const startedAt = Date.now();
  const turnFingerprint = computeStateFingerprint(latestState);
  try {
    const recentStr = combatTacticalMode ? '' : memory.formatRecentChatWithTimeMarkers(12);
    const memContext = combatTacticalMode ? '' : memory.formatPromptContext(focusPlayers);

    const contextBlock = [
      `【当前世界感知】\n${summarizeState(latestState, { combatSlim: combatTacticalMode })}`,
      memContext,
      recentStr ? `【近期对话与自身动作】\n${recentStr}` : ''
    ].filter(Boolean).join('\n\n');

    const messages = [
      { role: 'system', content: SYSTEM_PROMPT },
      { role: 'user', content: `${contextBlock}\n\n【当前事件: ${triggerLabel}】\n${userPrompt}` }
    ];

    const allowAdminCmd = Boolean(isAdminTurn && adminTurnId);
    const allowSecurityRelocate = Number(latestState?.siteInsecurity || 0) >= 0.65;
    const MAX_REACT_STEPS = socialMode ? 1 : (ambientMode ? 2 : 4);
    const allExecutedTools = [];
    const turnReadonlyCache = new Map();
    let readonlyCallsInTurn = 0;
    let consecutiveReadonlySteps = 0;
    let mutatingToolExecuted = false;
    let totalTokens = 0;
    let spokeViaTool = false;
    let finalPlainText = '';

    for (let step = 0; step < MAX_REACT_STEPS; step++) {
      const result = await callDeepSeekFlash({
        messages,
        allowAdminCommands: allowAdminCmd,
        allowSecurityRelocate,
        maxTokens: combatTacticalMode ? 140 : (socialMode ? 120 : (ambientMode ? 160 : 300)),
        minimalTools: combatTacticalMode,
        socialToolsOnly: socialMode
      });

      budget.recordUsage(result.usage);
      totalTokens += Number(result.usage?.total_tokens || 0);

      if (!botOnline || (!botAlive && !isAdminTurn) || startEpoch !== botEpoch) {
        console.log(`[Turn] Discarded stale response for "${triggerLabel}" (epoch ${startEpoch} != ${botEpoch}, alive=${botAlive})`);
        return;
      }

      if (!result.toolCalls || result.toolCalls.length === 0) {
        finalPlainText = (result.content || '').trim();
        break;
      }

      messages.push({
        role: 'assistant',
        content: result.content || '',
        tool_calls: result.toolCalls
      });

      let needsFollowUpStep = false;
      for (const tc of result.toolCalls) {
        const fn = tc.function?.name;
        let args = {};
        try {
          args = JSON.parse(tc.function?.arguments || '{}');
        } catch {
          messages.push({ role: 'tool', tool_call_id: tc.id, content: JSON.stringify({ ok: false, detail: 'invalid_json_args' }) });
          continue;
        }
        allExecutedTools.push(fn);

        if (READONLY_TOOLS.has(fn)) {
          const normKey = `${fn}:${JSON.stringify(Object.keys(args).sort().reduce((acc, k) => { acc[k] = args[k]; return acc; }, {}))}`;
          if (mutatingToolExecuted) {
            messages.push({ role: 'tool', tool_call_id: tc.id, content: JSON.stringify({ ok: false, detail: 'readonly_suppressed_after_mutation: action already queued, wait for S1 callback' }) });
            continue;
          }
          if (turnReadonlyCache.has(normKey)) {
            messages.push({ role: 'tool', tool_call_id: tc.id, content: turnReadonlyCache.get(normKey) });
            continue;
          }
          if (readonlyCallsInTurn >= MAX_READONLY_CALLS_PER_TURN) {
            messages.push({ role: 'tool', tool_call_id: tc.id, content: JSON.stringify({ ok: false, detail: 'readonly_turn_budget_exhausted: act on existing scan results or reply' }) });
            continue;
          }
          readonlyCallsInTurn++;
        } else if (fn !== 'say') {
          mutatingToolExecuted = true;
        }

        const execRes = await executeToolCall(fn, args, {
          bridge,
          memory,
          delegations,
          latestState,
          focusPlayers,
          isAdminTurn,
          allowAdminCmd,
          adminTurnId,
          allowSecurityRelocate,
          sendPlayerProfile
        });
        if (execRes.spokeViaTool) spokeViaTool = true;
        if (execRes.needsFollowUpStep) needsFollowUpStep = true;

        const serialized = JSON.stringify(execRes.toolOut).slice(0, 900);
        if (READONLY_TOOLS.has(fn)) {
          const normKey = `${fn}:${JSON.stringify(Object.keys(args).sort().reduce((acc, k) => { acc[k] = args[k]; return acc; }, {}))}`;
          turnReadonlyCache.set(normKey, serialized);
        }
        messages.push({
          role: 'tool',
          tool_call_id: tc.id,
          content: serialized
        });
      }

      if (!needsFollowUpStep) {
        finalPlainText = (result.content || '').trim();
        break;
      }

      const stepReadonly = result.toolCalls.every(tc => READONLY_TOOLS.has(tc.function?.name));
      if (stepReadonly) {
        consecutiveReadonlySteps++;
        if (consecutiveReadonlySteps >= 2) {
          console.log('[FingerprintGate] Yielding turn after 2 consecutive intra-turn read-only steps');
          break;
        }
        if (step >= 1 && turnFingerprint === lastReadonlyFingerprint && ++identicalReadonlyStreak >= 2) {
          console.log('[FingerprintGate] Yielding turn after repeated identical read-only queries');
          break;
        }
      } else {
        consecutiveReadonlySteps = 0;
      }
    }

    if (isDelegationFollowUp) {
      delegations.recordTokens(totalTokens);
    }

    const wasReadonlyTurn = allExecutedTools.length > 0 && allExecutedTools.every(t => READONLY_TOOLS.has(t)) && !spokeViaTool;
    if (wasReadonlyTurn) {
      if (turnFingerprint === lastReadonlyFingerprint) identicalReadonlyStreak++;
      else { lastReadonlyFingerprint = turnFingerprint; identicalReadonlyStreak = 1; }
    } else {
      lastReadonlyFingerprint = turnFingerprint;
      identicalReadonlyStreak = 0;
    }

    const nonSayTools = allExecutedTools.filter(t => t !== 'say');
    if (nonSayTools.length > 0) {
      memory.recordSelf(`[执行: ${nonSayTools.join(' -> ')}]`);
    }

    delegations.onTurnCompleted({
      allExecutedTools,
      isDelegationFollowUp,
      ambientMode,
      combatTacticalMode,
      focusPlayers,
      rawPlayerMessage,
      isAdminTurn
    });

    const cleanedPlain = cleanPlainReply(finalPlainText);
    const suppressAmbientNarration = ambientMode && nonSayTools.length > 0;
    if (!spokeViaTool && !suppressAmbientNarration && cleanedPlain && cleanedPlain.toUpperCase() !== 'SILENT') {
      const msg = cleanedPlain.slice(0, 180);
      bridge.sendCommand('say', { text: msg });
      memory.recordSelf(msg);
    }

    if (spokeViaTool || (finalPlainText && finalPlainText.toUpperCase() !== 'SILENT')) {
      const now = Date.now();
      for (const p of focusPlayers) {
        if (p) activeConvoPlayers.set(p, now);
      }
    }

    const elapsed = Date.now() - startedAt;
    console.log(`[Turn] trigger="${triggerLabel}" latency=${elapsed}ms tools=[${allExecutedTools.join('->')}] tokens=${totalTokens} q=[${scheduler.queueLengths().join(',')}]`);
  } catch (err) {
    console.error('[Brain] Decision turn error:', err.message);
  }
}

const handleBridgeEvent = createEventRouter({
  config: CONFIG,
  bridge,
  memory,
  budget,
  scheduler,
  delegations,
  activeConvoPlayers,
  getBotOnline: () => botOnline,
  setBotOnline: v => { botOnline = v; },
  getBotAlive: () => botAlive,
  setBotAlive: v => { botAlive = v; },
  bumpEpoch: () => { botEpoch++; },
  getBotEpoch: () => botEpoch,
  getLatestState: () => latestState,
  applyState,
  refreshState,
  pushAllKnownHabits,
  sendPlayerProfile,
  enqueueTurn,
  flushAmbientQueue
});

bridge.on('ready', info => {
  botOnline = Boolean(info.online);
  if (info.directiveSchema) {
    syncDirectiveSchema(info.directiveSchema);
  }
  if (botOnline) {
    pushAllKnownHabits();
    refreshState().catch(() => {});
  }
});

bridge.on('disconnected', () => {
  if (botOnline) {
    botOnline = false;
    botEpoch++;
    delegations.reset();
    scheduler.clearAll();
    console.log('[Bridge] Disconnected from MC server; waiting for auto-reconnect (0-token sleep).');
  }
});

bridge.on('event', handleBridgeEvent);

console.log('[LuminaBrain] Starting DeepSeek-Flash Brain Service v3.1.0 (Modular ESM Architecture, thinking=disabled)...');
bridge.start();
